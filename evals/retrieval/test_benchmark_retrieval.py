import json
import unittest
from pathlib import Path

from benchmark_retrieval import evaluate_corpus


class RetrievalBenchmarkTest(unittest.TestCase):
    def test_bm25_outperforms_legacy_like2_on_50_bilingual_queries(self):
        corpus_path = Path(__file__).with_name("queries-50.json")
        corpus = json.loads(corpus_path.read_text(encoding="utf-8"))
        self.assertEqual(len(corpus["queries"]), 50)
        report = evaluate_corpus(corpus)
        self.assertGreaterEqual(report["bm25"]["recall_at_5"], report["like2"]["recall_at_5"])
        self.assertGreater(report["bm25"]["mrr_at_10"], report["like2"]["mrr_at_10"])
        self.assertGreater(report["bm25"]["ndcg_at_10"], report["like2"]["ndcg_at_10"])
        self.assertGreaterEqual(report["bm25"]["recall_at_5"], 0.90)


if __name__ == "__main__":
    unittest.main()
