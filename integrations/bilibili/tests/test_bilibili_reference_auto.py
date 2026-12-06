import json
import tempfile
import unittest
from datetime import datetime, timedelta
from pathlib import Path
from unittest.mock import patch

from integrations.bilibili import bilibili_reference_auto as auto


class ReferenceAutoTest(unittest.TestCase):
    def setUp(self):
        self.folder = tempfile.TemporaryDirectory()
        self.addCleanup(self.folder.cleanup)
        self.path = Path(self.folder.name) / "state.sqlite3"
        self.config = dict(auto.DEFAULTS, state_path=str(self.path), rids=[], popular_pages=1, maintenance=False)
        self.bvid = "BV1uVpn6eEhV"
        self.now = datetime.now(auto.CHINA)
        self.info = dict(bvid=self.bvid, title="近期视频", pubdate=int((self.now - timedelta(days=2)).timestamp()),
                         stat=dict(view=74229, like=5116, coin=6807, favorite=4929, reply=482, danmaku=198))

    def seed(self, **values):
        database = auto.open_state(self.path)
        with database:
            database.execute("INSERT INTO candidates(bvid,discovered,last_seen) VALUES(?,?,?)", (self.bvid, self.now.timestamp(), self.now.timestamp()))
            for key, value in values.items():
                database.execute(f"UPDATE candidates SET {key}=?", (value,))
        database.close()

    def row(self):
        database = auto.open_state(self.path)
        row = dict(database.execute("SELECT * FROM candidates").fetchone())
        database.close()
        return row

    def post(self, config, route, payload, timeout=None):
        if route.endswith("status"):
            return {"existingBvIds": []}
        return {"importedCount": 1, "updatedCount": 0, "skippedCount": 0}

    def test_calendar_window_includes_boundary_and_handles_leap_year(self):
        now = datetime(2024, 8, 31, 12, 0, tzinfo=auto.CHINA)
        boundary = auto.months_before(now, 6)
        self.assertEqual(29, boundary.day)
        self.assertTrue(auto.recent(int(boundary.timestamp()), now))
        self.assertFalse(auto.recent(int(boundary.timestamp()) - 1, now))
        self.assertFalse(auto.recent(int(now.timestamp()) + 1, now))
        for bad in (None, False, 1.5, "1700000000", -1):
            self.assertFalse(auto.recent(bad, now))

    def test_repeated_pages_stop_and_keep_unique_candidates(self):
        config = dict(self.config, popular_pages=5)
        with patch.object(auto.fetcher, "fetch_json", return_value={"code": 0, "data": {"list": [self.info]}}) as request:
            report = auto.run(config, discover_only=True)
        self.assertEqual(2, request.call_count)
        self.assertEqual(1, report["discovered"])
        self.assertIn("重复率", report["warnings"][0])

    def test_source_failure_keeps_page_cursor_and_is_reported(self):
        with patch.object(auto.fetcher, "fetch_json", side_effect=[{"code": 0, "data": {"list": [self.info]}}, ValueError("异常返回")]):
            report = auto.run(dict(self.config, popular_pages=3), discover_only=True)
        database = auto.open_state(self.path)
        self.assertEqual(2, database.execute("SELECT page FROM source_progress").fetchone()[0])
        database.close()
        self.assertEqual(1, report["sourceFailures"])

    def test_low_index_never_collects_body_or_imports(self):
        self.seed()
        low = dict(self.info, stat=dict(view=100, like=5, coin=1, favorite=2, reply=0, danmaku=0))
        with patch.object(auto.fetcher, "fetch_video_info", return_value=low), patch.object(auto.fetcher, "build_video_item") as body, patch.object(auto, "backend_post", side_effect=self.post) as backend:
            report = auto.run(self.config, skip_discovery=True)
        body.assert_not_called()
        self.assertEqual(1, backend.call_count)
        self.assertEqual(1, report["belowIndex"])
        self.assertEqual("LOW_INDEX", self.row()["status"])
        self.assertGreater(self.row()["next_check"], self.now.timestamp())

    def test_old_video_never_collects_body(self):
        self.seed()
        old = dict(self.info, pubdate=int(auto.months_before(self.now, 7).timestamp()))
        with patch.object(auto.fetcher, "fetch_video_info", return_value=old), patch.object(auto.fetcher, "build_video_item") as body, patch.object(auto, "backend_post", side_effect=self.post):
            report = auto.run(self.config, skip_discovery=True)
        body.assert_not_called()
        self.assertEqual(1, report["outsideWindow"])

    def test_low_candidate_can_pass_on_later_statistics(self):
        self.seed(status="LOW_INDEX")
        with patch.object(auto.fetcher, "fetch_video_info", return_value=self.info), patch.object(auto.fetcher, "build_video_item", return_value=dict(bvId=self.bvid, stats=self.info["stat"])) as body, patch.object(auto, "backend_post", side_effect=self.post):
            report = auto.run(self.config, skip_discovery=True)
        self.assertEqual(1, report["imported"])
        self.assertEqual("IMPORTED", self.row()["status"])
        self.assertIsNone(self.row()["pending_payload"])
        self.assertIs(body.call_args.kwargs["video_info"], self.info)

    def test_existing_video_uses_no_body_options_and_updates(self):
        self.seed()
        def post(config, route, payload, timeout=None):
            return {"existingBvIds": [self.bvid]} if route.endswith("status") else {"importedCount": 0, "updatedCount": 1, "skippedCount": 0}
        with patch.object(auto.fetcher, "fetch_video_info", return_value=self.info), patch.object(auto.fetcher, "build_video_item", return_value=dict(bvId=self.bvid, stats=self.info["stat"])) as body, patch.object(auto, "backend_post", side_effect=post):
            report = auto.run(self.config, skip_discovery=True)
        self.assertEqual(0, body.call_args.args[1].max_comments)
        self.assertEqual(0, body.call_args.args[1].max_danmaku)
        self.assertEqual(1, report["updated"])

    def test_failed_import_retains_payload_and_retry_avoids_recapture(self):
        self.seed()
        calls = 0
        def post(config, route, payload, timeout=None):
            nonlocal calls
            if route.endswith("status"):
                return {"existingBvIds": []}
            calls += 1
            if calls == 1:
                raise RuntimeError("连接断开，提交结果未知")
            return {"importedCount": 0, "updatedCount": 0, "skippedCount": 1}
        with patch.object(auto.fetcher, "fetch_video_info", return_value=self.info) as details, patch.object(auto.fetcher, "build_video_item", return_value=dict(bvId=self.bvid, stats=self.info["stat"])) as body, patch.object(auto, "backend_post", side_effect=post):
            first = auto.run(self.config, skip_discovery=True)
            self.assertEqual(1, first["failed"])
            self.assertIsNotNone(self.row()["pending_payload"])
            database = auto.open_state(self.path)
            with database:
                database.execute("UPDATE candidates SET next_check=0")
            database.close()
            second = auto.run(self.config, skip_discovery=True)
        self.assertEqual(1, details.call_count)
        self.assertEqual(1, body.call_count)
        self.assertEqual(1, second["skipped"])
        self.assertIsNone(self.row()["pending_payload"])

    def test_backend_unavailable_stops_before_public_detail(self):
        self.seed()
        with patch.object(auto, "backend_post", side_effect=RuntimeError("查重失败")), patch.object(auto.fetcher, "fetch_video_info") as details:
            with self.assertRaises(RuntimeError):
                auto.run(self.config, skip_discovery=True)
        details.assert_not_called()

    def test_blocked_access_stops_and_preserves_candidate(self):
        self.seed()
        with patch.object(auto.fetcher, "fetch_video_info", side_effect=auto.AccessBlocked("限流")), patch.object(auto, "backend_post", side_effect=self.post):
            report = auto.run(self.config, skip_discovery=True)
        self.assertIn("blocked", report)
        self.assertEqual("RETRY", self.row()["status"])

    def test_dry_run_does_not_call_backend_or_collect_body(self):
        self.seed()
        with patch.object(auto.fetcher, "fetch_video_info", return_value=self.info), patch.object(auto.fetcher, "build_video_item") as body, patch.object(auto, "backend_post") as backend:
            report = auto.run(self.config, skip_discovery=True, dry_run=True)
        body.assert_not_called()
        backend.assert_not_called()
        self.assertEqual(1, report["eligible"])
        self.assertLessEqual(self.row()["next_check"], datetime.now(auto.CHINA).timestamp())

    def test_dry_run_can_be_followed_immediately_by_real_import(self):
        self.seed()
        with patch.object(auto.fetcher, "fetch_video_info", return_value=self.info), patch.object(auto.fetcher, "build_video_item", return_value=dict(bvId=self.bvid, stats=self.info["stat"])), patch.object(auto, "backend_post", side_effect=self.post):
            auto.run(self.config, skip_discovery=True, dry_run=True)
            result = auto.run(self.config, skip_discovery=True)
        self.assertEqual(1, result["imported"])

    def test_threshold_change_rechecks_candidates_without_waiting_day(self):
        self.seed()
        with patch.object(auto.fetcher, "fetch_video_info", return_value=self.info):
            first = auto.run(dict(self.config,min_index=80), skip_discovery=True, dry_run=True)
            second = auto.run(self.config, skip_discovery=True, dry_run=True)
        self.assertEqual(1,first["belowIndex"])
        self.assertEqual(1,second["eligible"])

    def test_max_imports_has_no_upper_limit(self):
        path = Path(self.folder.name) / "config.json"
        path.write_text(json.dumps({"max_imports": 10000}), encoding="utf-8")
        self.assertEqual(10000, auto.load_config(path)["max_imports"])
        for value in (0, -1, True, 1.5):
            path.write_text(json.dumps({"max_imports": value}), encoding="utf-8")
            with self.assertRaises(ValueError, msg=value):
                auto.load_config(path)

    def test_invalid_configuration_is_rejected(self):
        for key, value in (("min_index", True), ("rids", [False]), ("api_base", "file:///tmp"), ("api_base", "http://user:password@localhost"), ("api_base", None), ("recheck_hours", 0)):
            path = Path(self.folder.name) / "config.json"
            path.write_text(json.dumps({key: value}), encoding="utf-8")
            with self.assertRaises(ValueError, msg=key):
                auto.load_config(path)


if __name__ == "__main__":
    unittest.main()
