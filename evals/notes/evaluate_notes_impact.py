#!/usr/bin/env python3
"""课程笔记字幕变更章节影响预览与保人工修订局部重算离线评测（10 份多章课程 × 3 种受控变更 = 30 组配对用例）。"""

from __future__ import annotations

import argparse
from dataclasses import dataclass
import hashlib
import json
from pathlib import Path
import re
import unicodedata
from typing import Any

ROOT = Path(__file__).resolve().parent
DATASET_FILE = ROOT / "chapter-impact-10.json"

DEFAULT_MIN_CHAPTER_MS = 240_000
DEFAULT_TARGET_CHAPTER_MS = 480_000
DEFAULT_MAX_CHAPTER_MS = 900_000
DEFAULT_MIN_GAP_MS = 3_000
DEFAULT_MAX_CHAPTERS = 12

BOUNDARY_DRIFT_TOLERANCE_MS = 1_000
AMBIGUOUS_OFFSET_MS = 2_000

IMPACT_REUSABLE_REBIND = "REUSABLE_REBIND"
IMPACT_TEXT_CHANGED = "TEXT_CHANGED"
IMPACT_BOUNDARY_CHANGED = "BOUNDARY_CHANGED"
IMPACT_REBIND_REVIEW = "REBIND_REVIEW"

ACTION_REBIND_ONLY = "REBIND_ONLY"
ACTION_RECOMPUTE = "RECOMPUTE"
ACTION_REVIEW_REQUIRED = "REVIEW_REQUIRED"
ACTION_PRESERVE_MANUAL = "PRESERVE_MANUAL"

QUOTABLE_NARRATION_ORIGINS = {
    "ASR", "PUBLISHER_ASR", "COMMUNITY_SUB", "AUTHOR_FILE", "LOCAL_ASR",
    "MANUAL", "SYNTHETIC", "SYNTHETIC_SCRIPT",
}
QUOTABLE_VISUAL_ORIGINS = {"OCR", "MANUAL", "SYNTHETIC", "SYNTHETIC_SCRIPT"}


def wire_origin(origin: str | None) -> str:
    norm = (origin or "UNKNOWN").strip().upper() or "UNKNOWN"
    return "SYNTHETIC_SCRIPT" if norm == "SYNTHETIC" else norm


def can_quote(source_type: str | None, origin: str | None) -> bool:
    st = (source_type or "NARRATION").strip().upper()
    org = wire_origin(origin)
    if st == "NARRATION":
        return org in QUOTABLE_NARRATION_ORIGINS
    if st == "VISUAL":
        return org in QUOTABLE_VISUAL_ORIGINS
    return False


def normalize_text(text: str | None) -> str:
    if not text:
        return ""
    norm = unicodedata.normalize("NFKC", text)
    return re.sub(r"\s+", " ", norm).strip()


def clip_text(text: str | None, max_chars: int = 120) -> str:
    clean = (text or "").strip()
    return clean if len(clean) <= max_chars else clean[: max_chars - 1] + "…"


def sha256_hex(text: str) -> str:
    return hashlib.sha256((text or "").encode("utf-8")).hexdigest()


@dataclass(frozen=True)
class PlannedChapter:
    chapter_no: int
    start_ms: int
    end_ms: int
    units: list[dict[str, Any]]


