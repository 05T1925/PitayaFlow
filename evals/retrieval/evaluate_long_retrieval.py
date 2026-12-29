#!/usr/bin/env python3
"""Offline long-caption retrieval; standard library, no network/model calls.

All arms return original unique cues. Relevance requires the correct video,
caption language and positive overlap with the manually annotated interval.
Conventional Recall = recovered relevant cues / all relevant cues. Hit rate
separately measures whether any evidence is located (the legacy convention).
Rankers never see gold, supporting phrases, query_type, titles or translations.
"""
from __future__ import annotations

import argparse
from collections import Counter, defaultdict
import hashlib
import html
import itertools
import json
import math
from pathlib import Path
import platform
import random
import re
import statistics
import time

ROOT = Path(__file__).resolve().parents[2]
MEDIA = ROOT / 'apps/web/public/demo-media-long'
CASES = Path(__file__).with_name('long-cases-78.json')
SEED = 20261229
ARMS = ('cue_bm25', 'cue_hybrid_rrf', 'window5m_two_stage')
QUERY_TYPES = ('detail_term', 'multi_cue_concept', 'section_summary')
METRICS = ('recall_at_1', 'recall_at_5', 'recall_at_10', 'mrr_at_10',
           'ndcg_at_10', 'hit_rate_at_1', 'hit_rate_at_5', 'hit_rate_at_10')
TOKEN_RE = re.compile(r'[a-z][a-z0-9]*(?:\+\+|\+|#)|[a-z0-9][a-z0-9_.-]*|[\u4e00-\u9fff]+', re.I)
CJK_RE = re.compile(r'^[\u4e00-\u9fff]+$')
TIME_RE = re.compile(r'^(\d{2,}:\d{2}:\d{2}\.\d{3})\s+-->\s+(\d{2,}:\d{2}:\d{2}\.\d{3})')


def tokenize_bm25(text: str) -> list[str]:
    """Same CJK bigrams / English technical tokens as the existing benchmark."""
    out = []
    for raw in TOKEN_RE.findall(text.lower()):
        if CJK_RE.fullmatch(raw) and len(raw) > 1:
            out.extend(raw[i:i + 2] for i in range(len(raw) - 1))
        else:
            out.append(raw)
    return out


def hybrid_features(text: str) -> list[str]:
    """Existing C1/C2/C3 CJK, A3 English substrings and word feature rules."""
    out = []
    for raw in TOKEN_RE.findall(text.lower()):
        if CJK_RE.fullmatch(raw):
            if len(raw) == 1:
                out.append('c1:' + raw)
            for n in (2, 3):
                out.extend(f'c{n}:' + raw[i:i + n] for i in range(len(raw) - n + 1))
        else:
            out.append('w:' + raw)
            out.extend('a3:' + raw[i:i + 3] for i in range(len(raw) - 2))
    return out


def timestamp_ms(value: str) -> int:
    h, m, s = value.split(':')
    sec, ms = s.split('.')
    return ((int(h) * 60 + int(m)) * 60 + int(sec)) * 1000 + int(ms)


def read_vtt(path: Path) -> list[dict]:
    text = path.read_text(encoding='utf-8-sig')
    if not text.startswith('WEBVTT'):
        raise ValueError(f'Not WebVTT: {path.name}')
    out = []
    for block in re.split(r'\n\s*\n', text.replace('\r\n', '\n')):
        lines = block.strip().splitlines()
        if not lines or lines[0].startswith(('WEBVTT', 'NOTE', 'STYLE', 'REGION')):
            continue
        found = [(i, m) for i, line in enumerate(lines) if (m := TIME_RE.match(line))]
        if len(found) != 1:
            raise ValueError(f'Malformed cue: {path.name}')
        pos, match = found[0]
        body = html.unescape(re.sub(r'<[^>]+>', '', ' '.join(lines[pos + 1:]))).strip()
        if not body:
            raise ValueError(f'Empty cue: {path.name}')
        out.append({'start_ms': timestamp_ms(match[1]), 'end_ms': timestamp_ms(match[2]), 'text': body})
    return out


