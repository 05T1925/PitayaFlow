#!/usr/bin/env python3
"""在同一组引文上离线对照绑定、逐句核验和一次定向补搜，回放失败轨迹。"""

from __future__ import annotations

import argparse
import json
import math
from pathlib import Path
from time import perf_counter_ns
from typing import Any

import evaluate_claims as claims

ROOT = Path(__file__).resolve().parent
PAIR_FILE = ROOT / "sentence-audit-pairs-40.json"
FAILURE_FILE = ROOT / "failure-replay-cases-10.json"
LEGACY = "legacy_binding_only"
AUDIT = "sentence_audit_only"
TARGETED = "sentence_audit_plus_targeted_search"
SEARCH = "TARGETED_EVIDENCE_SEARCH"
ABSTAIN = "ABSTAIN_INSUFFICIENT"


def load_json(path: Path) -> dict[str, Any]:
    return json.loads(path.read_text(encoding="utf-8"))


def segments_for(pair: dict) -> list[dict]:
    raw = pair["source_segment"]
    return [raw] if isinstance(raw, dict) else raw


def allowed(segment: dict) -> bool:
    source = segment["source_type"].strip().upper()
    return source in claims.ALLOWED_SOURCE_TYPES and source not in claims.FORBIDDEN_SOURCE_TYPES


def verify_group(segments: list[dict], sentence: str) -> claims.Verdict:
    if not segments:
        return claims.Verdict(claims.STATUS_INSUFFICIENT, "SEGMENT_NOT_FOUND", claims.BOUNDARY_UNMATCHED, -1, "UNKNOWN")
    for segment in segments:
        if not allowed(segment):
            return claims.Verdict(claims.STATUS_CONTRADICTED, "FORBIDDEN_SOURCE_TYPE", claims.BOUNDARY_UNMATCHED,
                                  segment["start_ms"], segment["source_type"])
    if any(not s["segment_id"].strip() or not s["text"].strip() for s in segments):
        reason = "PARTIAL_CITATION_GAP" if len(segments) > 1 else "QUOTE_NOT_FOUND"
        return claims.Verdict(claims.STATUS_INSUFFICIENT, reason, claims.BOUNDARY_UNMATCHED, -1, "UNKNOWN")
    text = "\n".join(segment["text"].strip() for segment in segments)
    return claims.verify_claim(source_type=segments[0]["source_type"], segment_text=text, quote=text,
                               start_ms=min(s["start_ms"] for s in segments), assertion=sentence)


def action_for(verdict: claims.Verdict) -> str:
    reason = verdict.reason_code
    if reason == "VERIFIED":
        return "NONE"
    if reason in {"CONDITION_OMITTED", "CONDITIONAL_TO_FACT"}:
        return "SHOW_ORIGINAL_AND_SUGGEST_REWRITE"
    if reason in {"NUMERIC_MISMATCH", "ANTONYM_CONFLICT", "POLARITY_REVERSAL", "NEGATED_BOUNDARY"}:
        return "REPLACE_WITH_VERIFIED_QUOTE"
    if reason in {"QUOTE_NOT_FOUND", "SEGMENT_NOT_FOUND", "UNGROUNDED_CLAIM", "UNGROUNDED_ENTITY",
                  "UNGROUNDED_NUMERIC", "PARTIAL_CITATION_GAP", "PARTIAL_BOUNDARY"}:
        return SEARCH
    return "REJECT_PUBLISH"


def targeted_search(segments: list[dict], sentence: str, pool: list[dict]) -> dict | None:
    existing = {s["segment_id"] for s in segments}
    missing = claims.extract_content_tokens(sentence)
    for segment in segments:
        missing -= claims.extract_content_tokens(segment["text"])
    best, best_score = None, 0
    for candidate in pool:
        if not allowed(candidate) or not candidate["segment_id"].strip() or candidate["segment_id"] in existing:
            continue
        score = len(missing & claims.extract_content_tokens(candidate["text"]))
        if score > best_score:
            best, best_score = candidate, score
    return best


def evaluate_sample(pair: dict, sample: str) -> dict:
    sentence = pair[sample + "_paraphrase"]
    segments = segments_for(pair)
    latency = {}
    start = perf_counter_ns()
    bound = bool(segments) and all(s["segment_id"].strip() and s["text"].strip() for s in segments)
    legacy = claims.STATUS_SUPPORTED if bound else claims.STATUS_INSUFFICIENT
    latency[LEGACY] = perf_counter_ns() - start

    start = perf_counter_ns()
    verdict = verify_group(segments, sentence)
    action = action_for(verdict)
    latency[AUDIT] = perf_counter_ns() - start

    start = perf_counter_ns()
    final = verify_group(segments, sentence)
    requested = action_for(final) == SEARCH
    candidate = None
    if requested:
        candidate = targeted_search(segments, sentence, pair.get("targeted_evidence_pool", []))
        if candidate:
            final = verify_group([*segments, candidate], sentence)
    final_action = action_for(final)
    if final_action == SEARCH:
        final_action = ABSTAIN
    latency[TARGETED] = perf_counter_ns() - start

    expected = (claims.STATUS_SUPPORTED, "VERIFIED", "NONE") if sample == "valid" else (
        pair["expected_drift_status"], pair["expected_drift_reason"], pair["expected_drift_action"])
    return {
        "pair_id": pair["pair_id"], "category": pair["category"], "sample": sample, "sentence": sentence,
        LEGACY: legacy, AUDIT: verdict.status, TARGETED: final.status,
        "reason_code": verdict.reason_code, "recommended_action": action,
        "targeted_reason": final.reason_code, "targeted_action": final_action,
        "targeted_segment_id": candidate["segment_id"] if candidate else None,
        "targeted_hit": candidate is not None and final.status != claims.STATUS_INSUFFICIENT,
        "requests": int(requested), "latency_ns": latency,
        "matched": (verdict.status, verdict.reason_code, action) == expected,
    }


