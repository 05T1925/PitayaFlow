#!/usr/bin/env python3
"""Reproducible paired comparison for direct evidence feeds and tool loops.

The evaluator intentionally uses only the Python standard library. It refuses an
unpaired denominator and keeps synthetic results separate from live-provider
claims. The input is either a JSON array of cases or an object with ``cases`` and
``data_origin`` fields.
"""
from __future__ import annotations

import argparse
import json
import math
import statistics
import sys
from pathlib import Path
from typing import Any

METRICS = ("valid_report", "citation_error_count", "turns", "ttft_ms", "total_tokens", "total_ms")
ORIGINS = {"synthetic_fixture", "live_provider"}
DECISIONS = {"KEEP_TOOL_LOOP", "SHRINK_TO_DIRECT_FEED", "HYBRID_ADAPTIVE_ROUTE", "INSUFFICIENT_LIVE_DATA"}


class EvaluationError(ValueError):
    """Raised when the fixed paired denominator cannot be established."""


def _number(value: Any, field: str, case_id: str) -> float:
    if isinstance(value, bool) or not isinstance(value, (int, float)) or not math.isfinite(float(value)):
        raise EvaluationError(f"{case_id}.{field} must be a finite number")
    if float(value) < 0:
        raise EvaluationError(f"{case_id}.{field} must be non-negative")
    return float(value)


def _valid_report(value: Any, case_id: str) -> bool:
    if not isinstance(value, bool):
        raise EvaluationError(f"{case_id}.valid_report must be boolean")
    return value


def _normalise_cases(raw_cases: Any) -> list[dict[str, Any]]:
    if not isinstance(raw_cases, list) or not raw_cases:
        raise EvaluationError("cases must be a non-empty array")
    normalised: list[dict[str, Any]] = []
    seen: set[str] = set()
    for index, raw in enumerate(raw_cases):
        if not isinstance(raw, dict):
            raise EvaluationError(f"case {index} must be an object")
        case_id = raw.get("case_id", raw.get("id"))
        if not isinstance(case_id, str) or not case_id.strip():
            raise EvaluationError(f"case {index} is missing case_id")
        case_id = case_id.strip()
        if case_id in seen:
            raise EvaluationError(f"duplicate case_id: {case_id}")
        seen.add(case_id)
        direct = raw.get("direct_feed")
        tool = raw.get("tool_loop")
        if not isinstance(direct, dict) or not isinstance(tool, dict):
            raise EvaluationError(f"{case_id} must contain direct_feed and tool_loop")
        row: dict[str, Any] = {"case_id": case_id}
        for name, group in (("direct_feed", direct), ("tool_loop", tool)):
            for metric in METRICS:
                if metric not in group:
                    raise EvaluationError(f"{case_id}.{name}.{metric} is required")
                row[f"{name}.{metric}"] = (
                    _valid_report(group[metric], f"{case_id}.{name}")
                    if metric == "valid_report"
                    else _number(group[metric], f"{name}.{metric}", case_id)
                )
        normalised.append(row)
    return normalised


def _percentile(values: list[float], percentile: float) -> float | None:
    if not values:
        return None
    ordered = sorted(values)
    if len(ordered) == 1:
        return ordered[0]
    position = (len(ordered) - 1) * percentile
    lower = math.floor(position)
    upper = math.ceil(position)
    if lower == upper:
        return ordered[lower]
    return ordered[lower] + (ordered[upper] - ordered[lower]) * (position - lower)


def _round(value: float | None) -> float | None:
    return None if value is None else round(value, 4)


def _group_summary(rows: list[dict[str, Any]], group: str) -> dict[str, Any]:
    count = len(rows)
    valid = sum(1 for row in rows if row[f"{group}.valid_report"])
    citation_errors = sum(row[f"{group}.citation_error_count"] for row in rows)
    ttft = [row[f"{group}.ttft_ms"] for row in rows]
    return {
        "valid_report_rate": _round(valid / count),
        "citation_error_rate": _round(citation_errors / count),
        "average_turns": _round(statistics.fmean(row[f"{group}.turns"] for row in rows)),
        "p50_ttft_ms": _round(_percentile(ttft, 0.50)),
        "p95_ttft_ms": _round(_percentile(ttft, 0.95)),
        "average_total_tokens": _round(statistics.fmean(row[f"{group}.total_tokens"] for row in rows)),
        "average_total_ms": _round(statistics.fmean(row[f"{group}.total_ms"] for row in rows)),
        "total_tokens": int(sum(row[f"{group}.total_tokens"] for row in rows)),
        "total_ms": int(sum(row[f"{group}.total_ms"] for row in rows)),
    }


