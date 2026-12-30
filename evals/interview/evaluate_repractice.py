#!/usr/bin/env python3
"""PitayaFlow S29 (PF-054): 确定性零打分面试缺口补课后再练核验与评测引擎。

与 Java `InterviewGapRepracticeService` 保持规则同构：
1. 零打分契约（scoring_enabled = False，严禁输出 score / grade / rating）；
2. 复用句级 LCS Diff 抽取新增/修改练习句；
3. 对每条新增句结合可用公开课学习卡引文与原题缺口做双层防伪核验：
   - UNGROUNDED_NEW_CLAIM：与公开课引文及 gap 均无关联；
   - KEYWORD_ONLY_UNSUPPORTED：命中概念关键词，但遗漏前提/阈值/边界/因果机制，或含绝对化/矛盾表述；
   - CONDITION_GROUNDED：具备技术实体、实质前提/边界/机制结构，覆盖关键约束线索，且无矛盾/绝对化。
"""

from __future__ import annotations

import argparse
from dataclasses import dataclass
import json
from pathlib import Path
import re
from typing import Any
import unicodedata

ROOT = Path(__file__).resolve().parent
DATASET_FILE = ROOT / "repractice-20.json"

MODE_DETERMINISTIC_REPRACTICE_CHECK = "DETERMINISTIC_REPRACTICE_CHECK"
VERDICT_CONDITION_GROUNDED = "CONDITION_GROUNDED"
VERDICT_KEYWORD_ONLY_UNSUPPORTED = "KEYWORD_ONLY_UNSUPPORTED"
VERDICT_UNGROUNDED_NEW_CLAIM = "UNGROUNDED_NEW_CLAIM"

SENTENCE_SPLIT = re.compile(r"[。！？!?；;\r\n]+")
CLAUSE_SPLIT = re.compile(r"[，,；;。！？!?：:\r\n]+")
WHITESPACE = re.compile(r"\s+")
ASCII_TERM = re.compile(r"[a-z0-9][a-z0-9_+#./-]{1,35}")
CJK_RUN = re.compile(r"[\u4e00-\u9fff]+")

IGNORANCE_DISCLAIMER = re.compile(
    r"没用过|没有用过|没接触过|没有接触过|不太清楚|不清楚|不了解|不太了解|不知道|忘记了|记不清|没了解过"
)

STOP_ASCII = frozenset({
    "the", "and", "for", "with", "from", "this", "that", "what", "how", "why",
    "are", "was", "were", "has", "have", "had", "not", "but", "can", "will",
    "into", "over", "under", "when", "then", "also", "only", "each", "every",
    "http", "sql", "api", "url", "id",
})

STOP_CJK = frozenset({
    "什么", "怎么", "如何", "为什", "机制", "原理", "问题", "细节", "情况", "说明",
    "补充", "过程", "方式", "场景", "相关", "具体", "以及", "或者", "没有", "是否",
    "进行", "我们", "项目", "系统", "可以", "能够", "已经", "同时", "并且", "而且",
    "主要", "负责", "完成", "支持", "实现", "处理", "提升", "降低", "需要", "如果",
    "因为", "所以", "但是", "不是", "不会", "不能", "使用", "采用", "通过", "引入",
    "开启", "加上", "用来", "线上", "后来", "比如", "就是", "这个", "那个",
    "时候", "一定", "总是", "直接", "默认", "参数", "功能", "方案", "策略", "技术",
    "优化", "性能", "解决", "保护", "保障", "稳定", "服务", "业务", "数据",
    "查询", "操作", "请求", "连接", "内存", "线程", "网络", "集群", "节点", "缓存",
    "队列", "消息", "事务", "索引", "未说", "未提", "缺少", "缺失",
})

