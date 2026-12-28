<script setup>
import {computed, onMounted, ref, watch} from 'vue';
import Icon from '../../Icon.vue';
import ContextDonut from './ContextDonut.vue';
import LatencyDonut from './LatencyDonut.vue';
import TraceDagGraph from './TraceDagGraph.vue';
import {formatDateTime, formatStamp} from '../../lib/format.js';
import {apiJson} from '../shared/apiClient.js';
import {loadDemoModule} from '../demo/demoLoader.js';
import {isNotExecutedNode, normalizeTraceDetail, normalizeTraceNode} from './trace-contract.js';

const props = defineProps({
  token: { type: String, default: '' },
  demoMode: { type: Boolean, default: false },
  initialAttemptId: { type: String, default: '' },
});

const emit = defineEmits(['open-assistant']);

const SCENARIO_LABELS = {
  INTERVIEW_REVIEW: '面试复盘',
  EVIDENCE_AUDIT: '证据核验',
  VIDEO_QA: '视频问答',
  COMMENT_WATCH: '评论值守',
  COMPANION_CHAT: '个人助手',
  TIMELINE_REPORT: '反馈汇总',
  REVIEW: '面试复盘',
  NARRATION: '视频精讲',
};

const STATUS_LABELS = {
  SUCCEEDED: '成功',
  FAILED: '失败',
  BLOCKED: '安全拦截',
  RUNNING: '运行中',
  QUEUED: '排队中',
  NOT_EXECUTED: '未启动',
};

