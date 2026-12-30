<script setup>
import {computed, nextTick, onBeforeUnmount, onMounted, ref, watch} from 'vue';
import {isNotExecutedNode} from './trace-contract.js';

const uid = `pf-dag-${Math.random().toString(36).slice(2, 8)}`;
const arrowId = `${uid}-arrow`;
const arrowToolId = `${uid}-arrow-tool`;

const props = defineProps({
  nodes: { type: Array, default: () => [] },
  edges: { type: Array, default: () => [] },
  selectedNodeId: { type: String, default: '' },
  hoveredNodeId: { type: String, default: '' },
  scenarioLabel: { type: String, default: '本次运行' },
  totalMs: { type: Number, default: 0 },
  spanTypeFilter: { type: String, default: 'ALL' },
});

const emit = defineEmits(['select', 'hover']);

const layoutMode = ref('sequence'); // 'sequence' | 'hierarchy'
const zoom = ref(1);
const panX = ref(0);
const panY = ref(0);
const dragging = ref(false);
const viewportRef = ref(null);
let dragStart = null;
let resizeObserver = null;

const NODE_W = 166;
const NODE_H = 60;
const GAP_X = 32;
const ROW_H = 92;
const PAD_X = 24;
const PAD_Y = 22;

const TYPE_LABELS = {
  turn: '运行周期',
  gate: '规则守卫',
  model: '模型推理',
  tool: '工具调用',
};

function friendlyName(node) {
  const raw = String(node?.name || node?.type || '节点');
  const map = {
    run_start: '本次运行',
    run_end: '运行结束',
    'turn.finish': '运行结束',
    security_guard: '安全护栏',
    speaker_role_guard: '说话人角色守卫',
    faq_fast_match: 'FAQ 秒回匹配',
    reference_resolve: '指代与时间窗',
    context_pack: '上下文拼装',
    context_compact: '上下文压缩',
    'intent_route:danmu_metrics': '意图 · 弹幕统计',
    'intent_route:course_qa': '意图 · 课程问答',
    'intent_route:interview_coach': '意图 · 面试教练',
    'intent_route:memory_recall': '意图 · 记忆召回',
    'intent_route:followup_reuse': '意图 · 追问复用',
    'intent_route:general': '意图 · 综合问答',
    query_danmu_metrics: '查询弹幕指标',
    hybrid_course_retrieve: '混合课程检索',
    keyframe_visual_probe: '关键帧视觉探测',
    search_private_transcript: '私有转写检索',
    recall_personal_memory: '个人记忆召回',
    reuse_verified_turn: '复用已验结论',
    read_comments: '拉取评论快照',
    read_danmaku: '拉取弹幕快照',
    feedback_topic_cluster: '观众反馈聚类',
    auxiliary_synthesis: '模型综合生成',
    deterministic_evidence_compose: '轨 A 证据核验',
    practice_card_builder: '追问练习卡生成',
    optional_followup: '可选追问扩展',
  };
  if (map[raw]) return map[raw];
  if (raw.length > 16) return `${raw.slice(0, 15)}…`;
  return raw;
}

function formatMs(ms) {
  if (ms === null || ms === undefined) return '—';
  const n = Number(ms);
  if (!Number.isFinite(n)) return '—';
  if (n >= 1000) return `${(n / 1000).toFixed(2)} s`;
  return `${Math.round(n)} ms`;
}

function nodeSubText(node) {
  if (isNotExecutedNode(node)) return `未启动 · ${node.reason_code || '未执行'}`;
  if (node.status === 'blocked') return `⊘ 已拦截 · ${formatMs(node.duration_ms)}`;
  if (node.status === 'error') return `✕ 异常 · ${formatMs(node.duration_ms)}`;
  if (node.cache_state === 'hit') return `⚡ 缓存命中 · ${formatMs(node.duration_ms)}`;
  return `✓ ${formatMs(node.duration_ms)} · ${node.typeLabel}`;
}

const edgeByTarget = computed(() => {
  const m = new Map();
  for (const e of props.edges || []) {
    if (e?.to) m.set(e.to, e);
  }
  return m;
});