# 防伪 A：绝对化/无条件保证模式
UNCONDITIONAL_PATTERNS = [
    re.compile(r"(?:一定|必然|永远|绝对)(?:能|会|不会|不|保证|防止|解决)"),
    re.compile(r"(?:总是|总会)(?:能|会|不会|不|保证|零|既)"),
    re.compile(r"无条件"),
    re.compile(r"(?:默认|直接)(?:就行|就能|就保证|就实现|就解决|彻底|不会|不加|支持跨分片|刷新本地)"),
    re.compile(r"直接开启"),
    re.compile(r"彻底解决(?:所有|全部)?"),
    re.compile(r"零成本"),
    re.compile(r"只要[^，,。；;]{0,18}(?:有一次|走了|选好)[^，,。；;]{0,18}(?:就会|就默认|就能)"),
]
LEADING_NEGATION_GUARD = re.compile(r"(?:不能|无法|不会|并非|不是|而非|并不是|不保证|并不能|仍不能)[^，,。；;]{0,4}$")

# 防伪 B：禁止/边界模式与一致性等级矛盾
FORBIDDEN_CLAUSE_PATTERN = re.compile(
    r"(严禁|绝不能|禁止|不刷新|不能在[^，,。；;]{0,10}直接做|严禁在[^，,。；;]{0,10}直接做|避免在[^，,。；;]{0,10}直接做)"
    r"([^，,。；;！？!?\r\n]{2,34})"
)
CLAUSE_NEGATION_OR_AVOID = re.compile(r"严禁|禁止|绝不能|不可|不能|不要|不刷新|不会|不|避免|切忌|防止|拒绝|未|非|无|并非|而非")
EVENTUAL_ONLY_CUE = re.compile(r"最终一致|不能保证(?:绝对)?零丢失|非强一致|而非强一致|只能将丢失窗口限制")
STRONG_OR_ZERO_LOSS_CLAIM = re.compile(r"(?:强一致|零丢失|绝对不丢)")
HYPOTHETICAL_PREFIX = re.compile(r"(?:若|如果|当)[^，,。；;]{0,12}(?:要求|需要)$")

# 定量阈值（带明确单位）
QUANTITY_UNIT_PATTERN = re.compile(
    r"(?<![A-Za-z0-9./])(\d+(?:\.\d+)?)\s*(ms|毫秒|s|秒|min|分钟|%|msl)(?![A-Za-z])",
    re.IGNORECASE,
)

# 防伪 C：实质条件/顺序机制/权衡边界结构信号（允许条件从句跨逗号连接到主句，不放行空壳"因为...所以"）
CONDITION_STRUCTURE_PATTERNS = [
    re.compile(r"(?:仅在|只在|只有在|只有当|仅当|前提是?|条件是?|除非)"),
    re.compile(r"(?:当|如果|若|一旦)[^。；;！？!?]{2,48}(?:时|后|则|就|会|需|用|改|仍|才会|无法|只能|不能|优先|可以)"),
    re.compile(r"(?:否则|未显式|不显式|不传|未命中|失联超过|超过[^，,。；;]{1,14}时|达到[^，,。；;]{1,20}且)"),
]
MECHANISM_STRUCTURE_PATTERNS = [
    re.compile(r"先[^。；;！？!?]{2,48}(?:再|后再)"),
    re.compile(r"(?:同一(?:个)?本地|同一库内)[^，,。；;！？!?]{1,24}事务"),
    re.compile(r"原子(?:执行|扣减|计算|校验|完成)"),
    re.compile(r"(?:待|确认)[^，,。；;！？!?]{2,24}(?:后再|才)"),
    re.compile(r"配合[^，,。；;！？!?]{2,24}(?:避免|防止|限制|阻断|校验|只放行|放行|兜底)"),
    re.compile(r"(?:是为了|是因为|目的是)[^。；;！？!?]{4,48}"),
    re.compile(r"(?:通过|借助)[^，,。；;！？!?]{3,32}(?:消除|避免|防止|限制|确保|允许|控制|拦截|阻断|压缩|隔离)"),
    re.compile(r"(?:退化为|一致性哈希|double-check|单飞|异步重试|探活|阻塞该连接)"),
]
BOUNDARY_STRUCTURE_PATTERNS = [
    re.compile(r"(?:从而|以防止|以避免|以缩小|换取|代价是)"),
    re.compile(r"(?:但|而)(?:因为|由于|前提|仍|一旦|多个|容易|如果|若|需要[^，,。；;]{2,24}才|强制|只能|不能|无法)"),
    re.compile(r"虽(?:然)?[^。；;！？!?]{2,28}但"),
    re.compile(r"(?:而非|而不是|只能[^，,。；;！？!?]{2,24}(?:不能|而非)|严禁|禁止)"),
]

