#!/usr/bin/env python3
"""Offline 50-query 3-way retrieval benchmark:
1) Legacy LIKE2 (sliding bigrams)
2) BM25 (CJK bigram + English technical tokens)
3) LocalHybrid RRF (BM25 + char n-gram / word TF-IDF cosine fused via Reciprocal Rank Fusion k=60,
   mirroring LocalHybridVectorRetriever C2+C3+A3+W)

Standard-library only. Computes exact Recall@5, MRR@10, and nDCG@10 over a deterministic
bilingual technical video/interview corpus so retrieval upgrades are backed by hard numbers.
"""
from __future__ import annotations

import json
import math
import re
from pathlib import Path

TOKEN_RE = re.compile(r"[a-z][a-z0-9]*(?:\+\+|\+|#)|[a-z0-9][a-z0-9_.-]*|[\u4e00-\u9fff]+", re.IGNORECASE)
CJK_RE = re.compile(r"^[\u4e00-\u9fff]+$")


def tokenize_bm25(text: str) -> list[str]:
    tokens: list[str] = []
    for raw in TOKEN_RE.findall((text or "").lower()):
        if CJK_RE.match(raw):
            if len(raw) == 1:
                tokens.append(raw)
            else:
                tokens.extend(raw[i:i + 2] for i in range(len(raw) - 1))
        else:
            tokens.append(raw)
    return tokens


def tokenize_hybrid_features(text: str) -> list[str]:
    """Mirrors LocalHybridVectorRetriever: C2 + C3 + A3 + word tokens."""
    feats: list[str] = []
    for raw in TOKEN_RE.findall((text or "").lower()):
        if CJK_RE.match(raw):
            if len(raw) == 1:
                feats.append("c1:" + raw)
            else:
                feats.extend("c2:" + raw[i:i + 2] for i in range(len(raw) - 1))
                if len(raw) >= 3:
                    feats.extend("c3:" + raw[i:i + 3] for i in range(len(raw) - 2))
        else:
            feats.append("w:" + raw)
            if len(raw) >= 3:
                feats.extend("a3:" + raw[i:i + 3] for i in range(len(raw) - 2))
    return feats


def legacy_like2_score(query: str, doc_text: str) -> float:
    """Faithfully reproduces VideoSearchService.questionGrams() sliding 2-char bigrams (capped at 64)."""
    q = (query or "").strip().lower()
    d = (doc_text or "").lower()
    if not q:
        return 0.0
    grams: list[str] = []
    seen: set[str] = set()
    for part in re.findall(r"[a-z0-9_+#.-]+|[\u4e00-\u9fff]+", q):
        if len(part) < 2:
            continue
        if CJK_RE.match(part):
            for i in range(len(part) - 1):
                g = part[i:i + 2]
                if g not in seen and len(grams) < 64:
                    seen.add(g)
                    grams.append(g)
        else:
            if part not in seen and len(grams) < 64:
                seen.add(part)
                grams.append(part)
    if not grams and len(q) >= 2:
        grams = [q[:2]]
    return float(sum(1 for g in grams if g in d))


