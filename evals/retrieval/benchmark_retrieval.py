#!/usr/bin/env python3
"""Offline 50-query retrieval benchmark: Legacy LIKE2 vs BM25 (CJK bigram + English token).

Standard-library only. Computes exact Recall@5, MRR@10, and nDCG@10 over a deterministic
bilingual technical video/interview corpus so retrieval upgrades are backed by hard numbers.
"""
from __future__ import annotations

import json
import math
import re
from pathlib import Path
from typing import Iterable

TOKEN_RE = re.compile(r"[a-z0-9_+#.-]+|[\u4e00-\u9fff]+", re.IGNORECASE)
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
    return {
        "benchmark": "OFFLINE_RETRIEVAL_50Q",
        "data_origin": "synthetic_fixture",
        "document_count": len(docs),
        "query_count": len(queries),
        "like2": like2_res,
        "bm25": bm25_res,
        "delta_bm25_minus_like2": {
            "recall_at_5": round(bm25_res["recall_at_5"] - like2_res["recall_at_5"], 4),
            "mrr_at_10": round(bm25_res["mrr_at_10"] - like2_res["mrr_at_10"], 4),
            "ndcg_at_10": round(bm25_res["ndcg_at_10"] - like2_res["ndcg_at_10"], 4),
        },
    }


def main() -> int:
    corpus_path = Path(__file__).with_name("queries-50.json")
    report = evaluate_corpus(json.loads(corpus_path.read_text(encoding="utf-8")))
    print(json.dumps(report, ensure_ascii=False, indent=2))
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