# 约束线索提取模式（从课程引文与 gap 中提取）
CLUE_PATTERNS = [
    ("PREMISE", re.compile(r"(?:仅在|只在|只有在|只有当|仅当|当|如果|若|一旦)([^，,。；;！？!?\r\n]{3,46}?)(?:时|下|后|才|就会|会|就)")),
    ("PREMISE", re.compile(r"(?:前提是?|条件是?)([^，,。；;！？!?\r\n]{3,46})")),
    ("PREMISE", re.compile(r"(?:否则|不然)([^，,。；;！？!?\r\n]{3,42})")),
    ("MECHANISM", re.compile(r"(先[^。；;！？!?\r\n]{2,48}(?:再|后再)[^，,。；;！？!?\r\n]{2,28})")),
    ("MECHANISM", re.compile(r"(?:必须|需要|需|配合|依赖|借助)([^，,。；;！？!?\r\n]{4,44})")),
    ("MECHANISM", re.compile(r"((?:允许|约束|限制|确保|消除|回表扫描)[^，,。；;！？!?\r\n]{4,40})")),
    ("BOUNDARY", re.compile(r"((?:严禁|绝不能|禁止|不刷新|不能保证|无法再|只能|而非|退化为|仅放行)[^，,。；;！？!?\r\n]{2,34})")),
    ("BOUNDARY", re.compile(r"((?:但|而)(?:会|容易|仍|强制|仅|无法|不能)[^，,。；;！？!?\r\n]{3,38})")),
    ("BOUNDARY", re.compile(r"(?:而)([^，,。；;！？!?\r\n]{1,12}(?:强制|仅在|虽然|必须|需要|只能)[^，,。；;！？!?\r\n]{2,28})")),
]

GAP_FILLER_PHRASES = (
    "未说明", "没有说明", "缺少", "缺失", "未提及", "没有提及", "未提到", "没有提到",
    "未展开", "没有展开", "建议补充", "需要补充", "可以补充", "请补充", "未解释",
    "没有解释", "未量化", "未给出", "没有给出", "未涵盖", "不够具体", "待补充",
    "未区分", "没有区分",
)


@dataclass(frozen=True)
class CourseCardEvidence:
    card_id: str
    quote: str
    note: str = ""
    availability: str = "AVAILABLE"
    video_title: str = ""
    origin: str = "ASR"


@dataclass(frozen=True)
class ConditionClue:
    kind: str
    label: str
    raw_clause: str
    constraint_tokens: frozenset[str]
    source_card_id: str | None


def normalize_text(text: str | None) -> str:
    if not text:
        return ""
    return unicodedata.normalize("NFKC", text).lower().strip()


def split_sentences(text: str | None) -> list[str]:
    if not text or not text.strip():
        return []
    return [part.strip() for part in SENTENCE_SPLIT.split(text.strip()) if part.strip()]


def normalize_sentence(sentence: str) -> str:
    return WHITESPACE.sub(" ", normalize_text(sentence)).strip()


