<script setup>
/**
 * BaseButton — 全站唯一的按钮外观入口。
 * 变体只决定视觉，不携带业务语义；点击区固定不小于 --tap-min（44px）。
 */
const props = defineProps({
  variant: { type: String, default: 'secondary' }, // primary | secondary | ghost | text | danger
  size: { type: String, default: 'md' },           // md | sm
  block: { type: Boolean, default: false },
  disabled: { type: Boolean, default: false },
  type: { type: String, default: 'button' },
});
defineEmits(['click']);
</script>

<template>
  <button
    :type="props.type"
    class="ui-btn"
    :class="[`ui-btn--${props.variant}`, `ui-btn--${props.size}`, { 'ui-btn--block': props.block }]"
    :disabled="props.disabled"
    @click="$emit('click', $event)"
  >
    <slot />
  </button>
</template>
