<script setup>
import {computed, ref} from 'vue';

const props = defineProps({
  nodes: { type: Array, default: () => [] },
  edges: { type: Array, default: () => [] },
  selectedNodeId: { type: String, default: '' },
  scenarioLabel: { type: String, default: '本次运行' },
  totalMs: { type: Number, default: 0 },
});

const emit = defineEmits(['select']);

const layoutMode = ref('sequence'); // 'sequence' | 'hierarchy'
const zoom = ref(1);
const panX = ref(0);

const NODE_W = 148;
const NODE_H = 56;
const GAP_X = 36;
const ROW_H = 92;
const PAD_X = 28;
const PAD_Y = 26;

const TYPE_LABELS = {
  turn: '运行周期',
  gate: '规则守卫',
  model: '模型思考',
  tool: '工具调用',
};

function friendlyName(node) {
  const raw = String(node?.name || node?.type || '节点');
  const map = {
    'intent_route:danmu_metrics': '意图路由 · 弹幕统计',
    'intent_route:course_qa': '意图路由 · 课程问答',
    'intent_route:interview_coach': '意图路由 · 面试教练',
    'intent_route:memory_recall': '意图路由 · 记忆召回',
    'intent_route:followup_reuse': '追问复用判断',
    query_danmu_metrics: '查询弹幕指标',
    hybrid_course_retrieve: '混合课程检索',
    search_private_transcript: '私有转写检索',
    recall_personal_memory: '个人记忆召回',
    reuse_verified_turn: '复用已验结论',
    auxiliary_synthesis: '模型综合生成',
    deterministic_evidence_compose: '确定性证据拼装',
  };
  if (map[raw]) return map[raw];
  if (raw.length > 18) return `${raw.slice(0, 17)}…`;
  return raw;
}

function formatMs(ms) {
  if (ms === null || ms === undefined) return '—';
  const n = Number(ms);
  if (!Number.isFinite(n)) return '—';
  if (n >= 1000) return `${(n / 1000).toFixed(2)} s`;
  return `${Math.round(n)} ms`;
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
      y: PAD_Y + 28,
      label: friendlyName(node),
      typeLabel: TYPE_LABELS[node.type] || node.type || 'span',
      relation: edgeByTarget.value.get(node.node_id)?.relation || 'SEQUENCE',
    }));
  }

  // Hierarchy mode: main lane (y=PAD_Y) + tool child lane (y=PAD_Y + ROW_H)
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
      xCol = colById.get(node.parent_id) + siblingCount * 0.88 + 0.45;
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

const renderedEdges = computed(() => {
  const list = positionedNodes.value;
  if (list.length < 2) return [];
  const lines = [];
  if (layoutMode.value === 'sequence') {
    for (let i = 1; i < list.length; i++) {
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
      });
    }
  }
  return lines;
});

const svgWidth = computed(() => {
  if (!positionedNodes.value.length) return 680;
  const maxX = Math.max(...positionedNodes.value.map(n => n.x + NODE_W));
  return Math.max(680, Math.ceil(maxX + PAD_X + 20));
});

const svgHeight = computed(() => (layoutMode.value === 'hierarchy' ? 210 : 140));

function zoomIn() { zoom.value = Math.min(1.4, Number((zoom.value + 0.15).toFixed(2))); }
function zoomOut() { zoom.value = Math.max(0.65, Number((zoom.value - 0.15).toFixed(2))); }
function resetView() { zoom.value = 1; panX.value = 0; }
function panLeft() { panX.value = Math.min(0, panX.value + 160); }
function panRight() { panX.value = Math.max(-(svgWidth.value - 360), panX.value - 160); }
</script>

<template>
  <div class="pf-dag-board" data-trace-dag-graph>
    <div class="pf-dag-board__bar">
      <div class="pf-dag-board__meta">
        <strong>{{ scenarioLabel }}</strong>
        <span class="muted pf-tabular">共 {{ nodes.length }} 节点 · {{ formatMs(totalMs) }}</span>
      </div>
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

    <div class="pf-dag-viewport">
      <svg
        class="pf-dag-svg"
        :viewBox="`0 0 ${svgWidth} ${svgHeight}`"
        :style="{ width: `${Math.round(svgWidth * zoom)}px`, height: `${Math.round(svgHeight * zoom)}px`, transform: `translateX(${panX}px)` }"
        role="img"
        aria-label="Agent 执行图谱"
      >
        <defs>
          <marker id="pf-dag-arrow" viewBox="0 0 8 8" refX="7" refY="4" markerWidth="6" markerHeight="6" orient="auto">
            <path d="M 0 1 L 7 4 L 0 7 z" fill="var(--border-strong)" />
          </marker>
          <marker id="pf-dag-arrow-tool" viewBox="0 0 8 8" refX="7" refY="4" markerWidth="6" markerHeight="6" orient="auto">
            <path d="M 0 1 L 7 4 L 0 7 z" fill="var(--accent-sky)" />
          </marker>
        </defs>

        <path
          v-for="edge in renderedEdges"
          :key="edge.id"
          :d="edge.d"
          fill="none"
          :stroke="edge.isTool ? 'var(--accent-sky)' : 'var(--border-strong)'"
          :stroke-dasharray="edge.isTool ? '5 3' : 'none'"
          stroke-width="1.6"
          :marker-end="edge.isTool ? 'url(#pf-dag-arrow-tool)' : 'url(#pf-dag-arrow)'"
        />

        <g
          v-for="node in positionedNodes"
          :key="node.node_id"
          class="pf-dag-node"
          :class="{
            'is-selected': selectedNodeId === node.node_id,
            'is-error': node.status === 'error',
            [`is-type-${node.type}`]: true,
          }"
          :transform="`translate(${node.x}, ${node.y})`"
          role="button"
          tabindex="0"
          :aria-label="`节点 ${node.label}，耗时 ${formatMs(node.duration_ms)}`"
          @click="emit('select', node.node_id)"
          @keydown.enter.prevent="emit('select', node.node_id)"
        >
          <rect
            class="pf-dag-node__rect"
            x="0"
            y="0"
            :width="NODE_W"
            :height="NODE_H"
            rx="10"
          />
          <circle
            class="pf-dag-node__dot"
            cx="14"
            cy="20"
            r="4.2"
          />
          <text class="pf-dag-node__title" x="24" y="24">{{ node.label }}</text>
          <text class="pf-dag-node__sub pf-tabular" x="14" y="43">
            {{ node.status === 'error' ? '✕' : '✓' }} {{ formatMs(node.duration_ms) }} · {{ node.typeLabel }}
          </text>
        </g>
      </svg>

      <div class="pf-dag-controls" aria-label="画布缩放控制">
        <button type="button" title="左移" aria-label="左移画布" @click="panLeft">&lt;</button>
        <button type="button" title="右移" aria-label="右移画布" @click="panRight">&gt;</button>
        <button type="button" title="缩小" aria-label="缩小图谱" @click="zoomOut">−</button>
        <button type="button" title="放大" aria-label="放大图谱" @click="zoomIn">+</button>
        <button type="button" title="复位起点" aria-label="复位图谱" @click="resetView">起点</button>
      </div>
    </div>
  </div>
</template>
