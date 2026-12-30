<script setup>
import {computed, nextTick, onBeforeUnmount, onMounted, ref, watch} from 'vue';
import Icon from '../Icon.vue';
import {apiJson} from '../features/shared/apiClient.js';
import {formatDuration, formatStamp} from '../lib/format.js';

const SEARCH_HISTORY_KEY = 'pf-search-history';

const props = defineProps({
  modelValue: { type: String, default: '' },
  token: { type: String, default: '' },
  demoMode: { type: Boolean, default: false },
});

const emit = defineEmits(['update:modelValue', 'submit', 'open-video', 'open-segment', 'open-interview']);

const rootRef = ref(null);
const inputRef = ref(null);
const localQuery = ref(props.modelValue || '');
const mobileOpen = ref(false);
const open = ref(false);
const loading = ref(false);
const results = ref(null);
const suggestions = ref([]);
const trendingQueries = ref([]);
const searchHistory = ref(readLocalHistory());
const activeIndex = ref(-1);
const errorText = ref('');
let debounceTimer = null;
let searchSeq = 0;

function readLocalHistory() {
  try {
    const raw = localStorage.getItem(SEARCH_HISTORY_KEY);
    const arr = raw ? JSON.parse(raw) : [];
    return Array.isArray(arr) ? arr.filter(x => typeof x === 'string' && x.trim()).slice(0, 8) : [];
  } catch {
    return [];
  }
}

function saveLocalHistory(term) {
  const clean = String(term || '').trim();
  if (!clean) return;
  const next = [clean, ...searchHistory.value.filter(item => item !== clean)].slice(0, 8);
  searchHistory.value = next;
  try {
    localStorage.setItem(SEARCH_HISTORY_KEY, JSON.stringify(next));
  } catch {
    // ignore storage quota errors
  }
}

function removeHistoryItem(term) {
  const next = searchHistory.value.filter(item => item !== term);
  searchHistory.value = next;
  try {
    localStorage.setItem(SEARCH_HISTORY_KEY, JSON.stringify(next));
  } catch {
    // ignore
  }
}

function clearHistory() {
  searchHistory.value = [];
  try {
    localStorage.removeItem(SEARCH_HISTORY_KEY);
  } catch {
    // ignore
  }
}

async function loadTrending() {
  if (props.demoMode) {
    const { DEMO_HOT_SEARCHES } = await import('../features/demo/demoManifest.js');
    trendingQueries.value = Array.isArray(DEMO_HOT_SEARCHES) ? DEMO_HOT_SEARCHES : [];
    return;
  }
  try {
    const res = await apiJson('/search/trending?limit=8', { token: props.token });
    trendingQueries.value = Array.isArray(res?.items) ? res.items : [];
  } catch {
    trendingQueries.value = [];
  }
}

/** 扁平化当前面板全部可键盘导航条目（建议词 / 课程 / 原文时间码 / 面试场次） */
const flatNavItems = computed(() => {
  const q = String(localQuery.value || '').trim();
  const list = [];
  if (!q) {
    for (const h of searchHistory.value) list.push({ kind: 'query', value: h });
    for (const t of trendingQueries.value.slice(0, 8)) list.push({ kind: 'query', value: t.query });
    return list;
  }
  for (const s of suggestions.value) list.push({ kind: 'query', value: s.text || s });
  for (const v of results.value?.videos || []) list.push({ kind: 'video', value: v });
  for (const seg of results.value?.segments || []) list.push({ kind: 'segment', value: seg });
  for (const iv of results.value?.interviews || []) list.push({ kind: 'interview', value: iv });
  return list;
});

function optionIdForIndex(index) {
  return `pf-search-option-${index}`;
}

const activeOptionId = computed(() => {
  return activeIndex.value >= 0 && activeIndex.value < flatNavItems.value.length
    ? optionIdForIndex(activeIndex.value)
    : undefined;
});

function onFocus() {
  open.value = true;
  activeIndex.value = -1;
  if (!trendingQueries.value.length) void loadTrending();
}

