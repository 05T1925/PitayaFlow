<script setup>
import {computed} from 'vue';

const props = defineProps({
  totalMs: { type: Number, default: 0 },
  ttftMs: { type: Number, default: null },
  generationMs: { type: Number, default: null },
  decodeTps: { type: Number, default: null },
});

const RADIUS = 52;
const CIRCUMFERENCE = 2 * Math.PI * RADIUS;

const hasTtft = computed(() =>
  props.ttftMs !== null && props.ttftMs !== undefined && Number.isFinite(Number(props.ttftMs)) && props.totalMs > 0,
);

const ttftVal = computed(() => (hasTtft.value ? Math.max(0, Math.min(props.totalMs, Number(props.ttftMs))) : 0));
const genVal = computed(() => {
  if (!hasTtft.value) return Math.max(0, Number(props.totalMs) || 0);
  if (props.generationMs !== null && props.generationMs !== undefined && Number.isFinite(Number(props.generationMs))) {
    return Math.max(0, Number(props.generationMs));
  }
  return Math.max(0, Number(props.totalMs) - ttftVal.value);
});

const splitDenom = computed(() => (hasTtft.value ? Math.max(1, ttftVal.value + genVal.value) : Math.max(1, Number(props.totalMs) || 1)));
const ttftPct = computed(() => (hasTtft.value ? Number(((ttftVal.value / splitDenom.value) * 100).toFixed(1)) : 0));
const genPct = computed(() => (hasTtft.value ? Number(Math.max(0, 100 - ttftPct.value).toFixed(1)) : 100));

const ttftLen = computed(() => (hasTtft.value ? (ttftPct.value / 100) * CIRCUMFERENCE : 0));
const genLen = computed(() => (hasTtft.value ? (genPct.value / 100) * CIRCUMFERENCE : CIRCUMFERENCE));

function formatMs(ms) {
  const n = Number(ms) || 0;
  return n >= 1000 ? `${(n / 1000).toFixed(2)} s` : `${Math.round(n)} ms`;
}
</script>

<template>
  <div class="pf-donut-wrap pf-latency-donut" data-latency-donut>
    <svg class="pf-donut-svg" viewBox="0 0 156 156" role="img" :aria-label="`总响应耗时 ${formatMs(totalMs)}`">
      <circle class="pf-donut-track" cx="78" cy="78" :r="RADIUS" fill="none" stroke-width="16" />
      <circle
        v-if="hasTtft"
        class="pf-donut-seg"
        cx="78"
        cy="78"
        :r="RADIUS"
        fill="none"
        stroke-width="16"
        stroke="var(--chart-2)"
        :stroke-dasharray="`${ttftLen.toFixed(2)} ${CIRCUMFERENCE.toFixed(2)}`"
        stroke-dashoffset="0"
        transform="rotate(-90 78 78)"
      />
      <circle
        class="pf-donut-seg"
        cx="78"
        cy="78"
        :r="RADIUS"
        fill="none"
        stroke-width="16"
        :stroke="hasTtft ? 'var(--chart-1)' : 'var(--chart-3)'"
        :stroke-dasharray="`${genLen.toFixed(2)} ${CIRCUMFERENCE.toFixed(2)}`"
        :stroke-dashoffset="hasTtft ? (-ttftLen).toFixed(2) : '0'"
        transform="rotate(-90 78 78)"
      />
      <text x="78" y="74" text-anchor="middle" class="pf-donut-total pf-tabular">{{ formatMs(totalMs) }}</text>
      <text x="78" y="92" text-anchor="middle" class="pf-donut-sub">总响应耗时</text>
    </svg>

    <ul class="pf-donut-legend">
      <li v-if="hasTtft" class="pf-donut-legend__item">
        <span class="pf-donut-swatch" style="background: var(--chart-2)" aria-hidden="true"></span>
        <span class="pf-donut-legend__name">首 Token · TTFT</span>
        <span class="pf-donut-legend__val pf-tabular">{{ Math.round(ttftVal) }} ms · {{ ttftPct }}%</span>
      </li>
      <li v-else class="pf-donut-legend__item">
        <span class="pf-donut-swatch" style="background: var(--chart-3)" aria-hidden="true"></span>
        <span class="pf-donut-legend__name">首 Token · TTFT</span>
        <span class="pf-donut-legend__val">未上报（无首字采样）</span>
      </li>
      <li v-if="hasTtft" class="pf-donut-legend__item">
        <span class="pf-donut-swatch" style="background: var(--chart-1)" aria-hidden="true"></span>
        <span class="pf-donut-legend__name">后续响应</span>
        <span class="pf-donut-legend__val pf-tabular">{{ Math.round(genVal) }} ms · {{ genPct }}%</span>
      </li>
      <li v-if="decodeTps !== null && decodeTps !== undefined" class="pf-donut-legend__item">
        <span class="pf-donut-swatch" style="background: var(--chart-4)" aria-hidden="true"></span>
        <span class="pf-donut-legend__name">生成速率</span>
        <span class="pf-donut-legend__val pf-tabular">{{ decodeTps }} tok/s</span>
      </li>
    </ul>
  </div>
</template>
