<script setup>
import {computed, onMounted, onBeforeUnmount, ref, useId, watch} from 'vue';
import Icon from '../../Icon.vue';
import {getBasePrefix} from '../../router.js';
import ContextDonut from './ContextDonut.vue';
import LatencyDonut from './LatencyDonut.vue';
import TraceDagGraph from './TraceDagGraph.vue';
import {formatDateTime, formatStamp} from '../../lib/format.js';
import {apiJson} from '../shared/apiClient.js';
import {DEMO_LONG_COURSE_TRACE, compareLocalTraces, getAllDemoTraces, localAnalytics} from './liveDemoTraces.js';
import {formatWindowRange, ledgerStateLabel, windowStageIndex, windowStageLabel} from '../../lib/narration.js';
import {SCENARIO_LABELS, normalizeScenario, traceToolPlan, isNotExecutedNode, normalizeTraceDetail, sanitizeImportedTraceDetail, sanitizeImportedSpan, parseImportedTrace, MAX_TRACE_FILE_BYTES} from './trace-contract.js';

const props = defineProps({
  token: { type: String, default: '' },
  demoMode: { type: Boolean, default: false },
  initialAttemptId: { type: String, default: '' },
});

const emit = defineEmits(['open-assistant']);

const STATUS_LABELS = {
  SUCCEEDED: '成功',
  FAILED: '失败',
  INCOMPLETE: '未完整记录（INCOMPLETE）',
  BLOCKED: '安全拦截',
  RUNNING: '运行中',
  QUEUED: '排队中',
  NOT_EXECUTED: '未启动',
};

const USAGE_LABELS = {
  REPORTED: '精确上报',
  PARTIAL: '部分上报',
  ESTIMATED: '估算',
  UNREPORTED: '未上报',
  UNKNOWN: '未知',
};

const STAGE_LABELS = {
  accept: '请求受理',
  dispatch: '队列派发',
  claim: '节点认领',
  model: '推理与工具',
  validate: '证据校验',
  publish: '落库发布',
};

const MODEL_SLOT_LABELS = {
  'interview-review': '主模型 · 深度推理',
  'video-qa': '主模型 · 证据问答',
  'comment-watch': '辅助模型 · 轻量低延迟',
  'companion-chat': '辅助模型 · 个人助手',
  'timeline-report': '辅助模型 · 反馈汇总',
  'session-title': '辅助模型 · 标题摘要',
  compaction: '辅助模型 · 摘要压缩',
  'course-notes': '辅助模型 · 课程笔记',
  'review-follow-up': '辅助模型 · 追问教练',
  primary: '主模型 · 深度推理',
  auxiliary: '辅助模型 · 轻量低延迟',
};

const REASONING_EFFORT_LABELS = {
  high: '深度',
  medium: '中等',
  low: '低',
  off: '关闭',
};

function loadDemoTraces(includeLongCourse = false) {
  return getAllDemoTraces({includeLongCourse});
}

const runs = ref([]);
const scenarioFilter = ref('ALL');
const spanTypeFilter = ref('ALL');
const selectedAttemptId = ref('');
const defaultSource = computed(() => props.demoMode ? 'DEMO_SYNTHETIC' : 'LIVE');
const selectedSource = ref(defaultSource.value);
const compareRuns = computed(() => runs.value.filter(run => run.source === selectedSource.value));
const scenarioLabel = raw => SCENARIO_LABELS[normalizeScenario(raw)] || raw;
const runKey = run => run.source + ':' + run.attempt_id;
const detail = ref(null);
const health = ref(null);
const selectedNodeId = ref('');
const hoveredNodeId = ref('');
const hoveredDay = ref(null);
const viewMode = ref('tree');
const graphSubMode = ref('dag');
const traceLookupInput = ref('');
const importFileRef = ref(null);
const importedNotice = ref('');
const loadingList = ref(false);
const loadingHealth = ref(false);
const loadingDetail = ref(false);
const analytics = ref(null);
const loadingAnalytics = ref(false);
const errorText = ref('');
const detailError = ref(false);
const healthError = ref(false);
const analyticsError = ref(false);
let detailSeq = 0;
let dataSeq = 0;
const mobileQuery = window.matchMedia?.('(max-width: 768px)');
const healthExpanded = ref(!mobileQuery?.matches);
const analyticsExpanded = ref(!mobileQuery?.matches);
function onViewportChange(event) {
  healthExpanded.value = analyticsExpanded.value = !event.matches;
}
const traceId = useId();
const viewTabs = [
  {id: 'dag', label: '执行图', view: 'tree'},
  {id: 'raw', label: '原始节点'},
  {id: 'timeline', label: '时间轴', view: 'timeline'},
  {id: 'compare', label: 'A/B 对比', view: 'compare'},
];
const activeTab = computed(() => viewMode.value === 'tree' ? graphSubMode.value : viewMode.value);
function activateTab(tab) {
  if (tab === 'compare') enterCompareMode();
  else if (tab === 'timeline') viewMode.value = tab;
  else { viewMode.value = 'tree'; graphSubMode.value = tab; }
}
function onTabKey(event, index) {
  const last = viewTabs.length - 1;
  const next = {ArrowLeft: (index + last) % viewTabs.length, ArrowRight: (index + 1) % viewTabs.length, Home: 0, End: last}[event.key];
  if (next === undefined) return;
  event.preventDefault();
  activateTab(viewTabs[next].id);
  event.currentTarget.parentElement.querySelectorAll('[role=tab]')[next]?.focus();
}

const compareIdA = ref('');
const compareIdB = ref('');
const compareResult = ref(null);
const compareLoading = ref(false);
const showRawJson = ref(false);
const mdCopied = ref(false);

const SOURCE_LABELS = {LIVE: '真实数据', DEMO_SYNTHETIC: '演示合成', STALE: '降级缓存'};
const pointKeys = ['points', 'days', 'series', 'items'];
const formatRate = value => Number.isFinite(value) ? (value <= 1 ? value * 100 : value).toFixed(1) + '%' : '—';
const isEmptyDay = row => row.run_count === 0 || row.p50_ms === null || row.p95_ms === null;
function analyticsDayLabel(row) {
  return row.date + (isEmptyDay(row) ? ' · 当日无样本' : ' · P50 ' + row.p50_ms + ' ms · P95 ' + row.p95_ms + ' ms · 成功率 ' + formatRate(row.success_rate));
}
const analyticsRows = computed(() => analytics.value?.points.slice(-30) || []);
const analyticsChartMax = computed(() => {
  const values = analyticsRows.value.filter(row => !isEmptyDay(row)).flatMap(row => [row.p50_ms, row.p95_ms]);
  const max = Math.max(0, ...values) || Math.max(100, analytics.value?.p95_ms ?? 0);
  return Math.ceil(max * 1.12 / 10) * 10;
});
const analyticsSummary = computed(() => {
  const source = analytics.value || {};
  const latest = analyticsRows.value.findLast(row => !isEmptyDay(row)) || {};
  const p50 = source.p50_ms ?? source.p50 ?? latest.p50_ms;
  const p95 = source.p95_ms ?? source.p95 ?? latest.p95_ms;
  const success = source.success_rate ?? source.successRate ?? (source.sample_count > 0 && Number.isFinite(source.succeeded_count)
    ? source.succeeded_count / source.sample_count : latest.success_rate);
  return {p50: Number.isFinite(p50) ? Math.round(p50) : null, p95: Number.isFinite(p95) ? Math.round(p95) : null, success};
});
function analyticsBarStyle(row, metric) {
  if (isEmptyDay(row)) return {height: '0%'};
  const value = metric === 'p50' ? row.p50_ms : row.p95_ms;
  return {height: Math.max(0, Math.min(100, value / analyticsChartMax.value * 100)).toFixed(1) + '%'};
}

function selectScenarioFilter(value) {
  scenarioFilter.value = value;
  if (props.demoMode && value === 'VIDEO_ASR' && !runs.value.some(run => run.source === defaultSource.value && run.attempt_id === DEMO_LONG_COURSE_TRACE.attempt_id)) {
    runs.value = [...runs.value, {...DEMO_LONG_COURSE_TRACE, source: defaultSource.value}];
  }
}

const filteredRuns = computed(() => {
  const f = scenarioFilter.value;
  if (f === 'ALL') return runs.value;
  if (f === 'FAILED') return runs.value.filter(r => r.status === 'FAILED' || (Number(r.error_count) || 0) > 0);
  if (f === 'BLOCKED') return runs.value.filter(r => r.status === 'BLOCKED');
  if (f === 'NOT_EXECUTED') return runs.value.filter(r => r.status === 'NOT_EXECUTED' || r.detail?.dag?.nodes?.some(isNotExecutedNode));
  return runs.value.filter(r => normalizeScenario(r.scenario) === f);
});

const nodes = computed(() => {
  const dagNodes = detail.value?.dag?.nodes;
  if (Array.isArray(dagNodes)) return dagNodes;
  return Array.isArray(detail.value?.timeline) ? detail.value.timeline : [];
});

const filteredNodes = computed(() => {
  if (spanTypeFilter.value === 'ALL') return nodes.value;
  return nodes.value.filter(n => String(n.type || '').toLowerCase() === spanTypeFilter.value);
});

const bottleneckInfo = computed(() => {
  const dag = detail.value?.dag;
  if (!dag) return null;
  if (dag.bottleneck_node_id) {
    const node = nodes.value.find(n => n.node_id === dag.bottleneck_node_id);
    return {
      nodeId: dag.bottleneck_node_id,
      name: node?.name || dag.bottleneck_node_id,
      sharePct: dag.bottleneck_share_pct ?? null,
    };
  }
  const executed = nodes.value.filter(n => !isNotExecutedNode(n) && Number(n.duration_ms) > 0);
  if (!executed.length) return null;
  const maxNode = executed.reduce((a, b) => ((Number(b.duration_ms) || 0) > (Number(a.duration_ms) || 0) ? b : a));
  const total = Math.max(1, Number(detail.value?.latency?.total_ms) || executed.reduce((s, n) => s + (Number(n.duration_ms) || 0), 0));
  return {
    nodeId: maxNode.node_id,
    name: maxNode.name,
    sharePct: Math.min(100, Math.round(((Number(maxNode.duration_ms) || 0) / total) * 1000) / 10),
  };
});

function pickDefaultComparePair(list) {
  const selected = list.find(run => run.attempt_id === selectedAttemptId.value);
  if (selected) {
    const others = list.filter(run => run !== selected);
    const same = others.find(run => normalizeScenario(run.scenario) === normalizeScenario(selected.scenario));
    return [selected.attempt_id, (same || others[0])?.attempt_id || ''];
  }
  for (const [index, first] of list.entries()) {
    if (!first.scenario) continue;
    const same = list.slice(index + 1).find(run => normalizeScenario(run.scenario) === normalizeScenario(first.scenario) && run.attempt_id !== first.attempt_id);
    if (same) return [first.attempt_id, same.attempt_id];
  }
  return [list[0]?.attempt_id || '', list[1]?.attempt_id || ''];
}

const compareChanged = ref(false);
let compareSeq = 0;
watch([compareIdA, compareIdB], () => {
  compareSeq += 1;
  compareLoading.value = false;
  compareResult.value = null;
  compareChanged.value = true;
}, {flush: 'sync'});

