#!/usr/bin/env python3
"""Layered Evidence Evaluation Pyramid runner for PitayaFlow.

Zero third-party dependencies (Python 3 standard library only).

Modes:
  --mode boundary  Run deterministic rule verification over boundary-cases.tsv
                   and assert 100% agreement on status, reason_code, and boundary.
  --mode semantic  Validate and evaluate the 24x3 (72-row) stratified semantic
                   holdout set across interview_review and course_learning.
                   Supports optional --predictions <file> (JSON or TSV) to merge
                   Layer-2 model verdicts under rule-first override semantics.
  --summary        Emit machine-readable JSON metrics (accuracy, per-label
                   precision/recall/F1, confusion matrix, stratified breakdown).
"""

from __future__ import annotations

import argparse
from collections import Counter, defaultdict
import csv
from dataclasses import dataclass
import json
import math
from pathlib import Path
import re
import sys
from typing import Any
import unicodedata

def _load_evidence_rules() -> dict[str, Any]:
    rules_path = Path(__file__).resolve().parents[2] / "packages" / "contracts" / "evidence-rules.json"
    if not rules_path.is_file():
        raise FileNotFoundError(f"Missing single-source evidence rules contract: {rules_path}")
    return json.loads(rules_path.read_text(encoding="utf-8"))


_RULES = _load_evidence_rules()

ALLOWED_SOURCE_TYPES = frozenset(item.strip().upper() for item in _RULES["allowed_source_types"])
FORBIDDEN_SOURCE_TYPES = frozenset(item.strip().upper() for item in _RULES["forbidden_source_types"])
LABELS = ("SUPPORTED", "CONTRADICTED", "INSUFFICIENT")

STATUS_SUPPORTED = "SUPPORTED"
STATUS_CONTRADICTED = "CONTRADICTED"
STATUS_INSUFFICIENT = "INSUFFICIENT"

BOUNDARY_COMPLETE = "COMPLETE_SENTENCE"
BOUNDARY_PARTIAL = "PARTIAL_FRAGMENT"
BOUNDARY_NEGATED = "NEGATED_TRUNCATION"
BOUNDARY_UNMATCHED = "UNMATCHED"

EN_NEGATION = re.compile(
    r"\b(" + "|".join(re.escape(term) for term in _RULES["en_negations"]) + r")\b",
    re.IGNORECASE,
)

ZH_NEGATIONS = tuple(_RULES["zh_negations"])
NEUTRAL_COMPOUNDS = tuple(_RULES["neutral_compounds"])
CONTRAST_PIVOTS = tuple(_RULES["contrast_pivots"])

CONDITIONAL_EN = re.compile(
    r"\b(" + "|".join(re.escape(term) for term in _RULES["conditional_en"]) + r")\b",
    re.IGNORECASE,
)

CONDITIONAL_ZH = tuple(_RULES["conditional_zh"])
DEFAULT_PREMISES = (
    r"(?:开启|启用)([^，,。；;.!！？?\r\n]{1,40}?)后",
    r"(?:仅在|只在)([^，,。；;.!！？?\r\n]{1,40}?)(?:下|时)",
    r"在([^，,。；;.!！？?\r\n]{1,40}?)(?:的)?(?:前提|条件)下",
    r"当([^，,。；;.!！？?\r\n]{1,40}?)(?:开启|启用)时",
    r"\b(?:when|with)\s+([^,.;!?\r\n]{1,60}?)\s+(?:is\s+)?enabled\b",
    r"\bunder\s+([^,.;!?\r\n]{1,60}?)\s+mode\b",
    r"\b(?:only\s+when|after\s+enabling)\s+(?:the\s+)?([\w+-]+(?:[ \t]+[\w+-]+){0,2})",
)
PREMISE_PATTERNS = tuple(re.compile(expr, re.IGNORECASE) for expr in (_RULES.get("premise_patterns") or DEFAULT_PREMISES))
UNCONDITIONAL_ZH = tuple(_RULES.get("unconditional_markers_zh") or ("默认", "始终", "总是", "直接", "总会"))
UNCONDITIONAL_EN = re.compile(
    r"\b(?:" + "|".join(re.escape(term) for term in (
        _RULES.get("unconditional_markers_en") or ("always", "by default", "directly")
    )) + r")\b", re.IGNORECASE,
)

QUANTITY_PATTERN = re.compile(
    r"(?<![A-Za-z0-9.])(\d+(?:\.\d+)?)\s*"
    r"(?:(百万|[kKwWmM千万])(?![A-Za-z]))?\s*"
    r"(?:(ms|seconds?|sec|minutes?|min|hours?|qps|tps|rps|ops|tb|gb|mb|kb|bytes?|b|h|s)(?![A-Za-z])"
    r"|(毫秒|秒|分钟|小时|百分比|%|次|个|条|台|节点|人|倍|核|天|周|月|年|位))?",
    re.IGNORECASE,
)