function onInput(event) {
  const val = event.target.value;
  localQuery.value = val;
  emit('update:modelValue', val);
  activeIndex.value = -1;
  scheduleSearch(val);
}

function scheduleSearch(raw) {
  if (debounceTimer) clearTimeout(debounceTimer);
  const q = String(raw || '').trim();
  if (!q) {
    ++searchSeq;
    loading.value = false;
    results.value = null;
    suggestions.value = [];
    errorText.value = '';
    open.value = true;
    return;
  }
  open.value = true;
  debounceTimer = setTimeout(() => {
    void executeSearch(q);
  }, 200);
}

async function executeSearch(q) {
  const seq = ++searchSeq;
  loading.value = true;
  errorText.value = '';
  try {
    if (props.demoMode) {
      const { getSharedDemoState, DEMO_HOT_SEARCHES } = await import('../features/demo/demoData.js');
      const demo = getSharedDemoState();
      const lower = q.toLowerCase();
      const longList = Array.isArray(demo.longVideos) ? demo.longVideos : [];
      const replaced = new Set(longList.map(v => v.legacy_demo_id).filter(Boolean));
      const allVideos = [
        ...longList,
        ...(demo.videos || []).filter(v => !replaced.has(v.video_id) && v.video_id !== 'demo-video-blender-sintel'),
      ];
      const matchedSuggest = [];
      for (const hot of DEMO_HOT_SEARCHES || []) {
        if (hot.query.toLowerCase().includes(lower)) matchedSuggest.push({ text: hot.query, kind: 'HOT' });
      }
      for (const v of allVideos) {
        if (v.title.toLowerCase().includes(lower) && matchedSuggest.length < 5) {
          matchedSuggest.push({ text: v.title, kind: 'VIDEO' });
        }
      }
      const videos = allVideos
        .filter(v => v.title.toLowerCase().includes(lower)
          || String(v.original_title || '').toLowerCase().includes(lower)
          || String(v.channel_name || '').toLowerCase().includes(lower)
          || String(v.author_name || '').toLowerCase().includes(lower)
          || (Array.isArray(v.tags) && v.tags.some(t => String(t).toLowerCase().includes(lower))))
        .slice(0, 6)
        .map(v => ({
          video_id: v.video_id,
          title: v.title,
          author_name: v.author_name,
          duration_ms: v.duration_ms,
          source_version: v.source_version,
          media_kind: v.media_kind,
        }));
      const segments = [];
      for (const v of allVideos) {
        for (const ch of v.chapters || []) {
          const text = `${ch.title} ${ch.summary || ''}`;
          if (text.toLowerCase().includes(lower)) {
            segments.push({
              segment_id: `${v.video_id}-${ch.id}`,
              video_id: v.video_id,
              video_title: v.title,
              source_version: v.source_version,
              duration_ms: v.duration_ms,
              media_kind: v.media_kind,
              start_ms: ch.start_ms,
              end_ms: ch.end_ms,
              snippet: `${ch.title}：${ch.summary || ''}`,
            });
          }
          if (segments.length >= 6) break;
        }
        if (segments.length >= 6) break;
        for (const seg of (v.segments || []).slice(0, 120)) {
          if (String(seg.text || '').toLowerCase().includes(lower)) {
            segments.push({
              segment_id: `${v.video_id}-${seg.segment_id || seg.start_ms}`,
              video_id: v.video_id,
              video_title: v.title,
              source_version: v.source_version,
              duration_ms: v.duration_ms,
              media_kind: v.media_kind,
              start_ms: seg.start_ms,
              end_ms: seg.end_ms,
              snippet: String(seg.text || '').slice(0, 110),
            });
            break;
          }
        }
      }
      const interviews = [];
      const iv = demo.interview;
      if (iv) {
        const matchedQ = (iv.questions || []).find(item => `${item.title} ${item.quote_text || ''}`.toLowerCase().includes(lower));
        if (String(iv.filename || '').toLowerCase().includes(lower) || matchedQ || /面试|复盘|缓存|脑裂|outbox/i.test(lower)) {
          interviews.push({
            media_id: iv.media_id,
            filename: iv.filename,
            kind: iv.kind || 'MP3',
            duration_ms: iv.duration_ms,
            matched_snippet: matchedQ ? `${matchedQ.title}：${String(matchedQ.quote_text || '').slice(0, 72)}` : '高并发缓存与分布式存储 5 题双轨面试复盘',
          });
        }
      }
      if (seq !== searchSeq) return;
      suggestions.value = matchedSuggest.slice(0, 4);
      results.value = {
        query: q,
        engine: 'DEMO_LOCAL',
        videos,
        segments: segments.slice(0, 6),
        interviews,
        total_hits: videos.length + Math.min(6, segments.length) + interviews.length,
      };
      return;
    }
    const [searchData, suggestData] = await Promise.all([
      apiJson(`/search?q=${encodeURIComponent(q)}&limit=6`, { token: props.token }),
      apiJson(`/search/suggest?q=${encodeURIComponent(q)}&limit=5`, { token: props.token }).catch(() => null),
    ]);
    if (seq !== searchSeq) return;
    suggestions.value = Array.isArray(suggestData?.items) ? suggestData.items : [];
    results.value = searchData;
  } catch (err) {
    if (seq !== searchSeq) return;
    errorText.value = String(err?.message || err);
  } finally {
    if (seq === searchSeq) loading.value = false;
  }
}

