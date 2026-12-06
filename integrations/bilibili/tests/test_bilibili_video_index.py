import math
import unittest

from integrations.bilibili import bilibili_video_index as index


class BilibiliVideoIndexTest(unittest.TestCase):
    def stats(self, *values):
        return dict(zip(index.FIELDS, values or (100000, 1000, 2000, 1000, 1000, 1000)))

    def test_reference_scales_are_soft_midpoints(self):
        score = index.score_video(self.stats())
        self.assertAlmostEqual(47.61904761904762, score.value)

    def test_all_zero_counts_are_valid_and_score_zero(self):
        score = index.score_video(self.stats(0, 0, 0, 0, 0, 0))
        self.assertIsNone(score.error)
        self.assertEqual(0, score.value)

    def test_zero_playback_cannot_be_promoted_by_other_counts(self):
        self.assertEqual(0, index.score_video(self.stats(0, 999999, 999999, 999999, 999999, 999999)).value)

    def test_score_stays_in_zero_to_hundred_at_large_counts(self):
        for value in (0, 1, 10, 100000, 2**63 - 1):
            score = index.score_video(self.stats(*([value] * 6)))
            self.assertGreaterEqual(score.value, 0)
            self.assertLessEqual(score.value, 100)

    def test_each_public_counter_is_monotonic(self):
        for base in (self.stats(100, 10, 2, 3, 0, 0), self.stats(), self.stats(10000000, 100000, 90000, 80000, 70000, 60000)):
            original = index.score_video(base).value
            for key in index.FIELDS:
                increased = dict(base)
                increased[key] += max(1, base[key])
                self.assertGreaterEqual(index.score_video(increased).value, original)

    def test_previous_quantity_floors_are_not_business_gates(self):
        # 三条案例分别低于旧播放、点赞和投币门槛，综合表现仍可补足分数。
        for values in ((80000, 5000, 3000, 6000, 300, 100), (300000, 900, 6000, 6000, 800, 1000), (500000, 20000, 1500, 10000, 1000, 2000), (1000000, 20000, 0, 30000, 2000, 3000)):
            self.assertTrue(index.qualifies(self.stats(*values), 60))

    def test_huge_playback_with_weak_recognition_does_not_pass(self):
        self.assertFalse(index.qualifies(self.stats(10000000, 3000, 200, 300, 20000, 50000)))

    def test_tiny_sample_with_high_rates_does_not_pass(self):
        score = index.score_video(self.stats(500, 100, 50, 80, 30, 40)).value
        self.assertLess(score, 1)

    def test_discussion_counts_alone_cannot_promote_weak_video(self):
        self.assertFalse(index.qualifies(self.stats(100000, 200, 50, 100, 1000000, 1000000)))

    def test_incomplete_and_invalid_statistics_cannot_qualify(self):
        for key in index.FIELDS:
            for value in (None, -1, True, 100.0, "100", math.nan, math.inf, 2**63):
                stats = self.stats()
                stats[key] = value
                self.assertIsNone(index.score_video(stats).value)
                self.assertFalse(index.qualifies(stats))
            missing = self.stats()
            del missing[key]
            self.assertIsNone(index.score_video(missing).value)

    def test_threshold_uses_strict_greater_than_unrounded_score(self):
        stats = self.stats(80000, 5000, 3000, 6000, 300, 100)
        value = index.score_video(stats).value
        self.assertFalse(index.qualifies(stats, value))
        self.assertTrue(index.qualifies(stats, value - 1e-8))

    def test_invalid_thresholds_are_rejected(self):
        for threshold in (-1, 101, True, "60", math.nan, math.inf):
            with self.assertRaises(ValueError):
                index.qualifies(self.stats(), threshold)

    def test_invalid_formula_configuration_is_rejected(self):
        bad_weights = dict(index.WEIGHTS, coin=math.nan)
        bad_scales = dict(index.SCALES, coin=0)
        for overrides in ({"weights": bad_weights}, {"weights": dict(index.WEIGHTS, coin=0.6)}, {"scales": bad_scales}, {"sample_scale": 0}, {"sample_scale": True}):
            with self.assertRaises(ValueError):
                index.score_video(self.stats(), **overrides)

    def test_selection_uses_the_same_configured_scales_as_scoring(self):
        stats = self.stats()
        self.assertFalse(index.qualifies(stats))
        adjusted = {key: value / 10 for key, value in index.SCALES.items()}
        self.assertGreater(index.score_video(stats, scales=adjusted).value, 60)
        self.assertTrue(index.qualifies(stats, scales=adjusted))

    def test_formula_does_not_require_comment_text_or_sentiment(self):
        # 采集正文前就能评分；不能把后续清洗结果变成采集的前置条件。
        stats = self.stats()
        first = index.score_video(stats).value
        stats["comments"] = [{"content": "不参与公开统计指数的正文"}]
        stats["sentiment"] = "NEGATIVE"
        self.assertEqual(first, index.score_video(stats).value)


if __name__ == "__main__":
    unittest.main()
