"""Local synthetic predictions only. No provider calls or paid-model measurements."""
import csv
import io
import json
import tempfile
import unittest
from contextlib import redirect_stdout
from pathlib import Path

import evaluate_claims as evaluator


class ShadowEvaluationTest(unittest.TestCase):
    def setUp(self):
        work = tempfile.TemporaryDirectory()
        self.addCleanup(work.cleanup)
        self.dataset = Path(work.name) / "synthetic.tsv"
        self.predictions = Path(work.name) / "mock.json"
        with self.dataset.open("w", encoding="utf-8", newline="") as handle:
            writer = csv.writer(handle, delimiter="\t")
            writer.writerow("sample_id group_id scenario source_type start_ms segment_text quote assertion gold_label".split())
            for i in range(24):
                for label in evaluator.LABELS:
                    source = "DANMU" if label == "CONTRADICTED" else "ASR"
                    writer.writerow([f"{i}-{label}", i, "mock", source, 0, "课程讲解索引。", "课程讲解索引。",
                                     "涵盖所有主题。" if label == "INSUFFICIENT" else "讲解索引。", label])

    def evaluate(self, predictions):
        self.predictions.write_text(json.dumps(predictions), encoding="utf-8")
        output = io.StringIO()
        with redirect_stdout(output):
            self.assertEqual(evaluator.run_semantic_mode(self.dataset, self.predictions, True), 0)
        return json.loads(output.getvalue())

    def test_mixed_predictions_and_ignored_blocked_cost(self):
        predictions = {}
        for i in range(24):
            sid = f"{i}-SUPPORTED"
            predictions[sid] = dict(verdict="SUPPORTED", supporting_segment_id=sid, minimal_quote="索引",
                                    latency_ms=10, total_tokens=8)
            predictions[f"{i}-INSUFFICIENT"] = "INSUFFICIENT"
            predictions[f"{i}-CONTRADICTED"] = dict(verdict="SUPPORTED", total_tokens=1000)
        result = self.evaluate(predictions)
        shadow = result["shadow_comparison"]
        self.assertEqual(shadow["baseline_l1"]["correct"], 48)
        self.assertEqual(shadow["hybrid_l1_plus_l2"]["correct"], 72)
        self.assertEqual(shadow["delta"]["insufficient_recall"], 1)
        self.assertEqual(shadow["usage"]["total_tokens"], 192)
        self.assertEqual(shadow["usage"]["latency_ms_total"], 240)
        self.assertEqual(shadow["usage"]["tokens_reported"], 24)
        self.assertEqual(result["gate_decision"], "PASS_PROMOTION_GATE")

    def test_invalid_citations_missing_predictions_and_legacy_support(self):
        result = self.evaluate({
            "0-SUPPORTED": dict(verdict="SUPPORTED", supporting_segment_id="0-SUPPORTED", minimal_quote="虚构"),
            "1-SUPPORTED": dict(verdict="SUPPORTED", supporting_segment_id="0-CONTRADICTED", minimal_quote="索引"),
            "2-SUPPORTED": dict(verdict="SUPPORTED", supporting_segment_id="2-SUPPORTED", minimal_quote=""),
            "3-SUPPORTED": "SUPPORTED",
            "4-SUPPORTED": "CONTRADICTED",
        })
        self.assertEqual(result["overall"]["total"], 72)
        self.assertEqual(result["reason_code_distribution"]["MODEL_CITATION_INVALID"], 4)
        self.assertEqual(result["reason_code_distribution"]["MODEL_CONTRADICTED"], 1)
        self.assertEqual(result["shadow_comparison"]["usage"]["missing_predictions"], 43)
        self.assertIsNone(result["shadow_comparison"]["usage"]["total_tokens"])
        self.assertEqual(result["gate_decision"], "KEEP_HYBRID_VERIFIER_DISABLED")

    def test_supported_recall_is_an_independent_stop_condition(self):
        predictions = {f"{i}-INSUFFICIENT": "INSUFFICIENT" for i in range(24)}
        predictions.update({f"{i}-SUPPORTED": "INSUFFICIENT" for i in range(4)})
        result = self.evaluate(predictions)
        self.assertGreater(result["overall"]["macro_f1"], 0.85)
        self.assertEqual(result["gate_decision"], "KEEP_HYBRID_VERIFIER_DISABLED")

    def test_structured_tsv(self):
        path = self.predictions.with_suffix(".tsv")
        path.write_text("sample_id\tverdict\tsupporting_segment_id\tminimal_quote\na\tSUPPORTED\ta\t索引\n", encoding="utf-8")
        self.assertEqual(evaluator.load_predictions(path)["a"]["minimal_quote"], "索引")

    def test_semantic_holdout_v2_120_rows_balanced(self):
        v2 = Path(__file__).with_name("semantic-holdout-v2.tsv")
        output = io.StringIO()
        with redirect_stdout(output):
            rc = evaluator.run_semantic_mode(v2, None, True)
        self.assertEqual(rc, 0)
        payload = json.loads(output.getvalue())
        self.assertEqual(payload["dataset"]["total"], 120)
        self.assertEqual(payload["dataset"]["groups"], 40)
        self.assertTrue(payload["dataset"]["balanced_groups"])