def load_corpus(media: Path = MEDIA, cases_path: Path = CASES) -> tuple[list[dict], list[dict], dict]:
    index_path = media / 'index.json'
    items = json.loads(index_path.read_text(encoding='utf-8'))['items']
    case_file = json.loads(cases_path.read_text(encoding='utf-8'))
    docs, sources = [], []
    expected_files = set()
    for item in items:
        for track in item['captions']:
            if '..' in track['src'].split('/'):
                raise ValueError('Invalid caption reference')
            path = media / 'captions' / Path(track['src']).name
            expected_files.add(path.name)
            cues = read_vtt(path)
            if cues != track['cues']:
                raise ValueError(f'Index and VTT differ: {path.name}')
            previous = -1
            for i, cue in enumerate(cues):
                if not 0 <= cue['start_ms'] < cue['end_ms'] <= item['duration_ms']:
                    raise ValueError(f'Out-of-duration cue: {path.name}/{i}')
                if cue['start_ms'] < previous:
                    raise ValueError(f'Unsorted cues: {path.name}')
                previous = cue['start_ms']
                docs.append(dict(cue, id=f"{item['id']}:{track['lang']}:{i:05d}",
                                 video_id=item['id'], caption_lang=track['lang']))
            sources.append({'path': f'apps/web/public/demo-media-long/captions/{path.name}',
                            'sha256': hashlib.sha256(path.read_bytes()).hexdigest(), 'cue_count': len(cues)})
    if expected_files != {p.name for p in (media / 'captions').glob('*.vtt')}:
        raise ValueError('Unreferenced or missing caption file')
    metadata = {
        'video_count': len(items), 'captioned_video_count': len({d['video_id'] for d in docs}),
        'cue_count': len(docs), 'duration_ms': sum(x['duration_ms'] for x in items),
        'duration_hours': sum(x['duration_ms'] for x in items) / 3600000,
        'videos': [{'video_id': x['id'], 'duration_ms': x['duration_ms'],
                    'cue_count': sum(len(t['cues']) for t in x['captions'])} for x in items],
        'sources': sources, 'index_sha256': hashlib.sha256(index_path.read_bytes()).hexdigest(),
        'cases_sha256': hashlib.sha256(cases_path.read_bytes()).hexdigest(),
        'requested_cue_count': 8361, 'current_minus_requested_cues': len(docs) - 8361,
        'count_discrepancy': 'Current VTTs include 56 + 110 Chinese reading cues absent from the earlier 8,361-cue report.',
    }
    validate_cases(case_file['cases'], docs, metadata)
    return docs, case_file['cases'], metadata


def relevant_ids(case: dict, docs: list[dict]) -> set[str]:
    if not case['evidence_available']:
        return set()
    return {d['id'] for d in docs if d['video_id'] == case['video_id']
            and d['caption_lang'] == case['caption_lang']
            and d['start_ms'] < case['gold_end_ms'] and d['end_ms'] > case['gold_start_ms']}


def validate_cases(cases: list[dict], docs: list[dict], metadata: dict) -> None:
    videos = {x['video_id']: x for x in metadata['videos']}
    if len(cases) != 78 or len({q['id'] for q in cases}) != 78:
        raise ValueError('Expected 78 unique cases')
    if Counter((q['video_id'], q['query_type']) for q in cases) != Counter(
            {(v, t): 1 for v in videos for t in QUERY_TYPES}):
        raise ValueError('All 26 titles need one case of each query type')
    by_id = {d['id']: d for d in docs}
    for case in cases:
        if not case['question'].strip():
            raise ValueError('Empty question')
        if not case['evidence_available']:
            if (videos[case['video_id']]['cue_count'] or case['gold_start_ms'] is not None
                    or case['gold_end_ms'] is not None or case['supporting_phrase']):
                raise ValueError('Unavailable evidence must have no invented gold')
            continue
        start, end = case['gold_start_ms'], case['gold_end_ms']
        if not 0 <= start < end <= videos[case['video_id']]['duration_ms']:
            raise ValueError(f"Invalid gold: {case['id']}")
        rel = relevant_ids(case, docs)
        if not rel:
            raise ValueError(f"Gold has no cues: {case['id']}")
        cues = sorted((by_id[i] for i in rel), key=lambda d: (d['start_ms'], d['id']))
        if (start, end) != (cues[0]['start_ms'], cues[-1]['end_ms']):
            raise ValueError(f"Gold must use exact cue boundaries: {case['id']}")
        phrase = case['supporting_phrase'].casefold()
        if not phrase or phrase not in ' '.join(c['text'] for c in cues).casefold():
            raise ValueError(f"Unsupported phrase: {case['id']}")
        if case['query_type'] != 'detail_term' and len(cues) < 2:
            raise ValueError('Concept and section questions require multiple cues')
        if case['query_type'] == 'section_summary' and not 180000 <= end - start <= 300000:
            raise ValueError(f"Section must span 3-5 minutes: {case['id']}")


