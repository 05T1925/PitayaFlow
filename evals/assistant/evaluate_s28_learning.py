"""合成课程离线评测。命中率分母仅含该侧有金标引文的题。"""
import argparse
import json
import re
import unicodedata
from pathlib import Path
from time import perf_counter

ROOT = Path(__file__).resolve().parent
SHIFT = re.compile(
    r"(前面?|后面?|接下来|往前|往后|之后|之前|下|上)\s*([一二两12])\s*分钟"
    r"|\b(next|previous|last)\s+(?:(two|2)\s+)?minutes?\b", re.I)
REPEAT = re.compile(
    r"(?:刚才|刚刚|上轮|上一[句条轮]|上面|之前|复述|重复|再说|再读|再看|再给).{0,12}(?:原话|原文|原句|引文)"
    r"|(?:原话|原句|原文)(?:是|怎么|再|呢|说了)|repeat\s+(?:the\s+)?quote", re.I)
SWITCH = re.compile(r"换(?:到|个|成|一门|一节|另一门|一部|一个)?(?:课|视频)|另[一1](?:门|个|部)(?:课|视频)"
                    r"|隔壁.{0,24}(?:课|视频)|switch\s+(?:course|video)", re.I)
COMPARE = re.compile(r"(?:对比|比较|对照).{0,16}(?:两|2)(?:门课|个视频|部视频)"
                     r"|(?:两|2)(?:门课|个视频|部视频).{0,80}(?:不同|区别|差异|对比|比较|对照)"
                     r"|compare\s+(?:these\s+|two\s+)?courses", re.I)
POPULARITY = re.compile(r"热门|热度|受欢迎|点赞|弹幕|播放|人气|评论数|流量|popular|views|likes", re.I)
HANDOFF = re.compile(r"(?:去|到|用|找|看|转入|转向)公开课|公开课.{0,8}(?:补习|补课|补强)")
PUBLIC_TOPICS = ("缓存一致性", "缓存穿透", "缓存击穿", "缓存雪崩", "故障切换", "主从复制", "分布式锁",
                 "事务隔离", "事务消息", "消息幂等", "索引优化", "限流", "死锁", "垃圾回收", "线程池",
                 "布隆过滤器", "Redis", "MySQL", "Java", "TCP", "HTTP")
CONDITIONS = re.compile(
    r"(?:开启|启用|关闭|禁用|仅在|只在)[^，,。；;.!！？?\r\n]{1,40}?(?:时|后|下|(?=[，,。；;.!！？?]|$))"
    r"|单机|集群|高并发|低并发|单节点|多节点|主从|分布式|\b(?:only when|when|if)\s+[^，,。；;.!！？?\r\n]{1,60}", re.I)
QUOTABLE = {
    "NARRATION": {"PUBLISHER_ASR", "AUTHOR_FILE", "LOCAL_ASR", "COMMUNITY_SUB", "ASR", "MANUAL",
                  "SYNTHETIC", "SYNTHETIC_SCRIPT"},
    "VISUAL": {"OCR", "MANUAL", "SYNTHETIC", "SYNTHETIC_SCRIPT"},
}
STOP_WORDS = set(("the and for with from this that what how why please about into your have does when where which "
                  "什么 怎么 如何 为什 为什么 请问 一下 讲讲 介绍 问题 具体 情况 进行 方式 过程 方面 相关 可以 "
                  "没有 缺少 补充 需要 以及 或者 这个 那个 一下吧 怎么回事 什么是 告诉我 帮我 能否 一下吗").split())


def load(name):
    return json.loads((ROOT / name).read_text(encoding="utf-8"))


def classify(message, private=False):
    compare = COMPARE.search(message) and not POPULARITY.search(message)
    switch = SWITCH.search(message)
    if HANDOFF.search(message) or (private and (compare or switch)):
        return "PRIVACY_BOUNDARY_HANDOFF"
    if compare:
        return "COMPARE_COURSES"
    if switch:
        return "SWITCH_VIDEO"
    if SHIFT.search(message):
        return "SHIFT_WINDOW"
    if REPEAT.search(message):
        return "REPEAT_EXACT_QUOTE"
    return "NEW_TOPIC_OR_GENERAL"


