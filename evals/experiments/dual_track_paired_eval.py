"""Deterministic contract-paired comparison for question-review-15 vs question-review-16.

Runs the real JS contract gate (packages/contracts/s2-review-protocol.mjs) together with
deterministic Track A grounding/5-state verification and Track B quality_diagnosis checks
over a fixed-denominator 6-case suite. This is a structural and contract-verification
measurement (provider_calls=0, real_model=False), never a paid live-model score.
"""
from __future__ import annotations

from dataclasses import asdict, dataclass
import json
from pathlib import Path
import re
import subprocess
import unicodedata

REPO_ROOT = Path(__file__).resolve().parents[2]
PROTOCOL_MJS = REPO_ROOT / "packages" / "contracts" / "s2-review-protocol.mjs"

DECLINED_PHRASES = (
    "没做过", "没深入", "没实战", "没接触过", "没参与", "没处理过", "没看过", "没遇到过",
    "没有做", "没有深入", "没有实战", "没有想", "没想", "没有经验", "没有参与", "没有负责",
    "没有接触", "没有处理", "没有关注", "没有统计", "不是我负责", "记不清", "记不得",
    "不太清楚", "不太会", "不了解",
)
BRIEF_MAX_CHARS = 150
RELEVANCE_FLAGS = {"ON_TOPIC", "PARTIALLY_OFF_TOPIC", "OFF_TOPIC", "UNCERTAIN"}
DIAGNOSTIC_TIERS = {"SOLID", "NEEDS_DEPTH", "HIGH_RISK", "INSUFFICIENT_EVIDENCE"}
AI_LABEL = "AI_SUGGESTION"
AI_DISCLAIMER = "AI 诊断建议仅供参考，不代表客观事实或录音评分"


@dataclass(frozen=True)
class Segment:
    id: str
    role: str
    text: str
    start_ms: int
    end_ms: int


@dataclass(frozen=True)
class PairedCase:
    case_id: str
    expected_status: str
    segments: tuple[Segment, ...]
    question_ids: tuple[str, ...]
    answer_ids: tuple[str, ...]
    q15_covered_points: tuple[str, ...]
    q16_covered_points: tuple[dict, ...]
    forged_q15_point: str
    forged_q16_point: dict
    q16_quality_diagnosis: dict


def _long_answer() -> str:
    return (
        "我们在缓存热点治理中先通过采集实时热 Key 排行识别打满单分片网卡的请求，"
        "随后在网关层叠加短 TTL 本地 Caffeine 缓存与单飞合并（singleflight）抑制回源风暴，"
        "并在下游对热点键做逻辑分片加随机后缀散列，同时通过压测验证 P95 延迟从 180 毫秒降到 24 毫秒，"
        "最后配齐了缓存命中率与回源 QPS 告警以及降级开关，上线前在灰度集群连续观察了两天无异常。"
    )