CHINESE_QUANTITY_PATTERN = re.compile(
    r"([零一二两三四五六七八九十百千万]+)\s*(毫秒|秒|分钟|小时|百分比|%|次|个|条|台|节点|人|倍|核|天|周|月|年|位)"
)
CHINESE_LARGE_PATTERN = re.compile(
    r"([零一二两三四五六七八九十百]+[万亿])(?!(?:毫秒|秒|分钟|小时|百分比|%|次|个|条|台|节点|人|倍|核|天|周|月|年|位))"
)
VERSION_PREFIX_PATTERN = re.compile(r"(?:^|[^A-Za-z0-9])(?:[A-Za-z][A-Za-z0-9_+-]*(?:[\s/]|v))$", re.IGNORECASE)
TWO_WING_SPLIT_PATTERN = re.compile(r"(?:[，,]\s*而(?!是)|\b(?:whereas|while)\b)", re.IGNORECASE)
TECH_ENTITY_PATTERN = re.compile(r"(?:[A-Z]{2,}[A-Za-z0-9_+-]*|[A-Z][a-z]+[A-Z][A-Za-z0-9]*|\b[A-Z][a-z]{2,}\b)")
ASCII_WORD_PATTERN = re.compile(r"[A-Za-z][A-Za-z0-9_+-]{1,31}")
CJK_RUN_PATTERN = re.compile(r"[\u4e00-\u9fff]+")
COMMON_UNITS_AND_STARTERS = frozenset({
    "ms", "kb", "mb", "gb", "tb", "qps", "tps", "rps", "ops", "http", "https", "api", "url",
    "cpu", "ram", "sql", "select", "insert", "update", "delete", "io", "id", "ip", "ok", "v1", "v2",
    "the", "this", "that", "these", "those", "when", "after", "before", "during", "while", "since",
    "only", "each", "every", "both", "most", "some", "many", "more", "less", "all", "any", "for",
    "with", "from", "into", "over", "under", "using", "based", "given", "note", "audit", "system",
    "service", "server", "client", "cache", "database", "query", "index", "order", "payment",
    "user", "team", "pipeline", "gateway", "cluster", "candidate", "interview", "course", "leveled",
    "regular", "local", "global", "batch", "async", "sync", "read", "write", "data", "log", "logs",
    "error", "errors", "table", "tables", "node", "nodes", "task", "tasks", "worker", "workers",
})
STOP_CONTENT_TOKENS = frozenset({
    "the", "and", "for", "with", "from", "this", "that", "into", "over", "when", "then", "also",
    "only", "each", "every", "are", "was", "were", "has", "have", "had", "not", "but", "can", "will",
    "系统", "通过", "使用", "采用", "进行", "可以", "能够", "已经", "同时", "并且", "而且", "以及",
    "或者", "其中", "主要", "负责", "完成", "支持", "实现", "处理", "提升", "降低", "需要", "如果",
    "因为", "所以", "但是", "没有", "不是", "不会", "不能", "我们", "他们", "候选", "选人", "团队",
})
GENERIC_CLASSIFIERS = frozenset({"个", "次", "条", "台", "倍", "位"})
FOLLOWING_CJK_HEAD = re.compile(r"^\s*([\u4e00-\u9fff]{2})")

ANTONYM_PAIRS: tuple[tuple[str, tuple[str, ...], tuple[str, ...]], ...] = tuple(
    (pair["name"], tuple(pair["left"]), tuple(pair["right"]))
    for pair in _RULES["antonym_pairs"]
)

OPENING_PUNCT = frozenset({'"', "'", "“", "‘", "「", "『", "(", "（"})
CLOSING_OR_TERMINAL_PUNCT = frozenset(
    {"。", "！", "？", ".", "!", "?", "；", ";", '"', "'", "”", "’", "」", "』", ")", "）"}
)


@dataclass(frozen=True)
class Verdict:
    status: str
    reason_code: str
    boundary: str
    timestamp_ms: int
    source_type: str


def is_sentence_terminator(text: str, index: int) -> bool:
    ch = text[index]
    if ch == ".":
        left_digit = index > 0 and text[index - 1].isdigit()
        right_digit = index + 1 < len(text) and text[index + 1].isdigit()
        return not (left_digit and right_digit)
    return ch in ("。", "！", "？", "!", "?", "；", ";", "\n", "\r", "：", ":")


def locate_quote(raw_text: str, quote: str) -> tuple[int, int, int, int] | None:
    start = raw_text.find(quote)
    if start < 0:
        return None
    end = start + len(quote)

    sentence_start = start
    while sentence_start > 0 and not is_sentence_terminator(raw_text, sentence_start - 1):
        sentence_start -= 1
    while sentence_start < start and raw_text[sentence_start].isspace():
        sentence_start += 1

    sentence_end = end
    while sentence_end < len(raw_text) and not is_sentence_terminator(raw_text, sentence_end):
        sentence_end += 1
    if sentence_end < len(raw_text) and is_sentence_terminator(raw_text, sentence_end):
        sentence_end += 1
    return start, end, sentence_start, sentence_end


def is_complete_sentence_boundary(raw_text: str, match: tuple[int, int, int, int]) -> bool:
    quote_start, quote_end, sentence_start, sentence_end = match
    left_gap = raw_text[sentence_start:quote_start].strip()
    left_ok = (not left_gap) or all(ch in OPENING_PUNCT for ch in left_gap)
    right_gap = raw_text[quote_end:sentence_end].strip()
    right_ok = (not right_gap) or all(ch in CLOSING_OR_TERMINAL_PUNCT for ch in right_gap)
    return left_ok and right_ok


def strip_neutral_compounds(text: str) -> str:
    result = text
    for neutral in NEUTRAL_COMPOUNDS:
        result = result.replace(neutral, " ")
    return result


def has_negation(text: str) -> bool:
    if not text or not text.strip():
        return False
    cleaned = strip_neutral_compounds(text)
    if EN_NEGATION.search(cleaned):
        return True
    return any(cue in cleaned for cue in ZH_NEGATIONS)


def slice_after_last_pivot(prefix: str) -> str:
    lower = prefix.lower()
    cut = 0
    for pivot in CONTRAST_PIVOTS:
        pos = lower.rfind(pivot)
        if pos >= 0:
            cut = max(cut, pos + len(pivot))
    return prefix[cut:]


def has_truncated_negation(prefix_in_sentence: str, quote: str) -> bool:
    if not prefix_in_sentence or not prefix_in_sentence.strip():
        return False
    lower_quote = quote.lower().strip()
    if any(lower_quote.startswith(pivot) for pivot in CONTRAST_PIVOTS):
        return False
    relevant = slice_after_last_pivot(prefix_in_sentence)
    return has_negation(relevant)


def is_conditional_or_question(text: str) -> bool:
    if not text or not text.strip():
        return False
    if "?" in text or "？" in text:
        return True
    if any(marker in text for marker in CONDITIONAL_ZH):
        return True
    return bool(CONDITIONAL_EN.search(text))


