"""验证官方数据自动载入，不使用模型回答或作者已有服务。"""

import copy
import hashlib
import io
import json
import threading
import time
import urllib.error
import urllib.request
from http.server import ThreadingHTTPServer

import pytest

from tools.evaluation.deepeval_gui import benchmarks
from tools.evaluation.deepeval_gui.engine import Runner, Store
from tools.evaluation.deepeval_gui.server import make_handler


@pytest.fixture
def official_fixture(monkeypatch):
    raw = [
        {
            "question_id": "official-zero",
            "question_type": "temporal-reasoning",
            "question": "How many days passed?",
            "answer": 0,
            "question_date": "2023/04/10 (Mon) 23:07",
            "haystack_session_ids": ["later", "earlier"],
            "haystack_dates": ["2023/04/10 (Mon) 17:50", "2023/04/10 (Mon) 14:47"],
            "haystack_sessions": [
                [
                    {"role": "assistant", "content": "It happened today.", "has_answer": True},
                    {"role": "assistant", "content": "Both events were today.", "has_answer": True},
                    {"role": "user", "content": "Thanks.", "has_answer": False},
                ],
                [{"role": "user", "content": "My first event was today.", "has_answer": True}],
            ],
            "answer_session_ids": ["later", "earlier"],
        },
        {
            "question_id": "official-preference",
            "question_type": "single-session-preference",
            "question": "Which language should the example use?",
            "answer": "Go",
            "question_date": "2023/04/11 (Tue) 23:07",
            "haystack_session_ids": ["preference"],
            "haystack_dates": ["2023/04/10 (Mon) 17:50"],
            "haystack_sessions": [[{"role": "user", "content": "Please use Go.", "has_answer": True}]],
            "answer_session_ids": ["preference"],
        },
    ]
    content = json.dumps(raw, ensure_ascii=False, indent=2).encode("utf-8")
    spec = {
        **benchmarks.SPEC,
        "revision": "fixture-pinned-revision",
        "sha256": hashlib.sha256(content).hexdigest(),
        "size": len(content),
        "count": len(raw),
        "source_url": "https://official.invalid/fixture",
        "download_url": "https://official.invalid/fixture/longmemeval_oracle.json",
        "variant": "oracle",
        "name": "官方数据协议验证样例",
    }
    monkeypatch.setattr(benchmarks, "SPEC", spec)
    return raw, content


def write_cache(store, content):
    path = benchmarks.cache_path(store)
    path.parent.mkdir(parents=True, exist_ok=True)
    path.write_bytes(content)
    return path


def completed(loader, timeout=10):
    deadline = time.monotonic() + timeout
    while time.monotonic() < deadline:
        state = loader.snapshot()
        if state["status"] in {"ready", "error"}:
            return state
        time.sleep(0.02)
    pytest.fail("官方数据载入未在期限内结束")


def test_official_input_keeps_zero_dates_order_roles_and_evidence(tmp_path, official_fixture):
    raw, content = official_fixture
    path = tmp_path / "official.json"
    path.write_bytes(content)
    dataset = benchmarks.read_official_dataset(path)
    case = dataset["cases"][0]
    assert case["expected_output"] == "0"
    assert case.get("actual_output") is None
    assert [session["id"] for session in case["sessions"]] == raw[0]["haystack_session_ids"]
    assert [session["date"] for session in case["sessions"]] == raw[0]["haystack_dates"]
    assert [session["turns"] for session in case["sessions"]] == raw[0]["haystack_sessions"]
    assert case["question_date"] == raw[0]["question_date"]
    assert case["evidence_session_ids"] == raw[0]["answer_session_ids"]


def test_damaged_official_bytes_are_rejected(tmp_path, official_fixture):
    _, content = official_fixture
    path = tmp_path / "official.json"
    # 同长度篡改不能靠文件大小发现，截断不能当作成功下载。
    for damaged in [content.replace(b"Go", b"JS", 1), content[:-1]]:
        path.write_bytes(damaged)
        with pytest.raises(ValueError):
            benchmarks.read_official_dataset(path)


def test_valid_cache_is_offline_and_import_is_idempotent(tmp_path, official_fixture, monkeypatch):
    _, content = official_fixture
    store = Store(tmp_path)
    write_cache(store, content)

    def forbidden_network(*args, **kwargs):
        pytest.fail("有效本地缓存不应触发下载")

    monkeypatch.setattr(urllib.request, "urlopen", forbidden_network)
    first = benchmarks.install_longmemeval(store)
    second = benchmarks.install_longmemeval(store)
    assert second["id"] == first["id"]
    assert len(first["dataset"]["cases"]) == 2
    assert len(store.list("datasets")) == 1


