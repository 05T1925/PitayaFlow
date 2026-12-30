import copy
import json
from pathlib import Path
import sys
import unittest

sys.path.insert(0, str(Path(__file__).resolve().parent))
import evaluate_notes_impact as ev


class CourseNotesImpactEvaluationTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.raw = json.loads(ev.DATASET_FILE.read_text(encoding="utf-8"))
        cls.report = ev.evaluate_dataset(ev.DATASET_FILE)

    def test_dataset_contains_ten_courses_and_thirty_paired_cases(self):
        courses = self.raw["courses"]
        self.assertEqual(len(courses), 10)
        self.assertEqual(len({c["course_id"] for c in courses}), 10)
        self.assertEqual(self.report["total_cases"], 30)
        for course in courses:
            self.assertGreaterEqual(course["expected_chapter_count"], 3)
            self.assertLessEqual(course["expected_chapter_count"], 6)
            types = {chg["change_type"] for chg in course["changes"]}
            self.assertEqual(
                types,
                {"SINGLE_CHAPTER_TEXT_EDIT", "CHAPTER_BOUNDARY_DRIFT", "FULL_REIMPORT_SAME_CONTENT"},
            )
            for chg in course["changes"]:
                self.assertTrue(chg["manual_revision_chapters"], chg["case_id"])

    def test_core_gates_zero_missed_zero_manual_overwrite_full_recall_and_reuse(self):
        self.assertTrue(self.report["all_cases_matched"], "所有 30 组配对用例必须全部精准匹配")
        self.assertEqual(self.report["missed_affected_chapters"], 0, "漏标受影响章节必须为 0")
        self.assertEqual(self.report["manual_revisions_overwritten"], 0, "人工修订被覆盖数必须为 0")
        self.assertEqual(self.report["affected_chapter_recall"], 1.0, "受影响章节召回率必须为 100%")
        self.assertEqual(self.report["full_reimport_reusable_ratio"], 1.0, "全量同内容重导可复用率必须为 100%")

    def test_ambiguous_duplicate_text_shift_beyond_2000ms_triggers_rebind_review(self):
        duration_ms = 480_000
        baseline = [
            {"segment_id": 1, "start_ms": 5_000, "end_ms": 100_000, "source_type": "NARRATION", "origin": "ASR", "text": "接下来我们对照实验结果"},
            {"segment_id": 2, "start_ms": 101_000, "end_ms": 200_000, "source_type": "NARRATION", "origin": "ASR", "text": "接下来我们对照实验结果"},
            {"segment_id": 3, "start_ms": 201_000, "end_ms": 470_000, "source_type": "NARRATION", "origin": "ASR", "text": "总结关键边界条件"},
        ]
        old_plan = ev.plan_chapters(duration_ms, baseline)
        old_chapters = ev.build_existing_chapters(old_plan, [])

        shifted = copy.deepcopy(baseline)
        for seg in shifted:
            seg["segment_id"] += 500
            seg["start_ms"] += 3_500
            seg["end_ms"] += 3_500
        new_plan = ev.plan_chapters(duration_ms, shifted)
        impact = ev.analyze_impact(old_chapters, new_plan)
        self.assertEqual(impact["chapters"][0]["impact_status"], ev.IMPACT_REBIND_REVIEW)
        self.assertEqual(impact["chapters"][0]["default_action"], ev.ACTION_REVIEW_REQUIRED)
        self.assertGreater(impact["chapters"][0]["ambiguous_citations"], 0)

    def test_explicit_overwrite_only_overwrites_selected_manual_chapter(self):
        course = self.raw["courses"][0]
        duration_ms = course["duration_ms"]
        old_plan = ev.plan_chapters(duration_ms, course["baseline_segments"])
        old_chapters = ev.build_existing_chapters(old_plan, [1, 2])
        text_change = next(c for c in course["changes"] if c["change_type"] == "SINGLE_CHAPTER_TEXT_EDIT")
        new_plan = ev.plan_chapters(duration_ms, text_change["new_segments"])
        impact = ev.analyze_impact(old_chapters, new_plan)

        preserved = ev.simulate_recompute(old_chapters, impact, preserve_manual_revisions=True, overwrite_chapter_nos=[])
        self.assertEqual(preserved["preserved_manual_chapters"], 2)
        self.assertEqual(preserved["overwritten_manual_chapters"], 0)

        target_ch = int(next(k for k, v in text_change["expected_statuses"].items() if v == ev.IMPACT_TEXT_CHANGED))
        selective = ev.simulate_recompute(
            old_chapters, impact, preserve_manual_revisions=True, overwrite_chapter_nos=[target_ch]
        )
        expected_overwritten = 1 if target_ch in (1, 2) else 0
        self.assertEqual(selective["overwritten_manual_chapters"], expected_overwritten)
        self.assertEqual(selective["preserved_manual_chapters"], 2 - expected_overwritten)

    def test_cli_exit_code_is_zero(self):
        self.assertEqual(ev.main(["--summary"]), 0)


if __name__ == "__main__":
    unittest.main()
