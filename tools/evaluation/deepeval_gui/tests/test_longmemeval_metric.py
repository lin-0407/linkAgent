"""只验证题型协议和严格解析，不把本地裁判替身当作真实模型效果。"""

import asyncio

import pytest
from tools.evaluation.deepeval_gui.longmemeval_metric import LongMemEvalMetric, RULE_VERSION, SOURCE_COMMIT, SOURCE_URL

from deepeval.models import DeepEvalBaseLLM
from deepeval.test_case import LLMTestCase


class LocalJudge(DeepEvalBaseLLM):
    def __init__(self, response=None):
        self.response = response or '{"is_correct":"yes","reason":"符合该题型规则"}'
        self.calls = []
        super().__init__(model="local-protocol-check")

    def load_model(self):
        return self

    def generate(self, prompt, **kwargs):
        self.calls.append(("sync", prompt))
        return self.response

    async def a_generate(self, prompt, **kwargs):
        self.calls.append(("async", prompt))
        return self.response

    def get_model_name(self):
        return "local-protocol-check"


def question(**overrides):
    return {"id": "official-id", "category": "single-session-user", **overrides}


def sample_case():
    return LLMTestCase(input="What is my preferred language?", expected_output="Go", actual_output="Previously Python; now Go.")


@pytest.mark.parametrize("category,expected_fragment,absent_fragment", [
    ("single-session-user", "only contains a subset", "off-by-one"),
    ("single-session-assistant", "only contains a subset", "off-by-one"),
    ("multi-session", "only contains a subset", "off-by-one"),
    ("temporal-reasoning", "do not penalize off-by-one", "previous information"),
    ("knowledge-update", "previous information along with an updated answer", "only contains a subset"),
    ("single-session-preference", "does not need to reflect all the points", "Correct Answer:"),
])
def test_official_category_rule_and_single_sync_call(category, expected_fragment, absent_fragment):
    judge = LocalJudge()
    metric = LongMemEvalMetric(question(category=category), judge)
    assert metric.measure(sample_case()) == 1.0
    assert metric.is_successful() is True
    assert metric.reason == "符合该题型规则"
    assert metric.threshold == 1.0
    assert metric.__name__ == "LongMemEval 题型评分"
    assert len(judge.calls) == 1
    prompt = judge.calls[0][1]
    assert expected_fragment in prompt
    assert absent_fragment not in prompt
    assert "Previously Python; now Go." in prompt
    assert '"is_correct"' in prompt
    assert "Answer yes or no only." not in prompt
    if category == "single-session-preference":
        assert "Rubric: Go" in prompt
    else:
        assert "Correct Answer: Go" in prompt


@pytest.mark.parametrize("case", [
    question(id="q_abs_1", category="temporal-reasoning"),
    question(is_abstention=True, category="knowledge-update"),
    question(id="q_abs", category="unknown-category"),
])
def test_abstention_takes_priority_over_category(case):
    judge = LocalJudge()
    metric = LongMemEvalMetric(case, judge)
    metric.measure(sample_case())
    prompt = judge.calls[0][1]
    assert "identifies the question as unanswerable" in prompt
    assert "Explanation: Go" in prompt
    assert "off-by-one" not in prompt
    assert "updated answer" not in prompt
    assert "Correct Answer:" not in prompt


def test_async_calls_async_model_once_and_preserves_negative_verdict():
    judge = LocalJudge('{"is_correct":"no","reason":"答案缺少一个必要事实"}')
    metric = LongMemEvalMetric(question(), judge)
    assert asyncio.run(metric.a_measure(sample_case())) == 0.0
    assert metric.is_successful() is False
    assert metric.reason == "答案缺少一个必要事实"
    assert len(judge.calls) == 1
    assert judge.calls[0][0] == "async"


@pytest.mark.parametrize("response", [
    "yes", "not-json", '[]', '{"is_correct":true,"reason":"boolean"}',
    '{"is_correct":"maybe","reason":"unknown"}',
    '{"is_correct":"Yes","reason":"wrong case"}',
    '{"is_correct":"yes"}',
    '{"is_correct":"no","reason":" "}',
    '{"is_correct":"yes","reason":"yes","unexpected":"extra"}',
    '{"label":"yes","reason":"wrong key"}',
])
def test_invalid_verdict_errors_instead_of_silently_scoring(response):
    judge = LocalJudge()
    metric = LongMemEvalMetric(question(), judge)
    assert metric.measure(sample_case()) == 1.0
    judge.response = response
    with pytest.raises(ValueError, match="LongMemEval 裁判"):
        metric.measure(sample_case())
    assert metric.score is None
    assert metric.is_successful() is False
    assert metric.error
    assert len(judge.calls) == 2


def test_unsupported_category_fails_before_model_call():
    judge = LocalJudge()
    with pytest.raises(ValueError, match="不支持的 LongMemEval 题型"):
        LongMemEvalMetric(question(category="invented"), judge)
    assert judge.calls == []


def test_missing_reference_fails_before_model_call():
    judge = LocalJudge()
    metric = LongMemEvalMetric(question(), judge)
    missing_reference = LLMTestCase(input="question", actual_output="answer")
    with pytest.raises(ValueError, match="expected_output"):
        metric.measure(missing_reference)
    assert metric.score is None
    assert metric.is_successful() is False
    assert judge.calls == []


def test_rule_version_records_pinned_source_and_transport_difference():
    assert SOURCE_COMMIT == "9e0b455f4ef0e2ab8f2e582289761153549043fc"
    assert SOURCE_COMMIT in SOURCE_URL
    assert SOURCE_COMMIT in RULE_VERSION
    assert RULE_VERSION.endswith("-json-v1")
