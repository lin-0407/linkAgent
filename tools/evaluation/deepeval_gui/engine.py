"""固定数据、配置快照和原始结果一并保存，回归时才能解释分数变化。"""

from __future__ import annotations

import argparse
import asyncio
import copy
import hashlib
import importlib.metadata
import json
import os
import re
import threading
import time
import unicodedata
import urllib.error
import urllib.parse
import urllib.request
import uuid
from concurrent.futures import ThreadPoolExecutor
from datetime import datetime, timezone
from pathlib import Path
from typing import Any

from .errors import Cancelled

# 本地工具只主动调用用户选择的模型，避免导入 SDK 时加载项目密钥或发送遥测。
os.environ["DEEPEVAL_TELEMETRY_OPT_OUT"] = "YES"
os.environ["DEEPEVAL_DISABLE_DOTENV"] = "1"

ROOT = Path(__file__).resolve().parents[3]
DEFAULT_DATA_ROOT = ROOT / "export" / "deepeval-gui"
EXAMPLE_PATH = Path(__file__).with_name("datasets") / "memory_draft.json"
TERMINAL = {"completed", "cancelled", "failed", "interrupted"}
TURN_ROLES = {"user", "assistant", "tool"}
# 生产会话按 OpenAI/DeepSeek 原生协议写工具步骤：assistant 工具调用一条、tool 结果一条，靠 tool_call_id 配对。
# id/name 与落库列宽对齐（64），参数摘要与工具结果分开限长，避免一条消息无限膨胀。
TOOL_TURN_MAX_LENGTHS = {"tool_call_id": 64, "tool_name": 64, "tool_arguments": 2000}
METRIC_NAMES = {"fact": "事实核对", "longmemeval": "LongMemEval 题型评分", "correctness": "G-Eval 答案正确性", "retention": "Knowledge Retention"}
SCORING_POLICY = {
    "version": "memory-gui-v2",
    "fact": "JSON 键顺序可变、值与字段精确匹配；文本仅做 NFKC、首尾空白与大小写归一化",
    "correctness": "仅根据 expected_output 核对 actual_output 的事实是否正确、完整；同义表达可以接受，不允许把已被明确更新的旧事实作为当前事实。",
    "steps": ["读取标准答案中的事实与约束。", "逐项核对实际回答，检查遗漏、矛盾和无依据补充。", "语义相同即可，不因措辞、格式或语言不同扣分。", "按事实的正确性和完整性给出分数及理由。"],
    "retention": "DeepEval 4.3.0 KnowledgeRetentionMetric 原生模板，模型裁判分数单列",
    "longmemeval": "LongMemEval 9e0b455f4ef0e2ab8f2e582289761153549043fc 题型规则，严格 JSON 传输 v1；非论文成绩复现",
}


def utc_now() -> str:
    return datetime.now(timezone.utc).isoformat(timespec="milliseconds")


def canonical(value: Any) -> str:
    return json.dumps(value, ensure_ascii=False, sort_keys=True, separators=(",", ":"))


def digest(value: Any) -> str:
    return hashlib.sha256(canonical(value).encode("utf-8")).hexdigest()


def dataset_digest(dataset: dict) -> str:
    # 被测系统的输出应允许变化；题目、历史与标准答案变化时才需要重新建立基线。
    cases = [{key: value for key, value in case.items() if key not in {"actual_output", "usage", "memories"}} for case in dataset["cases"]]
    return digest({"source": dataset["source"], "cases": cases})


def parse_json(text: str) -> Any:
    text = text.strip().removeprefix("\ufeff")
    if text.startswith("```") and text.endswith("```"):
        text = re.sub(r"^```(?:json)?\s*", "", text, flags=re.I)
        text = re.sub(r"\s*```$", "", text)
    return json.loads(text)


def normalize_text(text: str) -> str:
    return unicodedata.normalize("NFKC", text).strip().casefold()


def nonempty(value: Any, label: str, maximum: int = 500_000) -> str:
    if not isinstance(value, str) or not value.strip() or len(value) > maximum:
        raise ValueError(f"{label}必须是非空字符串，且不超过 {maximum} 字符")
    return value.strip()