def compute_sentence_diff(original: str | None, revised: str | None) -> list[dict[str, Any]]:
    orig = split_sentences(original)
    rev = split_sentences(revised)
    m, n = len(orig), len(rev)
    norm_orig = [normalize_sentence(s) for s in orig]
    norm_rev = [normalize_sentence(s) for s in rev]

    dp = [[0] * (n + 1) for _ in range(m + 1)]
    for i in range(m - 1, -1, -1):
        for j in range(n - 1, -1, -1):
            if norm_orig[i] == norm_rev[j]:
                dp[i][j] = dp[i + 1][j + 1] + 1
            else:
                dp[i][j] = max(dp[i + 1][j], dp[i][j + 1])

    items: list[dict[str, Any]] = []
    i = j = 0
    while i < m and j < n:
        if norm_orig[i] == norm_rev[j]:
            items.append({"change_type": "UNCHANGED", "text": rev[j], "original_index": i, "revised_index": j})
            i += 1
            j += 1
        elif dp[i + 1][j] >= dp[i][j + 1]:
            items.append({"change_type": "REMOVED", "text": orig[i], "original_index": i, "revised_index": None})
            i += 1
        else:
            items.append({"change_type": "ADDED", "text": rev[j], "original_index": None, "revised_index": j})
            j += 1
    while i < m:
        items.append({"change_type": "REMOVED", "text": orig[i], "original_index": i, "revised_index": None})
        i += 1
    while j < n:
        items.append({"change_type": "ADDED", "text": rev[j], "original_index": None, "revised_index": j})
        j += 1
    return items


def is_all_digits(token: str) -> bool:
    return bool(token) and all(ch.isdigit() or ch == "." for ch in token)


def extract_terms(text: str | None) -> list[str]:
    norm = normalize_text(text)
    if not norm:
        return []
    for filler in GAP_FILLER_PHRASES:
        norm = norm.replace(filler, " ")
    terms: list[str] = []
    seen: set[str] = set()

    for m in ASCII_TERM.finditer(norm):
        tok = m.group(0).strip(".-/")
        if len(tok) < 2 or tok in STOP_ASCII or is_all_digits(tok):
            continue
        if tok not in seen:
            seen.add(tok)
            terms.append(tok)

    for m in CJK_RUN.finditer(norm):
        run = m.group(0)
        if len(run) == 2:
            if run not in STOP_CJK and run not in seen:
                seen.add(run)
                terms.append(run)
        elif len(run) >= 3:
            for idx in range(len(run) - 1):
                bg = run[idx:idx + 2]
                if bg not in STOP_CJK and bg not in seen:
                    seen.add(bg)
                    terms.append(bg)
    return terms


def extract_ascii_tokens(text: str | None) -> set[str]:
    return {t for t in extract_terms(text) if all(ord(ch) < 128 for ch in t) and len(t) >= 2}


def extract_quantities(text: str | None) -> list[tuple[str, float, str]]:
    norm = normalize_text(text)
    out: list[tuple[str, float, str]] = []
    for m in QUANTITY_UNIT_PATTERN.finditer(norm):
        val = float(m.group(1))
        unit = m.group(2).lower()
        if unit in ("ms", "毫秒"):
            out.append(("TIME_MS", val, m.group(0)))
        elif unit in ("s", "秒"):
            out.append(("TIME_MS", val * 1000.0, m.group(0)))
        elif unit in ("min", "分钟"):
            out.append(("TIME_MS", val * 60000.0, m.group(0)))
        elif unit == "%":
            out.append(("PERCENT", val, m.group(0)))
        elif unit == "msl":
            out.append(("MSL", val, m.group(0)))
    return out


def extract_condition_clues(
    text: str,
    source_card_id: str | None,
    topic_terms: set[str],
) -> list[ConditionClue]:
    clues: list[ConditionClue] = []
    seen_labels: set[str] = set()
    for sentence in split_sentences(text):
        for kind, pattern in CLUE_PATTERNS:
            for match in pattern.finditer(sentence):
                clause = match.group(1).strip(" ，,；;：:()（）")
                if len(clause) < 3:
                    continue
                raw_tokens = set(extract_terms(clause))
                # 剔除仅在主题标题中出现的高频标签词，保留真正的条件/动作/阈值特征词
                constraint_tokens = frozenset(t for t in raw_tokens if t not in topic_terms)
                if not constraint_tokens:
                    constraint_tokens = frozenset(raw_tokens)
                if not constraint_tokens:
                    continue
                label = f"{'前提' if kind == 'PREMISE' else '机制' if kind == 'MECHANISM' else '边界'}：{clause}"
                if label in seen_labels:
                    continue
                seen_labels.add(label)
                clues.append(ConditionClue(kind, label, clause, constraint_tokens, source_card_id))
    return clues