def mcnemar_exact_p(direct_only: int, tool_only: int) -> float:
    """Two-sided exact binomial McNemar test p-value for paired binary outcomes."""
    n = direct_only + tool_only
    if n == 0:
        return 1.0
    k = min(direct_only, tool_only)
    tail = sum(math.comb(n, i) for i in range(k + 1)) / (2 ** n)
    return min(1.0, round(2.0 * tail, 6))


def _mcnemar_summary(rows: list[dict[str, Any]]) -> dict[str, Any]:
    both_valid = sum(1 for row in rows if row["direct_feed.valid_report"] and row["tool_loop.valid_report"])
    direct_only = sum(1 for row in rows if row["direct_feed.valid_report"] and not row["tool_loop.valid_report"])
    tool_only = sum(1 for row in rows if not row["direct_feed.valid_report"] and row["tool_loop.valid_report"])
    both_invalid = sum(1 for row in rows if not row["direct_feed.valid_report"] and not row["tool_loop.valid_report"])
    p_value = mcnemar_exact_p(direct_only, tool_only)
    return {
        "both_valid": both_valid,
        "direct_only_valid": direct_only,
        "tool_only_valid": tool_only,
        "both_invalid": both_invalid,
        "discordant_pairs": direct_only + tool_only,
        "p_value": p_value,
        "significant_at_0_05": p_value < 0.05,
    }


def decide(summary: dict[str, Any], data_origin: str) -> str:
    """Apply PF-027/PF-034's conservative paired stop rule to a computed summary."""
    if data_origin != "live_provider":
        return "INSUFFICIENT_LIVE_DATA"
    direct = summary["direct_feed"]
    tool = summary["tool_loop"]
    mcnemar = summary.get("mcnemar_paired_test") or {}
    if tool["valid_report_rate"] > direct["valid_report_rate"] and tool["citation_error_rate"] <= direct["citation_error_rate"]:
        if mcnemar.get("direct_only_valid", 0) > 0 and mcnemar.get("tool_only_valid", 0) > 0:
            return "HYBRID_ADAPTIVE_ROUTE"
        return "KEEP_TOOL_LOOP"
    return "SHRINK_TO_DIRECT_FEED"


def evaluate(payload: Any) -> dict[str, Any]:
    if isinstance(payload, list):
        data_origin = "synthetic_fixture"
        raw_cases = payload
    elif isinstance(payload, dict):
        data_origin = payload.get("data_origin", "synthetic_fixture")
        raw_cases = payload.get("cases")
    else:
        raise EvaluationError("input must be an object or array")
    if data_origin not in ORIGINS:
        raise EvaluationError(f"data_origin must be one of {sorted(ORIGINS)}")
    rows = _normalise_cases(raw_cases)
    summary = {"direct_feed": _group_summary(rows, "direct_feed"), "tool_loop": _group_summary(rows, "tool_loop")}
    deltas: dict[str, Any] = {}
    for metric in ("valid_report_rate", "citation_error_rate", "average_turns", "p50_ttft_ms", "p95_ttft_ms", "average_total_tokens", "average_total_ms"):
        deltas[metric] = _round(summary["tool_loop"][metric] - summary["direct_feed"][metric])
    summary["paired_delta_tool_minus_direct"] = deltas
    summary["mcnemar_paired_test"] = _mcnemar_summary(rows)
    result = {
        "experiment": "E2_AGENT_NECESSITY",
        "data_origin": data_origin,
        "case_count": len(rows),
        "cases": [row["case_id"] for row in rows],
        "summary": summary,
    }
    result["decision"] = decide(summary, data_origin)
    return result


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("input", type=Path)
    parser.add_argument("--output", type=Path)
    args = parser.parse_args(argv)
    try:
        payload = json.loads(args.input.read_text(encoding="utf-8"))
        result = evaluate(payload)
    except (OSError, json.JSONDecodeError, EvaluationError) as error:
        print(f"E2 input error: {error}", file=sys.stderr)
        return 2
    rendered = json.dumps(result, ensure_ascii=False, indent=2) + "\n"
    if args.output:
        args.output.write_text(rendered, encoding="utf-8")
    else:
        print(rendered, end="")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