class Bm25Index:
    def __init__(self, docs: list[dict[str, str]], k1: float = 1.2, b: float = 0.75) -> None:
        self.docs = docs
        self.k1 = k1
        self.b = b
        self.doc_tokens = [tokenize_bm25(d["text"]) for d in docs]
        self.doc_lens = [len(t) for t in self.doc_tokens]
        self.avgdl = (sum(self.doc_lens) / len(self.doc_lens)) if self.doc_lens else 1.0
        self.df: dict[str, int] = {}
        self.tfs: list[dict[str, int]] = []
        for toks in self.doc_tokens:
            tf: dict[str, int] = {}
            for tok in toks:
                tf[tok] = tf.get(tok, 0) + 1
            self.tfs.append(tf)
            for tok in tf:
                self.df[tok] = self.df.get(tok, 0) + 1
        self.n = len(docs)

    def search(self, query: str, top_k: int = 10) -> list[str]:
        q_toks = tokenize_bm25(query)
        scored: list[tuple[float, str]] = []
        for idx, doc in enumerate(self.docs):
            tf = self.tfs[idx]
            dl = self.doc_lens[idx]
            score = 0.0
            for tok in q_toks:
                freq = tf.get(tok, 0)
                if freq == 0:
                    continue
                df = self.df.get(tok, 0)
                idf = math.log(1.0 + (self.n - df + 0.5) / (df + 0.5))
                denom = freq + self.k1 * (1.0 - self.b + self.b * (dl / self.avgdl))
                score += idf * (freq * (self.k1 + 1.0) / denom)
            scored.append((score, doc["id"]))
        scored.sort(key=lambda pair: (-pair[0], pair[1]))
        return [doc_id for score, doc_id in scored[:top_k] if score > 0.0]


class LocalHybridRrfIndex:
    """Deterministic BM25 + subword TF-IDF cosine hybrid fused with Reciprocal Rank Fusion (k=60)."""

    def __init__(self, docs: list[dict[str, str]], bm25: Bm25Index, rrf_k: int = 60) -> None:
        self.docs = docs
        self.bm25 = bm25
        self.rrf_k = rrf_k
        self.n = len(docs)
        doc_feats = [tokenize_hybrid_features(d["text"]) for d in docs]
        self.df: dict[str, int] = {}
        raw_tfs: list[dict[str, int]] = []
        for feats in doc_feats:
            tf: dict[str, int] = {}
            for f in feats:
                tf[f] = tf.get(f, 0) + 1
            raw_tfs.append(tf)
            for f in tf:
                self.df[f] = self.df.get(f, 0) + 1
        self.vectors: list[dict[str, float]] = []
        self.norms: list[float] = []
        for tf in raw_tfs:
            vec: dict[str, float] = {}
            sq_sum = 0.0
            for f, c in tf.items():
                idf = math.log(1.0 + (self.n + 1.0) / (self.df.get(f, 0) + 1.0))
                w = (1.0 + math.log(c)) * idf
                vec[f] = w
                sq_sum += w * w
            self.vectors.append(vec)
            self.norms.append(math.sqrt(sq_sum) if sq_sum > 0.0 else 1.0)

    def _search_vector(self, query: str, top_k: int = 20) -> list[str]:
        q_feats = tokenize_hybrid_features(query)
        q_tf: dict[str, int] = {}
        for f in q_feats:
            q_tf[f] = q_tf.get(f, 0) + 1
        q_vec: dict[str, float] = {}
        q_sq = 0.0
        for f, c in q_tf.items():
            idf = math.log(1.0 + (self.n + 1.0) / (self.df.get(f, 0) + 1.0))
            w = (1.0 + math.log(c)) * idf
            q_vec[f] = w
            q_sq += w * w
        q_norm = math.sqrt(q_sq) if q_sq > 0.0 else 1.0
        scored: list[tuple[float, str]] = []
        for idx, doc in enumerate(self.docs):
            vec = self.vectors[idx]
            dot = sum(qw * vec.get(f, 0.0) for f, qw in q_vec.items())
            cos = dot / (q_norm * self.norms[idx])
            if cos > 0.0:
                scored.append((cos, doc["id"]))
        scored.sort(key=lambda pair: (-pair[0], pair[1]))
        return [doc_id for _, doc_id in scored[:top_k]]

    def search(self, query: str, top_k: int = 10) -> list[str]:
        bm25_ids = self.bm25.search(query, top_k=20)
        vec_ids = self._search_vector(query, top_k=20)
        fused: dict[str, float] = {}
        for rank, doc_id in enumerate(bm25_ids, start=1):
            fused[doc_id] = fused.get(doc_id, 0.0) + 1.0 / (self.rrf_k + rank)
        for rank, doc_id in enumerate(vec_ids, start=1):
            fused[doc_id] = fused.get(doc_id, 0.0) + 1.0 / (self.rrf_k + rank)
        ordered = sorted(fused.items(), key=lambda pair: (-pair[1], pair[0]))
        return [doc_id for doc_id, _ in ordered[:top_k]]