def has_unconditional_overclaim(sentence: str) -> bool:
    for pattern in UNCONDITIONAL_PATTERNS:
        for m in pattern.finditer(sentence):
            prefix = sentence[max(0, m.start() - 10):m.start()]
            if LEADING_NEGATION_GUARD.search(prefix):
                continue
            return True
    return False


def find_boundary_contradictions(
    sentence: str,
    reference_texts: list[str],
) -> list[str]:
    contradictions: list[str] = []
    combined_ref = "\n".join(reference_texts)

    # 1. 最终一致/非零丢失边界反转
    if EVENTUAL_ONLY_CUE.search(combined_ref):
        for clause in CLAUSE_SPLIT.split(sentence):
            c = clause.strip()
            if not c:
                continue
            m = STRONG_OR_ZERO_LOSS_CLAIM.search(c)
            if not m:
                continue
            before = c[:m.start()]
            if CLAUSE_NEGATION_OR_AVOID.search(c) or HYPOTHETICAL_PREFIX.search(before):
                continue
            contradictions.append("与课程引文的最终一致/非绝对零丢失边界冲突，不可声称无条件强一致或零丢失")
            break

    # 2. 禁止/规避动作被正向推荐（跨引文与缺口分句做双翼分支隔离，如 ASK 不刷新 vs MOVED 才更新）
    seen_forbidden: set[str] = set()
    sent_ascii = extract_ascii_tokens(sentence)
    all_ref_sentences: list[str] = []
    for ref in reference_texts:
        all_ref_sentences.extend(split_sentences(ref))
    all_ref_ascii: set[str] = set()
    for ref_sent in all_ref_sentences:
        all_ref_ascii.update(extract_ascii_tokens(ref_sent))

    for ref_sent in all_ref_sentences:
        ref_ascii = extract_ascii_tokens(ref_sent)
        contrast_ascii = all_ref_ascii - ref_ascii

        for m in FORBIDDEN_CLAUSE_PATTERN.finditer(ref_sent):
            action_verb = m.group(1).strip()
            target = m.group(2).strip(" ，,；;：:")
            target_tokens = [t for t in extract_terms(target) if len(t) >= 2]
            if not target_tokens:
                continue
            ascii_targets = [t for t in target_tokens if all(ord(ch) < 128 for ch in t) and len(t) >= 3]

            # 若当前待检句完全未提本禁止分句绑定的主语（如 ASK）而显式落在对比分支（如 MOVED），则不误套本分支禁止约束
            if (
                not ascii_targets
                and ref_ascii
                and contrast_ascii
                and not (sent_ascii & ref_ascii)
                and (sent_ascii & contrast_ascii)
            ):
                continue

            has_positive_hit = False
            has_explicit_prohibition = False
            for clause in CLAUSE_SPLIT.split(sentence):
                c = clause.strip()
                if not c:
                    continue
                c_terms = set(extract_terms(c))
                hit = False
                if ascii_targets and any(t in c_terms for t in ascii_targets):
                    hit = True
                elif len(target_tokens) >= 2 and len(set(target_tokens) & c_terms) >= 2:
                    hit = True
                if not hit:
                    continue
                if CLAUSE_NEGATION_OR_AVOID.search(c):
                    has_explicit_prohibition = True
                else:
                    has_positive_hit = True
            if has_positive_hit and not has_explicit_prohibition:
                msg = f"违反课程引文边界限制（{action_verb}{target}）"
                if msg not in seen_forbidden:
                    seen_forbidden.add(msg)
                    contradictions.append(msg)

    # 3. 定量阈值矛盾
    ref_quants = extract_quantities(combined_ref)
    sent_quants = extract_quantities(sentence)
    if ref_quants and sent_quants:
        for s_dim, s_val, s_raw in sent_quants:
            same_dim = [r_val for r_dim, r_val, _ in ref_quants if r_dim == s_dim]
            if same_dim and not any(abs(r_val - s_val) <= max(0.01, abs(r_val) * 0.05) for r_val in same_dim):
                contradictions.append(f"关键数值阈值（{s_raw}）与课程引文不一致")
                break

    return contradictions


