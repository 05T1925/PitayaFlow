<!-- eslint-disable vue/multi-word-component-names -->
<script setup>
/**
 * Tag — 状态/分类标签。tone 只表达语义层级，颜色全部来自 tokens.css。
 */
const props = defineProps({
  tone: { type: String, default: 'neutral' }, // neutral | brand | info | ok | warn | danger
  size: { type: String, default: 'md' },      // md | sm
});
</script>

<template>
  <span class="ui-tag" :class="[`ui-tag--${props.tone}`, `ui-tag--${props.size}`]"><slot /></span>
</template>
