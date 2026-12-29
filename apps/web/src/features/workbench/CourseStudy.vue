<script setup>
import {computed, nextTick, ref, watch} from 'vue';
import VideoQa from '../../VideoQa.vue';
import LearningCards from '../../LearningCards.vue';
import CourseNotesPanel from './CourseNotesPanel.vue';
import {formatStamp} from '../../lib/format.js';
import {apiJson} from '../shared/apiClient.js';

const props = defineProps({
  source: { type: Object, required: true },
  positionMs: { type: Number, default: 0 },
  token: { type: String, default: '' },
});
const emit = defineEmits(['seek', 'retry', 'open-interview', 'open-course']);

const query = ref('');
const cardsPanel = ref(null);
const search = ref(null);
const visible = ref(30);
const qaAnchorRef = ref(null);
const notesAnchorRef = ref(null);
const cardsAnchorRef = ref(null);
const scriptAnchorRef = ref(null);
const studyView = ref('transcript');
const audioOnly = computed(() => props.source.mediaKind === 'MP3');
const contextLoading = ref(false);
const contextError = ref('');
const contextItems = ref([]);
const contextCoverage = ref({ asr: true, keyframe: false, ocr: false });

const matches = computed(() => {
  const needle = query.value.trim().toLocaleLowerCase();
  return (props.source.segments || []).filter(item => !needle || String(item.text || '').toLocaleLowerCase().includes(needle));
});
const contextFrames = computed(() => {
  const frames = Array.isArray(props.source.keyframes) && props.source.keyframes.length
    ? props.source.keyframes : (props.source.chapters || []);
  return frames.map((frame, index) => ({
    id: frame.unit_key || frame.id || `frame-${index + 1}`,
    start_ms: Number(frame.start_ms ?? frame.startMs ?? 0),
    title: frame.label || frame.title || `关键帧 ${index + 1}`,
    text: frame.text || frame.summary || '',
    thumbnail_url: frame.thumbnail_url || frame.thumbnailUrl || '',
  }));
});
const fusionRows = computed(() => {
  if (contextItems.value.length) return contextItems.value;
  return (props.source.segments || []).slice(0, 40).map((segment, index) => {
    const start = Number(segment.start_ms) || 0;
    const frame = contextFrames.value.reduce((nearest, item) => {
      if (!nearest) return item;
      return Math.abs(item.start_ms - start) < Math.abs(nearest.start_ms - start) ? item : nearest;
    }, null);
    return { id: segment.segment_id || `fusion-${index + 1}`, start_ms: start, text: segment.text || '', speaker: segment.role || '讲解', frame };
  });
});

watch(query, () => { visible.value = 30; });

async function loadContext(signal) {
  contextLoading.value = false;
  contextError.value = '';
  contextItems.value = [];
  contextCoverage.value = { asr: Boolean(props.source.segments?.length), keyframe: Boolean(contextFrames.value.length), ocr: false };
  if (audioOnly.value || !props.source.isReal || !props.token || !props.source.id) return;
  contextLoading.value = true;
  try {
    const result = await apiJson(`/videos/${encodeURIComponent(props.source.id)}/context`, { token: props.token, signal });
    if (signal.aborted) return;
    const rows = Array.isArray(result?.items) ? result.items : Array.isArray(result?.timeline) ? result.timeline : [];
    contextItems.value = rows.map((row, index) => ({
      id: row.id || row.segment_id || `context-${index + 1}`,
      start_ms: Number(row.start_ms ?? row.startMs ?? 0),
      text: row.text || row.transcript || row.asr_text || '',
      speaker: row.role || row.speaker || '讲解',
      frame: row.keyframe || row.visual || row.frame || null,
    }));
    contextCoverage.value = {
      asr: result?.coverage?.asr !== false && contextItems.value.some(row => row.text),
      keyframe: result?.coverage?.keyframe === true || contextItems.value.some(row => row.frame),
      ocr: result?.coverage?.ocr === true || contextItems.value.some(row => row.frame?.ocr_text || row.ocr_text),
    };
  } catch (error) {
    if (!signal.aborted) contextError.value = String(error?.message || error);
  } finally {
    if (!signal.aborted) contextLoading.value = false;
  }
}
watch(() => [props.source.id, props.source.source_version, props.source.isReal, props.token], (_, __, cleanup) => {
  studyView.value = 'transcript';
  const controller = new AbortController();
  cleanup(() => controller.abort());
  void loadContext(controller.signal);
}, { immediate: true });

function findText(question) {
  query.value = question;
  nextTick(() => search.value?.select());
}
function jumpToSection(element) {
  // Template expressions have already unwrapped the element ref.
  element?.scrollIntoView?.({ block: 'start' });
}
</script>