def has_condition_omitted(evidence: str, assertion: str) -> bool:
    if evidence == assertion:
        return False
    for pattern in PREMISE_PATTERNS:
        for match in pattern.finditer(evidence):
            if match.group() in assertion:
                continue
            core = extract_content_tokens(match.group(1))
            if core and core.isdisjoint(extract_content_tokens(assertion)):
                return True
            unconditional = any(term in assertion for term in UNCONDITIONAL_ZH) or UNCONDITIONAL_EN.search(assertion)
            if unconditional and not any(p.search(assertion) for p in PREMISE_PATTERNS):
                return True
    return False


def multiplier_factor(mult: str) -> float:
    low = mult.lower()
    if low in ("k", "千"):
        return 1_000.0
    if low in ("w", "万"):
        return 10_000.0
    if low in ("m", "百万"):
        return 1_000_000.0
    return 1.0


def classifier_dimension(norm_unit: str, text: str, unit_end: int) -> str:
    if norm_unit in GENERIC_CLASSIFIERS and unit_end < len(text):
        head = FOLLOWING_CJK_HEAD.match(text[unit_end:])
        if head:
            return f"UNIT_{norm_unit}_{head.group(1)}"
    return f"UNIT_{norm_unit}"


@dataclass(frozen=True)
class MeasuredQuantity:
    canonical_value: float
    dimension: str
    raw_text: str
    start: int
    end: int


def extract_quantities(text: str) -> list[MeasuredQuantity]:
    quantities: list[MeasuredQuantity] = []
    for match in QUANTITY_PATTERN.finditer(text):
        number = float(match.group(1))
        mult = match.group(2)
        unit = match.group(3) if match.group(3) is not None else match.group(4)
        if mult is not None:
            number *= multiplier_factor(mult)
        norm_unit = "" if unit is None else unit.lower()
        canonical = number
        if norm_unit in ("ms", "毫秒"):
            dimension = "TIME_MS"
        elif norm_unit in ("s", "sec", "second", "seconds", "秒"):
            canonical = number * 1000.0
            dimension = "TIME_MS"
        elif norm_unit in ("min", "minute", "minutes", "分钟"):
            canonical = number * 60_000.0
            dimension = "TIME_MS"
        elif norm_unit in ("h", "hour", "hours", "小时"):
            canonical = number * 3_600_000.0
            dimension = "TIME_MS"
        elif norm_unit in ("qps", "tps", "rps", "ops"):
            dimension = f"THROUGHPUT_{norm_unit.upper()}"
        elif norm_unit in ("b", "byte", "bytes"):
            dimension = "BYTES"
        elif norm_unit == "kb":
            canonical = number * 1024.0
            dimension = "BYTES"
        elif norm_unit == "mb":
            canonical = number * (1024.0 ** 2)
            dimension = "BYTES"
        elif norm_unit == "gb":
            canonical = number * (1024.0 ** 3)
            dimension = "BYTES"
        elif norm_unit == "tb":
            canonical = number * (1024.0 ** 4)
            dimension = "BYTES"
        elif norm_unit in ("%", "百分比"):
            dimension = "PERCENT"
        elif norm_unit == "":
            # Skip software/protocol version bare numbers such as "MySQL 8.4", "Java 21", "HTTP/2"
            prefix = text[:match.start()]
            if VERSION_PREFIX_PATTERN.search(prefix):
                continue
            dimension = "BARE"
        else:
            dimension = classifier_dimension(norm_unit, text, match.end())
        quantities.append(MeasuredQuantity(canonical, dimension, match.group(0), match.start(), match.end()))
    for zh_match in CHINESE_QUANTITY_PATTERN.finditer(text):
        # Skip Chinese ordinal numbers ("第一次", "第二个")
        if zh_match.start() > 0 and text[zh_match.start() - 1] == "第":
            continue
        number = parse_chinese_number(zh_match.group(1))
        if number <= 0:
            continue
        norm_unit = zh_match.group(2).lower()
        canonical = number
        if norm_unit == "毫秒":
            dimension = "TIME_MS"
        elif norm_unit == "秒":
            canonical = number * 1000.0
            dimension = "TIME_MS"
        elif norm_unit == "分钟":
            canonical = number * 60_000.0
            dimension = "TIME_MS"
        elif norm_unit == "小时":
            canonical = number * 3_600_000.0
            dimension = "TIME_MS"
        elif norm_unit in ("%", "百分比"):
            dimension = "PERCENT"
        else:
            dimension = classifier_dimension(norm_unit, text, zh_match.end())
        quantities.append(MeasuredQuantity(canonical, dimension, zh_match.group(0), zh_match.start(), zh_match.end()))
    for large_match in CHINESE_LARGE_PATTERN.finditer(text):
        if large_match.start() > 0 and text[large_match.start() - 1] == "第":
            continue
        number = parse_chinese_number(large_match.group(1))
        if number <= 0:
            continue
        quantities.append(
            MeasuredQuantity(number, "CHINESE_LARGE", large_match.group(0), large_match.start(), large_match.end())
        )
    return quantities


def parse_chinese_number(raw: str) -> float:
    if not raw:
        return -1.0
    digits = {"零": 0, "一": 1, "二": 2, "两": 2, "三": 3, "四": 4, "五": 5, "六": 6, "七": 7, "八": 8, "九": 9}
    units = {"十": 10, "百": 100, "千": 1_000, "万": 10_000, "亿": 100_000_000}
    total = 0
    section = 0
    current = 0
    for ch in raw:
        if ch in digits:
            current = digits[ch]
            continue
        unit = units.get(ch, 0)
        if unit == 0:
            return -1.0
        if unit in (10_000, 100_000_000):
            section = (section + current) or 1
            total += section * unit
            section = 0
            current = 0
        else:
            factor = 1 if (current == 0 and unit == 10) else current
            if factor == 0:
                return -1.0
            section += factor * unit
            current = 0
    return float(total + section + current)


def approximately_equal(a: float, b: float) -> bool:
    scale = max(1.0, abs(a), abs(b))
    return abs(a - b) <= scale * 1e-6