def arm_metrics(rows: list[dict], arm: str) -> dict:
    valid = [row for row in rows if row["sample"] == "valid"]
    drifted = [row for row in rows if row["sample"] == "drifted"]
    requests = sum(row["requests"] for row in rows) if arm == TARGETED else 0
    hits = sum(row["targeted_hit"] for row in rows) if arm == TARGETED else 0
    latencies = sorted(row["latency_ns"][arm] for row in rows)
    return {
        "total": len(rows),
        "false_accept_rate": sum(r[arm] == claims.STATUS_SUPPORTED for r in drifted) / len(drifted),
        "false_reject_rate": sum(r[arm] != claims.STATUS_SUPPORTED for r in valid) / len(valid),
        "abstain_rate": sum(r[arm] == claims.STATUS_INSUFFICIENT for r in rows) / len(rows),
        "targeted_hit_rate": hits / requests if requests else 0.0,
        "avg_requests": requests / len(rows),
        "p95_ms": latencies[math.ceil(len(rows) * 0.95) - 1] / 1_000_000,
    }


def evaluate_pairs(path: Path = PAIR_FILE) -> dict:
    pairs = load_json(path)["pairs"]
    if len(pairs) != 40 or len({p["pair_id"] for p in pairs}) != 40:
        raise ValueError("同引文对照须包含 40 个不同的 pair_id")
    rows = [evaluate_sample(pair, sample) for pair in pairs for sample in ("valid", "drifted")]
    return {
        "dataset": {"path": path.name, "pairs": len(pairs), "samples": len(rows)},
        "matched": sum(row["matched"] for row in rows),
        "arms": {arm: arm_metrics(rows, arm) for arm in (LEGACY, AUDIT, TARGETED)},
        "pair_results": rows,
    }


def diagnose(case: dict) -> tuple[str, str, str]:
    if (case["input_version"] != case["current_input_version"]
            or case["evidence_revision"] != case["current_evidence_revision"]):
        return "version", "VERSION_DRIFT", "REJECT_PUBLISH"
    candidates = {s["segment_id"]: s for s in case["retrieved_candidates"]}
    served = set(case["served_segments"])
    cited = case["cited_segments"]
    required = set(case["required_segment_ids"])
    if not required <= candidates.keys() or not required <= served:
        return "recall", "RECALL_MISS", SEARCH
    if not set(cited) <= served.intersection(candidates) or not required.issubset(cited):
        return "citation", "WRONG_CITATION", "REPLACE_WITH_VERIFIED_QUOTE"
    if not required and not cited and not case["answer"].strip():
        return "abstention", "VALID_ABSTENTION", ABSTAIN
    verdict = verify_group([candidates[sid] for sid in cited], case["answer"])
    if verdict.status == claims.STATUS_SUPPORTED:
        return "verified", "SUPPORTED", "NONE"
    return "claim", "CLAIM_DRIFT", action_for(verdict)


def replay_failure(case: dict) -> dict:
    stage, category, action = diagnose(case)
    return {
        "case_id": case["case_id"], "actual_failure_stage": stage, "actual_category": category,
        "actual_action": action, "precise": (stage, category, action) == (
            case["expected_failure_stage"], case["expected_category"], case["expected_action"]),
    }


def replay_failures(path: Path = FAILURE_FILE) -> dict:
    cases = load_json(path)["cases"]
    results = [replay_failure(case) for case in cases]
    precise = sum(row["precise"] for row in results)
    return {"total": len(results), "precise": precise, "cases": results,
            "all_precise": precise == len(results) == len({c["case_id"] for c in cases}) == 10}


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description="句级证据核验与失败回放评测")
    parser.add_argument("--summary", action="store_true", help="仅输出三组指标与逐例回放结果")
    parser.add_argument("--pairs", type=Path, default=PAIR_FILE)
    parser.add_argument("--failures", type=Path, default=FAILURE_FILE)
    args = parser.parse_args(argv)
    audit = evaluate_pairs(args.pairs)
    replay = replay_failures(args.failures)
    if args.summary:
        del audit["pair_results"]
    print(json.dumps({"sentence_audit": audit, "failure_replay": replay}, ensure_ascii=False, indent=2))
    targeted = audit["arms"][TARGETED]
    passed = audit["matched"] == 80 and replay["all_precise"] and not (
        targeted["false_accept_rate"] or targeted["false_reject_rate"])
    return 0 if passed else 1


if __name__ == "__main__":
    raise SystemExit(main())