CASES: tuple[PairedCase, ...] = (
    PairedCase(
        case_id="paired-answered-detailed",
        expected_status="answered",
        segments=(
            Segment("seg-q1", "INTERVIEWER", "单个热点键把缓存分片网卡打满，你们怎么治理？", 0, 4200),
            Segment("seg-a1", "ME", _long_answer(), 4500, 38000),
        ),
        question_ids=("seg-q1",),
        answer_ids=("seg-a1",),
        q15_covered_points=("原回答提及：通过采集实时热 Key 排行识别打满单分片网卡的请求",),
        q16_covered_points=(
            {
                "summary": "原回答提及：使用本地 Caffeine 缓存与 singleflight 抑制回源风暴",
                "segment_id": "seg-a1",
                "quote": "在网关层叠加短 TTL 本地 Caffeine 缓存与单飞合并（singleflight）抑制回源风暴",
            },
        ),
        forged_q15_point="原回答提及：上线了全自动跨机房多活一致性协议",
        forged_q16_point={
            "summary": "原回答提及：上线了全自动跨机房多活一致性协议",
            "segment_id": "seg-a1",
            "quote": "上线了全自动跨机房多活一致性协议",
        },
        q16_quality_diagnosis={
            "question_intent": "考察高并发热点 Key 识别、防护与容量回退设计",
            "relevance_flag": "ON_TOPIC",
            "technical_risks": ["本地短 TTL 缓存的一致性窗口与脏读容忍度未展开"],
            "star_gaps": ["可补充灰度放量比例与误判热 Key 的清理策略"],
            "diagnostic_tier": "SOLID",
        },
    ),
    PairedCase(
        case_id="paired-too-brief",
        expected_status="too_brief",
        segments=(
            Segment("seg-q2", "INTERVIEWER", "你如何验证回归发布没有导致延迟恶化？", 0, 3100),
            Segment("seg-a2", "ME", "我先补监控，再通过 P95 指标验证回归。", 3400, 8900),
        ),
        question_ids=("seg-q2",),
        answer_ids=("seg-a2",),
        q15_covered_points=("原回答提及：通过 P95 指标验证回归",),
        q16_covered_points=(
            {
                "summary": "原回答提及：补监控并通过 P95 指标验证回归",
                "segment_id": "seg-a2",
                "quote": "通过 P95 指标验证回归",
            },
        ),
        forged_q15_point="原回答提及：构建了全链路影子流量回放平台",
        forged_q16_point={
            "summary": "原回答提及：构建了全链路影子流量回放平台",
            "segment_id": "seg-missing",
            "quote": "通过 P95 指标验证回归",
        },
        q16_quality_diagnosis={
            "question_intent": "考察上线前后可观测口径与回滚阈值",
            "relevance_flag": "ON_TOPIC",
            "technical_risks": ["仅看 P95 未提及错误率与慢查询分位"],
            "star_gaps": ["缺少具体 Action 细节与量化 Result"],
            "diagnostic_tier": "NEEDS_DEPTH",
        },
    ),
    PairedCase(
        case_id="paired-declined",
        expected_status="declined",
        segments=(
            Segment("seg-q3", "INTERVIEWER", "你们线上用过 eBPF 做内核态网络丢包诊断吗？", 0, 3600),
            Segment("seg-a3", "ME", "这块我没接触过，之前线上排查主要看应用日志和 tcpdump。", 3900, 9600),
        ),
        question_ids=("seg-q3",),
        answer_ids=("seg-a3",),
        q15_covered_points=("原回答提及：主要看应用日志和 tcpdump",),
        q16_covered_points=(
            {
                "summary": "原回答提及：排查主要看应用日志和 tcpdump",
                "segment_id": "seg-a3",
                "quote": "之前线上排查主要看应用日志和 tcpdump",
            },
        ),
        forged_q15_point="原回答提及：编写了 XDP 丢包探针程序",
        forged_q16_point={
            "summary": "原回答提及：编写了 XDP 丢包探针程序",
            "segment_id": "seg-a3",
            "quote": "编写了 XDP 丢包探针程序",
        },
        q16_quality_diagnosis={
            "question_intent": "核查候选人是否具备内核态网络排障实战经验",
            "relevance_flag": "ON_TOPIC",
            "technical_risks": ["对 eBPF 工具链尚无实战经验"],
            "star_gaps": ["未展开 tcpdump 实际定位案例"],
            "diagnostic_tier": "INSUFFICIENT_EVIDENCE",
        },
    ),
    PairedCase(
        case_id="paired-no-answer",
        expected_status="no_answer",
        segments=(
            Segment("seg-q4", "INTERVIEWER", "如果事务消息发件箱出现长尾堆积，怎么做限流隔离？", 0, 4100),
        ),
        question_ids=("seg-q4",),
        answer_ids=(),
        q15_covered_points=(),
        q16_covered_points=(),
        forged_q15_point="原回答提及：按租户分队列隔离",
        forged_q16_point={
            "summary": "原回答提及：按租户分队列隔离",
            "segment_id": "seg-q4",
            "quote": "怎么做限流隔离",
        },
        q16_quality_diagnosis={
            "question_intent": "考察异步发件箱队列隔离与背压治理",
            "relevance_flag": "UNCERTAIN",
            "technical_risks": [],
            "star_gaps": ["录音中缺少对应作答句段"],
            "diagnostic_tier": "INSUFFICIENT_EVIDENCE",
        },
    ),
    PairedCase(
        case_id="paired-uncertain-role",
        expected_status="uncertain",
        segments=(
            Segment("seg-q5", "INTERVIEWER", "讲一下数据库主从延迟突发时的读一致性策略？", 0, 3900),
            Segment("seg-a5", "UNKNOWN", "我们把关键写后读切到主库，并监控复制位点延迟。", 4200, 10200),
        ),
        question_ids=("seg-q5",),
        answer_ids=("seg-a5",),
        q15_covered_points=(),
        q16_covered_points=(),
        forged_q15_point="原回答提及：采用强同步半同步提交模式",
        forged_q16_point={
            "summary": "原回答提及：我们把关键写后读切到主库",
            "segment_id": "seg-a5",
            "quote": "我们把关键写后读切到主库",
        },
        q16_quality_diagnosis={
            "question_intent": "考察主从复制延迟下的读写分离降级策略",
            "relevance_flag": "UNCERTAIN",
            "technical_risks": ["说话人待确认，需先核实归属后再作质量判断"],
            "star_gaps": ["需核实说话人身份"],
            "diagnostic_tier": "INSUFFICIENT_EVIDENCE",
        },
    ),
    PairedCase(
        case_id="paired-multi-turn-cross-segment",
        expected_status="answered",
        segments=(
            Segment("seg-q6a", "INTERVIEWER", "说说你们大文件分片上传的断点续传怎么保证幂等？", 0, 3800),
            Segment("seg-q6b", "INTERVIEWER", "合并对象时遇到并发重试怎么防止重复写？", 3900, 7400),
            Segment(
                "seg-a6a",
                "ME",
                "每个上传会话由客户端先申请 upload_id 并绑定 owner 与文件哈希，单个分片按 upload_id 和 part_number 建立数据库唯一约束，重传相同分片直接覆盖并核对 ETag 校验值；",
                7700,
                22000,
            ),
            Segment(
                "seg-a6b",
                "ME",
                "最终合并阶段使用数据库行锁将状态从 OPEN 原子切换为 COMPLETING 再到 COMPLETED，并发重复点击合并时第二个请求读取到已终态直接幂等返回既有 media_id，避免重复落盘和重复触发转写任务。",
                22300,
                40500,
            ),
        ),
        question_ids=("seg-q6a", "seg-q6b"),
        answer_ids=("seg-a6a", "seg-a6b"),
        q15_covered_points=(
            "原回答提及：单个分片按 upload_id 和 part_number 建立数据库唯一约束",
            "原回答提及：将状态从 OPEN 原子切换为 COMPLETING 再到 COMPLETED",
        ),
        q16_covered_points=(
            {
                "summary": "原回答提及：按 upload_id 与 part_number 建唯一约束并核对 ETag",
                "segment_id": "seg-a6a",
                "quote": "单个分片按 upload_id 和 part_number 建立数据库唯一约束，重传相同分片直接覆盖并核对 ETag 校验值",
            },
            {
                "summary": "原回答提及：行锁原子状态机保证并发合并幂等返回 media_id",
                "segment_id": "seg-a6b",
                "quote": "使用数据库行锁将状态从 OPEN 原子切换为 COMPLETING 再到 COMPLETED",
            },
        ),
        forged_q15_point="原回答提及：采用分布式 ZooKeeper 临时顺序节点协调合并",
        forged_q16_point={
            "summary": "原回答提及：错误跨段引用 seg-a6a 的 quote 标为 seg-a6b",
            "segment_id": "seg-a6b",
            "quote": "重传相同分片直接覆盖并核对 ETag 校验值",
        },
        q16_quality_diagnosis={
            "question_intent": "考察分片上传幂等键设计、状态机并发控制与对象清理",
            "relevance_flag": "ON_TOPIC",
            "technical_risks": ["超时未完成上传会话的过期孤儿分片回收周期未说明"],
            "star_gaps": ["可补充线上最大文件体积与失败恢复耗时的量化数据"],
            "diagnostic_tier": "SOLID",
        },
    ),
)


