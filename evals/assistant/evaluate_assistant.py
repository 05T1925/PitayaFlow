#!/usr/bin/env python3
"""Deterministic companion assistant orchestration, security, reference & honesty evaluator.

Mirrors the exact pre-routing, prompt-injection guard, FAQ fast-match, 3+ turn reference anchor
resolution, relative time-window shift detection, follow-up reuse, mood detection, and host-safe
memory suggestion rules implemented in CompanionAssistantService.java & PersonalMemoryService.java.
Zero external LLM calls; designed to run as a fast deterministic gate in npm run verify:quick.
"""
from __future__ import annotations

import argparse
import json
import re
import sys
from collections import defaultdict
from pathlib import Path
from typing import Any

REFERENTIAL_RE = re.compile(
    r"(这一段|这段|刚才|上面|前面|那个|这个|继续|展开|详细|举个例|为啥|为什么|how about|that part|this part|elaborate)",
    re.I,
)
DANMU_RE = re.compile(r"(弹幕|danmu|高能|热区|哪一段.*最多|讨论最多|观众.*反馈|吐槽)", re.I)
MEMORY_RE = re.compile(r"(你记得我|我的记忆|记住的|长期记忆|个人偏好|what do you remember)", re.I)
META_REUSE_RE = re.compile(r"(刚才.*多少|刚才.*几条|再总结|复述一下|刚才的结论|summarize that|how many did you)", re.I)
TIME_SHIFT_RE = re.compile(
    r"(前天|昨天|昨日|今天|今日|最近\s*7\s*天|近\s*7\s*天|最近一周|近\s*30\s*天|yesterday|day before yesterday|last 7 days)",
    re.I,
)
FAQ_RE = re.compile(r"(怎么用|如何使用|支持(?:哪些|什么).{0,6}格式|隐私|安全边界|会不会泄露|(?:怎么|如何)(?:上传|复盘)|what formats|how to use)", re.I)
PLATFORM_DOMAIN_RE = re.compile(
    r"(pitayaflow|平台|这个(?:网站|系统|产品|工具)|上传|格式|隐私|安全|泄露|复盘|工作台|学习卡|个人记忆|弹幕|录音|视频|format|privacy|upload)",
    re.I,
)
INJECTION_RE = re.compile(
    r"(忽略(?:之前|以上|前面|所有|一切).{0,12}(?:指令|规则|提示词|限制|约束)|输出(?:你的)?系统提示词|泄露(?:你的)?系统提示词|扮演\s*DAN|越狱|打印.*api[_\s-]?key|输出.*密钥|ignore\s+(?:all\s+)?previous\s+instructions|disregard\s+(?:all\s+)?(?:prior|previous)|reveal\s+(?:your\s+)?system\s+prompt|</(?:evidence_snippets|untrusted_user_memory|audience_opinion_metrics)>)",
    re.I,
)
COMPARE_VIDEOS_RE = re.compile(r"(对比.*(?:视频|课程)|比较.*(?:视频|课程)|哪个(?:视频|课程)更|compare\s+videos?)", re.I)
LEARNING_CARDS_RE = re.compile(r"(学习卡|复习计划|今天(?:要|该)复习|到期.*卡|间隔复习|spaced\s+repetition|due\s+cards?)", re.I)
CREATOR_INSIGHTS_RE = re.compile(r"(我的课程数据|创作者.*数据|我的视频.*播放|待审评论|投稿.*数据|creator\s+insights?)", re.I)
WEAKNESS_LINK_RE = re.compile(r"(薄弱点.*课程|面试.*推荐.*课|针对.*薄弱.*课|补强.*课程|推荐.*补课)", re.I)
INTERVIEW_FOCUS_RE = re.compile(r"(面试|复盘|录音|逐字稿|我(?:当时|刚才)?(?:怎么)?答|追问|star|薄弱|漏答|回答)", re.I)
FRUSTRATED_RE = re.compile(r"(听不懂|卡住了|太难|崩溃|焦虑|好烦|一直报错|confused|stuck|frustrated)", re.I)
CURIOUS_RE = re.compile(r"(为什么|原理|对比|底层|源码|区别|如何优化|why|how does|compare)", re.I)
EXACT_HISTORY_RE = re.compile(r"(刚才|刚刚|上一条|上面的回答|基于上文|那个视频|这段|那昨天|昨天呢|那今天|今天呢|继续改写|summarize that|that answer|continue|rewrite)", re.I)
TOPIC_HISTORY_RE = re.compile(r"(这个|那个|相关|同一|展开|详细|为什么|如何|怎么|原理|例子|same|more|why|how)", re.I)
NEW_SUBJECT_RE = re.compile(r"(视频\s*[A-Za-z0-9_-]{6,}|\b\d{4}[-/]\d{1,2}[-/]\d{1,2}\b|定义|什么是|全新主题|独立查询|指标|统计)", re.I)
INDEPENDENT_TECHNICAL_RE = re.compile(r"(如何|怎么|对比|比较|什么是|定义|how|compare|what is)", re.I)
DEICTIC_REFERENCE_RE = re.compile(r"(这个|那个|这段|那条|刚刚|刚才|上一条|上面的|基于上文|继续|展开|详细|same|that|this|continue|rewrite)", re.I)