def extract_content_tokens(text: str) -> set[str]:
    tokens: set[str] = set()
    if not text:
        return tokens
    for m in ASCII_WORD_PATTERN.finditer(text):
        w = m.group(0).lower()
        if w not in STOP_CONTENT_TOKENS and not w.isdigit():
            tokens.add(w)
    for m in CJK_RUN_PATTERN.finditer(text):
        run = m.group(0)
        if len(run) == 2 and run not in STOP_CONTENT_TOKENS:
            tokens.add(run)
        else:
            for i in range(len(run) - 1):
                bg = run[i:i + 2]
                if bg not in STOP_CONTENT_TOKENS:
                    tokens.add(bg)
    return tokens


def extract_ascii_initialisms(text: str) -> set[str]:
    words = [m.group(0) for m in ASCII_WORD_PATTERN.finditer(text or "")]
    acronyms: set[str] = set()
    for i in range(len(words)):
        acc = words[i][0].lower()
        for j in range(i + 1, min(len(words), i + 5)):
            acc += words[j][0].lower()
            acronyms.add(acc)
    return acronyms


def sentence_content_overlap(evidence: str, assertion: str) -> float:
    claim_tokens = extract_content_tokens(assertion)
    if not claim_tokens:
        return 1.0
    ev_tokens = extract_content_tokens(evidence)
    ev_acronyms = extract_ascii_initialisms(evidence)
    cl_acronyms = extract_ascii_initialisms(assertion)
    matched = 0
    for tok in claim_tokens:
        if tok in ev_tokens or tok in ev_acronyms or (len(tok) >= 2 and tok in cl_acronyms and any(t == tok for t in ev_tokens)):
            matched += 1
        elif tok.isascii() and any(
            (len(ev) >= 3 and (tok in ev or ev in tok)) for ev in ev_tokens if ev.isascii()
        ):
            matched += 1
    return matched / len(claim_tokens)


def is_quantity_context_anchored(evidence: str, sq: MeasuredQuantity, assertion: str, cq: MeasuredQuantity) -> bool:
    if cq.dimension == "BARE" or len(extract_content_tokens(assertion)) <= 4:
        return True
    src_win = evidence[max(0, sq.start - 14):min(len(evidence), sq.end + 14)]
    cl_win = assertion[max(0, cq.start - 14):min(len(assertion), cq.end + 14)]
    src_tokens = extract_content_tokens(src_win)
    cl_tokens = extract_content_tokens(cl_win)
    if src_tokens & cl_tokens:
        return True
    return sentence_content_overlap(evidence, assertion) >= 0.45


def has_numeric_mismatch(evidence: str, assertion: str) -> bool:
    src = extract_quantities(evidence)
    claim = extract_quantities(assertion)
    if not src or not claim:
        return False
    for cq in claim:
        same_dim = [sq for sq in src if sq.dimension == cq.dimension]
        if same_dim and not any(approximately_equal(sq.canonical_value, cq.canonical_value) for sq in same_dim):
            if any(is_quantity_context_anchored(evidence, sq, assertion, cq) for sq in same_dim):
                return True
    return False


def has_ungrounded_numeric(evidence: str, assertion: str) -> bool:
    source = extract_quantities(evidence)
    for cq in extract_quantities(assertion):
        if cq.dimension == "BARE":
            continue
        same_dim = [sq for sq in source if sq.dimension == cq.dimension]
        if not same_dim:
            return True
        if not any(approximately_equal(sq.canonical_value, cq.canonical_value) for sq in same_dim):
            if not any(is_quantity_context_anchored(evidence, sq, assertion, cq) for sq in same_dim):
                return True
    return False


def route_two_wing_evidence(evidence: str, assertion: str) -> str:
    """Routes single-subject assertions to their matching wing in two-subject contrast sentences."""
    if TWO_WING_SPLIT_PATTERN.search(assertion):
        return evidence
    m = TWO_WING_SPLIT_PATTERN.search(evidence)
    if not m:
        return evidence
    left = evidence[:m.start()].strip()
    right = evidence[m.end():].strip()
    if not left or not right:
        return evidence
    left_head = left[:28]
    right_head = right[:28]
    left_tokens = extract_content_tokens(left_head) | extract_ascii_initialisms(left_head)
    right_tokens = extract_content_tokens(right_head) | extract_ascii_initialisms(right_head)
    left_only = left_tokens - right_tokens
    right_only = right_tokens - left_tokens
    claim_tokens = extract_content_tokens(assertion) | extract_ascii_initialisms(assertion)
    left_hits = {t for t in (left_only & claim_tokens) if t.isascii() and len(t) >= 2}
    right_hits = {t for t in (right_only & claim_tokens) if t.isascii() and len(t) >= 2}
    if left_hits and not right_hits:
        return left
    if right_hits and not left_hits:
        return right
    return evidence


def has_ungrounded_tech_entity(evidence: str, assertion: str) -> bool:
    claim_tokens = extract_content_tokens(assertion)
    if len(claim_tokens) < 8:
        return False
    if sentence_content_overlap(evidence, assertion) >= 0.36:
        return False
    ev_lower = evidence.lower()
    ev_acronyms = extract_ascii_initialisms(evidence)
    for m in TECH_ENTITY_PATTERN.finditer(assertion):
        ent = m.group(0)
        low = ent.lower()
        if low in COMMON_UNITS_AND_STARTERS:
            continue
        if low in ev_lower or low in ev_acronyms:
            continue
        # Ignore plain English sentence-start Title-case words (index == 0 and not all-caps / camelCase)
        if m.start() == 0 and ent[0].isupper() and ent[1:].islower():
            continue
        return True
    return False


def has_ungrounded_claim(evidence: str, assertion: str) -> bool:
    """S14 (evidence-rules-3): flag long claims (>=10 content tokens) with <15% lexical overlap."""
    claim_tokens = extract_content_tokens(assertion)
    if len(claim_tokens) < 10:
        return False
    return sentence_content_overlap(evidence, assertion) < 0.15


