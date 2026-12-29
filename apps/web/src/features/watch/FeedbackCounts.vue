<script setup>
import {computed} from 'vue';

const props = defineProps({report: {type: Object, required: true}});
const counts = computed(() => props.report.selection_counts);
</script>

<template>
  <div class="pf-tabular" data-feedback-counts>
    <template v-if="counts">
      <strong>{{ report.selection_mode === 'REPRESENTATIVE_CLUSTERED' ? '代表样本' : '全部有效发言' }}</strong>
      <p class="muted">原始 / 过滤后 / 入选</p>
      <p>弹幕 {{ counts.raw_danmu_count }} / {{ counts.eligible_danmu_count }} / {{ counts.selected_danmu_count }}</p>
      <p>评论 {{ counts.raw_comment_count }} / {{ counts.eligible_comment_count }} / {{ counts.selected_comment_count }}</p>
    </template>
    <p v-else>弹幕 {{ report.total_danmu }} 条 · 评论 {{ report.total_comments }} 条</p>
  </div>
</template>