def ordered(scores: dict[int, float], docs: list[dict], limit: int) -> list[int]:
    return sorted((i for i, s in scores.items() if s > 0), key=lambda i: (-scores[i], docs[i]['id']))[:limit]


class Bm25Index:
    def __init__(self, docs: list[dict], k1: float = 1.2, b: float = .75):
        self.docs, self.k1, self.b = docs, k1, b
        self.postings = defaultdict(list)
        self.lengths = []
        for i, doc in enumerate(docs):
            tokens = tokenize_bm25(doc['text'])
            self.lengths.append(len(tokens))
            for tok, freq in Counter(tokens).items():
                self.postings[tok].append((i, freq))
        self.avgdl = (statistics.mean(self.lengths) if self.lengths else 1) or 1

    def scores(self, query: str, allowed: set[int] | None = None) -> dict[int, float]:
        scores = defaultdict(float)
        n = len(self.docs)
        for tok in tokenize_bm25(query):
            postings = self.postings.get(tok, ())
            idf = math.log(1 + (n - len(postings) + .5) / (len(postings) + .5))
            for i, freq in postings:
                if allowed is not None and i not in allowed:
                    continue
                denom = freq + self.k1 * (1 - self.b + self.b * self.lengths[i] / self.avgdl)
                scores[i] += idf * freq * (self.k1 + 1) / denom
        return dict(scores)


def feature_bin(feature: str, dimensions: int = 256) -> int:
    # Python hash() is salted; use a stable digest for cross-process replay.
    return int.from_bytes(hashlib.blake2b(feature.encode('utf-8'), digest_size=8).digest(), 'big') % dimensions


class HashedTfidfIndex:
    """256 real-valued dimensions; unsigned hashing, bin-level TF-IDF."""
    def __init__(self, docs: list[dict], dimensions: int = 256):
        self.dimensions = dimensions
        counts = [Counter(feature_bin(f, dimensions) for f in hybrid_features(d['text'])) for d in docs]
        df = Counter(bin_id for count in counts for bin_id in count)
        self.idf = [math.log(1 + (len(docs) + 1) / (df.get(i, 0) + 1)) for i in range(dimensions)]
        self.vectors = [self.vector(c) for c in counts]
        self.postings = defaultdict(list)
        for i, vec in enumerate(self.vectors):
            for b, value in vec.items():
                self.postings[b].append((i, value))

    def vector(self, counts: Counter) -> dict[int, float]:
        raw = {i: (1 + math.log(c)) * self.idf[i] for i, c in counts.items()}
        norm = math.sqrt(sum(v * v for v in raw.values())) or 1
        return {i: value / norm for i, value in raw.items()}

    def scores(self, query: str, allowed: set[int] | None = None) -> dict[int, float]:
        counts = Counter(feature_bin(f, self.dimensions) for f in hybrid_features(query))
        scores = defaultdict(float)
        for b, weight in self.vector(counts).items():
            for i, value in self.postings[b]:
                if allowed is not None and i not in allowed:
                    continue
                scores[i] += weight * value
        return dict(scores)


def rrf(rankings: list[list[int]], k: int = 60) -> dict[int, float]:
    scores = defaultdict(float)
    for ranking in rankings:
        for rank, i in enumerate(ranking, 1):
            scores[i] += 1 / (k + rank)
    return dict(scores)


