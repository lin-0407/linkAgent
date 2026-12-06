"""验证评测协议接受 OpenAI/DeepSeek 原生工具协议：assistant 工具调用 + tool 结果成对，content 可为空。"""

import copy
import threading
import time

import pytest

from tools.evaluation.deepeval_gui.engine import TERMINAL, Runner, Store, evaluate_metrics, normalize_dataset

TOOL_RESULT = "镜号 014 | 6s | 近景 | 滨江天桥·手持 3 秒 | 口播：先看高光压制。" * 20
CALL_ID = "call_case-1-01-01"


def tool_call(call_id=CALL_ID, name="read_shotlist", arguments='project="手机夜景实拍对比", page=2', content=""):
    return {"role": "assistant", "content": content, "tool_call_id": call_id,
            "tool_name": name, "tool_arguments": arguments}


def tool_result(call_id=CALL_ID, name="read_shotlist", content=TOOL_RESULT):
    return {"role": "tool", "content": content, "tool_call_id": call_id, "tool_name": name}


def sample_case():
    return {
        "id": "tool-case-1",
        "name": "工具原生消息回放",
        "category": "summary/拍摄准备",
        "query": "这期的拍摄地点定在哪？",
        "expected_output": "滨江天桥",
        "actual_output": "滨江天桥",
        "sessions": [{"id": "session-1", "date": "2026-10-10T20:00:00", "turns": [
            {"role": "user", "content": "把分镜表第二段拉出来，顺便核对下拍摄地点。"},
            tool_call(),
            tool_result(),
            {"role": "assistant", "content": "分镜表第二段和拍摄地点都核对完了，地点是滨江天桥。"},
            {"role": "user", "content": "好，那按这个继续。"},
        ]}],
        "probe_session": "last",
    }


def load(case):
    return normalize_dataset({"name": "tool 协议", "source": "custom", "cases": [case]})


def test_normalize_dataset_accepts_native_tool_pair_and_keeps_fields():
    turns = load(sample_case())["cases"][0]["sessions"][0]["turns"]
    assert [turn["role"] for turn in turns] == ["user", "assistant", "tool", "assistant", "user"]
    call, result = turns[1], turns[2]
    assert call["content"] == "" and call["tool_call_id"] == CALL_ID
    assert call["tool_name"] == "read_shotlist" and call["tool_arguments"].startswith("project=")
    assert result["tool_call_id"] == CALL_ID and result["tool_name"] == "read_shotlist"
    assert result["content"] == TOOL_RESULT
    # 最终回答是普通 assistant 轮：content 非空且不带 tool_call_id。
    assert turns[3]["content"] and "tool_call_id" not in turns[3]


def test_normalize_dataset_rejects_empty_assistant_without_tool_call_id():
    bad = sample_case()
    bad["sessions"][0]["turns"][1] = {"role": "assistant", "content": ""}
    with pytest.raises(ValueError, match="对话内容"):
        load(bad)


def test_normalize_dataset_requires_tool_call_pair():
    # tool 结果缺 tool_call_id
    bad = sample_case()
    bad["sessions"][0]["turns"][2] = {"role": "tool", "content": TOOL_RESULT}
    with pytest.raises(ValueError, match="tool_call_id"):
        load(bad)
    # 有调用没有结果
    bad = sample_case()
    bad["sessions"][0]["turns"].pop(2)
    with pytest.raises(ValueError, match="一一配对"):
        load(bad)
    # id 对不上
    bad = sample_case()
    bad["sessions"][0]["turns"][2]["tool_call_id"] = "call-other"
    with pytest.raises(ValueError, match="没有对应"):
        load(bad)
    # 会话内重复的 tool_call_id
    bad = sample_case()
    turns = bad["sessions"][0]["turns"]
    turns[3:3] = [tool_call(), tool_result()]
    with pytest.raises(ValueError, match="重复"):
        load(bad)
    # tool 结果的工具名必须和调用一致
    bad = sample_case()
    bad["sessions"][0]["turns"][2]["tool_name"] = "write_script"
    with pytest.raises(ValueError, match="一致"):
        load(bad)
    # 未知角色仍要拒绝
    bad = sample_case()
    bad["sessions"][0]["turns"][1]["role"] = "system"
    with pytest.raises(ValueError, match="user、assistant 或 tool"):
        load(bad)


def test_normalize_dataset_limits_tool_fields():
    bad = sample_case()
    bad["sessions"][0]["turns"][1]["tool_call_id"] = "c" * 65
    with pytest.raises(ValueError, match="64"):
        load(bad)
    bad = sample_case()
    bad["sessions"][0]["turns"][1]["tool_arguments"] = "x" * 2001
    with pytest.raises(ValueError, match="2000"):
        load(bad)
    bad = sample_case()
    bad["sessions"][0]["turns"][1]["tool_name"] = "n" * 65
    with pytest.raises(ValueError, match="64"):
        load(bad)


