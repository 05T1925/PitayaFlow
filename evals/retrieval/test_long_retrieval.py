"""Behavior, corpus integrity and statistical boundaries for the S22 experiment."""
import copy
import hashlib
import importlib.util
import json
import math
from pathlib import Path
import subprocess
import sys
import unittest

# The task's write allowlist excludes __pycache__ files.
sys.dont_write_bytecode = True
MODULE_PATH = Path(__file__).with_name('evaluate_long_retrieval.py')
SPEC = importlib.util.spec_from_file_location('s22_long_retrieval', MODULE_PATH)
ev = importlib.util.module_from_spec(SPEC)
SPEC.loader.exec_module(ev)


def fixture():
    return [
        {'id': 'a:en:0', 'video_id': 'a', 'caption_lang': 'en', 'start_ms': 0, 'end_ms': 9000,
         'text': 'colored pointers carry metadata for concurrent memory reclamation'},
        {'id': 'a:en:1', 'video_id': 'a', 'caption_lang': 'en', 'start_ms': 9000, 'end_ms': 16000,
         'text': 'metadata permits relocation while application threads run concurrently'},
        {'id': 'a:en:2', 'video_id': 'a', 'caption_lang': 'en', 'start_ms': 300000, 'end_ms': 309000,
         'text': 'kernel mapping limits cause out of memory errors'},
        {'id': 'b:en:0', 'video_id': 'b', 'caption_lang': 'en', 'start_ms': 0, 'end_ms': 10000,
         'text': 'vector database search uses cosine distance'},
    ]


class CorpusIntegrityTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.docs, cls.cases, cls.metadata = ev.load_corpus()

    def test_current_fixed_pool_and_index_vtt_agreement(self):
        self.assertEqual(self.metadata['video_count'], 26)
        self.assertEqual(self.metadata['captioned_video_count'], 25)
        self.assertEqual(len(self.docs), 8527)
        self.assertEqual(len({d['id'] for d in self.docs}), 8527)
        self.assertEqual(len(self.metadata['sources']), 26)
        self.assertEqual(self.metadata['current_minus_requested_cues'], 166)
        self.assertEqual(sum(d['video_id'].startswith('lc-calltoarms-') for d in self.docs), 166)
        self.assertAlmostEqual(self.metadata['duration_hours'], 12.21, places=2)

    def test_78_cases_cover_26_titles_and_three_types(self):
        self.assertEqual(len(self.cases), 78)
        self.assertEqual(len({q['video_id'] for q in self.cases}), 26)
        self.assertEqual(sum(q['evidence_available'] for q in self.cases), 75)
        for video in self.metadata['videos']:
            cases = [q for q in self.cases if q['video_id'] == video['video_id']]
            self.assertEqual(sorted(q['query_type'] for q in cases), sorted(ev.QUERY_TYPES))

    def test_gold_is_in_duration_has_real_evidence_and_exact_bounds(self):
        ev.validate_cases(self.cases, self.docs, self.metadata)
        durations = {v['video_id']: v['duration_ms'] for v in self.metadata['videos']}
        by_id = {d['id']: d for d in self.docs}
        for q in self.cases:
            if not q['evidence_available']:
                self.assertEqual(q['video_id'], 'lc-big-buck-bunny')
                self.assertIsNone(q['gold_start_ms'])
                self.assertEqual(ev.relevant_ids(q, self.docs), set())
                continue
            self.assertLessEqual(q['gold_end_ms'], durations[q['video_id']])
            cues = [by_id[i] for i in ev.relevant_ids(q, self.docs)]
            self.assertTrue(cues)
            self.assertEqual(q['gold_start_ms'], min(c['start_ms'] for c in cues))
            self.assertEqual(q['gold_end_ms'], max(c['end_ms'] for c in cues))
            self.assertIn(q['supporting_phrase'].casefold(),
                          ' '.join(c['text'] for c in sorted(cues, key=lambda c: c['start_ms'])).casefold())
            # Questions must be paraphrases, not source-caption truncations.
            self.assertFalse(any(q['question'].casefold() in c['text'].casefold() for c in cues))

    def test_validation_rejects_fake_evidence_and_invalid_intervals(self):
        for field, value in [('supporting_phrase', 'NOT PRESENT IN THE REAL CUES'),
                             ('gold_end_ms', 999999999), ('gold_start_ms', -1)]:
            cases = copy.deepcopy(self.cases)
            cases[0][field] = value
            with self.subTest(field=field), self.assertRaises(ValueError):
                ev.validate_cases(cases, self.docs, self.metadata)
        cases = copy.deepcopy(self.cases)
        q = next(q for q in cases if not q['evidence_available'])
        q['gold_start_ms'] = 0
        with self.assertRaises(ValueError):
            ev.validate_cases(cases, self.docs, self.metadata)

    def test_real_all_arm_repeated_rankings_and_video_isolation(self):
        # All cases, rather than an implementation-mirroring expected score list.
        global_index = ev.RetrievalIndex(self.docs)
        singles = {}
        for q in self.cases:
            v = q['video_id']
            if v not in singles:
                singles[v] = ev.RetrievalIndex([d for d in self.docs if d['video_id'] == v])
            for arm in ev.ARMS:
                a = global_index.search(arm, q['question'])
                self.assertEqual(a, global_index.search(arm, q['question']))
                b = singles[v].search(arm, q['question'])
                self.assertEqual(b, singles[v].search(arm, q['question']))
                self.assertEqual(len(a), len(set(a)))
                self.assertLessEqual(len(a), 10)
                self.assertTrue(all(i.startswith(v + ':') for i in b))