def has_substantive_structure(sentence: str) -> bool:
    return (
        any(p.search(sentence) for p in CONDITION_STRUCTURE_PATTERNS)
        or any(p.search(sentence) for p in MECHANISM_STRUCTURE_PATTERNS)
        or any(p.search(sentence) for p in BOUNDARY_STRUCTURE_PATTERNS)
    )


def clue_covered_by_sentence(clue: ConditionClue, sentence: str, sentence_terms: set[str]) -> bool:
    if not clue.constraint_tokens:
        return False
    hits = clue.constraint_tokens & sentence_terms
    if not hits:
        return False
    if len(hits) >= 2:
        return True
    if len(clue.constraint_tokens) <= 2 and len(hits) >= 1:
        return True
    for tok in hits:
        if all(ord(ch) < 128 for ch in tok) and len(tok) >= 5:
            return True
    clue_quants = extract_quantities(clue.raw_clause)
    sent_quants = extract_quantities(sentence)
    for c_dim, c_val, _ in clue_quants:
        if any(s_dim == c_dim and abs(s_val - c_val) <= max(0.01, abs(c_val) * 0.05) for s_dim, s_val, _ in sent_quants):
            return True
    return False


def evaluate_repractice(
    original_answer: str | None,
    revised_answer: str | None,
    gaps: list[str] | None,
    course_cards: list[CourseCardEvidence] | None,
) -> dict[str, Any]:
    available_cards = [
        c for c in (course_cards or [])
        if c.availability == "AVAILABLE" and (c.quote.strip() or c.note.strip())
    ]
    clean_gaps = [g.strip() for g in (gaps or []) if g and g.strip()]

    diffs = compute_sentence_diff(original_answer, revised_answer)
    added_sentences = [d["text"] for d in diffs if d["change_type"] == "ADDED"]

    card_terms: dict[str, set[str]] = {}
    card_texts: dict[str, str] = {}
    for card in available_cards:
        combined = f"{card.quote.strip()} {card.note.strip()}".strip()
        card_texts[card.card_id] = combined
        card_terms[card.card_id] = set(extract_terms(combined))

    gap_term_sets = [set(extract_terms(g)) for g in clean_gaps]
    all_gap_terms: set[str] = set().union(*gap_term_sets) if gap_term_sets else set()

    title_terms: set[str] = set()
    for card in available_cards:
        title_terms.update(extract_terms(card.video_title))

    card_clues: dict[str, list[ConditionClue]] = {}
    all_clues: list[ConditionClue] = []
    for card in available_cards:
        clues = extract_condition_clues(card_texts[card.card_id], card.card_id, title_terms)
        card_clues[card.card_id] = clues
        all_clues.extend(clues)
    gap_clues: list[ConditionClue] = []
    for g in clean_gaps:
        gap_clues.extend(extract_condition_clues(g, None, title_terms))
    if not all_clues:
        all_clues.extend(gap_clues)

    sentence_checks: list[dict[str, Any]] = []
    grounded_count = 0
    keyword_only_count = 0
    ungrounded_count = 0
    covered_clue_labels: set[str] = set()

    for sentence in added_sentences:
        sent_terms_list = extract_terms(sentence)
        sent_terms = set(sent_terms_list)

        matched_card_ids: list[str] = []
        matched_terms_ordered: list[str] = []
        matched_terms_seen: set[str] = set()

        for card in available_cards:
            overlap = [t for t in sent_terms_list if t in card_terms[card.card_id]]
            has_strong_ascii = any(all(ord(ch) < 128 for ch in t) and len(t) >= 2 for t in overlap)
            if len(overlap) >= 2 or (has_strong_ascii and len(overlap) >= 1):
                matched_card_ids.append(card.card_id)
                for t in overlap:
                    if t not in matched_terms_seen:
                        matched_terms_seen.add(t)
                        matched_terms_ordered.append(t)

        gap_overlap = [t for t in sent_terms_list if t in all_gap_terms]
        has_gap_hit = len(gap_overlap) >= 2 or any(all(ord(ch) < 128 for ch in t) and len(t) >= 3 for t in gap_overlap)
        for t in gap_overlap:
            if t not in matched_terms_seen:
                matched_terms_seen.add(t)
                matched_terms_ordered.append(t)

        if not matched_card_ids and not has_gap_hit:
            ungrounded_count += 1
            sentence_checks.append({
                "sentence": sentence,
                "verdict": VERDICT_UNGROUNDED_NEW_CLAIM,
                "supported_by_card_ids": [],
                "matched_terms": [],
                "missing_conditions": [],
                "note": "新增表述未关联到本题可用公开课引文或原题缺口，请核对依据或删去无关扩写。",
            })
            continue

        ref_texts = [card_texts[cid] for cid in matched_card_ids]
        if not ref_texts:
            ref_texts = list(clean_gaps)
        else:
            ref_texts.extend(clean_gaps)

        relevant_clues: list[ConditionClue] = []
        for cid in matched_card_ids:
            relevant_clues.extend(card_clues.get(cid, []))
        if not relevant_clues:
            relevant_clues.extend(gap_clues)

        missing_conditions: list[str] = []
        if IGNORANCE_DISCLAIMER.search(sentence):
            missing_conditions.append("仅表达不熟悉/未接触，未补充具体前提条件与机制")

        if has_unconditional_overclaim(sentence):
            missing_conditions.append("包含绝对化/无条件表述，忽略了课程引文中的前提限制或边界条件")

        missing_conditions.extend(find_boundary_contradictions(sentence, ref_texts))

        has_structure = has_substantive_structure(sentence)
        covered_now = [c for c in relevant_clues if clue_covered_by_sentence(c, sentence, sent_terms)]
        uncovered_now = [c for c in relevant_clues if c not in covered_now]

        if not has_structure:
            missing_conditions.append("仅提及概念关键词，缺少明确的触发前提、执行顺序或边界条件说明")
        if relevant_clues and not covered_now:
            for c in uncovered_now[:3]:
                if c.label not in missing_conditions:
                    missing_conditions.append(c.label)

        dedup_missing: list[str] = []
        for item in missing_conditions:
            if item not in dedup_missing:
                dedup_missing.append(item)

        if dedup_missing:
            keyword_only_count += 1
            if not any(c.label in dedup_missing for c in uncovered_now):
                for c in uncovered_now[:2]:
                    if c.label not in dedup_missing:
                        dedup_missing.append(c.label)
            sentence_checks.append({
                "sentence": sentence,
                "verdict": VERDICT_KEYWORD_ONLY_UNSUPPORTED,
                "supported_by_card_ids": matched_card_ids,
                "matched_terms": matched_terms_ordered[:16],
                "missing_conditions": dedup_missing[:5],
                "note": "命中课程概念词，但缺少关键前提条件、边界或存在无条件夸大/冲突，请按缺失条件补齐。",
            })
        else:
            grounded_count += 1
            for c in covered_now:
                covered_clue_labels.add(c.label)
            sentence_checks.append({
                "sentence": sentence,
                "verdict": VERDICT_CONDITION_GROUNDED,
                "supported_by_card_ids": matched_card_ids,
                "matched_terms": matched_terms_ordered[:16],
                "missing_conditions": [],
                "note": "已结合课程引文与缺口补齐关键前提条件与机制边界。",
            })

    remaining_conditions: list[str] = []
    for clue in all_clues:
        if clue.label not in covered_clue_labels and clue.label not in remaining_conditions:
            remaining_conditions.append(clue.label)
        if len(remaining_conditions) >= 8:
            break

    return {
        "scoring_enabled": False,
        "mode": MODE_DETERMINISTIC_REPRACTICE_CHECK,
        "diff": {
            "mode": "DETERMINISTIC_SERVER_DIFF",
            "scoring_enabled": False,
            "sentence_diffs": diffs,
            "added_sentence_count": len(added_sentences),
        },
        "sentence_checks": sentence_checks,
        "summary": {
            "total_added_sentences": len(added_sentences),
            "condition_grounded_count": grounded_count,
            "keyword_only_count": keyword_only_count,
            "ungrounded_count": ungrounded_count,
            "remaining_conditions": remaining_conditions,
        },
    }


