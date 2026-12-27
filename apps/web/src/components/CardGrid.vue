<script setup>
/**
 * CardGrid — 浏览侧响应式网格：默认 4 列；≤1360 3 列；≤900 2 列；≤600 1 列。
 * 列数由 CSS 断点控制，组件只负责语义容器与 gap。
 */
const props = defineProps({
  label: { type: String, default: '' },
});
</script>

<template>
  <div class="card-grid" role="list" :aria-label="props.label || undefined">
    <slot />
  </div>
</template>
