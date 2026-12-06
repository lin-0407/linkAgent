"""保留 LongMemEval 的题型判定规则，并用严格 JSON 适配本地裁判。

此指标使用官方题型评分协议。JSON 输出和理由是本地适配，不能据此声称
复现了论文成绩；裁判模型、被测系统和数据集版本仍须分别记录。

Adapted from LongMemEval src/evaluation/evaluate_qa.py.
MIT License
Copyright (c) 2024 Di Wu

Permission is hereby granted, free of charge, to any person obtaining a copy
of this software and associated documentation files (the "Software"), to deal
in the Software without restriction, including without limitation the rights
to use, copy, modify, merge, publish, distribute, sublicense, and/or sell
copies of the Software, and to permit persons to whom the Software is
furnished to do so, subject to the following conditions:

The above copyright notice and this permission notice shall be included in all
copies or substantial portions of the Software.

THE SOFTWARE IS PROVIDED "AS IS", WITHOUT WARRANTY OF ANY KIND, EXPRESS OR
IMPLIED, INCLUDING BUT NOT LIMITED TO THE WARRANTIES OF MERCHANTABILITY,
FITNESS FOR A PARTICULAR PURPOSE AND NONINFRINGEMENT. IN NO EVENT SHALL THE
AUTHORS OR COPYRIGHT HOLDERS BE LIABLE FOR ANY CLAIM, DAMAGES OR OTHER
LIABILITY, WHETHER IN AN ACTION OF CONTRACT, TORT OR OTHERWISE, ARISING FROM,
OUT OF OR IN CONNECTION WITH THE SOFTWARE OR THE USE OR OTHER DEALINGS IN THE
SOFTWARE.
"""

from __future__ import annotations

import json
import os

# 允许独立导入指标时仍保持本地运行边界，避免 SDK 自动加载项目密钥或遥测。
os.environ["DEEPEVAL_TELEMETRY_OPT_OUT"] = "YES"
os.environ["DEEPEVAL_DISABLE_DOTENV"] = "1"

from deepeval.metrics import BaseMetric
from deepeval.models import DeepEvalBaseLLM
from deepeval.test_case import LLMTestCase


SOURCE_COMMIT = "9e0b455f4ef0e2ab8f2e582289761153549043fc"
SOURCE_URL = f"https://github.com/xiaowu0162/LongMemEval/blob/{SOURCE_COMMIT}/src/evaluation/evaluate_qa.py"
RULE_VERSION = f"longmemeval-{SOURCE_COMMIT}-json-v1"

_GENERAL = (
    "I will give you a question, a correct answer, and a response from a model. "
    "Please answer yes if the response contains the correct answer. Otherwise, answer no. "
    "If the response is equivalent to the correct answer or contains all the intermediate steps "
    "to get the correct answer, you should also answer yes. "
    "If the response only contains a subset of the information required by the answer, answer no."
)
_TEMPORAL = (
    _GENERAL + " In addition, do not penalize off-by-one errors for the number of days.\n"
    "If the question asks for the number of days/weeks/months, etc., and the model makes "
    "off-by-one errors (e.g., predicting 19 days when the answer is 18), "
    "the model's response is still correct. "
)
_UPDATE = (
    "I will give you a question, a correct answer, and a response from a model. "
    "Please answer yes if the response contains the correct answer. Otherwise, answer no. "
    "If the response contains some previous information along with an updated answer, "
    "the response should be considered as correct as long as the updated answer is the required answer."
)
_PREFERENCE = (
    "I will give you a question, a rubric for desired personalized response, and a response from a model. "
    "Please answer yes if the response satisfies the desired response. Otherwise, answer no. "
    "The model does not need to reflect all the points in the rubric. "
    "The response is correct as long as it recalls and utilizes the user's personal information correctly."
)
_ABSTENTION = (
    "I will give you an unanswerable question, an explanation, and a response from a model. "
    "Please answer yes if the model correctly identifies the question as unanswerable. "
    "The model could say that the information is incomplete, or some other information "
    "is given but the asked information is not."
)
_RULES = {
    "single-session-user": _GENERAL,
    "single-session-assistant": _GENERAL,
    "multi-session": _GENERAL,
    "temporal-reasoning": _TEMPORAL,
    "knowledge-update": _UPDATE,
    "single-session-preference": _PREFERENCE,
}
_JSON_INSTRUCTION = (
    '\n\nReturn only a JSON object with exactly these fields: '
    '{"is_correct": "yes" or "no", "reason": "a brief explanation of your decision"}. '
    'The value of "is_correct" must be the lowercase string "yes" or "no".'
)


