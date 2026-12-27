<script setup>
import {computed} from 'vue';

const props = defineProps({
  totalTokens: { type: Number, default: 0 },
  segments: { type: Array, default: () => [] },
});

const RADIUS = 54;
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
  system: '系统指令',
  transcript: '转写证据',
  outline: '题目边界',
  memory: '个人记忆',
  tool_results: '工具返回',
  claims: '待核论断',
};

const arcs = computed(() => {
  const list = Array.isArray(props.segments) ? props.segments : [];
  const computedTotal = list.reduce((sum, item) => sum + Math.max(0, Number(item.tokens) || 0), 0);
  const denominator = props.totalTokens > 0 ? props.totalTokens : Math.max(1, computedTotal);

  let offset = 0;
  return list.map((item, idx) => {
    const tokens = Math.max(0, Number(item.tokens) || 0);
    const ratio = denominator > 0 ? tokens / denominator : 0;
    const length = ratio * CIRCUMFERENCE;
    const arc = {
      name: item.name,
      label: BUCKET_LABELS[item.name] || item.name,
      tokens,
      percent: Number.isFinite(item.percent) ? item.percent : Number((ratio * 100).toFixed(2)),
      color: PALETTE[idx % PALETTE.length],
      dasharray: `${length.toFixed(2)} ${CIRCUMFERENCE.toFixed(2)}`,
      dashoffset: (-offset).toFixed(2),
    };
    offset += length;
    return arc;
  });
});
</script>

<template>
  <div class="pf-donut-wrap" data-context-donut>
    <svg class="pf-donut-svg" viewBox="0 0 160 160" role="img" :aria-label="`上下文构成共 ${totalTokens} tokens`">
      <circle class="pf-donut-track" cx="80" cy="80" :r="RADIUS" fill="none" stroke-width="18" />
      <circle
        v-for="arc in arcs"
        :key="arc.name"
        class="pf-donut-seg"
        :data-donut-segment="arc.name"
        cx="80"
        cy="80"
        :r="RADIUS"
        fill="none"
        stroke-width="18"
        :stroke="arc.color"
        :stroke-dasharray="arc.dasharray"
        :stroke-dashoffset="arc.dashoffset"
        transform="rotate(-90 80 80)"
      />
      <text x="80" y="76" text-anchor="middle" class="pf-donut-total pf-tabular">{{ totalTokens }}</text>
      <text x="80" y="94" text-anchor="middle" class="pf-donut-sub">context tokens</text>
    </svg>

    <ul v-if="arcs.length" class="pf-donut-legend" data-donut-legend>
      <li v-for="arc in arcs" :key="arc.name" class="pf-donut-legend__item">
        <span class="pf-donut-swatch" :style="{ background: arc.color }" aria-hidden="true"></span>
        <span class="pf-donut-legend__name">{{ arc.label }}</span>
        <span class="pf-donut-legend__val pf-tabular">{{ arc.percent.toFixed(1) }}%</span>
      </li>
    </ul>
    <p v-else class="muted">暂无上下文分布记录。</p>
  </div>
</template>
