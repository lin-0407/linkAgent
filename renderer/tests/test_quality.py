import unittest

from linkagent_renderer.quality import _scene_of, contract_of, review_contract


def contract(subtitle=24, height=720, sentences=None):
    return {
        "video": {"width": 1280, "height": height, "fps": 30, "subtitleFontSize": subtitle},
        "tokens": {"fonts": {"subtitle": subtitle}},
        "scenes": [{"id": "s1", "sentences": sentences or []}],
    }


class SceneLookupTest(unittest.TestCase):
    """死镜头必须能报到具体一幕，否则用户只知道「某处停了 6 秒」。"""

    def contract(self):
        return {"scenes": [{"id": "s1", "startMs": 0, "endMs": 6000},
                           {"id": "s2", "startMs": 6000, "endMs": 18000}]}

    def test_maps_moment_to_scene(self):
        self.assertEqual("第 1 幕", _scene_of(self.contract(), 1200))
        self.assertEqual("第 2 幕", _scene_of(self.contract(), 12000))

    def test_returns_empty_when_contract_has_no_timing(self):
        self.assertEqual("", _scene_of({"scenes": [{"id": "s1"}]}, 1200))
        self.assertEqual("", _scene_of(None, 1200))


class FakeProject:
    """渲染工程的必要形状；只为验证契约折叠口径，不做真实渲染。"""

    def __init__(self, height=720, subtitle=24, scenes=None, cues=None, fps=30):
        self.height = height
        self.fps = fps
        self.document = {
            "video": {"subtitleFontSize": subtitle},
            "scenes": scenes or [{"id": "s1"}],
            "subtitles": cues or [],
        }


class ContractOfProjectTest(unittest.TestCase):
    def test_carries_font_size_and_bound_cues(self):
        project = FakeProject(subtitle=24, scenes=[{"id": "s1"}], cues=[
            {"sceneId": "s1", "startMs": 0, "endMs": 2000, "text": "第一句"},
            {"sceneId": "s2", "startMs": 2000, "endMs": 4000, "text": "别的场景"},
        ])
        folded = contract_of(project)
        self.assertEqual(24, folded["tokens"]["fonts"]["subtitle"])
        self.assertEqual(1, len(folded["scenes"][0]["sentences"]))
        self.assertEqual("第一句", folded["scenes"][0]["sentences"][0]["text"])
        self.assertEqual(["text_below_floor"], [i.code for i in review_contract(folded)])

    def test_subtitle_token_wins_over_video_field(self):
        project = FakeProject(subtitle=None, scenes=[{"id": "s1"}])
        self.assertEqual(0, len(review_contract(contract_of(project))))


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
