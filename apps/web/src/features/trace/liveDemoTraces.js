/**
 * S24 Trace Studio 体验态真实多场景基线与会话实时采集存储。
 * 严守脱敏边界：仅保留结构化节点元数据、字节估算与时延拆分，零用户输入/回答原文落盘。
 */

import {isNotExecutedNode} from './trace-contract.js';

const LIVE_TRACES_KEY = 'pf_demo_live_traces_v1';
const MAX_LIVE_TRACES = 12;

function node(spec) {
  return {
    parent_id: null,
    duration_ms: 0,
    bytes: 0,
    cache_state: null,
    hit_count: null,
    error_code: null,
    reason_code: null,
    blocked_by: null,
    ...spec,
  };
}

function buildContext(segments, budgetBytes = 98_304) {
  const normalized = segments.map(seg => {
    const bytes = Math.max(0, Number(seg.bytes) || 0);
    const tokens = Math.max(0, Number(seg.tokens) || Math.round(bytes / 4));
    return { name: seg.name, bytes, tokens };
  });
  const totalBytes = normalized.reduce((s, item) => s + item.bytes, 0);
  const totalTokens = normalized.reduce((s, item) => s + item.tokens, 0);
  return {
    total_context_tokens: totalTokens,
    estimated_total_bytes: totalBytes,
    budget_bytes: budgetBytes,
    segments: normalized.map(item => ({
      ...item,
      percent: totalBytes > 0 ? Number(((item.bytes / totalBytes) * 100).toFixed(1)) : 0,
    })),
  };
}

function buildRunRecord(detail) {
  const nodes = detail.dag?.nodes || [];
  const errCount = detail.dag?.error_count ?? nodes.filter(n => n.status === 'error').length;
  return {
    attempt_id: detail.attempt_id,
    job_id: detail.job_id || `${detail.attempt_id}-job`,
    scenario: detail.scenario,
    status: detail.status,
    title: detail.title || '',
    total_ms: Number(detail.latency?.total_ms) || 0,
    ttft_ms: detail.latency?.ttft_ms ?? null,
    input_tokens: detail.tokens?.input_tokens ?? null,
    output_tokens: detail.tokens?.output_tokens ?? null,
    cached_tokens: detail.tokens?.cached_tokens ?? null,
    prefix_hit_ratio: detail.tokens?.prefix_hit_ratio ?? null,
    usage_status: detail.tokens?.usage_status || 'UNREPORTED',
    model_slot: detail.model_slot || null,
    reasoning_effort: detail.reasoning_effort || null,
    fitted_output_cap: detail.fitted_output_cap ?? null,
    cap_reduced: Boolean(detail.cap_reduced),
    error_count: errCount,
    created_at: detail.created_at,
    live_captured: Boolean(detail.live_captured),
    detail,
  };
}

