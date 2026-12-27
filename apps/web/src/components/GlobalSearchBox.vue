<script setup>
import {nextTick, onBeforeUnmount, onMounted, ref, watch} from 'vue';
import Icon from '../Icon.vue';
import {apiJson} from '../features/shared/apiClient.js';
import {formatDuration, formatStamp} from '../lib/format.js';

const props = defineProps({
  modelValue: { type: String, default: '' },
  token: { type: String, default: '' },
  demoMode: { type: Boolean, default: false },
});

const emit = defineEmits(['update:modelValue', 'submit', 'open-video', 'open-segment', 'open-interview']);

const rootRef = ref(null);
const inputRef = ref(null);
const mobileOpen = ref(false);
const open = ref(false);
const loading = ref(false);
const results = ref(null);
const errorText = ref('');
let debounceTimer = null;
let reqSeq = 0;

function onInput(event) {
  const val = event.target.value;
  emit('update:modelValue', val);
  scheduleSearch(val);
}

function scheduleSearch(raw) {
  if (debounceTimer) clearTimeout(debounceTimer);
  const q = String(raw || '').trim();
  if (!q) {
    results.value = null;
    errorText.value = '';
    open.value = false;
    return;
  }
  open.value = true;
  debounceTimer = setTimeout(() => {
    void executeSearch(q);
  }, 240);
}

async function executeSearch(q) {
  const seq = ++reqSeq;
  loading.value = true;
  errorText.value = '';
  try {
    if (props.demoMode) {
      const { createDemoState } = await import('../features/demo/demoData.js');
      const demo = createDemoState();
      const lower = q.toLowerCase();
      const videos = demo.videos
        .filter(v => v.title.toLowerCase().includes(lower) || String(v.channel_name || '').toLowerCase().includes(lower))
        .slice(0, 5)
        .map(v => ({
          video_id: v.video_id,
          title: v.title,
          author_name: v.author_name,
          duration_ms: v.duration_ms,
          source_version: v.source_version,
        }));
      const segments = [];
      for (const v of demo.videos) {
        for (const ch of v.chapters || []) {
          const text = `${ch.title} ${ch.summary || ''}`;
          if (text.toLowerCase().includes(lower)) {
            segments.push({
              segment_id: ch.id,
              video_id: v.video_id,
              video_title: v.title,
              source_version: v.source_version,
              start_ms: ch.start_ms,
              end_ms: ch.end_ms,
              snippet: `${ch.title}：${ch.summary || ''}`,
            });
          }
        }
      }
      if (seq !== reqSeq) return;
      results.value = {
        query: q,
        engine: 'DEMO_LOCAL',
        videos,
        segments: segments.slice(0, 5),
        interviews: [],
        total_hits: videos.length + Math.min(5, segments.length),
      };
      return;
    }
    const data = await apiJson(`/search?q=${encodeURIComponent(q)}&limit=6`, { token: props.token });
    if (seq !== reqSeq) return;
    results.value = data;
  } catch (err) {
    if (seq !== reqSeq) return;
    errorText.value = String(err?.message || err);
  } finally {
    if (seq === reqSeq) loading.value = false;
  }
}

function submit() {
  open.value = false;
  mobileOpen.value = false;
  emit('submit', String(props.modelValue || '').trim());
}

function pickVideo(v) {
  open.value = false;
  mobileOpen.value = false;
  emit('open-video', v);
}

function pickSegment(seg) {
  open.value = false;
  mobileOpen.value = false;
  emit('open-segment', seg);
}

function pickInterview(item) {
  open.value = false;
  mobileOpen.value = false;
  emit('open-interview', item);
}

function toggleMobileSearch() {
  mobileOpen.value = !mobileOpen.value;
  if (mobileOpen.value) {
    void nextTick(() => inputRef.value?.focus());
  } else {
    open.value = false;
  }
}

function onDocClick(e) {
  if (!rootRef.value?.contains?.(e.target)) {
    open.value = false;
  }
}

