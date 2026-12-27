import json
import tempfile
import unittest
from pathlib import Path

from e2_agent_necessity import EvaluationError, evaluate, main


def metric(valid=True, errors=0, turns=1, ttft=100, tokens=50, total=500):
    return {"valid_report": valid, "citation_error_count": errors, "turns": turns,
            "ttft_ms": ttft, "total_tokens": tokens, "total_ms": total}


def case(case_id, direct, tool):
    return {"case_id": case_id, "direct_feed": direct, "tool_loop": tool}


class E2AgentNecessityTest(unittest.TestCase):
    def test_synthetic_data_is_explicitly_insufficient(self):
        result = evaluate([case("a", metric(), metric())])
        self.assertEqual(result["data_origin"], "synthetic_fixture")
        self.assertEqual(result["decision"], "INSUFFICIENT_LIVE_DATA")

    def test_live_tool_loop_is_kept_when_report_quality_improves(self):
        result = evaluate({"data_origin": "live_provider", "cases": [
            case("a", metric(False, 2), metric(True, 0)),
            case("b", metric(True, 1), metric(True, 0)),
        ]})
        self.assertEqual(result["decision"], "KEEP_TOOL_LOOP")
        self.assertEqual(result["case_count"], 2)

    def test_live_direct_feed_wins_on_equal_or_better_quality(self):
        result = evaluate({"data_origin": "live_provider", "cases": [
            case("a", metric(True, 0, turns=1), metric(True, 1, turns=3)),
            case("b", metric(True, 0, turns=1), metric(True, 0, turns=2)),
        ]})
        self.assertEqual(result["decision"], "SHRINK_TO_DIRECT_FEED")

    def test_mismatched_or_missing_pairs_are_rejected(self):
        with self.assertRaises(EvaluationError):
            evaluate({"data_origin": "live_provider", "cases": [{"case_id": "a", "direct_feed": metric()}]})
        with self.assertRaises(EvaluationError):
            evaluate({"data_origin": "live_provider", "cases": [case("a", metric(), metric()), case("a", metric(), metric())]})

    def test_mcnemar_exact_test_and_hybrid_route_decision(self):
        cases = [
            case("short-1", metric(True, 0, turns=1), metric(False, 1, turns=3)),
            case("long-1", metric(False, 2, turns=1), metric(True, 0, turns=3)),
            case("long-2", metric(False, 1, turns=1), metric(True, 0, turns=2)),
            case("long-3", metric(False, 1, turns=1), metric(True, 0, turns=2)),
            case("long-4", metric(False, 1, turns=1), metric(True, 0, turns=2)),
            case("long-5", metric(False, 1, turns=1), metric(True, 0, turns=2)),
            case("long-6", metric(False, 1, turns=1), metric(True, 0, turns=2)),
            case("long-7", metric(False, 1, turns=1), metric(True, 0, turns=2)),
            case("long-8", metric(False, 1, turns=1), metric(True, 0, turns=2)),
        ]
        result = evaluate({"data_origin": "live_provider", "cases": cases})
        self.assertEqual(result["decision"], "HYBRID_ADAPTIVE_ROUTE")
        mcnemar = result["summary"]["mcnemar_paired_test"]
        self.assertEqual(mcnemar["direct_only_valid"], 1)
        self.assertEqual(mcnemar["tool_only_valid"], 8)
        self.assertTrue(mcnemar["significant_at_0_05"])
        self.assertLess(mcnemar["p_value"], 0.05)

    def test_cli_writes_json(self):
        with tempfile.TemporaryDirectory() as directory:
            source = Path(directory) / "input.json"
            output = Path(directory) / "output.json"
            source.write_text(json.dumps({"cases": [case("a", metric(), metric())]}), encoding="utf-8")
            self.assertEqual(main([str(source), "--output", str(output)]), 0)
            self.assertEqual(json.loads(output.read_text(encoding="utf-8"))["case_count"], 1)


if __name__ == "__main__":
    unittest.main()