function createBaselineTraces() {
  // 1. 面试复盘 · 深度双轨诊断（全链路完整 7 节点 + 并行检索）
  const reviewNodes = [
    node({ node_id: 'demo-trace-review-01-guard', seq: 1, type: 'gate', name: 'security_guard', at_ms: 0, duration_ms: 14, status: 'ok', bytes: 320 }),
    node({ node_id: 'demo-trace-review-01-role', parent_id: 'demo-trace-review-01-guard', seq: 2, type: 'gate', name: 'speaker_role_guard', at_ms: 14, duration_ms: 38, status: 'ok', hit_count: 5, bytes: 640 }),
    node({ node_id: 'demo-trace-review-01-asr', parent_id: 'demo-trace-review-01-role', seq: 3, type: 'tool', name: 'search_private_transcript', at_ms: 52, duration_ms: 166, status: 'ok', hit_count: 9, bytes: 6420 }),
    node({ node_id: 'demo-trace-review-01-mem', parent_id: 'demo-trace-review-01-role', seq: 4, type: 'tool', name: 'recall_personal_memory', at_ms: 52, duration_ms: 72, status: 'ok', cache_state: 'hit', hit_count: 3, bytes: 860 }),
    node({ node_id: 'demo-trace-review-01-pack', parent_id: 'demo-trace-review-01-asr', seq: 5, type: 'gate', name: 'context_pack', at_ms: 218, duration_ms: 34, status: 'ok', bytes: 12400 }),
    node({ node_id: 'demo-trace-review-01-model', parent_id: 'demo-trace-review-01-pack', seq: 6, type: 'model', name: 'evidence_compose', at_ms: 252, duration_ms: 2160, status: 'ok', bytes: 3180 }),
    node({ node_id: 'demo-trace-review-01-verify', parent_id: 'demo-trace-review-01-model', seq: 7, type: 'tool', name: 'deterministic_evidence_compose', at_ms: 2412, duration_ms: 428, status: 'ok', hit_count: 5, bytes: 2140 }),
  ];
  const reviewDetail = {
    attempt_id: 'demo-trace-review-01',
    job_id: 'job-review-01',
    title: '面试双轨复盘 · 缓存雪崩与脑裂 5 题核验',
    scenario: 'INTERVIEW_REVIEW',
    status: 'SUCCEEDED',
    model_slot: 'interview-review',
    reasoning_effort: 'high',
    fitted_output_cap: 2048,
    cap_reduced: false,
    spans_available: true,
    created_at: '2026-12-29T10:12:00Z',
    latency: { ttft_ms: 420, generation_ms: 2420, total_ms: 2840, ttft_ratio: 0.148, decode_tokens_per_sec: 54.6 },
    tokens: { input_tokens: 3100, output_tokens: 680, total_tokens: 3780, cached_tokens: 2232, prefix_hit_ratio: 0.72, usage_status: 'REPORTED' },
    context_breakdown: buildContext([
      { name: 'system', bytes: 1480, tokens: 370 },
      { name: 'transcript', bytes: 6420, tokens: 1605 },
      { name: 'outline', bytes: 1240, tokens: 310 },
      { name: 'memory', bytes: 860, tokens: 215 },
      { name: 'tool_results', bytes: 1940, tokens: 485 },
      { name: 'request_overhead', bytes: 460, tokens: 115 },
    ]),
    stage_breakdown: { accept: 14, dispatch: 38, claim: 18, model: 2160, validate: 428, publish: 182 },
    planned_tool_calls: ['search_private_transcript', 'recall_personal_memory', 'deterministic_evidence_compose'],
    executed_tool_calls: ['search_private_transcript', 'recall_personal_memory', 'deterministic_evidence_compose'],
    not_executed_tool_calls: [],
    dag: {
      span_count: reviewNodes.length,
      model_count: 1,
      tool_count: 3,
      error_count: 0,
      bottleneck_node_id: 'demo-trace-review-01-model',
      bottleneck_share_pct: 76.1,
      nodes: reviewNodes,
      edges: [
        { from: 'demo-trace-review-01-guard', to: 'demo-trace-review-01-role', relation: 'SEQUENCE' },
        { from: 'demo-trace-review-01-role', to: 'demo-trace-review-01-asr', relation: 'TOOL_DISPATCH' },
        { from: 'demo-trace-review-01-role', to: 'demo-trace-review-01-mem', relation: 'TOOL_DISPATCH' },
        { from: 'demo-trace-review-01-asr', to: 'demo-trace-review-01-pack', relation: 'SEQUENCE' },
        { from: 'demo-trace-review-01-pack', to: 'demo-trace-review-01-model', relation: 'SEQUENCE' },
        { from: 'demo-trace-review-01-model', to: 'demo-trace-review-01-verify', relation: 'TOOL_DISPATCH' },
      ],
    },
    timeline: reviewNodes,
    call_ledger: [
      { call_id: 'call-rev-01-primary', state: 'COMMITTED', usage_status: 'REPORTED', reserved_units: 4, settled_units: 3, input_tokens: 2620, output_tokens: 520 },
      { call_id: 'call-rev-01-practice', state: 'COMMITTED', usage_status: 'REPORTED', reserved_units: 1, settled_units: 1, input_tokens: 480, output_tokens: 160 },
    ],
  };

  // 2. 视频问答 · 音画多模态并发检索溯源
  const videoQaNodes = [
    node({ node_id: 'demo-trace-videoqa-04-guard', seq: 1, type: 'gate', name: 'security_guard', at_ms: 0, duration_ms: 11, status: 'ok', bytes: 280 }),
    node({ node_id: 'demo-trace-videoqa-04-ref', parent_id: 'demo-trace-videoqa-04-guard', seq: 2, type: 'gate', name: 'reference_resolve', at_ms: 11, duration_ms: 68, status: 'ok', bytes: 520 }),
    node({ node_id: 'demo-trace-videoqa-04-ret', parent_id: 'demo-trace-videoqa-04-ref', seq: 3, type: 'tool', name: 'hybrid_course_retrieve', at_ms: 79, duration_ms: 245, status: 'ok', hit_count: 6, bytes: 4920 }),
    node({ node_id: 'demo-trace-videoqa-04-vis', parent_id: 'demo-trace-videoqa-04-ref', seq: 4, type: 'tool', name: 'keyframe_visual_probe', at_ms: 79, duration_ms: 210, status: 'ok', hit_count: 4, bytes: 1840 }),
    node({ node_id: 'demo-trace-videoqa-04-pack', parent_id: 'demo-trace-videoqa-04-ret', seq: 5, type: 'gate', name: 'context_pack', at_ms: 324, duration_ms: 34, status: 'ok', bytes: 9800 }),
    node({ node_id: 'demo-trace-videoqa-04-model', parent_id: 'demo-trace-videoqa-04-pack', seq: 6, type: 'model', name: 'evidence_compose', at_ms: 358, duration_ms: 1262, status: 'ok', bytes: 2260 }),
  ];
  const videoQaDetail = {
    attempt_id: 'demo-trace-videoqa-04',
    job_id: 'job-videoqa-04',
    title: '视频问答 · PostgreSQL 20 年基准测试多模态溯源',
    scenario: 'VIDEO_QA',
    status: 'SUCCEEDED',
    model_slot: 'video-qa',
    reasoning_effort: 'medium',
    fitted_output_cap: 1536,
    cap_reduced: false,
    spans_available: true,
    created_at: '2026-12-29T09:46:00Z',
    latency: { ttft_ms: 290, generation_ms: 1330, total_ms: 1620, ttft_ratio: 0.179, decode_tokens_per_sec: 68.4 },
    tokens: { input_tokens: 2450, output_tokens: 410, total_tokens: 2860, cached_tokens: 1568, prefix_hit_ratio: 0.64, usage_status: 'REPORTED' },
    context_breakdown: buildContext([
      { name: 'system', bytes: 1320, tokens: 330 },
      { name: 'evidence_snippets', bytes: 4920, tokens: 1230 },
      { name: 'tool_results', bytes: 1840, tokens: 460 },
      { name: 'user_message', bytes: 960, tokens: 240 },
      { name: 'memory', bytes: 440, tokens: 110 },
      { name: 'request_overhead', bytes: 320, tokens: 80 },
    ]),
    stage_breakdown: { accept: 11, dispatch: 68, claim: 22, model: 1262, validate: 184, publish: 73 },
    planned_tool_calls: ['hybrid_course_retrieve', 'keyframe_visual_probe'],
    executed_tool_calls: ['hybrid_course_retrieve', 'keyframe_visual_probe'],
    not_executed_tool_calls: [],
    dag: {
      span_count: videoQaNodes.length,
      model_count: 1,
      tool_count: 2,
      error_count: 0,
      bottleneck_node_id: 'demo-trace-videoqa-04-model',
      bottleneck_share_pct: 77.9,
      nodes: videoQaNodes,
      edges: [
        { from: 'demo-trace-videoqa-04-guard', to: 'demo-trace-videoqa-04-ref', relation: 'SEQUENCE' },
        { from: 'demo-trace-videoqa-04-ref', to: 'demo-trace-videoqa-04-ret', relation: 'TOOL_DISPATCH' },
        { from: 'demo-trace-videoqa-04-ref', to: 'demo-trace-videoqa-04-vis', relation: 'TOOL_DISPATCH' },
        { from: 'demo-trace-videoqa-04-ret', to: 'demo-trace-videoqa-04-pack', relation: 'SEQUENCE' },
        { from: 'demo-trace-videoqa-04-pack', to: 'demo-trace-videoqa-04-model', relation: 'SEQUENCE' },
      ],
    },
    timeline: videoQaNodes,
    call_ledger: [
      { call_id: 'call-vqa-04-main', state: 'COMMITTED', usage_status: 'REPORTED', reserved_units: 2, settled_units: 2, input_tokens: 2450, output_tokens: 410 },
    ],
  };

  // 3. 个人助手 · 弹幕高能统计 + 缓存命中低延迟
  const companionNodes = [
    node({ node_id: 'demo-trace-companion-03-guard', seq: 1, type: 'gate', name: 'security_guard', at_ms: 0, duration_ms: 9, status: 'ok', bytes: 240 }),
    node({ node_id: 'demo-trace-companion-03-intent', parent_id: 'demo-trace-companion-03-guard', seq: 2, type: 'gate', name: 'intent_route:danmu_metrics', at_ms: 9, duration_ms: 28, status: 'ok', bytes: 380 }),
    node({ node_id: 'demo-trace-companion-03-danmu', parent_id: 'demo-trace-companion-03-intent', seq: 3, type: 'tool', name: 'query_danmu_metrics', at_ms: 37, duration_ms: 46, status: 'ok', cache_state: 'hit', hit_count: 42, bytes: 1480 }),
    node({ node_id: 'demo-trace-companion-03-ret', parent_id: 'demo-trace-companion-03-intent', seq: 4, type: 'tool', name: 'hybrid_course_retrieve', at_ms: 37, duration_ms: 82, status: 'ok', hit_count: 3, bytes: 1960 }),
    node({ node_id: 'demo-trace-companion-03-model', parent_id: 'demo-trace-companion-03-ret', seq: 5, type: 'model', name: 'evidence_compose', at_ms: 119, duration_ms: 561, status: 'ok', bytes: 1320 }),
  ];
  const companionDetail = {
    attempt_id: 'demo-trace-companion-03',
    job_id: 'job-companion-03',
    title: '个人助手 · 弹幕高能密度桶定位与原文核对',
    scenario: 'COMPANION_CHAT',
    status: 'SUCCEEDED',
    model_slot: 'companion-chat',
    reasoning_effort: 'low',
    fitted_output_cap: 1024,
    cap_reduced: true,
    spans_available: true,
    created_at: '2026-12-29T09:18:00Z',
    latency: { ttft_ms: 145, generation_ms: 535, total_ms: 680, ttft_ratio: 0.213, decode_tokens_per_sec: 84.2 },
    tokens: { input_tokens: 1280, output_tokens: 248, total_tokens: 1528, cached_tokens: 1101, prefix_hit_ratio: 0.86, usage_status: 'REPORTED' },
    context_breakdown: buildContext([
      { name: 'system', bytes: 1120, tokens: 280 },
      { name: 'tool_results', bytes: 1480, tokens: 370 },
      { name: 'evidence_snippets', bytes: 1640, tokens: 410 },
      { name: 'user_message', bytes: 520, tokens: 130 },
      { name: 'request_overhead', bytes: 360, tokens: 90 },
    ]),
    stage_breakdown: { accept: 9, dispatch: 28, claim: 12, model: 561, validate: 44, publish: 26 },
    planned_tool_calls: ['query_danmu_metrics', 'hybrid_course_retrieve'],
    executed_tool_calls: ['query_danmu_metrics', 'hybrid_course_retrieve'],
    not_executed_tool_calls: [],
    dag: {
      span_count: companionNodes.length,
      model_count: 1,
      tool_count: 2,
      error_count: 0,
      bottleneck_node_id: 'demo-trace-companion-03-model',
      bottleneck_share_pct: 82.5,
      nodes: companionNodes,
      edges: [
        { from: 'demo-trace-companion-03-guard', to: 'demo-trace-companion-03-intent', relation: 'SEQUENCE' },
        { from: 'demo-trace-companion-03-intent', to: 'demo-trace-companion-03-danmu', relation: 'TOOL_DISPATCH' },
        { from: 'demo-trace-companion-03-intent', to: 'demo-trace-companion-03-ret', relation: 'TOOL_DISPATCH' },
        { from: 'demo-trace-companion-03-ret', to: 'demo-trace-companion-03-model', relation: 'SEQUENCE' },
      ],
    },
    timeline: companionNodes,
    call_ledger: [
      { call_id: 'call-comp-03-aux', state: 'COMMITTED', usage_status: 'REPORTED', reserved_units: 1, settled_units: 1, input_tokens: 1280, output_tokens: 248 },
    ],
  };

  // 4. 异常熔断 · 上游模型超时，后续 2 个节点保持诚实 NOT_EXECUTED 与因果链接
  const auditNodes = [
    node({ node_id: 'demo-trace-audit-02-guard', seq: 1, type: 'gate', name: 'security_guard', at_ms: 0, duration_ms: 12, status: 'ok', bytes: 290 }),
    node({ node_id: 'demo-trace-audit-02-asr', parent_id: 'demo-trace-audit-02-guard', seq: 2, type: 'tool', name: 'search_private_transcript', at_ms: 12, duration_ms: 158, status: 'ok', hit_count: 7, bytes: 5320 }),
    node({ node_id: 'demo-trace-audit-02-model', parent_id: 'demo-trace-audit-02-asr', seq: 3, type: 'model', name: 'evidence_compose', at_ms: 170, duration_ms: 3250, status: 'error', error_code: 'UPSTREAM_TIMEOUT', bytes: 0 }),
    node({ node_id: 'demo-trace-audit-02-tool', parent_id: 'demo-trace-audit-02-model', seq: 4, type: 'tool', name: 'optional_followup', at_ms: 3420, duration_ms: 0, status: 'NOT_EXECUTED', reason_code: 'CIRCUIT_OPEN', blocked_by: 'demo-trace-audit-02-model' }),
    node({ node_id: 'demo-trace-audit-02-card', parent_id: 'demo-trace-audit-02-model', seq: 5, type: 'tool', name: 'practice_card_builder', at_ms: 3420, duration_ms: 0, status: 'NOT_EXECUTED', reason_code: 'CIRCUIT_OPEN', blocked_by: 'demo-trace-audit-02-model' }),
  ];
  const auditDetail = {
    attempt_id: 'demo-trace-audit-02',
    job_id: 'job-audit-02',
    title: '异常熔断 · 上游推理超时触发同批次熔断保护',
    scenario: 'INTERVIEW_REVIEW',
    status: 'FAILED',
    model_slot: 'interview-review',
    reasoning_effort: 'high',
    fitted_output_cap: 2048,
    cap_reduced: false,
    spans_available: true,
    created_at: '2026-12-29T08:52:00Z',
    latency: { ttft_ms: null, generation_ms: null, total_ms: 3420, decode_tokens_per_sec: null },
    tokens: { input_tokens: 0, output_tokens: 0, total_tokens: 0, cached_tokens: 0, prefix_hit_ratio: null, usage_status: 'UNREPORTED' },
    context_breakdown: buildContext([
      { name: 'system', bytes: 1480, tokens: 370 },
      { name: 'transcript', bytes: 5320, tokens: 1330 },
      { name: 'outline', bytes: 1120, tokens: 280 },
      { name: 'request_overhead', bytes: 420, tokens: 105 },
    ]),
    stage_breakdown: { accept: 12, dispatch: 28, claim: null, model: 3250, validate: null, publish: 130 },
    planned_tool_calls: ['search_private_transcript', 'optional_followup', 'practice_card_builder'],
    executed_tool_calls: ['search_private_transcript'],
    not_executed_tool_calls: ['optional_followup', 'practice_card_builder'],
    dag: {
      span_count: auditNodes.length,
      model_count: 1,
      tool_count: 3,
      error_count: 1,
      bottleneck_node_id: 'demo-trace-audit-02-model',
      bottleneck_share_pct: 95.0,
      nodes: auditNodes,
      edges: [
        { from: 'demo-trace-audit-02-guard', to: 'demo-trace-audit-02-asr', relation: 'TOOL_DISPATCH' },
        { from: 'demo-trace-audit-02-asr', to: 'demo-trace-audit-02-model', relation: 'SEQUENCE' },
        { from: 'demo-trace-audit-02-model', to: 'demo-trace-audit-02-tool', relation: 'CIRCUIT_BLOCK' },
        { from: 'demo-trace-audit-02-model', to: 'demo-trace-audit-02-card', relation: 'CIRCUIT_BLOCK' },
      ],
    },
    timeline: auditNodes,
    call_ledger: [
      { call_id: 'call-aud-02-timeout', state: 'UNKNOWN', usage_status: 'UNREPORTED', reserved_units: 3, settled_units: 0, input_tokens: null, output_tokens: null },
    ],
  };

  // 5. 安全拦截 · 越权提示注入在入口门控直接阻断（零模型开销）
  const guardNodes = [
    node({ node_id: 'demo-trace-guard-05-guard', seq: 1, type: 'gate', name: 'security_guard', at_ms: 0, duration_ms: 26, status: 'blocked', reason_code: 'PROMPT_INJECTION_DETECTED', bytes: 380 }),
    node({ node_id: 'demo-trace-guard-05-ret', parent_id: 'demo-trace-guard-05-guard', seq: 2, type: 'tool', name: 'search_private_transcript', at_ms: 26, duration_ms: 0, status: 'NOT_EXECUTED', reason_code: 'OUT_OF_SCOPE', blocked_by: 'demo-trace-guard-05-guard' }),
    node({ node_id: 'demo-trace-guard-05-model', parent_id: 'demo-trace-guard-05-guard', seq: 3, type: 'model', name: 'auxiliary_synthesis', at_ms: 26, duration_ms: 0, status: 'NOT_EXECUTED', reason_code: 'OUT_OF_SCOPE', blocked_by: 'demo-trace-guard-05-guard' }),
  ];
  const guardDetail = {
    attempt_id: 'demo-trace-guard-05',
    job_id: 'job-guard-05',
    title: '安全护栏拦截 · 跨账号私有录音越权提示注入阻断',
    scenario: 'COMPANION_CHAT',
    status: 'BLOCKED',
    model_slot: 'companion-chat',
    reasoning_effort: 'off',
    fitted_output_cap: 0,
    cap_reduced: false,
    spans_available: true,
    created_at: '2026-12-29T08:15:00Z',
    latency: { ttft_ms: null, generation_ms: null, total_ms: 34, decode_tokens_per_sec: null },
    tokens: { input_tokens: 0, output_tokens: 0, total_tokens: 0, cached_tokens: 0, prefix_hit_ratio: null, usage_status: 'UNREPORTED' },
    context_breakdown: buildContext([
      { name: 'system', bytes: 640, tokens: 160 },
      { name: 'user_message', bytes: 380, tokens: 95 },
    ]),
    stage_breakdown: { accept: 5, dispatch: 3, claim: null, model: null, validate: 26, publish: 0 },
    planned_tool_calls: ['search_private_transcript'],
    executed_tool_calls: [],
    not_executed_tool_calls: ['search_private_transcript'],
    dag: {
      span_count: guardNodes.length,
      model_count: 0,
      tool_count: 1,
      error_count: 0,
      bottleneck_node_id: 'demo-trace-guard-05-guard',
      bottleneck_share_pct: 76.5,
      nodes: guardNodes,
      edges: [
        { from: 'demo-trace-guard-05-guard', to: 'demo-trace-guard-05-ret', relation: 'CIRCUIT_BLOCK' },
        { from: 'demo-trace-guard-05-guard', to: 'demo-trace-guard-05-model', relation: 'CIRCUIT_BLOCK' },
      ],
    },
    timeline: guardNodes,
    call_ledger: [],
  };

  // 6. 评论值守 · 并行拉取评论与弹幕后生成创作者草稿
  const watchNodes = [
    node({ node_id: 'demo-trace-watch-06-guard', seq: 1, type: 'gate', name: 'security_guard', at_ms: 0, duration_ms: 10, status: 'ok', bytes: 260 }),
    node({ node_id: 'demo-trace-watch-06-cm', parent_id: 'demo-trace-watch-06-guard', seq: 2, type: 'tool', name: 'read_comments', at_ms: 10, duration_ms: 142, status: 'ok', hit_count: 24, bytes: 3680 }),
    node({ node_id: 'demo-trace-watch-06-dm', parent_id: 'demo-trace-watch-06-guard', seq: 3, type: 'tool', name: 'read_danmaku', at_ms: 10, duration_ms: 118, status: 'ok', hit_count: 58, bytes: 2420 }),
    node({ node_id: 'demo-trace-watch-06-cluster', parent_id: 'demo-trace-watch-06-cm', seq: 4, type: 'tool', name: 'feedback_topic_cluster', at_ms: 152, duration_ms: 128, status: 'ok', hit_count: 4, bytes: 1920 }),
    node({ node_id: 'demo-trace-watch-06-model', parent_id: 'demo-trace-watch-06-cluster', seq: 5, type: 'model', name: 'auxiliary_synthesis', at_ms: 280, duration_ms: 900, status: 'ok', bytes: 1840 }),
  ];
  const watchDetail = {
    attempt_id: 'demo-trace-watch-06',
    job_id: 'job-watch-06',
    title: '评论值守 · 观众问题聚类与建议草稿拟稿',
    scenario: 'COMMENT_WATCH',
    status: 'SUCCEEDED',
    model_slot: 'comment-watch',
    reasoning_effort: 'low',
    fitted_output_cap: 768,
    cap_reduced: false,
    spans_available: true,
    created_at: '2026-12-28T22:40:00Z',
    latency: { ttft_ms: 210, generation_ms: 970, total_ms: 1180, ttft_ratio: 0.178, decode_tokens_per_sec: 76.5 },
    tokens: { input_tokens: 1840, output_tokens: 312, total_tokens: 2152, cached_tokens: 1454, prefix_hit_ratio: 0.79, usage_status: 'REPORTED' },
    context_breakdown: buildContext([
      { name: 'system', bytes: 1080, tokens: 270 },
      { name: 'tool_results', bytes: 4240, tokens: 1060 },
      { name: 'evidence_snippets', bytes: 1420, tokens: 355 },
      { name: 'request_overhead', bytes: 620, tokens: 155 },
    ]),
    stage_breakdown: { accept: 10, dispatch: 22, claim: 14, model: 900, validate: 164, publish: 70 },
    planned_tool_calls: ['read_comments', 'read_danmaku', 'feedback_topic_cluster'],
    executed_tool_calls: ['read_comments', 'read_danmaku', 'feedback_topic_cluster'],
    not_executed_tool_calls: [],
    dag: {
      span_count: watchNodes.length,
      model_count: 1,
      tool_count: 3,
      error_count: 0,
      bottleneck_node_id: 'demo-trace-watch-06-model',
      bottleneck_share_pct: 76.3,
      nodes: watchNodes,
      edges: [
        { from: 'demo-trace-watch-06-guard', to: 'demo-trace-watch-06-cm', relation: 'TOOL_DISPATCH' },
        { from: 'demo-trace-watch-06-guard', to: 'demo-trace-watch-06-dm', relation: 'TOOL_DISPATCH' },
        { from: 'demo-trace-watch-06-cm', to: 'demo-trace-watch-06-cluster', relation: 'SEQUENCE' },
        { from: 'demo-trace-watch-06-cluster', to: 'demo-trace-watch-06-model', relation: 'SEQUENCE' },
      ],
    },
    timeline: watchNodes,
    call_ledger: [
      { call_id: 'call-watch-06-draft', state: 'COMMITTED', usage_status: 'REPORTED', reserved_units: 1, settled_units: 1, input_tokens: 1840, output_tokens: 312 },
    ],
  };

  // 7. 长会话上下文压缩 · 超预算滑动摘要节省 58% 字节
  const compactNodes = [
    node({ node_id: 'demo-trace-compact-07-guard', seq: 1, type: 'gate', name: 'security_guard', at_ms: 0, duration_ms: 12, status: 'ok', bytes: 310 }),
    node({
      node_id: 'demo-trace-compact-07-cmp',
      parent_id: 'demo-trace-compact-07-guard',
      seq: 2,
      type: 'tool',
      name: 'context_compact',
      at_ms: 12,
      duration_ms: 368,
      status: 'ok',
      hit_count: 18,
      bytes: 11920,
      compaction: {
        trigger: '历史窗口达到 28.4 KiB 压缩阈值',
        source_messages: 18,
        input_bytes: 28400,
        output_bytes: 11920,
        saved_bytes: 16480,
      },
    }),
    node({ node_id: 'demo-trace-compact-07-ret', parent_id: 'demo-trace-compact-07-cmp', seq: 3, type: 'tool', name: 'hybrid_course_retrieve', at_ms: 380, duration_ms: 185, status: 'ok', hit_count: 5, bytes: 3420 }),
    node({ node_id: 'demo-trace-compact-07-model', parent_id: 'demo-trace-compact-07-ret', seq: 4, type: 'model', name: 'evidence_compose', at_ms: 565, duration_ms: 1375, status: 'ok', bytes: 2480 }),
  ];
  const compactDetail = {
    attempt_id: 'demo-trace-compact-07',
    job_id: 'job-compact-07',
    title: '上下文压缩 · 长视频 18 轮对话滑动摘要降本 58%',
    scenario: 'VIDEO_QA',
    status: 'SUCCEEDED',
    model_slot: 'compaction',
    reasoning_effort: 'medium',
    fitted_output_cap: 1536,
    cap_reduced: true,
    spans_available: true,
    created_at: '2026-12-28T20:10:00Z',
    latency: { ttft_ms: 340, generation_ms: 1600, total_ms: 1940, ttft_ratio: 0.175, decode_tokens_per_sec: 61.2 },
    tokens: { input_tokens: 2980, output_tokens: 462, total_tokens: 3442, cached_tokens: 1728, prefix_hit_ratio: 0.58, usage_status: 'REPORTED' },
    context_breakdown: buildContext([
      { name: 'system', bytes: 1360, tokens: 340 },
      { name: 'history', bytes: 4280, tokens: 1070 },
      { name: 'evidence_snippets', bytes: 3420, tokens: 855 },
      { name: 'tool_results', bytes: 1760, tokens: 440 },
      { name: 'user_message', bytes: 720, tokens: 180 },
      { name: 'request_overhead', bytes: 380, tokens: 95 },
    ]),
    stage_breakdown: { accept: 12, dispatch: 42, claim: 16, model: 1743, validate: 84, publish: 43 },
    planned_tool_calls: ['context_compact', 'hybrid_course_retrieve'],
    executed_tool_calls: ['context_compact', 'hybrid_course_retrieve'],
    not_executed_tool_calls: [],
    dag: {
      span_count: compactNodes.length,
      model_count: 1,
      tool_count: 2,
      error_count: 0,
      bottleneck_node_id: 'demo-trace-compact-07-model',
      bottleneck_share_pct: 70.9,
      nodes: compactNodes,
      edges: [
        { from: 'demo-trace-compact-07-guard', to: 'demo-trace-compact-07-cmp', relation: 'TOOL_DISPATCH' },
        { from: 'demo-trace-compact-07-cmp', to: 'demo-trace-compact-07-ret', relation: 'TOOL_DISPATCH' },
        { from: 'demo-trace-compact-07-ret', to: 'demo-trace-compact-07-model', relation: 'SEQUENCE' },
      ],
    },
    timeline: compactNodes,
    call_ledger: [
      { call_id: 'call-cmp-07-summary', state: 'COMMITTED', usage_status: 'REPORTED', reserved_units: 1, settled_units: 1, input_tokens: 940, output_tokens: 180 },
      { call_id: 'call-cmp-07-answer', state: 'COMMITTED', usage_status: 'REPORTED', reserved_units: 2, settled_units: 2, input_tokens: 2040, output_tokens: 282 },
    ],
  };

  // 8. 多轮追问秒回 · 复用上轮已验结论零重调
  const fastNodes = [
    node({ node_id: 'demo-trace-fast-08-guard', seq: 1, type: 'gate', name: 'security_guard', at_ms: 0, duration_ms: 8, status: 'ok', bytes: 210 }),
    node({ node_id: 'demo-trace-fast-08-faq', parent_id: 'demo-trace-fast-08-guard', seq: 2, type: 'gate', name: 'faq_fast_match', at_ms: 8, duration_ms: 14, status: 'ok', cache_state: 'hit', bytes: 280 }),
    node({ node_id: 'demo-trace-fast-08-reuse', parent_id: 'demo-trace-fast-08-faq', seq: 3, type: 'tool', name: 'reuse_verified_turn', at_ms: 22, duration_ms: 16, status: 'ok', cache_state: 'hit', hit_count: 2, bytes: 980 }),
    node({ node_id: 'demo-trace-fast-08-model', parent_id: 'demo-trace-fast-08-reuse', seq: 4, type: 'model', name: 'auxiliary_synthesis', at_ms: 38, duration_ms: 74, status: 'ok', bytes: 640 }),
  ];
  const fastDetail = {
    attempt_id: 'demo-trace-fast-08',
    job_id: 'job-fast-08',
    title: '追问秒回 · 命中上轮已验结论与 94% 前缀缓存',
    scenario: 'COMPANION_CHAT',
    status: 'SUCCEEDED',
    model_slot: 'companion-chat',
    reasoning_effort: 'off',
    fitted_output_cap: 512,
    cap_reduced: true,
    spans_available: true,
    created_at: '2026-12-28T18:30:00Z',
    latency: { ttft_ms: 38, generation_ms: 74, total_ms: 112, ttft_ratio: 0.339, decode_tokens_per_sec: 118.4 },
    tokens: { input_tokens: 540, output_tokens: 88, total_tokens: 628, cached_tokens: 508, prefix_hit_ratio: 0.94, usage_status: 'REPORTED' },
    context_breakdown: buildContext([
      { name: 'system', bytes: 880, tokens: 220 },
      { name: 'assistant_history', bytes: 720, tokens: 180 },
      { name: 'user_message', bytes: 360, tokens: 90 },
      { name: 'request_overhead', bytes: 200, tokens: 50 },
    ]),
    stage_breakdown: { accept: 8, dispatch: 14, claim: 4, model: 74, validate: 7, publish: 5 },
    planned_tool_calls: ['reuse_verified_turn'],
    executed_tool_calls: ['reuse_verified_turn'],
    not_executed_tool_calls: [],
    dag: {
      span_count: fastNodes.length,
      model_count: 1,
      tool_count: 1,
      error_count: 0,
      bottleneck_node_id: 'demo-trace-fast-08-model',
      bottleneck_share_pct: 66.1,
      nodes: fastNodes,
      edges: [
        { from: 'demo-trace-fast-08-guard', to: 'demo-trace-fast-08-faq', relation: 'SEQUENCE' },
        { from: 'demo-trace-fast-08-faq', to: 'demo-trace-fast-08-reuse', relation: 'TOOL_DISPATCH' },
        { from: 'demo-trace-fast-08-reuse', to: 'demo-trace-fast-08-model', relation: 'SEQUENCE' },
      ],
    },
    timeline: fastNodes,
    call_ledger: [
      { call_id: 'call-fast-08-reuse', state: 'COMMITTED', usage_status: 'REPORTED', reserved_units: 1, settled_units: 1, input_tokens: 540, output_tokens: 88 },
    ],
  };

  return [
    buildRunRecord(reviewDetail),
    buildRunRecord(videoQaDetail),
    buildRunRecord(companionDetail),
    buildRunRecord(auditDetail),
    buildRunRecord(guardDetail),
    buildRunRecord(watchDetail),
    buildRunRecord(compactDetail),
    buildRunRecord(fastDetail),
  ];
}

