<script setup>
import {computed, ref, watch} from 'vue';
import Icon from '../../Icon.vue';
import {apiJson} from '../shared/apiClient.js';
import {formatStamp} from '../../lib/format.js';
import {addDemoGapCard} from './workbenchSource.js';

const props = defineProps({
  mediaId: {type: String, required: true}, questionId: {type: String, default: ''},
  questionText: {type: String, default: ''}, gaps: {type: Array, default: () => []},
  token: {type: String, default: ''}, demoMode: {type: Boolean, default: false}, isReal: {type: Boolean, default: false},
  allowDemoSave: {type: Boolean, default: false},
});
const emit = defineEmits(['open-course', 'card-created']);
const expanded = ref(false), loading = ref(false), saving = ref(''), errorText = ref(''), noticeText = ref('');
const items = ref([]), loaded = ref(false);
const gapText = computed(() => props.gaps.filter(Boolean).join('；').slice(0, 500));

async function demoLinks() {
  const {DEMO_LONG_VIDEOS, DEMO_VIDEOS} = await import('../demo/demoData.js');
  const replacedLegacy = new Set((DEMO_LONG_VIDEOS || []).map(v => v.legacy_demo_id).filter(Boolean));
  const pool = [
    ...(DEMO_LONG_VIDEOS || []),
    ...(DEMO_VIDEOS || []).filter(v => !replacedLegacy.has(v.video_id)),
  ];
  const terms = (props.questionText + ' ' + gapText.value).toLocaleLowerCase();
  return pool.flatMap(video => (video.chapters || []).map(chapter => ({
    video_id: video.video_id, video_title: video.title, source_version: video.source_version,
    segment_id: chapter.id, start_ms: chapter.start_ms, end_ms: chapter.end_ms, source_type: 'NARRATION',
    snippet: chapter.title + '：' + chapter.summary,
    matched_terms: terms.includes('脑裂') && chapter.title.includes('主从') ? ['脑裂', '复制'] : ['面试缺口'],
  }))).slice(0, 5);
}

async function loadLinks(force = false) {
  if (loading.value) return;
  expanded.value = true; errorText.value = ''; noticeText.value = '';
  if (loaded.value && !force) return;
  if (props.demoMode || !props.isReal || !props.token) { items.value = await demoLinks(); loaded.value = true; return; }
  loading.value = true;
  try {
    const data = await apiJson('/media/' + encodeURIComponent(props.mediaId) + '/review/gap-course-links', {
      token: props.token, method: 'POST',
      body: {question_id: props.questionId || null, question_text: props.questionText, gaps: props.gaps, max_results: 5},
    });
    items.value = Array.isArray(data?.items) ? data.items : []; loaded.value = true;
  } catch (err) { errorText.value = String(err?.message || err); }
  finally { loading.value = false; }
}

async function saveCard(item) {
  if (saving.value) return;
  if (props.demoMode) {
    if (!props.allowDemoSave) {
      noticeText.value = '体验模式仅展示匹配结果，不会写入真实学习卡。';
      return;
    }
    const saved = addDemoGapCard({
      video_id: item.video_id,
      video_title: item.video_title || item.video_id,
      source_version: Number(item.source_version) || 1,
      segment_id: item.segment_id,
      start_ms: Number(item.start_ms) || 0,
      end_ms: Number(item.end_ms) || 0,
      snippet: item.snippet || '',
      matched_terms: Array.isArray(item.matched_terms) ? item.matched_terms : [],
      source_kind: 'INTERVIEW_GAP',
      source_status: 'AVAILABLE',
      question: props.questionText || '面试缺口复习',
      note: '面试缺口：' + (gapText.value || '待补充') + '\n课程摘录：' + (item.snippet || ''),
      interview_media_id: props.mediaId,
      interview_question_id: props.questionId || '',
      interview_gap_text: gapText.value || '',
    });
    noticeText.value = '已存入本页签演示复习卡（零网络写入），可直接用于本题再练核验。';
    emit('card-created', saved || item);
    return;
  }
  if (!props.isReal || !props.token) return;
  saving.value = item.segment_id; errorText.value = ''; noticeText.value = '';
  try {
    await apiJson('/learning-cards', {token: props.token, method: 'POST', body: {
      videoId: item.video_id, sourceVersion: Number(item.source_version), segmentId: Number(item.segment_id),
      source_kind: 'INTERVIEW_GAP', question: props.questionText || '面试缺口复习',
      note: '面试缺口：' + (gapText.value || '待补充') + '\n课程摘录：' + item.snippet,
      interview_media_id: props.mediaId, interview_question_id: props.questionId || null,
      interview_gap_text: gapText.value || null,
    }});
    noticeText.value = '已保存为私有面试缺口复习卡。'; emit('card-created', item);
  } catch (err) { errorText.value = String(err?.message || err); }
  finally { saving.value = ''; }
}
function openCourse(item) {
  emit('open-course', {
    ...item,
    interviewContext: {
      mediaId: props.mediaId,
      questionId: props.questionId || '',
      gapText: gapText.value,
    },
  });
}
watch(() => [props.mediaId, props.questionId], () => { loaded.value = false; items.value = []; expanded.value = false; errorText.value = ''; noticeText.value = ''; });
</script>

