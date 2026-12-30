export const NOT_EXECUTED_REASONS = ['CIRCUIT_OPEN', 'BUDGET_EXHAUSTED', 'USER_CANCELLED', 'OUT_OF_SCOPE', 'NOT_EXECUTED'];

export const SCENARIO_LABELS = {
  INTERVIEW_REVIEW: '面试复盘',
  EVIDENCE_AUDIT: '证据核验',
  VIDEO_QA: '视频问答',
  VIDEO_ASR: '长课分段转写',
  COMMENT_WATCH: '评论值守',
  COMPANION_CHAT: '个人助手',
  TIMELINE_REPORT: '反馈汇总',
  REVIEW: '面试复盘',
  NARRATION: '视频精讲',
};

export function isNotExecutedNode(node) {
  return ['NOT_EXECUTED', 'SKIPPED'].includes(String(node?.status || '').toUpperCase());
}

export function normalizeTraceNode(node) {
  if (!node || typeof node !== 'object') return node;
  const skipped = String(node.status).toLowerCase() === 'skipped';
  const notExecuted = isNotExecutedNode(node);
  const [code, blocker] = typeof node.error_code === 'string' ? node.error_code.split(':', 2) : [];
  return {
    ...node,
    reason_code: node.reason_code || (notExecuted || blocker ? code : null) || (skipped ? 'OUT_OF_SCOPE' : null),
    blocked_by: node.blocked_by || blocker || null,
    ...(notExecuted ? {status: 'NOT_EXECUTED', duration_ms: 0} : {}),
    ...(skipped ? {legacy_status: 'skipped'} : {}),
  };
}

export function normalizeTraceDetail(detail) {
  if (!detail || typeof detail !== 'object') return detail;
  const normalizeList = list => Array.isArray(list) ? list.map(normalizeTraceNode) : list;
  const normalized = {
    ...detail,
    dag: detail.dag ? {...detail.dag, nodes: normalizeList(detail.dag.nodes)} : detail.dag,
    timeline: normalizeList(detail.timeline),
  };
  if (Array.isArray(detail.window_stages)) normalized.window_stages = sanitizeWindowStages(detail.window_stages);
  else delete normalized.window_stages;
  if (typeof detail.captions_published === 'boolean') normalized.captions_published = detail.captions_published;
  else delete normalized.captions_published;
  if (record(detail.call_ledger_summary)) normalized.call_ledger_summary = sanitizeCallLedgerSummary(detail.call_ledger_summary);
  else delete normalized.call_ledger_summary;
  return normalized;
}

const MAX_SPANS = 2000;
export const MAX_TRACE_FILE_BYTES = 2 * 1024 * 1024;
const record = value => value !== null && typeof value === 'object' && !Array.isArray(value);
const list = value => Array.isArray(value) ? value : [];
const identifier = value => typeof value === 'string' && /^[\p{L}\p{N}_.:@/-]+$/u.test(value) ? value.slice(0, 128) : undefined;
const structuredIdentifier = value => typeof value === 'string' && /^[A-Za-z0-9][A-Za-z0-9_.:@/-]{0,127}$/.test(value) ? value : undefined;
const WINDOW_STAGE_STATUSES = new Set(['PENDING', 'RUNNING', 'COMPLETED', 'FAILED', 'UNKNOWN', 'NOT_EXECUTED']);
const LEDGER_STATES = new Set(['PREPARED', 'DISPATCHING', 'RESULT_STAGED', 'COMMITTED', 'UNKNOWN', 'UNKNOWN_CHARGED', 'RELEASED', 'NOT_DISPATCHED']);
const USAGE_STATUSES = new Set(['REPORTED', 'PARTIAL', 'ESTIMATED', 'UNREPORTED', 'UNKNOWN']);
const nonNegativeInteger = value => Number.isInteger(value) && value >= 0 ? value : undefined;
const nonNegativeNumber = value => Number.isFinite(value) && value >= 0 ? value : undefined;
const enumValue = (value, allowed) => typeof value === 'string' && allowed.has(value) ? value : undefined;

export function sanitizeWindowStage(raw) {
  if (!record(raw)) return null;
  const out = {};
  const windowIndex = nonNegativeInteger(raw.window_index ?? raw.index);
  const startMs = nonNegativeNumber(raw.start_ms);
  const endMs = nonNegativeNumber(raw.end_ms);
  const status = enumValue(typeof raw.status === 'string' ? raw.status.toUpperCase() : raw.status, WINDOW_STAGE_STATUSES);
  if (windowIndex === undefined || startMs === undefined || endMs === undefined || endMs < startMs || !status) return null;
  out.window_index = windowIndex;
  out.start_ms = startMs;
  out.end_ms = endMs;
  out.status = status;
  for (const key of ['call_id', 'attempt_id', 'failure_code', 'blocked_by']) {
    const value = structuredIdentifier(raw[key]);
    if (value !== undefined) out[key] = value;
  }
  const ledgerState = enumValue(typeof raw.ledger_state === 'string' ? raw.ledger_state.toUpperCase() : raw.ledger_state, LEDGER_STATES);
  if (ledgerState) out.ledger_state = ledgerState;
  for (const key of ['retryable', 'reused']) {
    if (typeof raw[key] === 'boolean') out[key] = raw[key];
  }
  return out;
}