class RetrievalIndex:
    def __init__(self, docs: list[dict], window_ms: int = 300000, stride_ms: int = 150000,
                 coarse_k: int = 6, fusion_depth: int = 20):
        if window_ms != 300000 or stride_ms not in (150000, 300000):
            raise ValueError('Use 5-minute windows with 150s or 300s stride')
        if coarse_k < 1 or fusion_depth < 10:
            raise ValueError('Invalid retrieval depth')
        self.docs, self.coarse_k, self.fusion_depth = docs, coarse_k, fusion_depth
        self.bm25 = Bm25Index(docs)
        self.vector = HashedTfidfIndex(docs)
        self.windows = []
        groups = defaultdict(list)
        for i, d in enumerate(docs):
            groups[(d['video_id'], d['caption_lang'])].append(i)
        for (video_id, lang), indexes in sorted(groups.items()):
            duration = max(docs[i]['end_ms'] for i in indexes)
            for start in range(0, duration, stride_ms):
                members = [i for i in indexes if docs[i]['start_ms'] < start + window_ms and docs[i]['end_ms'] > start]
                if members:
                    self.windows.append({'id': f'{video_id}:{lang}:{start:010d}',
                                         'members': members, 'text': ' '.join(docs[i]['text'] for i in members)})
        self.window_bm25 = Bm25Index(self.windows)

    def search(self, arm: str, query: str, top_k: int = 10) -> list[str]:
        if arm not in ARMS:
            raise ValueError('Unknown arm')
        if arm == ARMS[2]:
            # Coarse first, then score only the recalled original cue candidates.
            coarse = self.window_bm25.scores(query)
            windows = ordered(coarse, self.windows, self.coarse_k)
            candidates = {i for w in windows for i in self.windows[w]['members']}
            bm = self.bm25.scores(query, candidates)
            vec = self.vector.scores(query, candidates)
            cue_fused = rrf([ordered(bm, self.docs, self.fusion_depth),
                             ordered(vec, self.docs, self.fusion_depth)])
            context = {}
            maximum = max((coarse[w] for w in windows), default=1)
            for w in windows:
                for i in self.windows[w]['members']:
                    context[i] = max(context.get(i, 0), coarse[w] / maximum)
            fused = {i: .65 * cue_fused.get(i, 0) * 61 / 2 + .35 * context[i] for i in candidates}
            return [self.docs[i]['id'] for i in ordered(fused, self.docs, top_k)]
        bm = self.bm25.scores(query)
        if arm == ARMS[0]:
            result = ordered(bm, self.docs, top_k)
        else:
            vec = self.vector.scores(query)
            fused = rrf([ordered(bm, self.docs, self.fusion_depth), ordered(vec, self.docs, self.fusion_depth)])
            result = ordered(fused, self.docs, top_k)
        return [self.docs[i]['id'] for i in result]


def metrics_for_ranking(ranked: list[str], relevant: set[str]) -> dict[str, float]:
    if len(ranked) != len(set(ranked)):
        raise ValueError('Duplicate result ids')
    values = {}
    for k in (1, 5, 10):
        found = len(set(ranked[:k]) & relevant)
        values[f'recall_at_{k}'] = found / len(relevant) if relevant else 0
        values[f'hit_rate_at_{k}'] = float(found > 0)
    ranks = [r for r, i in enumerate(ranked[:10], 1) if i in relevant]
    values['mrr_at_10'] = 1 / ranks[0] if ranks else 0
    dcg = sum(1 / math.log2(r + 1) for r in ranks)
    ideal = sum(1 / math.log2(r + 1) for r in range(1, min(len(relevant), 10) + 1))
    values['ndcg_at_10'] = dcg / ideal if ideal else 0
    return values


def quantile(values: list[float], probability: float) -> float:
    if not values or not 0 <= probability <= 1:
        raise ValueError('Quantile requires samples and probability in [0,1]')
    ordered_values = sorted(values)
    p = (len(values) - 1) * probability
    lo, hi = math.floor(p), math.ceil(p)
    return ordered_values[lo] + (ordered_values[hi] - ordered_values[lo]) * (p - lo)