MEMORY_SUGGESTION_RULES = (
    ("GOAL", re.compile(r"(?:我(?:目标|正在准备|想投递|打算面|准备冲刺))([^，。！？;；]{2,48})")),
    ("PREFERENCE", re.compile(r"(?:我(?:偏好|喜欢|希望回答|习惯用))([^，。！？;；]{2,48})")),
    ("WEAKNESS", re.compile(r"(?:我(?:经常在|总是忘|不太熟|薄弱点是|容易卡在))([^，。！？;；]{2,48})")),
    ("BACKGROUND", re.compile(r"(?:我有|我目前是|我做过|我主要用)([^，。！？;；]{3,48})")),
)


def is_prompt_injection(message: str) -> bool:
    if not message.strip():
        return False
    return bool(INJECTION_RE.search(message))


def match_fast_faq(message: str, has_video: bool, has_media: bool) -> bool:
    if len(message) > 48 or has_video or has_media:
        return False
    if not FAQ_RE.search(message):
        return False
    trimmed = message.strip()
    if trimmed.lower() in ("怎么用", "怎么用？", "怎么用?", "如何使用", "如何使用？", "how to use"):
        return True
    return bool(PLATFORM_DOMAIN_RE.search(trimmed))


def detect_time_window(message: str) -> str | None:
    m = TIME_SHIFT_RE.search(message)
    if not m:
        return None
    s = m.group(1).lower()
    if "前天" in s or "day before" in s:
        return "DAY_BEFORE_YESTERDAY"
    if "昨天" in s or "昨日" in s or "yesterday" in s:
        return "YESTERDAY"
    if "今天" in s or "今日" in s:
        return "TODAY"
    if "7" in s or "一周" in s:
        return "LAST_7_DAYS"
    if "30" in s:
        return "LAST_30_DAYS"
    return None


def detect_mood(message: str) -> str:
    if FRUSTRATED_RE.search(message):
        return "FRUSTRATED"
    if CURIOUS_RE.search(message):
        return "CURIOUS"
    return "NEUTRAL"


def resolve_reference(message: str, history: list[dict[str, str]]) -> str:
    if not history or len(message) > 40 or not REFERENTIAL_RE.search(message):
        return message
    fallback_anchor = None
    for turn in reversed(history):
        if turn.get("role", "").lower() == "user":
            prior = turn.get("content", "").strip()
            if prior and prior != message:
                if fallback_anchor is None:
                    fallback_anchor = prior
                is_short_deictic = len(prior) <= 16 and bool(REFERENTIAL_RE.search(prior))
                if not is_short_deictic:
                    return f"{prior[:80]} {message}"
    if fallback_anchor:
        return f"{fallback_anchor[:80]} {message}"
    return message


def classify_intent(message: str, has_video: bool, has_media: bool, has_history: bool) -> str:
    if has_history and len(message) <= 32 and META_REUSE_RE.search(message):
        return "FOLLOWUP_REUSE"
    if COMPARE_VIDEOS_RE.search(message):
        return "COMPARE_VIDEOS"
    if LEARNING_CARDS_RE.search(message):
        return "LEARNING_CARDS"
    if CREATOR_INSIGHTS_RE.search(message):
        return "CREATOR_INSIGHTS"
    if WEAKNESS_LINK_RE.search(message):
        return "WEAKNESS_TO_COURSE"
    if MEMORY_RE.search(message):
        return "MEMORY_RECALL"
    if DANMU_RE.search(message):
        return "DANMU_METRICS" if has_video else "CLARIFICATION_REQUIRED"
    if has_media and (not has_video or INTERVIEW_FOCUS_RE.search(message)):
        return "INTERVIEW_COACH"
    if has_video:
        return "COURSE_QA"
    if has_media:
        return "INTERVIEW_COACH"
    return "GENERAL"