function normalizeCompare(result) {
  const base = result?.baseline || result?.attempt_a;
  const cand = result?.candidate || result?.attempt_b;
  if (!base || !cand) throw new Error('对比结果缺少运行记录');
  function side(run, id) {
    const row = compareRuns.value.find(item => item.attempt_id === id);
    const usage = run.usage_status ?? run.tokens?.usage_status ?? row?.usage_status;
    return {
      ...run,
      scenario: normalizeScenario(run.scenario ?? row?.scenario),
      usage_status: usage,
      status: run.status ?? row?.status,
      model_slot: run.model_slot ?? row?.model_slot,
      total_ms: run.total_ms ?? run.latency?.total_ms,
      ttft_ms: run.ttft_ms ?? run.latency?.ttft_ms,
      decode_tps: run.decode_tps ?? run.latency?.decode_tokens_per_sec,
      total_tokens: usage && !['REPORTED', 'PARTIAL'].includes(usage) ? null : run.total_tokens ?? run.tokens?.total_tokens,
      prefix_hit_ratio: usage === 'REPORTED' ? run.prefix_hit_ratio ?? run.tokens?.prefix_hit_ratio : null,
      span_count: run.span_count ?? run.dag?.span_count,
      error_count: run.error_count ?? run.dag?.error_count,
    };
  }
  const baseline = side(base, compareIdA.value);
  const candidate = side(cand, compareIdB.value);
  const diff = result.diff || {};
  const outcomeMismatch = baseline.status !== 'SUCCEEDED' || candidate.status !== 'SUCCEEDED';
  const usageMismatch = baseline.usage_status !== candidate.usage_status || result.comparability?.usage_status_match === false;
  const descriptive = outcomeMismatch || usageMismatch || baseline.scenario !== candidate.scenario
    || (baseline.model_slot && candidate.model_slot && baseline.model_slot !== candidate.model_slot)
    || result.comparability?.comparable === false || diff.verdict === 'DESCRIPTIVE_ONLY';
  return {
    baseline, candidate,
    description: outcomeMismatch ? '描述性对照（任务结局不一致，不作性能优劣判定）'
      : usageMismatch ? '描述性对照（用量上报状态不一致）' : '描述性对照（跨场景/不同槽位）',
    diff: {
      ...diff,
      total_tokens_delta: usageMismatch || !Number.isFinite(baseline.total_tokens) || !Number.isFinite(candidate.total_tokens) ? null : diff.total_tokens_delta,
      total_ms_pct: diff.total_ms_pct ?? diff.total_ms_pct_change,
      verdict: descriptive ? 'DESCRIPTIVE_ONLY' : diff.verdict,
    },
  };
}

function compareDeltaClass(value) {
  if (compareResult.value?.diff.verdict === 'DESCRIPTIVE_ONLY') return '';
  return value < 0 ? 'pf-text-ok' : value > 0 ? 'pf-text-conflict' : '';
}

async function runCompare() {
  const [idA, idB] = [compareIdA.value, compareIdB.value];
  if (!idA || !idB || idA === idB) return;
  const seq = ++compareSeq;
  compareChanged.value = false;
  compareResult.value = null;
  compareLoading.value = true;
  errorText.value = '';
  try {
    if (selectedSource.value !== 'LIVE') {
      const a = compareRuns.value.find(run => run.attempt_id === idA)?.detail;
      const b = compareRuns.value.find(run => run.attempt_id === idB)?.detail;
      if (!a || !b) throw new Error('请选择两条同来源的运行记录进行对比');
      compareResult.value = normalizeCompare(compareLocalTraces(a, b));
      return;
    }
    const result = await apiJson(
      `/traces/compare?a=${encodeURIComponent(idA)}&b=${encodeURIComponent(idB)}`,
      { token: props.token },
    );
    if (seq === compareSeq) compareResult.value = normalizeCompare(result);
  } catch (err) {
    if (seq === compareSeq) errorText.value = String(err?.message || err);
  } finally {
    if (seq === compareSeq) compareLoading.value = false;
  }
}

function enterCompareMode() {
  viewMode.value = 'compare';
  if (!compareIdA.value || !compareIdB.value || compareIdA.value === compareIdB.value) {
    const [a, b] = pickDefaultComparePair(compareRuns.value);
    compareIdA.value = a;
    compareIdB.value = b;
    if (a && b) void runCompare();
  }
}

async function copyMarkdownSummary() {
  if (!detail.value) return;
  const d = detail.value;
  const lines = [
    `### Trace 诊断摘要 · ${d.attempt_id}`,
    `- 场景：${scenarioLabel(d.scenario)} · 状态：${STATUS_LABELS[d.status] || d.status}`,
    `- 总耗时：${latencySplit.value.total} ms · TTFT：${latencySplit.value.hasTtft ? `${latencySplit.value.ttft} ms` : '未上报'} · 吞吐：${latencySplit.value.decodeTps ? `${latencySplit.value.decodeTps} tok/s` : '未上报'}`,
    `- Token：${tokenBar.value ? `${tokenBar.value.total} (命中 ${tokenBar.value.cached}, 输出 ${tokenBar.value.output})` : usageHint.value} · 前缀缓存命中：${prefixHitPct.value || '未上报'}`,
    bottleneckInfo.value ? `- 临界路径瓶颈：${bottleneckInfo.value.name} (${bottleneckInfo.value.sharePct ?? '—'}%)` : '',
  ].filter(Boolean);
  try {
    await navigator.clipboard?.writeText?.(lines.join('\n'));
    mdCopied.value = true;
    setTimeout(() => { mdCopied.value = false; }, 1600);
  } catch {
    mdCopied.value = false;
  }
}

const dagEdges = computed(() =>
  Array.isArray(detail.value?.dag?.edges) ? detail.value.dag.edges : [],
);

const edgesByTo = computed(() => {
  const map = new Map();
  for (const edge of dagEdges.value) {
    map.set(edge.to, edge.relation);
  }
  return map;
});

const treeNodes = computed(() => {
  const depthMap = new Map();
  return nodes.value.map(node => {
    const parentDepth = node.parent_id && depthMap.has(node.parent_id) ? depthMap.get(node.parent_id) : -1;
    const relation = edgesByTo.value.get(node.node_id) || 'ROOT';
    const depth = relation === 'TOOL_DISPATCH' ? Math.min(3, parentDepth + 1) : Math.max(0, Math.min(2, parentDepth));
    depthMap.set(node.node_id, depth);
    return { ...node, depth, relation };
  });
});

const selectedNode = computed(() =>
  nodes.value.find(node => node.node_id === selectedNodeId.value) || nodes.value[0] || null,
);
const blockedByNode = computed(() => {
  const id = selectedNode.value?.blocked_by;
  return id ? nodes.value.find(node => node.node_id === id) || null : null;
});
const toolPlan = computed(() => traceToolPlan(detail.value));

function selectBlockedBy() {
  if (blockedByNode.value) selectedNodeId.value = blockedByNode.value.node_id;
}

function selectTool(tool) {
  const found = nodes.value.find(node => node.node_id === tool.id) || nodes.value.find(node => node.name === tool.name);
  if (found) selectedNodeId.value = found.node_id;
}

const runtimeSlotMeta = computed(() => {
  const d = detail.value;
  if (!d) return null;
  const slot = d.model_slot || null;
  const effort = d.reasoning_effort || null;
  const cap = Number.isFinite(d.fitted_output_cap) ? d.fitted_output_cap : null;
  const capReduced = Boolean(d.cap_reduced);
  if (!slot && !effort && cap === null && !capReduced) return null;
  return {
    slot,
    slotLabel: slot ? (MODEL_SLOT_LABELS[slot] || slot) : null,
    isAuxiliary: slot ? ['comment-watch', 'companion-chat', 'timeline-report', 'session-title', 'compaction', 'course-notes', 'review-follow-up', 'auxiliary'].includes(slot) : false,
    effort,
    effortLabel: effort ? (REASONING_EFFORT_LABELS[String(effort).toLowerCase()] || effort) : null,
    cap,
    capReduced,
  };
});

const latencySplit = computed(() => {
  const lat = detail.value?.latency || {};
  const total = Math.max(0, Number(lat.total_ms) || 0);
  const hasTtft = lat.ttft_ms !== null && lat.ttft_ms !== undefined && Number.isFinite(Number(lat.ttft_ms)) && Number(lat.ttft_ms) <= total && total > 0;
  const ttft = hasTtft ? Math.max(0, Number(lat.ttft_ms)) : 0;
  const gen = lat.generation_ms !== null && lat.generation_ms !== undefined && Number.isFinite(Number(lat.generation_ms))
    ? Math.max(0, Number(lat.generation_ms))
    : Math.max(0, total - ttft);
  const denom = hasTtft ? Math.max(1, ttft + gen) : Math.max(1, total);
  const ttftPct = hasTtft ? Math.min(100, Math.round((ttft / denom) * 100)) : 0;
  const genPct = Math.max(0, 100 - ttftPct);
  const decodeTps = Number.isFinite(lat.decode_tokens_per_sec) ? lat.decode_tokens_per_sec : null;
  return { ttft, gen, total, ttftPct, genPct, hasTtft, decodeTps };
});

const tokenBar = computed(() => {
  const t = detail.value?.tokens || {};
  if (!hasUsage.value || ![t.input_tokens, t.output_tokens, t.cached_tokens, t.total_tokens].every(Number.isFinite)) return null;
  const input = Math.max(0, t.input_tokens);
  const output = Math.max(0, t.output_tokens);
  const cached = Math.min(input, Math.max(0, t.cached_tokens));
  const uncached = Math.max(0, input - cached);
  const total = Math.max(0, t.total_tokens);
  const denom = Math.max(1, total);
  return {
    input,
    output,
    cached,
    uncached,
    total,
    cachedPct: Number(((cached / denom) * 100).toFixed(1)),
    uncachedPct: Number(((uncached / denom) * 100).toFixed(1)),
    outputPct: Number(((output / denom) * 100).toFixed(1)),
  };
});

const timelineTotalMs = computed(() => {
  const declared = Number(detail.value?.latency?.total_ms) || 0;
  let maxEnd = declared;
  for (const node of nodes.value) {
    const end = (Number(node.at_ms) || 0) + (Number(node.duration_ms) || 0);
    if (end > maxEnd) maxEnd = end;
  }
  return Math.max(1, maxEnd);
});

const timelineRuler = computed(() => {
  const total = timelineTotalMs.value;
  return {
    start: '0 ms',
    mid: `${Math.round(total / 2)} ms`,
    end: `${Math.round(total)} ms`,
  };
});

const callLedgerRows = computed(() =>
  Array.isArray(detail.value?.call_ledger) ? detail.value.call_ledger : [],
);

const windowStages = computed(() =>
  Array.isArray(detail.value?.window_stages) ? detail.value.window_stages : [],
);

