import unittest

from linkagent_renderer.quality import review_contract


def contract(subtitle=24, height=720, sentences=None):
    return {
        "video": {"width": 1280, "height": height, "fps": 30, "subtitleFontSize": subtitle},
        "tokens": {"fonts": {"subtitle": subtitle}},
        "scenes": [{"id": "s1", "sentences": sentences or []}],
    }


class QualityContractTest(unittest.TestCase):
    def test_flags_subtitle_below_floor(self):
        issues = review_contract(contract(subtitle=24))
        self.assertEqual(["text_below_floor"], [issue.code for issue in issues])
        self.assertEqual("error", issues[0].severity)

    def test_accepts_subtitle_at_floor(self):
        self.assertEqual([], review_contract(contract(subtitle=30)))

    def test_flags_reading_too_fast(self):
        issues = review_contract(contract(subtitle=30, sentences=[
            {"text": "这是一句非常非常长而且时间很短的旁白文案", "chars": 20,
             "startMs": 0, "endMs": 1000}]))
        self.assertEqual(["line_unread"], [issue.code for issue in issues])

    def test_accepts_comfortable_reading(self):
        self.assertEqual([], review_contract(contract(subtitle=30, sentences=[
            {"text": "服务端先检查这个编号是否处理过", "chars": 16,
             "startMs": 0, "endMs": 3000}]) ))

    def test_ignores_empty_sentences(self):
        self.assertEqual([], review_contract(contract(subtitle=30, sentences=[{"startMs": 0, "endMs": 0}]) ))


if __name__ == "__main__":
    unittest.main()
