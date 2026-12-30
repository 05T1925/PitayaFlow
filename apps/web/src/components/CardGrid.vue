<script setup>
import {Comment, Fragment, Text, computed, useSlots} from 'vue';

/**
 * CardGrid — 浏览侧响应式网格：默认 4 列；≤1360 3 列；≤900 2 列；≤600 1 列。
 * 列数由 CSS 断点控制，组件只负责语义容器与 gap。
 */
const props = defineProps({
  label: { type: String, default: '' },
});
const slots = useSlots();

function flattenVNodes(nodes, out = []) {
  for (const node of nodes || []) {
    if (!node || node.type === Comment) continue;
    if (node.type === Text && !String(node.children || '').trim()) continue;
    if (node.type === Fragment && Array.isArray(node.children)) {
      flattenVNodes(node.children, out);
      continue;
    }
    out.push(node);
  }
  return out;
}

const items = computed(() => flattenVNodes(slots.default?.() || []));
</script>

<template>
  <div class="card-grid" role="list" :aria-label="props.label || undefined">
    <div v-for="(item, index) in items" :key="item.key ?? index" role="listitem">
      <component :is="item" />
    </div>
  </div>
</template>