def test_recorded_run_keeps_tool_call_pair_in_results(tmp_path):
    store = Store(tmp_path)
    runner = Runner(store)
    try:
        dataset = {"name": "tool 回放", "source": "custom", "status": "approved", "cases": [sample_case()]}
        run = runner.start(store.save_dataset(dataset), {"label": "tool 回放", "mode": "recorded", "metrics": ["fact"]})
        deadline = time.monotonic() + 10
        while time.monotonic() < deadline:
            run = store.read("runs", run["id"])
            if run["status"] in TERMINAL:
                break
            time.sleep(0.05)
        assert run["status"] == "completed", run
        row = run["results"][0]
        assert row["status"] == "passed"
        assert row["turns"][1] == tool_call()
        assert row["turns"][2] == tool_result()
    finally:
        runner.close()


def test_knowledge_retention_skips_tool_call_and_tool_turns(monkeypatch):
    """DeepEval 4.3.0 的 Turn.role 只接受 user/assistant，工具调用/结果轮在打分时过滤，原始 turns 不动。"""
    import deepeval.metrics as metrics_module
    import deepeval.models as models_module
    import deepeval.test_case as test_case_module

    captured = {}

    class FakeBaseMetric:
        pass

    class FakeGEval:
        def __init__(self, **kwargs):
            pass

    class FakeTurn:
        def __init__(self, role, content):
            self.role, self.content = role, content

    class FakeConversationalTestCase:
        def __init__(self, turns):
            captured["turns"] = turns

    class FakeLLMTestCase:
        def __init__(self, **kwargs):
            self.__dict__.update(kwargs)

    class FakeSingleTurnParams:
        ACTUAL_OUTPUT = "actual_output"
        EXPECTED_OUTPUT = "expected_output"

    class FakeDeepEvalBaseLLM:
        def __init__(self, model_name=None):
            self.model_name = model_name

    class FakeRetention:
        def __init__(self, **kwargs):
            self.score, self.threshold, self.reason = 0.5, kwargs.get("threshold"), "fixture"

        def measure(self, test_case):
            captured["measured"] = test_case

        def is_successful(self):
            return False

    monkeypatch.setattr(metrics_module, "BaseMetric", FakeBaseMetric)
    monkeypatch.setattr(metrics_module, "GEval", FakeGEval)
    monkeypatch.setattr(metrics_module, "KnowledgeRetentionMetric", FakeRetention)
    monkeypatch.setattr(test_case_module, "ConversationalTestCase", FakeConversationalTestCase)
    monkeypatch.setattr(test_case_module, "LLMTestCase", FakeLLMTestCase)
    monkeypatch.setattr(test_case_module, "SingleTurnParams", FakeSingleTurnParams)
    monkeypatch.setattr(test_case_module, "Turn", FakeTurn)
    monkeypatch.setattr(models_module, "DeepEvalBaseLLM", FakeDeepEvalBaseLLM)

    answer = {
        "actual_output": "滨江天桥",
        "turns": [
            {"role": "user", "content": "把分镜表第二段拉出来。"},
            tool_call(),
            tool_result(),
            {"role": "assistant", "content": "拉出来了，地点是滨江天桥。"},
            tool_call(call_id="call_case-1-01-02", name="search_project_chat"),
            tool_result(call_id="call_case-1-01-02", name="search_project_chat"),
            {"role": "user", "content": "好。"},
        ],
    }
    config = {"metrics": ["retention"], "threshold": 0.8, "timeout_seconds": 5,
              "judge": {"kind": "linkagent", "model": "fixture-reader"}}
    results, usage = evaluate_metrics(copy.deepcopy(sample_case()), answer, config, {"api_key": ""}, threading.Event())

    assert [(turn.role, turn.content) for turn in captured["turns"]] == [
        ("user", "把分镜表第二段拉出来。"),
        ("assistant", "拉出来了，地点是滨江天桥。"),
        ("user", "好。"),
    ]
    assert isinstance(captured["measured"], FakeConversationalTestCase)
    # 工具调用/结果轮仍留在原始运行结果里，供回看。
    assert len(answer["turns"]) == 7 and answer["turns"][1]["content"] == ""
    assert answer["turns"][1]["tool_call_id"] == CALL_ID
    assert results[0]["id"] == "retention" and results[0]["status"] == "scored"
    assert usage["calls"] == 0
