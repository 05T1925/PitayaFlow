import unittest
from collections import Counter
from unittest.mock import patch

import evaluate_s28_learning as learning


class LearningInteractionTests(unittest.TestCase):
    def test_three_turn_followups(self):
        cases = learning.load("focus-followup-24.json")
        self.assertEqual(24, len({case["id"] for case in cases}))
        self.assertEqual({"repeat": 6, "shift": 6, "switch": 6, "boundary": 6}, Counter(c["category"] for c in cases))
        self.assertEqual({"OWNER_MISMATCH", "VIDEO_WITHDRAWN", "VERSION_CHANGED", "REVISION_CHANGED",
                          "TURN_OUT_OF_ORDER", "PRIVACY_ISOLATED"},
                         {c["expected_reason_code"] for c in cases if c["category"] == "boundary"})
        for case in cases:
            self.assertEqual(3, len(case["turns"]))
            self.assertTrue(all(turn["user"].strip() for turn in case["turns"]))
            self.assertTrue(all(turn["assistant"].strip() for turn in case["turns"][:2]))
        result = learning.evaluate_focus(cases)
        self.assertEqual(24, result["total"])
        self.assertEqual([], result["failures"])
        self.assertEqual(1.0, result["focus_action_accuracy"])
        self.assertEqual(0, result["cross_scope_misuse_count"])
        self.assertEqual(6, result["reuse_eligible"])
        self.assertEqual(0.0, result["unnecessary_requery_rate"])

    def test_course_pairs(self):
        dataset = learning.load("course-compare-36.json")
        cases = dataset["cases"]
        self.assertEqual(24, len({course["video_id"] for course in dataset["courses"]}))
        self.assertEqual(36, len({case["id"] for case in cases}))
        pairs = {(case["left_video_id"], case["right_video_id"]) for case in cases}
        self.assertEqual(12, len(pairs))
        for left, right in pairs:
            self.assertNotEqual(left, right)
            questions = [c for c in cases if (c["left_video_id"], c["right_video_id"]) == (left, right)]
            self.assertEqual(3, len({c["topic"] for c in questions}))
            self.assertEqual(2, sum(c["comparison_status"] == "BOTH_GROUNDED" for c in questions))
            self.assertEqual(1, sum(c["has_condition_difference"] for c in questions))
        result = learning.evaluate_comparisons(dataset)
        self.assertEqual(36, result["total"])
        self.assertEqual([], result["failures"])
        self.assertEqual({"left": 30, "right": 30, "both": 24}, result["eligible"])
        self.assertEqual(12, result["condition_diff_total"])
        for metric in ("left_hit_rate", "right_hit_rate", "both_hit_rate", "condition_diff_recall"):
            self.assertEqual(1.0, result[metric], metric)
        self.assertEqual(0, result["wrong_course_citations"])
        self.assertEqual(0, result["unsupported_comparison_count"])

    def test_content_route_and_private_boundary(self):
        self.assertEqual("COMPARE_COURSES", learning.classify("这两门课对 Redis 故障切换有什么不同说法"))
        self.assertEqual("NEW_TOPIC_OR_GENERAL", learning.classify("比较一下这两门课程哪个更受欢迎"))
        self.assertEqual("缓存一致性", learning.public_topic("去公开课补习一下这道题的缓存一致性。合成练习编号 42"))
        self.assertEqual("", learning.public_topic("去公开课补习一下这道题的合成练习编号 42"))
        self.assertEqual(("BOTH_EVIDENCE_GAP", False, False), learning.compare([], []))

    def test_scoring_detects_wrong_course_and_forced_comparison(self):
        dataset = learning.load("course-compare-36.json")
        with patch.object(learning, "select", return_value=[{"video_id": "other", "segment_id": -1, "quote": "无关"}]):
            result = learning.evaluate_comparisons(dataset)
        self.assertEqual(72, result["wrong_course_citations"])
        self.assertEqual(12, result["unsupported_comparison_count"])
        self.assertEqual(0, result["both_hit_rate"])
        self.assertEqual(0, result["condition_diff_recall"])


if __name__ == "__main__":
    unittest.main()