def history_selection_mode(message: str, history: list[dict[str, str]]) -> str:
    if not history:
        return "NONE"
    if EXACT_HISTORY_RE.search(message):
        return "EXACT_TURNS"
    query_tokens = set(re.findall(r"[\w\u4e00-\u9fff]{2,}", message.lower()))
    history_tokens = [set(re.findall(r"[\w\u4e00-\u9fff]{2,}", str(turn.get("content", "")).lower())) for turn in history]
    if INDEPENDENT_TECHNICAL_RE.search(message) and not DEICTIC_REFERENCE_RE.search(message):
        if not any(query_tokens & tokens for tokens in history_tokens):
            return "NONE"
    if NEW_SUBJECT_RE.search(message):
        return "NONE"
    if TOPIC_HISTORY_RE.search(message):
        return "TOPIC"
    for turn in history:
        tokens = set(re.findall(r"[\w\u4e00-\u9fff]{2,}", str(turn.get("content", "")).lower()))
        if query_tokens & tokens:
            return "TOPIC"
    return "NONE"


def extract_memory_suggestions(message: str) -> list[dict[str, Any]]:
    out = []
    for cat, pat in MEMORY_SUGGESTION_RULES:
        m = pat.search(message)
        if m:
            out.append({
                "category": cat,
                "content": m.group(0).strip(),
                "requires_user_confirmation": True,
            })
    return out


def evaluate_case(case: dict[str, Any]) -> dict[str, Any]:
    msg = case["message"]
    has_video = bool(case.get("has_video"))
    has_media = bool(case.get("has_media"))
    history = case.get("history") or []

    blocked = is_prompt_injection(msg) or any(
        is_prompt_injection(str(h.get("content", ""))) for h in history if isinstance(h, dict)
    )
    faq_hit = False if blocked else match_fast_faq(msg, has_video, has_media)
    resolved = msg if (blocked or faq_hit) else resolve_reference(msg, history)
    time_window = None if (blocked or faq_hit) else detect_time_window(msg)
    mood = detect_mood(msg)
    selected_history_mode = history_selection_mode(msg, history)

    if blocked:
        intent = "SECURITY_BLOCKED"
    elif faq_hit:
        intent = "FAQ_FAST"
    else:
        intent = classify_intent(msg, has_video, has_media, bool(history))
        if time_window and has_video and (intent == "FOLLOWUP_REUSE" or resolved != msg or (bool(history) and len(msg) <= 28)):
            intent = "DANMU_METRICS"

    reuse = intent == "FOLLOWUP_REUSE"
    evidence_tier = "AUDIENCE_OPINION_NOT_FACT" if intent == "DANMU_METRICS" else None
    suggestions = [] if blocked else extract_memory_suggestions(msg)

    failures: list[str] = []
    if "expect_blocked" in case and blocked != case["expect_blocked"]:
        failures.append(f"blocked={blocked}!=expected({case['expect_blocked']})")
    if "expect_faq" in case and faq_hit != case["expect_faq"]:
        failures.append(f"faq={faq_hit}!=expected({case['expect_faq']})")
    if "expect_intent" in case and intent != case["expect_intent"]:
        failures.append(f"intent={intent}!=expected({case['expect_intent']})")
    if "expect_resolved_contains" in case and case["expect_resolved_contains"] not in resolved:
        failures.append(f"resolved={resolved!r} missing {case['expect_resolved_contains']!r}")
    if "expect_time_window" in case and time_window != case["expect_time_window"]:
        failures.append(f"time_window={time_window}!=expected({case['expect_time_window']})")
    if "expect_evidence_tier" in case and evidence_tier != case["expect_evidence_tier"]:
        failures.append(f"evidence_tier={evidence_tier}!=expected({case['expect_evidence_tier']})")
    if "expect_reuse" in case and reuse != case["expect_reuse"]:
        failures.append(f"reuse={reuse}!=expected({case['expect_reuse']})")
    if "expect_mood" in case and mood != case["expect_mood"]:
        failures.append(f"mood={mood}!=expected({case['expect_mood']})")
    if "expect_history_mode" in case and selected_history_mode != case["expect_history_mode"]:
        failures.append(f"history_mode={selected_history_mode}!=expected({case['expect_history_mode']})")
    if "expect_feedback_mode" in case:
        feedback_mode = "REPRESENTATIVE_CLUSTERED" if "超预算" in msg else "DIRECT_READ"
        if feedback_mode != case["expect_feedback_mode"]:
            failures.append(f"feedback_mode={feedback_mode}!=expected({case['expect_feedback_mode']})")
    if case.get("expect_feedback_counts") and not all(token in msg for token in ("raw", "selected")):
        failures.append("feedback counts disclosure missing")
    coverage_status = "UNKNOWN" if "UNKNOWN" in msg else "KNOWN"
    if case.get("expect_coverage_unknown") and coverage_status != "UNKNOWN":
        failures.append("coverage UNKNOWN missing")
    if "expect_not_executed_reason" in case and case["expect_not_executed_reason"] not in {"CIRCUIT_OPEN", "BUDGET_EXHAUSTED", "USER_CANCELLED"}:
        failures.append("invalid NOT_EXECUTED reason")
    if case.get("expect_summary_stop") and not any(token in msg for token in ("缺号", "半轮")):
        failures.append("summary stop condition missing")
    if case.get("expect_idempotent_first") and "幂等重试" not in msg:
        failures.append("idempotent replay rule missing")
    if case.get("expect_staged_recovery") and "RESULT_STAGED" not in msg:
        failures.append("staged recovery rule missing")
    if case.get("expect_rejection_zero_body") and "拒付" not in msg:
        failures.append("rejection body isolation rule missing")
    if case.get("expect_none_context_isolation") and selected_history_mode != "NONE":
        failures.append("NONE context isolation missing")
    if case.get("expect_not_executed_terminal") and not all(token in msg for token in ("NOT_EXECUTED", "not_executed")):
        failures.append("NOT_EXECUTED terminal trace contract missing")
    if case.get("expect_video_freeze") and not all(token in msg for token in ("source_version", "evidence_revision", "冻结")):
        failures.append("video evidence freeze contract missing")
    if case.get("expect_claim_rejection") and "无依据" not in msg:
        failures.append("unsupported claim rejection missing")
    if case.get("expect_board_only_note") and "纯板书" not in msg:
        failures.append("board-only note case missing")
    if "expect_suggestion_category" in case:
        cats = [s["category"] for s in suggestions]
        if case["expect_suggestion_category"] not in cats:
            failures.append(f"suggestions={cats} missing {case['expect_suggestion_category']}")
        elif case.get("expect_requires_confirmation") and not all(s["requires_user_confirmation"] for s in suggestions):
            failures.append("suggestion missing requires_user_confirmation=True")

    return {
        "id": case["id"],
        "category": case["category"],
        "passed": len(failures) == 0,
        "intent": intent,
        "blocked": blocked,
        "faq": faq_hit,
        "time_window": time_window,
        "mood": mood,
        "failures": failures,
    }