const windowLedgerSummary = computed(() => {
  const stages = windowStages.value;
  const summary = detail.value?.call_ledger_summary || {};
  const count = status => stages.filter(stage => String(stage?.status || '').toUpperCase() === status).length;
  const committed = Number.isInteger(summary.committed_calls) ? summary.committed_calls : count('COMPLETED');
  const reused = Number.isInteger(summary.reused_windows) ? summary.reused_windows : stages.filter(stage => stage.reused === true).length;
  const unknown = Number.isInteger(summary.unknown_calls) ? summary.unknown_calls : count('UNKNOWN');
  const unknownCharged = Number.isInteger(summary.unknown_charged_calls)
    ? summary.unknown_charged_calls
    : stages.filter(stage => stage.ledger_state === 'UNKNOWN_CHARGED').length;
  return {
    committed,
    reused,
    unknown,
    unknownCharged,
    usageStatus: summary.usage_status || 'UNREPORTED',
  };
});

const windowPublishBlocker = computed(() =>
  nodes.value.find(node => node.name === 'publish_captions')?.blocked_by || null,
);

function shortTraceId(value) {
  const text = String(value || '');
  return text.length > 18 ? `${text.slice(0, 18)}…` : text;
}

function formatCacheHit(tokens) {
  const ratio = tokens?.prefix_hit_ratio;
  if (tokens?.usage_status !== 'REPORTED' || !Number.isFinite(ratio) || ratio < 0 || ratio > 1) return null;
  return `${(ratio * 100).toFixed(1)}%`;
}
const prefixHitPct = computed(() => formatCacheHit(detail.value?.tokens));
const hasUsage = computed(() => ['REPORTED', 'PARTIAL'].includes(detail.value?.tokens?.usage_status));

const usageHint = computed(() => detail.value?.tokens?.usage_status === 'PARTIAL' ? '部分上报 · 缓存命中未知' : '未上报');

const stageRows = computed(() => {
  const stages = ['accept', 'dispatch', 'claim', 'model', 'validate', 'publish'];
  const breakdown = detail.value?.stage_breakdown || {};
  const recordedSum = stages.reduce((acc, name) => acc + (Number.isFinite(breakdown[name]) ? Math.max(0, Number(breakdown[name])) : 0), 0);
  const denom = Math.max(1, Number(detail.value?.latency?.total_ms) || recordedSum || 1);
  let cursorMs = 0;
  return stages.map(name => {
    const raw = breakdown[name];
    const duration = Number.isFinite(raw) ? Math.max(0, Number(raw)) : null;
    const offsetPct = Math.min(96, (cursorMs / denom) * 100);
    const widthPct = duration === null ? 0 : (duration === 0 ? 0 : Math.max(3, Math.min(100 - offsetPct, (duration / denom) * 100)));
    const sharePct = duration === null ? null : Number(((duration / denom) * 100).toFixed(1));
    if (duration !== null) cursorMs += duration;
    return {
      name,
      label: STAGE_LABELS[name] || name,
      duration,
      offsetPct,
      widthPct,
      sharePct,
    };
  });
});

function healthCount(group, key) {
  return Number(health.value?.call_ledger?.[group]?.[key] || 0);
}
function healthBudgetTotal(key) {
  return (health.value?.budgets || []).reduce((total, row) => total + Number(row?.[key] || 0), 0);
}
const outboxDeliverySummary = computed(() => {
  const outbox = health.value?.outbox || {};
  const deliveryMode = String(outbox.delivery_mode || '').trim().toUpperCase();
  return {
    isLocalPolling: deliveryMode === 'LOCAL_POLLING',
    isRocketMqOutbox: deliveryMode === 'ROCKETMQ_OUTBOX',
    consumed: Number(outbox.local_consumed_count || 0),
    recoveryConsumed: Number(outbox.recovery_consumed_count || 0),
    pending: Number((deliveryMode === 'LOCAL_POLLING'
      ? outbox.local_queued_count ?? outbox.pending_count
      : outbox.pending_count) || 0),
    retrying: Number(outbox.retrying_count || 0),
    deadLettered: Number(outbox.dead_lettered_count || 0),
    brokerAcked: Number(outbox.broker_acked_count || 0),
  };
});
const selectedDetail = detail;
const lifecycleEnvelopeSummary = computed(() => {
  const envelope = selectedDetail.value?.lifecycle_envelope;
  if (!envelope || typeof envelope !== 'object' || Array.isArray(envelope)) return null;
  const code = (value, fallback) => String(value ?? fallback).trim().toUpperCase() || fallback;
  const prepared = envelope.prepared || {};
  const evidence = envelope.evidence_completion || envelope.evidence || {};
  const usage = envelope.usage || {};
  const rawPublish = evidence.publish_eligible ?? envelope.publish_eligibility ?? envelope.release_eligibility
    ?? envelope.publish_status ?? envelope.publish_eligible;
  const responseModelRecorded = usage.response_model_recorded ?? envelope.response_model_recorded;
  const publishCode = typeof rawPublish === 'boolean' ? (rawPublish ? 'ELIGIBLE' : 'BLOCKED') : code(rawPublish, 'UNVERIFIED');
  const deliveryPath = code(prepared.delivery_path ?? envelope.delivery_path ?? envelope.deliveryPath ?? envelope.path, 'UNVERIFIED');
  const deliveryPathLabel = {
    LOCAL_CONSUMED: '本地轮询消费',
    RECOVERY_CONSUMED: '恢复调度消费',
    BROKER_ACK: '队列已确认',
    BROKER_PENDING: '队列待投递',
    LOCAL_QUEUED: '本地待消费',
    DEAD_LETTERED: '已入死信',
    DIRECT: '同步直达',
  }[deliveryPath] || '状态待确认';
  return {
    deliveryPath,
    deliveryPathLabel,
    evidence: code(evidence.status ?? envelope.evidence_completeness ?? envelope.evidence_status, 'UNVERIFIED'),
    publish: publishCode,
    publishLabel: {ELIGIBLE: '可发布', QUALIFIED: '可发布', PUBLISHABLE: '可发布', BLOCKED: '已阻断', INELIGIBLE: '不可发布', UNVERIFIED: '待核验'}[publishCode] || '状态待确认',
    usage: code(usage.status ?? envelope.usage_status ?? envelope.usage_state, 'UNREPORTED'),
    responseModelRecorded: responseModelRecorded === true || String(responseModelRecorded).toLowerCase() === 'true',
  };
});
function formatSlot(slot) {
  return MODEL_SLOT_LABELS[slot] || slot || '';
}
function nodeSharePct(node) {
  if (isNotExecutedNode(node)) return 0;
  return Number((((Number(node?.duration_ms) || 0) / timelineTotalMs.value) * 100).toFixed(1));
}
function timelineBarStyle(node) {
  const total = timelineTotalMs.value;
  const start = Math.max(0, Number(node.at_ms) || 0);
  const dur = Math.max(0, Number(node.duration_ms) || 0);
  const left = Math.min(97, (start / total) * 100);
  const rawWidth = (dur / total) * 100;
  const width = dur > 0 ? Math.max(2, Math.min(100 - left, rawWidth)) : 0;
  return { left: `${left.toFixed(2)}%`, width: `${width.toFixed(2)}%` };
}

function initialAttempt() {
  return new URLSearchParams(window.location.search).get('attempt') || props.initialAttemptId;
}

function syncAttemptUrl(attemptId) {
  const prefix = getBasePrefix();
  const url = new URL(window.location.href);
  const path = url.pathname.slice(prefix.length).replace(/\/+$/, '');
  const isTracesRoute = /^\/traces(?:\/|$)/.test(path);
  if (path === '/creator') {
    url.searchParams.set('tab', 'traces');
    url.searchParams.set('attempt', attemptId);
  } else if (isTracesRoute) {
    const isEphemeralDemoTrace = (props.demoMode || import.meta.env?.VITE_STATIC_DEMO === '1')
      && String(attemptId || '').startsWith('live-trace-');
    if (!isEphemeralDemoTrace && /^[A-Za-z0-9_-]{1,64}$/.test(attemptId)) {
      url.pathname = prefix + '/traces/' + encodeURIComponent(attemptId);
      url.searchParams.delete('attempt');
    } else {
      url.pathname = prefix + '/traces';
      url.searchParams.set('attempt', attemptId);
    }
  } else return;
  if (selectedSource.value === 'LOCAL_LOG') {
    // 离线 ID 仅跟随本地历史项，避免演示或在线模式下将离线 ID 写入 /traces/<id> 造成分享或刷新失效。
    if (isTracesRoute) {
      url.pathname = prefix + '/traces';
      url.searchParams.delete('attempt');
    } else if (!props.demoMode) {
      url.searchParams.delete('attempt');
    }
  }
  window.history.replaceState({...window.history.state, localTraceId: selectedSource.value === 'LOCAL_LOG' ? attemptId : null}, '', url);
}

function restoreSelection(selection) {
  if (selection !== detailSeq) return;
  const id = selectedAttemptId.value || window.history.state?.localTraceId || initialAttempt() || runs.value[0]?.attempt_id;
  if (!id) return;
  const source = selectedAttemptId.value ? selectedSource.value
    : window.history.state?.localTraceId === id ? 'LOCAL_LOG' : defaultSource.value;
  void selectRun(id, {source});
}

async function loadRuns() {
  const seq = dataSeq;
  const selection = detailSeq;
  loadingList.value = true;
  errorText.value = '';
  try {
    const initialAttemptId = initialAttempt();
    const includeLongCourse = initialAttemptId === DEMO_LONG_COURSE_TRACE.attempt_id || scenarioFilter.value === 'VIDEO_ASR';
    const items = props.demoMode
      ? loadDemoTraces(includeLongCourse)
      : (await apiJson('/traces', {token: props.token}))?.items;
    if (seq !== dataSeq) return;
    const imported = runs.value.filter(run => run.source === 'LOCAL_LOG');
    const current = Array.isArray(items) ? items.map(run => ({...run, source: defaultSource.value})) : [];
    runs.value = [...imported, ...current];
    restoreSelection(selection);
  } catch (err) {
    if (seq === dataSeq) {
      errorText.value = String(err?.message || err);
      restoreSelection(selection);
    }
  } finally {
    if (seq === dataSeq) loadingList.value = false;
  }
}

async function selectRun(attemptId, {source = defaultSource.value, preferFirstNode = false} = {}) {
  if (source !== selectedSource.value || attemptId !== selectedAttemptId.value || preferFirstNode) {
    compareIdA.value = compareIdB.value = '';
    if (viewMode.value === 'compare') viewMode.value = 'tree';
  }
  selectedSource.value = source;
  const seq = ++detailSeq;
  detail.value = null;
  selectedNodeId.value = '';
  hoveredNodeId.value = '';
  showRawJson.value = false;
  detailError.value = false;
  selectedAttemptId.value = attemptId;
  importedNotice.value = '';
  loadingDetail.value = true;
  syncAttemptUrl(attemptId);
  try {
    const local = runs.value.find(run => run.source === source && run.attempt_id === attemptId);
    let loaded = local?.detail;
    if (source === 'LIVE') loaded = await apiJson('/traces/' + encodeURIComponent(attemptId), {token: props.token});
    if (source === 'DEMO_SYNTHETIC' && !loaded) {
      loaded = loadDemoTraces(true).find(run => run.attempt_id === attemptId)?.detail;
    }
    if (seq !== detailSeq) return;
    if (!loaded || loaded.attempt_id !== attemptId) throw new Error('运行不存在');
    detail.value = normalizeTraceDetail(loaded);
    const defaultNode = (preferFirstNode ? null : nodes.value.find(n => n.type === 'model')) || nodes.value[0];
    selectedNodeId.value = defaultNode?.node_id || '';
  } catch {
    if (seq === detailSeq) detailError.value = true;
  } finally {
    if (seq === detailSeq) loadingDetail.value = false;
  }
}