class RetrievalBehaviorTest(unittest.TestCase):
    def test_tokenization_preserves_technical_tokens_and_cjk_bigrams(self):
        self.assertEqual(ev.tokenize_bm25('C++ MySQL8.4 中文术语'),
                         ['c++', 'mysql8.4', '中文', '文术', '术语'])
        self.assertIn('a3:sql', ev.hybrid_features('MySQL'))
        self.assertIn('c3:中文词', ev.hybrid_features('中文词'))

    def test_bm25_hand_calculated_okapi_score(self):
        index = ev.Bm25Index([{'id': 'x', 'text': 'needle needle'}, {'id': 'y', 'text': 'hay'}])
        expected = math.log(2) * 2 * 2.2 / (2 + 1.2 * (.25 + .75 * 2 / 1.5))
        self.assertAlmostEqual(index.scores('needle')[0], expected)
        self.assertEqual(set(index.scores('needle')), {0})

    def test_256_dimensions_and_unit_cosine(self):
        index = ev.HashedTfidfIndex(fixture())
        self.assertEqual(index.dimensions, 256)
        self.assertTrue(all(0 <= b < 256 for vec in index.vectors for b in vec))
        self.assertAlmostEqual(index.scores(fixture()[0]['text'])[0], 1)
        self.assertEqual(index.scores(''), {})

    def test_coarse_windows_do_not_cross_videos_or_languages(self):
        docs = fixture()
        by_i = {i: d for i, d in enumerate(docs)}
        for stride in (150000, 300000):
            index = ev.RetrievalIndex(docs, stride_ms=stride)
            for window in index.windows:
                self.assertEqual(len({(by_i[i]['video_id'], by_i[i]['caption_lang'])
                                      for i in window['members']}), 1)
            for arm in ev.ARMS:
                self.assertEqual(index.search(arm, 'colored pointers metadata')[0], 'a:en:0')
                self.assertEqual(index.search(arm, ''), [])
        with self.assertRaises(ValueError):
            ev.RetrievalIndex(docs, stride_ms=1000)

    def test_two_stage_does_not_resurrect_cues_outside_coarse_pool(self):
        docs = fixture()
        index = ev.RetrievalIndex(docs, coarse_k=1)
        result = index.search(ev.ARMS[2], 'colored pointers metadata')
        self.assertTrue(result)
        self.assertNotIn('a:en:2', result)
        self.assertNotIn('b:en:0', result)
        # No lexical overlap means no coarse recall; vector collisions cannot
        # quietly produce a confident contextual result.
        self.assertEqual(index.search(ev.ARMS[2], '从未出现的术语'), [])

    def test_relevance_respects_video_language_and_open_interval_edges(self):
        docs = fixture()
        q = {'evidence_available': True, 'video_id': 'a', 'caption_lang': 'en',
             'gold_start_ms': 9000, 'gold_end_ms': 16000}
        self.assertEqual(ev.relevant_ids(q, docs), {'a:en:1'})
        q['caption_lang'] = 'zh'
        self.assertEqual(ev.relevant_ids(q, docs), set())

    def test_reproducible_across_fresh_hash_seeds(self):
        code = (
            'import runpy,json; '
            "e=runpy.run_path('evals/retrieval/evaluate_long_retrieval.py'); "
            'd=' + repr(fixture()) + '; '
            "i=e['RetrievalIndex'](d); "
            "print(json.dumps([i.search(a,'colored pointers metadata') for a in e['ARMS']]))"
        )
        results = []
        for seed in ('1', '987654321'):
            env = {'PYTHONHASHSEED': seed, 'PYTHONDONTWRITEBYTECODE': '1',
                   'PYTHONIOENCODING': 'utf-8'}
            results.append(subprocess.check_output([sys.executable, '-B', '-c', code],
                                                  cwd=ev.ROOT, env=env, text=True))
        self.assertEqual(results[0], results[1])