function pickQuery(term) {
  const clean = String(term || '').trim();
  if (!clean) return;
  saveLocalHistory(clean);
  localQuery.value = clean;
  emit('update:modelValue', clean);
  open.value = false;
  mobileOpen.value = false;
  emit('submit', clean);
}

function submit() {
  if (activeIndex.value >= 0 && activeIndex.value < flatNavItems.value.length) {
    const chosen = flatNavItems.value[activeIndex.value];
    if (chosen.kind === 'query') return pickQuery(chosen.value);
    if (chosen.kind === 'video') return pickVideo(chosen.value);
    if (chosen.kind === 'segment') return pickSegment(chosen.value);
    if (chosen.kind === 'interview') return pickInterview(chosen.value);
  }
  const clean = String(localQuery.value || '').trim();
  if (clean) saveLocalHistory(clean);
  open.value = false;
  mobileOpen.value = false;
  emit('submit', clean);
}

function onInputKeydown(e) {
  if (!open.value) return;
  const total = flatNavItems.value.length;
  if (!total) return;
  if (e.key === 'ArrowDown') {
    e.preventDefault();
    activeIndex.value = (activeIndex.value + 1) % total;
  } else if (e.key === 'ArrowUp') {
    e.preventDefault();
    activeIndex.value = (activeIndex.value - 1 + total) % total;
  } else if (e.key === 'Escape') {
    open.value = false;
    activeIndex.value = -1;
  }
}

function navIndexFor(kind, itemKey) {
  const list = flatNavItems.value;
  for (let i = 0; i < list.length; i += 1) {
    const cur = list[i];
    if (cur.kind !== kind) continue;
    if (kind === 'query' && cur.value === itemKey) return i;
    if (kind === 'video' && cur.value?.video_id === itemKey) return i;
    if (kind === 'segment' && cur.value?.segment_id === itemKey) return i;
    if (kind === 'interview' && cur.value?.media_id === itemKey) return i;
  }
  return -1;
}