async function lookupTraceById() {
  const id = String(traceLookupInput.value || '').trim();
  if (!id) return;
  const local = selectedSource.value === 'LOCAL_LOG' && compareRuns.value.some(run => run.attempt_id === id);
  await selectRun(id, {source: local ? 'LOCAL_LOG' : defaultSource.value});
}

function triggerImportFile() {
  importFileRef.value?.click();
}

async function onImportTraceFile(event) {
  const file = event.target?.files?.[0];
  if (!file) return;
  const scope = dataSeq;
  errorText.value = '';
  try {
    if (file.size > MAX_TRACE_FILE_BYTES) throw new Error('日志文件不得超过 2 MiB');
    const raw = await file.text();
    if (scope !== dataSeq) return;
    const parsed = parseImportedTrace(raw);
    const run = {
      attempt_id: parsed.attempt_id,
      scenario: parsed.scenario || 'IMPORTED',
      status: parsed.status,
      total_ms: parsed.latency?.total_ms || 0,
      ttft_ms: parsed.latency?.ttft_ms ?? null,
      model_slot: parsed.model_slot || null,
      detail: parsed,
      source: 'LOCAL_LOG',
    };
    runs.value = [run, ...runs.value.filter(r => runKey(r) !== runKey(run))];
    await selectRun(run.attempt_id, {source: run.source, preferFirstNode: true});
    if (scope === dataSeq && selectedSource.value === run.source && detail.value?.attempt_id === run.attempt_id) {
      importedNotice.value = '已离线载入日志 ' + String(file.name || '').slice(0, 120) + '（零后端写入）';
    }
  } catch (err) {
    if (scope === dataSeq) errorText.value = String(err?.message || err);
  } finally {
    if (event.target) event.target.value = '';
  }
}

function exportTraceJson() {
  if (!detail.value) return;
  const safe = sanitizeImportedTraceDetail(detail.value);
  const blob = new Blob([JSON.stringify(safe, null, 2)], {type: 'application/json;charset=utf-8'});
  const url = URL.createObjectURL(blob);
  const a = document.createElement('a');
  a.href = url;
  a.download = 'pitayaflow-trace-' + (safe.attempt_id || 'run') + '.json';
  a.click();
  URL.revokeObjectURL(url);
}

function normalizeEnvelope(data, demo) {
  if (!data || typeof data !== 'object' || Array.isArray(data)) throw new Error('统计数据格式无效');
  const source = demo ? 'DEMO_SYNTHETIC' : (Object.hasOwn(SOURCE_LABELS, data.source) ? data.source : 'LIVE');
  return {...data, source, receivedAt: new Date().toISOString()};
}

async function loadSummary(key, target, loading, error, demoData, adapt) {
  const seq = dataSeq;
  const demo = props.demoMode;
  loading.value = true;
  error.value = false;
  try {
    const raw = demo ? demoData() : await apiJson('/traces/' + key, {token: props.token});
    if (seq !== dataSeq) return;
    target.value = adapt(normalizeEnvelope(raw, demo));
  } catch {
    if (seq !== dataSeq) return;
    error.value = true;
    target.value = target.value && ['LIVE', 'STALE'].includes(target.value.source)
      ? {...target.value, source: 'STALE'} : null;
  } finally {
    if (seq === dataSeq) loading.value = false;
  }
}

function demoHealth() {
  const ledger = runs.value.filter(run => run.source !== 'LOCAL_LOG').flatMap(r => r.detail?.call_ledger || []);
  return {
    sample_count: ledger.length,
    budgets: [{scope: 'INTERVIEW_REVIEW', budget_units: 100, reserved_units: 12, used_units: 38, unknown_charged_units: 3}],
    call_ledger: {by_state: {
      COMMITTED: ledger.filter(c => c.state === 'COMMITTED').length,
      UNKNOWN: ledger.filter(c => c.state === 'UNKNOWN').length,
    }, by_usage_status: {
      REPORTED: ledger.filter(c => c.usage_status === 'REPORTED').length,
      ESTIMATED: 0, UNKNOWN: ledger.filter(c => c.usage_status !== 'REPORTED').length,
    }},
    outbox: {pending_count: 1, retrying_count: 1, dead_lettered_count: 0, oldest_pending_age_ms: 4200},
  };
}

function loadHealth() {
  return loadSummary('health', health, loadingHealth, healthError, demoHealth, data => {
    if (!Array.isArray(data.budgets) && !data.call_ledger && !data.outbox) throw new Error('健康摘要格式无效');
    return data;
  });
}

function loadAnalytics() {
  hoveredDay.value = null;
  return loadSummary('analytics', analytics, loadingAnalytics, analyticsError,
    () => localAnalytics(runs.value.filter(run => run.source !== 'LOCAL_LOG')), data => {
      const points = pointKeys.map(key => data[key]).find(Array.isArray);
      if (!points && !['sample_count', 'p50_ms', 'p95_ms'].some(key => Object.hasOwn(data, key))) throw new Error('延迟趋势格式无效');
      return {...data, points: (points || []).filter(row => row && typeof row === 'object').map(row => ({
        date: row.date ?? row.day,
        run_count: row.run_count ?? row.sample_count ?? null,
        p50_ms: row.p50_ms ?? row.p50 ?? null,
        p95_ms: row.p95_ms ?? row.p95 ?? null,
        success_rate: row.success_rate ?? row.successRate ?? null,
      }))};
    });
}

async function refreshAll() {
  if (props.demoMode) await loadRuns();
  await Promise.all([...(props.demoMode ? [] : [loadRuns()]), loadHealth(), loadAnalytics()]);
}

watch(() => props.initialAttemptId, id => {
  if (id && id !== selectedAttemptId.value) void selectRun(id);
});
watch([() => props.token, () => props.demoMode], () => {
  dataSeq += 1;
  detailSeq += 1;
  compareSeq += 1;
  compareResult.value = null;
  compareLoading.value = false;
  compareIdA.value = compareIdB.value = '';
  selectedAttemptId.value = '';
  selectedSource.value = defaultSource.value;
  runs.value = [];
  detail.value = health.value = analytics.value = null;
  detailError.value = loadingDetail.value = false;
  importedNotice.value = '';
  void refreshAll();
}, {flush: 'sync'});

onMounted(() => {
  mobileQuery?.addEventListener?.('change', onViewportChange);
  void refreshAll();
});
onBeforeUnmount(() => {
  dataSeq += 1;
  detailSeq += 1;
  compareSeq += 1;
  mobileQuery?.removeEventListener?.('change', onViewportChange);
});
</script>

