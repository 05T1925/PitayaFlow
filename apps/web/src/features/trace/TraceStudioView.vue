<script setup>
import {computed, onMounted, ref, watch} from 'vue';
import Icon from '../../Icon.vue';
import ContextDonut from './ContextDonut.vue';
import {formatDateTime, formatStamp} from '../../lib/format.js';
import {apiJson} from '../shared/apiClient.js';

const props = defineProps({
  token: { type: String, default: '' },
  demoMode: { type: Boolean, default: false },
  initialAttemptId: { type: String, default: '' },
});

const SCENARIO_LABELS = {
  INTERVIEW_REVIEW: '面试复盘',
  EVIDENCE_AUDIT: '证据核验',
  VIDEO_QA: '视频问答',
  COMMENT_WATCH: '评论值守',
  TIMELINE_REPORT: '反馈汇总',
  REVIEW: '面试复盘',
  NARRATION: '视频精讲',
};

const STATUS_LABELS = {
  SUCCEEDED: '成功',
  FAILED: '失败',
  RUNNING: '运行中',
  QUEUED: '排队中',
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
  demoPromise ||= import('../demo/demoData.js').then(mod => mod.createDemoState().traces);
  return demoPromise;
}
const runs = ref([]);
const selectedAttemptId = ref('');
const detail = ref(null);
const health = ref(null);
const selectedNodeId = ref('');
const viewMode = ref('tree'); // 'tree' | 'timeline'
const loadingList = ref(false);
const loadingHealth = ref(false);
const loadingDetail = ref(false);
const errorText = ref('');

const nodes = computed(() => {
  const dagNodes = detail.value?.dag?.nodes;
  if (Array.isArray(dagNodes)) return dagNodes;
  return Array.isArray(detail.value?.timeline) ? detail.value.timeline : [];
});

const edgesByTo = computed(() => {
  const map = new Map();
  for (const edge of detail.value?.dag?.edges || []) {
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
    isAuxiliary: slot ? ['comment-watch', 'timeline-report', 'session-title', 'compaction', 'course-notes', 'review-follow-up', 'auxiliary'].includes(slot) : false,
    effort,
    effortLabel: effort ? (REASONING_EFFORT_LABELS[String(effort).toLowerCase()] || effort) : null,
    cap,
    capReduced,
  };
});