def plan_chapters(
    duration_ms: int,
    raw_segments: list[dict[str, Any]],
    min_chapter_ms: int = DEFAULT_MIN_CHAPTER_MS,
    target_chapter_ms: int = DEFAULT_TARGET_CHAPTER_MS,
    max_chapter_ms: int = DEFAULT_MAX_CHAPTER_MS,
    min_gap_ms: int = DEFAULT_MIN_GAP_MS,
    max_chapters: int = DEFAULT_MAX_CHAPTERS,
) -> list[PlannedChapter]:
    """与 Java ChapterPlanner.plan 完全同源的确定性章节切分算法。"""
    eligible = [
        seg for seg in raw_segments
        if can_quote(seg.get("source_type", "NARRATION"), seg.get("origin"))
        and (seg.get("text") or "").strip()
    ]
    sorted_units = sorted(eligible, key=lambda u: (int(u["start_ms"]), int(u["segment_id"])))
    if not sorted_units:
        return []

    candidates: list[tuple[int, int, bool]] = []
    for i in range(len(sorted_units) - 1):
        left = sorted_units[i]
        right = sorted_units[i + 1]
        gap = int(right["start_ms"]) - int(left["end_ms"])
        if gap >= min_gap_ms:
            mid = int(left["end_ms"]) + (gap // 2)
            candidates.append((mid, gap, True))
        elif int(right["start_ms"]) > int(left["start_ms"]):
            boundary = min(max(int(left["end_ms"]), int(right["start_ms"])), duration_ms)
            candidates.append((boundary, max(0, gap), False))

    cut_points = [0]
    start = 0
    while start + max_chapter_ms < duration_ms:
        window_min = start + min_chapter_ms
        window_target = start + target_chapter_ms
        window_max = min(duration_ms, start + max_chapter_ms)

        best_pause: tuple[int, int, bool] | None = None
        best_boundary: tuple[int, int, bool] | None = None
        for cand in candidates:
            at_ms, gap_ms, is_pause = cand
            if at_ms < window_min or at_ms > window_max:
                continue
            if is_pause:
                if (
                    best_pause is None
                    or gap_ms > best_pause[1]
                    or (gap_ms == best_pause[1] and abs(at_ms - window_target) < abs(best_pause[0] - window_target))
                    or (
                        gap_ms == best_pause[1]
                        and abs(at_ms - window_target) == abs(best_pause[0] - window_target)
                        and at_ms < best_pause[0]
                    )
                ):
                    best_pause = cand
            if (
                best_boundary is None
                or abs(at_ms - window_target) < abs(best_boundary[0] - window_target)
                or (
                    abs(at_ms - window_target) == abs(best_boundary[0] - window_target)
                    and at_ms < best_boundary[0]
                )
            ):
                best_boundary = cand

        chosen = best_pause if best_pause is not None else best_boundary
        if chosen is None or chosen[0] <= start or chosen[0] >= duration_ms:
            break
        cut_points.append(chosen[0])
        start = chosen[0]
        if len(cut_points) > max_chapters + 2:
            raise ValueError("NOTES_TOO_LONG")
    cut_points.append(duration_ms)

    if len(cut_points) >= 3 and (cut_points[-1] - cut_points[-2]) < min_chapter_ms:
        cut_points.pop(-2)

    chapter_count = len(cut_points) - 1
    if chapter_count > max_chapters:
        raise ValueError("NOTES_TOO_LONG")

    chapters: list[PlannedChapter] = []
    for idx in range(chapter_count):
        c_start = cut_points[idx]
        c_end = cut_points[idx + 1]
        is_last = idx == chapter_count - 1
        members = [
            u for u in sorted_units
            if int(u["start_ms"]) >= c_start and (int(u["start_ms"]) <= c_end if is_last else int(u["start_ms"]) < c_end)
        ]
        chapters.append(PlannedChapter(idx + 1, c_start, c_end, members))
    return chapters


def build_existing_chapters(
    planned: list[PlannedChapter],
    manual_revision_chapters: list[int],
) -> list[dict[str, Any]]:
    manual_set = set(manual_revision_chapters)
    out: list[dict[str, Any]] = []
    for ch in planned:
        rev_count = 1 if ch.chapter_no in manual_set else 0
        key_points = [
            {
                "text": (f"【人工精修】{clip_text(u['text'], 180)}" if rev_count > 0 else clip_text(u["text"], 220)),
                "citations": [
                    {
                        "unit_id": f"u{u['segment_id']}",
                        "segment_id": int(u["segment_id"]),
                        "start_ms": int(u["start_ms"]),
                        "end_ms": int(u["end_ms"]),
                        "origin": wire_origin(u.get("origin")),
                        "quote": clip_text(u["text"], 120),
                    }
                ],
            }
            for u in ch.units[:6]
        ]
        source_units = [
            {
                "start_ms": int(u["start_ms"]),
                "end_ms": int(u["end_ms"]),
                "origin": wire_origin(u.get("origin")),
                "text_sha256": sha256_hex(u["text"]),
                "normalized_text_sha256": sha256_hex(normalize_text(u["text"])),
            }
            for u in ch.units
        ]
        out.append(
            {
                "chapter_no": ch.chapter_no,
                "title": f"第 {ch.chapter_no} 章",
                "start_ms": ch.start_ms,
                "end_ms": ch.end_ms,
                "unit_count": len(ch.units),
                "current_rev": 1 + rev_count,
                "revision_count": rev_count,
                "instruction_text": "保留人工精修要点" if rev_count > 0 else None,
                "result": {
                    "key_points": key_points,
                    "self_test": [],
                    "mistakes": [],
                    "source_units": source_units,
                },
            }
        )
    return out


def _origin_matches(cite: dict[str, Any], unit: dict[str, Any]) -> bool:
    c_org = wire_origin(cite.get("origin"))
    if c_org == "UNKNOWN":
        return True
    return c_org == wire_origin(unit.get("origin"))


def _quote_matches(cite: dict[str, Any], unit: dict[str, Any]) -> bool:
    norm_quote = normalize_text(cite.get("quote"))
    if not norm_quote:
        return False
    clipped = normalize_text(clip_text(unit.get("text"), 120))
    return norm_quote == clipped or norm_quote == normalize_text(unit.get("text"))


def _extract_citations(result: dict[str, Any]) -> list[dict[str, Any]]:
    refs: list[dict[str, Any]] = []
    for section in ("key_points", "self_test", "mistakes"):
        for item in result.get(section, []):
            for cite in item.get("citations", []):
                refs.append(cite)
    return refs


def analyze_impact(
    old_chapters: list[dict[str, Any]],
    new_chapters: list[PlannedChapter],
) -> dict[str, Any]:
    """与 Java CourseNotesImpactService.analyzeImpact 完全同源的影响分析算法。"""
    sorted_old = sorted(old_chapters, key=lambda c: int(c["chapter_no"]))
    old_count = len(sorted_old)
    boundary_changed = [False] * old_count
    matched_new: list[PlannedChapter | None] = [None] * old_count

    new_internal_cuts = [ch.end_ms for ch in new_chapters[:-1]]
    claimed: set[int] = set()

    for i, old_ch in enumerate(sorted_old):
        o_start = int(old_ch["start_ms"])
        o_end = int(old_ch["end_ms"])
        best: PlannedChapter | None = None
        best_delta = 10**18
        for cand in new_chapters:
            sd = abs(cand.start_ms - o_start)
            ed = abs(cand.end_ms - o_end)
            if sd <= BOUNDARY_DRIFT_TOLERANCE_MS and ed <= BOUNDARY_DRIFT_TOLERANCE_MS:
                if sd + ed < best_delta:
                    best_delta = sd + ed
                    best = cand
        if best is None or best.chapter_no in claimed:
            boundary_changed[i] = True
        else:
            claimed.add(best.chapter_no)
            matched_new[i] = best
        for cut in new_internal_cuts:
            if o_start + BOUNDARY_DRIFT_TOLERANCE_MS < cut < o_end - BOUNDARY_DRIFT_TOLERANCE_MS:
                boundary_changed[i] = True

    for i in range(old_count - 1):
        old_boundary = int(sorted_old[i]["end_ms"])
        if not any(abs(cut - old_boundary) <= BOUNDARY_DRIFT_TOLERANCE_MS for cut in new_internal_cuts):
            boundary_changed[i] = True
            boundary_changed[i + 1] = True

    chapter_results: list[dict[str, Any]] = []
    reusable = 0
    recompute = 0
    review = 0
    manual_count = 0

    for i, old_ch in enumerate(sorted_old):
        rev_count = int(old_ch.get("revision_count", 0))
        has_manual = rev_count > 0
        if has_manual:
            manual_count += 1
        citations = _extract_citations(old_ch.get("result", {}))
        new_ch = matched_new[i]

        if boundary_changed[i] or new_ch is None:
            recompute += 1
            chapter_results.append(
                {
                    "chapter_no": old_ch["chapter_no"],
                    "impact_status": IMPACT_BOUNDARY_CHANGED,
                    "has_manual_revision": has_manual,
                    "revision_count": rev_count,
                    "default_action": ACTION_PRESERVE_MANUAL if has_manual else ACTION_RECOMPUTE,
                    "rebindable_citations": 0,
                    "ambiguous_citations": len(citations),
                    "matched_new_chapter_no": None,
                }
            )
            continue

        new_units = new_ch.units
        old_fps = old_ch.get("result", {}).get("source_units", [])
        text_changed = False
        if int(old_ch.get("unit_count", -1)) >= 0 and int(old_ch["unit_count"]) != len(new_units):
            text_changed = True
        elif old_fps:
            if len(old_fps) != len(new_units):
                text_changed = True
            else:
                for fp, nu in zip(old_fps, new_units):
                    if wire_origin(fp.get("origin")) != wire_origin(nu.get("origin")):
                        text_changed = True
                        break
                    norm_sha = sha256_hex(normalize_text(nu.get("text")))
                    if fp.get("normalized_text_sha256") != norm_sha:
                        text_changed = True
                        break

        if text_changed:
            recompute += 1
            chapter_results.append(
                {
                    "chapter_no": old_ch["chapter_no"],
                    "impact_status": IMPACT_TEXT_CHANGED,
                    "has_manual_revision": has_manual,
                    "revision_count": rev_count,
                    "default_action": ACTION_PRESERVE_MANUAL if has_manual else ACTION_RECOMPUTE,
                    "rebindable_citations": 0,
                    "ambiguous_citations": len(citations),
                    "matched_new_chapter_no": new_ch.chapter_no,
                }
            )
            continue

        rebindable = 0
        ambiguous = 0
        for cite in citations:
            matches = [u for u in new_units if _origin_matches(cite, u) and _quote_matches(cite, u)]
            if not matches:
                ambiguous += 1
                continue
            matches.sort(
                key=lambda u: (abs(int(u["start_ms"]) - int(cite["start_ms"])), int(u["start_ms"]), int(u["segment_id"]))
            )
            best_offset = abs(int(matches[0]["start_ms"]) - int(cite["start_ms"]))
            if len(matches) == 1:
                if best_offset > AMBIGUOUS_OFFSET_MS:
                    ambiguous += 1
                else:
                    rebindable += 1
            else:
                second_offset = abs(int(matches[1]["start_ms"]) - int(cite["start_ms"]))
                if best_offset > AMBIGUOUS_OFFSET_MS or best_offset == second_offset:
                    ambiguous += 1
                else:
                    rebindable += 1

        if ambiguous > 0:
            review += 1
            status = IMPACT_REBIND_REVIEW
            action = ACTION_PRESERVE_MANUAL if has_manual else ACTION_REVIEW_REQUIRED
        else:
            reusable += 1
            status = IMPACT_REUSABLE_REBIND
            action = ACTION_PRESERVE_MANUAL if has_manual else ACTION_REBIND_ONLY

        chapter_results.append(
            {
                "chapter_no": old_ch["chapter_no"],
                "impact_status": status,
                "has_manual_revision": has_manual,
                "revision_count": rev_count,
                "default_action": action,
                "rebindable_citations": rebindable,
                "ambiguous_citations": ambiguous,
                "matched_new_chapter_no": new_ch.chapter_no,
            }
        )

    ratio = 1.0 if old_count == 0 else round(reusable / old_count, 4)
    return {
        "summary": {
            "total_chapters": old_count,
            "reusable_chapters": reusable,
            "recompute_chapters": recompute,
            "review_chapters": review,
            "manual_revision_chapters": manual_count,
            "reusable_ratio": ratio,
        },
        "chapters": chapter_results,
    }


def simulate_recompute(
    old_chapters: list[dict[str, Any]],
    impact: dict[str, Any],
    preserve_manual_revisions: bool = True,
    overwrite_chapter_nos: list[int] | None = None,
) -> dict[str, Any]:
    overwrite_set = set(overwrite_chapter_nos or [])
    reused = 0
    recomputed = 0
    preserved_manual = 0
    overwritten_manual = 0
    review = 0

    for old_ch, imp in zip(old_chapters, impact["chapters"]):
        has_manual = int(old_ch.get("revision_count", 0)) > 0
        explicit_overwrite = int(old_ch["chapter_no"]) in overwrite_set
        if has_manual and preserve_manual_revisions and not explicit_overwrite:
            preserved_manual += 1
        elif imp["impact_status"] == IMPACT_REUSABLE_REBIND and not explicit_overwrite:
            reused += 1
        elif imp["impact_status"] == IMPACT_REBIND_REVIEW and not explicit_overwrite:
            review += 1
        else:
            if has_manual:
                overwritten_manual += 1
            recomputed += 1

    return {
        "reused_chapters": reused,
        "recomputed_chapters": recomputed,
        "preserved_manual_chapters": preserved_manual,
        "overwritten_manual_chapters": overwritten_manual,
        "review_chapters": review,
    }


def evaluate_dataset(path: Path = DATASET_FILE) -> dict[str, Any]:
    data = json.loads(path.read_text(encoding="utf-8"))
    courses = data["courses"]
    if len(courses) != 10:
        raise ValueError(f"评测集必须包含 10 份课程，当前为 {len(courses)}")

    case_reports: list[dict[str, Any]] = []
    total_expected_affected = 0
    total_detected_affected = 0
    total_missed_affected = 0
    total_manual_overwritten = 0
    full_reimport_reusable_sum = 0
    full_reimport_total_sum = 0
    by_change_type: dict[str, dict[str, int]] = {}

    for course in courses:
        duration_ms = int(course["duration_ms"])
        old_plan = plan_chapters(duration_ms, course["baseline_segments"])
        if len(old_plan) != int(course["expected_chapter_count"]):
            raise ValueError(
                f"{course['course_id']} 基线章节数期望 {course['expected_chapter_count']}，实得 {len(old_plan)}"
            )

        for change in course["changes"]:
            change_type = change["change_type"]
            manual_chs = change["manual_revision_chapters"]
            old_chapters = build_existing_chapters(old_plan, manual_chs)
            new_plan = plan_chapters(duration_ms, change["new_segments"])
            impact = analyze_impact(old_chapters, new_plan)
            recompute_summary = simulate_recompute(old_chapters, impact, preserve_manual_revisions=True)

            actual_statuses = {c["chapter_no"]: c["impact_status"] for c in impact["chapters"]}
            expected_statuses = {int(k): v for k, v in change["expected_statuses"].items()}

            expected_affected = {ch for ch, st in expected_statuses.items() if st != IMPACT_REUSABLE_REBIND}
            actual_affected = {ch for ch, st in actual_statuses.items() if st != IMPACT_REUSABLE_REBIND}
            missed = sorted(expected_affected - actual_affected)

            total_expected_affected += len(expected_affected)
            total_detected_affected += len(expected_affected & actual_affected)
            total_missed_affected += len(missed)
            total_manual_overwritten += recompute_summary["overwritten_manual_chapters"]

            if change_type == "FULL_REIMPORT_SAME_CONTENT":
                full_reimport_reusable_sum += impact["summary"]["reusable_chapters"]
                full_reimport_total_sum += impact["summary"]["total_chapters"]

            matched = (
                actual_statuses == expected_statuses
                and recompute_summary["overwritten_manual_chapters"] == 0
                and len(missed) == 0
            )
            bucket = by_change_type.setdefault(
                change_type, {"cases": 0, "matched": 0, "missed_affected": 0, "manual_overwritten": 0}
            )
            bucket["cases"] += 1
            bucket["matched"] += int(matched)
            bucket["missed_affected"] += len(missed)
            bucket["manual_overwritten"] += recompute_summary["overwritten_manual_chapters"]

            case_reports.append(
                {
                    "course_id": course["course_id"],
                    "case_id": change["case_id"],
                    "change_type": change_type,
                    "chapter_count": len(old_plan),
                    "manual_revision_chapters": manual_chs,
                    "expected_statuses": expected_statuses,
                    "actual_statuses": actual_statuses,
                    "missed_affected_chapters": missed,
                    "reusable_ratio": impact["summary"]["reusable_ratio"],
                    "recompute_summary": recompute_summary,
                    "matched": matched,
                }
            )

    affected_recall = 1.0 if total_expected_affected == 0 else round(
        total_detected_affected / total_expected_affected, 4
    )
    full_reimport_ratio = 0.0 if full_reimport_total_sum == 0 else round(
        full_reimport_reusable_sum / full_reimport_total_sum, 4
    )
    matched_cases = sum(1 for r in case_reports if r["matched"])

    return {
        "dataset": path.name,
        "total_courses": len(courses),
        "total_cases": len(case_reports),
        "matched_cases": matched_cases,
        "all_cases_matched": matched_cases == len(case_reports),
        "missed_affected_chapters": total_missed_affected,
        "manual_revisions_overwritten": total_manual_overwritten,
        "affected_chapter_recall": affected_recall,
        "full_reimport_reusable_ratio": full_reimport_ratio,
        "by_change_type": by_change_type,
        "cases": case_reports,
    }


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description="课程笔记字幕变更章节影响预览与保人工修订评测")
    parser.add_argument("--summary", action="store_true", help="仅输出汇总指标与分类统计")
    parser.add_argument("--dataset", type=Path, default=DATASET_FILE)
    args = parser.parse_args(argv)
    report = evaluate_dataset(args.dataset)
    if args.summary:
        report = {k: v for k, v in report.items() if k != "cases"}
    print(json.dumps(report, ensure_ascii=False, indent=2))
    passed = (
        report["all_cases_matched"]
        and report["missed_affected_chapters"] == 0
        and report["manual_revisions_overwritten"] == 0
        and report["affected_chapter_recall"] == 1.0
        and report["full_reimport_reusable_ratio"] == 1.0
    )
    return 0 if passed else 1


if __name__ == "__main__":
    raise SystemExit(main())