const positionedNodes = computed(() => {
  const list = Array.isArray(props.nodes) ? props.nodes : [];
  if (!list.length) return [];

  if (layoutMode.value === 'sequence') {
    return list.map((node, idx) => ({
      ...node,
      x: PAD_X + idx * (NODE_W + GAP_X),
      y: PAD_Y + 20,
      label: friendlyName(node),
      typeLabel: TYPE_LABELS[node.type] || node.type || 'span',
      relation: edgeByTarget.value.get(node.node_id)?.relation || 'SEQUENCE',
    }));
  }

  let col = 0;
  const colById = new Map();
  const out = [];
  for (const node of list) {
    const rel = edgeByTarget.value.get(node.node_id)?.relation || 'SEQUENCE';
    const isToolBranch = rel === 'TOOL_DISPATCH' || node.type === 'tool';
    let xCol;
    let rowIdx;
    if (isToolBranch && node.parent_id && colById.has(node.parent_id)) {
      const siblingCount = out.filter(n => n.parent_id === node.parent_id && n.rowIdx === 1).length;
      xCol = colById.get(node.parent_id) + siblingCount * 0.96 + 0.32;
      rowIdx = 1;
      col = Math.max(col, Math.ceil(xCol) + 1);
    } else {
      xCol = col;
      rowIdx = 0;
      col += 1;
    }
    colById.set(node.node_id, xCol);
    out.push({
      ...node,
      rowIdx,
      x: PAD_X + xCol * (NODE_W + GAP_X),
      y: PAD_Y + rowIdx * ROW_H,
      label: friendlyName(node),
      typeLabel: TYPE_LABELS[node.type] || node.type || 'span',
      relation: rel,
    });
  }
  return out;
});

const nodeMap = computed(() => {
  const m = new Map();
  for (const n of positionedNodes.value) m.set(n.node_id, n);
  return m;
});

function isNodeDimmed(node) {
  const filter = String(props.spanTypeFilter || 'ALL').toLowerCase();
  return filter !== 'all' && String(node?.type || '').toLowerCase() !== filter;
}

const renderedEdges = computed(() => {
  const list = positionedNodes.value;
  if (list.length < 2) return [];
  const lines = [];
  if (layoutMode.value === 'sequence') {
    for (let i = 1; i < list.length; i += 1) {
      const a = list[i - 1];
      const b = list[i];
      const x1 = a.x + NODE_W;
      const y1 = a.y + NODE_H / 2;
      const x2 = b.x;
      const y2 = b.y + NODE_H / 2;
      lines.push({
        id: `${a.node_id}->${b.node_id}`,
        d: `M ${x1} ${y1} L ${x2} ${y2}`,
        isTool: b.type === 'tool',
        isSkipped: isNotExecutedNode(b),
        isDimmed: isNodeDimmed(a) || isNodeDimmed(b),
      });
    }
    return lines;
  }

  for (const edge of props.edges || []) {
    const a = nodeMap.value.get(edge.from);
    const b = nodeMap.value.get(edge.to);
    if (!a || !b) continue;
    const isTool = edge.relation === 'TOOL_DISPATCH';
    if (isTool) {
      const x1 = a.x + NODE_W / 2;
      const y1 = a.y + NODE_H;
      const x2 = b.x + NODE_W / 2;
      const y2 = b.y;
      const midY = (y1 + y2) / 2;
      lines.push({
        id: `${a.node_id}->${b.node_id}`,
        d: `M ${x1} ${y1} C ${x1} ${midY}, ${x2} ${midY}, ${x2} ${y2}`,
        isTool: true,
        isSkipped: isNotExecutedNode(b),
        isDimmed: isNodeDimmed(a) || isNodeDimmed(b),
      });
    } else {
      const x1 = a.x + NODE_W;
      const y1 = a.y + NODE_H / 2;
      const x2 = b.x;
      const y2 = b.y + NODE_H / 2;
      const midX = (x1 + x2) / 2;
      lines.push({
        id: `${a.node_id}->${b.node_id}`,
        d: `M ${x1} ${y1} C ${midX} ${y1}, ${midX} ${y2}, ${x2} ${y2}`,
        isTool: false,
        isSkipped: isNotExecutedNode(b),
        isDimmed: isNodeDimmed(a) || isNodeDimmed(b),
      });
    }
  }
  return lines;
});