def normalize_dataset(raw: Any, name: str = "导入数据集") -> dict:
    if isinstance(raw, list) and raw and "haystack_sessions" in raw[0]:
        # 原始助手消息不能重新生成后冒充官方回放，所以基准数据只接收已有 hypothesis 作评分。
        raw = {
            "name": name, "source": "longmemeval", "status": "draft",
            "description": "保留原始会话与时间。此格式先支持已有 hypothesis 的评分；不通过聊天接口重写官方历史。",
            "cases": [
                {
                    "id": item["question_id"], "name": item["question"][:160],
                    "category": item.get("question_type", "未分类"), "query": item["question"],
                    "expected_output": str(item.get("answer", "")), "actual_output": item.get("hypothesis"),
                    "assertion": "exact", "question_date": item.get("question_date"),
                    "evidence_session_ids": item.get("answer_session_ids", []),
                    "sessions": [
                        {"id": (item.get("haystack_session_ids") or [])[index] if index < len(item.get("haystack_session_ids", [])) else f"session-{index + 1}",
                         "date": (item.get("haystack_dates") or [])[index] if index < len(item.get("haystack_dates", [])) else None,
                         "turns": turns}
                        for index, turns in enumerate(item["haystack_sessions"])
                    ],
                }
                for item in raw
            ],
        }
    elif isinstance(raw, list):
        raw = {"name": name, "cases": raw, "source": "custom", "status": "draft"}
    if not isinstance(raw, dict):
        raise ValueError("数据集应为包含 cases 的 JSON 对象，或 JSONL 用例列表")
    result = copy.deepcopy(raw)
    result["schema_version"] = 1
    result["name"] = nonempty(result.get("name", name), "数据集名称", 120)
    result.setdefault("description", "")
    result.setdefault("source", "custom")
    result.setdefault("status", "draft")
    if result["status"] not in {"draft", "approved"}:
        raise ValueError("数据集状态只能是 draft 或 approved")
    cases = result.get("cases")
    if not isinstance(cases, list) or not 1 <= len(cases) <= 2000:
        raise ValueError("数据集需包含 1 到 2000 条用例")
    seen: set[str] = set()
    for index, case in enumerate(cases):
        if not isinstance(case, dict):
            raise ValueError(f"第 {index + 1} 条用例必须是对象")
        case["id"] = nonempty(case.get("id"), f"第 {index + 1} 条用例 ID", 100)
        if case["id"] in seen:
            raise ValueError(f"用例 ID 重复：{case['id']}")
        seen.add(case["id"])
        case["query"] = nonempty(case.get("query", case.get("input")), f"{case['id']} 的探测问题")
        case["name"] = nonempty(case.get("name", case["query"][:80]), "用例名称", 200)
        case.setdefault("category", "未分类")
        expected = case.get("expected_output")
        if isinstance(expected, (dict, list)):
            case["expected_output"] = canonical(expected)
        else:
            case["expected_output"] = nonempty(expected, f"{case['id']} 的标准答案")
        if case.get("actual_output") is not None and not isinstance(case["actual_output"], str):
            raise ValueError(f"{case['id']} 的 actual_output 必须是字符串")
        case.setdefault("assertion", "json" if case["expected_output"].lstrip().startswith(("{", "[")) else "exact")
        if case["assertion"] not in {"json", "exact"}:
            raise ValueError("assertion 只支持 json 或 exact；语义相同的自由文本请使用 G-Eval")
        if case["assertion"] == "json":
            try:
                parse_json(case["expected_output"])
            except (ValueError, TypeError) as error:
                raise ValueError(f"{case['id']} 的标准答案不是有效 JSON") from error
        sessions = case.setdefault("sessions", [])
        if not isinstance(sessions, list):
            raise ValueError("sessions 必须是数组")
        for session in sessions:
            if not isinstance(session, dict) or not isinstance(session.get("turns"), list):
                raise ValueError("每个 session 必须包含 turns 数组")
            call_names: dict[str, str] = {}
            answered: set[str] = set()
            for turn in session["turns"]:
                # 工具步骤是成对的两条消息：assistant 工具调用（content 可为空）+ tool 结果，共用 tool_call_id。
                # 评测数据必须能原样导入并保留这三个字段；DeepEval 不支持的轮次在打分时再过滤。
                if not isinstance(turn, dict) or turn.get("role") not in TURN_ROLES:
                    raise ValueError("turn.role 只能是 user、assistant 或 tool")
                for field, maximum in TOOL_TURN_MAX_LENGTHS.items():
                    value = turn.get(field)
                    if value is not None and (not isinstance(value, str) or len(value) > maximum):
                        raise ValueError(f"turn.{field} 必须是不超过 {maximum} 字符的字符串")
                role = turn["role"]
                tool_call_id = turn.get("tool_call_id")
                if role == "assistant" and tool_call_id is not None:
                    if not tool_call_id.strip():
                        raise ValueError("tool_call_id 不能为空串")
                    if tool_call_id in call_names:
                        raise ValueError("tool_call_id 不能在同一会话里重复")
                    tool_name = turn.get("tool_name")
                    if not isinstance(tool_name, str) or not tool_name.strip():
                        raise ValueError("工具调用轮必须给出 tool_name")
                    # 原生协议里工具调用轮的 content 可以是空串，只靠 tool_calls 表达动作；缺 id 时仍要求正文。
                    content = turn.get("content")
                    if content is None:
                        content = ""
                    if not isinstance(content, str) or len(content) > 500_000:
                        raise ValueError("对话内容必须是不超过 500000 字符的字符串")
                    turn["content"] = content
                    turn.setdefault("tool_arguments", "")
                    call_names[tool_call_id] = tool_name
                elif role == "tool":
                    nonempty(turn.get("content"), "对话内容")
                    if tool_call_id is None:
                        raise ValueError("role=tool 回合必须给出 tool_call_id")
                    if tool_call_id not in call_names:
                        raise ValueError("tool 回合没有对应的 assistant 工具调用")
                    if tool_call_id in answered:
                        raise ValueError("同一个 tool_call_id 只能有一条工具结果")
                    answered.add(tool_call_id)
                    tool_name = turn.get("tool_name")
                    if tool_name is not None and tool_name != call_names[tool_call_id]:
                        raise ValueError("tool 回合的 tool_name 必须和对应工具调用一致")
                else:
                    nonempty(turn.get("content"), "对话内容")
            if set(call_names) != answered:
                raise ValueError("assistant 工具调用与 tool 结果必须一一配对")
        case.setdefault("probe_session", "new")
        if case["probe_session"] not in {"new", "last"}:
            raise ValueError("probe_session 只能是 new 或 last")
    return result


