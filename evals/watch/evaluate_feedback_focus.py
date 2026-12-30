"""S29 能力 5：创作者按问题聚焦观众反馈离线评测脚本（纯 Python 标准库）。

在同一总字符预算下对比：
1. 无聚焦默认预算筛选基线（复现 FeedbackBudgetSelector 规则）；
2. 独立 25% 聚焦子预算补选（与 FeedbackFocusService 逻辑同源）+ 剩余预算通用代表补选。
"""
import argparse
import json
import re
import unicodedata
from pathlib import Path
from time import perf_counter

ROOT = Path(__file__).resolve().parent
AUDIENCE_DISCLAIMER = "观众评论与弹幕仅代表观众观点，不构成课程事实证据。"
MATCH_TIMELINE_ALIGNED = "TIMELINE_ALIGNED"
MATCH_KEYWORD_CANDIDATE = "KEYWORD_CANDIDATE_CONFIRM_REQUIRED"
MAX_REPLIES_PER_THREAD = 3
MAX_SEGMENT_LINKS = 3
TIMELINE_WINDOW_MS = 20_000

QUOTABLE_ORIGINS = {
    "NARRATION": {
        "ASR", "PUBLISHER_ASR", "COMMUNITY_SUB", "AUTHOR_FILE", "LOCAL_ASR",
        "MANUAL", "SYNTHETIC", "SYNTHETIC_SCRIPT",
    },
    "VISUAL": {"OCR", "MANUAL", "SYNTHETIC", "SYNTHETIC_SCRIPT"},
}
IMPORTED_CAPTION_ORIGINS = {"PUBLISHER_ASR", "COMMUNITY_SUB", "AUTHOR_FILE", "LOCAL_ASR"}

TIMECODE_RE = re.compile(
    r"(?<![0-9:：.])\[?(?:(\d{1,2})[:：](\d{2})[:：](\d{2})|(\d{1,3})[:：](\d{2}))\]?(?![0-9:：.])"
)
ASCII_TOKEN_RE = re.compile(r"[a-z][a-z0-9]*(?:\+\+|\+|#)|[a-z0-9][a-z0-9_./-]{1,31}")
ZH_RUN_RE = re.compile(r"[\u4e00-\u9fff]{2,}")
ZH_SPLIT_RE = re.compile(
    r"为什么|为何|怎么回事|怎么办|怎么|如何|怎样|什么|请问|请教|一下吗|一下吧|一下|关于|有关"
    r"|哪些|哪个|哪里|以及|或者|还是|但是|不过|因为|所以|如果|可以|能否|是否|有没有|是不是"
    r"|出现|导致|引起|造成|区别|对比|的是|的后|的中|的上|的下"
    r"|[的了呢吗啊呀吧在和与把被对从到后前中里上下时会都就也还太很最更这那个种段处]"
)

EN_STOP_WORDS = {
    "the", "and", "for", "with", "from", "this", "that", "what", "how", "why",
    "please", "about", "into", "your", "have", "does", "when", "where", "which",
    "are", "was", "were", "can", "could", "should", "would", "will", "not", "but",
    "you", "all", "any", "has", "had", "its", "our", "out", "use", "using",
}
ZH_STOP_WORDS = {
    "什么", "怎么", "如何", "为何", "请问", "请教", "一下", "讲讲", "介绍", "具体",
    "没有", "缺少", "补充", "需要", "以及", "或者", "这个", "那个", "告诉", "帮我",
    "能否", "是否", "可以", "老师", "视频", "课程", "同学", "大家", "这里", "那里",
    "觉得", "感觉", "不错", "很好", "非常", "真的", "太好", "支持", "收藏", "三连",
    "感谢", "谢谢", "打卡", "来了", "看看", "学习", "讲解", "干货", "满满", "厉害",
}
GENERIC_ZH_BIGRAMS = {
    "问题", "时间", "地方", "时候", "部分", "内容", "方面", "情况", "过程", "方式",
    "方法", "原因", "影响", "解决", "处理", "使用", "设置", "配置", "操作", "步骤",
    "效果", "场景", "分析", "实现", "代码", "方案", "原理", "机制", "策略", "排查",
}


def load_dataset(filename="feedback-focus-12.json"):
    return json.loads((ROOT / filename).read_text(encoding="utf-8"))


def normalize(text):
    return unicodedata.normalize("NFKC", str(text or "")).lower()


def wire_origin(origin):
    norm = str(origin or "").strip().upper() or "UNKNOWN"
    return "SYNTHETIC_SCRIPT" if norm == "SYNTHETIC" else norm


def can_quote_segment(source_type, origin):
    st = str(source_type or "").strip().upper()
    return wire_origin(origin) in QUOTABLE_ORIGINS.get(st, set())


def default_time_precision(origin):
    wired = wire_origin(origin)
    if wired in IMPORTED_CAPTION_ORIGINS:
        return "IMPORTED_CUE"
    return {
        "ASR": "UTTERANCE",
        "OCR": "KEYFRAME",
        "KEYFRAME": "KEYFRAME",
        "MANUAL": "MANUAL",
        "SYNTHETIC_SCRIPT": "SYNTHETIC",
    }.get(wired, "UNKNOWN")