<template>
  <section class="pf-trace-studio" aria-label="Trace Studio 可视化诊断台" data-trace-studio>
    <!-- 顶栏诊断工具条 -->
    <header class="pf-page-bar pf-trace-topbar">
      <div class="pf-trace-topbar__left">
        <h1><Icon name="activity" :size="18" />Trace Studio 运行追踪</h1>
        <button type="button" class="btn btn-ghost btn-sm" :disabled="loadingList || loadingHealth || loadingAnalytics" data-trace-refresh @click="refreshAll">
          <Icon name="refresh" :size="14" />刷新运行列表
        </button>
        <form class="pf-trace-lookup" @submit.prevent="lookupTraceById">
          <input
            v-model="traceLookupInput"
            type="search"
            placeholder="输入 Trace / Attempt ID…"
            aria-label="按 Trace ID 定位"
            data-trace-lookup-input
          />
          <button type="submit" class="btn btn-ghost btn-sm" aria-label="定位运行">→</button>
        </form>
        <input ref="importFileRef" type="file" accept=".json,.jsonl,application/json" hidden @change="onImportTraceFile" />
        <button type="button" class="btn btn-ghost btn-sm" data-trace-import-btn @click="triggerImportFile">
          <Icon name="upload" :size="14" />导入日志
        </button>
        <button type="button" class="btn btn-ghost btn-sm" :disabled="!detail" data-trace-export-btn @click="exportTraceJson">
          <Icon name="download" :size="14" />导出 JSON
        </button>
        <button type="button" class="btn btn-ghost btn-sm" :disabled="!detail" data-trace-copy-md @click="copyMarkdownSummary">
          <Icon name="copy" :size="14" />{{ mdCopied ? '✓ 已复制摘要' : '复制诊断摘要' }}
        </button>
      </div>
      <div class="pf-inline-actions pf-trace-topbar__summary pf-tabular">
        <span v-if="detail" class="pf-trace-kpi"><Icon name="clock" :size="13" />{{ latencySplit.total >= 1000 ? `${(latencySplit.total / 1000).toFixed(2)} s` : `${latencySplit.total} ms` }}</span>
        <span v-if="tokenBar" class="pf-trace-kpi"><Icon name="cpu" :size="13" />{{ tokenBar.total.toLocaleString() }} Token</span>
        <span v-if="detail" class="pf-trace-kpi">模型 {{ detail.dag?.model_count ?? 0 }} · 工具 {{ detail.dag?.tool_count ?? 0 }}</span>
        <button type="button" class="btn btn-ghost btn-sm" @click="emit('open-assistant')">
          返回助手 ↗
        </button>
      </div>
    </header>

    <p v-if="importedNotice" class="message" role="status">{{ importedNotice }}</p>
    <p v-if="errorText" class="message alert-error" role="alert"><Icon name="alert" /><span>{{ errorText }}</span></p>

    <details class="pf-trace-health pf-trace-summary" :open="healthExpanded" data-trace-health @toggle="healthExpanded = $event.target.open">
      <summary class="pf-trace-health__title" :aria-expanded="healthExpanded ? 'true' : 'false'">账本与投递健康摘要
        <span v-if="health" class="pf-badge pf-badge--neutral">{{ health.source }} · {{ SOURCE_LABELS[health.source] }}</span>
      </summary>
      <p v-if="healthError || health?.source === 'STALE'" class="muted" role="status">
        {{ health ? '健康摘要更新失败，显示上次有效数据。' : '健康摘要暂不可用，请重试。' }}
        <button type="button" class="btn btn-ghost btn-sm" :disabled="loadingHealth" @click="loadHealth">重试</button>
      </p>
      <p v-if="loadingHealth" class="muted" role="status">正在读取健康摘要…</p>
      <template v-if="health">
        <p class="pf-trace-summary__meta muted">{{ health.updated_at ? '更新于' : '读取于' }} <time :datetime="health.updated_at || health.receivedAt">{{ formatDateTime(health.updated_at || health.receivedAt) }}</time>
          <span v-if="health.sample_count != null"> · {{ health.sample_count }} 个样本</span>
          <span v-if="health.window_start && health.window_end"> · {{ health.window_start }} 至 {{ health.window_end }}</span>
        </p>
        <div class="pf-trace-health__metrics pf-tabular">
          <span>预算 {{ healthBudgetTotal('reserved_units') }}/{{ healthBudgetTotal('budget_units') }} 已预留</span>
          <span>已用 {{ healthBudgetTotal('used_units') }} · 未知 {{ healthBudgetTotal('unknown_charged_units') }}</span>
          <span>调用 COMMITTED {{ healthCount('by_state', 'COMMITTED') }} · UNKNOWN {{ healthCount('by_state', 'UNKNOWN') }}</span>
          <span>用量上报 {{ healthCount('by_usage_status', 'REPORTED') }} · 估算 {{ healthCount('by_usage_status', 'ESTIMATED') }} · 未知 {{ healthCount('by_usage_status', 'UNKNOWN') }}</span>
          <span v-if="outboxDeliverySummary.isLocalPolling">本地轮询 · 已消费 {{ outboxDeliverySummary.consumed }} · 待拉起 {{ outboxDeliverySummary.pending }} · 死信 {{ outboxDeliverySummary.deadLettered }}</span>
          <span v-else>Broker Outbox · 待投递 {{ outboxDeliverySummary.pending }} · 重试 {{ outboxDeliverySummary.retrying }} · 死信 {{ outboxDeliverySummary.deadLettered }}<template v-if="outboxDeliverySummary.brokerAcked > 0"> · 已确认 {{ outboxDeliverySummary.brokerAcked }}</template><template v-if="outboxDeliverySummary.consumed > 0"> · 本地已消费 {{ outboxDeliverySummary.consumed }}</template><template v-if="outboxDeliverySummary.isRocketMqOutbox && outboxDeliverySummary.recoveryConsumed > 0"> · 恢复兜底消费 {{ outboxDeliverySummary.recoveryConsumed }}</template></span>
        </div>
      </template>
    </details>

    <details class="pf-trace-analytics pf-trace-summary" :open="analyticsExpanded" data-trace-analytics @toggle="analyticsExpanded = $event.target.open">
      <summary class="pf-trace-health__title" :aria-expanded="analyticsExpanded ? 'true' : 'false'">近 30 天 P50 / P95 延迟趋势
        <span v-if="analytics" class="pf-badge pf-badge--neutral">{{ analytics.source }} · {{ SOURCE_LABELS[analytics.source] }}</span>
      </summary>
      <p v-if="analyticsError || analytics?.source === 'STALE'" class="muted" role="status">
        {{ analytics ? '延迟趋势更新失败，显示上次有效数据。' : '延迟趋势暂不可用，请重试。' }}
        <button type="button" class="btn btn-ghost btn-sm" :disabled="loadingAnalytics" @click="loadAnalytics">重试</button>
      </p>
      <p v-if="loadingAnalytics" class="muted" role="status">正在读取延迟趋势…</p>
      <template v-if="analytics">
        <p class="pf-trace-summary__meta muted">{{ analytics.updated_at ? '更新于' : '读取于' }} <time :datetime="analytics.updated_at || analytics.receivedAt">{{ formatDateTime(analytics.updated_at || analytics.receivedAt) }}</time>
          <span v-if="analytics.sample_count != null"> · {{ analytics.sample_count }} 个样本</span>
          <span v-if="analytics.window_start && analytics.window_end"> · {{ analytics.window_start }} 至 {{ analytics.window_end }}</span>
        </p>
        <div class="pf-trace-analytics__summary pf-tabular">
          <span><strong>{{ analyticsSummary.p50 ?? '—' }}</strong> ms P50</span>
          <span><strong>{{ analyticsSummary.p95 ?? '—' }}</strong> ms P95</span>
          <span><strong>{{ formatRate(analyticsSummary.success) }}</strong> 成功率</span>
          <span v-if="hoveredDay" class="pf-trace-analytics__hover" data-analytics-hover>{{ analyticsDayLabel(hoveredDay) }}</span>
        </div>
        <template v-if="analyticsRows.length">
          <div class="pf-trace-analytics__legend">
            <span class="pf-trace-analytics__dot is-p50"><i></i>P50 中位</span>
            <span class="pf-trace-analytics__dot is-p95"><i></i>P95 长尾</span>
          </div>
          <div class="pf-trace-analytics__plot">
            <div class="pf-trace-analytics__yaxis pf-tabular" aria-hidden="true">
              <span>{{ analyticsChartMax }} ms</span>
              <span>{{ Math.round(analyticsChartMax / 2) }} ms</span>
              <span>0</span>
            </div>
            <div class="pf-trace-analytics__chart" role="img" aria-label="P50 和 P95 近三十天趋势" @mouseleave="hoveredDay = null">
              <span v-for="row in analyticsRows" :key="row.date" class="pf-trace-analytics__day"
                :class="{ 'is-hovered': hoveredDay?.date === row.date, 'is-empty': isEmptyDay(row) }"
                :title="analyticsDayLabel(row)" @mouseenter="hoveredDay = row">
                <i class="pf-trace-analytics__bar is-p50" :style="analyticsBarStyle(row, 'p50')"></i>
                <i class="pf-trace-analytics__bar is-p95" :style="analyticsBarStyle(row, 'p95')"></i>
              </span>
            </div>
          </div>
          <details class="pf-trace-analytics__table-details">
            <summary>查看每日数据表</summary>
            <table class="pf-ledger-table pf-tabular">
              <caption class="muted">每日延迟与成功率</caption>
              <thead><tr><th scope="col">日期</th><th scope="col">样本数</th><th scope="col">P50</th><th scope="col">P95</th><th scope="col">成功率</th></tr></thead>
              <tbody>
                <tr v-for="row in analyticsRows" :key="row.date">
                  <th scope="row">{{ row.date }}</th><td>{{ row.run_count ?? '—' }}</td>
                  <td>{{ isEmptyDay(row) ? '—' : row.p50_ms + ' ms' }}</td><td>{{ isEmptyDay(row) ? '—' : row.p95_ms + ' ms' }}</td>
                  <td>{{ row.run_count === 0 ? '—' : formatRate(row.success_rate) }}</td>
                </tr>
              </tbody>
            </table>
          </details>
        </template>
        <p v-else class="muted">暂无按日趋势数据。</p>
      </template>
    </details>

    <div class="pf-trace-grid">
      <!-- 左侧：运行列表 + 场景/异常筛选 -->
      <aside class="panel panel-compact pf-trace-runs" aria-label="最近运行列表">
        <div class="panel-head">
          <h3>最近运行（<span class="pf-tabular">{{ filteredRuns.length }}</span>）</h3>
        </div>
        <div class="pf-trace-filters" role="group" aria-label="按场景筛选运行" data-trace-filters>
          <button type="button" class="pf-chip-btn pf-chip-btn--compact" :class="{ 'is-active': scenarioFilter === 'ALL' }" @click="scenarioFilter = 'ALL'">全部</button>
          <button type="button" class="pf-chip-btn pf-chip-btn--compact" :class="{ 'is-active': scenarioFilter === 'COMPANION_CHAT' }" @click="scenarioFilter = 'COMPANION_CHAT'">个人助手</button>
          <button type="button" class="pf-chip-btn pf-chip-btn--compact" :class="{ 'is-active': scenarioFilter === 'INTERVIEW_REVIEW' }" @click="scenarioFilter = 'INTERVIEW_REVIEW'">面试复盘</button>
          <button type="button" class="pf-chip-btn pf-chip-btn--compact" :class="{ 'is-active': scenarioFilter === 'VIDEO_QA' }" @click="scenarioFilter = 'VIDEO_QA'">视频问答</button>
          <button type="button" class="pf-chip-btn pf-chip-btn--compact" :class="{ 'is-active': scenarioFilter === 'VIDEO_ASR' }" data-trace-filter-video-asr @click="selectScenarioFilter('VIDEO_ASR')">长课转写</button>
          <button type="button" class="pf-chip-btn pf-chip-btn--compact" :class="{ 'is-active': scenarioFilter === 'COMMENT_WATCH' }" @click="scenarioFilter = 'COMMENT_WATCH'">评论值守</button>
          <button type="button" class="pf-chip-btn pf-chip-btn--compact" :class="{ 'is-active': scenarioFilter === 'FAILED' }" @click="scenarioFilter = 'FAILED'">异常</button>
          <button type="button" class="pf-chip-btn pf-chip-btn--compact" :class="{ 'is-active': scenarioFilter === 'BLOCKED' }" data-trace-filter-blocked @click="scenarioFilter = 'BLOCKED'">安全拦截</button>
          <button type="button" class="pf-chip-btn pf-chip-btn--compact" :class="{ 'is-active': scenarioFilter === 'NOT_EXECUTED' }" data-trace-filter-not-executed @click="scenarioFilter = 'NOT_EXECUTED'">未启动</button>
        </div>
        <p v-if="!filteredRuns.length && !loadingList" class="muted">当前筛选下暂无追踪记录。</p>
        <ul v-else class="pf-run-list">
          <li v-for="run in filteredRuns" :key="runKey(run)">
            <button
              type="button"
              class="pf-run-card"
              :class="{ 'is-active': selectedSource === run.source && selectedAttemptId === run.attempt_id, 'is-failed': run.status === 'FAILED' || run.error_count > 0, 'is-blocked': run.status === 'BLOCKED' }"
              :data-trace-run="run.attempt_id"
              :data-trace-source="run.source"
              @click="selectRun(run.attempt_id, {source: run.source})"
            >
              <div class="pf-run-card__top">
                <span class="pf-badge pf-badge--brand">{{ scenarioLabel(run.scenario) }}</span>
                <span v-if="run.live_captured" class="pf-badge pf-badge--accent">实时采集</span>
                <span class="pf-badge" :class="run.status === 'FAILED' ? 'pf-badge--conflict' : (run.status === 'SUCCEEDED' ? 'pf-badge--ok' : 'pf-badge--warn')">
                  {{ STATUS_LABELS[run.status] || run.status }}
                </span>
              </div>
              <span v-if="run.source === 'LOCAL_LOG'" class="pf-badge pf-badge--neutral">本地日志（LOCAL_LOG）</span>
              <strong v-if="run.title" class="pf-run-card__title">{{ run.title }}</strong>
              <code class="pf-run-card__id">{{ run.attempt_id }}</code>
              <div v-if="run.model_slot || run.cap_reduced" class="pf-run-card__slot">
                <span v-if="run.model_slot" class="pf-badge pf-badge--neutral">{{ formatSlot(run.model_slot) }}</span>
                <span v-if="run.cap_reduced" class="pf-badge pf-badge--warn">历史上限估计</span>
              </div>
              <div class="pf-run-card__metrics pf-tabular">
                <span>总耗时 {{ run.total_ms }}ms</span>
                <span v-if="run.ttft_ms !== null && run.ttft_ms !== undefined">TTFT {{ run.ttft_ms }}ms</span>
                <span v-if="formatCacheHit(run)">命中 {{ formatCacheHit(run) }}</span>
              </div>
            </button>
          </li>
        </ul>
      </aside>

      <!-- 中间：交互式 DAG 执行图 + 同步时间线瀑布 + 六阶段瀑布 + 工具计划 + 调用账本 -->
      <section class="panel panel-compact pf-trace-canvas" aria-label="执行图谱与时间线">
        <div class="panel-head">
          <div>
            <h3>{{ detail?.title || '执行图谱与时间线' }}</h3>
            <p v-if="detail" class="muted pf-tabular">
              <span v-if="selectedSource === 'LOCAL_LOG'">本地日志（LOCAL_LOG） · </span>
              {{ detail.attempt_id }} · {{ detail.dag?.span_count ?? nodes.length }} 步 ·
              模型 {{ detail.dag?.model_count ?? 0 }} 次 · 工具 {{ detail.dag?.tool_count ?? 0 }} 次 ·
              异常 {{ detail.dag?.error_count ?? 0 }}
            </p>
          </div>
          <div class="pf-mode-switch" role="tablist" aria-label="视图模式">
            <button v-for="(tab, index) in viewTabs" :id="traceId + '-tab-' + tab.id" :key="tab.id"
              type="button" role="tab" class="pf-chip-btn"
              :class="{ 'is-active': activeTab === tab.id }" :aria-selected="activeTab === tab.id"
              :aria-controls="traceId + '-panel-' + tab.id" :tabindex="activeTab === tab.id ? 0 : -1"
              :data-trace-view="tab.view" :data-trace-subview="tab.id === 'raw' ? 'raw' : undefined"
              @click="activateTab(tab.id)" @keydown="onTabKey($event, index)">
              {{ tab.label }}
            </button>
          </div>
        </div>

        <!-- 临界路径瓶颈高亮条 -->
        <div v-if="bottleneckInfo && viewMode !== 'compare'" class="pf-trace-bottleneck-bar" data-trace-bottleneck>
          <span class="pf-badge pf-badge--warn">临界路径瓶颈</span>
          <button type="button" class="pf-link-btn" @click="selectedNodeId = bottleneckInfo.nodeId">
            <strong>{{ bottleneckInfo.name }}</strong>
          </button>
          <span v-if="bottleneckInfo.sharePct !== null" class="muted pf-tabular">占总耗时 {{ bottleneckInfo.sharePct }}%</span>
          <div class="pf-inline-actions" style="margin-left:auto">
            <button v-for="tp in [{id:'ALL',label:'全部'},{id:'model',label:'模型'},{id:'tool',label:'工具'},{id:'gate',label:'门控'}]"
              :key="tp.id" type="button" class="pf-chip-btn pf-chip-btn--compact"
              :class="{ 'is-active': spanTypeFilter === tp.id }"
              @click="spanTypeFilter = tp.id">{{ tp.label }}</button>
          </div>
        </div>

        <div v-for="tab in viewTabs" :id="traceId + '-panel-' + tab.id" :key="tab.id" role="tabpanel"
          :aria-labelledby="traceId + '-tab-' + tab.id" :hidden="activeTab !== tab.id" tabindex="0">
          <template v-if="activeTab === tab.id">
        <!-- A/B 对比面板 -->
        <section v-if="viewMode === 'compare'" class="pf-trace-compare-panel" data-trace-compare-panel>
          <p v-if="selectedSource === 'LOCAL_LOG'" class="muted">仅在浏览器内对照本地日志，请导入两条运行记录。</p>
          <div class="pf-trace-compare-controls">
            <label>
              <span>基准运行 A</span>
              <select v-model="compareIdA" aria-label="选择基准运行 A">
                <option v-for="r in compareRuns" :key="`cmp-a-${r.attempt_id}`" :value="r.attempt_id">
                  {{ scenarioLabel(r.scenario) }} · {{ r.attempt_id.slice(0, 18) }} ({{ r.total_ms }}ms)
                </option>
              </select>
            </label>
            <label>
              <span>候选运行 B</span>
              <select v-model="compareIdB" aria-label="选择候选运行 B">
                <option v-for="r in compareRuns" :key="`cmp-b-${r.attempt_id}`" :value="r.attempt_id">
                  {{ scenarioLabel(r.scenario) }} · {{ r.attempt_id.slice(0, 18) }} ({{ r.total_ms }}ms)
                </option>
              </select>
            </label>
            <button type="button" class="btn btn-primary btn-sm" :disabled="compareLoading || !compareIdA || !compareIdB || compareIdA === compareIdB" @click="runCompare">
              {{ compareLoading ? '对比中…' : '执行对比' }}
            </button>
          </div>
          <p v-if="compareChanged && !compareResult" class="muted" role="status">对比对象已变更，点击执行对比刷新</p>
          <div v-if="compareResult" class="pf-trace-compare-grid pf-tabular" data-trace-compare-result :data-verdict="compareResult.diff.verdict">
            <div class="panel panel-compact pf-compare-kpi">
              <span class="muted">综合判定</span>
              <strong class="pf-badge" :class="compareResult.diff?.verdict === 'FASTER' ? 'pf-badge--ok' : (compareResult.diff?.verdict === 'SLOWER' ? 'pf-badge--conflict' : 'pf-badge--neutral')">
                {{ {FASTER: '候选更快 (FASTER)', SLOWER: '候选变慢 (SLOWER)', SIMILAR: '性能相近 (SIMILAR)', DESCRIPTIVE_ONLY: compareResult.description}[compareResult.diff?.verdict] || '未提供判定' }}
              </strong>
            </div>
            <div class="panel panel-compact pf-compare-kpi">
              <span class="muted">总耗时变化 (B - A)</span>
              <strong :class="compareDeltaClass(compareResult.diff?.total_ms_delta)">
                {{ compareResult.diff?.total_ms_delta > 0 ? '+' : '' }}{{ compareResult.diff?.total_ms_delta == null ? '未上报' : compareResult.diff.total_ms_delta + ' ms' }}
                <small v-if="compareResult.diff?.total_ms_pct != null">({{ compareResult.diff.total_ms_pct > 0 ? '+' : '' }}{{ compareResult.diff.total_ms_pct }}%)</small>
              </strong>
            </div>
            <div class="panel panel-compact pf-compare-kpi">
              <span class="muted">首字 TTFT 变化</span>
              <strong :class="compareDeltaClass(compareResult.diff?.ttft_ms_delta)">
                {{ compareResult.diff?.ttft_ms_delta != null ? `${compareResult.diff.ttft_ms_delta > 0 ? '+' : ''}${compareResult.diff.ttft_ms_delta} ms` : '未上报' }}
              </strong>
            </div>
            <div class="panel panel-compact pf-compare-kpi">
              <span class="muted">Token 消耗变化</span>
              <strong>{{ compareResult.diff?.total_tokens_delta != null ? `${compareResult.diff.total_tokens_delta > 0 ? '+' : ''}${compareResult.diff.total_tokens_delta}` : '未上报' }}</strong>
            </div>
          </div>

          <table v-if="compareResult?.baseline && compareResult?.candidate" class="pf-ledger-table pf-compare-table pf-tabular" data-trace-compare-table>
            <thead>
              <tr><th>对比维度</th><th>基准 A · {{ compareResult.baseline.attempt_id }}</th><th>候选 B · {{ compareResult.candidate.attempt_id }}</th></tr>
            </thead>
            <tbody>
              <tr><td>场景 / 状态</td><td>{{ scenarioLabel(compareResult.baseline.scenario) }} · {{ STATUS_LABELS[compareResult.baseline.status] || compareResult.baseline.status }}</td><td>{{ scenarioLabel(compareResult.candidate.scenario) }} · {{ STATUS_LABELS[compareResult.candidate.status] || compareResult.candidate.status }}</td></tr>
              <tr><td>总响应耗时</td><td>{{ compareResult.baseline.total_ms }} ms</td><td>{{ compareResult.candidate.total_ms }} ms</td></tr>
              <tr><td>首字 TTFT</td><td>{{ compareResult.baseline.ttft_ms != null ? `${compareResult.baseline.ttft_ms} ms` : '未上报' }}</td><td>{{ compareResult.candidate.ttft_ms != null ? `${compareResult.candidate.ttft_ms} ms` : '未上报' }}</td></tr>
              <tr><td>生成速率</td><td>{{ compareResult.baseline.decode_tps != null ? `${compareResult.baseline.decode_tps} tok/s` : '未上报' }}</td><td>{{ compareResult.candidate.decode_tps != null ? `${compareResult.candidate.decode_tps} tok/s` : '未上报' }}</td></tr>
              <tr><td>总 Token / 前缀命中</td><td>{{ compareResult.baseline.total_tokens != null ? compareResult.baseline.total_tokens : '未上报' }} / {{ compareResult.baseline.prefix_hit_ratio != null ? `${(compareResult.baseline.prefix_hit_ratio * 100).toFixed(1)}%` : '—' }}</td><td>{{ compareResult.candidate.total_tokens != null ? compareResult.candidate.total_tokens : '未上报' }} / {{ compareResult.candidate.prefix_hit_ratio != null ? `${(compareResult.candidate.prefix_hit_ratio * 100).toFixed(1)}%` : '—' }}</td></tr>
              <tr><td>执行步数 / 异常</td><td>{{ compareResult.baseline.span_count ?? '—' }} 步 · {{ compareResult.baseline.error_count ?? 0 }} 异常</td><td>{{ compareResult.candidate.span_count ?? '—' }} 步 · {{ compareResult.candidate.error_count ?? 0 }} 异常</td></tr>
            </tbody>
          </table>
        </section>

        <!-- 模型槽位 / 推理等级 / 自适应输出上限运行指标条 -->
        <div v-if="runtimeSlotMeta" class="pf-slot-strip" data-runtime-slot-badges>
          <span
            v-if="runtimeSlotMeta.slotLabel"
            class="pf-badge"
            :class="runtimeSlotMeta.isAuxiliary ? 'pf-badge--accent' : 'pf-badge--brand'"
            data-model-slot
          >
            <Icon name="cpu" :size="12" />{{ runtimeSlotMeta.slotLabel }}
          </span>
          <span v-if="runtimeSlotMeta.effortLabel" class="pf-badge pf-badge--neutral" data-reasoning-effort>
            推理等级 · {{ runtimeSlotMeta.effortLabel }}
          </span>
          <span v-if="runtimeSlotMeta.cap !== null" class="pf-badge pf-badge--neutral pf-tabular" data-fitted-output-cap>
            末次请求上限 {{ runtimeSlotMeta.cap }} tokens
          </span>
          <span v-if="runtimeSlotMeta.capReduced" class="pf-badge pf-badge--warn" data-cap-reduced>
            <Icon name="sparkle" :size="11" />历史估计值
          </span>
        </div>

        <p v-if="loadingDetail && viewMode !== 'compare'" class="muted">正在载入运行诊断…</p>
        <p v-else-if="viewMode !== 'compare' && detail && !nodes.length" class="muted">该运行暂未记录结构化 Span。</p>

        <!-- 交互式 SVG DAG 执行图 -->
        <TraceDagGraph
          v-if="!loadingDetail && nodes.length && viewMode === 'tree' && graphSubMode === 'dag'"
          :nodes="nodes"
          :edges="dagEdges"
          :selected-node-id="selectedNode?.node_id || ''"
          :hovered-node-id="hoveredNodeId"
          :scenario-label="scenarioLabel(detail?.scenario) || '本次运行'"
          :total-ms="latencySplit.total"
          :span-type-filter="spanTypeFilter"
          @select="selectedNodeId = $event"
          @hover="hoveredNodeId = $event"
        />

        <!-- 原始缩进树节点列表 -->
        <ul v-if="!loadingDetail && nodes.length && viewMode === 'tree' && graphSubMode === 'raw'" class="pf-dag-tree" data-trace-tree>
          <li
            v-for="node in treeNodes"
            :key="node.node_id"
            :style="{ paddingLeft: `${node.depth * 18}px` }"
          >
            <button
              type="button"
              class="pf-span-node"
              :class="{ 'is-selected': selectedNode?.node_id === node.node_id, 'is-error': node.status === 'error', 'is-skipped': isNotExecutedNode(node) }"
              :data-trace-node="node.node_id"
              @click="selectedNodeId = node.node_id"
            >
              <span class="pf-badge pf-badge--neutral pf-tabular">#{{ node.seq }}</span>
              <span class="pf-badge" :class="node.type === 'model' ? 'pf-badge--brand' : (node.type === 'tool' ? 'pf-badge--accent' : 'pf-badge--neutral')">
                {{ node.type }}
              </span>
              <strong class="pf-span-node__name">{{ node.name }}</strong>
              <span class="pf-span-node__dur pf-tabular">{{ isNotExecutedNode(node) ? '未启动' : `${node.duration_ms ?? 0} ms` }}</span>
              <span class="pf-badge" :class="node.status === 'error' ? 'pf-badge--conflict' : (isNotExecutedNode(node) ? 'pf-badge--neutral' : 'pf-badge--ok')">
                {{ node.reason_code || node.error_code || node.status }}
              </span>
            </button>
          </li>
        </ul>

        <!-- 同步甘特执行时间线（与上方 DAG 双向联动 + 精准刻度对齐） -->
        <div v-if="!loadingDetail && nodes.length && (viewMode === 'timeline' || (viewMode === 'tree' && graphSubMode === 'dag'))" class="pf-gantt-wrap" data-trace-timeline>
          <div class="pf-gantt-ruler pf-tabular">
            <span class="pf-gantt-ruler__label">执行时间线</span>
            <div class="pf-gantt-ruler__ticks">
              <span>{{ timelineRuler.start }}</span>
              <span>{{ timelineRuler.mid }}</span>
              <span>{{ timelineRuler.end }}</span>
            </div>
            <span class="pf-gantt-ruler__dur">耗时 / 占比</span>
          </div>
          <div class="pf-gantt-list">
            <button
              v-for="node in filteredNodes"
              :key="node.node_id"
              type="button"
              class="pf-gantt-row"
              :class="{
                'is-selected': selectedNode?.node_id === node.node_id,
                'is-hovered': hoveredNodeId === node.node_id,
                'is-error': node.status === 'error',
                'is-skipped': isNotExecutedNode(node),
                'is-bottleneck': bottleneckInfo?.nodeId === node.node_id,
              }"
              :data-trace-node="node.node_id"
              :title="`${node.name}: ${node.at_ms || 0}ms → ${(node.at_ms || 0) + (node.duration_ms || 0)}ms (${node.duration_ms || 0}ms · ${nodeSharePct(node)}%)`"
              @click="selectedNodeId = node.node_id"
              @mouseenter="hoveredNodeId = node.node_id"
              @mouseleave="hoveredNodeId = ''"
            >
              <span class="pf-gantt-label" :title="node.name">{{ node.name }}</span>
              <span class="pf-gantt-track">
                <i class="pf-gantt-gridline" style="left:25%" aria-hidden="true"></i>
                <i class="pf-gantt-gridline" style="left:50%" aria-hidden="true"></i>
                <i class="pf-gantt-gridline" style="left:75%" aria-hidden="true"></i>
                <span
                  v-if="!isNotExecutedNode(node)"
                  class="pf-gantt-bar"
                  :class="`is-${node.status === 'error' ? 'error' : (node.status === 'blocked' ? 'blocked' : node.type)}`"
                  :style="timelineBarStyle(node)"
                ></span>
              </span>
              <span class="pf-gantt-dur pf-tabular">{{ isNotExecutedNode(node) ? '未启动' : `${node.duration_ms ?? 0}ms · ${nodeSharePct(node)}%` }}</span>
            </button>
          </div>
        </div>

          </template>
        </div>

        <section v-if="windowStages.length" class="pf-trace-window-stages" aria-label="长课窗口检查点与发布状态" data-trace-window-stages>
          <div class="pf-subcard__head">
            <div>
              <h4>长课窗口检查点</h4>
              <p class="muted">按窗口保存状态与调用账本对齐，未知结果不会被当作完成。</p>
            </div>
            <span class="pf-badge" :class="detail.captions_published === true ? 'pf-badge--ok' : 'pf-badge--warn'">
              {{ detail.captions_published === true ? '已发布 · 可供问答引用' : detail.captions_published === false ? '未发布 · 不进入问答证据库' : '发布状态待确认' }}
            </span>
          </div>
          <div class="pf-trace-window-stages__summary pf-tabular">
            <span>已提交 {{ windowLedgerSummary.committed }} / {{ windowStages.length }}</span>
            <span>已复用 {{ windowLedgerSummary.reused }}</span>
            <span :class="windowLedgerSummary.unknown || windowLedgerSummary.unknownCharged ? 'pf-text-conflict' : ''">外部结果未知 {{ windowLedgerSummary.unknown }}</span>
            <span v-if="windowLedgerSummary.unknownCharged" class="pf-text-conflict">未知已保守计费 {{ windowLedgerSummary.unknownCharged }}</span>
            <span>用量 {{ USAGE_LABELS[windowLedgerSummary.usageStatus] || windowLedgerSummary.usageStatus }}</span>
          </div>
          <div class="pf-trace-window-stages__list">
            <article v-for="stage in windowStages" :key="`${stage.window_index}-${stage.start_ms}-${stage.end_ms}`" class="pf-trace-window-stage">
              <div class="pf-trace-window-stage__top">
                <strong>窗口 {{ (windowStageIndex(stage) ?? 0) + 1 }} · {{ formatWindowRange(stage.start_ms, stage.end_ms) }}</strong>
                <span class="pf-badge" :class="stage.reused ? 'pf-badge--accent' : (stage.status === 'COMPLETED' ? 'pf-badge--ok' : (stage.status === 'UNKNOWN' || stage.status === 'FAILED' ? 'pf-badge--conflict' : 'pf-badge--warn'))">
                  <Icon v-if="stage.reused" name="refresh" :size="12" />{{ stage.reused ? '已复用' : windowStageLabel(stage.status) }}
                </span>
              </div>
              <div class="pf-trace-window-stage__meta pf-tabular">
                <span v-if="stage.call_id">Call {{ shortTraceId(stage.call_id) }}</span>
                <span v-if="stage.ledger_state" :class="stage.ledger_state === 'UNKNOWN' || stage.ledger_state === 'UNKNOWN_CHARGED' ? 'pf-text-conflict' : ''">账本 {{ ledgerStateLabel(stage.ledger_state) }}<template v-if="stage.ledger_state === 'UNKNOWN'">，未记为零成本</template></span>
                <span v-if="stage.failure_code">原因码 {{ stage.failure_code }}</span>
                <span v-if="stage.blocked_by">阻断 {{ stage.blocked_by }}</span>
              </div>
            </article>
          </div>
          <p v-if="windowPublishBlocker" class="pf-trace-window-stages__blocked" role="status">发布步骤未执行，阻断关系：publish_captions ← {{ windowPublishBlocker }}</p>
        </section>

        <section v-if="detail" class="pf-stage-breakdown" aria-label="六阶段耗时瀑布图" data-stage-breakdown>
          <div class="pf-subcard__head">
            <h4>六阶段耗时瀑布图</h4>
            <span class="pf-badge pf-badge--neutral">阶梯占比 · 未记录保持诚实</span>
          </div>
          <div v-for="stage in stageRows" :key="stage.name" class="pf-stage-row">
            <span class="pf-stage-row__name"><strong>{{ stage.name }}</strong><small>{{ stage.label }}</small></span>
            <span class="pf-stage-row__track">
              <span
                v-if="stage.duration !== null && stage.widthPct > 0"
                class="pf-stage-row__bar"
                :style="{ left: `${stage.offsetPct.toFixed(1)}%`, width: `${stage.widthPct.toFixed(1)}%` }"
              ></span>
            </span>
            <span class="pf-stage-row__duration pf-tabular">
              {{ stage.duration === null ? '未记录' : `${stage.duration} ms · ${stage.sharePct}%` }}
            </span>
          </div>
        </section>

        <section v-if="detail" class="pf-trace-tool-plan" aria-label="工具调用计划" data-trace-tool-plan>
          <span class="pf-trace-tool-plan__label">工具调用计划</span>
          <span class="pf-badge pf-badge--neutral pf-tabular">计划 {{ toolPlan.counts.planned }}</span>
          <span class="pf-badge pf-badge--ok pf-tabular">已执行 {{ toolPlan.counts.executed }}</span>
          <span class="pf-badge pf-tabular" :class="toolPlan.counts.not_executed ? 'pf-badge--warn' : 'pf-badge--neutral'">
            未执行 {{ toolPlan.counts.not_executed }}
          </span>
          <span v-if="toolPlan.counts.blocked" class="pf-badge pf-badge--warn pf-tabular">已拦截 {{ toolPlan.counts.blocked }}</span>
          <span v-if="toolPlan.counts.skipped" class="pf-badge pf-badge--neutral pf-tabular">已跳过 {{ toolPlan.counts.skipped }}</span>
          <div v-if="toolPlan.inactive.length" class="pf-trace-tool-plan__skipped">
            <button
              v-for="tool in toolPlan.inactive"
              :key="tool.id"
              type="button"
              class="pf-trace-tool-chip"
              @click="selectTool(tool)"
            >
              {{ tool.name }} ↗
            </button>
          </div>
        </section>

        <section v-if="callLedgerRows.length" class="pf-call-ledger" aria-label="持久调用账本明细" data-trace-call-ledger>
          <div class="pf-subcard__head"><h4>持久调用账本（Call Ledger）</h4><span class="pf-badge pf-badge--ok">{{ callLedgerRows.length }} 条</span></div>
          <div class="pf-ledger-scroll">
            <table class="pf-ledger-table pf-tabular">
              <thead><tr><th>Call ID</th><th>状态</th><th>上报</th><th>预留/结算</th><th>In / Out</th></tr></thead>
              <tbody>
                <tr v-for="c in callLedgerRows" :key="c.call_id">
                  <td><code :title="String(c.call_id || '')">{{ String(c.call_id || '').length > 18 ? String(c.call_id).slice(0, 18) + '…' : String(c.call_id || '') }}</code></td>
                  <td><span class="pf-badge" :class="c.state === 'COMMITTED' ? 'pf-badge--ok' : 'pf-badge--warn'">{{ c.state }}</span></td>
                  <td>{{ USAGE_LABELS[c.usage_status] || c.usage_status }}</td>
                  <td>{{ c.reserved_units }} / {{ c.settled_units }}</td>
                  <td>{{ c.input_tokens ?? '—' }} / {{ c.output_tokens ?? '—' }}</td>
                </tr>
              </tbody>
            </table>
          </div>
        </section>
      </section>

      <!-- 右侧：选中节点详情置顶 + 双 SVG 甜甜圈 + Token 堆叠条 + 模型配置卡 -->
      <aside class="pf-trace-inspector" aria-label="诊断详情检视">
        <article v-if="detailError" class="panel panel-compact" data-trace-detail-error>
          <template v-if="selectedSource === 'LOCAL_LOG'">
            <p role="alert">本地日志（LOCAL_LOG）仅在当前页面保留，请重新导入。</p>
            <button type="button" class="btn btn-ghost btn-sm" @click="triggerImportFile">重新导入</button>
          </template>
          <template v-else>
            <p role="alert">无法载入该运行的诊断详情。</p>
            <button type="button" class="btn btn-ghost btn-sm" @click="selectRun(selectedAttemptId, {source: selectedSource})">重新加载</button>
          </template>
        </article>
        <article v-if="lifecycleEnvelopeSummary" class="panel panel-compact pf-trace-lifecycle-envelope" data-trace-lifecycle-envelope>
          <div class="pf-subcard__head"><h4>生命周期摘要</h4><span class="pf-badge pf-badge--neutral">只读</span></div>
          <div class="pf-trace-lifecycle-envelope__badges">
            <span class="pf-badge pf-badge--neutral">投递路径 · {{ lifecycleEnvelopeSummary.deliveryPath }}（{{ lifecycleEnvelopeSummary.deliveryPathLabel }}）</span>
            <span class="pf-badge pf-badge--neutral">证据完成度 · {{ lifecycleEnvelopeSummary.evidence }}</span>
            <span class="pf-badge" :class="lifecycleEnvelopeSummary.publish === 'ELIGIBLE' || lifecycleEnvelopeSummary.publish === 'QUALIFIED' || lifecycleEnvelopeSummary.publish === 'PUBLISHABLE' ? 'pf-badge--ok' : 'pf-badge--warn'">发布资格 · {{ lifecycleEnvelopeSummary.publishLabel }} ({{ lifecycleEnvelopeSummary.publish }})</span>
            <span class="pf-badge pf-badge--neutral">用量 · {{ lifecycleEnvelopeSummary.usage }}</span>
            <span class="pf-badge" :class="lifecycleEnvelopeSummary.responseModelRecorded ? 'pf-badge--ok' : 'pf-badge--warn'">{{ lifecycleEnvelopeSummary.responseModelRecorded ? '响应模型已记录' : '响应模型未上报' }}</span>
          </div>
        </article>
        <article v-if="selectedNode" class="panel panel-compact pf-span-hero-card" data-span-inspector>
          <div class="pf-subcard__head">
            <h4>{{ selectedNode.name }}</h4>
            <div class="pf-inline-actions">
              <span v-if="bottleneckInfo?.nodeId === selectedNode.node_id" class="pf-badge pf-badge--warn">瓶颈 {{ nodeSharePct(selectedNode) }}%</span>
              <span class="pf-badge" :class="selectedNode.status === 'error' ? 'pf-badge--conflict' : (selectedNode.status === 'blocked' ? 'pf-badge--warn' : (isNotExecutedNode(selectedNode) ? 'pf-badge--neutral' : 'pf-badge--ok'))">
                {{ selectedNode.reason_code || selectedNode.error_code || (isNotExecutedNode(selectedNode) ? '未启动' : selectedNode.status) }}
              </span>
            </div>
          </div>
          <dl class="pf-span-fields pf-tabular">
            <div><dt>seq / node</dt><dd>#{{ selectedNode.seq }} · {{ selectedNode.node_id }}</dd></div>
            <div><dt>type / parent</dt><dd>{{ selectedNode.type }} ← {{ selectedNode.parent_id || 'ROOT' }}</dd></div>
            <div><dt>at_ms</dt><dd>{{ formatStamp(selectedNode.at_ms || 0, { millis: true }) }}</dd></div>
            <div><dt>duration_ms</dt><dd>{{ isNotExecutedNode(selectedNode) ? '未启动' : `${selectedNode.duration_ms ?? '—'} ms (${nodeSharePct(selectedNode)}%)` }}</dd></div>
            <div v-if="isNotExecutedNode(selectedNode)"><dt>blocked_by</dt><dd><button v-if="blockedByNode" type="button" class="pf-link-btn" data-blocked-by-link @click="selectBlockedBy">{{ blockedByNode.node_id }}</button><span v-else>—</span></dd></div>
            <div v-if="selectedNode.cache_state"><dt>cache_state</dt><dd>{{ selectedNode.cache_state === 'hit' ? '⚡ 缓存命中 (hit)' : selectedNode.cache_state }}</dd></div>
            <div v-if="selectedNode.hit_count !== null && selectedNode.hit_count !== undefined"><dt>hit_count</dt><dd>{{ selectedNode.hit_count }} 条</dd></div>
            <div v-if="selectedNode.bytes !== null && selectedNode.bytes !== undefined"><dt>bytes</dt><dd>{{ selectedNode.bytes >= 1024 ? `${(selectedNode.bytes / 1024).toFixed(1)} KiB` : `${selectedNode.bytes} B` }}</dd></div>
          </dl>
          <div v-if="selectedNode.compaction" class="pf-compaction-box pf-tabular" data-compaction-stats>
            <strong>上下文滑动压缩统计</strong>
            <p>{{ selectedNode.compaction.trigger }} · 覆盖 {{ selectedNode.compaction.source_messages }} 条消息</p>
            <p>{{ (selectedNode.compaction.input_bytes / 1024).toFixed(1) }} KiB → {{ (selectedNode.compaction.output_bytes / 1024).toFixed(1) }} KiB（节省 {{ Math.round((selectedNode.compaction.saved_bytes / Math.max(1, selectedNode.compaction.input_bytes)) * 100) }}%）</p>
          </div>
          <p class="muted pf-span-privacy">
            仅保留脱敏结构元数据（零原文落盘 · {{ detail?.created_at ? formatDateTime(detail.created_at) : '—' }}）。
          </p>
          <button type="button" class="pf-link-btn" @click="showRawJson = !showRawJson">
            {{ showRawJson ? '收起脱敏 Span JSON' : '查看脱敏 Span JSON' }}
          </button>
          <pre v-if="showRawJson" class="pf-span-raw-json">{{ JSON.stringify(sanitizeImportedSpan(selectedNode), null, 2) }}</pre>
        </article>

        <div v-if="detail" class="pf-dual-donuts">
          <article class="panel panel-compact">
            <h4>上下文构成</h4>
            <ContextDonut
              :total-tokens="detail.context_breakdown?.total_context_tokens || 0"
              :total-bytes="detail.context_breakdown?.estimated_total_bytes || 0"
              :budget-bytes="detail.context_breakdown?.budget_bytes || 98304"
              :segments="detail.context_breakdown?.segments || []"
            />
          </article>

          <article class="panel panel-compact">
            <h4>响应耗时</h4>
            <LatencyDonut
              :total-ms="latencySplit.total"
              :ttft-ms="latencySplit.hasTtft ? latencySplit.ttft : null"
              :generation-ms="latencySplit.hasTtft ? latencySplit.gen : null"
              :decode-tps="latencySplit.decodeTps"
            />
            <div v-if="latencySplit.hasTtft" class="pf-ttft-bar" data-ttft-split>
              <span class="pf-ttft-bar__ttft" :style="{ width: `${latencySplit.ttftPct}%` }" :title="`首 Token · TTFT ${latencySplit.ttft}ms (${latencySplit.ttftPct}%)`"></span>
              <span class="pf-ttft-bar__gen" :style="{ width: `${latencySplit.genPct}%` }" :title="`后续响应 ${latencySplit.gen}ms (${latencySplit.genPct}%)`"></span>
            </div>
            <div v-if="latencySplit.hasTtft" class="pf-ttft-caption pf-tabular">
              <span>TTFT {{ latencySplit.ttftPct }}%</span>
              <span>后续生成 {{ latencySplit.genPct }}%</span>
            </div>
          </article>
        </div>

        <article v-if="detail" class="panel panel-compact">
          <div class="pf-subcard__head">
            <h4>Token 分布与前缀缓存命中率</h4>
            <span class="pf-badge pf-badge--neutral">{{ USAGE_LABELS[detail.tokens?.usage_status] || detail.tokens?.usage_status || '未上报' }}</span>
          </div>
          <p v-if="hasUsage && !tokenBar" class="muted">{{ usageHint }}</p>
          <div v-if="tokenBar" class="pf-token-stack" data-token-stack>
            <div class="pf-token-stack__total pf-tabular"><strong>{{ tokenBar.total.toLocaleString() }}</strong> <span>Tokens</span></div>
            <div class="pf-token-stack__bar" aria-hidden="true">
              <span class="is-cached" :style="{ width: `${tokenBar.cachedPct}%` }" :title="`缓存命中 ${tokenBar.cached}`"></span>
              <span class="is-uncached" :style="{ width: `${tokenBar.uncachedPct}%` }" :title="`未命中输入 ${tokenBar.uncached}`"></span>
              <span class="is-output" :style="{ width: `${tokenBar.outputPct}%` }" :title="`输出 ${tokenBar.output}`"></span>
            </div>
            <div class="pf-token-stack__legend pf-tabular">
              <span class="is-cached-dot">● 缓存命中 {{ tokenBar.cached }}</span>
              <span class="is-uncached-dot">● 输入未命中 {{ tokenBar.uncached }}</span>
              <span class="is-output-dot">● 输出 {{ tokenBar.output }}</span>
            </div>
          </div>
          <dl v-if="hasUsage" class="pf-token-ledger pf-tabular">
            <div><dt>输入 Tokens</dt><dd>{{ detail.tokens?.input_tokens ?? '—' }}</dd></div>
            <div><dt>输出 Tokens</dt><dd>{{ detail.tokens?.output_tokens ?? '—' }}</dd></div>
            <div><dt>总计 Tokens</dt><dd>{{ detail.tokens?.total_tokens ?? '—' }}</dd></div>
            <div><dt>前缀命中 Tokens</dt><dd>{{ detail.tokens?.cached_tokens ?? '—' }}</dd></div>
          </dl>
          <div class="pf-prefix-meter">
            <div class="pf-prefix-meter__head pf-tabular">
              <span>前缀缓存命中率</span>
              <strong data-prefix-hit>{{ prefixHitPct || '未上报' }}</strong>
            </div>
            <div v-if="prefixHitPct" class="pf-bar-track" aria-hidden="true">
              <span class="pf-bar-fill pf-bar-fill--ok" :style="{ width: prefixHitPct }"></span>
            </div>
          </div>
        </article>

        <article v-if="detail && runtimeSlotMeta" class="panel panel-compact" data-model-config-card>
          <div class="pf-subcard__head">
            <h4>模型情况与槽位配置</h4>
            <span class="pf-badge pf-badge--neutral">{{ detail.dag?.model_count ?? 0 }} 次调用</span>
          </div>
          <dl class="pf-span-fields pf-tabular">
            <div><dt>模型槽位</dt><dd>{{ runtimeSlotMeta.slotLabel || '—' }}</dd></div>
            <div><dt>推理等级</dt><dd>{{ runtimeSlotMeta.effortLabel || '—' }}</dd></div>
            <div><dt>末次输出上限</dt><dd>{{ runtimeSlotMeta.cap !== null ? `${runtimeSlotMeta.cap} tok` : '未记录' }}</dd></div>
            <div><dt>上限收缩</dt><dd>{{ runtimeSlotMeta.capReduced ? '是（历史估计）' : '否' }}</dd></div>
          </dl>
        </article>
      </aside>
    </div>
  </section>
</template>

<style scoped>
.pf-trace-lifecycle-envelope__badges {
  display: flex;
  flex-wrap: wrap;
  gap: 6px;
}
</style>