def load_dataset_text(text: str, name: str = "导入数据集") -> dict:
    text = nonempty(text, "数据集正文", 64 * 1024 * 1024)
    try:
        raw = json.loads(text.removeprefix("\ufeff"))
    except json.JSONDecodeError:
        try:
            raw = [json.loads(line) for line in text.splitlines() if line.strip()]
        except json.JSONDecodeError as error:
            raise ValueError(f"JSON / JSONL 解析失败：第 {error.lineno} 行，{error.msg}") from error
    return normalize_dataset(raw, name)


def validate_config(raw: dict, dataset: dict) -> tuple[dict, dict]:
    if not isinstance(raw, dict):
        raise ValueError("评测配置必须是对象")
    config = copy.deepcopy(raw)
    config.setdefault("mode", "recorded")
    if config["mode"] not in {"recorded", "live", "memory_adapter"}:
        raise ValueError("请选择已有响应评分、聊天回放或 LinkAgent 记忆评测")
    config["label"] = nonempty(config.get("label", "未命名运行"), "运行名称", 120)
    metrics = config.get("metrics", ["fact"])
    if not isinstance(metrics, list) or not metrics or any(item not in METRIC_NAMES for item in metrics):
        raise ValueError("请选择有效的 DeepEval 指标")
    config["metrics"] = list(dict.fromkeys(metrics))
    config["repeat"] = int(config.get("repeat", 1))
    if not 1 <= config["repeat"] <= 5:
        raise ValueError("重复次数必须为 1 到 5")
    config["timeout_seconds"] = float(config.get("timeout_seconds", 180))
    config["settle_seconds"] = float(config.get("settle_seconds", 0))
    if not 1 <= config["timeout_seconds"] <= 600 or not 0 <= config["settle_seconds"] <= 300:
        raise ValueError("请求超时需为 1 到 600 秒，后台采样等待需为 0 到 300 秒")
    threshold = float(config.get("threshold", 0.8))
    if not 0 <= threshold <= 1:
        raise ValueError("指标阈值必须在 0 到 1 之间")
    config["threshold"] = threshold
    if not isinstance(config.get("judge", {}), dict):
        raise ValueError("judge 必须是裁判配置对象")
    secrets = {"api_key": str(config.get("judge", {}).get("api_key") or os.environ.get("EVAL_JUDGE_API_KEY", ""))}
    judge = config.setdefault("judge", {})
    judge.pop("api_key", None)
    judge.setdefault("kind", "linkagent" if config["mode"] == "memory_adapter" else "external")
    if judge["kind"] not in {"linkagent", "external"}:
        raise ValueError("评分模型来源无效")
    if any(item != "fact" for item in metrics):
        if judge["kind"] == "external":
            judge["model"] = nonempty(judge.get("model"), "裁判模型名称", 200)
            judge["base_url"] = validate_url(judge.get("base_url", "https://api.openai.com/v1"))
            if not secrets["api_key"]:
                raise ValueError("模型评分需要填写裁判 API Key，或设置 EVAL_JUDGE_API_KEY")
        else:
            config["target_url"] = validate_url(config.get("target_url", "")).removesuffix("/api")
            judge["model"] = "linkagent-configured-reader"
        if not config.get("allow_model_calls"):
            raise ValueError("请先勾选允许本次模型评分调用")
    if config["mode"] == "recorded":
        missing = [case["id"] for case in dataset["cases"] if not isinstance(case.get("actual_output"), str) or not case["actual_output"].strip()]
        if missing:
            raise ValueError("录制结果评分缺少 actual_output：" + "、".join(missing[:6]))
    else:
        if dataset["source"] == "longmemeval" and config["mode"] == "live":
            raise ValueError("官方历史不能通过重新生成助手消息改写。请先用专用历史接入适配生成 hypothesis，再导入评分")
        benchmark = dataset.get("benchmark") or {}
        verified_official = (dataset["source"] == "longmemeval" and benchmark.get("verified_dataset_hash") == dataset_digest(dataset))
        if dataset["status"] != "approved" and not (config["mode"] == "memory_adapter" and verified_official):
            raise ValueError("真实接口回放前，请先审阅数据并把状态改为 approved")
        if not config.get("isolated_target") or not config.get("allow_model_calls"):
            raise ValueError("真实回放需要确认目标为独立测试实例，并允许产生模型调用")
        config["target_url"] = validate_url(config.get("target_url", "")).removesuffix("/api")
        if config.get("execution_mode", "REACT") not in {"AUTO", "REACT", "PLAN_EXECUTE", "MULTI_AGENT"}:
            raise ValueError("Agent 执行模式不合法")
        if config["mode"] == "memory_adapter":
            config.setdefault("memory_strategy", "long_term")
            if config["memory_strategy"] not in {"long_term", "summary", "summary_original", "full_history"}:
                raise ValueError("记忆策略只能选择长期记忆、摘要压缩、摘要原文对照或完整历史对照")
            config["job_timeout_seconds"] = float(config.get("job_timeout_seconds", 1800))
            if not 1 <= config["job_timeout_seconds"] <= 7200:
                raise ValueError("单题等待时间需为 1 到 7200 秒")
    return config, secrets


def validate_url(value: str) -> str:
    url = nonempty(value, "接口地址", 2000).rstrip("/")
    parts = urllib.parse.urlsplit(url)
    if parts.scheme not in {"http", "https"} or not parts.netloc or parts.username or parts.password or parts.query or parts.fragment:
        raise ValueError("接口地址必须是 http(s) 地址，不能把密钥或查询参数放在地址里")
    return url