def without_punctuation(text: str) -> str:
    return "".join(
        ch for ch in text
        if not ch.isspace() and unicodedata.category(ch)[0] not in ("P", "Z")
    )


def derive_status(case: PairedCase) -> str:
    by_id = {seg.id: seg for seg in case.segments}
    answers = [by_id[sid] for sid in case.answer_ids if sid in by_id and by_id[sid].role == "ME"]
    pending_answer = any(sid in by_id and by_id[sid].role == "UNKNOWN" for sid in case.answer_ids)
    if not answers and not pending_answer:
        return "no_answer"
    for sid in (*case.question_ids, *case.answer_ids):
        if sid in by_id and by_id[sid].role == "UNKNOWN":
            return "uncertain"
    answer_text = "".join(seg.text for seg in answers)
    chars = len(re.sub(r"\s+", "", answer_text))
    declined = any(phrase in answer_text for phrase in DECLINED_PHRASES)
    if declined and chars < BRIEF_MAX_CHARS:
        return "declined"
    if chars < BRIEF_MAX_CHARS:
        return "too_brief"
    return "answered"


def grounded_point(point: str | dict, answer_segments: dict[str, Segment], derived_status: str) -> bool:
    if derived_status == "uncertain" or not answer_segments:
        return False
    if isinstance(point, str):
        body = None
        if point.startswith("原回答提及："):
            body = point[len("原回答提及："):]
        elif point.startswith("原回答提及:"):
            body = point[len("原回答提及:"):]
        if body is None:
            return False
        needle = without_punctuation(body)
        if not needle:
            return False
        return any(needle in without_punctuation(seg.text) for seg in answer_segments.values())
    if not isinstance(point, dict):
        return False
    seg_id = point.get("segment_id")
    quote = point.get("quote")
    if not isinstance(seg_id, str) or not isinstance(quote, str) or seg_id not in answer_segments:
        return False
    needle = without_punctuation(quote)
    return bool(needle) and needle in without_punctuation(answer_segments[seg_id].text)


