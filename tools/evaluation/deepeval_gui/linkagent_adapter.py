"""对接显式开启的隔离评测实例，不通过聊天接口改写官方历史。"""

from __future__ import annotations

import json
import time
import urllib.error
import urllib.request
from typing import Callable

from .errors import Cancelled

PROTOCOL = "memory-eval-v1"
TERMINAL = {"completed", "failed", "cancelled"}
# 原生工具协议的可选字段：assistant 工具调用与 tool 结果靠 tool_call_id 配对，适配层不能裁掉。
TOOL_TURN_FIELDS = ("tool_call_id", "tool_name", "tool_arguments")


def turn_payload(turn: dict) -> dict:
    """只保留被测系统需要的字段；工具调用/结果字段有值才带，普通用户/助手轮仍是 role+content。"""
    payload = {"role": turn["role"], "content": turn.get("content", "")}
    for field in TOOL_TURN_FIELDS:
        if turn.get(field) is not None:
            payload[field] = turn[field]
    return payload


def request(url: str, body=None, *, method=None, timeout=30):
    headers = {"Accept": "application/json"}
    content = None
    if body is not None:
        headers["Content-Type"] = "application/json"
        content = json.dumps(body, ensure_ascii=False).encode("utf-8")
    operation = urllib.request.Request(url, data=content, headers=headers, method=method)
    try:
        with urllib.request.urlopen(operation, timeout=timeout) as response:
            return json.load(response)
    except urllib.error.HTTPError as error:
        try:
            detail = json.load(error)
            message = detail.get("message") or detail.get("error") or str(detail)
        except (ValueError, AttributeError):
            message = str(error)
        raise RuntimeError(f"LinkAgent 接口返回 {error.code}：{message}") from error


def check_target(target_url: str, timeout=15) -> dict:
    try:
        details = request(target_url + "/api/evaluation/capabilities", timeout=timeout)
        if details.get("protocol_version") != PROTOCOL or details.get("memory_adapter") is not True:
            raise ValueError("目标没有提供兼容的隔离记忆评测接口")
        public = {key: details[key] for key in ["protocol_version", "reader", "model", "answer_model", "judge_model", "settings", "strategies", "fixture_mode"] if key in details}
        return {"available": True, "message": "LinkAgent 隔离评测接口已连接，可以准备评测。", "capabilities": {"memory_adapter": True}, "target": public}
    except Exception as error:
        return {"available": False, "message": "连接未就绪。请启动隔离评测环境，再检查地址。" + str(error), "capabilities": {"memory_adapter": False}, "target": {}}


def memory_adapter_answer(case: dict, config: dict, run_id: str, cancelled, progress: Callable[[str], None] | None = None) -> dict:
    target = config["target_url"]
    timeout = min(config["timeout_seconds"], 30)
    payload = {
        "run_id": run_id, "case_id": case["id"], "strategy": config["memory_strategy"],
        "question": case["query"], "question_date": case.get("question_date"),
        # new=全新会话（只考长期记忆）；last=接在最后一段历史会话后问（短期与摘要记忆也可见）。
        # 运行配置显式给了探针会话就用它；否则跟着数据集用例走，摘要用例要在最后一段历史会话末尾提问。
        "probe_session": config.get("probe_session") or case.get("probe_session", "new"),
        "sessions": [
            {"id": session.get("id", f"session-{index + 1}"), "date": session.get("date"),
             "turns": [turn_payload(turn) for turn in session["turns"]]}
            for index, session in enumerate(case["sessions"])
        ],
    }
    # 目标只接收系统本来能看到的信息，答案、证据标签与评分元数据留在本地。
    job = None
    result = None
    started = time.monotonic()
    error = None
    cleanup = None
    endpoint = None
    identifier = None
    try:
        if cancelled.is_set():
            raise Cancelled()
        job = request(target + "/api/evaluation/memory/cases", payload, timeout=timeout)
        identifier = job.get("id")
        if not isinstance(identifier, str) or not identifier or not all(char.isalnum() or char in "-_" for char in identifier):
            raise RuntimeError("目标没有返回合法的任务 ID")
        endpoint = target + "/api/evaluation/memory/cases/" + identifier
        while job.get("status") not in TERMINAL:
            if cancelled.is_set():
                raise Cancelled()
            if time.monotonic() - started > config.get("job_timeout_seconds", 1800):
                raise TimeoutError("单题等待超过设置时间，已请求停止后续处理")
            if progress:
                step = job.get("progress")
                phase = {"queued": "等待处理", "ingesting": "导入历史", "extracting": "处理长期记忆", "answering": "生成回答"}.get(job.get("status"), "处理历史")
                progress(f"{phase} · 历史 {step.get('completed', 0)}/{step.get('total', 0)}" if isinstance(step, dict) else str(step or phase))
            if cancelled.wait(0.35):
                raise Cancelled()
            job = request(endpoint, timeout=timeout)
        if job["status"] == "cancelled":
            raise Cancelled()
        if job["status"] != "completed":
            raise RuntimeError(str(job.get("error") or "目标记忆任务失败"))
        actual = job.get("actual_output")
        if not isinstance(actual, str) or not actual.strip():
            raise RuntimeError("目标任务结束但没有实际回答")
        result = {
            "actual_output": actual, "turns": [turn.copy() for session in case["sessions"] for turn in session["turns"]]
            + [{"role": "user", "content": case["query"]}, {"role": "assistant", "content": actual}],
            "user_id": job.get("user_id"), "session_ids": job.get("session_ids", []),
            # 回答侧的实际输入随结果保留，供以后只改回答策略时直接重放，不重跑记忆写路径。
            "reader_system": job.get("reader_system"), "reader_prompt": job.get("reader_prompt"),
            "memories": job.get("memories"), "compressions": job.get("compressions", []),
            "memory_trace": job.get("memory_trace", []),
            "system_usage": job.get("usage"), "memory_diagnostics": job.get("diagnostics"),
            "target_profile": job.get("profile"), "adapter_job_id": identifier,
            "actual_model": job.get("model"),
        }
    except BaseException as failure:
        error = failure
    finally:
        if endpoint:
            try:
                if job.get("status") not in TERMINAL:
                    request(endpoint + "/cancel", {}, timeout=timeout)
                    deadline = time.monotonic() + 30
                    while job.get("status") not in TERMINAL and time.monotonic() < deadline:
                        time.sleep(0.2)
                        job = request(endpoint, timeout=timeout)
                if job.get("status") not in TERMINAL:
                    raise RuntimeError("当前模型调用尚未退出，目标保留了任务记录供后续清理")
                cleanup = request(endpoint, method="DELETE", timeout=timeout)
            except Exception as failure:
                cleanup = {"cleaned": False, "error": str(failure), "job_id": identifier}
        if result is not None:
            result["cleanup"] = cleanup
    if error is not None:
        error.evaluation_details = {"adapter_job_id": identifier, "cleanup": cleanup}
        if cleanup and cleanup.get("cleaned") is False:
            error.add_note("目标清理未完成：" + str(cleanup))
        raise error
    return result