class Store:
    def __init__(self, directory: Path):
        self.directory = directory.resolve()
        self.lock = threading.RLock()
        for name in ["datasets", "runs"]:
            (self.directory / name).mkdir(parents=True, exist_ok=True)
        # 重启后不能把已经不存在的后台线程继续显示为运行中。
        for run in self.list("runs"):
            if run["status"] not in TERMINAL:
                run["status"] = "interrupted"
                run["error"] = "本地工具已重启；此次运行未完成"
                self.write("runs", run["id"], run)

    def path(self, kind: str, identifier: str) -> Path:
        if kind not in {"datasets", "runs"} or not re.fullmatch(r"[a-zA-Z0-9_-]{1,100}", identifier):
            raise ValueError("记录 ID 不合法")
        return self.directory / kind / (identifier + ".json")

    def write(self, kind: str, identifier: str, value: dict) -> dict:
        with self.lock:
            path = self.path(kind, identifier)
            temporary = path.with_suffix(".tmp")
            temporary.write_text(json.dumps(value, ensure_ascii=False, indent=2, allow_nan=False), encoding="utf-8")
            temporary.replace(path)
        return value

    def read(self, kind: str, identifier: str) -> dict:
        with self.lock:
            return json.loads(self.path(kind, identifier).read_text(encoding="utf-8"))

    def list(self, kind: str) -> list[dict]:
        with self.lock:
            result = [json.loads(path.read_text(encoding="utf-8")) for path in (self.directory / kind).glob("*.json")]
        return sorted(result, key=lambda item: item.get("created_at", ""), reverse=True)

    def save_dataset(self, value: dict, identifier: str | None = None) -> dict:
        dataset = normalize_dataset(value)
        record = {"id": identifier or uuid.uuid4().hex, "created_at": utc_now(), "dataset": dataset, "hash": dataset_digest(dataset)}
        return self.write("datasets", record["id"], record)

    def subset_dataset(self, identifier: str, limit: int) -> dict:
        original = self.read("datasets", identifier)
        if isinstance(limit, bool) or not isinstance(limit, int) or not 1 <= limit <= 500:
            raise ValueError("选题数量需为 1 到 500 的整数")
        dataset = copy.deepcopy(original["dataset"])
        if len(dataset["cases"]) <= limit:
            return original
        full_count = len(dataset["cases"])
        dataset["cases"] = dataset["cases"][:limit]
        dataset["name"] = f"LongMemEval · oracle · 连通验证 {limit}/{full_count} 题" if dataset["source"] == "longmemeval" else f"{dataset['name']} · 固定前 {limit} 题"
        selection = {"parent_hash": original["hash"], "selection": f"first_{limit}", "full_count": full_count,
                     "selected_ids": [case["id"] for case in dataset["cases"]], "subset": True}
        if dataset.get("benchmark"):
            dataset["benchmark"].update(selection)
            if original["dataset"]["benchmark"].get("verified_dataset_hash") == original["hash"]:
                dataset["benchmark"]["verified_dataset_hash"] = dataset_digest(dataset)
            else:
                dataset["benchmark"].pop("verified_dataset_hash", None)
        dataset["selection"] = selection
        fingerprint = dataset_digest(dataset)
        for record in self.list("datasets"):
            if record["hash"] == fingerprint and record["dataset"].get("selection") == selection:
                return record
        return self.save_dataset(dataset)


def request_json(url: str, timeout: float = 15) -> Any:
    with urllib.request.urlopen(urllib.request.Request(url, headers={"Accept": "application/json"}), timeout=timeout) as response:
        return json.load(response)


def sse_events(response):
    event, data = "message", []
    for raw_line in response:
        line = raw_line.decode("utf-8").rstrip("\r\n")
        if not line:
            if data:
                yield event, "\n".join(data)
            event, data = "message", []
        elif line.startswith("event:"):
            event = line[6:].lstrip(" ")
        elif line.startswith("data:"):
            data.append(line[5:].removeprefix(" "))
    if data:
        yield event, "\n".join(data)


def wait_cancelable(seconds: float, cancelled: threading.Event):
    if cancelled.wait(seconds):
        raise Cancelled()


def live_answer(case: dict, config: dict, run_id: str, cancelled: threading.Event) -> dict:
    target = config["target_url"]
    user_id = "eval-" + digest([run_id, case["id"]])[:24]
    turns: list[dict] = []
    compressions: list[dict] = []
    sessions: list[str] = []

    def send(message: str, session_id: str) -> str:
        if cancelled.is_set():
            raise Cancelled()
        payload = {"sessionId": session_id, "userId": user_id, "message": message, "executionMode": config.get("execution_mode", "REACT")}
        request = urllib.request.Request(target + "/api/agent/chat/stream", data=json.dumps(payload, ensure_ascii=False).encode(), headers={"Content-Type": "application/json", "Accept": "text/event-stream"})
        fragments: list[str] = []
        done = False
        with urllib.request.urlopen(request, timeout=config["timeout_seconds"]) as response:
            for event, text in sse_events(response):
                if cancelled.is_set():
                    raise Cancelled()
                if event == "token":
                    fragments.append(text)
                elif event == "context_compressed":
                    compressions.append(json.loads(text))
                elif event == "error":
                    try:
                        detail = json.loads(text).get("message", text)
                    except ValueError:
                        detail = text
                    raise RuntimeError("LinkAgent 返回错误：" + str(detail))
                elif event == "done":
                    done = True
        if not done:
            raise RuntimeError("SSE 在 done 事件前结束，不能当作完整回答")
        answer = "".join(fragments).strip()
        if not answer:
            raise RuntimeError("LinkAgent 没有返回回答正文")
        turns.extend([{"role": "user", "content": message}, {"role": "assistant", "content": answer}])
        return answer

    for session in case["sessions"]:
        session_id = uuid.uuid4().hex
        sessions.append(session_id)
        for turn in session["turns"]:
            if turn["role"] == "user":
                send(turn["content"], session_id)
        if config["settle_seconds"]:
            wait_cancelable(config["settle_seconds"], cancelled)
    probe_session = sessions[-1] if sessions and case["probe_session"] == "last" else uuid.uuid4().hex
    if probe_session not in sessions:
        sessions.append(probe_session)
    answer = send(case["query"], probe_session)
    if config["settle_seconds"]:
        wait_cancelable(config["settle_seconds"], cancelled)
    try:
        memories = request_json(target + "/api/memory/long-term/users/" + urllib.parse.quote(user_id), min(15, config["timeout_seconds"]))
        memory_error = None
    except Exception as error:
        memories, memory_error = None, str(error)
    return {"actual_output": answer, "turns": turns, "memories": memories, "memory_error": memory_error,
            "user_id": user_id, "session_ids": sessions, "compressions": compressions}


