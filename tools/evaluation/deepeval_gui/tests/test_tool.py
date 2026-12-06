"""用本地协议端点验证完整行为，不把构造响应算作真实模型效果。"""

import copy
import json
import subprocess
import sys
import threading
import time
import urllib.error
import urllib.request
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path

import pytest

from tools.evaluation.deepeval_gui.engine import EXAMPLE_PATH, ROOT, TERMINAL, Runner, Store, compare_runs, load_dataset_text, normalize_dataset, validate_config
from tools.evaluation.deepeval_gui.server import make_handler


@pytest.fixture
def dataset():
    return load_dataset_text(EXAMPLE_PATH.read_text(encoding="utf-8"))


@pytest.fixture
def runtime(tmp_path):
    store = Store(tmp_path)
    runner = Runner(store)
    yield store, runner
    runner.close()


def config(**overrides):
    return {"label": "本地行为验证", "mode": "recorded", "metrics": ["fact"], **overrides}


def finish(store, run, timeout=35):
    deadline = time.monotonic() + timeout
    while time.monotonic() < deadline:
        result = store.read("runs", run["id"])
        if result["status"] in TERMINAL:
            return result
        time.sleep(0.05)
    pytest.fail("评测任务未在期限内进入终态")


def test_real_deepeval_rules_preserve_failures_and_missing_usage(runtime, dataset):
    store, runner = runtime
    run = finish(store, runner.start(store.save_dataset(dataset), config()))
    assert run["status"] == "completed"
    assert run["framework"] == {"name": "DeepEval", "version": "4.3.0"}
    assert [row["status"] for row in run["results"]] == ["passed", "failed", "passed", "passed"]
    assert run["summary"]["passed"] == 3
    assert run["summary"]["pass_rate"] == 0.75
    assert run["summary"]["errors"] == 0
    assert run["system_usage"] is None
    assert run["summary"]["judge_tokens"] == 0


def test_regression_accepts_new_answers_but_rejects_changed_gold(runtime, dataset):
    store, runner = runtime
    baseline = finish(store, runner.start(store.save_dataset(dataset), config()))
    improved = copy.deepcopy(dataset)
    improved["cases"][1]["actual_output"] = improved["cases"][1]["expected_output"]
    candidate = finish(store, runner.start(store.save_dataset(improved), config(label="候选")))
    result = compare_runs(baseline, candidate)
    assert result["improvements"] == 1
    assert result["regressions"] == 0
    assert result["pass_rate_delta"] == 0.25
    changed = copy.deepcopy(candidate)
    changed["dataset_hash"] = "changed-gold"
    with pytest.raises(ValueError, match="数据集快照不同"):
        compare_runs(baseline, changed)
    changed = copy.deepcopy(candidate)
    changed["config"]["threshold"] = 0.9
    with pytest.raises(ValueError, match="阈值"):
        compare_runs(baseline, changed)


class TargetHandler(BaseHTTPRequestHandler):
    requests = []
    truncate = False

    def log_message(self, *args):
        pass

    def do_POST(self):
        data = json.loads(self.rfile.read(int(self.headers["Content-Length"])))
        self.server.calls.append(data)
        if self.path == "/v1/chat/completions":
            body = json.dumps({"id": "local-judge", "object": "chat.completion", "created": 1, "model": "local-test-judge", "choices": [{"index": 0, "finish_reason": "stop", "message": {"role": "assistant", "content": '{"score": 10, "reason": "与标准答案一致"}'}}], "usage": {"prompt_tokens": 37, "completion_tokens": 12, "total_tokens": 49}}).encode()
            self.send_response(200)
            self.send_header("Content-Type", "application/json")
            self.end_headers()
            self.wfile.write(body)
            return
        if self.server.delay:
            self.server.started.set()
            self.server.release.wait(3)
        self.send_response(200)
        self.send_header("Content-Type", "text/event-stream")
        self.end_headers()
        text = 'event:session\r\ndata:{"sessionId":"' + data["sessionId"] + '"}\r\n\r\n'
        text += 'event:context_compressed\ndata:{"tokensBefore":9000,"tokensAfter":3000,"compressedMessageCount":2}\n\n'
        text += 'event:token\ndata:{"language":\n' + 'data:"Go"}\n\n'
        if not self.server.truncate:
            text += 'event:done\ndata:{"sessionId":"' + data["sessionId"] + '"}\n\n'
        self.wfile.write(text.encode("utf-8"))

    def do_GET(self):
        if "/api/memory/" in self.path:
            body = [{"id": 1, "memoryKey": "user.preference.example_language", "content": "默认用 Go 举例"}]
        else:
            body = {"items": [], "summary": {}}
        self.send_response(200)
        self.send_header("Content-Type", "application/json")
        self.end_headers()
        self.wfile.write(json.dumps(body, ensure_ascii=False).encode())