export function sanitizeWindowStages(raw) {
  return list(raw).map(sanitizeWindowStage).filter(Boolean);
}

export function sanitizeCallLedgerSummary(raw) {
  const out = {};
  for (const key of ['total_calls', 'committed_calls', 'unknown_calls', 'unknown_charged_calls', 'reused_windows']) {
    const value = nonNegativeInteger(raw?.[key]);
    if (value !== undefined) out[key] = value;
  }
  const usageStatus = enumValue(typeof raw?.usage_status === 'string' ? raw.usage_status.toUpperCase() : raw?.usage_status, USAGE_STATUSES);
  if (usageStatus) out.usage_status = usageStatus;
  return out;
}

function metadata(raw, identifiers, numbers = '', booleans = '') {
  const out = {};
  for (const [keys, accepts] of [[identifiers, identifier], [numbers, v => Number.isFinite(v) ? v : undefined], [booleans, v => typeof v === 'boolean' ? v : undefined]]) {
    for (const key of keys.split(' ').filter(Boolean)) {
      const value = raw?.[key];
      if (value === null) out[key] = null;
      else {
        const safe = accepts(value);
        if (safe !== undefined) out[key] = safe;
      }
    }
  }
  return out;
}

export function sanitizeImportedSpan(raw) {
  const span = metadata(raw, 'node_id span_id parent_id type name status error_code reason_code blocked_by cache_state legacy_status',
    'seq parent_seq at_ms duration_ms bytes hit_count');
  if (record(raw?.compaction)) {
    span.compaction = metadata(raw.compaction, 'trigger', 'source_messages input_bytes output_bytes saved_bytes');
  }
  return normalizeTraceNode(span);
}

export function sanitizeImportedTraceDetail(raw) {
  if (!record(raw)) return null;
  const detail = metadata(raw, 'attempt_id job_id scenario status created_at model_slot reasoning_effort', 'fitted_output_cap', 'cap_reduced spans_available live_captured');
  const structures = {
    latency: ['', 'total_ms ttft_ms generation_ms decode_tokens_per_sec'],
    tokens: ['usage_status', 'input_tokens output_tokens cached_tokens total_tokens prefix_hit_ratio'],
    stage_breakdown: ['', 'accept dispatch claim model validate publish'],
  };
  for (const [key, fields] of Object.entries(structures)) {
    if (record(raw[key])) detail[key] = metadata(raw[key], ...fields);
  }
  if (record(raw.context_breakdown)) {
    detail.context_breakdown = {
      ...metadata(raw.context_breakdown, '', 'total_context_tokens estimated_total_bytes budget_bytes'),
      segments: list(raw.context_breakdown.segments).map(s => metadata(s, 'name', 'tokens bytes estimated_bytes percent')),
    };
  }
  if (record(raw.dag)) {
    detail.dag = metadata(raw.dag, 'bottleneck_node_id', 'bottleneck_share_pct span_count model_count tool_count error_count skipped_count');
    if (Array.isArray(raw.dag.nodes)) detail.dag.nodes = raw.dag.nodes.map(sanitizeImportedSpan);
    if (Array.isArray(raw.dag.edges)) detail.dag.edges = raw.dag.edges.map(e => metadata(e, 'from to relation'));
  }
  if (Array.isArray(raw.timeline)) detail.timeline = raw.timeline.map(sanitizeImportedSpan);
  if (Array.isArray(raw.call_ledger)) {
    detail.call_ledger = raw.call_ledger.map(c => metadata(c, 'call_id state usage_status', 'reserved_units settled_units input_tokens output_tokens total_tokens'));
  }
  if (Array.isArray(raw.window_stages)) detail.window_stages = sanitizeWindowStages(raw.window_stages);
  if (typeof raw.captions_published === 'boolean') detail.captions_published = raw.captions_published;
  if (record(raw.call_ledger_summary)) detail.call_ledger_summary = sanitizeCallLedgerSummary(raw.call_ledger_summary);
  for (const key of ['planned_tool_calls', 'executed_tool_calls', 'not_executed_tool_calls']) {
    if (Array.isArray(raw[key])) detail[key] = raw[key].map(identifier).filter(Boolean);
  }
  if (record(raw.tool_plan)) {
    detail.tool_plan = Object.fromEntries(['planned', 'executed', 'not_executed'].filter(key => Array.isArray(raw.tool_plan[key]))
      .map(key => [key, raw.tool_plan[key].map(identifier).filter(Boolean)]));
  }
  return detail;
}