const latencySplit = computed(() => {
  const lat = detail.value?.latency || {};
  const total = Math.max(0, Number(lat.total_ms) || 0);
  const ttft = Number.isFinite(lat.ttft_ms) ? Math.max(0, lat.ttft_ms) : 0;
  const gen = Number.isFinite(lat.generation_ms) ? Math.max(0, lat.generation_ms) : Math.max(0, total - ttft);
  const ttftPct = total ? Math.min(100, Math.round((ttft / total) * 100)) : 0;
  const genPct = Math.max(0, 100 - ttftPct);
  return { ttft, gen, total, ttftPct, genPct, hasTtft: Number.isFinite(lat.ttft_ms) && ttft <= total };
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
  return String(Math.max(4, Math.min(100, stage.duration / total * 100))) + '%';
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
  loadingDetail.value = true;
  errorText.value = '';
  try {
    if (props.demoMode) {
      const demoTraces = await loadDemoTraces();
      const found = demoTraces.find(item => item.attempt_id === attemptId);
      detail.value = found?.detail || null;
    } else {
      detail.value = await apiJson(`/traces/${encodeURIComponent(attemptId)}`, { token: props.token });
    }
    selectedNodeId.value = nodes.value[0]?.node_id || '';
  } catch (err) {
    errorText.value = String(err?.message || err);
  } finally {
    loadingDetail.value = false;
  }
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

function refreshAll() {
  return Promise.all([loadRuns(), loadHealth()]);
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
    <header class="pf-page-bar">
      <div>
        <h1>Trace Studio 可视化诊断台</h1>
        <p class="muted">查看任务的模型配置、运行耗时、用量和工具调用记录。</p>
      </div>
      <div class="pf-inline-actions">
        <button type="button" class="btn btn-ghost btn-sm" :disabled="loadingList || loadingHealth" @click="refreshAll">
          <Icon name="refresh" :size="14" />刷新运行列表
        </button>
      </div>
    </header>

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

    <div class="pf-trace-grid">
      <!-- 左侧：运行列表 -->
      <aside class="panel panel-compact pf-trace-runs" aria-label="最近运行列表">
        <div class="panel-head">
          <h3>最近运行（<span class="pf-tabular">{{ runs.length }}</span>）</h3>
        </div>
        <p v-if="!runs.length && !loadingList" class="muted">暂无可查看的追踪记录。</p>
        <ul v-else class="pf-run-list">
          <li v-for="run in runs" :key="run.attempt_id">
            <button
              type="button"
              class="pf-run-card"
              :class="{ 'is-active': selectedAttemptId === run.attempt_id, 'is-failed': run.status === 'FAILED' || run.error_count > 0 }"
              :data-trace-run="run.attempt_id"
              @click="selectRun(run.attempt_id)"
            >
              <div class="pf-run-card__top">
                <span class="pf-badge pf-badge--brand">{{ SCENARIO_LABELS[run.scenario] || run.scenario }}</span>
                <span class="pf-badge" :class="run.status === 'FAILED' ? 'pf-badge--conflict' : 'pf-badge--ok'">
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

      <!-- 中间：执行节点树 / 时间线 -->
      <section class="panel panel-compact pf-trace-canvas" aria-label="执行图谱与时间线">
        <div class="panel-head">
          <div>
            <h3>执行节点图谱</h3>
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
              :class="{ 'is-active': viewMode === 'tree' }"
              :aria-selected="viewMode === 'tree' ? 'true' : 'false'"
              data-trace-view="tree"
              @click="viewMode = 'tree'"
            >
              执行树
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
          </div>
        </div>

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

        <section v-if="detail" class="pf-stage-breakdown" aria-label="六阶段耗时瀑布图" data-stage-breakdown>
          <div class="pf-subcard__head"><h4>六阶段耗时瀑布图</h4><span class="pf-badge pf-badge--neutral">未记录保持诚实</span></div>
          <div v-for="stage in stageRows" :key="stage.name" class="pf-stage-row">
            <span class="pf-stage-row__name">{{ stage.name }}</span>
            <span class="pf-stage-row__track"><span v-if="stage.duration !== null" class="pf-stage-row__bar" :style="{width: stageBarWidth(stage)}"></span></span>
            <span class="pf-stage-row__duration pf-tabular">{{ stage.duration === null ? '未记录' : stage.duration + ' ms' }}</span>
          </div>
        </section>

        <ul v-if="!loadingDetail && nodes.length && viewMode === 'tree'" class="pf-dag-tree" data-trace-tree>
          <li
            v-for="node in treeNodes"
            :key="node.node_id"
            :style="{ paddingLeft: `${node.depth * 20}px` }"
          >
            <button
              type="button"
              class="pf-span-node"
              :class="{ 'is-selected': selectedNode?.node_id === node.node_id, 'is-error': node.status === 'error' }"
              :data-trace-node="node.node_id"
              @click="selectedNodeId = node.node_id"
            >
              <span class="pf-badge pf-badge--neutral pf-tabular">#{{ node.seq }}</span>
              <span class="pf-badge" :class="node.type === 'model' ? 'pf-badge--brand' : (node.type === 'tool' ? 'pf-badge--accent' : 'pf-badge--neutral')">
                {{ node.type }}
              </span>
              <strong class="pf-span-node__name">{{ node.name }}</strong>
              <span class="pf-span-node__dur pf-tabular">{{ node.duration_ms ?? 0 }} ms</span>
              <span class="pf-badge" :class="node.status === 'error' ? 'pf-badge--conflict' : 'pf-badge--ok'">
                {{ node.error_code || node.status }}
              </span>
            </button>
          </li>
        </ul>

        <div v-else-if="!loadingDetail && nodes.length && viewMode === 'timeline'" class="pf-gantt-list" data-trace-timeline>
          <button
            v-for="node in nodes"
            :key="node.node_id"
            type="button"
            class="pf-gantt-row"
            :class="{ 'is-selected': selectedNode?.node_id === node.node_id, 'is-error': node.status === 'error' }"
            :data-trace-node="node.node_id"
            @click="selectedNodeId = node.node_id"
          >
            <span class="pf-gantt-label">{{ node.name }}</span>
            <span class="pf-gantt-track">
              <span
                class="pf-gantt-bar"
                :class="`is-${node.status === 'error' ? 'error' : node.type}`"
                :style="timelineBarStyle(node)"
              ></span>
            </span>
            <span class="pf-gantt-dur pf-tabular">{{ node.duration_ms ?? 0 }}ms</span>
          </button>
        </div>
      </section>

      <!-- 右侧：延迟拆分 + 上下文甜甜圈 + Token 账本 + 8 字段脱敏 Span 检视 -->
      <aside class="pf-trace-inspector" aria-label="诊断详情检视">
        <article v-if="detail" class="panel panel-compact">
          <h4>首个模型 Token 与后续耗时</h4>
          <p class="muted">从运行开始计时，首个 Token 包括推理和工具调用。</p>
          <div v-if="latencySplit.hasTtft" class="pf-ttft-bar" data-ttft-split>
            <span class="pf-ttft-bar__ttft" :style="{ width: `${latencySplit.ttftPct}%` }" :title="`TTFT ${latencySplit.ttft}ms`"></span>
            <span class="pf-ttft-bar__gen" :style="{ width: `${latencySplit.genPct}%` }" :title="`Generation ${latencySplit.gen}ms`"></span>
          </div>
          <div class="pf-ttft-meta pf-tabular">
            <span v-if="latencySplit.hasTtft">TTFT <strong>{{ latencySplit.ttft }} ms</strong>（{{ latencySplit.ttftPct }}%）</span>
            <span v-else>TTFT 未上报</span>
            <span v-if="latencySplit.hasTtft">后续耗时 <strong>{{ latencySplit.gen }} ms</strong>（{{ latencySplit.genPct }}%）</span>
            <span>总耗时：<strong>{{ latencySplit.total }} ms</strong></span>
          </div>
        </article>

        <article v-if="detail" class="panel panel-compact">
          <h4>上下文构成估算</h4>
          <p class="muted">根据可见内容的字节数估算，仅供比较。计费用量见下方上报记录。</p>
          <ContextDonut
            :total-tokens="detail.context_breakdown?.total_context_tokens || 0"
            :segments="detail.context_breakdown?.segments || []"
          />
        </article>

        <article v-if="detail" class="panel panel-compact">
          <div class="pf-subcard__head">
            <h4>Token 账本与前缀缓存命中率</h4>
            <span class="pf-badge pf-badge--neutral">{{ USAGE_LABELS[detail.tokens?.usage_status] || detail.tokens?.usage_status || '未上报' }}</span>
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

        <article v-if="selectedNode" class="panel panel-compact" data-span-inspector>
          <div class="pf-subcard__head">
            <h4>8 字段脱敏 Span 检视</h4>
            <span class="pf-badge pf-badge--ok">零原文落盘</span>
          </div>
          <dl class="pf-span-fields pf-tabular">
            <div><dt>seq</dt><dd>{{ selectedNode.seq }}</dd></div>
            <div><dt>node_id</dt><dd>{{ selectedNode.node_id }}</dd></div>
            <div><dt>parent_id</dt><dd>{{ selectedNode.parent_id || '—' }}</dd></div>
            <div><dt>type</dt><dd>{{ selectedNode.type }}</dd></div>
            <div><dt>name</dt><dd>{{ selectedNode.name }}</dd></div>
            <div><dt>at_ms</dt><dd>{{ formatStamp(selectedNode.at_ms || 0, { millis: true }) }}</dd></div>
            <div><dt>duration_ms</dt><dd>{{ selectedNode.duration_ms ?? '—' }} ms</dd></div>
            <div><dt>status</dt><dd>{{ selectedNode.status }}<template v-if="selectedNode.error_code"> ({{ selectedNode.error_code }})</template></dd></div>
          </dl>
          <p class="muted pf-span-privacy">
            仅保留结构计数与耗时元数据（{{ detail?.created_at ? formatDateTime(detail.created_at) : '—' }}）；提示词、逐字稿与工具入参均未记录。
          </p>
        </article>
      </aside>
    </div>
  </section>
</template>