def recorded_answer(case: dict) -> dict:
    turns = [copy.deepcopy(turn) for session in case["sessions"] for turn in session["turns"]]
    turns += [{"role": "user", "content": case["query"]}, {"role": "assistant", "content": case["actual_output"]}]
    return {"actual_output": case["actual_output"], "turns": turns, "memories": case.get("memories"), "compressions": [], "usage": case.get("usage")}


def evaluate_metrics(case: dict, answer: dict, config: dict, secrets: dict, cancelled: threading.Event) -> tuple[list[dict], dict]:
    from deepeval.metrics import BaseMetric, GEval, KnowledgeRetentionMetric
    from deepeval.test_case import ConversationalTestCase, LLMTestCase, SingleTurnParams, Turn
    from deepeval.models import DeepEvalBaseLLM

    class FactMetric(BaseMetric):
        def __init__(self):
            self.threshold, self.async_mode = 1.0, False

        def measure(self, test_case, *args, **kwargs):
            try:
                if case["assertion"] == "json":
                    # 结构化值逐项精确比较，避免把包含否定词的自由文本误判为记住了事实。
                    passed = canonical(parse_json(test_case.actual_output)) == canonical(parse_json(test_case.expected_output))
                else:
                    passed = normalize_text(test_case.actual_output) == normalize_text(test_case.expected_output)
                self.reason = "与标准答案一致" if passed else "与标准答案不同；自由文本同义表达可改用 G-Eval 复核"
            except (ValueError, TypeError) as error:
                passed, self.reason = False, "回答不是有效 JSON：" + str(error)
            self.score, self.success = float(passed), passed
            return self.score

        async def a_measure(self, test_case, *args, **kwargs):
            return self.measure(test_case)

        def is_successful(self):
            return self.success

        @property
        def __name__(self):
            return "事实核对"

    usage = {"calls": 0, "prompt_tokens": 0, "completion_tokens": 0, "missing_usage_calls": 0}

    class Judge(DeepEvalBaseLLM):
        def __init__(self):
            self.config = config["judge"]
            super().__init__(model_name=self.config["model"])

        def load_model(self):
            if self.config["kind"] == "linkagent":
                return None
            from openai import OpenAI
            return OpenAI(api_key=secrets["api_key"], base_url=self.config["base_url"], timeout=config["timeout_seconds"], max_retries=0)

        def generate(self, prompt, schema=None, **kwargs):
            if cancelled.is_set():
                raise Cancelled()
            if self.config["kind"] == "linkagent":
                from .linkagent_adapter import request
                response = request(config["target_url"] + "/api/evaluation/judge", {"prompt": prompt}, timeout=config["timeout_seconds"])
                reported = response.get("usage")
                usage["calls"] += 1
                if not reported or reported.get("prompt_tokens") is None or reported.get("completion_tokens") is None:
                    usage["missing_usage_calls"] += 1
                if reported:
                    usage["prompt_tokens"] += reported.get("prompt_tokens") or 0
                    usage["completion_tokens"] += reported.get("completion_tokens") or 0
                text = response.get("text")
                if not isinstance(text, str) or not text.strip():
                    raise RuntimeError("LinkAgent 评分接口未返回正文")
                if response.get("model"):
                    usage.setdefault("models", [])
                    if response["model"] not in usage["models"]:
                        usage["models"].append(response["model"])
                return schema.model_validate(parse_json(text)) if schema else text
            response = self.model.chat.completions.create(model=self.config["model"], messages=[{"role": "user", "content": prompt}], response_format={"type": "json_object"}, temperature=0)
            usage["calls"] += 1
            if response.usage is None:
                usage["missing_usage_calls"] += 1
            else:
                if response.usage.prompt_tokens is None or response.usage.completion_tokens is None:
                    usage["missing_usage_calls"] += 1
                usage["prompt_tokens"] += response.usage.prompt_tokens or 0
                usage["completion_tokens"] += response.usage.completion_tokens or 0
            text = response.choices[0].message.content or ""
            return schema.model_validate(parse_json(text)) if schema else text

        async def a_generate(self, prompt, schema=None, **kwargs):
            return await asyncio.to_thread(self.generate, prompt, schema, **kwargs)

        def get_model_name(self):
            return self.config["model"]

    single = LLMTestCase(input=case["query"], actual_output=answer["actual_output"], expected_output=case["expected_output"])
    judge = Judge() if any(item != "fact" for item in config["metrics"]) else None
    results = []
    for name in config["metrics"]:
        if cancelled.is_set():
            raise Cancelled()
        started = time.monotonic()
        try:
            if name == "fact":
                metric, test_case = FactMetric(), single
            elif name == "longmemeval":
                from .longmemeval_metric import LongMemEvalMetric
                metric, test_case = LongMemEvalMetric(case, judge), single
            elif name == "correctness":
                metric = GEval(name="答案正确性", criteria=SCORING_POLICY["correctness"], evaluation_steps=SCORING_POLICY["steps"], evaluation_params=[SingleTurnParams.ACTUAL_OUTPUT, SingleTurnParams.EXPECTED_OUTPUT], model=judge, threshold=config["threshold"], async_mode=False)
                test_case = single
            else:
                metric = KnowledgeRetentionMetric(model=judge, threshold=config["threshold"], async_mode=False)
                # DeepEval 4.3.0 的 Turn.role 只接受 user/assistant；工具调用轮（带 tool_call_id）和
                # tool 结果轮都不是对话双方，打分时过滤，运行结果里的原始 turns 仍保留全部字段供回看。
                dialog_turns = [turn for turn in answer["turns"]
                                if turn["role"] in {"user", "assistant"} and not turn.get("tool_call_id")]
                test_case = ConversationalTestCase(turns=[Turn(role=turn["role"], content=turn["content"]) for turn in dialog_turns])
            metric.measure(test_case)
            results.append({"id": name, "name": METRIC_NAMES[name], "score": metric.score, "threshold": metric.threshold,
                            "passed": bool(metric.is_successful()), "reason": metric.reason, "seconds": round(time.monotonic() - started, 3), "status": "scored"})
        except Cancelled:
            raise
        except Exception as error:
            results.append({"id": name, "name": METRIC_NAMES[name], "score": None, "passed": False, "status": "error", "reason": str(error), "seconds": round(time.monotonic() - started, 3)})
    return results, usage