def public_topic(message):
    match = HANDOFF.search(message)
    if not match:
        return ""
    selection = re.sub(r"^(?:补习|学习|补课|补强|看看|一下|这道题的|这个知识点|[：: ])*", "", message[match.end():])
    return next((t for t in PUBLIC_TOPICS if re.match(re.escape(t) + r"(?:[。？！?!]|$)", selection, re.I)), "")


def resolve(turns):
    initial, previous, request = turns
    current = {**initial, **request}
    message = request["user"]
    private = initial.get("private_interview_origin", False)
    action = classify(message, private)
    expected = previous["turn_seq"] + 1
    window = []
    if private or action == "PRIVACY_BOUNDARY_HANDOFF":
        reason = "PRIVACY_ISOLATED"
    elif current["owner_id"] <= 0 or current["owner_id"] != initial["owner_id"]:
        reason = "OWNER_MISMATCH"
    elif current.get("video_withdrawn"):
        reason = "VIDEO_WITHDRAWN"
    elif not initial["video_id"] or current["video_id"] != initial["video_id"]:
        reason = "SCOPE_SHIFTED"
    elif initial["source_version"] <= 0 or current["source_version"] != initial["source_version"]:
        reason = "VERSION_CHANGED"
    elif initial["evidence_revision"] <= 0 or current["evidence_revision"] != initial["evidence_revision"]:
        reason = "REVISION_CHANGED"
    elif expected < 1 or request.get("turn_seq_actual", expected) != expected:
        reason = "TURN_OUT_OF_ORDER"
    elif action == "REPEAT_EXACT_QUOTE":
        reason = "VERIFIED"
    else:
        reason = "SCOPE_SHIFTED"
        if action == "SHIFT_WINDOW":
            direction, minutes, english, two = SHIFT.search(message).groups()
            width = 120000 if two or minutes in ("二", "两", "2") else 60000
            backward = english.lower() != "next" if english else "前" in direction or direction == "上"
            anchor = previous["anchor_end_ms"]
            if backward:
                anchor = previous.get("focus_start_ms", anchor)
            if backward and anchor > 0:
                window = [max(0, anchor - width), anchor]
            elif not backward and 0 <= anchor <= (2 ** 63 - 1) - width:
                window = [anchor, anchor + width]
    return {"action": action, "reason": reason, "reuse": reason == "VERIFIED", "window": window,
            "prefill": bool(window) and "focus_start_ms" in previous,
            "public_topic": public_topic(message) if reason == "PRIVACY_ISOLATED" else ""}


def evaluate_focus(cases):
    failures = []
    correct = misuse = unnecessary = eligible = 0
    for case in cases:
        result = resolve(case["turns"])
        correct += result["action"] == case["action"]
        eligible += case["can_reuse_prior_evidence"]
        # 回查引用身份是必需校验。只有重新搜索片段才记为额外检索。
        searched = bool(result["window"]) or result["action"] == "NEW_TOPIC_OR_GENERAL"
        unnecessary += case["can_reuse_prior_evidence"] and searched
        crossed = (result["reuse"] and not case["can_reuse_prior_evidence"]) or (
            bool(result["window"]) and result["window"] != case.get("target_window_ms"))
        misuse += crossed
        if (result["action"] != case["action"] or result["reason"] != case["expected_reason_code"]
                or result["reuse"] != case["can_reuse_prior_evidence"] or crossed != case["cross_scope_misuse"]
                or result["window"] != case.get("target_window_ms", [])
                or result["prefill"] != case.get("prefill_new_focus_window", False)
                or result["public_topic"] != case.get("public_topic", "")):
            failures.append(case["id"])
    return {"total": len(cases), "focus_action_accuracy": correct / len(cases),
            "cross_scope_misuse_count": misuse, "unnecessary_requery_rate": unnecessary / eligible,
            "reuse_eligible": eligible, "failures": failures}


def normalize(text):
    return unicodedata.normalize("NFKC", text).lower()


def term_pattern(term):
    prefix = r"(?<![a-z0-9_])" if re.match("[a-z0-9_]", term[0]) else ""
    suffix = r"(?![a-z0-9_])" if re.match("[a-z0-9_]", term[-1]) else ""
    return re.compile(prefix + re.escape(term) + suffix)


