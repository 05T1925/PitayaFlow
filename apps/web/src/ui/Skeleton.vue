<!-- eslint-disable vue/multi-word-component-names -->
<script setup>
/**
 * Skeleton — 加载占位。加载语义放在 aria-busy，动画由 tokens 的时长驱动；
 * prefers-reduced-motion 下自动停动画（见 style.css）。
 */
const props = defineProps({
  variant: { type: String, default: 'line' }, // line | title | card | text
  count: { type: Number, default: 1 },
  width: { type: String, default: '' },
  height: { type: String, default: '' },
});
</script>

<template>
  <span class="ui-skeleton" :class="`ui-skeleton--${props.variant}`" aria-hidden="true">
    <span
      v-for="index in props.count"
      :key="index"
      class="ui-skeleton__bar"
      :style="{ width: props.width || undefined, height: props.height || undefined }"
    />
  </span>
</template>