def evaluate_dataset(path: Path = DATASET_FILE) -> dict[str, Any]:
    raw = json.loads(path.read_text(encoding="utf-8"))
    cases = raw["cases"]
    if len(cases) != 20 or len({c["case_id"] for c in cases}) != 20:
        raise ValueError("repractice-20.json 必须包含 20 个不同的 case_id")

    case_results: list[dict[str, Any]] = []
    keyword_only_detected = 0
    keyword_only_confused = 0
    grounded_passed = 0
    grounded_confused = 0

    for case in cases:
        cards = [
            CourseCardEvidence(
                card_id=q["card_id"],
                quote=q["quote"],
                note=q.get("note", ""),
                availability=q.get("availability", "AVAILABLE"),
                video_title=q.get("video_title", ""),
                origin=q.get("origin", "ASR"),
            )
            for q in case["course_card_quotes"]
        ]
        kw_res = evaluate_repractice(case["original_answer"], case["keyword_only_draft"], case["gaps"], cards)
        cg_res = evaluate_repractice(case["original_answer"], case["condition_grounded_draft"], case["gaps"], cards)

        kw_sum = kw_res["summary"]
        cg_sum = cg_res["summary"]

        kw_ok = (
            kw_sum["total_added_sentences"] >= 1
            and kw_sum["keyword_only_count"] >= 1
            and kw_sum["condition_grounded_count"] == 0
        )
        cg_ok = (
            cg_sum["total_added_sentences"] >= 1
            and cg_sum["condition_grounded_count"] == cg_sum["total_added_sentences"]
            and cg_sum["keyword_only_count"] == 0
            and cg_sum["ungrounded_count"] == 0
        )

        if kw_ok:
            keyword_only_detected += 1
        else:
            keyword_only_confused += 1

        if cg_ok:
            grounded_passed += 1
        else:
            grounded_confused += 1

        case_results.append({
            "case_id": case["case_id"],
            "topic": case["topic"],
            "subtype": case.get("subtype", ""),
            "keyword_only_detected": kw_ok,
            "condition_grounded_passed": cg_ok,
            "keyword_only_summary": kw_sum,
            "keyword_only_checks": kw_res["sentence_checks"],
            "condition_grounded_summary": cg_sum,
            "condition_grounded_checks": cg_res["sentence_checks"],
        })

    total_drafts = len(cases) * 2
    total_confused = keyword_only_confused + grounded_confused
    return {
        "dataset": {"path": path.name, "cases": len(cases), "drafts": total_drafts},
        "scoring_enabled": False,
        "metrics": {
            "keyword_only_detection_rate": keyword_only_detected / len(cases),
            "condition_grounded_pass_rate": grounded_passed / len(cases),
            "confusion_rate": total_confused / total_drafts,
            "keyword_only_detected": keyword_only_detected,
            "condition_grounded_passed": grounded_passed,
            "total_confused": total_confused,
        },
        "cases": case_results,
    }


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description="面试缺口补课后再练 20 题确定性防伪评测")
    parser.add_argument("--dataset", type=Path, default=DATASET_FILE)
    parser.add_argument("--summary", action="store_true", help="仅输出汇总指标与异常项")
    args = parser.parse_args(argv)

    report = evaluate_dataset(args.dataset)
    if args.summary:
        failures = [
            c for c in report["cases"]
            if not (c["keyword_only_detected"] and c["condition_grounded_passed"])
        ]
        report = {
            "dataset": report["dataset"],
            "scoring_enabled": report["scoring_enabled"],
            "metrics": report["metrics"],
            "failures": failures,
        }
    print(json.dumps(report, ensure_ascii=False, indent=2))
    metrics = report["metrics"]
    passed = (
        metrics["confusion_rate"] == 0.0
        and metrics["keyword_only_detection_rate"] == 1.0
        and metrics["condition_grounded_pass_rate"] == 1.0
    )
    return 0 if passed else 1


if __name__ == "__main__":
    raise SystemExit(main())
