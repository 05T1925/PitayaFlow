<script setup>
import {nextTick,ref} from 'vue';

/**
 * SectionTabs — 分区/筛选项。支持鼠标与键盘（←/→/Home/End）切换，
 * 使用 roving tabindex，保证 Tab 键只停在当前项上。
 */
const props = defineProps({
  items: { type: Array, required: true }, // [{value,label,count?}]
  modelValue: { type: String, required: true },
  ariaLabel: { type: String, default: '分区' },
  // PF-UI-06：传入时每个 tab 带 id 与 aria-controls，指向 `${idBase}-panel-${value}` 的 tabpanel；
  // 不传时与原来完全一样（筛选用的分区标签没有面板）。
  idBase: { type: String, default: '' },
});
const emit = defineEmits(['update:modelValue']);
const buttons = ref([]);

function select(value) {
  if (value !== props.modelValue) emit('update:modelValue', value);
}
async function onKeydown(event, index) {
  const last = props.items.length - 1;
  let next = null;
  if (event.key === 'ArrowRight') next = index === last ? 0 : index + 1;
  else if (event.key === 'ArrowLeft') next = index === 0 ? last : index - 1;
  else if (event.key === 'Home') next = 0;
  else if (event.key === 'End') next = last;
  if (next === null) return;
  event.preventDefault();
  select(props.items[next].value);
  await nextTick();
  buttons.value[next]?.focus();
}
</script>

<template>
  <div class="section-tabs" role="tablist" :aria-label="props.ariaLabel">
    <button
      v-for="(item, index) in props.items"
      :key="item.value"
      ref="buttons"
      type="button"
      role="tab"
      class="section-tab"
      :class="{ 'is-active': item.value === props.modelValue }"
      :id="props.idBase ? `${props.idBase}-tab-${item.value}` : undefined"
      :aria-controls="props.idBase ? `${props.idBase}-panel-${item.value}` : undefined"
      :aria-selected="item.value === props.modelValue ? 'true' : 'false'"
      :tabindex="item.value === props.modelValue ? 0 : -1"
      @click="select(item.value)"
      @keydown="onKeydown($event, index)"
    >
      {{ item.label }}<span v-if="item.count !== undefined" class="section-tab__count">{{ item.count }}</span>
    </button>
  </div>
</template>