def contrast_parts(text: str) -> tuple[str, str] | None:
    if not text or not text.strip():
        return None
    lower = text.lower()
    matches = []
    for pivot in CONTRAST_PIVOTS:
        token = pivot.lower()
        ascii_word = is_ascii_token(token)
        pos = 0
        limit = len(lower) - len(token)
        while pos <= limit:
            index = lower.find(token, pos)
            if index < 0:
                break
            end = index + len(token)
            if not ascii_word or has_ascii_boundaries(lower, index, end):
                matches.append((index, end))
                break
            pos = index + 1
    if not matches:
        return None
    start, end = min(matches)
    return text[:start], text[end:]


def bigrams(text: str) -> set[str]:
    normalized = re.sub(r"\s+", "", (text or "").lower())
    return {normalized[index:index + 2] for index in range(len(normalized) - 1)}


def select_relevant_contrast_part(parts: tuple[str, str], assertion: str) -> str:
    before = len(bigrams(parts[0]) & bigrams(assertion))
    after = len(bigrams(parts[1]) & bigrams(assertion))
    return parts[1] if after > before else parts[0]


def has_polarity_reversal(evidence: str, assertion: str) -> bool:
    routed = route_two_wing_evidence(evidence, assertion)
    evidence_parts = contrast_parts(routed)
    assertion_parts = contrast_parts(assertion)
    if evidence_parts and assertion_parts:
        return (
            has_negation(evidence_parts[0]) != has_negation(assertion_parts[0])
            or has_negation(evidence_parts[1]) != has_negation(assertion_parts[1])
        )
    if evidence_parts:
        selected = select_relevant_contrast_part(evidence_parts, assertion)
        return has_negation(selected) != has_negation(assertion)
    ev_neg = has_negation(routed)
    cl_neg = has_negation(assertion)
    if ev_neg and not cl_neg:
        clauses = [c.strip() for c in re.split(r"[，,]", routed) if c.strip()]
        if len(clauses) >= 2:
            pos_clauses = [c for c in clauses if not has_negation(c)]
            neg_clauses = [c for c in clauses if has_negation(c)]
            if pos_clauses and neg_clauses:
                claim_toks = extract_content_tokens(assertion)
                pos_overlap = any(bool(claim_toks & extract_content_tokens(c)) for c in pos_clauses)
                neg_overlap = any(bool(claim_toks & extract_content_tokens(c)) for c in neg_clauses)
                if pos_overlap and not neg_overlap:
                    return False
    return ev_neg != cl_neg


def is_ascii_token(token: str) -> bool:
    return all(ord(ch) <= 127 for ch in token)


def is_ascii_alnum(ch: str) -> bool:
    return ("a" <= ch <= "z") or ("A" <= ch <= "Z") or ("0" <= ch <= "9")


def has_ascii_boundaries(text: str, start: int, end: int) -> bool:
    left_ok = start == 0 or not is_ascii_alnum(text[start - 1])
    right_ok = end == len(text) or not is_ascii_alnum(text[end])
    return left_ok and right_ok


def detect_side_mask(text: str, left_tokens: tuple[str, ...], right_tokens: tuple[str, ...]) -> int:
    lower = text.lower()
    tagged: list[tuple[str, int]] = [(tok.lower(), 1) for tok in left_tokens] + [
        (tok.lower(), 2) for tok in right_tokens
    ]
    tagged.sort(key=lambda item: len(item[0]), reverse=True)

    consumed = [False] * len(lower)
    mask = 0
    for tok, bit in tagged:
        ascii_word = is_ascii_token(tok)
        pos = 0
        limit = len(lower) - len(tok)
        while pos <= limit:
            idx = lower.find(tok, pos)
            if idx < 0:
                break
            end = idx + len(tok)
            if not any(consumed[idx:end]) and (not ascii_word or has_ascii_boundaries(lower, idx, end)):
                mask |= bit
                for i in range(idx, end):
                    consumed[i] = True
            pos = idx + 1
    return mask


def has_antonym_conflict(evidence: str, assertion: str) -> bool:
    routed = route_two_wing_evidence(evidence, assertion)
    for _, left_tokens, right_tokens in ANTONYM_PAIRS:
        src_side = detect_side_mask(routed, left_tokens, right_tokens)
        claim_side = detect_side_mask(assertion, left_tokens, right_tokens)
        if (src_side == 1 and claim_side == 2) or (src_side == 2 and claim_side == 1):
            return True
    return False