function onDocKeydown(e) {
  if (e.key === 'Escape') {
    open.value = false;
    mobileOpen.value = false;
  }
}

watch(() => props.demoMode, () => {
  results.value = null;
  open.value = false;
});

onMounted(() => {
  document.addEventListener('click', onDocClick);
  document.addEventListener('keydown', onDocKeydown);
});
onBeforeUnmount(() => {
  if (debounceTimer) clearTimeout(debounceTimer);
  document.removeEventListener('click', onDocClick);
  document.removeEventListener('keydown', onDocKeydown);
});
</script>

<template>
  <div ref="rootRef" class="pf-ui-search-root" :class="{ 'is-mobile-open': mobileOpen }" data-global-search>
    <button
      type="button"
      class="btn btn-ghost btn-sm pf-ui-mobile-search-btn"
      aria-label="展开全站搜索"
      title="全站搜索"
      @click="toggleMobileSearch"
    >
      <Icon :name="mobileOpen ? 'x' : 'search'" :size="17" />
    </button>

    <form class="pf-ui-search-bar" role="search" @submit.prevent="submit">
      <input
        ref="inputRef"
        :value="modelValue"
        type="search"
        placeholder="搜课程、原文时间戳片段、面试场次…"
        aria-label="全局搜索"
        data-global-search-input
        @input="onInput"
        @focus="modelValue?.trim() && (open = true)"
      />
      <button type="submit" class="pf-ui-search-bar__btn" aria-label="搜索">
        <Icon name="search" :size="16" />
      </button>
    </form>

    <div v-if="open && (loading || results || errorText)" class="pf-ui-search-dropdown" role="listbox" data-global-search-dropdown>
      <div class="pf-ui-search-dropdown__head">
        <span>全站双语检索</span>
        <span v-if="results?.engine" class="pf-badge pf-badge--muted">
          {{ results.engine === 'MYSQL_NGRAM_FULLTEXT' ? 'ngram 全文索引' : results.engine === 'DEMO_LOCAL' ? '体验检索' : '精确匹配' }}
        </span>
      </div>

      <p v-if="loading" class="pf-ui-search-dropdown__state muted">正在检索课程、讲解原文与面试场次…</p>
      <p v-else-if="errorText" class="pf-ui-search-dropdown__state is-err">{{ errorText }}</p>
      <template v-else-if="results">
        <p v-if="!results.total_hits" class="pf-ui-search-dropdown__state muted">
          未命中「{{ results.query }}」，按回车在广场尝试筛选或换个关键词。
        </p>

        <div v-if="results.videos?.length" class="pf-ui-search-group">
          <small class="pf-ui-search-group__title">公开课程 ({{ results.videos.length }})</small>
          <button
            v-for="v in results.videos"
            :key="v.video_id"
            type="button"
            class="pf-ui-search-item"
            @click="pickVideo(v)"
          >
            <Icon name="video" :size="14" />
            <span class="pf-ui-search-item__main">
              <strong>{{ v.title }}</strong>
              <small>{{ v.author_name || '学习社区' }} · {{ formatDuration(v.duration_ms || 0) }}</small>
            </span>
          </button>
        </div>

        <div v-if="results.segments?.length" class="pf-ui-search-group">
          <small class="pf-ui-search-group__title">原文时间戳命中 ({{ results.segments.length }})</small>
          <button
            v-for="seg in results.segments"
            :key="seg.segment_id"
            type="button"
            class="pf-ui-search-item"
            @click="pickSegment(seg)"
          >
            <span class="pf-time-pill pf-tabular">{{ formatStamp(seg.start_ms || 0) }}</span>
            <span class="pf-ui-search-item__main">
              <strong>{{ seg.video_title }}</strong>
              <small class="pf-ui-search-item__snip">{{ seg.snippet }}</small>
            </span>
          </button>
        </div>

        <div v-if="results.interviews?.length" class="pf-ui-search-group">
          <small class="pf-ui-search-group__title">我的私有面试场次 ({{ results.interviews.length }})</small>
          <button
            v-for="item in results.interviews"
            :key="item.media_id"
            type="button"
            class="pf-ui-search-item"
            @click="pickInterview(item)"
          >
            <Icon name="mic" :size="14" />
            <span class="pf-ui-search-item__main">
              <strong>{{ item.filename }}</strong>
              <small v-if="item.matched_snippet" class="pf-ui-search-item__snip">{{ item.matched_snippet }}</small>
              <small v-else>{{ item.kind }} · {{ formatDuration(item.duration_ms || 0) }}</small>
            </span>
          </button>
        </div>
      </template>
    </div>
  </div>