def summarize(run: dict) -> dict:
    rows = run.get("results", [])
    scored = [row for row in rows if row["status"] in {"passed", "failed"}]
    passed = sum(row["status"] == "passed" for row in rows)
    return {"total": run["total"], "finished": len(rows), "passed": passed,
            "failed": sum(row["status"] == "failed" for row in rows), "errors": sum(row["status"] == "error" for row in rows),
            "pass_rate": passed / run["total"] if run["total"] else None,
            "metric_means": {key: sum(values) / len(values) for key in METRIC_NAMES
                             if (values := [metric["score"] for row in rows for metric in row.get("metrics", []) if metric["id"] == key and metric.get("score") is not None])},
            "scored": len(scored), "judge_tokens": sum(row.get("judge_usage", {}).get("prompt_tokens", 0) + row.get("judge_usage", {}).get("completion_tokens", 0) for row in rows),
            "judge_missing_usage_calls": sum(row.get("judge_usage", {}).get("missing_usage_calls", 0) for row in rows)}


def aggregate_system_usage(run: dict) -> dict | None:
    values = [row["system_usage"] for row in run["results"] if isinstance(row.get("system_usage"), dict)]
    if not values:
        return None

    def known_sum(items, key):
        known = [item[key] for item in items if isinstance(item.get(key), (int, float))]
        return sum(known) if known else None

    result = {key: known_sum(values, key) for key in ["prompt_tokens", "completion_tokens", "call_count", "missing_usage_calls"]}
    result.update(scope="case_pipeline", case_count=len(values), expected_cases=run["total"],
                  complete=len(values) == run["total"] and all(item.get("complete") is True for item in values)
                  and not any(item.get("missing_usage_calls") for item in values))
    stages = {}
    for name in {name for item in values for name in (item.get("stages") or {})}:
        entries = [item["stages"][name] for item in values if isinstance((item.get("stages") or {}).get(name), dict)]
        stages[name] = {key: known_sum(entries, key) for key in ["prompt_tokens", "completion_tokens", "call_count"]}
    result["stages"] = stages
    return result