def verify_claim(
    *,
    source_type: str,
    segment_text: str,
    start_ms: int,
    quote: str,
    assertion: str,
    model_verdict: str = "",
) -> Verdict:
    if not assertion or not assertion.strip():
        return Verdict(STATUS_INSUFFICIENT, "EMPTY_ASSERTION", BOUNDARY_UNMATCHED, -1, "UNKNOWN")

    norm_source = source_type.strip().upper() if source_type and source_type.strip() else "UNKNOWN"
    if norm_source in FORBIDDEN_SOURCE_TYPES or norm_source not in ALLOWED_SOURCE_TYPES:
        return Verdict(STATUS_CONTRADICTED, "FORBIDDEN_SOURCE_TYPE", BOUNDARY_UNMATCHED, start_ms, norm_source)

    trimmed_quote = quote.strip() if quote else ""
    if not trimmed_quote:
        return Verdict(STATUS_INSUFFICIENT, "QUOTE_NOT_FOUND", BOUNDARY_UNMATCHED, start_ms, norm_source)

    match = locate_quote(segment_text or "", trimmed_quote)
    if match is None:
        return Verdict(STATUS_INSUFFICIENT, "QUOTE_NOT_FOUND", BOUNDARY_UNMATCHED, start_ms, norm_source)

    quote_start, _, sentence_start, sentence_end = match
    prefix_in_sentence = segment_text[sentence_start:quote_start]
    if has_truncated_negation(prefix_in_sentence, trimmed_quote):
        return Verdict(STATUS_CONTRADICTED, "NEGATED_BOUNDARY", BOUNDARY_NEGATED, start_ms, norm_source)

    complete_boundary = is_complete_sentence_boundary(segment_text, match)
    boundary = BOUNDARY_COMPLETE if complete_boundary else BOUNDARY_PARTIAL
    evidence_sentence = segment_text[sentence_start:sentence_end].strip()
    clean_assertion = assertion.strip()

    if has_numeric_mismatch(evidence_sentence, clean_assertion):
        return Verdict(STATUS_CONTRADICTED, "NUMERIC_MISMATCH", boundary, start_ms, norm_source)
    if has_antonym_conflict(evidence_sentence, clean_assertion):
        return Verdict(STATUS_CONTRADICTED, "ANTONYM_CONFLICT", boundary, start_ms, norm_source)
    if complete_boundary and has_ungrounded_numeric(evidence_sentence, clean_assertion):
        return Verdict(STATUS_INSUFFICIENT, "UNGROUNDED_NUMERIC", boundary, start_ms, norm_source)
    if has_condition_omitted(evidence_sentence, clean_assertion):
        return Verdict(STATUS_CONTRADICTED, "CONDITION_OMITTED", boundary, start_ms, norm_source)
    if is_conditional_or_question(evidence_sentence) and not is_conditional_or_question(clean_assertion):
        return Verdict(STATUS_CONTRADICTED, "CONDITIONAL_TO_FACT", boundary, start_ms, norm_source)
    if has_polarity_reversal(evidence_sentence, clean_assertion):
        return Verdict(STATUS_CONTRADICTED, "POLARITY_REVERSAL", boundary, start_ms, norm_source)
    if not complete_boundary:
        return Verdict(STATUS_INSUFFICIENT, "PARTIAL_BOUNDARY", BOUNDARY_PARTIAL, start_ms, norm_source)
    if has_ungrounded_tech_entity(evidence_sentence, clean_assertion):
        return Verdict(STATUS_INSUFFICIENT, "UNGROUNDED_ENTITY", boundary, start_ms, norm_source)
    if has_ungrounded_claim(evidence_sentence, clean_assertion):
        return Verdict(STATUS_INSUFFICIENT, "UNGROUNDED_CLAIM", boundary, start_ms, norm_source)

    norm_model = model_verdict.strip().upper() if model_verdict else ""
    if norm_model == STATUS_CONTRADICTED:
        return Verdict(STATUS_CONTRADICTED, "MODEL_CONTRADICTED", BOUNDARY_COMPLETE, start_ms, norm_source)
    if norm_model == STATUS_INSUFFICIENT:
        return Verdict(STATUS_INSUFFICIENT, "MODEL_INSUFFICIENT", BOUNDARY_COMPLETE, start_ms, norm_source)
    return Verdict(STATUS_SUPPORTED, "VERIFIED", BOUNDARY_COMPLETE, start_ms, norm_source)


def read_tsv(path: Path) -> list[dict[str, str]]:
    with path.open("r", encoding="utf-8", newline="") as handle:
        reader = csv.DictReader(handle, delimiter="\t")
        return [dict(row) for row in reader]


def load_predictions(path: Path) -> dict[str, Any]:
    if path.suffix.lower() == ".json":
        raw = json.loads(path.read_text(encoding="utf-8"))
        if isinstance(raw, dict):
            return raw
        raise ValueError("JSON predictions file must be an object mapping sample_id to verdict")
    preds: dict[str, Any] = {}
    for row in read_tsv(path):
        sid = row.get("sample_id") or row.get("case_id")
        verdict = row.get("verdict") or row.get("model_verdict") or row.get("predicted_label") or ""
        if sid:
            structured = any(key in row for key in ("minimal_quote", "supporting_segment_id", "latency_ms", "total_tokens"))
            preds[sid] = {**row, "verdict": verdict} if structured else verdict
    return preds


def normalized_contains_quote(text: str, quote: str) -> bool:
    if not text or not quote or not quote.strip():
        return False

    def normalize(value: str) -> str:
        return "".join(
            ch for ch in value
            if not (ch.isspace() or unicodedata.category(ch).startswith("P") or unicodedata.category(ch).startswith("Z"))
        ).lower()

    needle = normalize(quote)
    has_non_ascii = any(ord(ch) > 127 for ch in needle)
    min_len = 2 if has_non_ascii else 4
    if len(needle) < min_len:
        return False
    return needle in normalize(text)


def apply_prediction(row: dict[str, str], baseline: Verdict, prediction: Any) -> Verdict:
    # Legacy labels can veto support, but a bare SUPPORTED has no verifiable quote.
    legacy = isinstance(prediction, str)
    data = {"verdict": prediction} if legacy else prediction
    if not isinstance(data, dict) or not isinstance(data.get("verdict"), str):
        return baseline
    status = data["verdict"].strip().upper()
    if status not in LABELS:
        return baseline
    # L2 may never upgrade an L1 UNGROUNDED_NUMERIC or UNGROUNDED_CLAIM to SUPPORTED.
    if baseline.reason_code in ("UNGROUNDED_NUMERIC", "UNGROUNDED_CLAIM") and status == STATUS_SUPPORTED:
        return baseline
    # The frozen holdout has one evidence segment per row and no segment_id column.
    segment_id = row.get("segment_id", row["sample_id"]).strip()
    quote = data.get("minimal_quote")
    valid_id = segment_id and data.get("supporting_segment_id") == segment_id
    valid_quote = isinstance(quote, str) and normalized_contains_quote(row["segment_text"], quote)
    if (not legacy and not valid_id) or (status == STATUS_SUPPORTED and not valid_quote):
        status, reason = STATUS_INSUFFICIENT, "MODEL_CITATION_INVALID"
    else:
        reason = "MODEL_" + status
    return Verdict(status, reason, baseline.boundary, baseline.timestamp_ms, baseline.source_type)


def usage_summary(predictions: list[Any]) -> dict[str, Any]:
    latencies = []
    tokens = []
    for prediction in predictions:
        if not isinstance(prediction, dict):
            continue
        latency = prediction.get("latency_ms")
        count = prediction.get("total_tokens")
        if re.fullmatch(r"[0-9]+(?:[.][0-9]+)?", str(latency)) and math.isfinite(float(latency)):
            latencies.append(float(latency))
        if re.fullmatch(r"[0-9]+", str(count)):
            tokens.append(int(count))
    return {
        "eligible_count": len(predictions),
        "missing_predictions": predictions.count(None),
        "latency_reported": len(latencies),
        "latency_ms_total": sum(latencies) if latencies else None,
        "latency_ms_mean": round(sum(latencies) / len(latencies), 2) if latencies else None,
        "tokens_reported": len(tokens),
        "total_tokens": sum(tokens) if tokens else None,
    }


