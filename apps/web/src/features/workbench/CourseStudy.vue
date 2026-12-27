<script setup>
import {computed, nextTick, ref, watch} from 'vue';
import VideoQa from '../../VideoQa.vue';
import LearningCards from '../../LearningCards.vue';
import CourseNotesPanel from './CourseNotesPanel.vue';
import {formatStamp} from '../../lib/format.js';

const props = defineProps({
  source: { type: Object, required: true },
  token: { type: String, default: '' },
});
const emit = defineEmits(['seek', 'retry', 'open-interview', 'open-course']);

const query = ref('');
const cardsPanel = ref(null);
const search = ref(null);
const visible = ref(30);
const matches = computed(() => {
  const needle = query.value.trim().toLocaleLowerCase();
  return props.source.segments.filter(item => !needle || item.text.toLocaleLowerCase().includes(needle));
});
watch(query, () => { visible.value = 30; });
function findText(question) {
  query.value = question;
  nextTick(() => search.value?.select());
}
</script>

<template>
  <section class="pf-study" data-workbench-panel="report">
    <header class="pf-report-banner">
      <div>
        <h3>课程原文 <small>视频 v{{ source.source_version }}</small></h3>
        <p class="muted">搜索讲解，点击时间回看。观众评论与弹幕单独展示。</p>
      </div>
    </header>
    <p v-if="source.loading" role="status">正在载入课程讲解…</p>
    <p v-else-if="source.loadError" class="message alert-error" role="alert">
      {{ source.loadError }} <button class="btn btn-sm" @click="$emit('retry')">重试</button>
    </p>
    <template v-else>
      <template v-if="source.isReal && token">
        <VideoQa :video="source.rawRef" :token="token" @seek="$emit('seek', $event)" @search="findText" />
        <CourseNotesPanel :video="source.rawRef" :token="token" @seek="$emit('seek', $event)"
          @card-created="cardsPanel?.refresh()" />
        <LearningCards ref="cardsPanel" :video="source.rawRef" :token="token" :segments="source.segments"
          @seek="$emit('seek', $event)" @open-interview="emit('open-interview', $event)" @open-course="emit('open-course', $event)" />
      </template>
      <section v-else class="panel pf-demo-notes" data-demo-course-notes>
        <h4>合成课程分章笔记预览（可点击时间码回跳）</h4>
        <p class="muted">体验模式展示分章要点与时间戳引用；登录后可调用真实证据问答、分章重算并沉淀私有学习卡。</p>
        <ul v-if="source.chapters?.length" class="pf-plain-list">
          <li v-for="ch in source.chapters.slice(0, 4)" :key="ch.id">
            <button type="button" class="quote-btn compact" @click="$emit('seek', ch.start_ms)">
              {{ formatStamp(ch.start_ms) }} · {{ ch.title }}
            </button>
            <span class="muted"> — {{ ch.summary }}</span>
          </li>
        </ul>
      </section>
      <label class="field">
        搜索讲解 · {{ matches.length }} 段
        <input ref="search" v-model="query" type="search" placeholder="输入原文关键词" />
      </label>
      <div class="pf-study-list">
        <button v-for="item in matches.slice(0, visible)" :key="item.segment_id"
          type="button" class="pf-study-row" @click="$emit('seek', item.start_ms)">
          <time class="pf-tabular">{{ formatStamp(item.start_ms) }}</time>
          <span>{{ item.text }}</span>
        </button>
        <p v-if="!matches.length" class="muted">{{ query ? '没有匹配原文，试试缩短关键词。' : '本版本暂无讲解原文。' }}</p>
        <button v-if="visible < matches.length" type="button" class="btn btn-sm" @click="visible += 30">显示更多片段</button>
      </div>
    </template>
  </section>
</template>