class Runner:
    def __init__(self, store: Store):
        self.store = store
        self.executor = ThreadPoolExecutor(max_workers=1, thread_name_prefix="deepeval-local")
        self.lock = threading.Lock()
        self.active: str | None = None
        self.cancels: dict[str, threading.Event] = {}

    def start(self, dataset_record: dict, raw_config: dict) -> dict:
        config, secrets = validate_config(raw_config, dataset_record["dataset"])
        if config["mode"] == "memory_adapter" or (config["judge"]["kind"] == "linkagent" and any(item != "fact" for item in config["metrics"])):
            from .linkagent_adapter import check_target
            checked = check_target(config["target_url"])
            if not checked["available"]:
                raise ValueError(checked["message"])
            config["target_info"] = checked["target"]
            if config["judge"]["kind"] == "linkagent":
                config["judge"]["model"] = checked["target"].get("judge_model") or checked["target"].get("model") or "linkagent-configured-reader"
        with self.lock:
            if self.active is not None:
                raise ValueError("已有任务在运行，请先结束当前任务，避免测试状态互相污染")
            identifier = uuid.uuid4().hex
            cancelled = threading.Event()
            run = {"id": identifier, "label": config["label"], "created_at": utc_now(), "status": "queued", "config": config,
                   "dataset": copy.deepcopy(dataset_record["dataset"]), "dataset_hash": dataset_record["hash"],
                   "total": len(dataset_record["dataset"]["cases"]) * config["repeat"], "results": [], "progress": "等待开始",
                   "framework": {"name": "DeepEval", "version": importlib.metadata.version("deepeval")},
                   "scoring_policy": copy.deepcopy(SCORING_POLICY),
                   "system_usage": None, "usage_note": "未采集系统用量；裁判 token 不代表 LinkAgent token"}
            self.store.write("runs", identifier, run)
            self.active, self.cancels[identifier] = identifier, cancelled
            self.executor.submit(self._run, run, secrets, cancelled)
        return self.store.read("runs", identifier)

    def cancel(self, identifier: str) -> dict:
        event = self.cancels.get(identifier)
        run = self.store.read("runs", identifier)
        if event and run["status"] not in TERMINAL:
            event.set()
            run["cancel_requested"] = True
        return run

    def _run(self, run: dict, secrets: dict, cancelled: threading.Event):
        started = time.monotonic()
        usage_cursor = None
        try:
            run["status"] = "running"
            self.store.write("runs", run["id"], run)
            if run["config"]["mode"] == "live" and run["config"].get("collect_usage"):
                try:
                    first = request_json(run["config"]["target_url"] + "/api/llm-usage/calls?page=1&pageSize=1")
                    usage_cursor = max([int(item["id"]) for item in first.get("items", [])] or [0])
                except Exception as error:
                    run["usage_note"] = "无法读取用量起点：" + str(error)
            for repetition in range(1, run["config"]["repeat"] + 1):
                for case in run["dataset"]["cases"]:
                    if cancelled.is_set():
                        raise Cancelled()
                    run["progress"] = f"第 {repetition} 轮 · {case['name']}"
                    self.store.write("runs", run["id"], run)
                    case_started = time.monotonic()
                    row = {"case_id": case["id"], "name": case["name"], "category": case["category"], "repetition": repetition,
                           "query": case["query"], "expected_output": case["expected_output"]}
                    try:
                        def progress(message):
                            value = f"第 {repetition} 轮 · {case['name']} · {message}"
                            if run["progress"] != value:
                                run["progress"] = value
                                self.store.write("runs", run["id"], run)
                        if run["config"]["mode"] == "memory_adapter":
                            from .linkagent_adapter import memory_adapter_answer
                            answer = memory_adapter_answer(case, run["config"], run["id"] + str(repetition), cancelled, progress)
                        elif run["config"]["mode"] == "recorded":
                            answer = recorded_answer(case)
                        else:
                            answer = live_answer(case, run["config"], run["id"] + str(repetition), cancelled)
                        row.update(answer)
                        metrics, judge_usage = evaluate_metrics(case, answer, run["config"], secrets, cancelled)
                        row.update({"metrics": metrics, "judge_usage": judge_usage, "status": "error" if any(metric["status"] == "error" for metric in metrics) else "passed" if all(metric["passed"] for metric in metrics) else "failed"})
                        if isinstance(row.get("cleanup"), dict) and row["cleanup"].get("cleaned") is False:
                            row.update(status="error", error="评分已保留，但目标测试数据清理未完成，请查看清理详情")
                    except Cancelled as error:
                        row.update(getattr(error, "evaluation_details", {}))
                        row.update(status="cancelled", metrics=[], seconds=round(time.monotonic() - case_started, 3))
                        run["results"].append(row)
                        raise
                    except Exception as error:
                        row.update(getattr(error, "evaluation_details", {}))
                        row.update({"status": "error", "error": str(error), "metrics": []})
                    row["seconds"] = round(time.monotonic() - case_started, 3)
                    run["results"].append(row)
                    run["summary"] = summarize(run)
                    self.store.write("runs", run["id"], run)
            run["status"], run["progress"] = "completed", "评测完成"
        except Cancelled:
            run["status"], run["progress"] = "cancelled", "已停止后续请求；已发生的模型调用仍可能计费"
        except Exception as error:
            run["status"], run["error"] = "failed", str(error)
        finally:
            if run["config"]["mode"] == "memory_adapter":
                run["system_usage"] = aggregate_system_usage(run)
                run["usage_note"] = "逐题由隔离实例回传，评分模型开销单列。用量缺失或处理未完整结束时，不能据此断言节省 token。"
            if usage_cursor is not None:
                self._capture_usage(run, usage_cursor)
            run["finished_at"] = utc_now()
            run["seconds"] = round(time.monotonic() - started, 3)
            run["summary"] = summarize(run)
            self.store.write("runs", run["id"], run)
            secrets.clear()
            with self.lock:
                self.active = None
                self.cancels.pop(run["id"], None)

    def _capture_usage(self, run: dict, cursor: int):
        try:
            calls = []
            complete = False
            for page in range(1, 101):
                data = request_json(run["config"]["target_url"] + f"/api/llm-usage/calls?page={page}&pageSize=100")
                items = data.get("items", [])
                calls.extend(item for item in items if int(item["id"]) > cursor)
                if len(items) < 100 or any(int(item["id"]) <= cursor for item in items):
                    complete = True
                    break
            if not complete:
                raise RuntimeError("日志超过采样上限，不能汇总为完整窗口用量")
            run["system_usage"] = {
                "scope": "observed_window", "call_count": len(calls),
                "prompt_tokens": sum(item.get("promptTokens") or 0 for item in calls),
                "completion_tokens": sum(item.get("completionTokens") or 0 for item in calls),
                "missing_usage_calls": sum(item.get("promptTokens") is None or item.get("completionTokens") is None for item in calls if item.get("modelCategory") == "TEXT"),
                "calls": calls,
            }
            run["usage_note"] = "独立实例在本次运行窗口中的日志。后台任务可能尚未结束；不能当作全部记忆维护开销。向量化与 TEXT 需按分类查看。"
        except Exception as error:
            run["usage_note"] = "系统用量采集失败：" + str(error)

    def close(self):
        with self.lock:
            events = list(self.cancels.values())
        for event in events:
            event.set()
        self.executor.shutdown(wait=False, cancel_futures=True)