class MetricsAndStatisticsTest(unittest.TestCase):
    def test_known_ranking_metrics_and_duplicate_rejection(self):
        m = ev.metrics_for_ranking(['irrelevant', 'b', 'a'], {'a', 'b'})
        self.assertEqual(m['recall_at_1'], 0)
        self.assertEqual(m['recall_at_5'], 1)
        self.assertEqual(m['hit_rate_at_5'], 1)
        self.assertEqual(m['mrr_at_10'], .5)
        self.assertAlmostEqual(m['ndcg_at_10'],
                               (1 / math.log2(3) + .5) / (1 + 1 / math.log2(3)))
        self.assertEqual(ev.metrics_for_ranking([], set()), {m: 0 for m in ev.METRICS})
        self.assertEqual(ev.metrics_for_ranking(['a'], {'a', 'b'})['recall_at_1'], .5)
        with self.assertRaises(ValueError):
            ev.metrics_for_ranking(['a', 'a'], {'a'})

    def test_identical_and_single_pair_statistics(self):
        same = ev.paired_test([.1, .4], [.1, .4], resamples=100)
        self.assertEqual(same['bootstrap_95_ci'], [0, 0])
        self.assertEqual(same['permutation_p_value_two_sided'], 1)
        one = ev.paired_test([1], [0], resamples=100)
        self.assertEqual(one['bootstrap_95_ci'], [1, 1])
        self.assertEqual(one['permutation_p_value_two_sided'], 1)

    def test_exact_permutation_known_answer_and_symmetry(self):
        a = ev.paired_test([1] * 4, [0] * 4, resamples=100)
        b = ev.paired_test([0] * 4, [1] * 4, resamples=100)
        self.assertEqual(a['permutation_p_value_two_sided'], .125)
        self.assertEqual(a['permutation_p_value_two_sided'], b['permutation_p_value_two_sided'])
        self.assertEqual(a['bootstrap_95_ci'], [1, 1])
        self.assertEqual(b['bootstrap_95_ci'], [-1, -1])

    def test_monte_carlo_and_cluster_reproducibility(self):
        args = ([1] * 20, [0] * 20)
        a = ev.paired_test(*args, resamples=300)
        self.assertEqual(a, ev.paired_test(*args, resamples=300))
        self.assertEqual(a['permutation_method'], 'monte_carlo_plus_one')
        self.assertGreater(a['permutation_p_value_two_sided'], 0)
        clustered = ev.paired_test(*args, clusters=['one'] * 10 + ['two'] * 10, resamples=100)
        self.assertEqual(clustered['resampling_unit_count'], 2)
        self.assertEqual(clustered['permutation_p_value_two_sided'], .5)

    def test_invalid_statistics_inputs_and_quantiles(self):
        for a, b, n in [([], [], 10), ([1], [], 10), ([math.nan], [0], 10), ([1], [0], 0)]:
            with self.subTest(a=a, b=b, n=n), self.assertRaises(ValueError):
                ev.paired_test(a, b, resamples=n)
        with self.assertRaises(ValueError):
            ev.paired_test([1], [0], clusters=[])
        self.assertEqual(ev.quantile([1, 2, 3, 4], .5), 2.5)
        with self.assertRaises(ValueError):
            ev.quantile([], .5)


