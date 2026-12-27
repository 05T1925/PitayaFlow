from dataclasses import replace
import unittest

from dual_track_paired_eval import CASES, evaluate


class DualTrackPairedEvalTest(unittest.TestCase):
    def test_fixed_denominator_and_zero_track_a_regression(self):
        report = evaluate()
        self.assertEqual(report["data_origin"], "deterministic_contract_paired")
        self.assertEqual(report["provider_calls"], 0)
        self.assertFalse(report["real_model"])
        self.assertEqual(report["fixed_denominator"], 6)
        self.assertEqual(report["contract_gate"]["q15_structural_pass_rate"], 1.0)
        self.assertEqual(report["contract_gate"]["q16_structural_pass_rate"], 1.0)
        self.assertEqual(report["contract_gate"]["invalid_quality_diagnosis_rejection_rate"], 1.0)
        self.assertEqual(report["track_a"]["citation_accuracy_q15"], 1.0)
        self.assertEqual(report["track_a"]["citation_accuracy_q16"], 1.0)
        self.assertEqual(report["track_a"]["forged_citation_interception_q15"], 1.0)
        self.assertEqual(report["track_a"]["forged_citation_interception_q16"], 1.0)
        self.assertEqual(report["track_a"]["five_state_derivation_regression"], 0.0)

    def test_track_b_labels_and_anchors(self):
        report = evaluate()
        self.assertEqual(report["track_b"]["structured_segment_anchor_rate"]["q15"], 0.0)
        self.assertEqual(report["track_b"]["structured_segment_anchor_rate"]["q16"], 1.0)
        self.assertEqual(report["track_b"]["quality_diagnosis_coverage"]["q15"], 0.0)
        self.assertEqual(report["track_b"]["quality_diagnosis_coverage"]["q16"], 1.0)
        self.assertEqual(report["track_b"]["ai_suggestion_label_rate"], 1.0)

    def test_evaluator_actually_computes_metrics_and_detects_regressions(self):
        mutated = list(CASES)
        mutated[0] = replace(
            mutated[0],
            q16_covered_points=(
                {
                    "summary": "原回答提及：编造内容",
                    "segment_id": "seg-a1",
                    "quote": "这段话从未在原回答里出现",
                },
            ),
            q16_quality_diagnosis={"relevance_flag": "BROKEN"},
        )
        report = evaluate(mutated)
        self.assertLess(report["track_a"]["citation_accuracy_q16"], 1.0)
        self.assertLess(report["contract_gate"]["q16_structural_pass_rate"], 1.0)
        self.assertLess(report["track_b"]["quality_diagnosis_coverage"]["q16"], 1.0)


if __name__ == "__main__":
    unittest.main()