def test_changed_gold_is_preserved_and_not_reused_as_official(tmp_path, official_fixture):
    _, content = official_fixture
    store = Store(tmp_path)
    write_cache(store, content)
    first = benchmarks.install_longmemeval(store)
    edited = copy.deepcopy(first["dataset"])
    edited["cases"][0]["expected_output"] = "user-edited-gold"
    store.save_dataset(edited, identifier=first["id"])
    original = benchmarks.install_longmemeval(store)
    assert original["id"] != first["id"]
    assert original["dataset"]["cases"][0]["expected_output"] == "0"
    assert store.read("datasets", first["id"])["dataset"]["cases"][0]["expected_output"] == "user-edited-gold"
    assert len(store.list("datasets")) == 2


def test_local_http_start_poll_origin_guard_and_repeat(tmp_path, official_fixture, monkeypatch):
    _, content = official_fixture
    store = Store(tmp_path)
    write_cache(store, content)
    runner = Runner(store)
    loader = benchmarks.LongMemEvalLoader(store)
    server = ThreadingHTTPServer(("127.0.0.1", 0), make_handler(store, runner, benchmarks=loader))
    thread = threading.Thread(target=server.serve_forever, daemon=True)
    thread.start()
    url = f"http://127.0.0.1:{server.server_port}"
    original_urlopen = urllib.request.urlopen

    def only_local(request, *args, **kwargs):
        requested_url = request.full_url if isinstance(request, urllib.request.Request) else request
        assert requested_url.startswith(url + "/"), "本地缓存模式不得发出远程下载请求"
        return original_urlopen(request, *args, **kwargs)

    monkeypatch.setattr(urllib.request, "urlopen", only_local)

    def post(origin=url):
        return urllib.request.Request(url + "/api/benchmarks/longmemeval", data=b"{}", headers={"Content-Type": "application/json", "Origin": origin})

    try:
        with urllib.request.urlopen(url + "/api/benchmarks/longmemeval", timeout=3) as response:
            assert json.load(response)["status"] == "idle"
        assert store.list("datasets") == []
        with pytest.raises(urllib.error.HTTPError) as error:
            urllib.request.urlopen(post("https://unrelated.invalid"), timeout=3)
        assert error.value.code == 403
        with urllib.request.urlopen(post(), timeout=3):
            pass
        ready = completed(loader)
        assert ready["status"] == "ready", ready
        assert ready["case_count"] == 2
        with urllib.request.urlopen(url + "/api/benchmarks/longmemeval", timeout=3) as response:
            assert json.load(response)["dataset_id"] == ready["dataset_id"]
        with urllib.request.urlopen(post(), timeout=3):
            pass
        assert completed(loader)["dataset_id"] == ready["dataset_id"]
        assert len(store.list("datasets")) == 1
    finally:
        server.shutdown()
        server.server_close()
        thread.join(timeout=3)
        loader.close()
        runner.close()


def test_download_failure_preserves_user_data_and_can_retry(tmp_path, official_fixture, monkeypatch):
    _, content = official_fixture
    store = Store(tmp_path)
    user_record = store.save_dataset({"name": "作者已有数据", "cases": [{"id": "existing", "query": "Existing question", "expected_output": "existing-gold"}]})
    loader = benchmarks.LongMemEvalLoader(store)

    def unavailable(*args, **kwargs):
        raise urllib.error.URLError("fixture download unavailable")

    monkeypatch.setattr(urllib.request, "urlopen", unavailable)
    try:
        loader.start()
        failure = completed(loader)
        assert failure["status"] == "error"
        assert store.read("datasets", user_record["id"]) == user_record
        assert len(store.list("datasets")) == 1

        class Download(io.BytesIO):
            headers = {"Content-Length": str(len(content))}

        calls = []

        def available(request, *args, **kwargs):
            calls.append(request)
            return Download(content)

        monkeypatch.setattr(urllib.request, "urlopen", available)
        loader.start()
        ready = completed(loader)
        assert ready["status"] == "ready", ready
        assert ready["case_count"] == 2
        assert len(calls) == 1
        assert len(store.list("datasets")) == 2
        assert store.read("datasets", user_record["id"]) == user_record
    finally:
        loader.close()