<template>
  <section class="pf-study" data-workbench-panel="report">
    <header class="pf-report-banner">
      <div>
        <h3>课程原文 <small>{{ audioOnly ? '音频' : '视频' }} v{{ source.source_version }}</small></h3>
        <p class="muted">搜索讲解，点击时间回看。观众评论与弹幕单独展示。</p>
      </div>
    </header>
    <p v-if="source.loading" role="status">正在载入课程讲解…</p>
    <p v-else-if="source.loadError" class="message alert-error" role="alert">
      {{ source.loadError }} <button class="btn btn-sm" @click="$emit('retry')">重试</button>
    </p>
    <template v-else>
      <div v-if="!audioOnly" class="pf-view-switch pf-inline-actions" role="tablist" aria-label="课程内容视图" data-course-study-subtabs>
        <button type="button" class="pf-view-switch__btn" :class="{ 'is-active': studyView === 'transcript' }" :aria-selected="studyView === 'transcript'" role="tab" @click="studyView = 'transcript'">精读原文</button>
        <button type="button" class="pf-view-switch__btn" :class="{ 'is-active': studyView === 'fusion' }" :aria-selected="studyView === 'fusion'" role="tab" data-study-fusion-tab @click="studyView = 'fusion'">音画融合时序卡</button>
        <span class="pf-badge pf-badge--neutral" data-multimodal-coverage>ASR · 关键帧 · OCR</span>
      </div>
      <section v-if="!audioOnly && studyView === 'fusion'" class="pf-subcard pf-fusion-timeline" data-audio-visual-fusion>
        <header class="pf-subcard__head">
          <div><h4>音画融合时序卡</h4><p class="muted">语音原文、关键帧与 OCR 线索按时间对齐，点击任意卡片跳播。</p></div>
          <span v-if="contextLoading" class="muted" role="status">正在加载音画上下文…</span>
        </header>
        <p v-if="contextError" class="muted">真实上下文暂不可用，已展示本地确定性对齐。</p>
        <div v-if="fusionRows.length" class="pf-fusion-timeline__list">
          <button v-for="row in fusionRows" :key="row.id" type="button" class="pf-fusion-timeline__row" @click="$emit('seek', row.start_ms)">
            <time class="pf-time-pill pf-tabular">{{ formatStamp(row.start_ms) }}</time>
            <span class="pf-fusion-timeline__speech"><strong>{{ row.speaker }}</strong>{{ row.text || '该时间点暂无转写' }}</span>
            <span class="pf-fusion-timeline__frame">
              <img v-if="row.frame?.thumbnail_url || row.frame?.thumbnailUrl" :src="row.frame.thumbnail_url || row.frame.thumbnailUrl" :alt="row.frame.title || row.frame.label || '关键帧'" loading="lazy" />
              <span v-else>{{ row.frame?.title || row.frame?.label || '关键帧待补' }}</span>
            </span>
          </button>
        </div>
        <p v-else class="muted">暂无可对齐的音画片段。</p>
      </section>
      <div v-else>
        <nav class="pf-ui-study-anchors" aria-label="课程精读分区跳转" data-course-study-anchors>
          <button v-if="source.isReal && token" type="button" class="pf-ui-study-anchor-pill" @click="jumpToSection(qaAnchorRef)">证据问答</button>
          <button type="button" class="pf-ui-study-anchor-pill" @click="jumpToSection(notesAnchorRef)">分章笔记</button>
          <button v-if="source.isReal && token" type="button" class="pf-ui-study-anchor-pill" @click="jumpToSection(cardsAnchorRef)">学习卡</button>
          <button type="button" class="pf-ui-study-anchor-pill" @click="jumpToSection(scriptAnchorRef)">讲解原文 ({{ matches.length }})</button>
        </nav>
        <template v-if="source.isReal && token">
          <div ref="qaAnchorRef"><VideoQa :key="source.id + '-' + source.source_version" :video="source.rawRef" :position-ms="positionMs" :token="token" @seek="$emit('seek', $event)" @search="findText" /></div>
          <div ref="notesAnchorRef"><CourseNotesPanel :video="source.rawRef" :token="token" @seek="$emit('seek', $event)" @card-created="cardsPanel?.refresh()" /></div>
          <div ref="cardsAnchorRef"><LearningCards ref="cardsPanel" :video="source.rawRef" :token="token" :segments="source.segments" @seek="$emit('seek', $event)" @open-interview="emit('open-interview', $event)" @open-course="emit('open-course', $event)" /></div>
        </template>
        <section v-else ref="notesAnchorRef" class="panel pf-demo-notes" data-demo-course-notes>
          <h4>合成课程分章笔记预览（可点击时间码回跳）</h4>
          <p class="muted">体验模式展示分章要点与时间戳引用；登录后可调用真实证据问答、分章重算并沉淀私有学习卡。</p>
          <ul v-if="source.chapters?.length" class="pf-plain-list">
            <li v-for="ch in source.chapters.slice(0, 4)" :key="ch.id">
              <button type="button" class="quote-btn compact" @click="$emit('seek', ch.start_ms)">{{ formatStamp(ch.start_ms) }} · {{ ch.title }}</button>
              <span class="muted"> — {{ ch.summary }}</span>
            </li>
          </ul>
        </section>
        <label ref="scriptAnchorRef" class="field">
          搜索讲解 · {{ matches.length }} 段
          <input ref="search" v-model="query" type="search" placeholder="输入原文关键词" />
        </label>
        <div class="pf-study-list">
          <button v-for="item in matches.slice(0, visible)" :key="item.segment_id" type="button" class="pf-study-row" @click="$emit('seek', item.start_ms)">
            <time class="pf-tabular">{{ formatStamp(item.start_ms) }}</time><span>{{ item.text }}</span>
          </button>
          <p v-if="!matches.length" class="muted">{{ query ? '没有匹配原文，试试缩短关键词。' : '本版本暂无讲解原文。' }}</p>
          <button v-if="visible < matches.length" type="button" class="btn btn-sm" @click="visible += 30">显示更多片段</button>
        </div>
      </div>
    </template>
  </section>
</template>