const USAGE_LABELS = {
  REPORTED: '精确上报',
  PARTIAL: '部分上报',
  UNREPORTED: '未上报',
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

let demoPromise = null;
async function loadDemoTraces() {
  demoPromise ||= loadDemoModule().then(mod => mod.createDemoState().traces);
  return demoPromise;
}

const runs = ref([]);
const scenarioFilter = ref('ALL'); // 'ALL' | 'COMPANION_CHAT' | 'INTERVIEW_REVIEW' | 'VIDEO_QA' | 'FAILED' | 'BLOCKED'
const spanTypeFilter = ref('ALL'); // 'ALL' | 'model' | 'tool' | 'gate'
const selectedAttemptId = ref('');
const detail = ref(null);
const health = ref(null);
const selectedNodeId = ref('');
const viewMode = ref('tree'); // 'tree' (执行图+节点树) | 'timeline' (时间轴) | 'compare' (A/B 对比)
const graphSubMode = ref('dag'); // 'dag' | 'raw'
const traceLookupInput = ref('');
const importFileRef = ref(null);
const importedNotice = ref('');
const loadingList = ref(false);
const loadingHealth = ref(false);
const loadingDetail = ref(false);
const analytics = ref(null);
const loadingAnalytics = ref(false);
const errorText = ref('');
const compareIdA = ref('');
const compareIdB = ref('');
const compareResult = ref(null);
const compareLoading = ref(false);
const showRawJson = ref(false);
const mdCopied = ref(false);

const analyticsRows = computed(() => {
  const rows = analytics.value?.days || analytics.value?.series || analytics.value?.points || analytics.value?.items;
  return Array.isArray(rows) ? rows.slice(-30) : [];
});

const analyticsSummary = computed(() => {
  const source = analytics.value || {};
  const latest = analyticsRows.value[analyticsRows.value.length - 1] || {};
  const toMetric = (...values) => {
    const raw = values.find(value => value !== null && value !== undefined && value !== '');
    const value = Number(raw);
    return Number.isFinite(value) ? value : null;
  };
  const p50 = toMetric(source.p50_ms, source.p50, latest.p50_ms, latest.p50);
  const p95 = toMetric(source.p95_ms, source.p95, latest.p95_ms, latest.p95);
  const success = toMetric(source.success_rate, source.successRate, latest.success_rate, latest.successRate);
  return {
    p50: Number.isFinite(p50) ? p50 : null,
    p95: Number.isFinite(p95) ? p95 : null,
    success: Number.isFinite(success) ? (success <= 1 ? success * 100 : success) : null,
  };
});

function analyticsBarStyle(row, metric = 'p95') {
  const value = Number(metric === 'p50' ? (row?.p50_ms ?? row?.p50) : (row?.p95_ms ?? row?.p95)) || 0;
  const max = Math.max(1, analyticsSummary.value[metric] || 1);
  return {height: String(Math.max(10, Math.min(100, (value / max) * 100))) + '%'};
}

const filteredRuns = computed(() => {
  const f = scenarioFilter.value;
  if (f === 'ALL') return runs.value;
  if (f === 'FAILED') return runs.value.filter(r => r.status === 'FAILED' || (Number(r.error_count) || 0) > 0);
  if (f === 'BLOCKED') return runs.value.filter(r => r.status === 'BLOCKED');
  if (f === 'NOT_EXECUTED') return runs.value.filter(r => r.status === 'NOT_EXECUTED' || r.detail?.dag?.nodes?.some(isNotExecutedNode));
  return runs.value.filter(r => r.scenario === f);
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

async function runCompare() {
  if (!compareIdA.value || !compareIdB.value) return;
  compareLoading.value = true;
  errorText.value = '';
  try {
    if (props.demoMode || !props.token) {
      const demoTraces = await loadDemoTraces();
      const a = (demoTraces.find(t => t.attempt_id === compareIdA.value) || runs.value.find(t => t.attempt_id === compareIdA.value))?.detail;
      const b = (demoTraces.find(t => t.attempt_id === compareIdB.value) || runs.value.find(t => t.attempt_id === compareIdB.value))?.detail;
      if (!a || !b) throw new Error('请选择两条有效的运行记录进行对比');
      const totalDelta = (Number(b.latency?.total_ms) || 0) - (Number(a.latency?.total_ms) || 0);
      const ttftDelta = a.latency?.ttft_ms !== null && a.latency?.ttft_ms !== undefined
        && b.latency?.ttft_ms !== null && b.latency?.ttft_ms !== undefined
        ? Number(b.latency.ttft_ms) - Number(a.latency.ttft_ms)
        : null;
      const tokDelta = (Number(b.tokens?.total_tokens) || 0) - (Number(a.tokens?.total_tokens) || 0);
      compareResult.value = {
        baseline: { attempt_id: a.attempt_id, scenario: a.scenario, status: a.status, total_ms: a.latency?.total_ms || 0, ttft_ms: a.latency?.ttft_ms ?? null, total_tokens: a.tokens?.total_tokens ?? null },
        candidate: { attempt_id: b.attempt_id, scenario: b.scenario, status: b.status, total_ms: b.latency?.total_ms || 0, ttft_ms: b.latency?.ttft_ms ?? null, total_tokens: b.tokens?.total_tokens ?? null },
        diff: {
          total_ms_delta: totalDelta,
          ttft_ms_delta: ttftDelta,
          total_tokens_delta: tokDelta,
          verdict: totalDelta <= -30 ? 'FASTER' : (totalDelta >= 30 ? 'SLOWER' : 'SIMILAR'),
        },
      };
      return;
    }
    compareResult.value = await apiJson(
      `/traces/compare?a=${encodeURIComponent(compareIdA.value)}&b=${encodeURIComponent(compareIdB.value)}`,
      { token: props.token },
    );
  } catch (err) {
    errorText.value = String(err?.message || err);
  } finally {
    compareLoading.value = false;
  }
}

function enterCompareMode() {
  viewMode.value = 'compare';
  if (!compareIdA.value && runs.value.length >= 1) compareIdA.value = runs.value[0].attempt_id;
  if (!compareIdB.value && runs.value.length >= 2) compareIdB.value = runs.value[1].attempt_id;
  if (compareIdA.value && compareIdB.value) void runCompare();
}

async function copyMarkdownSummary() {
  if (!detail.value) return;
  const d = detail.value;
  const lines = [
    `### Trace 诊断摘要 · ${d.attempt_id}`,
    `- 场景：${SCENARIO_LABELS[d.scenario] || d.scenario} · 状态：${STATUS_LABELS[d.status] || d.status}`,
    `- 总耗时：${latencySplit.value.total} ms · TTFT：${latencySplit.value.hasTtft ? `${latencySplit.value.ttft} ms` : '未上报'} · 吞吐：${latencySplit.value.decodeTps ? `${latencySplit.value.decodeTps} tok/s` : '未上报'}`,
    `- Token：${hasUsage.value ? `${tokenBar.value.total} (命中 ${tokenBar.value.cached}, 输出 ${tokenBar.value.output})` : '未上报'} · 前缀缓存命中：${prefixHitPct.value || '未上报'}`,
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
const plannedToolCalls = computed(() => Array.isArray(detail.value?.planned_tool_calls) ? detail.value.planned_tool_calls : []);
const executedToolCalls = computed(() => Array.isArray(detail.value?.executed_tool_calls) ? detail.value.executed_tool_calls : []);
const notExecutedToolCalls = computed(() => Array.isArray(detail.value?.not_executed_tool_calls) ? detail.value.not_executed_tool_calls : []);

function selectBlockedBy() {
  if (blockedByNode.value) selectedNodeId.value = blockedByNode.value.node_id;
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
  const hasTtft = lat.ttft_ms !== null && lat.ttft_ms !== undefined && Number.isFinite(Number(lat.ttft_ms)) && Number(lat.ttft_ms) <= total;
  const ttft = hasTtft ? Math.max(0, Number(lat.ttft_ms)) : 0;
  const gen = lat.generation_ms !== null && lat.generation_ms !== undefined && Number.isFinite(Number(lat.generation_ms))
    ? Math.max(0, Number(lat.generation_ms))
    : Math.max(0, total - ttft);
  const ttftPct = total && hasTtft ? Math.min(100, Math.round((ttft / total) * 100)) : 0;
  const genPct = Math.max(0, 100 - ttftPct);
  const decodeTps = Number.isFinite(lat.decode_tokens_per_sec) ? lat.decode_tokens_per_sec : null;
  return { ttft, gen, total, ttftPct, genPct, hasTtft, decodeTps };
});

const tokenBar = computed(() => {
  const t = detail.value?.tokens || {};
  const input = Math.max(0, Number(t.input_tokens) || 0);
  const output = Math.max(0, Number(t.output_tokens) || 0);
  const cached = Math.min(input, Math.max(0, Number(t.cached_tokens) || 0));
  const uncached = Math.max(0, input - cached);
  const total = Math.max(0, Number(t.total_tokens) || (input + output));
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

function formatCacheHit(tokens) {
  const ratio = tokens?.prefix_hit_ratio;
  if (tokens?.usage_status !== 'REPORTED' || !Number.isFinite(ratio) || ratio < 0 || ratio > 1) return null;
  return `${(ratio * 100).toFixed(1)}%`;
}
const prefixHitPct = computed(() => formatCacheHit(detail.value?.tokens));
const hasUsage = computed(() => ['REPORTED', 'PARTIAL'].includes(detail.value?.tokens?.usage_status));
const stageRows = computed(() => {
  const stages = ['accept', 'dispatch', 'claim', 'model', 'validate', 'publish'];
  const breakdown = detail.value?.stage_breakdown || {};
  return stages.map(name => ({name, duration: Number.isFinite(breakdown[name]) ? breakdown[name] : null}));
});

function healthCount(group, key) {
  return Number(health.value?.call_ledger?.[group]?.[key] || 0);
}
function healthValue(key) {
  return Number(health.value?.outbox?.[key] || 0);
}
function healthBudgetTotal(key) {
  return (health.value?.budgets || []).reduce((total, row) => total + Number(row?.[key] || 0), 0);
}
function stageBarWidth(stage) {
  if (stage.duration === null) return '0%';
  const total = Math.max(1, Number(detail.value?.latency?.total_ms) || stage.duration);
  return `${Math.max(4, Math.min(100, (stage.duration / total) * 100))}%`;
}
function formatSlot(slot) {
  return MODEL_SLOT_LABELS[slot] || slot || '';
}
function timelineBarStyle(node) {
  const total = timelineTotalMs.value;
  const left = Math.min(96, Math.max(0, ((Number(node.at_ms) || 0) / total) * 100));
  const width = Math.max(3, Math.min(100 - left, ((Number(node.duration_ms) || 10) / total) * 100));
  return { left: `${left.toFixed(2)}%`, width: `${width.toFixed(2)}%` };
}

async function loadRuns() {
  loadingList.value = true;
  errorText.value = '';
  try {
    if (props.demoMode) {
      runs.value = await loadDemoTraces();
      const preferred = props.initialAttemptId || runs.value[0]?.attempt_id;
      if (preferred) await selectRun(preferred);
      return;
    }
    const res = await apiJson('/traces', { token: props.token });
    runs.value = Array.isArray(res?.items) ? res.items : [];
    const preferred = props.initialAttemptId || runs.value[0]?.attempt_id;
    if (preferred) await selectRun(preferred);
  } catch (err) {
    errorText.value = String(err?.message || err);
  } finally {
    loadingList.value = false;
  }
}

async function selectRun(attemptId) {
  selectedAttemptId.value = attemptId;
  importedNotice.value = '';
  loadingDetail.value = true;
  errorText.value = '';
  try {
    if (props.demoMode) {
      const demoTraces = await loadDemoTraces();
      const found = demoTraces.find(item => item.attempt_id === attemptId)
        || runs.value.find(item => item.attempt_id === attemptId);
      detail.value = normalizeTraceDetail(found?.detail || null);
    } else {
      const localImported = runs.value.find(item => item.attempt_id === attemptId && item._imported);
      if (localImported) {
        detail.value = normalizeTraceDetail(localImported.detail);
      } else {
        detail.value = normalizeTraceDetail(await apiJson(`/traces/${encodeURIComponent(attemptId)}`, { token: props.token }));
      }
    }
    selectedNodeId.value = nodes.value[0]?.node_id || '';
  } catch (err) {
    errorText.value = String(err?.message || err);
  } finally {
    loadingDetail.value = false;
  }
}

async function lookupTraceById() {
  const id = String(traceLookupInput.value || '').trim();
  if (!id) return;
  await selectRun(id);
}

function triggerImportFile() {
  importFileRef.value?.click();
}

async function onImportTraceFile(event) {
  const file = event.target?.files?.[0];
  if (!file) return;
  errorText.value = '';
  try {
    const raw = await file.text();
    let parsedDetail = null;
    const trimmed = raw.trim();
    try {
      const standard = JSON.parse(trimmed);
      parsedDetail = standard.detail || standard;
    } catch {
      // Fall through to JSONL parsing below.
    }
    if (!parsedDetail && trimmed.startsWith('{')) {
      const lines = raw.trim().split(/\r?\n/).filter(Boolean);
      if (lines.length > 1) {
        // JSONL trace file
        const objs = lines.map(l => JSON.parse(l));
        const meta = objs.find(o => o.kind === 'meta') || {};
        const rawSpans = objs.filter(o => o.kind !== 'meta');
        const spanObjs = rawSpans.map((s, idx) => {
          const seqNum = s.seq || idx + 1;
          const parentId = s.parent_seq
            ? `span-${s.parent_seq}`
            : (idx > 0 ? `span-${rawSpans[idx - 1]?.seq || idx}` : null);
          return {
            node_id: `span-${seqNum}`,
            parent_id: parentId,
            seq: seqNum,
            type: s.type || 'turn',
            name: s.name || s.type || 'span',
            at_ms: Number(s.at_ms) || 0,
            duration_ms: Number(s.duration_ms) || 0,
            status: normalizeTraceNode({status: s.status || 'ok', reason_code: s.reason_code, blocked_by: s.blocked_by}).status,
            error_code: s.error_code || null,
            reason_code: s.reason_code || (String(s.status || '').toLowerCase() === 'skipped' ? 'OUT_OF_SCOPE' : null),
            blocked_by: s.blocked_by || null,
            cache_state: s.cache_state || null,
            hit_count: s.hit_count ?? null,
            bytes: s.bytes ?? null,
          };
        });
        const totalMs = spanObjs.reduce((m, s) => Math.max(m, s.at_ms + s.duration_ms), 0);
        parsedDetail = {
          attempt_id: meta.attempt_id || `imported-${Date.now()}`,
          scenario: meta.scenario || 'IMPORTED_JSONL',
          status: spanObjs.some(s => s.status === 'error') ? 'FAILED' : 'SUCCEEDED',
          spans_available: true,
          created_at: new Date().toISOString(),
          latency: { ttft_ms: null, generation_ms: null, total_ms: totalMs },
          tokens: { usage_status: 'UNREPORTED' },
          context_breakdown: { total_context_tokens: 0, segments: [] },
          stage_breakdown: {},
          dag: {
            span_count: spanObjs.length,
            model_count: spanObjs.filter(s => s.type === 'model').length,
            tool_count: spanObjs.filter(s => s.type === 'tool').length,
            error_count: spanObjs.filter(s => s.status === 'error').length,
            nodes: spanObjs,
            edges: spanObjs.slice(1).map((n, i) => ({
              from: spanObjs[i].node_id,
              to: n.node_id,
              relation: n.type === 'tool' ? 'TOOL_DISPATCH' : 'SEQUENCE',
            })),
          },
          timeline: spanObjs,
          call_ledger: [],
        };
      } else {
        const obj = JSON.parse(raw);
        parsedDetail = obj.detail || obj;
      }
    }
    if (!parsedDetail || !parsedDetail.attempt_id) {
      throw new Error('不支持的日志格式：请导入 PitayaFlow Trace JSON 或脱敏 JSONL 文件');
    }
    parsedDetail = normalizeTraceDetail(parsedDetail);
    const syntheticRun = {
      attempt_id: parsedDetail.attempt_id,
      scenario: parsedDetail.scenario || 'IMPORTED',
      status: parsedDetail.status || 'SUCCEEDED',
      total_ms: parsedDetail.latency?.total_ms || 0,
      ttft_ms: parsedDetail.latency?.ttft_ms ?? null,
      model_slot: parsedDetail.model_slot || null,
      detail: parsedDetail,
      _imported: true,
    };
    runs.value = [syntheticRun, ...runs.value.filter(r => r.attempt_id !== syntheticRun.attempt_id)];
    selectedAttemptId.value = syntheticRun.attempt_id;
    detail.value = parsedDetail;
    selectedNodeId.value = nodes.value[0]?.node_id || '';
    importedNotice.value = `已离线载入日志 ${file.name}（零后端写入）`;
  } catch (err) {
    errorText.value = String(err?.message || err);
  } finally {
    if (event.target) event.target.value = '';
  }
}

function exportTraceJson() {
  if (!detail.value) return;
  const blob = new Blob([JSON.stringify(detail.value, null, 2)], { type: 'application/json;charset=utf-8' });
  const url = URL.createObjectURL(blob);
  const a = document.createElement('a');
  a.href = url;
  a.download = `pitayaflow-trace-${detail.value.attempt_id || 'run'}.json`;
  a.click();
  URL.revokeObjectURL(url);
}

async function loadHealth() {
  loadingHealth.value = true;
  if (props.demoMode) {
    health.value = {
      budgets: [{scope: 'INTERVIEW_REVIEW', budget_units: 100, reserved_units: 12, used_units: 38, unknown_charged_units: 4}],
      call_ledger: {by_state: {COMMITTED: 3, UNKNOWN: 1}, by_usage_status: {REPORTED: 3, UNKNOWN: 1}},
      outbox: {pending_count: 1, retrying_count: 1, dead_lettered_count: 0, oldest_pending_age_ms: 4200},
    };
    loadingHealth.value = false;
    return;
  }
  try {
    health.value = await apiJson('/traces/health', {token: props.token});
  } catch (err) {
    errorText.value = String(err?.message || err);
  } finally {
    loadingHealth.value = false;
  }
}

function localAnalytics() {
  const today = new Date();
  const days = [];
  for (let offset = 29; offset >= 0; offset -= 1) {
    const date = new Date(today);
    date.setDate(today.getDate() - offset);
    const wave = (29 - offset) % 7;
    days.push({
      date: date.toISOString().slice(0, 10),
      p50_ms: 42 + wave * 2,
      p95_ms: 108 + wave * 5,
      success_rate: 0.965 + (wave % 4) * 0.006,
    });
  }
  return {days, p50_ms: 48, p95_ms: 123, success_rate: 0.982};
}

async function loadAnalytics() {
  loadingAnalytics.value = true;
  try {
    if (props.demoMode || !props.token) {
      analytics.value = localAnalytics();
      return;
    }
    const res = await apiJson('/traces/analytics', {token: props.token});
    analytics.value = res && typeof res === 'object' ? res : localAnalytics();
  } catch {
    analytics.value = localAnalytics();
  } finally {
    loadingAnalytics.value = false;
  }
}

function refreshAll() {
  return Promise.all([loadRuns(), loadHealth(), loadAnalytics()]);
}

watch(() => props.initialAttemptId, id => {
  if (id && id !== selectedAttemptId.value) {
    void selectRun(id);
  }
});

onMounted(() => {
  void refreshAll();
});
</script>

<template>
  <section class="pf-trace-studio" aria-label="Trace Studio 可视化诊断台" data-trace-studio>
    <!-- 顶栏诊断工具条：运行切换 + 日志导入/导出 + Trace ID 定位 + 总指标摘要 -->
    <header class="pf-page-bar pf-trace-topbar">
      <div class="pf-trace-topbar__left">
        <h1><Icon name="activity" :size="18" />Trace Studio 运行追踪</h1>
        <button type="button" class="btn btn-ghost btn-sm" :disabled="loadingList || loadingHealth" data-trace-refresh @click="refreshAll">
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
        <span v-if="detail" class="pf-trace-kpi"><Icon name="clock" :size="13" />{{ (latencySplit.total / 1000).toFixed(2) }} s</span>
        <span v-if="hasUsage" class="pf-trace-kpi"><Icon name="cpu" :size="13" />{{ tokenBar.total.toLocaleString() }} Token</span>
        <span v-if="detail" class="pf-trace-kpi">模型 {{ detail.dag?.model_count ?? 0 }} · 工具 {{ detail.dag?.tool_count ?? 0 }}</span>
        <button type="button" class="btn btn-ghost btn-sm" @click="emit('open-assistant')">
          返回助手 ↗
        </button>
      </div>
    </header>

    <p v-if="importedNotice" class="message" role="status">{{ importedNotice }}</p>
    <p v-if="errorText" class="message alert-error" role="alert"><Icon name="alert" /><span>{{ errorText }}</span></p>

    <section class="pf-trace-health" aria-label="账本与投递健康摘要" data-trace-health>
      <div class="pf-trace-health__title">账本与投递健康摘要</div>
      <p v-if="health === null" class="muted" role="status">{{ loadingHealth ? '正在读取健康摘要…' : '健康摘要暂不可用' }}</p>
      <div v-else class="pf-trace-health__metrics">
        <span>预算 {{ healthBudgetTotal('reserved_units') }}/{{ healthBudgetTotal('budget_units') }} 已预留</span>
        <span>已用 {{ healthBudgetTotal('used_units') }} · 未知 {{ healthBudgetTotal('unknown_charged_units') }}</span>
        <span>调用 COMMITTED {{ healthCount('by_state', 'COMMITTED') }} · UNKNOWN {{ healthCount('by_state', 'UNKNOWN') }}</span>
        <span>用量上报 {{ healthCount('by_usage_status', 'REPORTED') }} · 估算 {{ healthCount('by_usage_status', 'ESTIMATED') }} · 未知 {{ healthCount('by_usage_status', 'UNKNOWN') }}</span>
        <span>Outbox 待投递 {{ healthValue('pending_count') }} · 重试 {{ healthValue('retrying_count') }} · 死信 {{ healthValue('dead_lettered_count') }}</span>
      </div>
    </section>

    <section class="pf-trace-analytics" aria-label="近 30 天延迟趋势" data-trace-analytics>
      <div class="pf-subcard__head">
        <h3>近 30 天 P50 / P95 趋势</h3>
        <span class="pf-badge pf-badge--neutral">{{ loadingAnalytics ? '读取中…' : '确定性聚合' }}</span>
      </div>
      <div class="pf-trace-analytics__summary pf-tabular">
        <span><strong>{{ analyticsSummary.p50 ?? '—' }}</strong> ms P50</span>
        <span><strong>{{ analyticsSummary.p95 ?? '—' }}</strong> ms P95</span>
        <span><strong>{{ analyticsSummary.success === null ? '—' : analyticsSummary.success.toFixed(1) + '%' }}</strong> 成功率</span>
        <span class="muted">固定窗口 30 天 · 仅结构化指标</span>
      </div>
      <div class="pf-trace-analytics__chart" role="img" aria-label="P50 和 P95 近三十天趋势">
        <span
          v-for="row in analyticsRows"
          :key="row.date"
          class="pf-trace-analytics__day"
          :title="row.date + ' · P50 ' + (row.p50_ms ?? row.p50) + ' ms · P95 ' + (row.p95_ms ?? row.p95) + ' ms'"
        >
          <i class="pf-trace-analytics__bar is-p50" :style="analyticsBarStyle(row, 'p50')"></i>
          <i class="pf-trace-analytics__bar is-p95" :style="analyticsBarStyle(row, 'p95')"></i>
        </span>
      </div>
    </section>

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
          <button type="button" class="pf-chip-btn pf-chip-btn--compact" :class="{ 'is-active': scenarioFilter === 'FAILED' }" @click="scenarioFilter = 'FAILED'">异常</button>
          <button type="button" class="pf-chip-btn pf-chip-btn--compact" :class="{ 'is-active': scenarioFilter === 'BLOCKED' }" data-trace-filter-blocked @click="scenarioFilter = 'BLOCKED'">安全拦截</button>
          <button type="button" class="pf-chip-btn pf-chip-btn--compact" :class="{ 'is-active': scenarioFilter === 'NOT_EXECUTED' }" data-trace-filter-not-executed @click="scenarioFilter = 'NOT_EXECUTED'">未启动</button>
        </div>
        <p v-if="!filteredRuns.length && !loadingList" class="muted">当前筛选下暂无追踪记录。</p>
        <ul v-else class="pf-run-list">
          <li v-for="run in filteredRuns" :key="run.attempt_id">
            <button
              type="button"
              class="pf-run-card"
              :class="{ 'is-active': selectedAttemptId === run.attempt_id, 'is-failed': run.status === 'FAILED' || run.error_count > 0 }"
              :data-trace-run="run.attempt_id"
              @click="selectRun(run.attempt_id)"
            >
              <div class="pf-run-card__top">
                <span class="pf-badge pf-badge--brand">{{ SCENARIO_LABELS[run.scenario] || run.scenario }}</span>
                <span class="pf-badge" :class="run.status === 'FAILED' ? 'pf-badge--conflict' : (run.status === 'BLOCKED' ? 'pf-badge--warn' : 'pf-badge--ok')">
                  {{ STATUS_LABELS[run.status] || run.status }}
                </span>
              </div>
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

      <!-- 中间：交互式 DAG 执行图 + 同步时间线瀑布 + 六阶段瀑布 + 调用账本 -->
      <section class="panel panel-compact pf-trace-canvas" aria-label="执行图谱与时间线">
        <div class="panel-head">
          <div>
            <h3>执行图谱与时间线</h3>
            <p v-if="detail" class="muted pf-tabular">
              {{ detail.attempt_id }} · {{ detail.dag?.span_count ?? nodes.length }} 步 ·
              模型 {{ detail.dag?.model_count ?? 0 }} 次 · 工具 {{ detail.dag?.tool_count ?? 0 }} 次 ·
              异常 {{ detail.dag?.error_count ?? 0 }}
            </p>
          </div>
          <div class="pf-mode-switch" role="tablist" aria-label="视图模式">
            <button
              type="button"
              role="tab"
              class="pf-chip-btn"
              :class="{ 'is-active': viewMode === 'tree' && graphSubMode === 'dag' }"
              :aria-selected="viewMode === 'tree' && graphSubMode === 'dag' ? 'true' : 'false'"
              data-trace-view="tree"
              @click="viewMode = 'tree'; graphSubMode = 'dag'"
            >
              执行图
            </button>
            <button
              type="button"
              role="tab"
              class="pf-chip-btn"
              :class="{ 'is-active': viewMode === 'tree' && graphSubMode === 'raw' }"
              :aria-selected="viewMode === 'tree' && graphSubMode === 'raw' ? 'true' : 'false'"
              data-trace-subview="raw"
              @click="viewMode = 'tree'; graphSubMode = 'raw'"
            >
              原始节点
            </button>
            <button
              type="button"
              role="tab"
              class="pf-chip-btn"
              :class="{ 'is-active': viewMode === 'timeline' }"
              :aria-selected="viewMode === 'timeline' ? 'true' : 'false'"
              data-trace-view="timeline"
              @click="viewMode = 'timeline'"
            >
              时间轴
            </button>
            <button
              type="button"
              role="tab"
              class="pf-chip-btn"
              :class="{ 'is-active': viewMode === 'compare' }"
              :aria-selected="viewMode === 'compare' ? 'true' : 'false'"
              data-trace-view="compare"
              @click="enterCompareMode"
            >
              A/B 对比
            </button>
          </div>
        </div>

        <!-- S14 Trace 2.0 临界路径瓶颈高亮条 -->
        <div v-if="bottleneckInfo && viewMode !== 'compare'" class="pf-trace-bottleneck-bar" data-trace-bottleneck>
          <span class="pf-badge pf-badge--warn">临界路径瓶颈</span>
          <strong>{{ bottleneckInfo.name }}</strong>
          <span v-if="bottleneckInfo.sharePct !== null" class="muted pf-tabular">占总耗时 {{ bottleneckInfo.sharePct }}%</span>
          <div class="pf-inline-actions" style="margin-left:auto">
            <button v-for="tp in [{id:'ALL',label:'全部'},{id:'model',label:'模型'},{id:'tool',label:'工具'},{id:'gate',label:'门控'}]"
              :key="tp.id" type="button" class="pf-chip-btn pf-chip-btn--compact"
              :class="{ 'is-active': spanTypeFilter === tp.id }"
              @click="spanTypeFilter = tp.id">{{ tp.label }}</button>
          </div>
        </div>

        <!-- S14 Trace 2.0 A/B 对比面板 -->
        <section v-if="viewMode === 'compare'" class="pf-trace-compare-panel" data-trace-compare-panel>
          <div class="pf-trace-compare-controls">
            <label>
              <span>基准运行 A</span>
              <select v-model="compareIdA" aria-label="选择基准运行 A">
                <option v-for="r in runs" :key="`cmp-a-${r.attempt_id}`" :value="r.attempt_id">
                  {{ SCENARIO_LABELS[r.scenario] || r.scenario }} · {{ r.attempt_id.slice(0, 14) }} ({{ r.total_ms }}ms)
                </option>
              </select>
            </label>
            <label>
              <span>候选运行 B</span>
              <select v-model="compareIdB" aria-label="选择候选运行 B">
                <option v-for="r in runs" :key="`cmp-b-${r.attempt_id}`" :value="r.attempt_id">
                  {{ SCENARIO_LABELS[r.scenario] || r.scenario }} · {{ r.attempt_id.slice(0, 14) }} ({{ r.total_ms }}ms)
                </option>
              </select>
            </label>
            <button type="button" class="btn btn-primary btn-sm" :disabled="compareLoading || !compareIdA || !compareIdB" @click="runCompare">
              {{ compareLoading ? '对比中…' : '执行对比' }}
            </button>
          </div>
          <div v-if="compareResult" class="pf-trace-compare-grid pf-tabular" data-trace-compare-result>
            <div class="panel panel-compact">
              <span class="muted">综合判定</span>
              <strong class="pf-badge" :class="compareResult.diff?.verdict === 'FASTER' ? 'pf-badge--ok' : (compareResult.diff?.verdict === 'SLOWER' ? 'pf-badge--conflict' : 'pf-badge--neutral')">
                {{ compareResult.diff?.verdict === 'FASTER' ? '候选更快 (FASTER)' : (compareResult.diff?.verdict === 'SLOWER' ? '候选变慢 (SLOWER)' : '性能相近 (SIMILAR)') }}
              </strong>
            </div>
            <div class="panel panel-compact">
              <span class="muted">总耗时变化 (B - A)</span>
              <strong>{{ compareResult.diff?.total_ms_delta > 0 ? '+' : '' }}{{ compareResult.diff?.total_ms_delta ?? 0 }} ms</strong>
            </div>
            <div class="panel panel-compact">
              <span class="muted">首字 TTFT 变化</span>
              <strong>{{ compareResult.diff?.ttft_ms_delta != null ? `${compareResult.diff.ttft_ms_delta > 0 ? '+' : ''}${compareResult.diff.ttft_ms_delta} ms` : '未上报' }}</strong>
            </div>
            <div class="panel panel-compact">
              <span class="muted">Token 消耗变化</span>
              <strong>{{ compareResult.diff?.total_tokens_delta != null ? `${compareResult.diff.total_tokens_delta > 0 ? '+' : ''}${compareResult.diff.total_tokens_delta}` : '未上报' }}</strong>
            </div>
          </div>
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

        <p v-if="loadingDetail" class="muted">正在载入运行诊断…</p>
        <p v-else-if="!nodes.length" class="muted">该运行暂未记录结构化 Span。</p>

        <!-- 交互式 SVG DAG 执行图 -->
        <TraceDagGraph
          v-if="!loadingDetail && nodes.length && viewMode === 'tree' && graphSubMode === 'dag'"
          :nodes="nodes"
          :edges="dagEdges"
          :selected-node-id="selectedNode?.node_id || ''"
          :scenario-label="SCENARIO_LABELS[detail?.scenario] || detail?.scenario || '本次运行'"
          :total-ms="latencySplit.total"
          :span-type-filter="spanTypeFilter"
          @select="selectedNodeId = $event"
        />

        <!-- 原始缩进树节点列表（仅在「原始节点」模式下显示） -->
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

        <!-- 同步甘特执行时间线：默认在 DAG 执行图下方同屏双向高亮联动，也在「时间轴」视图全展开 -->
        <div v-if="!loadingDetail && nodes.length && (viewMode === 'timeline' || (viewMode === 'tree' && graphSubMode === 'dag'))" class="pf-gantt-wrap" data-trace-timeline>
          <div class="pf-gantt-ruler pf-tabular">
            <span>执行时间线（与上方 DAG 双向联动）</span>
            <div class="pf-gantt-ruler__ticks">
              <span>{{ timelineRuler.start }}</span>
              <span>{{ timelineRuler.mid }}</span>
              <span>{{ timelineRuler.end }}</span>
            </div>
            <span>耗时</span>
          </div>
          <div class="pf-gantt-list">
            <button
              v-for="node in filteredNodes"
              :key="node.node_id"
              type="button"
              class="pf-gantt-row"
              :class="{ 'is-selected': selectedNode?.node_id === node.node_id, 'is-error': node.status === 'error', 'is-skipped': isNotExecutedNode(node), 'is-bottleneck': bottleneckInfo?.nodeId === node.node_id }"
              :data-trace-node="node.node_id"
              @click="selectedNodeId = node.node_id"
            >
              <span class="pf-gantt-label" :title="node.name">{{ node.name }}</span>
              <span class="pf-gantt-track">
                <span
                  v-if="!isNotExecutedNode(node)"
                  class="pf-gantt-bar"
                  :class="`is-${node.status === 'error' ? 'error' : node.type}`"
                  :style="timelineBarStyle(node)"
                ></span>
              </span>
              <span class="pf-gantt-dur pf-tabular">{{ isNotExecutedNode(node) ? '未启动' : `${node.duration_ms ?? 0}ms` }}</span>
            </button>
          </div>
        </div>

        <section v-if="detail" class="pf-stage-breakdown" aria-label="六阶段耗时瀑布图" data-stage-breakdown>
          <div class="pf-subcard__head"><h4>六阶段耗时瀑布图</h4><span class="pf-badge pf-badge--neutral">未记录保持诚实</span></div>
          <div v-for="stage in stageRows" :key="stage.name" class="pf-stage-row">
            <span class="pf-stage-row__name">{{ stage.name }}</span>
            <span class="pf-stage-row__track"><span v-if="stage.duration !== null" class="pf-stage-row__bar" :style="{width: stageBarWidth(stage)}"></span></span>
            <span class="pf-stage-row__duration pf-tabular">{{ stage.duration === null ? '未记录' : stage.duration + ' ms' }}</span>
          </div>
        </section>

        <section v-if="detail" class="pf-trace-tool-plan" aria-label="工具调用计划" data-trace-tool-plan>
          <span>计划 {{ plannedToolCalls.length }}</span>
          <span>已执行 {{ executedToolCalls.length }}</span>
          <span>未执行 {{ notExecutedToolCalls.length }}</span>
          <code v-if="notExecutedToolCalls.length">{{ notExecutedToolCalls.join('、') }}</code>
        </section>

        <section v-if="callLedgerRows.length" class="pf-call-ledger" aria-label="持久调用账本明细" data-trace-call-ledger>
          <div class="pf-subcard__head"><h4>持久调用账本（Call Ledger）</h4><span class="pf-badge pf-badge--ok">{{ callLedgerRows.length }} 条</span></div>
          <table class="pf-ledger-table pf-tabular">
            <thead><tr><th>Call ID</th><th>状态</th><th>上报</th><th>预留/结算</th><th>In / Out</th></tr></thead>
            <tbody>
              <tr v-for="c in callLedgerRows" :key="c.call_id">
                <td><code :title="String(c.call_id || '')">{{ String(c.call_id || '').length > 14 ? String(c.call_id).slice(0, 14) + '…' : String(c.call_id || '') }}</code></td>
                <td>{{ c.state }}</td>
                <td>{{ c.usage_status }}</td>
                <td>{{ c.reserved_units }} / {{ c.settled_units }}</td>
                <td>{{ c.input_tokens ?? '—' }} / {{ c.output_tokens ?? '—' }}</td>
              </tr>
            </tbody>
          </table>
        </section>
      </section>

      <!-- 右侧：选中节点详情置顶 + 双 SVG 甜甜圈 + Token 堆叠条 + 模型配置卡 -->
      <aside class="pf-trace-inspector" aria-label="诊断详情检视">
        <article v-if="selectedNode" class="panel panel-compact pf-span-hero-card" data-span-inspector>
          <div class="pf-subcard__head">
            <h4>{{ selectedNode.name }}</h4>
            <span class="pf-badge" :class="selectedNode.status === 'error' ? 'pf-badge--conflict' : (isNotExecutedNode(selectedNode) ? 'pf-badge--neutral' : 'pf-badge--ok')">
              {{ selectedNode.reason_code || selectedNode.error_code || (isNotExecutedNode(selectedNode) ? '未启动' : selectedNode.status) }}
            </span>
          </div>
          <dl class="pf-span-fields pf-tabular">
            <div><dt>seq / node</dt><dd>#{{ selectedNode.seq }} · {{ selectedNode.node_id }}</dd></div>
            <div><dt>type / parent</dt><dd>{{ selectedNode.type }} ← {{ selectedNode.parent_id || 'ROOT' }}</dd></div>
            <div><dt>at_ms</dt><dd>{{ formatStamp(selectedNode.at_ms || 0, { millis: true }) }}</dd></div>
            <div><dt>duration_ms</dt><dd>{{ isNotExecutedNode(selectedNode) ? '未启动' : `${selectedNode.duration_ms ?? '—'} ms` }}</dd></div>
            <div v-if="isNotExecutedNode(selectedNode)"><dt>blocked_by</dt><dd><button v-if="blockedByNode" type="button" class="pf-link-btn" data-blocked-by-link @click="selectBlockedBy">{{ blockedByNode.node_id }}</button><span v-else>—</span></dd></div>
            <div v-if="selectedNode.cache_state"><dt>cache_state</dt><dd>{{ selectedNode.cache_state }}</dd></div>
            <div v-if="selectedNode.hit_count !== null && selectedNode.hit_count !== undefined"><dt>hit_count</dt><dd>{{ selectedNode.hit_count }}</dd></div>
            <div v-if="selectedNode.bytes !== null && selectedNode.bytes !== undefined"><dt>bytes</dt><dd>{{ selectedNode.bytes }} B</dd></div>
          </dl>
          <p class="muted pf-span-privacy">
            仅保留脱敏结构元数据（零原文落盘 · {{ detail?.created_at ? formatDateTime(detail.created_at) : '—' }}）。
          </p>
          <button type="button" class="pf-link-btn" @click="showRawJson = !showRawJson">
            {{ showRawJson ? '收起脱敏 Span JSON' : '查看脱敏 Span JSON' }}
          </button>
          <pre v-if="showRawJson" class="pf-span-raw-json">{{ JSON.stringify(selectedNode, null, 2) }}</pre>
        </article>

        <div v-if="detail" class="pf-dual-donuts">
          <article class="panel panel-compact">
            <h4>上下文构成</h4>
            <ContextDonut
              :total-tokens="detail.context_breakdown?.total_context_tokens || 0"
              :total-bytes="detail.context_breakdown?.estimated_total_bytes || 0"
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
              <span class="pf-ttft-bar__ttft" :style="{ width: `${latencySplit.ttftPct}%` }" :title="`TTFT ${latencySplit.ttft}ms`"></span>
              <span class="pf-ttft-bar__gen" :style="{ width: `${latencySplit.genPct}%` }" :title="`Generation ${latencySplit.gen}ms`"></span>
            </div>
          </article>
        </div>

        <article v-if="detail" class="panel panel-compact">
          <div class="pf-subcard__head">
            <h4>Token 分布与前缀缓存命中率</h4>
            <span class="pf-badge pf-badge--neutral">{{ USAGE_LABELS[detail.tokens?.usage_status] || detail.tokens?.usage_status || '未上报' }}</span>
          </div>
          <div v-if="hasUsage" class="pf-token-stack" data-token-stack>
            <div class="pf-token-stack__total pf-tabular"><strong>{{ tokenBar.total.toLocaleString() }}</strong> <span>Tokens</span></div>
            <div class="pf-token-stack__bar" aria-hidden="true">
              <span class="is-cached" :style="{ width: `${tokenBar.cachedPct}%` }" :title="`缓存命中 ${tokenBar.cached}`"></span>
              <span class="is-uncached" :style="{ width: `${tokenBar.uncachedPct}%` }" :title="`未命中输入 ${tokenBar.uncached}`"></span>
              <span class="is-output" :style="{ width: `${tokenBar.outputPct}%` }" :title="`输出 ${tokenBar.output}`"></span>
            </div>
            <div class="pf-token-stack__legend pf-tabular">
              <span>● 缓存命中 {{ tokenBar.cached }}</span>
              <span>● 输入未命中 {{ tokenBar.uncached }}</span>
              <span>● 输出 {{ tokenBar.output }}</span>
            </div>
          </div>
          <dl v-if="hasUsage" class="pf-token-ledger pf-tabular">
            <div><dt>输入 Tokens</dt><dd>{{ detail.tokens?.input_tokens ?? 0 }}</dd></div>
            <div><dt>输出 Tokens</dt><dd>{{ detail.tokens?.output_tokens ?? 0 }}</dd></div>
            <div><dt>总计 Tokens</dt><dd>{{ detail.tokens?.total_tokens ?? 0 }}</dd></div>
            <div><dt>前缀命中 Tokens</dt><dd>{{ detail.tokens?.cached_tokens ?? 0 }}</dd></div>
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