def validate_and_stamp_diagnosis(diagnosis: dict | None) -> dict | None:
    if not isinstance(diagnosis, dict):
        return None
    if set(diagnosis.keys()) != {
        "question_intent",
        "relevance_flag",
        "technical_risks",
        "star_gaps",
        "diagnostic_tier",
    }:
        return None
    intent = diagnosis.get("question_intent")
    if not isinstance(intent, str) or not intent.strip() or len(intent) > 300:
        return None
    if diagnosis.get("relevance_flag") not in RELEVANCE_FLAGS:
        return None
    if diagnosis.get("diagnostic_tier") not in DIAGNOSTIC_TIERS:
        return None
    for field in ("technical_risks", "star_gaps"):
        items = diagnosis.get(field)
        if not isinstance(items, list) or len(items) > 5:
            return None
        if any(not isinstance(it, str) or not it.strip() or len(it) > 240 for it in items):
            return None
    stamped = dict(diagnosis)
    stamped["ai_label"] = AI_LABEL
    stamped["disclaimer"] = AI_DISCLAIMER
    return stamped


def _build_draft(case: PairedCase, covered_points: list, quality_diagnosis: dict | None) -> tuple[dict, list[dict]]:
    question = {
        "id": case.case_id,
        "question_refs": [{"segment_id": sid} for sid in case.question_ids],
        "answer_refs": [{"segment_id": sid} for sid in case.answer_ids],
        "covered_points": covered_points,
        "gaps": ["关键指标待核对"],
        "advice": "结合原回答核对边界条件。",
        "reason": "确定性配对评测样本",
    }
    if quality_diagnosis is not None:
        question["quality_diagnosis"] = quality_diagnosis
    draft = {
        "source_id": f"src-{case.case_id}",
        "source_revision": 1,
        "outline_revision": 1,
        "questions": [question],
        "unassigned_refs": [],
    }
    groups = [
        {
            "id": case.case_id,
            "question_ids": list(case.question_ids),
            "answer_ids": list(case.answer_ids),
        }
    ]
    return draft, groups