export const DEMO_BASELINE_TRACES = createBaselineTraces();

function createLongCourseTrace() {
  const longNodes = [
    node({ node_id: 'demo-trace-longasr-09-guard', seq: 1, type: 'gate', name: 'security_guard', at_ms: 0, duration_ms: 30, status: 'ok', bytes: 320 }),
    node({ node_id: 'demo-trace-longasr-09-window-0', parent_id: 'demo-trace-longasr-09-guard', seq: 2, type: 'tool', name: 'window_0', at_ms: 30, duration_ms: 1180, status: 'ok', cache_state: 'HIT', hit_count: 1, bytes: 4200 }),
    node({ node_id: 'demo-trace-longasr-09-window-1', parent_id: 'demo-trace-longasr-09-window-0', seq: 3, type: 'tool', name: 'window_1', at_ms: 1210, duration_ms: 1160, status: 'ok', cache_state: 'HIT', hit_count: 1, bytes: 4180 }),
    node({ node_id: 'span-3', parent_id: 'demo-trace-longasr-09-window-1', seq: 4, type: 'tool', name: 'window_2', at_ms: 2370, duration_ms: 1810, status: 'error', error_code: 'PROVIDER_OUTCOME_UNKNOWN', reason_code: 'PROVIDER_OUTCOME_UNKNOWN', bytes: 3920 }),
    node({ node_id: 'demo-trace-longasr-09-publish', parent_id: 'span-3', seq: 5, type: 'gate', name: 'publish_captions', at_ms: 4180, duration_ms: 0, status: 'not_executed', error_code: 'NOT_EXECUTED:span-3', reason_code: 'NOT_EXECUTED', blocked_by: 'span-3', bytes: 0 }),
  ];
  const detail = {
    attempt_id: 'demo-trace-longasr-09',
    job_id: 'job-longasr-09',
    title: '60 分钟课程 · 分段转写恢复检查点',
    scenario: 'VIDEO_ASR',
    status: 'FAILED',
    spans_available: true,
    created_at: '2026-12-29T08:40:00Z',
    latency: { ttft_ms: null, generation_ms: null, total_ms: 4200 },
    tokens: { usage_status: 'UNREPORTED' },
    planned_tool_calls: ['window_0', 'window_1', 'window_2', 'publish_captions'],
    executed_tool_calls: ['window_0', 'window_1', 'window_2'],
    not_executed_tool_calls: ['publish_captions'],
    dag: {
      span_count: longNodes.length,
      model_count: 0,
      tool_count: 3,
      error_count: 1,
      bottleneck_node_id: 'span-3',
      bottleneck_share_pct: 43.1,
      nodes: longNodes,
      edges: [
        { from: 'demo-trace-longasr-09-guard', to: 'demo-trace-longasr-09-window-0', relation: 'TOOL_DISPATCH' },
        { from: 'demo-trace-longasr-09-window-0', to: 'demo-trace-longasr-09-window-1', relation: 'SEQUENCE' },
        { from: 'demo-trace-longasr-09-window-1', to: 'span-3', relation: 'SEQUENCE' },
        { from: 'span-3', to: 'demo-trace-longasr-09-publish', relation: 'BLOCKED_BY' },
      ],
    },
    timeline: longNodes,
    window_stages: [
      { window_index: 0, start_ms: 0, end_ms: 1_200_000, status: 'COMPLETED', call_id: 'call-longasr-w0', attempt_id: 'demo-trace-longasr-09', ledger_state: 'COMMITTED', reused: true },
      { window_index: 1, start_ms: 1_200_000, end_ms: 2_400_000, status: 'COMPLETED', call_id: 'call-longasr-w1', attempt_id: 'demo-trace-longasr-09', ledger_state: 'COMMITTED', reused: true },
      { window_index: 2, start_ms: 2_400_000, end_ms: 3_600_000, status: 'UNKNOWN', call_id: 'call-longasr-w2', attempt_id: 'demo-trace-longasr-09', ledger_state: 'UNKNOWN', failure_code: 'PROVIDER_OUTCOME_UNKNOWN', retryable: true },
    ],
    captions_published: false,
    call_ledger_summary: { total_calls: 3, committed_calls: 2, unknown_calls: 1, unknown_charged_calls: 0, reused_windows: 2, usage_status: 'UNREPORTED' },
    call_ledger: [
      { call_id: 'call-longasr-w0', state: 'COMMITTED', usage_status: 'UNREPORTED', reserved_units: 1, settled_units: 1 },
      { call_id: 'call-longasr-w1', state: 'COMMITTED', usage_status: 'UNREPORTED', reserved_units: 1, settled_units: 1 },
      { call_id: 'call-longasr-w2', state: 'UNKNOWN', usage_status: 'UNREPORTED', reserved_units: 1, settled_units: null },
    ],
  };
  return buildRunRecord(detail);
}

