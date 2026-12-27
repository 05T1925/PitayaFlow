<script setup>
import {computed, ref} from 'vue';

const props = defineProps({
  totalTokens: { type: Number, default: 0 },
  totalBytes: { type: Number, default: 0 },
  budgetBytes: { type: Number, default: 98_304 },
  segments: { type: Array, default: () => [] },
});

const hoveredName = ref('');
const RADIUS = 52;
const CIRCUMFERENCE = 2 * Math.PI * RADIUS;
const PALETTE = [
  'var(--chart-1)',
  'var(--chart-2)',
  'var(--chart-3)',
  'var(--chart-4)',
  'var(--chart-5)',
  'var(--chart-6)',
];

const BUCKET_LABELS = {
  system: '系统消息',
  system_prompt: '系统消息',
  user_message: '用户消息',
  assistant_history: '助手消息',
  history: '历史对话',
  transcript: '转写证据',
  evidence_snippets: '原文证据',
  outline: '题目边界',
  memory: '个人记忆',
  user_memory: '个人记忆',
  tool_results: '工具结果',
  tool_schema: '工具定义',
  claims: '待核论断',
  request_overhead: '请求开销',
};

function formatBytes(bytes) {
  const n = Number(bytes) || 0;
  if (n >= 1024) return `${(n / 1024).toFixed(1)} KiB`;
  return `${Math.round(n)} B`;
}

const resolvedTotalBytes = computed(() => {
  if (props.totalBytes > 0) return props.totalBytes;
  const fromSeg = (props.segments || []).reduce((sum, item) => sum + Math.max(0, Number(item.bytes ?? item.estimated_bytes) || 0), 0);
  if (fromSeg > 0) return fromSeg;
  return props.totalTokens > 0 ? props.totalTokens * 4 : 0;
});

const arcs = computed(() => {
  const list = Array.isArray(props.segments) ? props.segments : [];
  const sumBytes = list.reduce((sum, item) => sum + Math.max(0, Number(item.bytes ?? item.estimated_bytes) || 0), 0);
  const useBytes = sumBytes > 0;
  const computedTotalTokens = list.reduce((sum, item) => sum + Math.max(0, Number(item.tokens) || 0), 0);
  const denominator = useBytes
    ? Math.max(1, sumBytes)
    : (props.totalTokens > 0 ? props.totalTokens : Math.max(1, computedTotalTokens));

  let offset = 0;
  return list.map((item, idx) => {
    const tokens = Math.max(0, Number(item.tokens) || 0);
    const bytes = Math.max(0, Number(item.bytes ?? item.estimated_bytes) || tokens * 4);
    const weight = useBytes ? bytes : tokens;
    const ratio = denominator > 0 ? weight / denominator : 0;
    const length = ratio * CIRCUMFERENCE;
    const arc = {
      name: item.name,
      label: BUCKET_LABELS[item.name] || item.name,
      tokens,
      bytes,
      percent: useBytes
        ? Number((ratio * 100).toFixed(1))
        : (Number.isFinite(item.percent) ? item.percent : Number((ratio * 100).toFixed(1))),
      color: PALETTE[idx % PALETTE.length],
      dasharray: `${length.toFixed(2)} ${CIRCUMFERENCE.toFixed(2)}`,
      dashoffset: (-offset).toFixed(2),
    };
    offset += length;
    return arc;
  });
});

const hoveredArc = computed(() => arcs.value.find(a => a.name === hoveredName.value) || null);
const centerPrimary = computed(() => {
  if (hoveredArc.value) return formatBytes(hoveredArc.value.bytes);
  return resolvedTotalBytes.value > 0 ? formatBytes(resolvedTotalBytes.value) : String(props.totalTokens);
});
const centerSub = computed(() => {
  if (hoveredArc.value) return `${hoveredArc.value.label} · ${hoveredArc.value.percent.toFixed(1)}%`;
  return resolvedTotalBytes.value > 0 ? `/ ${Math.round(props.budgetBytes / 1024)} KiB` : 'context tokens';
});
</script>

<template>
  <div class="pf-donut-wrap" data-context-donut>
    <svg class="pf-donut-svg" viewBox="0 0 156 156" role="img" :aria-label="`上下文构成共 ${totalTokens} tokens`">
      <circle class="pf-donut-track" cx="78" cy="78" :r="RADIUS" fill="none" stroke-width="16" />
      <circle
        v-for="arc in arcs"
        :key="arc.name"
        class="pf-donut-seg"
        :class="{ 'is-dimmed': hoveredName && hoveredName !== arc.name, 'is-hovered': hoveredName === arc.name }"
        :data-donut-segment="arc.name"
        cx="78"
        cy="78"
        :r="RADIUS"
        fill="none"
        :stroke-width="hoveredName === arc.name ? 19 : 16"
        :stroke="arc.color"
        :stroke-dasharray="arc.dasharray"
        :stroke-dashoffset="arc.dashoffset"
        transform="rotate(-90 78 78)"
        @mouseenter="hoveredName = arc.name"
        @mouseleave="hoveredName = ''"
      />
      <text x="78" y="72" text-anchor="middle" class="pf-donut-total pf-tabular">{{ centerPrimary }}</text>
      <text x="78" y="88" text-anchor="middle" class="pf-donut-sub pf-tabular">{{ centerSub }}</text>
      <text v-if="!hoveredArc && totalTokens > 0 && resolvedTotalBytes > 0" x="78" y="102" text-anchor="middle" class="pf-donut-sub pf-tabular">{{ totalTokens }} tok</text>
    </svg>

    <ul v-if="arcs.length" class="pf-donut-legend" data-donut-legend>
      <li
        v-for="arc in arcs"
        :key="arc.name"
        class="pf-donut-legend__item"
        :class="{ 'is-hovered': hoveredName === arc.name }"
        @mouseenter="hoveredName = arc.name"
        @mouseleave="hoveredName = ''"
      >
        <span class="pf-donut-swatch" :style="{ background: arc.color }" aria-hidden="true"></span>
        <span class="pf-donut-legend__name">{{ arc.label }}</span>
        <span class="pf-donut-legend__val pf-tabular">{{ formatBytes(arc.bytes) }} · {{ arc.percent.toFixed(1) }}%</span>
      </li>
    </ul>
    <p v-else class="muted">暂无上下文分布记录。</p>
  </div>
</template>