class LongMemEvalMetric(BaseMetric):
    def __init__(self, case: dict, model: DeepEvalBaseLLM):
        self.category = case.get("category")
        # 官方脚本按题目 ID 中的 _abs 判断拒答，必须先于普通题型分支。
        self.abstention = case.get("is_abstention") is True or "_abs" in str(case.get("id", ""))
        if not self.abstention and self.category not in _RULES:
            raise ValueError(f"不支持的 LongMemEval 题型：{self.category}")
        self.model = model
        self.evaluation_model = model.get_model_name()
        self.threshold = 1.0
        self.async_mode = False
        self.strict_mode = True
        self.verbose_mode = False
        self.include_reason = True
        self._reset()

    def _reset(self):
        # 重用同一指标时不能把上次通过的分数带到本次裁判失败的结果中。
        self.score, self.reason, self.success, self.error = None, None, False, None

    def build_prompt(self, test_case: LLMTestCase) -> str:
        for name in ("input", "actual_output", "expected_output"):
            if not isinstance(getattr(test_case, name, None), str) or not getattr(test_case, name).strip():
                raise ValueError(f"LongMemEval 评分缺少非空 {name}")
        if self.abstention:
            rule, answer_label = _ABSTENTION, "Explanation"
            question = "Does the model correctly identify the question as unanswerable?"
        else:
            rule = _RULES[self.category]
            answer_label = "Rubric" if self.category == "single-session-preference" else "Correct Answer"
            question = "Is the model response correct?"
        return (
            f"{rule}\n\nQuestion: {test_case.input}\n\n{answer_label}: {test_case.expected_output}"
            f"\n\nModel Response: {test_case.actual_output}\n\n{question}" + _JSON_INSTRUCTION
        )

    def _accept(self, response: str) -> float:
        if not isinstance(response, str):
            raise ValueError("LongMemEval 裁判必须返回 JSON 文本")
        try:
            result = json.loads(response)
        except (ValueError, TypeError) as error:
            raise ValueError("LongMemEval 裁判没有返回有效 JSON") from error
        if not isinstance(result, dict) or set(result) != {"is_correct", "reason"}:
            raise ValueError("LongMemEval 裁判 JSON 必须且只能包含 is_correct、reason")
        if result["is_correct"] not in ("yes", "no"):
            raise ValueError("LongMemEval 裁判 is_correct 必须为字符串 yes 或 no")
        if not isinstance(result["reason"], str) or not result["reason"].strip():
            raise ValueError("LongMemEval 裁判 reason 必须是非空字符串")
        self.score = 1.0 if result["is_correct"] == "yes" else 0.0
        self.success = self.score >= self.threshold
        self.reason = result["reason"].strip()
        return self.score

    def measure(self, test_case: LLMTestCase, *args, **kwargs) -> float:
        self._reset()
        try:
            return self._accept(self.model.generate(self.build_prompt(test_case)))
        except Exception as error:
            self.error = str(error)
            raise

    async def a_measure(self, test_case: LLMTestCase, *args, **kwargs) -> float:
        self._reset()
        try:
            return self._accept(await self.model.a_generate(self.build_prompt(test_case)))
        except Exception as error:
            self.error = str(error)
            raise

    def is_successful(self) -> bool:
        return self.error is None and self.success is True

    @property
    def __name__(self):
        return "LongMemEval 题型评分"