<template>
  <section class="gap-course-links" :data-gap-links="questionId" aria-label="面试缺口课程定位">
    <div class="pf-inline-actions">
      <button type="button" class="btn btn-sm" :aria-expanded="expanded" :disabled="loading" @click="loadLinks(expanded)"><Icon name="compass" :size="14" />{{ expanded ? '刷新补课片段' : '定位补课片段' }}</button>
      <button v-if="expanded" type="button" class="btn btn-ghost btn-sm" :disabled="loading" @click="expanded = false">收起</button>
      <span v-if="demoMode" class="pf-badge pf-badge--neutral">体验模式</span>
    </div>
    <p v-if="errorText" class="message alert-error" role="alert">{{ errorText }}</p><p v-if="noticeText" class="message" role="status">{{ noticeText }}</p>
    <p v-if="loading" class="muted" role="status">正在匹配已发布课程…</p><p v-else-if="expanded && !items.length" class="muted">当前没有找到符合条件的公开课片段。</p>
    <div v-if="expanded && items.length" class="gap-course-links__list">
      <article v-for="item in items" :key="item.video_id + '-' + item.segment_id" class="gap-course-links__item">
        <header><strong>{{ item.video_title }}</strong><small>{{ formatStamp(item.start_ms) }}–{{ formatStamp(item.end_ms) }} · v{{ item.source_version }}</small></header>
        <p>{{ item.snippet }}</p><div class="gap-course-links__terms"><span v-for="term in item.matched_terms || []" :key="term" class="pf-badge pf-badge--accent">{{ term }}</span></div>
        <div class="pf-inline-actions"><button type="button" class="btn btn-sm btn-primary" :disabled="Boolean(saving) || (demoMode && !allowDemoSave)" :data-save-gap-card="item.segment_id" @click="saveCard(item)">{{ saving === item.segment_id ? '保存中…' : '+ 存为复习卡' }}</button><button type="button" class="btn btn-sm" :data-open-gap-course="item.video_id" @click="openCourse(item)">去精读该课</button></div>
      </article>
    </div>
  </section>
</template>

<style scoped>
.gap-course-links { display: grid; gap: var(--sp-3); margin-top: var(--sp-3); padding: var(--sp-3); border: 1px solid var(--border-1); border-radius: var(--radius-8); background: var(--surface-1); }
.gap-course-links__list { display: grid; gap: var(--sp-3); }
.gap-course-links__item { display: grid; gap: var(--sp-2); padding: var(--sp-3); border: 1px solid var(--border-1); border-radius: var(--radius-8); background: var(--surface-2); }
.gap-course-links__item header { display: grid; gap: var(--sp-1); }
.gap-course-links__item header small { color: var(--text-muted); font-size: var(--fs-12); }
.gap-course-links__item p { margin: 0; color: var(--text-body); line-height: var(--lh-body); }
.gap-course-links__terms { display: flex; gap: var(--sp-1); flex-wrap: wrap; }
</style>