@pytest.fixture
def target():
    server = ThreadingHTTPServer(("127.0.0.1", 0), TargetHandler)
    server.calls, server.truncate, server.delay = [], False, False
    server.started, server.release = threading.Event(), threading.Event()
    thread = threading.Thread(target=server.serve_forever, daemon=True)
    thread.start()
    yield server, f"http://127.0.0.1:{server.server_port}"
    server.release.set()
    server.shutdown()
    server.server_close()
    thread.join(timeout=3)


def live_config(url, **extra):
    return config(mode="live", target_url=url, isolated_target=True, allow_model_calls=True, timeout_seconds=5, **extra)


def test_live_sse_keeps_sessions_separate_and_gold_private(runtime, dataset, target):
    store, runner = runtime
    server, url = target
    dataset["cases"] = dataset["cases"][:1]
    dataset["status"] = "approved"
    run = finish(store, runner.start(store.save_dataset(dataset), live_config(url)))
    assert run["results"][0]["status"] == "passed"
    assert len(server.calls) == 4
    assert server.calls[0]["sessionId"] == server.calls[1]["sessionId"]
    assert server.calls[1]["sessionId"] != server.calls[2]["sessionId"]
    assert server.calls[2]["sessionId"] != server.calls[3]["sessionId"]
    assert len({call["userId"] for call in server.calls}) == 1
    assert all(call["userId"].startswith("eval-") for call in server.calls)
    assert all("expected_output" not in call for call in server.calls)
    assert run["results"][0]["actual_output"] == '{"language":\n"Go"}'
    assert len(run["results"][0]["compressions"]) == 4
    assert run["results"][0]["memories"][0]["content"] == "默认用 Go 举例"


def test_truncated_stream_is_error_not_a_passing_answer(runtime, dataset, target):
    store, runner = runtime
    server, url = target
    server.truncate = True
    dataset["cases"] = dataset["cases"][:1]
    dataset["cases"][0]["sessions"] = []
    dataset["status"] = "approved"
    run = finish(store, runner.start(store.save_dataset(dataset), live_config(url)))
    assert run["summary"]["errors"] == 1
    assert "done" in run["results"][0]["error"]
    assert run["summary"]["pass_rate"] == 0


def test_cancel_prevents_later_requests(runtime, dataset, target):
    store, runner = runtime
    server, url = target
    server.delay = True
    dataset["status"] = "approved"
    run = runner.start(store.save_dataset(dataset), live_config(url))
    assert server.started.wait(3)
    with pytest.raises(ValueError, match="已有任务"):
        runner.start(store.save_dataset(dataset), config())
    runner.cancel(run["id"])
    server.release.set()
    ended = finish(store, run)
    assert ended["status"] == "cancelled"
    assert len(server.calls) == 1
    assert ended["summary"]["pass_rate"] == 0


def test_builtin_geval_and_compatible_judge_usage_without_persisting_key(runtime, dataset, target):
    store, runner = runtime
    server, url = target
    dataset["cases"] = dataset["cases"][:1]
    run = finish(store, runner.start(store.save_dataset(dataset), config(metrics=["correctness"], allow_model_calls=True, judge={"model": "local-test-judge", "base_url": url + "/v1", "api_key": "fixture-secret-not-to-save"})))
    assert run["results"][0]["status"] == "passed", run["results"]
    assert run["results"][0]["metrics"][0]["score"] == 1
    assert run["results"][0]["judge_usage"]["prompt_tokens"] == 37
    assert run["results"][0]["judge_usage"]["completion_tokens"] == 12
    assert "fixture-secret-not-to-save" not in store.path("runs", run["id"]).read_text(encoding="utf-8")
    assert len(server.calls) == 1