def paired_test(candidate: list[float], baseline: list[float], seed: int = SEED,
                resamples: int = 10000, clusters: list[str] | None = None) -> dict:
    """Percentile paired bootstrap and two-sided paired sign permutation.

    Optional title blocks expose the three-question-per-title dependence.
    Sign enumeration is exact for <=16 nonzero units; otherwise use Monte Carlo
    with a plus-one correction. P-values are unadjusted exploratory evidence.
    """
    if not candidate or len(candidate) != len(baseline) or resamples < 1:
        raise ValueError('Need nonempty paired samples and positive resamples')
    if any(not math.isfinite(x) for x in candidate + baseline):
        raise ValueError('Samples must be finite')
    differences = [a - b for a, b in zip(candidate, baseline)]
    if clusters is not None and len(clusters) != len(differences):
        raise ValueError('Cluster count differs from pair count')
    grouped = defaultdict(list)
    for i, delta in enumerate(differences):
        grouped[clusters[i] if clusters is not None else str(i)].append(delta)
    blocks = list(grouped.values())
    rng = random.Random(seed)
    bootstrap = []
    for _ in range(resamples):
        sample = [blocks[rng.randrange(len(blocks))] for _ in blocks]
        bootstrap.append(sum(map(sum, sample)) / sum(map(len, sample)))
    nonzero = [sum(block) for block in blocks if sum(block) != 0]
    observed = abs(sum(differences))
    if len(nonzero) <= 16:
        extreme = total = 0
        for signs in itertools.product((-1, 1), repeat=len(nonzero)):
            total += 1
            extreme += abs(sum(s * d for s, d in zip(signs, nonzero))) >= observed - 1e-12
        pvalue, method = extreme / total, 'exact_sign_enumeration'
    else:
        rng = random.Random(seed + 1)
        extreme = 0
        for _ in range(resamples):
            value = abs(sum(d if rng.getrandbits(1) else -d for d in nonzero))
            extreme += value >= observed - 1e-12
        pvalue, method = (extreme + 1) / (resamples + 1), 'monte_carlo_plus_one'
    return {'mean_delta': statistics.mean(differences),
            'bootstrap_95_ci': [quantile(bootstrap, .025), quantile(bootstrap, .975)],
            'permutation_p_value_two_sided': pvalue, 'permutation_method': method,
            'pair_count': len(differences), 'resampling_unit_count': len(blocks),
            'resamples': resamples, 'seed': seed}


def summarize(rows: list[dict], arm: str) -> dict:
    valid = [r for r in rows if r['evidence_available']]
    values = {m: statistics.mean(r['arms'][arm]['metrics'][m] for r in valid) for m in METRICS}
    timings = [t for r in valid for t in r['arms'][arm]['elapsed_ms_samples']]
    return {'answerable_query_count': len(valid), 'planned_query_count': len(rows), **values,
            'latency_ms': {'p50': quantile(timings, .5), 'p95': quantile(timings, .95), 'sample_count': len(timings)},
            'all_planned_cases_zero_credit_sensitivity': {
                m: sum(r['arms'][arm]['metrics'][m] for r in rows) / len(rows) for m in METRICS}}


def compare(rows: list[dict], resamples: int) -> dict:
    out = {}
    for baseline in ARMS[:2]:
        key = ARMS[2] + '_minus_' + baseline
        out[key] = {}
        for group in ('all',) + QUERY_TYPES:
            selected = [r for r in rows if r['evidence_available'] and (group == 'all' or r['query_type'] == group)]
            out[key][group] = {}
            for metric in METRICS:
                a = [r['arms'][ARMS[2]]['metrics'][metric] for r in selected]
                b = [r['arms'][baseline]['metrics'][metric] for r in selected]
                result = paired_test(a, b, resamples=resamples)
                if group == 'all':
                    result['title_cluster_sensitivity'] = paired_test(
                        a, b, resamples=resamples, clusters=[r['video_id'] for r in selected])
                out[key][group][metric] = result
    return out