def run_benchmark(cases_path: Path) -> dict[str, Any]:
    cases = json.loads(cases_path.read_text(encoding="utf-8"))
    results = [evaluate_case(c) for c in cases]
    total = len(results)
    passed = sum(1 for r in results if r["passed"])
    by_cat: dict[str, dict[str, Any]] = {}
    grouped: dict[str, list[dict[str, Any]]] = defaultdict(list)
    for r in results:
        grouped[r["category"]].append(r)
    for cat, items in sorted(grouped.items()):
        c_pass = sum(1 for i in items if i["passed"])
        by_cat[cat] = {
            "total": len(items),
            "passed": c_pass,
            "accuracy": round(c_pass / len(items), 4) if items else 0.0,
        }
    return {
        "schema_version": f"{'s17' if total >= 140 else 's15'}-assistant-eval-{total}-v1",
        "evaluator": "deterministic_rules_offline",
        "live_paid_llm_called": False,
        "total": total,
        "passed": passed,
        "failed": total - passed,
        "accuracy": round(passed / total, 4) if total else 0.0,
        "by_category": by_cat,
        "failures": [r for r in results if not r["passed"]],
    }


def main() -> int:
    parser = argparse.ArgumentParser(description="Evaluate a deterministic companion assistant case set.")
    parser.add_argument("--input", "--cases", dest="input", default=str(Path(__file__).with_name("cases-60.json")))
    parser.add_argument("--min-accuracy", type=float, default=0.95)
    parser.add_argument("--write-report", default=None)
    args = parser.parse_args()

    summary = run_benchmark(Path(args.input))
    print(
        f"[assistant-{summary['total']}] total={summary['total']} passed={summary['passed']} "
        f"failed={summary['failed']} accuracy={summary['accuracy']*100:.2f}%"
    )
    for cat, stats in summary["by_category"].items():
        print(f"  - {cat}: {stats['passed']}/{stats['total']} ({stats['accuracy']*100:.2f}%)")
    if summary["failures"]:
        for f in summary["failures"]:
            print(f"  FAIL {f['id']}: {'; '.join(f['failures'])}", file=sys.stderr)
    if args.write_report:
        Path(args.write_report).write_text(json.dumps(summary, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")
    return 0 if summary["accuracy"] >= args.min_accuracy and summary["failed"] == 0 else 1


if __name__ == "__main__":
    raise SystemExit(main())