const svgWidth = computed(() => {
  if (!positionedNodes.value.length) return 560;
  const maxX = Math.max(...positionedNodes.value.map(n => n.x + NODE_W));
  return Math.max(540, Math.ceil(maxX + PAD_X));
});

const svgHeight = computed(() => (layoutMode.value === 'hierarchy' ? 210 : 132));

function zoomIn() { zoom.value = Math.min(1.4, Number((zoom.value + 0.14).toFixed(2))); }
function zoomOut() { zoom.value = Math.max(0.4, Number((zoom.value - 0.12).toFixed(2))); }
function resetView() { zoom.value = 1; panX.value = 0; panY.value = 0; }
function fitCanvas() {
  const vw = viewportRef.value?.clientWidth || 0;
  if (vw <= 60) {
    zoom.value = 1;
    panX.value = 0;
    panY.value = 0;
    return;
  }
  const ratio = (vw - 24) / Math.max(1, svgWidth.value);
  zoom.value = Math.max(0.42, Math.min(1.0, Number(ratio.toFixed(2))));
  panX.value = 0;
  panY.value = 0;
}
function panLeft() { panX.value = Math.min(0, panX.value + 160); }
function panRight() {
  const vw = viewportRef.value?.clientWidth || 320;
  const maxShift = Math.max(0, Math.round(svgWidth.value * zoom.value - (vw - 24)));
  panX.value = Math.max(-maxShift, panX.value - 160);
}

function onPointerDown(e) {
  if (e.target?.closest?.('.pf-dag-node') || e.target?.closest?.('.pf-dag-controls')) return;
  dragging.value = true;
  dragStart = { x: e.clientX, y: e.clientY, px: panX.value, py: panY.value };
  e.currentTarget?.setPointerCapture?.(e.pointerId);
}
function onPointerMove(e) {
  if (!dragging.value || !dragStart) return;
  panX.value = Math.round(dragStart.px + (e.clientX - dragStart.x));
  panY.value = Math.max(-80, Math.min(80, Math.round(dragStart.py + (e.clientY - dragStart.y))));
}
function onPointerUp(e) {
  if (!dragging.value) return;
  dragging.value = false;
  dragStart = null;
  e.currentTarget?.releasePointerCapture?.(e.pointerId);
}
function onWheel(e) {
  if (!e.ctrlKey && !e.metaKey) return;
  e.preventDefault();
  if (e.deltaY < 0) zoomIn();
  else zoomOut();
}

watch(() => [props.nodes, layoutMode.value], () => {
  void nextTick(() => fitCanvas());
});

onMounted(() => {
  void nextTick(() => fitCanvas());
  if (typeof ResizeObserver !== 'undefined' && viewportRef.value) {
    resizeObserver = new ResizeObserver(() => fitCanvas());
    resizeObserver.observe(viewportRef.value);
  }
});

onBeforeUnmount(() => {
  resizeObserver?.disconnect();
  resizeObserver = null;
});
</script>