def compare_runs(left: dict, right: dict) -> dict:
    metric_config = lambda run: {key: run["config"].get(key) for key in ["metrics", "threshold", "judge", "mode", "repeat"]}
    if left["status"] != "completed" or right["status"] != "completed":
        raise ValueError("只有完整结束的运行可以作为回归对照")
    if left["dataset_hash"] != right["dataset_hash"]:
        raise ValueError("数据集快照不同，请固定同一数据集后再做回归比较")
    if metric_config(left) != metric_config(right):
        raise ValueError("评分指标、裁判、阈值、模式或重复次数不同，不能直接比较")
    if left["framework"] != right["framework"]:
        raise ValueError("DeepEval 版本不同，需单独标注框架变化后重新建立基线")
    if left.get("scoring_policy") != right.get("scoring_policy"):
        raise ValueError("评分规则版本不同，需要重新建立基线")
    left_model = (left["config"].get("target_info") or {}).get("answer_model")
    right_model = (right["config"].get("target_info") or {}).get("answer_model")
    if left_model and right_model and left_model != right_model:
        raise ValueError("被测回答模型不同，不能把模型变化解释为记忆策略优化")
    left_actual = {row["actual_model"] for row in left["results"] if row.get("actual_model")}
    right_actual = {row["actual_model"] for row in right["results"] if row.get("actual_model")}
    if left_actual and right_actual and left_actual != right_actual:
        raise ValueError("实际回答模型发生变化，需先排除模型回退带来的影响")
    left_judges = {model for row in left["results"] for model in row.get("judge_usage", {}).get("models", [])}
    right_judges = {model for row in right["results"] for model in row.get("judge_usage", {}).get("models", [])}
    if left_judges and right_judges and left_judges != right_judges:
        raise ValueError("实际评分模型发生变化，需要先固定评分条件")
    previous = {(row["case_id"], row["repetition"]): row for row in left["results"]}
    changes = []
    for row in right["results"]:
        before = previous.get((row["case_id"], row["repetition"]))
        if before is None:
            continue
        a = {metric["id"]: metric.get("score") for metric in before.get("metrics", [])}
        b = {metric["id"]: metric.get("score") for metric in row.get("metrics", [])}
        changes.append({"case_id": row["case_id"], "name": row["name"], "repetition": row["repetition"],
                        "before": before["status"], "after": row["status"],
                        "regressed": before["status"] == "passed" and row["status"] != "passed",
                        "improved": before["status"] != "passed" and row["status"] == "passed",
                        "deltas": {key: b[key] - a[key] for key in a.keys() & b.keys() if a[key] is not None and b[key] is not None}})
    def system_tokens(run):
        usage = run.get("system_usage") or {}
        if usage.get("complete") is True and all(isinstance(usage.get(key), (int, float)) for key in ["prompt_tokens", "completion_tokens"]):
            return usage["prompt_tokens"] + usage["completion_tokens"]
        return None
    baseline_tokens, candidate_tokens = system_tokens(left), system_tokens(right)
    return {"baseline": left["id"], "candidate": right["id"], "regressions": sum(row["regressed"] for row in changes),
            "improvements": sum(row["improved"] for row in changes), "changes": changes,
            "baseline_usage_complete": baseline_tokens is not None, "candidate_usage_complete": candidate_tokens is not None,
            "system_tokens_delta": candidate_tokens - baseline_tokens if baseline_tokens is not None and candidate_tokens is not None else None,
            "pass_rate_delta": right["summary"]["pass_rate"] - left["summary"]["pass_rate"]}


def main():
    parser = argparse.ArgumentParser(description="与本地 GUI 共用的 DeepEval 回归入口")
    parser.add_argument("--dataset", type=Path, required=True)
    parser.add_argument("--config", type=Path, required=True)
    parser.add_argument("--data-dir", type=Path, default=DEFAULT_DATA_ROOT)
    arguments = parser.parse_args()
    store = Store(arguments.data_dir)
    runner = Runner(store)
    try:
        dataset = load_dataset_text(arguments.dataset.read_text(encoding="utf-8-sig"))
        if dataset["source"] == "longmemeval":
            from .benchmarks import read_official_dataset
            try:
                dataset = read_official_dataset(arguments.dataset)
            except ValueError:
                # 改编集和已有回答文件沿用自身状态，不冒用完整官方下载文件的核验标记。
                pass
        record = store.save_dataset(dataset)
        run = runner.start(record, json.loads(arguments.config.read_text(encoding="utf-8-sig")))
        while run["status"] not in TERMINAL:
            time.sleep(0.2)
            run = store.read("runs", run["id"])
        print(json.dumps({"run_id": run["id"], "status": run["status"], "summary": run.get("summary"), "error": run.get("error")}, ensure_ascii=False, indent=2))
        raise SystemExit(0 if run["status"] == "completed" and run["summary"]["passed"] == run["total"] else 1)
    finally:
        runner.close()


if __name__ == "__main__":
    main()