def comparison_metrics(metrics: dict[str, Any]) -> dict[str, float]:
    return {
        "accuracy": metrics["accuracy"],
        "macro_f1": metrics["macro_f1"],
        "insufficient_recall": metrics["per_label"][STATUS_INSUFFICIENT]["recall"],
        "supported_recall": metrics["per_label"][STATUS_SUPPORTED]["recall"],
    }


def compute_classification_metrics(pairs: list[tuple[str, str]]) -> dict[str, Any]:
    matrix: dict[str, dict[str, int]] = {g: {p: 0 for p in LABELS} for g in LABELS}
    correct = 0
    for gold, pred in pairs:
        if gold in matrix and pred in matrix[gold]:
            matrix[gold][pred] += 1
        if gold == pred:
            correct += 1

    total = len(pairs)
    accuracy = round(correct / total, 4) if total else 0.0
    per_label: dict[str, dict[str, Any]] = {}
    macro_p = 0.0
    macro_r = 0.0
    macro_f1 = 0.0

    for label in LABELS:
        tp = matrix[label][label]
        fp = sum(matrix[other][label] for other in LABELS if other != label)
        fn = sum(matrix[label][other] for other in LABELS if other != label)
        support = tp + fn
        precision = tp / (tp + fp) if (tp + fp) else 0.0
        recall = tp / support if support else 0.0
        f1 = (2 * precision * recall / (precision + recall)) if (precision + recall) else 0.0
        macro_p += precision
        macro_r += recall
        macro_f1 += f1
        per_label[label] = {
            "tp": tp,
            "fp": fp,
            "fn": fn,
            "support": support,
            "precision": round(precision, 4),
            "recall": round(recall, 4),
            "f1": round(f1, 4),
        }

    n_labels = len(LABELS)
    return {
        "total": total,
        "correct": correct,
        "accuracy": accuracy,
        "macro_precision": round(macro_p / n_labels, 4),
        "macro_recall": round(macro_r / n_labels, 4),
        "macro_f1": round(macro_f1 / n_labels, 4),
        "per_label": per_label,
        "confusion_matrix": matrix,
    }


def _portable_path(path: Path) -> str:
    try:
        return path.resolve().relative_to(Path(__file__).resolve().parents[2]).as_posix()
    except ValueError:
        return path.name


def run_boundary_mode(input_path: Path, summary_json: bool) -> int:
    rows = read_tsv(input_path)
    if len(rows) < 60:
        print(f"FAIL: boundary suite requires >= 60 cases, found {len(rows)}", file=sys.stderr)
        return 1

    failures: list[dict[str, str]] = []
    by_category: dict[str, dict[str, int]] = defaultdict(lambda: {"total": 0, "passed": 0})
    pairs: list[tuple[str, str]] = []

    for row in rows:
        case_id = row["case_id"]
        category = row["category"]
        verdict = verify_claim(
            source_type=row["source_type"],
            segment_text=row["segment_text"],
            start_ms=int(row["start_ms"]),
            quote=row["quote"],
            assertion=row["assertion"],
            model_verdict=row.get("model_verdict", ""),
        )
        expected_status = row["expected_status"]
        expected_reason = row["expected_reason"]
        expected_boundary = row["expected_boundary"]

        pairs.append((expected_status, verdict.status))
        by_category[category]["total"] += 1
        matched = (
            verdict.status == expected_status
            and verdict.reason_code == expected_reason
            and verdict.boundary == expected_boundary
        )
        if matched:
            by_category[category]["passed"] += 1
        else:
            failures.append({
                "case_id": case_id,
                "category": category,
                "expected": f"{expected_status}/{expected_reason}/{expected_boundary}",
                "actual": f"{verdict.status}/{verdict.reason_code}/{verdict.boundary}",
            })

    total = len(rows)
    passed = total - len(failures)
    metrics = compute_classification_metrics(pairs)
    payload = {
        "mode": "boundary",
        "dataset": _portable_path(input_path),
        "total": total,
        "passed": passed,
        "failed": len(failures),
        "pass_rate": round(passed / total, 4) if total else 0.0,
        "by_category": dict(sorted(by_category.items())),
        "classification": metrics,
        "failures": failures,
    }

    if summary_json:
        print(json.dumps(payload, ensure_ascii=False, indent=2))
    else:
        print(f"[boundary] dataset={input_path.name} total={total} passed={passed} failed={len(failures)} pass_rate={payload['pass_rate']:.2%}")
        for cat, stats in sorted(by_category.items()):
            print(f"  - {cat}: {stats['passed']}/{stats['total']}")
        for fail in failures:
            print(f"  FAIL {fail['case_id']} ({fail['category']}): expected {fail['expected']}, got {fail['actual']}", file=sys.stderr)

    return 0 if not failures else 1


