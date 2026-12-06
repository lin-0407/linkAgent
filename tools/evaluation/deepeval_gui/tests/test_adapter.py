"""验证真实 HTTP 对接协议，构造响应仅用于工具验收，不作为系统能力成绩。"""

import copy
import json
import threading
import time
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

import pytest

from tools.evaluation.deepeval_gui.engine import Runner, Store, TERMINAL, aggregate_system_usage, compare_runs
from tools.evaluation.deepeval_gui.errors import Cancelled
from tools.evaluation.deepeval_gui.linkagent_adapter import check_target, memory_adapter_answer


class Handler(BaseHTTPRequestHandler):
    def log_message(self, *args):
        pass

    def reply(self, value, status=200):
        content = json.dumps(value, ensure_ascii=False).encode()
        self.send_response(status)
        self.send_header("Content-Type", "application/json")
        self.end_headers()
        self.wfile.write(content)

    def do_POST(self):
        body = json.loads(self.rfile.read(int(self.headers["Content-Length"])))
        self.server.requests.append(("POST", self.path, body))
        if self.path == "/api/evaluation/memory/cases":
            if self.server.bad_id:
                return self.reply({"id": "../outside", "status": "queued"}, 202)
            self.server.submitted.set()
            self.server.cancelled = False
            return self.reply({"id": "test-job", "status": "queued"}, 202)
        if self.path.endswith("/cancel"):
            self.server.cancelled = True
            return self.reply({"status": "cancelled"})
        if self.path == "/api/evaluation/judge":
            return self.reply({"text": '{"is_correct":"yes","reason":"本地协议裁判返回"}', "model": "fixture-reader", "usage": {"prompt_tokens": 7, "completion_tokens": 3}})
        self.reply({"error": "unknown"}, 404)

    def do_GET(self):
        self.server.requests.append(("GET", self.path, None))
        if self.path == "/api/evaluation/capabilities":
            return self.reply({"protocol_version": self.server.protocol, "memory_adapter": True,
                               "answer_model": "fixture-reader", "judge_model": "fixture-reader", "fixture_mode": True})
        if self.path == "/api/evaluation/memory/cases/test-job":
            if self.server.cancelled:
                return self.reply({"status": "cancelled"})
            if self.server.hold:
                return self.reply({"status": "ingesting", "progress": {"completed": 0, "total": 2}})
            if self.server.fail:
                return self.reply({"status": "failed", "error": "记忆处理失败"})
            return self.reply({"status": "completed", "actual_output": "Go", "user_id": "eval-fixture",
                               "session_ids": ["fixture-session"], "memories": [], "model": "fixture-reader",
                               "reader_system": "fixture-reader-system", "reader_prompt": "fixture-reader-prompt",
                               "usage": {"scope": "case_pipeline", "complete": True, "prompt_tokens": 13, "completion_tokens": 4,
                                         "call_count": 2, "missing_usage_calls": 0,
                                         "stages": {"answer": {"prompt_tokens": 10, "completion_tokens": 3, "call_count": 1},
                                                    "memory": {"prompt_tokens": 3, "completion_tokens": 1, "call_count": 1}}}})
        self.reply({"error": "missing"}, 404)

    def do_DELETE(self):
        self.server.requests.append(("DELETE", self.path, None))
        if self.server.cleanup_fail:
            return self.reply({"error": "清理不可用"}, 409)
        self.reply({"cleaned": True})


@pytest.fixture
def target():
    server = ThreadingHTTPServer(("127.0.0.1", 0), Handler)
    server.requests, server.submitted = [], threading.Event()
    server.bad_id = server.fail = server.hold = server.cancelled = server.cleanup_fail = False
    server.protocol = "memory-eval-v1"
    thread = threading.Thread(target=server.serve_forever, daemon=True)
    thread.start()
    yield server, f"http://127.0.0.1:{server.server_port}"
    server.shutdown()
    server.server_close()
    thread.join(timeout=3)


@pytest.fixture
def case():
    return {"id": "case-1", "name": "协议验证", "category": "single-session-preference", "query": "Use which language?",
            "expected_output": "Go", "question_date": "2023/04/11 (Tue) 23:07", "evidence_session_ids": ["source-1"],
            "sessions": [{"id": "source-1", "date": "2023/04/10 (Mon) 17:50", "turns": [
                {"role": "assistant", "content": "The original assistant message.", "has_answer": True},
                {"role": "user", "content": "Use Go.", "has_answer": True}]}]}


def config(url):
    return {"label": "协议验收", "mode": "memory_adapter", "target_url": url, "memory_strategy": "long_term",
            "metrics": ["longmemeval"], "judge": {"kind": "linkagent"}, "timeout_seconds": 3,
            "job_timeout_seconds": 5, "allow_model_calls": True, "isolated_target": True}


def test_original_history_is_sent_without_answers_and_completed_job_is_cleaned(target, case):
    server, url = target
    result = memory_adapter_answer(case, config(url), "run-1", threading.Event())
    sent = next(body for method, path, body in server.requests if method == "POST" and path.endswith("/cases"))
    assert set(sent) == {"run_id", "case_id", "strategy", "question", "question_date", "probe_session", "sessions"}
    assert sent["probe_session"] == "new"
    assert sent["sessions"][0]["date"] == case["sessions"][0]["date"]
    assert sent["sessions"][0]["turns"] == [{"role": turn["role"], "content": turn["content"]} for turn in case["sessions"][0]["turns"]]
    assert "has_answer" not in json.dumps(sent) and "expected_output" not in json.dumps(sent)
    assert result["actual_output"] == "Go" and result["cleanup"]["cleaned"] is True
    # 回答侧输入必须原样带回，否则后续重放拿不到实际召回上下文。
    assert result["reader_prompt"] == "fixture-reader-prompt" and result["reader_system"] == "fixture-reader-system"
    assert ("DELETE", "/api/evaluation/memory/cases/test-job", None) in server.requests