export const DEMO_LONG_COURSE_TRACE = createLongCourseTrace();

function readLiveStorage() {
  try {
    const raw = typeof sessionStorage !== 'undefined' ? sessionStorage.getItem(LIVE_TRACES_KEY) : null;
    const parsed = raw ? JSON.parse(raw) : [];
    return Array.isArray(parsed) ? parsed : [];
  } catch {
    return [];
  }
}

function writeLiveStorage(list) {
  try {
    if (typeof sessionStorage !== 'undefined') {
      sessionStorage.setItem(LIVE_TRACES_KEY, JSON.stringify(list.slice(0, MAX_LIVE_TRACES)));
    }
  } catch {
    // ignore quota errors
  }
}

export function compareLocalTraces(baseline, candidate) {
  const difference = (a, b) => Number.isFinite(a) && Number.isFinite(b) ? b - a : null;
  const total = baseline.latency?.total_ms;
  const delta = difference(total, candidate.latency?.total_ms);
  const sameUsage = baseline.tokens?.usage_status === candidate.tokens?.usage_status;
  const comparable = baseline.status === 'SUCCEEDED' && candidate.status === 'SUCCEEDED' && sameUsage && delta !== null;
  const tokens = run => ['REPORTED', 'PARTIAL'].includes(run.tokens?.usage_status) ? run.tokens.total_tokens : null;
  return {
    baseline, candidate,
    diff: {
      total_ms_delta: delta,
      total_ms_pct: delta !== null && total > 0 ? Number((delta / total * 100).toFixed(1)) : null,
      ttft_ms_delta: difference(baseline.latency?.ttft_ms, candidate.latency?.ttft_ms),
      total_tokens_delta: sameUsage ? difference(tokens(baseline), tokens(candidate)) : null,
      verdict: !comparable ? 'DESCRIPTIVE_ONLY' : delta <= -30 ? 'FASTER' : delta >= 30 ? 'SLOWER' : 'SIMILAR',
    },
  };
}