def search_like2(docs: list[dict[str, str]], query: str, top_k: int = 10) -> list[str]:
    scored = [(legacy_like2_score(query, d["text"]), d["id"]) for d in docs]
    scored.sort(key=lambda pair: (-pair[0], pair[1]))
    return [doc_id for score, doc_id in scored[:top_k] if score > 0.0]


def metrics_for_ranking(ranked: list[str], relevant: set[str]) -> tuple[float, float, float]:
    recall5 = 1.0 if any(doc_id in relevant for doc_id in ranked[:5]) else 0.0
    mrr10 = 0.0
    dcg = 0.0
    for rank, doc_id in enumerate(ranked[:10], start=1):
        if doc_id in relevant:
            if mrr10 == 0.0:
                mrr10 = 1.0 / rank
            dcg += 1.0 / math.log2(rank + 1)
    idcg = sum(1.0 / math.log2(rank + 1) for rank in range(1, min(len(relevant), 10) + 1))
    ndcg10 = dcg / idcg if idcg > 0 else 0.0
    return recall5, mrr10, ndcg10


def evaluate_corpus(corpus: dict) -> dict:
    docs = corpus["documents"]
    queries = corpus["queries"]
    bm25 = Bm25Index(docs)
    hybrid = LocalHybridRrfIndex(docs, bm25)

    def summarize(ranker) -> dict:
        r5_sum = mrr_sum = ndcg_sum = 0.0
        for q in queries:
            rel = set(q["relevant_ids"])
            ranked = ranker(q["query"])
            r5, mrr, ndcg = metrics_for_ranking(ranked, rel)
            r5_sum += r5
            mrr_sum += mrr
            ndcg_sum += ndcg
        n = max(1, len(queries))
        return {
            "recall_at_5": round(r5_sum / n, 4),
            "mrr_at_10": round(mrr_sum / n, 4),
            "ndcg_at_10": round(ndcg_sum / n, 4),
        }

    like2_res = summarize(lambda q: search_like2(docs, q, 10))
    bm25_res = summarize(lambda q: bm25.search(q, 10))
    hybrid_res = summarize(lambda q: hybrid.search(q, 10))
    return {
        "benchmark": "OFFLINE_RETRIEVAL_50Q_THREE_WAY",
        "data_origin": "synthetic_fixture",
        "document_count": len(docs),
        "query_count": len(queries),
        "like2": like2_res,
        "bm25": bm25_res,
        "local_hybrid_rrf": hybrid_res,
        "delta_bm25_minus_like2": {
            "recall_at_5": round(bm25_res["recall_at_5"] - like2_res["recall_at_5"], 4),
            "mrr_at_10": round(bm25_res["mrr_at_10"] - like2_res["mrr_at_10"], 4),
            "ndcg_at_10": round(bm25_res["ndcg_at_10"] - like2_res["ndcg_at_10"], 4),
        },
        "delta_hybrid_minus_like2": {
            "recall_at_5": round(hybrid_res["recall_at_5"] - like2_res["recall_at_5"], 4),
            "mrr_at_10": round(hybrid_res["mrr_at_10"] - like2_res["mrr_at_10"], 4),
            "ndcg_at_10": round(hybrid_res["ndcg_at_10"] - like2_res["ndcg_at_10"], 4),
        },
    }


def main() -> int:
    corpus_path = Path(__file__).with_name("queries-50.json")
    report = evaluate_corpus(json.loads(corpus_path.read_text(encoding="utf-8")))
    print(json.dumps(report, ensure_ascii=False, indent=2))
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