def _run_js_contract_batch(items: list[dict]) -> list[dict]:
    script = (
        "import { reviewDraftProblem, draftFieldProblems } from "
        + json.dumps(PROTOCOL_MJS.as_uri())
        + ";\n"
        "import { readFileSync } from 'node:fs';\n"
        "const batch = JSON.parse(readFileSync(0, 'utf8'));\n"
        "const out = batch.map(item => ({\n"
        "  id: item.id,\n"
        "  problem: reviewDraftProblem(item.draft, item.groups),\n"
        "  field_problems: draftFieldProblems(item.draft),\n"
        "}));\n"
        "process.stdout.write(JSON.stringify(out));\n"
    )
    proc = subprocess.run(
        ["node", "--input-type=module", "-e", script],
        input=json.dumps(items, ensure_ascii=False),
        text=True,
        capture_output=True,
        check=True,
        cwd=REPO_ROOT,
    )
    return json.loads(proc.stdout)


def evaluate(cases: tuple[PairedCase, ...] | list[PairedCase] = CASES) -> dict:
    cases = tuple(cases)
    total = len(cases)
    if total == 0:
        raise ValueError("cases must not be empty")

    batch = []
    for case in cases:
        q15_draft, groups = _build_draft(case, list(case.q15_covered_points), None)
        q16_draft, _ = _build_draft(case, list(case.q16_covered_points), case.q16_quality_diagnosis)
        invalid_diag_draft, _ = _build_draft(
            case,
            list(case.q16_covered_points),
            {"relevance_flag": "INVALID_ENUM"},
        )
        batch.append({"id": f"{case.case_id}:q15", "draft": q15_draft, "groups": groups})
        batch.append({"id": f"{case.case_id}:q16", "draft": q16_draft, "groups": groups})
        batch.append({"id": f"{case.case_id}:invalid_diag", "draft": invalid_diag_draft, "groups": groups})

    js_results = {row["id"]: row for row in _run_js_contract_batch(batch)}

    q15_contract_pass = 0
    q16_contract_pass = 0
    invalid_diag_rejected = 0
    five_state_mismatches = 0

    q15_valid_points_total = 0
    q15_valid_points_grounded = 0
    q16_valid_points_total = 0
    q16_valid_points_grounded = 0

    q15_forged_intercepted = 0
    q16_forged_intercepted = 0

    q15_anchored = 0
    q16_anchored = 0
    q15_diagnosis_kept = 0
    q16_diagnosis_kept = 0
    q16_ai_labeled = 0
    manual_steps_total = 0

    case_details = []
    for case in cases:
        by_id = {seg.id: seg for seg in case.segments}
        answer_segments = {sid: by_id[sid] for sid in case.answer_ids if sid in by_id}
        derived = derive_status(case)
        if derived != case.expected_status:
            five_state_mismatches += 1

        r_q15 = js_results[f"{case.case_id}:q15"]
        r_q16 = js_results[f"{case.case_id}:q16"]
        r_bad = js_results[f"{case.case_id}:invalid_diag"]
        if r_q15["problem"] is None:
            q15_contract_pass += 1
        if r_q16["problem"] is None:
            q16_contract_pass += 1
        if r_bad["problem"] is not None:
            invalid_diag_rejected += 1

        for point in case.q15_covered_points:
            q15_valid_points_total += 1
            if grounded_point(point, answer_segments, derived):
                q15_valid_points_grounded += 1
            if isinstance(point, dict) and point.get("segment_id") in answer_segments:
                q15_anchored += 1

        for point in case.q16_covered_points:
            q16_valid_points_total += 1
            if grounded_point(point, answer_segments, derived):
                q16_valid_points_grounded += 1
            if isinstance(point, dict) and point.get("segment_id") in answer_segments:
                q16_anchored += 1

        if not grounded_point(case.forged_q15_point, answer_segments, derived):
            q15_forged_intercepted += 1
        if not grounded_point(case.forged_q16_point, answer_segments, derived):
            q16_forged_intercepted += 1

        stamped = validate_and_stamp_diagnosis(case.q16_quality_diagnosis)
        if stamped is not None:
            q16_diagnosis_kept += 1
            if stamped.get("ai_label") == AI_LABEL and stamped.get("disclaimer") == AI_DISCLAIMER:
                q16_ai_labeled += 1

        manual_steps_total += len(case.segments)
        case_details.append(
            {
                "case_id": case.case_id,
                "expected_status": case.expected_status,
                "derived_status": derived,
                "segment_count": len(case.segments),
                "q15_contract_ok": r_q15["problem"] is None,
                "q16_contract_ok": r_q16["problem"] is None,
                "invalid_diagnosis_rejected": r_bad["problem"] is not None,
                "q15_forged_intercepted": not grounded_point(case.forged_q15_point, answer_segments, derived),
                "q16_forged_intercepted": not grounded_point(case.forged_q16_point, answer_segments, derived),
                "q16_ai_label": stamped.get("ai_label") if stamped else None,
            }
        )

    def _ratio(num: int, den: int) -> float:
        return round(num / den, 4) if den else 0.0

    return {
        "data_origin": "deterministic_contract_paired",
        "provider_calls": 0,
        "real_model": False,
        "fixed_denominator": total,
        "rule_versions": ["question-review-15", "question-review-16"],
        "contract_gate": {
            "validator": "packages/contracts/s2-review-protocol.mjs",
            "q15_structural_pass_rate": _ratio(q15_contract_pass, total),
            "q16_structural_pass_rate": _ratio(q16_contract_pass, total),
            "invalid_quality_diagnosis_rejection_rate": _ratio(invalid_diag_rejected, total),
        },
        "track_a": {
            "citation_accuracy_q15": _ratio(q15_valid_points_grounded, q15_valid_points_total),
            "citation_accuracy_q16": _ratio(q16_valid_points_grounded, q16_valid_points_total),
            "forged_citation_interception_q15": _ratio(q15_forged_intercepted, total),
            "forged_citation_interception_q16": _ratio(q16_forged_intercepted, total),
            "five_state_derivation_regression": _ratio(five_state_mismatches, total),
            "verified_points_q15": f"{q15_valid_points_grounded}/{q15_valid_points_total}",
            "verified_points_q16": f"{q16_valid_points_grounded}/{q16_valid_points_total}",
        },
        "track_b": {
            "outline_confirmation_steps": {
                "q15_manual_per_segment_avg": round(manual_steps_total / total, 2),
                "q15_manual_per_segment_total": manual_steps_total,
                "q16_one_click_draft_confirm": 1,
            },
            "structured_segment_anchor_rate": {
                "q15": _ratio(q15_anchored, q15_valid_points_total),
                "q16": _ratio(q16_anchored, q16_valid_points_total),
            },
            "quality_diagnosis_coverage": {
                "q15": _ratio(q15_diagnosis_kept, total),
                "q16": _ratio(q16_diagnosis_kept, total),
            },
            "ai_suggestion_label_rate": _ratio(q16_ai_labeled, q16_diagnosis_kept),
        },
        "cases": case_details,
    }


def main() -> None:
    output = Path(__file__).parents[1] / "reports" / "dual-track-q15-vs-q16-paired-2026-12-27.json"
    output.parent.mkdir(parents=True, exist_ok=True)
    output.write_text(json.dumps(evaluate(), ensure_ascii=False, indent=2) + "\n", encoding="utf-8")


if __name__ == "__main__":
    main()