def format_clock(ms):
    total_seconds = max(0, int(ms) // 1000)
    hours = total_seconds // 3600
    minutes = (total_seconds % 3600) // 60
    seconds = total_seconds % 60
    if hours > 0:
        return f"{hours}:{minutes:02d}:{seconds:02d}"
    return f"{minutes:02d}:{seconds:02d}"


def parse_timecode_ms(text, duration_ms):
    if not text or not str(text).strip() or duration_ms <= 0:
        return None
    for match in TIMECODE_RE.finditer(str(text)):
        if match.group(1) is not None:
            hours = int(match.group(1))
            minutes = int(match.group(2))
            seconds = int(match.group(3))
            if minutes > 59 or seconds > 59:
                continue
            total_seconds = hours * 3600 + minutes * 60 + seconds
        else:
            minutes = int(match.group(4))
            seconds = int(match.group(5))
            if seconds > 59:
                continue
            total_seconds = minutes * 60 + seconds
        ms = total_seconds * 1000
        if 0 <= ms <= duration_ms:
            return ms
    return None


def filter_eligible(rows, creator_id, author_key, text_key):
    result = []
    for row in rows:
        author = int(row.get(author_key) or 0)
        if creator_id > 0 and author == creator_id:
            continue
        status = str(row.get("status", "ACTIVE"))
        if status.upper() != "ACTIVE":
            continue
        text = row.get(text_key)
        if text is None or not str(text).strip():
            continue
        result.append(row)
    return result


def _bucket(row, text_key):
    text = str(row.get(text_key) or "")
    if "报错" in text or "错误" in text or "异常" in text:
        return "错误与排查"
    if "怎么" in text or "如何" in text or "步骤" in text:
        return "方法与步骤"
    if "为什么" in text or "为何" in text or "原因" in text:
        return "原理与原因"
    if "playback_ms" in row:
        return f"time:{int(row.get('playback_ms') or 0) // 60000}"
    return "其他"


def _base_score(row, text_key):
    likes = min(10_000, int(row.get("like_count", row.get("likes", 0)) or 0))
    length = min(500, len(str(row.get(text_key) or "")))
    return likes * 2 + length


def _representative(rows, text_key, budget):
    if not rows or budget <= 0:
        return []
    ordered = sorted(
        rows,
        key=lambda r: (-_base_score(r, text_key), str(r.get("created_at") or ""), str(r.get("id") or "")),
    )
    selected = []
    buckets = set()
    used = 0
    for row in ordered:
        size = len(str(row.get(text_key) or ""))
        bucket = _bucket(row, text_key)
        if (bucket not in buckets or len(selected) < 4) and used + size <= budget:
            buckets.add(bucket)
            selected.append(row)
            used += size
    return selected


def _representative_threads(rows, budget):
    roots = [r for r in rows if r.get("parent_id") is None]
    selected = list(_representative(roots, "body", budget))
    remaining = budget - sum(len(str(r.get("body") or "")) for r in selected)
    if remaining <= 0 or not selected:
        return selected
    selected_ids = {r.get("id") for r in selected}
    replies = [r for r in rows if r.get("parent_id") is not None and r.get("root_id") in selected_ids]
    selected.extend(_representative(replies, "body", remaining))
    return selected


def baseline_select(raw_comments, raw_danmu, creator_id, budget_chars):
    eligible_comments = filter_eligible(raw_comments, creator_id, "author_id", "body")
    eligible_danmu = filter_eligible(raw_danmu, creator_id, "sender_id", "text_content")
    comment_chars = sum(len(str(r.get("body") or "")) for r in eligible_comments)
    danmu_chars = sum(len(str(r.get("text_content") or "")) for r in eligible_danmu)
    raw_chars = comment_chars + danmu_chars
    mode = "DIRECT_READ" if raw_chars <= budget_chars else "REPRESENTATIVE_CLUSTERED"
    comment_budget = budget_chars - min(budget_chars // 2, danmu_chars)
    if mode == "DIRECT_READ":
        selected_comments = list(eligible_comments)
        selected_danmu = list(eligible_danmu)
    else:
        selected_comments = _representative_threads(eligible_comments, comment_budget)
        used_c = sum(len(str(r.get("body") or "")) for r in selected_comments)
        selected_danmu = _representative(eligible_danmu, "text_content", budget_chars - used_c)
    estimated_chars = (
        sum(len(str(r.get("body") or "")) for r in selected_comments)
        + sum(len(str(r.get("text_content") or "")) for r in selected_danmu)
    )
    return {
        "mode": mode,
        "comments": selected_comments,
        "danmu": selected_danmu,
        "eligible_comments": eligible_comments,
        "eligible_danmu": eligible_danmu,
        "estimated_chars": estimated_chars,
        "counts": {
            "raw_comments": len(raw_comments),
            "raw_danmu": len(raw_danmu),
            "eligible_comments": len(eligible_comments),
            "eligible_danmu": len(eligible_danmu),
            "selected_comments": len(selected_comments),
            "selected_danmu": len(selected_danmu),
        },
    }


def _is_ascii_ident(ch):
    return ("a" <= ch <= "z") or ("0" <= ch <= "9") or ch == "_"


def _is_ascii_word(text):
    return all(ord(ch) <= 127 for ch in text)


def _ascii_pattern(term):
    prefix = r"(?<![a-z0-9_])" if _is_ascii_ident(term[0]) else ""
    suffix = r"(?![a-z0-9_])" if _is_ascii_ident(term[-1]) else ""
    return re.compile(prefix + re.escape(term) + suffix)


def extract_query_terms(raw_query):
    normalized = normalize(raw_query).strip()
    ascii_terms = []
    seen_ascii = set()
    for match in ASCII_TOKEN_RE.finditer(normalized):
        token = match.group(0).strip(".-/")
        if len(token) >= 2 and token not in EN_STOP_WORDS:
            if token not in seen_ascii:
                seen_ascii.add(token)
                ascii_terms.append(token)
            if any(sep in token for sep in (".", "_", "-", "/")):
                for part in re.split(r"[._/-]+", token):
                    if len(part) >= 2 and part not in EN_STOP_WORDS and part not in seen_ascii:
                        seen_ascii.add(part)
                        ascii_terms.append(part)

    zh_phrases = []
    seen_phrases = set()
    for match in ZH_RUN_RE.finditer(normalized):
        for seg in ZH_SPLIT_RE.split(match.group(0)):
            if len(seg) >= 2 and seg not in ZH_STOP_WORDS and seg not in seen_phrases:
                seen_phrases.add(seg)
                zh_phrases.append(seg)

    zh_bigrams = []
    seen_bigrams = set()
    for phrase in zh_phrases:
        if len(phrase) >= 3:
            for idx in range(len(phrase) - 1):
                bg = phrase[idx:idx + 2]
                if bg not in ZH_STOP_WORDS and bg not in seen_phrases and bg not in seen_bigrams:
                    seen_bigrams.add(bg)
                    zh_bigrams.append(bg)

    if not ascii_terms and not zh_phrases and normalized:
        for part in normalized.split():
            if _is_ascii_word(part):
                if part not in seen_ascii:
                    seen_ascii.add(part)
                    ascii_terms.append(part)
            elif part not in seen_phrases:
                seen_phrases.add(part)
                zh_phrases.append(part)

    return {
        "normalized": normalized,
        "ascii": [(t, _ascii_pattern(t)) for t in ascii_terms],
        "zh_phrases": zh_phrases,
        "zh_bigrams": zh_bigrams,
    }


def score_text(text, query_terms):
    norm = normalize(text)
    if not norm.strip():
        return 0, []
    matched = []
    seen = set()
    score = 0
    primary_hits = 0
    non_generic_bg = 0
    generic_bg = 0
    has_long_specific_primary = False
    has_medium_zh_primary = False

    nq = query_terms["normalized"]
    if len(nq) >= 2 and " " not in nq and not _is_ascii_word(nq) and nq in norm:
        score += 6

    for raw, pattern in query_terms["ascii"]:
        if pattern.search(norm):
            if raw not in seen:
                seen.add(raw)
                matched.append(raw)
            score += 5
            primary_hits += 1
            if len(raw) >= 8:
                has_long_specific_primary = True

    for phrase in query_terms["zh_phrases"]:
        if phrase in norm:
            if phrase not in seen:
                seen.add(phrase)
                matched.append(phrase)
            score += 6 if len(phrase) >= 3 else 5
            primary_hits += 1
            if len(phrase) >= 4:
                has_long_specific_primary = True
            if len(phrase) >= 3:
                has_medium_zh_primary = True

    for bg in query_terms["zh_bigrams"]:
        if bg in norm:
            if bg not in seen:
                seen.add(bg)
                matched.append(bg)
            if bg in GENERIC_ZH_BIGRAMS:
                score += 1
                generic_bg += 1
            else:
                score += 3
                non_generic_bg += 1

    if primary_hits == 0 and non_generic_bg == 0 and generic_bg < 2:
        return 0, []
    if not matched:
        return 0, []
    total_primary = len(query_terms["ascii"]) + len(query_terms["zh_phrases"])
    if total_primary >= 3 and len(matched) < 2 and not has_long_specific_primary:
        short_text_specific = len(norm) <= 40 and has_medium_zh_primary
        if not short_text_specific:
            return 0, []
    if len(matched) >= 2:
        score += len(matched) * 2
    return score, matched


def _authoritative_segments(raw_segments, duration_ms):
    result = []
    for seg in raw_segments or []:
        st = str(seg.get("source_type") or "").strip().upper()
        origin = str(seg.get("origin") or "")
        if not can_quote_segment(st, origin):
            continue
        text = str(seg.get("text_content") or "").strip()
        if not text:
            continue
        start_ms = int(seg.get("start_ms") or 0)
        end_ms = int(seg.get("end_ms") or 0)
        if start_ms < 0 or end_ms < start_ms or (duration_ms > 0 and start_ms > duration_ms):
            continue
        stored_precision = seg.get("time_precision")
        precision = str(stored_precision).strip() if stored_precision and str(stored_precision).strip() else default_time_precision(origin)
        result.append({
            "id": int(seg.get("id") or 0),
            "start_ms": start_ms,
            "end_ms": end_ms,
            "source_type": st,
            "origin": wire_origin(origin),
            "time_precision": precision,
            "text": text,
        })
    return result


def _build_segment_link(seg, match_mode, distance_ms, confirm_required):
    return {
        "segment_id": seg["id"],
        "start_ms": seg["start_ms"],
        "end_ms": seg["end_ms"],
        "timestamp_label": format_clock(seg["start_ms"]),
        "source_type": seg["source_type"],
        "origin": seg["origin"],
        "time_precision": seg["time_precision"],
        "quote": seg["text"],
        "match_mode": match_mode,
        "distance_ms": distance_ms,
        "confirm_required": confirm_required,
    }


def _link_segments_by_timeline(segments, anchor_ms, duration_ms, query_terms):
    if not segments:
        return []
    window_start = max(0, anchor_ms - TIMELINE_WINDOW_MS)
    window_end = min(duration_ms, anchor_ms + TIMELINE_WINDOW_MS) if duration_ms > 0 else anchor_ms + TIMELINE_WINDOW_MS
    candidates = []
    for seg in segments:
        if seg["start_ms"] <= window_end and seg["end_ms"] >= window_start:
            if seg["start_ms"] <= anchor_ms <= seg["end_ms"]:
                distance = 0
            else:
                distance = min(abs(anchor_ms - seg["start_ms"]), abs(anchor_ms - seg["end_ms"]))
            kw_score, _ = score_text(seg["text"], query_terms)
            candidates.append((distance, -kw_score, seg["start_ms"], seg["id"], seg))
    candidates.sort(key=lambda item: item[:4])
    return [_build_segment_link(c[4], MATCH_TIMELINE_ALIGNED, c[0], False) for c in candidates[:MAX_SEGMENT_LINKS]]


def _link_segments_by_keyword(segments, query_terms, root_body, matched_body):
    if not segments:
        return []
    comment_terms = extract_query_terms(f"{root_body} {matched_body}")
    candidates = []
    for seg in segments:
        q_score, _ = score_text(seg["text"], query_terms)
        c_score, _ = score_text(seg["text"], comment_terms)
        combined = q_score * 2 + min(c_score, 6)
        if q_score > 0 or c_score >= 5:
            candidates.append((-combined, seg["start_ms"], seg["id"], seg))
    candidates.sort(key=lambda item: item[:3])
    return [_build_segment_link(c[3], MATCH_KEYWORD_CANDIDATE, None, True) for c in candidates[:MAX_SEGMENT_LINKS]]


def _watch_fields(watch):
    if not watch:
        return {
            "watch_item_id": None,
            "watch_lane": None,
            "watch_primary_reason": None,
            "watch_draft_source": None,
            "watch_status": None,
        }
    return {
        "watch_item_id": watch.get("id", watch.get("watch_item_id")),
        "watch_lane": watch.get("lane", watch.get("watch_lane")),
        "watch_primary_reason": watch.get("primary_reason", watch.get("watch_primary_reason")),
        "watch_draft_source": watch.get("draft_source", watch.get("watch_draft_source")),
        "watch_status": watch.get("status", watch.get("watch_status")),
    }


def focus_select(case):
    creator_id = int(case["creator_id"])
    duration_ms = int(case["duration_ms"])
    budget_chars = int(case["budget_chars"])
    focus_budget_chars = max(1, budget_chars // 4)
    max_items = int(case.get("max_items", 12))
    focus_query = str(case["focus_query"]).strip()

    raw_comments = list(case.get("comments", []))
    raw_danmu = list(case.get("danmu", []))
    raw_segments = list(case.get("segments", []))
    watch_map = {str(w["comment_id"]): w for w in case.get("watch_items", []) if w.get("comment_id")}

    base = baseline_select(raw_comments, raw_danmu, creator_id, budget_chars)
    eligible_comments = base["eligible_comments"]
    eligible_danmu = base["eligible_danmu"]
    segments = _authoritative_segments(raw_segments, duration_ms)
    query_terms = extract_query_terms(focus_query)

    danmu_hits = []
    for row in eligible_danmu:
        text = str(row.get("text_content") or "").strip()
        playback_ms = int(row.get("playback_ms") or 0)
        if not text or playback_ms < 0 or (duration_ms > 0 and playback_ms > duration_ms):
            continue
        sc, terms = score_text(text, query_terms)
        if sc > 0:
            danmu_hits.append({
                "id": row.get("id"),
                "id_key": str(row.get("id")),
                "text": text,
                "playback_ms": playback_ms,
                "score": sc,
                "matched_terms": terms,
            })
    danmu_hits.sort(key=lambda d: (-d["score"], -len(d["matched_terms"]), d["playback_ms"], d["id_key"]))

    hit_danmu_chars = sum(len(d["text"]) for d in danmu_hits)
    reserved_danmu_budget = min(max(1, focus_budget_chars // 4), hit_danmu_chars)
    comment_focus_budget = max(1, focus_budget_chars - reserved_danmu_budget)

    by_id = {}
    replies_by_root = {}
    hits = []
    for row in eligible_comments:
        cid = str(row.get("id") or "")
        if not cid:
            continue
        parent_id = None if row.get("parent_id") in (None, "") else str(row.get("parent_id"))
        raw_root = row.get("root_id")
        root_id = str(raw_root) if raw_root not in (None, "") else (parent_id or cid)
        body = str(row.get("body") or "").strip()
        likes = int(row.get("like_count") or 0)
        created_at = str(row.get("created_at") or "")
        sc, terms = score_text(body, query_terms)
        tc = parse_timecode_ms(body, duration_ms)
        item = {
            "id": cid,
            "parent_id": parent_id,
            "root_id": root_id,
            "body": body,
            "like_count": likes,
            "created_at": created_at,
            "score": sc,
            "matched_terms": terms,
            "timecode_ms": tc,
        }
        by_id[cid] = item
        if parent_id is not None and cid != root_id:
            replies_by_root.setdefault(root_id, []).append(item)
        if sc > 0:
            hits.append(item)

    hits_by_root = {}
    for hit in hits:
        eff_root = hit["root_id"] if hit["root_id"] in by_id else hit["id"]
        hits_by_root.setdefault(eff_root, []).append(hit)

    candidates = []
    for root_id, thread_hits in hits_by_root.items():
        root = by_id.get(root_id, thread_hits[0])
        root_id = root["id"]
        best_hit = sorted(
            thread_hits,
            key=lambda c: (-c["score"], 0 if c["id"] == root_id else 1, -c["like_count"], c["created_at"], c["id"]),
        )[0]
        root_matched = root["score"] > 0
        reply_matched = any(h["id"] != root_id for h in thread_hits)
        if root_matched and reply_matched:
            recall_reason = "ROOT_AND_REPLY_KEYWORD_MATCH"
        elif root_matched:
            recall_reason = "ROOT_KEYWORD_MATCH"
        else:
            recall_reason = "REPLY_KEYWORD_MATCH_WITH_ROOT_CONTEXT"

        union_terms = list(dict.fromkeys(best_hit["matched_terms"] + [t for h in thread_hits for t in h["matched_terms"]]))
        seen_rids = {root_id}
        unique_replies = []
        for rep in replies_by_root.get(root_id, []):
            if rep["id"] not in seen_rids:
                seen_rids.add(rep["id"])
                unique_replies.append(rep)
        unique_replies.sort(
            key=lambda r: (-r["score"], 0 if r["timecode_ms"] is not None else 1, -r["like_count"], r["created_at"], r["id"])
        )
        thread_score = best_hit["score"] + max(0, len(thread_hits) - 1)
        candidates.append({
            "root_comment_id": root_id,
            "root_body": root["body"],
            "root_like_count": root["like_count"],
            "matched_comment": best_hit,
            "matched_terms": union_terms,
            "recall_reason": recall_reason,
            "thread_score": thread_score,
            "replies": unique_replies,
        })

    candidates.sort(
        key=lambda c: (-c["thread_score"], -len(c["matched_terms"]), -c["root_like_count"], c["root_comment_id"])
    )

    focused_threads = []
    unanchored_comments = []
    seen_roots = set()
    used_comment_chars = 0

    for cand in candidates:
        if len(focused_threads) + len(unanchored_comments) >= max_items:
            break
        rid = cand["root_comment_id"]
        if rid in seen_roots:
            continue
        seen_roots.add(rid)
        remaining = comment_focus_budget - used_comment_chars
        root_len = len(cand["root_body"])
        if root_len > remaining:
            continue
        matched_is_reply = cand["matched_comment"]["id"] != rid
        fitted = []
        used_here = root_len
        if matched_is_reply:
            mlen = len(cand["matched_comment"]["body"])
            if used_here + mlen > remaining:
                continue
            fitted.append(cand["matched_comment"])
            used_here += mlen
        for rep in cand["replies"]:
            if len(fitted) >= MAX_REPLIES_PER_THREAD:
                break
            if matched_is_reply and rep["id"] == cand["matched_comment"]["id"]:
                continue
            if used_here + len(rep["body"]) <= remaining:
                fitted.append(rep)
                used_here += len(rep["body"])
        used_comment_chars += used_here

        anchor_ms = cand["matched_comment"]["timecode_ms"]
        if anchor_ms is None:
            anchor_ms = parse_timecode_ms(cand["root_body"], duration_ms)
        if anchor_ms is None:
            for rep in fitted:
                if rep["timecode_ms"] is not None:
                    anchor_ms = rep["timecode_ms"]
                    break
        anchor_source = "COMMENT_TIMECODE" if anchor_ms is not None else "NONE"
        if anchor_ms is not None:
            seg_links = _link_segments_by_timeline(segments, anchor_ms, duration_ms, query_terms)
        else:
            seg_links = _link_segments_by_keyword(segments, query_terms, cand["root_body"], cand["matched_comment"]["body"])

        watch = watch_map.get(cand["matched_comment"]["id"]) or watch_map.get(rid)
        reply_views = []
        for rep in fitted:
            rview = {
                "comment_id": rep["id"],
                "parent_id": rep["parent_id"],
                "root_id": rep["root_id"],
                "body": rep["body"],
                "like_count": rep["like_count"],
                "matched_terms": rep["matched_terms"],
                "time_anchor_ms": rep["timecode_ms"],
                "timestamp_label": format_clock(rep["timecode_ms"]) if rep["timecode_ms"] is not None else None,
            }
            rview.update(_watch_fields(watch_map.get(rep["id"])))
            reply_views.append(rview)

        view = {
            "root_comment_id": rid,
            "matched_comment_id": cand["matched_comment"]["id"],
            "root_body": cand["root_body"],
            "like_count": cand["root_like_count"],
            "matched_terms": cand["matched_terms"],
            "recall_reason": cand["recall_reason"],
            "time_anchor_ms": anchor_ms,
            "timestamp_label": format_clock(anchor_ms) if anchor_ms is not None else None,
            "anchor_source": anchor_source,
        }
        view.update(_watch_fields(watch))
        view["replies"] = reply_views
        view["segment_links"] = seg_links
        if anchor_ms is not None:
            focused_threads.append(view)
        else:
            view["match_mode"] = MATCH_KEYWORD_CANDIDATE
            unanchored_comments.append(view)

    remaining_danmu_budget = max(0, focus_budget_chars - used_comment_chars)
    focused_danmu = []
    seen_danmu_ids = set()
    used_danmu_chars = 0
    for hit in danmu_hits:
        if len(focused_danmu) >= max_items:
            break
        if hit["id_key"] in seen_danmu_ids:
            continue
        seen_danmu_ids.add(hit["id_key"])
        tlen = len(hit["text"])
        if used_danmu_chars + tlen > remaining_danmu_budget:
            continue
        used_danmu_chars += tlen
        focused_danmu.append({
            "danmu_id": hit["id"],
            "text_content": hit["text"],
            "playback_ms": hit["playback_ms"],
            "timestamp_label": format_clock(hit["playback_ms"]),
            "matched_terms": hit["matched_terms"],
            "recall_reason": "DANMU_KEYWORD_MATCH",
            "anchor_source": "DANMU_PLAYBACK_MS",
            "segment_links": _link_segments_by_timeline(segments, hit["playback_ms"], duration_ms, query_terms),
        })

    all_thread_entries = focused_threads + unanchored_comments
    emitted_comment_ids = []
    for t in all_thread_entries:
        emitted_comment_ids.append(t["root_comment_id"])
        for rep in t["replies"]:
            emitted_comment_ids.append(rep["comment_id"])
    emitted_danmu_ids = [str(d["danmu_id"]) for d in focused_danmu]
    total_entries = len(emitted_comment_ids) + len(emitted_danmu_ids)
    unique_comment_ids = set(emitted_comment_ids)
    unique_danmu_ids = set(emitted_danmu_ids)
    unique_entries = len(unique_comment_ids) + len(unique_danmu_ids)
    duplicate_ratio = 0.0 if total_entries == 0 else (total_entries - unique_entries) / total_entries

    # 同一总字数预算下：用剩余预算（>= 75%）补选非重复通用代表反馈，验证总字符不超支
    used_focus_chars = used_comment_chars + used_danmu_chars
    remaining_total_budget = max(0, budget_chars - used_focus_chars)
    residual_comments = [r for r in eligible_comments if str(r.get("id")) not in unique_comment_ids]
    residual_danmu = [r for r in eligible_danmu if str(r.get("id")) not in unique_danmu_ids]
    general_fill = baseline_select(residual_comments, residual_danmu, creator_id, remaining_total_budget) if remaining_total_budget > 0 else {
        "comments": [], "danmu": [], "estimated_chars": 0
    }
    combined_chars = used_focus_chars + general_fill["estimated_chars"]

    return {
        "video_id": case["video_id"],
        "source_version": case["source_version"],
        "feedback_revision": case["feedback_revision"],
        "snapshot_id": case.get("snapshot_id"),
        "focus_query": focus_query,
        "budget_chars": budget_chars,
        "focus_budget_chars": focus_budget_chars,
        "audience_disclaimer": AUDIENCE_DISCLAIMER,
        "counts": {
            "raw_comments": base["counts"]["raw_comments"],
            "raw_danmu": base["counts"]["raw_danmu"],
            "eligible_comments": base["counts"]["eligible_comments"],
            "eligible_danmu": base["counts"]["eligible_danmu"],
            "selected_comments": base["counts"]["selected_comments"],
            "selected_danmu": base["counts"]["selected_danmu"],
            "focused_comments": len(unique_comment_ids),
            "focused_danmu": len(unique_danmu_ids),
            "missing_timestamp_comments": len(unanchored_comments),
            "duplicate_ratio": duplicate_ratio,
        },
        "focused_threads": focused_threads,
        "focused_danmu": focused_danmu,
        "unanchored_comments": unanchored_comments,
        "_meta": {
            "baseline_mode": base["mode"],
            "baseline_chars": base["estimated_chars"],
            "baseline_comment_ids": [str(c["id"]) for c in base["comments"]],
            "focused_chars": used_focus_chars,
            "combined_chars": combined_chars,
            "all_focused_comment_ids": sorted(unique_comment_ids),
        },
    }


def evaluate_dataset(dataset=None):
    started = perf_counter()
    if dataset is None:
        dataset = load_dataset()
    cases = dataset["cases"]

    total_expected_comments = 0
    baseline_recalled_comments = 0
    focused_recalled_comments = 0
    total_required_roots = 0
    complete_roots = 0
    total_expected_danmu = 0
    recalled_danmu = 0

    max_duplicate_ratio = 0.0
    conservation_passes = 0
    unanchored_passes = 0
    watch_meta_passes = 0
    author_leaks = 0
    forbidden_comment_leaks = 0
    forbidden_segment_leaks = 0
    budget_overflows = 0
    over_budget_cases = 0
    failures = []
    per_case = []

    for case in cases:
        cid = case["id"]
        creator_id = int(case["creator_id"])
        res = focus_select(case)
        counts = res["counts"]
        meta = res["_meta"]

        if meta["baseline_mode"] == "REPRESENTATIVE_CLUSTERED":
            over_budget_cases += 1

        baseline_ids = set(meta["baseline_comment_ids"])
        focused_ids = set(meta["all_focused_comment_ids"])
        all_threads = res["focused_threads"] + res["unanchored_comments"]
        emitted_root_ids = {t["root_comment_id"] for t in all_threads}
        unanchored_root_ids = {t["root_comment_id"] for t in res["unanchored_comments"]}
        anchored_root_ids = {t["root_comment_id"] for t in res["focused_threads"]}
        focused_danmu_ids = {d["danmu_id"] for d in res["focused_danmu"]}

        expected_comments = set(case["expected_comment_ids"])
        required_roots = set(case["required_root_ids"])
        expected_unanchored = set(case.get("expected_unanchored_root_ids", []))
        expected_danmu = set(case.get("expected_danmu_ids", []))
        forbidden_comments = set(case.get("forbidden_comment_ids", []))
        forbidden_segments = set(case.get("forbidden_segment_ids", []))

        b_hits = len(expected_comments & baseline_ids)
        f_hits = len(expected_comments & focused_ids)
        r_hits = len(required_roots & emitted_root_ids)
        d_hits = len(expected_danmu & focused_danmu_ids)

        total_expected_comments += len(expected_comments)
        baseline_recalled_comments += b_hits
        focused_recalled_comments += f_hits
        total_required_roots += len(required_roots)
        complete_roots += r_hits
        total_expected_danmu += len(expected_danmu)
        recalled_danmu += d_hits

        max_duplicate_ratio = max(max_duplicate_ratio, counts["duplicate_ratio"])

        # 三层计数 + 缺时间计数守恒
        conserved = (
            counts["raw_comments"] >= counts["eligible_comments"] >= counts["selected_comments"] >= 0
            and counts["raw_danmu"] >= counts["eligible_danmu"] >= counts["selected_danmu"] >= 0
            and counts["eligible_comments"] >= counts["focused_comments"] >= len(all_threads) >= 0
            and counts["eligible_danmu"] >= counts["focused_danmu"] == len(res["focused_danmu"]) >= 0
            and counts["missing_timestamp_comments"] == len(res["unanchored_comments"])
            and anchored_root_ids.isdisjoint(unanchored_root_ids)
            and counts["duplicate_ratio"] == 0.0
        )
        if conserved:
            conservation_passes += 1

        # 缺时间码准确分流与候选模式
        unanchored_ok = (
            unanchored_root_ids == expected_unanchored
            and all(
                t["time_anchor_ms"] is None
                and t["anchor_source"] == "NONE"
                and t.get("match_mode") == MATCH_KEYWORD_CANDIDATE
                and all(link["match_mode"] == MATCH_KEYWORD_CANDIDATE for link in t["segment_links"])
                for t in res["unanchored_comments"]
            )
            and all(
                t["time_anchor_ms"] is not None
                and all(link["match_mode"] == MATCH_TIMELINE_ALIGNED for link in t["segment_links"])
                for t in res["focused_threads"]
            )
        )
        if unanchored_ok:
            unanchored_passes += 1

        # 值守元数据透传校验
        watch_by_cid = {w["comment_id"]: w for w in case.get("watch_items", [])}
        watch_ok = True
        for t in all_threads:
            expected_w = watch_by_cid.get(t["matched_comment_id"]) or watch_by_cid.get(t["root_comment_id"])
            if expected_w:
                if (
                    t["watch_item_id"] != expected_w["id"]
                    or t["watch_lane"] != expected_w["lane"]
                    or t["watch_primary_reason"] != expected_w["primary_reason"]
                    or t["watch_draft_source"] != expected_w["draft_source"]
                    or t["watch_status"] != expected_w["status"]
                ):
                    watch_ok = False
        if watch_ok:
            watch_meta_passes += 1

        # 作者排除检查
        author_comment_ids = {c["id"] for c in case["comments"] if int(c["author_id"]) == creator_id}
        author_danmu_ids = {d["id"] for d in case["danmu"] if int(d["sender_id"]) == creator_id}
        case_author_leaks = len(author_comment_ids & focused_ids) + len(author_danmu_ids & focused_danmu_ids)
        author_leaks += case_author_leaks

        # 禁用评论与非权威片段检查
        case_forbidden_comments = len(forbidden_comments & focused_ids)
        forbidden_comment_leaks += case_forbidden_comments

        emitted_seg_ids = {
            link["segment_id"]
            for entry in all_threads + res["focused_danmu"]
            for link in entry["segment_links"]
        }
        case_forbidden_segs = len(forbidden_segments & emitted_seg_ids)
        forbidden_segment_leaks += case_forbidden_segs

        # 严格预算检查
        case_overflow = (
            meta["baseline_chars"] > case["budget_chars"]
            or meta["focused_chars"] > res["focus_budget_chars"]
            or meta["combined_chars"] > case["budget_chars"]
        )
        if case_overflow:
            budget_overflows += 1

        case_ok = (
            f_hits == len(expected_comments)
            and r_hits == len(required_roots)
            and d_hits == len(expected_danmu)
            and conserved
            and unanchored_ok
            and watch_ok
            and case_author_leaks == 0
            and case_forbidden_comments == 0
            and case_forbidden_segs == 0
            and not case_overflow
        )
        if not case_ok:
            failures.append(cid)

        per_case.append({
            "id": cid,
            "scenario": case["scenario"],
            "budget_chars": case["budget_chars"],
            "focus_budget_chars": res["focus_budget_chars"],
            "baseline_mode": meta["baseline_mode"],
            "baseline_chars": meta["baseline_chars"],
            "focused_chars": meta["focused_chars"],
            "combined_chars": meta["combined_chars"],
            "baseline_recall": round(b_hits / len(expected_comments), 4) if expected_comments else 1.0,
            "focused_recall": round(f_hits / len(expected_comments), 4) if expected_comments else 1.0,
            "root_completeness": round(r_hits / len(required_roots), 4) if required_roots else 1.0,
            "duplicate_ratio": counts["duplicate_ratio"],
            "counts": counts,
            "ok": case_ok,
        })

    baseline_recall = baseline_recalled_comments / total_expected_comments if total_expected_comments else 0.0
    focused_recall = focused_recalled_comments / total_expected_comments if total_expected_comments else 0.0
    root_rate = complete_roots / total_required_roots if total_required_roots else 0.0
    danmu_recall = recalled_danmu / total_expected_danmu if total_expected_danmu else 1.0

    return {
        "version": dataset.get("version", "feedback-focus-12-v1"),
        "total_cases": len(cases),
        "over_budget_cases": over_budget_cases,
        "expected_comments_total": total_expected_comments,
        "baseline_recalled_comments": baseline_recalled_comments,
        "focused_recalled_comments": focused_recalled_comments,
        "baseline_recall": round(baseline_recall, 4),
        "focused_recall": round(focused_recall, 4),
        "recall_gain": round(focused_recall - baseline_recall, 4),
        "root_completeness_rate": round(root_rate, 4),
        "danmu_recall": round(danmu_recall, 4),
        "duplicate_ratio": max_duplicate_ratio,
        "count_conservation_pass_rate": round(conservation_passes / len(cases), 4) if cases else 0.0,
        "unanchored_split_pass_rate": round(unanchored_passes / len(cases), 4) if cases else 0.0,
        "watch_metadata_pass_rate": round(watch_meta_passes / len(cases), 4) if cases else 0.0,
        "author_leak_count": author_leaks,
        "forbidden_comment_leak_count": forbidden_comment_leaks,
        "forbidden_segment_leak_count": forbidden_segment_leaks,
        "budget_overflow_count": budget_overflows,
        "failures": failures,
        "offline_elapsed_ms": round((perf_counter() - started) * 1000, 3),
        "cases": per_case,
    }


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--summary", action="store_true", help="仅输出汇总指标（省略逐例明细）")
    args = parser.parse_args()
    report = evaluate_dataset()
    output = {k: v for k, v in report.items() if k != "cases"} if args.summary else report
    print(json.dumps(output, ensure_ascii=False, indent=None if args.summary else 2))
    failed = (
        bool(report["failures"])
        or report["total_cases"] != 12
        or report["focused_recall"] < 0.95
        or report["root_completeness_rate"] < 1.0
        or report["duplicate_ratio"] > 0.0
        or report["count_conservation_pass_rate"] < 1.0
        or report["author_leak_count"] > 0
        or report["forbidden_segment_leak_count"] > 0
        or report["budget_overflow_count"] > 0
    )
    return 1 if failed else 0


if __name__ == "__main__":
    raise SystemExit(main())