function validateSpans(rawSpans, allIds, edges = []) {
  const ids = new Map();
  const aliases = new Map();
  const bySeq = new Map();
  const spans = rawSpans.map((raw, index) => {
    if (!record(raw)) throw new Error('Span 格式无效');
    const span = sanitizeImportedSpan(raw);
    const seq = span.seq ?? index + 1;
    const id = span.node_id || span.span_id || ('span-' + seq);
    for (const alias of new Set([id, span.span_id].filter(Boolean))) {
      if (aliases.has(alias)) throw new Error('日志包含重复的 node_id / span_id');
      aliases.set(alias, id);
    }
    span.node_id = id;
    span.seq = seq;
    ids.set(id, span);
    bySeq.set(seq, id);
    allIds.add(id);
    if (allIds.size > MAX_SPANS) throw new Error('Span 数量不得超过 2000');
    return span;
  });
  const parents = new Map(spans.map(span => [span.node_id, new Set()]));
  for (const span of spans) {
    const parent = span.parent_id || bySeq.get(span.parent_seq);
    span.parent_id = aliases.get(parent) || parent || null;
    if (ids.has(span.parent_id)) parents.get(span.node_id).add(span.parent_id);
  }
  for (const edge of edges) {
    const from = aliases.get(edge?.from);
    const to = aliases.get(edge?.to);
    if (from && to) parents.get(to).add(from);
  }
  const visiting = new Set();
  const visited = new Set();
  function visit(id) {
    if (visiting.has(id)) throw new Error('日志包含父子环，无法导入');
    if (visited.has(id)) return;
    visiting.add(id);
    for (const parent of parents.get(id)) visit(parent);
    visiting.delete(id);
    visited.add(id);
  }
  for (const id of ids.keys()) visit(id);
  return spans;
}

export function parseImportedTrace(raw) {
  let standard;
  try { standard = JSON.parse(raw); } catch { /* A JSONL file is parsed line by line below. */ }
  const singleSpan = record(standard) && !standard.attempt_id && !standard.detail && (standard.kind === 'span' || Number.isFinite(standard.seq));
  if (standard !== undefined && !singleSpan) {
    const input = standard?.detail || standard;
    const dag = list(input?.dag?.nodes);
    const timeline = list(input?.timeline);
    if (Math.max(dag.length, timeline.length) > MAX_SPANS) throw new Error('Span 数量不得超过 2000');
    const ids = new Set();
    const detail = sanitizeImportedTraceDetail(input);
    if (!detail?.attempt_id) throw new Error('不支持的日志格式：请导入 Trace JSON 或脱敏 JSONL 文件');
    if (detail.dag?.nodes) detail.dag.nodes = validateSpans(dag, ids, detail.dag.edges);
    if (detail.timeline) detail.timeline = validateSpans(timeline, ids);
    return detail;
  }
  const lines = raw.split(/\r?\n/);
  if (lines.at(-1) === '') lines.pop();
  if (lines.length > 2500) throw new Error('JSONL 行数不得超过 2500');
  if (lines.some(line => line.length > 16384)) throw new Error('JSONL 单行长度不得超过 16384');
  let rows;
  try { rows = lines.filter(line => line.trim()).map(line => JSON.parse(line)); }
  catch { throw new Error('不支持的日志格式：请导入 Trace JSON 或脱敏 JSONL 文件'); }
  const meta = rows.find(row => row?.kind === 'meta');
  const rawSpans = rows.filter(row => row?.kind !== 'meta');
  if (!rawSpans.length) throw new Error('日志中没有 Span');
  if (rawSpans.length > MAX_SPANS) throw new Error('Span 数量不得超过 2000');
  const spans = validateSpans(rawSpans, new Set()).map(span => ({
    ...span, type: span.type || 'turn', name: span.name || span.type || 'span',
    at_ms: span.at_ms ?? 0, duration_ms: span.duration_ms ?? 0, status: span.status || 'ok',
  }));
  const errors = spans.filter(s => s.status === 'error').length;
  return {
    attempt_id: identifier(meta?.attempt_id) || ('imported-' + Date.now()),
    scenario: identifier(meta?.scenario) || 'IMPORTED_JSONL',
    status: errors ? 'FAILED' : 'SUCCEEDED',
    spans_available: true,
    created_at: new Date().toISOString(),
    latency: {total_ms: spans.reduce((max, s) => Math.max(max, s.at_ms + s.duration_ms), 0)},
    tokens: {usage_status: 'UNREPORTED'},
    dag: {
      span_count: spans.length, model_count: spans.filter(s => s.type === 'model').length,
      tool_count: spans.filter(s => s.type === 'tool').length, error_count: errors,
      nodes: spans,
      edges: spans.filter(s => s.parent_id).map(s => ({from: s.parent_id, to: s.node_id, relation: s.type === 'tool' ? 'TOOL_DISPATCH' : 'SEQUENCE'})),
    },
    timeline: spans,
  };
}