def test_original_benchmark_history_is_preserved_and_not_rewritten():
    raw = [{"question_id": "public-1", "question": "何时改了偏好？", "question_type": "knowledge-update", "question_date": "2026-01-05", "answer": "2026-01-02", "haystack_session_ids": ["evidence-1"], "haystack_dates": ["2026-01-02"], "haystack_sessions": [[{"role": "user", "content": "以后改用 Go", "has_answer": True}, {"role": "assistant", "content": "好的"}]], "answer_session_ids": ["evidence-1"]}]
    dataset = normalize_dataset(raw)
    assert dataset["cases"][0]["sessions"][0]["date"] == "2026-01-02"
    assert dataset["cases"][0]["sessions"][0]["turns"][0]["has_answer"] is True
    assert dataset["cases"][0]["evidence_session_ids"] == ["evidence-1"]
    dataset["status"] = "approved"
    with pytest.raises(ValueError, match="官方历史"):
        validate_config(live_config("http://127.0.0.1:8081"), dataset)
    with pytest.raises(ValueError, match="actual_output"):
        validate_config(config(), dataset)


def test_dataset_ids_and_invalid_json_are_rejected(dataset):
    bad = copy.deepcopy(dataset)
    bad["cases"][1]["id"] = bad["cases"][0]["id"]
    with pytest.raises(ValueError, match="重复"):
        normalize_dataset(bad)
    bad = copy.deepcopy(dataset)
    bad["cases"][0]["expected_output"] = "{broken"
    with pytest.raises(ValueError, match="有效 JSON"):
        normalize_dataset(bad)


def test_http_roundtrip_and_cross_origin_write_guard(runtime, dataset):
    store, runner = runtime
    server = ThreadingHTTPServer(("127.0.0.1", 0), make_handler(store, runner))
    thread = threading.Thread(target=server.serve_forever, daemon=True)
    thread.start()
    url = f"http://127.0.0.1:{server.server_port}"
    try:
        request = urllib.request.Request(url + "/api/datasets", data=json.dumps({"text": json.dumps(dataset)}).encode(), headers={"Content-Type": "application/json"})
        with urllib.request.urlopen(request) as response:
            record = json.load(response)
        with urllib.request.urlopen(url + "/api/datasets/" + record["id"]) as response:
            assert json.load(response)["dataset"]["name"] == dataset["name"]
        operation = urllib.request.Request(url + "/api/datasets/" + record["id"] + "/subset", data=b'{"limit":2}', headers={"Content-Type": "application/json"})
        with urllib.request.urlopen(operation) as response:
            subset = json.load(response)
        with urllib.request.urlopen(operation) as response:
            assert json.load(response)["id"] == subset["id"]
        assert len(subset["dataset"]["cases"]) == 2
        complete = finish(store, runner.start(subset, config()))
        with urllib.request.urlopen(url + "/api/runs/" + complete["id"] + "?view=progress") as response:
            overview = json.load(response)
        assert "cases" not in overview["dataset"] and overview["dataset"]["case_count"] == 2
        assert "turns" not in overview["results"][0]
        with urllib.request.urlopen(url + "/api/runs/" + complete["id"] + "/results/0") as response:
            assert json.load(response)["turns"]
        with urllib.request.urlopen(url + "/api/runs/" + complete["id"]) as response:
            assert json.load(response)["dataset"]["cases"] == subset["dataset"]["cases"]
        request.add_header("Origin", "https://unrelated.invalid")
        with pytest.raises(urllib.error.HTTPError) as error:
            urllib.request.urlopen(request)
        assert error.value.code == 403
        with pytest.raises(urllib.error.HTTPError) as error:
            urllib.request.urlopen(url + "/api/datasets/../../outside")
        assert error.value.code in {400, 404}
    finally:
        server.shutdown()
        server.server_close()
        thread.join(timeout=3)


def test_cli_exit_code_reflects_failed_cases(tmp_path):
    command = [sys.executable, "-X", "utf8", "-m", "tools.evaluation.deepeval_gui.engine", "--dataset", str(EXAMPLE_PATH), "--config", str(EXAMPLE_PATH.with_name("rules_config.json")), "--data-dir", str(tmp_path)]
    result = subprocess.run(command, cwd=ROOT, text=True, encoding="utf-8", capture_output=True, timeout=45)
    assert result.returncode == 1, result.stderr
    assert '"passed": 3' in result.stdout
    assert '"errors": 0' in result.stdout