def evaluate(docs: list[dict], cases: list[dict], metadata: dict, stride_ms: int = 150000,
             timing_repeats: int = 3, resamples: int = 10000) -> dict:
    if timing_repeats < 1:
        raise ValueError('timing_repeats must be positive')
    report = {
        'schema': 'pitayaflow.long-retrieval-eval.v1', 'date': '2026-12-29', 'task': 'S22-A PF-027',
        'live_paid_llm_asr_called': False, 'network_called': False, 'seed': SEED,
        'runtime': {'python': platform.python_version(), 'system': platform.system(),
                    'machine': platform.machine()},
        'evaluator_sha256': hashlib.sha256(Path(__file__).read_bytes()).hexdigest(),
        'corpus': metadata, 'planned_queries': len(cases),
        'answerable_queries': sum(q['evidence_available'] for q in cases),
        'unanswerable_cases': [q for q in cases if not q['evidence_available']],
        'requirement_status': {
            'all_26_titles_represented': True, '78_subtitle_supported_queries_possible': False,
            'requested_8361_matches_current_files': False,
            'blocking_reason': 'One no-dialogue title has no captions; current VTT files contain 8,527 cues. No evidence is fabricated and no existing cues are removed.'},
        'protocol': {
            'arms': list(ARMS), 'window_ms': 300000, 'stride_ms': stride_ms,
            'coarse_top_windows': 6, 'fusion_depth': 20, 'rrf_k': 60,
            'cue_fusion_parity': 'Both hybrid arms use the same top-20 BM25 and cosine lists with RRF k=60; the window arm ranks these within its coarse candidate pool.',
            'window_fusion': '.65 * cue_RRF * 61/2 + .35 * max_normalized_window_BM25',
            'vector_dimensions': 256, 'hash': 'unsigned blake2b-64 modulo 256; bin TF-IDF',
            'bm25': {'k1': 1.2, 'b': .75}, 'timing_repeats': timing_repeats, 'statistics_resamples': resamples,
            'scope': 'Single-video indexes include all tracks of that video; global includes every VTT cue. Identical pools for all arms. No title or translated text enrichment.',
            'relevance': 'Binary correct-video/language positive gold-interval overlap; unique cue IDs; zero timestamp tolerance; section gold 3-5 minutes.',
            'recall': 'Recovered relevant cue count / all relevant cue count, macro-average across queries.',
            'hit_rate': 'At least one relevant cue in top k; localization success (legacy benchmark recall convention).',
            'ndcg': 'Binary cue gain; IDCG uses min(total relevant cues,10). Window-sized outputs are never scored.',
            'statistics': 'Paired percentile bootstrap CI and two-sided sign permutation on per-query deltas; overall title-cluster sensitivity also reported. Unadjusted exploratory p-values.',
            'determinism': 'Rankings, relevance and statistics replay exactly on identical bytes/configuration/Python version. Measured wall-clock latency and build time inherently vary.',
            'timing': 'Warm in-process search after one unmeasured search per query/arm; I/O/build excluded, arm order rotates per query/repeat, no result memoization. P50/P95 use supported cases only. Not backend/production latency.',
            'annotation': 'Questions authored before ranker execution; one author, no independent relevance audit or held-out tuning. No Chinese-English translation in any arm.'},
        'modes': {}}
    doc_by_id = {d['id']: d for d in docs}
    for mode in ('single_video', 'global_26_videos'):
        started = time.perf_counter()
        if mode == 'single_video':
            indexes = {v['video_id']: RetrievalIndex([d for d in docs if d['video_id'] == v['video_id']],
                                                    stride_ms=stride_ms) for v in metadata['videos']}
        else:
            indexes = {'global': RetrievalIndex(docs, stride_ms=stride_ms)}
        build_ms = (time.perf_counter() - started) * 1000
        rows = []
        for qi, q in enumerate(cases):
            index = indexes[q['video_id'] if mode == 'single_video' else 'global']
            row = {k: q[k] for k in ('id', 'video_id', 'query_type', 'question', 'gold_start_ms', 'gold_end_ms', 'evidence_available')}
            relevant = relevant_ids(q, docs)
            row.update(relevant_cue_count=len(relevant), arms={a: {'elapsed_ms_samples': []} for a in ARMS})
            for arm in ARMS:
                index.search(arm, q['question'])
            for repeat in range(timing_repeats):
                order = list(ARMS)
                offset = (qi + repeat) % len(ARMS)
                for arm in order[offset:] + order[:offset]:
                    started = time.perf_counter_ns()
                    ranked = index.search(arm, q['question'])
                    elapsed = (time.perf_counter_ns() - started) / 1000000
                    if repeat and row['arms'][arm]['ranked_ids'] != ranked:
                        raise AssertionError('Nondeterministic ranking')
                    row['arms'][arm].update(ranked_ids=ranked, metrics=metrics_for_ranking(ranked, relevant))
                    row['arms'][arm]['elapsed_ms_samples'].append(elapsed)
            for arm in ARMS:
                ranked = row['arms'][arm]['ranked_ids']
                row['arms'][arm]['top_results'] = [
                    {k: doc_by_id[i][k] for k in ('id', 'video_id', 'caption_lang', 'start_ms', 'end_ms')} for i in ranked]
            rows.append(row)
        report['modes'][mode] = {
            'index_build_ms': build_ms, 'all': {a: summarize(rows, a) for a in ARMS},
            'by_query_type': {t: {a: summarize([r for r in rows if r['query_type'] == t], a) for a in ARMS} for t in QUERY_TYPES},
            'paired_comparisons': compare(rows, resamples), 'per_query': rows}
    evidence = {}
    for mode, results in report['modes'].items():
        evidence[mode] = {}
        for baseline in ARMS[:2]:
            comparison = results['paired_comparisons'][ARMS[2] + '_minus_' + baseline]['all']
            evidence[mode][baseline] = {m: comparison[m] for m in
                                       ('hit_rate_at_5', 'mrr_at_10', 'ndcg_at_10')}
    report['decision'] = {
        'status': 'EXPLORATORY_OFFLINE_ONLY',
        'architecture_verdict': 'DEFER_BACKEND_IMPLEMENTATION',
        'recommendation_zh': '当前证据不足以支持后端默认落码五分钟窗口两阶段检索。应同时审视单片定位、跨片检索的 Top-5 命中率、MRR 与置信区间；不能只依据长段落 nDCG 的改善作决定。保留现有方案，先独立复核标注，再用真实学习者留出问题验证固定参数。',
        'evidence': evidence,
        'limitations': [
            '75 supported questions; three silent-video questions have no subtitle gold and are reported separately.',
            'Historical 8,361 cues changed to 8,527; this is a current-file benchmark, not a historical-byte replay.',
            'No semantic embeddings, translation, answer generation or paid models. Mostly Chinese queries over English captions are a lexical limitation.',
            'A summary-interval hit proves location, not multi-cue answer coverage or summary quality.',
            'Three queries per title are correlated; title-cluster sensitivity is reported. No independent annotation or production study.',
            '256-dimensional unsigned subword hashing collisions can create spurious similarities.']}
    return report


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--out', type=Path, required=True)
    parser.add_argument('--stride-ms', type=int, choices=(150000, 300000), default=150000)
    parser.add_argument('--timing-repeats', type=int, default=3)
    parser.add_argument('--resamples', type=int, default=10000)
    args = parser.parse_args()
    docs, cases, metadata = load_corpus()
    report = evaluate(docs, cases, metadata, args.stride_ms, args.timing_repeats, args.resamples)
    args.out.write_text(json.dumps(report, ensure_ascii=False, indent=2) + '\n', encoding='utf-8')
    print(json.dumps({'out': args.out.as_posix(), 'cues': len(docs), 'planned_queries': len(cases),
                      'answerable_queries': report['answerable_queries'],
                      'modes': {m: v['all'] for m, v in report['modes'].items()}}, ensure_ascii=False, indent=2))
    return 0


if __name__ == '__main__':
    raise SystemExit(main())