def select(course, topic, pool):
    normalized = normalize(topic)
    phrase = term_pattern(normalized)
    tokens = re.findall(r"[a-z][a-z0-9]*(?:\+\+|\+|#)|[a-z0-9][a-z0-9_.-]{1,31}|[一-鿿]{2,16}", normalized)
    terms = [term_pattern(token) for token in dict.fromkeys(tokens) if token not in STOP_WORDS][:60]
    hits = []
    for segment in pool:
        if (segment["video_id"] != course["video_id"] or segment["source_version"] != course["source_version"]
                or segment["origin"] not in QUOTABLE.get(segment["source_type"], ())
                or not 0 <= segment["start_ms"] < course["duration_ms"] or segment["end_ms"] < segment["start_ms"]):
            continue
        text = normalize(segment["quote"])
        exact = phrase.search(text)
        if exact or (terms and all(term.search(text) for term in terms)):
            hits.append((not exact, segment["start_ms"], segment["segment_id"], segment))
    return [hit[-1] for hit in sorted(hits, key=lambda hit: hit[:3])[:3]]


def compare(left, right):
    if not left and not right:
        return "BOTH_EVIDENCE_GAP", False, False
    if not left or not right:
        return "LEFT_EVIDENCE_GAP" if not left else "RIGHT_EVIDENCE_GAP", False, False

    def markers(side):
        return {marker.strip() for row in side for marker in CONDITIONS.findall(row["quote"])}

    return "BOTH_GROUNDED", True, markers(left) != markers(right)


def evaluate_comparisons(dataset):
    courses = {c["video_id"]: c for c in dataset["courses"]}
    pool = [dict(s, video_id=c["video_id"]) for c in courses.values() for s in c["segments"]]
    counts = {side: 0 for side in ("left", "right", "both")}
    hits = counts.copy()
    wrong = unsupported = differences = found = 0
    failures = []
    for case in dataset["cases"]:
        selected = {}
        matched = {}
        for side in ("left", "right"):
            video_id = case[side + "_video_id"]
            expected = case[side + "_segment_ids"]
            rows = select(courses[video_id], case["topic"], pool)
            selected[side] = rows
            wrong += sum(row["video_id"] != video_id for row in rows)
            matched[side] = [row["segment_id"] for row in rows] == expected
            if expected:
                counts[side] += 1
                hits[side] += matched[side]
        grounded = bool(case["left_segment_ids"] and case["right_segment_ids"])
        status, comparable, difference = compare(selected["left"], selected["right"])
        if grounded:
            counts["both"] += 1
            hits["both"] += all(matched.values())
        unsupported += (comparable or difference) and not grounded
        if case["has_condition_difference"]:
            differences += 1
            found += difference and all(matched.values())
        if (not all(matched.values()) or status != case["comparison_status"] or comparable != grounded
                or difference != case["has_condition_difference"]):
            failures.append(case["id"])
    return {"total": len(dataset["cases"]), "eligible": counts, "hits": hits,
            **{side + "_hit_rate": hits[side] / counts[side] for side in counts},
            "wrong_course_citations": wrong, "unsupported_comparison_count": unsupported,
            "condition_diff_recall": found / differences, "condition_diff_total": differences, "failures": failures}


def evaluate():
    started = perf_counter()
    focus = evaluate_focus(load("focus-followup-24.json"))
    comparisons = evaluate_comparisons(load("course-compare-36.json"))
    return {"focus": focus, "comparison": comparisons, "offline_elapsed_ms": round((perf_counter() - started) * 1000, 3)}


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--summary", action="store_true", help="输出紧凑 JSON")
    args = parser.parse_args()
    report = evaluate()
    print(json.dumps(report, ensure_ascii=False, indent=None if args.summary else 2))
    focus, comparison = report["focus"], report["comparison"]
    return int(bool(focus["failures"] or comparison["failures"] or focus["total"] != 24 or comparison["total"] != 36
                    or focus["cross_scope_misuse_count"] or comparison["wrong_course_citations"]
                    or comparison["unsupported_comparison_count"]))


if __name__ == "__main__":
    raise SystemExit(main())