function pickVideo(v) {
  if (v?.title) saveLocalHistory(v.title);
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

watch(() => props.modelValue, next => {
  if (next !== localQuery.value) localQuery.value = next || '';
});

watch(() => [props.demoMode, props.token], () => {
  results.value = null;
  suggestions.value = [];
  trendingQueries.value = [];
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
        :value="localQuery"
        type="search"
        placeholder="搜课程、原文时间戳片段、面试场次…"
        aria-label="全局搜索"
        :aria-activedescendant="activeOptionId"
        data-global-search-input
        @input="onInput"
        @focus="onFocus"
        @keydown="onInputKeydown"
      />
      <button type="submit" class="pf-ui-search-bar__btn" aria-label="搜索">
        <Icon name="search" :size="16" />
      </button>
    </form>

    <div v-if="open && (!localQuery?.trim() || loading || results || errorText)" class="pf-ui-search-dropdown" role="listbox" data-global-search-dropdown>
      <!-- 空输入态：本地搜索历史 + 全站热搜榜 -->
      <template v-if="!localQuery?.trim()">
        <div v-if="searchHistory.length" class="pf-ui-search-group" data-search-history>
          <div class="pf-ui-search-dropdown__head">
            <span>最近搜索</span>
            <button type="button" class="pf-link-btn" @click="clearHistory">清空</button>
          </div>
          <div class="pf-ui-search-chips">
            <span v-for="term in searchHistory" :key="term" class="pf-ui-search-chip" :class="{ 'is-kbd-active': activeIndex === navIndexFor('query', term) }">
              <button
                type="button"
                role="option"
                :id="optionIdForIndex(searchHistory.indexOf(term))"
                :aria-selected="activeIndex === navIndexFor('query', term) ? 'true' : 'false'"
                @click="pickQuery(term)"
              >{{ term }}</button>
              <button type="button" class="pf-ui-search-chip__x" aria-label="删除历史" @click.stop="removeHistoryItem(term)">×</button>
            </span>
          </div>
        </div>

        <div class="pf-ui-search-group" data-search-trending>
          <div class="pf-ui-search-dropdown__head">
            <span><Icon name="flame" :size="12" /> 技术热搜榜</span>
            <span class="pf-badge pf-badge--muted">按 ↑/↓ 快捷选择</span>
          </div>
          <div class="pf-ui-search-trending-grid">
            <button
              v-for="(hot, idx) in trendingQueries.slice(0, 8)"
              :key="hot.query"
              type="button"
              role="option"
              :id="optionIdForIndex(searchHistory.length + idx)"
              :aria-selected="activeIndex === navIndexFor('query', hot.query) ? 'true' : 'false'"
              class="pf-ui-search-item pf-ui-search-trend"
              :class="{ 'is-kbd-active': activeIndex === navIndexFor('query', hot.query) }"
              :data-trending-query="hot.query"
              @click="pickQuery(hot.query)"
            >
              <span class="pf-ui-trend-rank pf-tabular" :class="{ 'is-top': idx < 3 }">{{ idx + 1 }}</span>
              <span class="pf-ui-search-item__main"><strong>{{ hot.query }}</strong></span>
              <span v-if="idx < 2" class="pf-badge pf-badge--brand">热</span>
            </button>
          </div>
        </div>
      </template>

      <!-- 有关键词：实时前缀补全 + 全站双语检索 -->
      <template v-else>
        <div class="pf-ui-search-dropdown__head">
          <span>全站双语检索</span>
          <span v-if="results?.engine" class="pf-badge pf-badge--muted">
            {{ results.engine === 'MYSQL_NGRAM_FULLTEXT' ? 'ngram 全文索引' : results.engine === 'DEMO_LOCAL' ? '体验检索' : '精确匹配' }}
          </span>
        </div>

        <div v-if="suggestions.length" class="pf-ui-search-group" data-search-suggest>
          <small class="pf-ui-search-group__title">搜索联想</small>
          <button
            v-for="(s, idx) in suggestions"
            :key="s.text || s"
            type="button"
            role="option"
            :id="optionIdForIndex(idx)"
            :aria-selected="activeIndex === navIndexFor('query', s.text || s) ? 'true' : 'false'"
            class="pf-ui-search-item"
            :class="{ 'is-kbd-active': activeIndex === navIndexFor('query', s.text || s) }"
            @click="pickQuery(s.text || s)"
          >
            <Icon name="search" :size="13" />
            <span class="pf-ui-search-item__main"><strong>{{ s.text || s }}</strong></span>
          </button>
        </div>

        <p v-if="loading" class="pf-ui-search-dropdown__state muted">正在检索课程、讲解原文与面试场次…</p>
        <p v-else-if="errorText" class="pf-ui-search-dropdown__state is-err">{{ errorText }}</p>
        <template v-else-if="results">
          <p v-if="!results.total_hits && !suggestions.length" class="pf-ui-search-dropdown__state muted">
            未命中「{{ results.query }}」，按回车在广场尝试筛选或换个关键词。
          </p>

          <div v-if="results.videos?.length" class="pf-ui-search-group">
            <small class="pf-ui-search-group__title">公开课程 ({{ results.videos.length }})</small>
            <button
              v-for="(v, idx) in results.videos"
              :key="v.video_id"
              type="button"
              role="option"
              :id="optionIdForIndex(suggestions.length + idx)"
              :aria-selected="activeIndex === navIndexFor('video', v.video_id) ? 'true' : 'false'"
              class="pf-ui-search-item"
              :class="{ 'is-kbd-active': activeIndex === navIndexFor('video', v.video_id) }"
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
              v-for="(seg, idx) in results.segments"
              :key="seg.segment_id"
              type="button"
              role="option"
              :id="optionIdForIndex(suggestions.length + (results.videos?.length || 0) + idx)"
              :aria-selected="activeIndex === navIndexFor('segment', seg.segment_id) ? 'true' : 'false'"
              class="pf-ui-search-item"
              :class="{ 'is-kbd-active': activeIndex === navIndexFor('segment', seg.segment_id) }"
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
              v-for="(item, idx) in results.interviews"
              :key="item.media_id"
              type="button"
              role="option"
              :id="optionIdForIndex(suggestions.length + (results.videos?.length || 0) + (results.segments?.length || 0) + idx)"
              :aria-selected="activeIndex === navIndexFor('interview', item.media_id) ? 'true' : 'false'"
              class="pf-ui-search-item"
              :class="{ 'is-kbd-active': activeIndex === navIndexFor('interview', item.media_id) }"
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
  min-width: min(480px, 72vw);
  right: 0;
  z-index: 70;
  max-height: 460px;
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
.pf-ui-search-chips {
  display: flex;
  flex-wrap: wrap;
  gap: 6px;
  padding: 6px 4px 2px;
}
.pf-ui-search-chip {
  display: inline-flex;
  align-items: center;
  gap: 4px;
  padding: 3px 8px;
  border-radius: var(--radius-pill);
  background: var(--surface-2);
  border: 1px solid var(--border-1);
  font-size: 12px;
}
.pf-ui-search-chip.is-kbd-active {
  border-color: var(--accent-sky);
  background: var(--accent-sky-soft);
}
.pf-ui-search-chip button {
  border: 0;
  background: transparent;
  color: var(--text-body);
  font-size: 12px;
  padding: 0;
  cursor: pointer;
}
.pf-ui-search-chip__x {
  color: var(--text-faint) !important;
  font-weight: 700;
}
.pf-ui-search-trending-grid {
  display: grid;
  grid-template-columns: repeat(2, minmax(0, 1fr));
  gap: 4px;
  padding-top: 4px;
}
.pf-ui-trend-rank {
  width: 18px;
  height: 18px;
  border-radius: 5px;
  background: var(--surface-2);
  color: var(--text-muted);
  font-size: 11px;
  font-weight: 750;
  display: grid;
  place-items: center;
  flex-shrink: 0;
}
.pf-ui-trend-rank.is-top {
  background: var(--brand-soft-bg);
  color: var(--brand-600);
}
.pf-ui-search-item {
  display: flex;
  align-items: center;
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
.pf-ui-search-item:hover,
.pf-ui-search-item.is-kbd-active {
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
  .pf-ui-search-trending-grid {
    grid-template-columns: 1fr;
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
    min-width: 0;
    z-index: 96;
  }
}
</style>