<template>
  <div class="pf-dag-board" data-trace-dag-graph>
    <div class="pf-dag-board__bar">
      <div class="pf-dag-board__meta">
        <strong>{{ scenarioLabel }}</strong>
        <span class="muted pf-tabular">共 {{ nodes.length }} 节点 · {{ formatMs(totalMs) }} · 可拖拽平移</span>
      </div>
      <div class="pf-dag-board__right">
        <span class="pf-dag-legend" aria-hidden="true">
          <span><i class="is-model"></i>模型</span>
          <span><i class="is-tool"></i>工具</span>
          <span><i class="is-gate"></i>门控</span>
        </span>
        <div class="pf-dag-board__modes" role="group" aria-label="图谱布局模式">
          <button
            type="button"
            class="pf-chip-btn pf-chip-btn--compact"
            :class="{ 'is-active': layoutMode === 'sequence' }"
            data-dag-layout="sequence"
            @click="layoutMode = 'sequence'"
          >
            执行顺序
          </button>
          <button
            type="button"
            class="pf-chip-btn pf-chip-btn--compact"
            :class="{ 'is-active': layoutMode === 'hierarchy' }"
            data-dag-layout="hierarchy"
            @click="layoutMode = 'hierarchy'"
          >
            父子关系
          </button>
        </div>
      </div>
    </div>

    <div
      ref="viewportRef"
      class="pf-dag-viewport"
      :class="{ 'is-dragging': dragging }"
      @pointerdown="onPointerDown"
      @pointermove="onPointerMove"
      @pointerup="onPointerUp"
      @pointercancel="onPointerUp"
      @wheel="onWheel"
    >
      <svg
        class="pf-dag-svg"
        :viewBox="`0 0 ${svgWidth} ${svgHeight}`"
        :style="{ width: `${Math.round(svgWidth * zoom)}px`, height: `${Math.round(svgHeight * zoom)}px`, transform: `translate(${panX}px, ${panY}px)` }"
        role="img"
        aria-label="Agent 执行图谱"
      >
        <defs>
          <marker :id="arrowId" viewBox="0 0 8 8" refX="7" refY="4" markerWidth="6" markerHeight="6" orient="auto">
            <path d="M 0 1 L 7 4 L 0 7 z" fill="var(--border-strong)" />
          </marker>
          <marker :id="arrowToolId" viewBox="0 0 8 8" refX="7" refY="4" markerWidth="6" markerHeight="6" orient="auto">
            <path d="M 0 1 L 7 4 L 0 7 z" fill="var(--accent-sky)" />
          </marker>
        </defs>

        <path
          v-for="edge in renderedEdges"
          :key="edge.id"
          :d="edge.d"
          fill="none"
          :stroke="edge.isTool ? 'var(--accent-sky)' : 'var(--border-strong)'"
          :stroke-opacity="edge.isDimmed ? 0.12 : (edge.isSkipped ? 0.42 : 0.9)"
          :stroke-dasharray="edge.isTool || edge.isSkipped ? '5 3' : 'none'"
          stroke-width="1.6"
          :marker-end="edge.isTool ? `url(#${arrowToolId})` : `url(#${arrowId})`"
        />

        <g
          v-for="node in positionedNodes"
          :key="node.node_id"
          class="pf-dag-node"
          :class="{
            'is-selected': selectedNodeId === node.node_id,
            'is-hovered': hoveredNodeId === node.node_id,
            'is-error': node.status === 'error',
            'is-skipped': isNotExecutedNode(node),
            'is-blocked': node.status === 'blocked',
            'is-cached': node.cache_state === 'hit',
            'is-dimmed': isNodeDimmed(node),
            [`is-type-${node.type}`]: true,
          }"
          :transform="`translate(${node.x}, ${node.y})`"
          role="button"
          tabindex="0"
          :aria-label="`节点 ${node.label}，状态 ${node.status}，耗时 ${formatMs(node.duration_ms)}`"
          :data-dag-node="node.node_id"
          :style="{ opacity: isNodeDimmed(node) ? 0.28 : 1 }"
          :data-dag-status="node.status"
          @click="emit('select', node.node_id)"
          @mouseenter="emit('hover', node.node_id)"
          @mouseleave="emit('hover', '')"
          @keydown.enter.prevent="emit('select', node.node_id)"
          @keydown.space.prevent="emit('select', node.node_id)"
        >
          <rect
            class="pf-dag-node__rect"
            x="0"
            y="0"
            :width="NODE_W"
            :height="NODE_H"
            rx="10"
          />
          <rect
            class="pf-dag-node__stripe"
            x="0"
            y="6"
            width="4"
            :height="NODE_H - 12"
            rx="2"
          />
          <circle class="pf-dag-node__dot" cx="16" cy="21" r="4" />
          <text class="pf-dag-node__title" x="26" y="25">{{ node.label }}</text>
          <text class="pf-dag-node__sub pf-tabular" x="14" y="46">{{ nodeSubText(node) }}</text>
        </g>
      </svg>

      <div class="pf-dag-controls" aria-label="画布缩放控制">
        <button type="button" title="左移" aria-label="左移画布" @click="panLeft">&lt;</button>
        <button type="button" title="右移" aria-label="右移画布" @click="panRight">&gt;</button>
        <button type="button" title="缩小" aria-label="缩小图谱" @click="zoomOut">−</button>
        <button type="button" title="放大" aria-label="放大图谱" @click="zoomIn">+</button>
        <button type="button" title="自适应画布" aria-label="自适应画布" data-dag-fit @click="fitCanvas">适配</button>
        <button type="button" title="复位起点" aria-label="复位图谱" @click="resetView">起点</button>
      </div>
    </div>
  </div>
</template>
