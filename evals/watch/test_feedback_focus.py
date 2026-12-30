import sys
import unittest
from pathlib import Path

ROOT = Path(__file__).resolve().parent
if str(ROOT) not in sys.path:
    sys.path.insert(0, str(ROOT))

import evaluate_feedback_focus as ff


class FeedbackFocusEvalTests(unittest.TestCase):
    def test_twelve_over_budget_cases_beat_baseline_with_strict_invariants(self):
        dataset = ff.load_dataset("feedback-focus-12.json")
        self.assertEqual(12, len(dataset["cases"]))
        self.assertEqual(12, len({c["id"] for c in dataset["cases"]}))

        report = ff.evaluate_dataset(dataset)
        self.assertEqual(12, report["total_cases"])
        self.assertEqual(12, report["over_budget_cases"])
        self.assertEqual([], report["failures"], f"Unexpected failures: {report['failures']}")
        self.assertGreaterEqual(report["focused_recall"], 0.95)
        self.assertGreater(report["focused_recall"], report["baseline_recall"])
        self.assertEqual(1.0, report["root_completeness_rate"])
        self.assertEqual(1.0, report["danmu_recall"])
        self.assertEqual(0.0, report["duplicate_ratio"])
        self.assertEqual(1.0, report["count_conservation_pass_rate"])
        self.assertEqual(1.0, report["unanchored_split_pass_rate"])
        self.assertEqual(1.0, report["watch_metadata_pass_rate"])
        self.assertEqual(0, report["author_leak_count"])
        self.assertEqual(0, report["forbidden_comment_leak_count"])
        self.assertEqual(0, report["forbidden_segment_leak_count"])
        self.assertEqual(0, report["budget_overflow_count"])

    def test_timecode_parsing_bounds_and_formats(self):
        self.assertEqual(260_000, ff.parse_timecode_ms("[04:20] 布隆过滤器", 900_000))
        self.assertEqual(275_000, ff.parse_timecode_ms("04:35 缓存穿透", 900_000))
        self.assertEqual(4_360_000, ff.parse_timecode_ms("[1:12:40] Raft 快照", 5_400_000))
        self.assertIsNone(ff.parse_timecode_ms("2:30:00 超过时长", 5_400_000))
        self.assertIsNone(ff.parse_timecode_ms("12:65 非法秒数", 900_000))
        self.assertIsNone(ff.parse_timecode_ms("监听 127.0.0.1:53 端口", 900_000))
        self.assertIsNone(ff.parse_timecode_ms("没有时间码的普通评论", 900_000))

    def test_author_exclusion_and_unanchored_count_conservation(self):
        dataset = ff.load_dataset("feedback-focus-12.json")
        by_id = {c["id"]: c for c in dataset["cases"]}

        # ff-05: 作者本人发了包含全部关键词的置顶评和弹幕，必须零泄露
        author_res = ff.focus_select(by_id["ff-05"])
        self.assertEqual(ff.AUDIENCE_DISCLAIMER, author_res["audience_disclaimer"])
        self.assertNotIn("c05-owner", author_res["_meta"]["all_focused_comment_ids"])
        self.assertNotIn(501, [d["danmu_id"] for d in author_res["focused_danmu"]])
        self.assertEqual(
            author_res["counts"]["raw_comments"] - 1,
            author_res["counts"]["eligible_comments"],
        )

        # ff-04: 混合带时间码 + 缺时间码 + 弹幕
        mixed = ff.focus_select(by_id["ff-04"])
        self.assertEqual(1, len(mixed["focused_threads"]))
        self.assertEqual(1, len(mixed["unanchored_comments"]))
        self.assertEqual(1, mixed["counts"]["missing_timestamp_comments"])
        self.assertEqual(2, mixed["counts"]["focused_danmu"])
        self.assertEqual(0.0, mixed["counts"]["duplicate_ratio"])
        self.assertEqual(
            ff.MATCH_KEYWORD_CANDIDATE,
            mixed["unanchored_comments"][0]["segment_links"][0]["match_mode"],
        )
        self.assertEqual(
            ff.MATCH_TIMELINE_ALIGNED,
            mixed["focused_threads"][0]["segment_links"][0]["match_mode"],
        )

    def test_non_authoritative_segments_are_never_linked(self):
        dataset = ff.load_dataset("feedback-focus-12.json")
        by_id = {c["id"]: c for c in dataset["cases"]}
        res = ff.focus_select(by_id["ff-06"])
        linked_ids = {
            link["segment_id"]
            for entry in res["focused_threads"] + res["unanchored_comments"] + res["focused_danmu"]
            for link in entry["segment_links"]
        }
        self.assertTrue(linked_ids.issubset({6006, 6007}))
        self.assertTrue(linked_ids.isdisjoint({6001, 6002, 6003, 6004, 6005}))


if __name__ == "__main__":
    unittest.main()