def run_semantic_mode(
    input_path: Path, predictions_path: Path | None, summary_json: bool, min_accuracy: float = 0.0
) -> int:
    rows = read_tsv(input_path)
    predictions = load_predictions(predictions_path) if predictions_path else {}

    seen_ids: set[str] = set()
    groups: dict[str, set[str]] = defaultdict(set)
    scenario_counts: Counter[str] = Counter()
    label_counts: Counter[str] = Counter()
    reason_counts: Counter[str] = Counter()

    baseline_pairs: list[tuple[str, str]] = []
    eligible_predictions: list[Any] = []
    all_pairs: list[tuple[str, str]] = []
    by_scenario_pairs: dict[str, list[tuple[str, str]]] = defaultdict(list)
    by_difficulty_pairs: dict[str, list[tuple[str, str]]] = defaultdict(list)

    for row in rows:
        sid = row["sample_id"]
        if sid in seen_ids:
            print(f"FAIL: duplicate sample_id {sid}", file=sys.stderr)
            return 1
        seen_ids.add(sid)

        gold = row["gold_label"]
        if gold not in LABELS:
            print(f"FAIL: invalid gold_label {gold} for {sid}", file=sys.stderr)
            return 1
        scenario = row["scenario"]
        group_id = row["group_id"]
        difficulty = row.get("difficulty", "unspecified")

        groups[group_id].add(gold)
        scenario_counts[scenario] += 1
        label_counts[gold] += 1

        verdict = verify_claim(
            source_type=row["source_type"],
            segment_text=row["segment_text"],
            start_ms=int(row["start_ms"]),
            quote=row["quote"],
            assertion=row["assertion"],
        )
        baseline_pairs.append((gold, verdict.status))
        l2_eligible = verdict.boundary == BOUNDARY_COMPLETE and (
            verdict.status == STATUS_SUPPORTED
            or verdict.reason_code in ("UNGROUNDED_NUMERIC", "UNGROUNDED_ENTITY")
        )
        if predictions_path and l2_eligible:
            prediction = predictions.get(sid)
            eligible_predictions.append(prediction)
            verdict = apply_prediction(row, verdict, prediction)
        reason_counts[verdict.reason_code] += 1
        pair = (gold, verdict.status)
        all_pairs.append(pair)
        by_scenario_pairs[scenario].append(pair)
        by_difficulty_pairs[difficulty].append(pair)

    balanced_groups = len(groups) >= 24 and all(labels == set(LABELS) for labels in groups.values())
    if len(rows) != len(groups) * len(LABELS) or not balanced_groups:
        print(
            f"FAIL: semantic holdout must have >=24 balanced groups x 3 labels, "
            f"found rows={len(rows)} groups={len(groups)} balanced={balanced_groups}",
            file=sys.stderr,
        )
        return 1

    payload = {
        "mode": "semantic",
        "evaluator": "rule_plus_predictions" if predictions_path else "deterministic_rules_offline",
        "dataset": {
            "path": _portable_path(input_path),
            "total": len(rows),
            "groups": len(groups),
            "balanced_groups": balanced_groups,
            "balanced_24x3": len(groups) == 24 and balanced_groups,
            "scenarios": dict(sorted(scenario_counts.items())),
            "label_distribution": {label: label_counts[label] for label in LABELS},
        },
        "overall": compute_classification_metrics(all_pairs),
        "by_scenario": {
            scenario: compute_classification_metrics(pairs)
            for scenario, pairs in sorted(by_scenario_pairs.items())
        },
        "by_difficulty": {
            diff: {
                "total": len(pairs),
                "correct": sum(1 for g, p in pairs if g == p),
                "accuracy": round(sum(1 for g, p in pairs if g == p) / len(pairs), 4) if pairs else 0.0,
            }
            for diff, pairs in sorted(by_difficulty_pairs.items())
        },
        "reason_code_distribution": dict(sorted(reason_counts.items())),
    }
    if predictions_path:
        baseline = compute_classification_metrics(baseline_pairs)
        before = comparison_metrics(baseline)
        after = comparison_metrics(payload["overall"])
        payload["shadow_comparison"] = {
            "baseline_l1": {**baseline, **before},
            "hybrid_l1_plus_l2": {**payload["overall"], **after},
            "delta": {key: round(after[key] - before[key], 4) for key in before},
            "usage": usage_summary(eligible_predictions),
        }
        passed = after["insufficient_recall"] >= 0.80 and after["macro_f1"] >= 0.85 and after["supported_recall"] >= 0.85
        payload["gate_decision"] = "PASS_PROMOTION_GATE" if passed else "KEEP_HYBRID_VERIFIER_DISABLED"

    if summary_json:
        print(json.dumps(payload, ensure_ascii=False, indent=2))
    else:
        overall = payload["overall"]
        print(
            f"[semantic] dataset={input_path.name} rows={len(rows)} groups={len(groups)} "
            f"evaluator={payload['evaluator']} accuracy={overall['accuracy']:.2%} macro_f1={overall['macro_f1']:.4f}"
        )
        for scenario, metrics in payload["by_scenario"].items():
            print(f"  - {scenario}: total={metrics['total']} accuracy={metrics['accuracy']:.2%} macro_f1={metrics['macro_f1']:.4f}")
        print("  - confusion_matrix:")
        for gold in LABELS:
            row_counts = overall["confusion_matrix"][gold]
            print(f"      gold={gold:<12} -> " + ", ".join(f"{pred}={row_counts[pred]}" for pred in LABELS))
    if min_accuracy > 0.0 and payload["overall"]["accuracy"] < min_accuracy:
        print(
            f"FAIL: semantic accuracy {payload['overall']['accuracy']:.4f} < min_accuracy {min_accuracy:.4f}",
            file=sys.stderr,
        )
        return 1
    return 0


def main(argv: list[str] | None = None) -> int:
    eval_dir = Path(__file__).resolve().parent
    parser = argparse.ArgumentParser(description="PitayaFlow layered evidence claim evaluation runner.")
    parser.add_argument(
        "--mode",
        choices=("boundary", "semantic"),
        required=True,
        help="Evaluation pyramid layer: boundary (deterministic rules) or semantic (24x3 holdout).",
    )
    parser.add_argument("--input", type=Path, default=None, help="Optional custom TSV input path.")
    parser.add_argument("--predictions", type=Path, default=None, help="Optional JSON/TSV model verdicts for semantic mode.")
    parser.add_argument("--summary", action="store_true", help="Output structured JSON accuracy/recall/confusion matrix.")
    parser.add_argument("--min-accuracy", type=float, default=0.0, help="Optional accuracy regression floor for semantic mode.")
    args = parser.parse_args(argv)

    if args.mode == "boundary":
        target = args.input or (eval_dir / "boundary-cases.tsv")
        return run_boundary_mode(target, args.summary)
    target = args.input or (eval_dir / "semantic-holdout.tsv")
    return run_semantic_mode(target, args.predictions, args.summary, args.min_accuracy)


if __name__ == "__main__":
    raise SystemExit(main())
