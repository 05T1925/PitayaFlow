<script setup>
import Icon from '../Icon.vue';

/**
 * EmptyState — 空态/无结果/错误态的统一表达。
 * 只负责"说明发生了什么 + 下一步可做什么"，不内嵌业务请求。
 */
const props = defineProps({
  title: { type: String, required: true },
  description: { type: String, default: '' },
  icon: { type: String, default: 'upload' },
  tone: { type: String, default: 'neutral' }, // neutral | danger | warn
  compact: { type: Boolean, default: false },
});
</script>

<template>
  <div class="empty" :class="[{ 'empty--compact': props.compact }, `empty--${props.tone}`]" role="status">
    <span class="empty-icon"><Icon :name="props.icon" :size="26" /></span>
    <strong>{{ props.title }}</strong>
    <p v-if="props.description">{{ props.description }}</p>
    <div v-if="$slots.default" class="empty-actions"><slot /></div>
  </div>
</template>