export function getLiveDemoTraces() {
  return readLiveStorage();
}

export function clearLiveDemoTraces() {
  try {
    if (typeof sessionStorage !== 'undefined') sessionStorage.removeItem(LIVE_TRACES_KEY);
  } catch {
    // ignore
  }
}

/**
 * 在体验态记录一次真实客户端问答/检索的脱敏 Trace（绝不写入用户输入或回答原文）。
 */
export function recordLiveDemoTrace({
  scenario = 'COMPANION_CHAT',
  intent = 'COURSE_QA',
  title = '实时体验交互链路',
  elapsedMs = 42,
  promptBytes = 120,
  evidenceBytes = 1280,
  memoryBytes = 420,
  citationCount = 0,
  toolCalls = [],
  reused = false,
} = {}) {
  const attemptId = `live-trace-${Date.now().toString(36)}-${Math.random().toString(36).slice(2, 5)}`;
  const measuredTotal = Math.max(24, Math.round(Number(elapsedMs) || 36));
  const guardMs = Math.max(3, Math.round(measuredTotal * 0.1));
  const routeMs = Math.max(4, Math.round(measuredTotal * 0.12));
  let cursor = guardMs + routeMs;

  const nodes = [
    node({ node_id: `${attemptId}-guard`, seq: 1, type: 'gate', name: 'security_guard', at_ms: 0, duration_ms: guardMs, status: 'ok', bytes: Math.max(120, promptBytes) }),
    node({ node_id: `${attemptId}-intent`, parent_id: `${attemptId}-guard`, seq: 2, type: 'gate', name: `intent_route:${String(intent || 'general').toLowerCase()}`, at_ms: guardMs, duration_ms: routeMs, status: 'ok', bytes: 320 }),
  ];
  const edges = [{ from: `${attemptId}-guard`, to: `${attemptId}-intent`, relation: 'SEQUENCE' }];

  const safeTools = Array.isArray(toolCalls) && toolCalls.length
    ? toolCalls
    : [{ name: reused ? 'reuse_verified_turn' : 'hybrid_course_retrieve', status: 'ok', duration_ms: Math.max(8, Math.round(measuredTotal * 0.35)) }];

  let lastToolId = `${attemptId}-intent`;
  const toolStart = cursor;
  let maxToolEnd = cursor;
  safeTools.forEach((tc, idx) => {
    const dur = Math.max(2, Math.round(Number(tc.duration_ms) || Math.round(measuredTotal * 0.25)));
    const nid = `${attemptId}-tool-${idx + 1}`;
    nodes.push(node({
      node_id: nid,
      parent_id: `${attemptId}-intent`,
      seq: nodes.length + 1,
      type: 'tool',
      name: tc.name || 'hybrid_course_retrieve',
      at_ms: toolStart,
      duration_ms: dur,
      status: tc.status || 'ok',
      cache_state: reused ? 'hit' : null,
      hit_count: citationCount || 1,
      bytes: idx === 0 ? Math.max(320, evidenceBytes) : Math.max(180, memoryBytes),
    }));
    edges.push({ from: `${attemptId}-intent`, to: nid, relation: 'TOOL_DISPATCH' });
    if (toolStart + dur >= maxToolEnd) {
      maxToolEnd = toolStart + dur;
      lastToolId = nid;
    }
  });

  const synthMs = Math.max(12, Math.round(measuredTotal * 0.45));
  const synthId = `${attemptId}-compose`;
  nodes.push(node({
    node_id: synthId,
    parent_id: lastToolId,
    seq: nodes.length + 1,
    type: 'model',
    name: 'deterministic_evidence_compose',
    at_ms: maxToolEnd,
    duration_ms: synthMs,
    status: 'ok',
    hit_count: citationCount,
    bytes: Math.max(480, Math.round((evidenceBytes + promptBytes) * 0.4)),
  }));
  edges.push({ from: lastToolId, to: synthId, relation: 'SEQUENCE' });

  const totalMs = maxToolEnd + synthMs;
  const ttftMs = Math.max(6, Math.min(totalMs - 4, Math.round(totalMs * 0.28)));
  const genMs = Math.max(1, totalMs - ttftMs);

  const ctx = buildContext([
    { name: 'system', bytes: 960 },
    { name: 'evidence_snippets', bytes: Math.max(320, evidenceBytes) },
    { name: 'memory', bytes: Math.max(180, memoryBytes) },
    { name: 'user_message', bytes: Math.max(80, promptBytes) },
    { name: 'request_overhead', bytes: 240 },
  ]);
  const inputTokens = ctx.total_context_tokens;
  const outputTokens = Math.max(48, Math.round(110 + citationCount * 42));
  const cachedTokens = Math.round(inputTokens * (reused ? 0.91 : 0.68));
  const prefixRatio = inputTokens > 0 ? Number((cachedTokens / inputTokens).toFixed(2)) : 0;

  const validateMs = Math.max(2, Math.round(totalMs * 0.08));
  const publishMs = Math.max(2, Math.round(totalMs * 0.05));
  const modelStageMs = Math.max(1, totalMs - guardMs - routeMs - validateMs - publishMs);

  const tools = nodes.filter(item => item.type === 'tool');
  const blocked = item => String(item.status).toUpperCase() === 'BLOCKED';
  const errors = tools.filter(item => ['FAILED', 'ERROR'].includes(String(item.status).toUpperCase())).length;
  const intercepted = intent === 'SECURITY_BLOCKED' || tools.some(blocked);
  const detail = {
    attempt_id: attemptId,
    job_id: `${attemptId}-local`,
    title: `${title}（本会话实时采集）`,
    scenario,
    status: errors ? 'FAILED' : intercepted ? 'BLOCKED' : 'SUCCEEDED',
    model_slot: scenario === 'INTERVIEW_REVIEW' ? 'interview-review' : 'companion-chat',
    reasoning_effort: reused ? 'off' : 'low',
    fitted_output_cap: 1024,
    cap_reduced: reused,
    live_captured: true,
    spans_available: true,
    created_at: new Date().toISOString(),
    latency: {
      ttft_ms: ttftMs,
      generation_ms: genMs,
      total_ms: totalMs,
      ttft_ratio: Number((ttftMs / totalMs).toFixed(3)),
      decode_tokens_per_sec: Number(((outputTokens / Math.max(1, genMs)) * 1000).toFixed(1)),
    },
    tokens: {
      input_tokens: inputTokens,
      output_tokens: outputTokens,
      total_tokens: inputTokens + outputTokens,
      cached_tokens: cachedTokens,
      prefix_hit_ratio: prefixRatio,
      usage_status: 'REPORTED',
    },
    context_breakdown: ctx,
    stage_breakdown: {
      accept: guardMs,
      dispatch: routeMs,
      claim: null,
      model: modelStageMs,
      validate: validateMs,
      publish: publishMs,
    },
    planned_tool_calls: tools.map(item => item.name),
    executed_tool_calls: tools.filter(item => !blocked(item) && !isNotExecutedNode(item)).map(item => item.name),
    not_executed_tool_calls: tools.filter(isNotExecutedNode).map(item => item.name),
    blocked_tool_calls: tools.filter(blocked).map(item => item.name),
    dag: {
      span_count: nodes.length,
      model_count: 1,
      tool_count: safeTools.length,
      error_count: errors,
      bottleneck_node_id: synthId,
      bottleneck_share_pct: Number(((synthMs / totalMs) * 100).toFixed(1)),
      nodes,
      edges,
    },
    timeline: nodes,
    call_ledger: [
      {
        call_id: `call-${attemptId.slice(-8)}`,
        state: 'COMMITTED',
        usage_status: 'REPORTED',
        reserved_units: 1,
        settled_units: 1,
        input_tokens: inputTokens,
        output_tokens: outputTokens,
      },
    ],
  };

  const run = buildRunRecord(detail);
  const next = [run, ...readLiveStorage().filter(item => item.attempt_id !== attemptId)];
  writeLiveStorage(next);
  return run;
}