</template>

<style scoped>
.pf-ui-search-root {
  position: relative;
  width: 100%;
  min-width: 0;
}
.pf-ui-mobile-search-btn {
  display: none;
}
.pf-ui-search-dropdown {
  position: absolute;
  top: calc(100% + 8px);
  left: 0;
  right: 0;
  z-index: 70;
  max-height: 440px;
  overflow-y: auto;
  padding: 10px;
  border-radius: var(--radius-12);
  border: 1px solid var(--border-1);
  background: var(--surface-elevated);
  box-shadow: var(--shadow-overlay);
  display: flex;
  flex-direction: column;
  gap: 8px;
}
.pf-ui-search-dropdown__head {
  display: flex;
  align-items: center;
  justify-content: space-between;
  font-size: 12px;
  font-weight: 650;
  color: var(--text-muted);
  padding: 2px 6px 6px;
  border-bottom: 1px solid var(--border-1);
}
.pf-ui-search-dropdown__state {
  margin: 4px 6px;
  font-size: 12.5px;
}
.pf-ui-search-dropdown__state.is-err {
  color: var(--danger-600);
}
.pf-ui-search-group {
  display: flex;
  flex-direction: column;
  gap: 2px;
}
.pf-ui-search-group__title {
  padding: 2px 6px;
  font-size: 11px;
  font-weight: 700;
  color: var(--text-faint);
}
.pf-ui-search-item {
  display: flex;
  align-items: flex-start;
  gap: 8px;
  width: 100%;
  padding: 7px 8px;
  border: 0;
  border-radius: var(--radius-8);
  background: transparent;
  color: var(--text-body);
  text-align: left;
  cursor: pointer;
}
.pf-ui-search-item:hover {
  background: var(--surface-2);
  color: var(--accent-sky-fg);
}
.pf-ui-search-item__main {
  display: flex;
  flex-direction: column;
  gap: 2px;
  min-width: 0;
  flex: 1;
}
.pf-ui-search-item__main strong {
  font-size: 13px;
  color: var(--text-strong);
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}
.pf-ui-search-item__main small {
  font-size: 11.5px;
  color: var(--text-muted);
}
.pf-ui-search-item__snip {
  display: -webkit-box;
  -webkit-line-clamp: 2;
  -webkit-box-orient: vertical;
  overflow: hidden;
  white-space: normal;
}
@media (max-width: 640px) {
  .pf-ui-mobile-search-btn {
    display: inline-flex;
    padding: 0 6px;
    min-width: 30px;
    height: 32px;
  }
  .pf-ui-search-root:not(.is-mobile-open) .pf-ui-search-bar {
    display: none;
  }
  .pf-ui-search-root.is-mobile-open .pf-ui-search-bar {
    display: flex;
    position: fixed;
    top: 56px;
    left: 10px;
    right: 10px;
    width: auto;
    z-index: 95;
    box-shadow: var(--shadow-overlay);
    background: var(--surface-elevated);
  }
  .pf-ui-search-root.is-mobile-open .pf-ui-search-dropdown {
    position: fixed;
    top: 102px;
    left: 10px;
    right: 10px;
    z-index: 96;
  }
}
</style>