def test_tool_turns_are_passed_to_backend_verbatim(target, case):
    """工具调用与结果靠 tool_call_id 配对，必须原样送进后端；适配层只裁掉评分元数据。"""
    server, url = target
    sent_case = copy.deepcopy(case)
    tool_result = "镜号 014 | 6s | 近景 | 场景说明。" * 30
    tool_call_turn = {"role": "assistant", "content": "", "tool_call_id": "call_protocol-1-1",
                      "tool_name": "read_shotlist", "tool_arguments": 'project="协议验证", page=2'}
    tool_result_turn = {"role": "tool", "content": tool_result, "tool_call_id": "call_protocol-1-1",
                        "tool_name": "read_shotlist"}
    sent_case["sessions"][0]["turns"] = [
        {"role": "user", "content": "把分镜表第二段拉出来。"},
        tool_call_turn,
        tool_result_turn,
        {"role": "assistant", "content": "拉出来了，按这个继续。"},
    ]
    result = memory_adapter_answer(sent_case, config(url), "run-tool", threading.Event())
    sent = next(body for method, path, body in server.requests if method == "POST" and path.endswith("/cases"))
    assert sent["sessions"][0]["turns"] == [
        {"role": "user", "content": "把分镜表第二段拉出来。"},
        tool_call_turn,
        tool_result_turn,
        {"role": "assistant", "content": "拉出来了，按这个继续。"},
    ]
    # 后端返回的结果也要保留工具字段，供运行记录回看。
    assert result["turns"][1] == tool_call_turn
    assert result["turns"][2] == tool_result_turn


def test_invalid_job_id_does_not_trigger_other_paths(target, case):
    server, url = target
    server.bad_id = True
    with pytest.raises(RuntimeError, match="合法的任务"):
        memory_adapter_answer(case, config(url), "run-1", threading.Event())
    assert len(server.requests) == 1


def test_failed_memory_job_is_not_scored_and_still_cleaned(target, case):
    server, url = target
    server.fail = True
    with pytest.raises(RuntimeError, match="记忆处理失败"):
        memory_adapter_answer(case, config(url), "run-1", threading.Event())
    assert any(method == "DELETE" for method, _, _ in server.requests)
    assert not any(path.endswith("/judge") for _, path, _ in server.requests)


def test_cancel_waits_for_terminal_status_before_cleanup(target, case):
    server, url = target
    server.hold = True
    cancelled = threading.Event()
    timer = threading.Thread(target=lambda: (server.submitted.wait(2), cancelled.set()), daemon=True)
    timer.start()
    with pytest.raises(Cancelled):
        memory_adapter_answer(case, config(url), "run-1", cancelled)
    timer.join(timeout=2)
    cancel_index = next(i for i, item in enumerate(server.requests) if item[1].endswith("/cancel"))
    delete_index = next(i for i, item in enumerate(server.requests) if item[0] == "DELETE")
    assert cancel_index < delete_index
    assert server.requests[delete_index - 1][0] == "GET"


def test_protocol_mismatch_is_not_a_connected_target(target):
    server, url = target
    assert check_target(url)["available"] is True
    server.protocol = "other-v0"
    assert check_target(url)["available"] is False


def test_runner_automatically_generates_scores_and_preserves_usage(tmp_path, target, case):
    server, url = target
    store = Store(tmp_path)
    runner = Runner(store)
    try:
        dataset = {"name": "本地协议用例", "source": "custom", "status": "approved", "cases": [case]}
        run = runner.start(store.save_dataset(dataset), config(url))
        deadline = time.monotonic() + 10
        while time.monotonic() < deadline:
            run = store.read("runs", run["id"])
            if run["status"] in TERMINAL:
                break
            time.sleep(0.05)
        assert run["status"] == "completed", run
        assert run["summary"]["passed"] == 1 and run["summary"]["judge_tokens"] == 10
        assert run["system_usage"]["prompt_tokens"] == 13 and run["system_usage"]["complete"] is True
        assert run["results"][0]["cleanup"]["cleaned"] is True
        assert len([item for item in server.requests if item[1].endswith("/judge")]) == 1
        changed = copy.deepcopy(run)
        changed["results"][0]["actual_model"] = "another-answer-model"
        with pytest.raises(ValueError, match="实际回答模型"):
            compare_runs(run, changed)
        changed = copy.deepcopy(run)
        changed["results"][0]["judge_usage"]["models"] = ["another-judge-model"]
        with pytest.raises(ValueError, match="实际评分模型"):
            compare_runs(run, changed)
        changed = copy.deepcopy(run)
        changed["system_usage"]["complete"] = False
        assert compare_runs(run, changed)["system_tokens_delta"] is None
    finally:
        runner.close()


def test_cleanup_failure_is_retained_as_a_warning(target, case):
    server, url = target
    server.cleanup_fail = True
    answer = memory_adapter_answer(case, config(url), "run-1", threading.Event())
    assert answer["actual_output"] == "Go" and answer["cleanup"]["cleaned"] is False
    assert answer["cleanup"]["job_id"] == "test-job"


def test_missing_usage_stays_missing_and_cannot_be_complete():
    run = {"total": 2, "results": [{"system_usage": {"complete": False, "prompt_tokens": None, "completion_tokens": None}}]}
    result = aggregate_system_usage(run)
    assert result["prompt_tokens"] is None and result["completion_tokens"] is None
    assert result["complete"] is False and result["case_count"] == 1