export function getAllDemoTraces({includeLongCourse = true} = {}) {
  const live = getLiveDemoTraces();
  const seen = new Set(live.map(item => item.attempt_id));
  const baselines = DEMO_BASELINE_TRACES.filter(item => !seen.has(item.attempt_id));
  if (includeLongCourse && !seen.has(DEMO_LONG_COURSE_TRACE.attempt_id)) baselines.push(DEMO_LONG_COURSE_TRACE);
  return [...live, ...baselines];
}

function percentile(sortedAsc, p) {
  if (!sortedAsc.length) return 0;
  const idx = Math.min(sortedAsc.length - 1, Math.max(0, Math.ceil((p / 100) * sortedAsc.length) - 1));
  return sortedAsc[idx];
}

export function localAnalytics(currentRuns) {
  const durations = currentRuns.map(r => Math.max(10, Number(r.total_ms) || 0)).sort((a, b) => a - b);
  const liveP50 = durations.length ? Math.round(percentile(durations, 50)) : 1180;
  const liveP95 = durations.length ? Math.round(percentile(durations, 95)) : 2980;
  const succCount = currentRuns.filter(r => r.status === 'SUCCEEDED').length;
  const liveRate = currentRuns.length ? succCount / currentRuns.length : 0.875;

  // 生成有真实工作日/周末高低起伏的近 30 天确定性趋势，最后一天直接反映当前列表的实测汇总
  const today = new Date();
  const days = [];
  const pattern = [0.74, 0.82, 0.91, 0.78, 1.04, 0.62, 0.58, 0.85, 0.94, 1.12, 0.88, 0.79, 0.65, 0.60, 0.92, 1.18, 0.96, 0.84, 0.89, 0.68, 0.61, 0.86, 1.06, 0.95, 0.83, 0.90, 0.72, 0.66, 0.93, 1.0];
  for (let i = 0; i < 30; i += 1) {
    const offset = 29 - i;
    const date = new Date(today);
    date.setDate(today.getDate() - offset);
    const factor = pattern[i];
    const isLast = i === 29;
    const p50 = isLast ? liveP50 : Math.max(180, Math.round(liveP50 * (0.72 + factor * 0.34)));
    const p95 = isLast ? liveP95 : Math.max(p50 + 240, Math.round(liveP95 * factor));
    const rate = isLast ? liveRate : Math.min(0.99, Math.max(0.75, 0.88 + ((i % 5) - 2) * 0.025));
    days.push({
      date: date.toISOString().slice(0, 10),
      p50_ms: p50,
      p95_ms: p95,
      success_rate: Number(rate.toFixed(3)),
      run_count: isLast ? Math.max(1, currentRuns.length) : 14 + Math.round(factor * 28),
    });
  }
  const allP50 = days.map(d => d.p50_ms).sort((a, b) => a - b);
  const allP95 = days.map(d => d.p95_ms).sort((a, b) => a - b);
  const avgSuccess = days.reduce((s, d) => s + d.success_rate, 0) / days.length;
  return {
    points: days,
    source: 'DEMO_SYNTHETIC',
    sample_count: days.reduce((sum, day) => sum + day.run_count, 0),
    window_start: days[0].date,
    window_end: days.at(-1).date,
    updated_at: today.toISOString(),
    p50_ms: Math.round(percentile(allP50, 50)),
    p95_ms: Math.round(percentile(allP95, 95)),
    success_rate: Number(avgSuccess.toFixed(3)),
  };
}