class ReportAuditTest(unittest.TestCase):
    def assertMetricTreeClose(self, actual, expected, places=12):
        if isinstance(actual, dict) and isinstance(expected, dict):
            self.assertEqual(set(actual.keys()), set(expected.keys()))
            for key in expected:
                self.assertMetricTreeClose(actual[key], expected[key], places=places)
        elif isinstance(actual, list) and isinstance(expected, list):
            self.assertEqual(len(actual), len(expected))
            for a, b in zip(actual, expected):
                self.assertMetricTreeClose(a, b, places=places)
        elif (isinstance(actual, (int, float)) and isinstance(expected, (int, float))
              and not isinstance(actual, bool) and not isinstance(expected, bool)
              and (isinstance(actual, float) or isinstance(expected, float))):
            self.assertAlmostEqual(actual, expected, places=places)
        else:
            self.assertEqual(actual, expected)

    def test_metric_tree_tolerance_handles_libm_ulp_and_rejects_drift(self):
        # macOS ARM64 and Linux x86_64 libm math.log2 can differ by 1-2 ULPs (~2e-16).
        self.assertMetricTreeClose({'ndcg_at_10': 0.7573821447149967, 'count': 75},
                                   {'ndcg_at_10': 0.7573821447149965, 'count': 75})
        with self.assertRaises(AssertionError):
            self.assertMetricTreeClose({'ndcg_at_10': 0.757382}, {'ndcg_at_10': 0.757383})
        with self.assertRaises(AssertionError):
            self.assertMetricTreeClose({'count': 75}, {'count': 74})

    def test_report_denominators_rankings_aggregates_and_paired_deltas(self):
        path = ev.ROOT / 'evals/reports/s22-long-retrieval-eval-2026-12-29.json'
        report = json.loads(path.read_text(encoding='utf8'))
        docs, cases, metadata = ev.load_corpus()
        case_map = {q['id']: q for q in cases}
        self.assertEqual(report['evaluator_sha256'], hashlib.sha256(MODULE_PATH.read_bytes()).hexdigest())
        self.assertEqual(report['corpus']['cases_sha256'], metadata['cases_sha256'])
        self.assertEqual(report['corpus']['index_sha256'], metadata['index_sha256'])
        self.assertEqual(report['corpus']['sources'], metadata['sources'])
        self.assertFalse(report['live_paid_llm_asr_called'])
        self.assertFalse(report['network_called'])
        for mode, results in report['modes'].items():
            self.assertEqual(len(results['per_query']), 78)
            for row in results['per_query']:
                gold = ev.relevant_ids(case_map[row['id']], docs)
                self.assertEqual(row['relevant_cue_count'], len(gold))
                for arm in ev.ARMS:
                    self.assertMetricTreeClose(
                        row['arms'][arm]['metrics'],
                        ev.metrics_for_ranking(row['arms'][arm]['ranked_ids'], gold),
                    )
            for arm in ev.ARMS:
                self.assertMetricTreeClose(results['all'][arm], ev.summarize(results['per_query'], arm))
            for baseline in ev.ARMS[:2]:
                comparison = results['paired_comparisons'][ev.ARMS[2] + '_minus_' + baseline]
                for group, metrics in comparison.items():
                    rows = [r for r in results['per_query'] if r['evidence_available']
                            and (group == 'all' or r['query_type'] == group)]
                    for metric, test in metrics.items():
                        expected = sum(r['arms'][ev.ARMS[2]]['metrics'][metric] -
                                       r['arms'][baseline]['metrics'][metric] for r in rows) / len(rows)
                        self.assertAlmostEqual(test['mean_delta'], expected)
                        self.assertLessEqual(*test['bootstrap_95_ci'])
                        self.assertGreaterEqual(test['permutation_p_value_two_sided'], 0)
                        self.assertLessEqual(test['permutation_p_value_two_sided'], 1)


if __name__ == '__main__':
    unittest.main()
