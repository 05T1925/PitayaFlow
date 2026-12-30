from collections import Counter
import unittest

import evaluate_claims as claims
import evaluate_sentence_audit as audit


class SentenceAuditEvaluationTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.pairs = audit.load_json(audit.PAIR_FILE)["pairs"]
        cls.cases = audit.load_json(audit.FAILURE_FILE)["cases"]
        cls.result = audit.evaluate_pairs()

    def test_fixed_denominators_and_origins(self):
        self.assertEqual(len({p["pair_id"] for p in self.pairs}), 40)
        self.assertEqual(Counter(p["category"] for p in self.pairs),
                         {"condition": 10, "negation": 10, "numeric": 10, "attribution": 10})
        groups = [audit.segments_for(pair) for pair in self.pairs]
        self.assertEqual(sum(len(group) > 1 for group in groups), 4)
        self.assertTrue({"PUBLISHER_ASR", "COMMUNITY_SUB", "AUTHOR_FILE", "LOCAL_ASR", "ASR", "OCR"}
                        <= {s["source_type"] for group in groups for s in group})
        self.assertEqual(claims._RULES["version"], "evidence-rules-3")

    def test_all_eighty_status_reason_action_triples(self):
        pairs = {pair["pair_id"]: pair for pair in self.pairs}
        self.assertEqual(len(self.result["pair_results"]), 80)
        for row in self.result["pair_results"]:
            with self.subTest(pair=row["pair_id"], sample=row["sample"]):
                pair = pairs[row["pair_id"]]
                expected = ("SUPPORTED", "VERIFIED", "NONE") if row["sample"] == "valid" else (
                    pair["expected_drift_status"], pair["expected_drift_reason"], pair["expected_drift_action"])
                self.assertEqual((row[audit.AUDIT], row["reason_code"], row["recommended_action"]), expected)
                self.assertEqual(row[audit.TARGETED] == "SUPPORTED", row["sample"] == "valid")

    def test_three_arms_use_measured_durations_and_real_requests(self):
        arms = self.result["arms"]
        self.assertEqual(set(arms), {audit.LEGACY, audit.AUDIT, audit.TARGETED})
        for name, metrics in arms.items():
            self.assertEqual(metrics["total"], 80)
            self.assertEqual(metrics["false_accept_rate"], 1 if name == audit.LEGACY else 0)
            self.assertEqual(metrics["false_reject_rate"], 0)
            times = sorted(row["latency_ns"][name] for row in self.result["pair_results"])
            self.assertEqual(metrics["p95_ms"], times[75] / 1_000_000)
        self.assertEqual(arms[audit.AUDIT]["abstain_rate"], 2 / 80)
        self.assertEqual(arms[audit.TARGETED]["abstain_rate"], 1 / 80)
        self.assertEqual(arms[audit.TARGETED]["avg_requests"], 2 / 80)
        self.assertEqual(arms[audit.TARGETED]["targeted_hit_rate"], 1 / 2)

    def test_new_evidence_is_reverified_and_forbidden_evidence_is_excluded(self):
        searched = {row["pair_id"]: row for row in self.result["pair_results"] if row["requests"]}
        self.assertEqual(set(searched), {"NUM07", "NUM10"})
        self.assertEqual(searched["NUM07"]["targeted_reason"], "NUMERIC_MISMATCH")
        self.assertEqual(searched["NUM07"]["targeted_action"], "REPLACE_WITH_VERIFIED_QUOTE")
        self.assertIsNone(searched["NUM10"]["targeted_segment_id"])
        self.assertEqual(searched["NUM10"]["targeted_action"], audit.ABSTAIN)
        pair = next(p for p in self.pairs if p["pair_id"] == "NUM07")
        correct = dict(pair, drifted_paraphrase=pair["drifted_paraphrase"].replace("64MB", "32MB"))
        self.assertEqual(audit.evaluate_sample(correct, "drifted")[audit.TARGETED], "SUPPORTED")

    def test_group_rejects_missing_or_forbidden_second_citation(self):
        pair = next(p for p in self.pairs if p["pair_id"] == "NUM05")
        first, second = audit.segments_for(pair)
        sentence = pair["valid_paraphrase"]
        self.assertEqual(audit.verify_group([first], sentence).reason_code, "UNGROUNDED_NUMERIC")
        self.assertEqual(audit.verify_group([first, dict(second, text="")], sentence).reason_code,
                         "PARTIAL_CITATION_GAP")
        for source in ("DANMU", "COMMENT", "KEYFRAME", "OCR_FAILED", "OCR_EMPTY", "UNKNOWN", "INTERACTION"):
            verdict = audit.verify_group([first, dict(second, source_type=source)], sentence)
            self.assertEqual(verdict.reason_code, "FORBIDDEN_SOURCE_TYPE")
            self.assertEqual(audit.action_for(verdict), "REJECT_PUBLISH")

    def test_explicit_premises_survive_paraphrase(self):
        evidence = "开启缓存后，直接返回结果。"
        self.assertFalse(claims.has_condition_omitted(evidence, "启用缓存后，默认直接返回结果。"))
        self.assertTrue(claims.has_condition_omitted(evidence, "返回结果。"))
        self.assertTrue(claims.has_condition_omitted("Only when debug mode is enabled, traces appear.",
                                                     "Traces always appear."))

    def test_replay_requires_ten_distinct_runs_and_two_cases_per_category(self):
        self.assertEqual(len({case["run_id"] for case in self.cases}), 10)
        self.assertEqual(len({case["pair_id"] for case in self.cases}), 10)
        pairs = {p["pair_id"]: p for p in self.pairs}
        for case in self.cases:
            self.assertIn(case["pair_id"], pairs)
            self.assertTrue(audit.replay_failure(case)["precise"], case["case_id"])
        replay = audit.replay_failures()
        self.assertEqual(replay["precise"], 10)
        self.assertTrue(replay["all_precise"])
        self.assertEqual(Counter(row["actual_category"] for row in replay["cases"]), {
            "RECALL_MISS": 2, "WRONG_CITATION": 2, "CLAIM_DRIFT": 2, "VERSION_DRIFT": 2, "VALID_ABSTENTION": 2})

    def test_replay_diagnoses_inputs_before_reading_expectations(self):
        for case in self.cases:
            inputs = {k: v for k, v in case.items() if not k.startswith("expected_")}
            self.assertEqual(audit.diagnose(inputs), audit.diagnose(case))
            self.assertFalse(audit.replay_failure(dict(case, expected_action="NONE"))["precise"])
        case = next(c for c in self.cases if c["case_id"] == "F03")
        repaired = dict(case, answer=case["retrieved_candidates"][0]["text"])
        self.assertEqual(audit.diagnose(repaired), ("verified", "SUPPORTED", "NONE"))


if __name__ == "__main__":
    unittest.main()
