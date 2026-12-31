<script setup>
import {computed, onBeforeUnmount, onMounted, ref, watch} from 'vue';
import Icon from '../../Icon.vue';
import CoverImage from '../../components/CoverImage.vue';
import {rememberDemoPosts} from '../demo/demoInteractions.js';
import {resolveStoryboardCell} from '../demo/longDemo.js';
import {useCommentPages} from './useCommentPages.js';
import AudioCover from './AudioCover.vue';
import CommentThread from './CommentThread.vue';
import {formatCount, formatDuration, formatStamp} from '../../lib/format.js';
import {apiJson} from '../shared/apiClient.js';
import {BANNER_DARK, BANNER_LIGHT} from '../demo/demoCovers.js';
import {getLoadedDemoModule, loadDemoFeedManifest, loadDemoModule} from '../demo/demoLoader.js';

const props = defineProps({
  viewerId: {type: [Number, String], default: null},
  token: { type: String, default: '' },
  demoMode: { type: Boolean, default: false },
  initialQuery: { type: String, default: '' },
  initialFeedScope: { type: String, default: 'all' },
  resolvedTheme: { type: String, default: 'light' },
});

const emit = defineEmits([
  'open-workbench',
  'open-space',
  'open-traces',
  'open-assistant',
  'open-workbench-tab',
  'open-creator',
  'feed-scope-change',
]);

const demoModTick = ref(0);
const demoFormatFilter = ref('all'); // 'all' | 'long' | 'short'
async function loadDemoState() {
  const loaded = getLoadedDemoModule();
  if (loaded) return loaded.getSharedDemoState();
  const mod = await loadDemoModule();
  demoModTick.value += 1;
  return mod.getSharedDemoState();
}

function readInitialUrlParams() {
  if (typeof window === 'undefined') return {};
  try {
    const params = new URLSearchParams(window.location.search);
    return {
      channel: params.get('channel') || '',
      sort: ['latest', 'hot', 'plays', 'danmu'].includes(params.get('sort')) ? params.get('sort') : 'latest',
      q: params.get('q') || '',
      view: params.get('view') === 'immersive' ? 'immersive' : 'grid',
    };
  } catch {
    return {};
  }
}

const initParams = readInitialUrlParams();
const channels = ref([]);
const hotSearches = ref([]);
const demoFeedManifest = ref(null);
const activeChannel = ref(initParams.channel || '');
const feedScope = ref(props.initialFeedScope === 'following' ? 'following' : 'all'); // 'all' | 'following'
const sortBy = ref(initParams.sort || 'latest'); // 'latest' | 'hot' | 'plays' | 'danmu'
const searchQuery = ref(props.initialQuery || initParams.q || '');
const viewMode = ref(initParams.view || 'grid'); // 'grid' | 'immersive'

function syncFilterUrl() {
  if (props.demoMode || typeof window === 'undefined' || !window.history?.replaceState) return;
  try {
    const url = new URL(window.location.href);
    if (activeChannel.value) url.searchParams.set('channel', activeChannel.value);
    else url.searchParams.delete('channel');
    if (sortBy.value && sortBy.value !== 'latest') url.searchParams.set('sort', sortBy.value);
    else url.searchParams.delete('sort');
    if (searchQuery.value.trim()) url.searchParams.set('q', searchQuery.value.trim());
    else url.searchParams.delete('q');
    if (viewMode.value === 'immersive') url.searchParams.set('view', 'immersive');
    else url.searchParams.delete('view');
    window.history.replaceState(window.history.state, '', `${url.pathname}${url.search}${url.hash}`);
  } catch {
    // ignore history errors in sandboxed frames
  }
}

function resetFilters() {
  activeChannel.value = '';
  sortBy.value = 'latest';
  searchQuery.value = '';
  feedScope.value = 'all';
  demoFormatFilter.value = 'all';
  emit('feed-scope-change', 'all');
  syncFilterUrl();
  void loadFeed(false);
}
const videos = ref([]);
const trendingVideos = ref([]);
const showAllHistory = ref(false);
const hasMore = ref(false);
const heroPaused = ref(false);
let heroTimer = null;

const SORT_OPTIONS = [
  { id: 'latest', label: '最新上传' },
  { id: 'hot', label: '高能综合' },
  { id: 'plays', label: '最多播放' },
  { id: 'danmu', label: '最多弹幕' },
];
const nextCursor = ref(null);
const loading = ref(false);
const errorText = ref('');
const authPrompt = ref('');

const selectedVideo = ref(null);
const heroIndex = ref(0);
const immersiveIndex = ref(0);
const immersiveSlideDir = ref('next');
const hoveredPreview = ref({}); // { [videoId]: { pct, chapter } }
const activePreviewId = ref('');
const immersiveCoverRef = ref(null);
const immersiveCoverState = ref({ state: 'idle', retryCount: 0, lastErrorReason: '' });
const poppingKeys = ref(new Set());
const comments = ref([]);
const {nextCursor: commentCursor, resetPages: resetCommentPages, loadMore: loadMoreComments, loadReplies} =
  useCommentPages({comments: comments, token: () => props.token, onError: message => { errorText.value = message; }});
const totalActiveComments = ref(0);
const commentBusy = ref(false);
const commentSort = ref('hot');
const shuffleSpinning = ref(false);
const historyItems = ref([]);
const likedIds = ref(new Set());
const favoritedIds = ref(new Set());
const followedAuthors = ref(new Set());
const historyError = ref('');
const detailSectionRef = ref(null);
let commentsRequest = 0;
let feedRequest = 0;
const popTimers = new Map();
let previewTimer = null;
let previewVideoEl = null;

const COVER_THEME_BY_CHANNEL = {
  'ai-agent': { theme: 'ai', tag: 'AI · AGENT', headline: '模型、工具与应用' },
  'ai-engineering': { theme: 'ai', tag: 'AGENT · GROUNDING', headline: '上下文编排与证据链' },
  'interview-review': { theme: 'iv', tag: 'INTERVIEW', headline: '面试复盘与练习' },
  'interview-prep': { theme: 'iv', tag: 'STAR · REVIEW', headline: '真实追问与复盘拆解' },
  'career-notes': { theme: 'iv', tag: 'CAREER', headline: '求职经验与准备' },
  'system-design': { theme: 'sys', tag: 'CONSENSUS · ARCH', headline: '分布式拓扑与一致性' },
  backend: { theme: 'be', tag: 'RUNTIME · PERF', headline: '高性能内核与调优' },
  'backend-arch': { theme: 'be', tag: 'RUNTIME · PERF', headline: '高性能内核与调优' },
  algorithms: { theme: 'algo', tag: 'ALGO · GRAPH', headline: '高频题型与复杂度' },
  frontend: { theme: 'fe', tag: 'RENDER · UX', headline: '渲染流水线与状态架构' },
  'frontend-ui': { theme: 'fe', tag: 'WEB · UI', headline: '前端与交互设计' },
  'frontend-eng': { theme: 'fe', tag: 'RENDER · UX', headline: '渲染流水线与状态架构' },
  animation: { theme: 'algo', tag: 'OPEN · CINEMA', headline: '开源 CG 电影与视听原片' },
  podcast: { theme: 'iv', tag: 'TECH · PODCAST', headline: '开源社区长音频对谈' },
};

const bannerImage = computed(() => (props.resolvedTheme === 'dark' ? BANNER_DARK : BANNER_LIGHT));

const historyMap = computed(() => {
  const map = new Map();
  for (const item of historyItems.value) {
    if (item?.video_id) map.set(item.video_id, item);
  }
  return map;
});

// Spread the first ten across the carousel and the six visible cards.
const featuredSlots = new Set([0, 3, 6, 9]);
const heroCandidates = computed(() => videos.value.slice(0, 10).filter((_, i) => featuredSlots.has(i)));
const heroVideo = computed(() => {
  const list = heroCandidates.value;
  if (!list.length) return null;
  return list[Math.min(heroIndex.value, list.length - 1)] || list[0];
});

const showHeroMosaic = computed(() =>
  viewMode.value === 'grid'
  && !activeChannel.value
  && !searchQuery.value.trim()
  && feedScope.value === 'all'
  && videos.value.length >= 10,
);

const heroSideVideos = computed(() => (showHeroMosaic.value ? videos.value.slice(0, 10).filter((_, i) => !featuredSlots.has(i)) : []));
const discoveryVideos = computed(() => (showHeroMosaic.value ? videos.value.slice(10) : videos.value));

const immersiveVideo = computed(() => {
  if (!videos.value.length) return null;
  const idx = Math.max(0, Math.min(immersiveIndex.value, videos.value.length - 1));
  return videos.value[idx] || videos.value[0];
});

function stepHero(delta) {
  const len = heroCandidates.value.length;
  if (len <= 1) return;
  heroIndex.value = (heroIndex.value + delta + len) % len;
}

function formatShortDate(iso) {
  if (!iso) return '';
  const str = String(iso);
  if (str.length >= 10) return str.slice(5, 10);
  return str;
}

function coverMetaFor(video) {
  return COVER_THEME_BY_CHANNEL[video?.channel_slug] || {
    theme: 'sys',
    tag: 'PITAYAFLOW · STUDY',
    headline: video?.channel_name || '精选学习课程',
  };
}

function authorMonogram(video) {
  const name = String(video?.author_name || '').trim();
  if (!name) return 'UP';
  return [...name][0];
}

function triggerPop(key) {
  const next = new Set(poppingKeys.value);
  next.add(key);
  poppingKeys.value = next;
  if (popTimers.has(key)) clearTimeout(popTimers.get(key));
  const timer = setTimeout(() => {
    const cleaned = new Set(poppingKeys.value);
    cleaned.delete(key);
    poppingKeys.value = cleaned;
    popTimers.delete(key);
  }, 380);
  popTimers.set(key, timer);
}

const HERO_COVER_SIZES = '(max-width: 768px) 94vw, 560px';
const CARD_COVER_SIZES = '(max-width: 768px) 94vw, (max-width: 1200px) 32vw, 280px';

function hoverScrubSpriteStyleFor(video) {
  const c = hoveredPreview.value[video?.video_id]?.spriteCell;
  if (!c?.sprite_url) return null;
  return {
    backgroundImage: `url(${c.sprite_url})`,
    backgroundSize: `${c.sprite_cols * 100}% ${c.sprite_rows * 100}%`,
    backgroundPosition: `${c.sprite_cols > 1 ? (c.sprite_col / (c.sprite_cols - 1)) * 100 : 0}% ${c.sprite_rows > 1 ? (c.sprite_row / (c.sprite_rows - 1)) * 100 : 0}%`,
  };
}

function onImmersiveCoverState(next) {
  immersiveCoverState.value = next || { state: 'idle', retryCount: 0, lastErrorReason: '' };
}

function onCoverMouseMove(video, event) {
  if (video.media_kind === 'MP3') return;
  const rect = event.currentTarget?.getBoundingClientRect?.();
  if (!rect || rect.width <= 0) return;
  const pct = Math.max(0, Math.min(100, ((event.clientX - rect.left) / rect.width) * 100));
  const duration = Math.max(1, Number(video.duration_ms) || 1);
  const targetMs = Math.round((pct / 100) * duration);
  const chapters = Array.isArray(video.chapters) ? video.chapters : [];
  let activeChapter = null;
  for (const ch of chapters) {
    if (targetMs >= (ch.start_ms || 0)) activeChapter = ch;
  }
  const spriteCell = video.storyboard
    ? resolveStoryboardCell(video.storyboard, targetMs)
    : resolveLightPreviewCell(video, targetMs);
  hoveredPreview.value = {
    ...hoveredPreview.value,
    [video.video_id]: { pct, targetMs, chapter: activeChapter || chapters[0] || null, spriteCell },
  };
}

function resolveLightPreviewCell(video, targetMs) {
  const spriteUrl = video?.preview_sprite_url;
  const frames = Array.isArray(video?.preview_frames) ? video.preview_frames : [];
  if (!spriteUrl || !frames.length) return null;
  const duration = Math.max(1, Number(video.duration_ms) || 1);
  const target = Math.max(0, Math.min(duration, Number(targetMs) || 0));
  let selected = frames[0];
  for (const frame of frames) {
    const start = Array.isArray(frame) ? Number(frame[0]) : Number(frame?.start_ms);
    if (Number.isFinite(start) && target >= start) selected = frame;
  }
  const index = Array.isArray(selected) ? Number(selected[1]) || 0 : Number(selected?.sprite_index) || 0;
  const columns = Math.max(1, Number(video.storyboard_cols) || 1);
  const rows = Math.max(1, Number(video.storyboard_rows) || 1);
  const frameIndex = Math.max(0, Math.min(columns * rows - 1, index));
  return {
    sprite_url: spriteUrl,
    sprite_cols: columns,
    sprite_rows: rows,
    sprite_col: frameIndex % columns,
    sprite_row: Math.floor(frameIndex / columns),
    frame_index: frameIndex,
  };
}

function onCoverMouseLeave(video) {
  if (hoveredPreview.value[video.video_id]) {
    const next = { ...hoveredPreview.value };
    delete next[video.video_id];
    hoveredPreview.value = next;
  }
  if (activePreviewId.value === video.video_id || previewTimer) clearVideoPreview();
}

function chapterMarkerLeft(chapter, durationMs) {
  const total = Math.max(1, Number(durationMs) || 1);
  return `${Math.min(98, Math.max(2, Math.round(((chapter?.start_ms || 0) / total) * 100)))}%`;
}

function currentProgress(video) {
  const entry = historyMap.value.get(video.video_id);
  if (!entry?.available || !Number.isSafeInteger(video.source_version) || video.source_version < 1
    || entry.source_version !== video.source_version || entry.duration_ms !== video.duration_ms
    || !Number.isSafeInteger(entry.position_ms) || entry.position_ms <= 0 || entry.duration_ms <= 0
    || entry.position_ms > entry.duration_ms) return null;
  return entry;
}

function availableHistory(entry) {
  const listed = videos.value.find(video => video.video_id === entry.video_id);
  return entry.available && Number.isSafeInteger(entry.source_version) && entry.source_version > 0
    && (!listed || (listed.source_version === entry.source_version && listed.duration_ms === entry.duration_ms));
}

function progressRatioFor(video) {
  const entry = currentProgress(video);
  return entry ? Math.round((entry.position_ms / entry.duration_ms) * 100) : 0;
}

function resumeMs(video) {
  const entry = currentProgress(video);
  if (entry && !entry.completed && entry.position_ms < entry.duration_ms) return entry.position_ms;
  const demoEntry = historyMap.value.get(video.video_id);
  return props.demoMode && video.display_duration_ms && demoEntry?.position_ms > 0 ? demoEntry.position_ms : 0;
}

function requireSignedIn(message) {
  errorText.value = '';
  authPrompt.value = message;
}

function openWorkbench(video) {
  clearVideoPreview();
  if (!/^[A-Za-z0-9_-]{1,64}$/.test(video?.video_id || '') || (!props.demoMode && video?.status && video.status !== 'PUBLISHED')) {
    errorText.value = '这条作品暂无公开播放地址。';
    return;
  }
  authPrompt.value = '';
  const hasExplicitResume = video?.resume_ms !== undefined && video?.resume_ms !== null && video?.resume_ms !== '' && Number.isFinite(Number(video.resume_ms));
  const targetResumeMs = hasExplicitResume ? Math.max(0, Math.round(Number(video.resume_ms))) : resumeMs(video);
  emit('open-workbench', { ...video, resume_ms: targetResumeMs });
}

function clearVideoPreview() {
  if (previewTimer) {
    clearTimeout(previewTimer);
    previewTimer = null;
  }
  if (previewVideoEl) {
    previewVideoEl.pause?.();
    previewVideoEl.removeAttribute('src');
    previewVideoEl.load?.();
  }
  previewVideoEl = null;
  activePreviewId.value = '';
}

function onPageVisibilityChange() {
  if (document.hidden) clearVideoPreview();
}

function scheduleVideoPreview(video) {
  if (video?.media_kind === 'MP3') {
    clearVideoPreview();
    return;
  }
  // 完整长片只使用本地轻量片段预览（绝不拉取外部大原片）；无本地片段则使用鼠标雪碧图抽帧
  const source = video?.preview_url || (video?.long_demo ? null : video?.playback_url);
  if (!source || activePreviewId.value === video.video_id) return;
  clearVideoPreview();
  previewTimer = setTimeout(() => {
    activePreviewId.value = video.video_id;
    previewTimer = null;
  }, 260);
}

function setPreviewVideoEl(element) {
  previewVideoEl = element;
}

function countCommentTree(list) {
  return (list || []).reduce((acc, c) => acc + 1 + (c.replies?.length || 0), 0);
}

function combinedDemoCatalog(demo) {
  const longList = Array.isArray(demo?.longVideos) ? demo.longVideos : [];
  const baseList = Array.isArray(demo?.videos) ? demo.videos : [];
  if (!longList.length) return baseList;
  // 以 26 部完整原片为主力，自动去重已被完整长片替代的旧 23s 切片，保留无完整版的特色短片
  const replacedLegacy = new Set(longList.map(v => v.legacy_demo_id).filter(Boolean));
  const uniqueShorts = baseList.filter(v => !replacedLegacy.has(v.video_id) && v.video_id !== 'demo-video-blender-sintel');
  return [...longList, ...uniqueShorts];
}

function findDemoVideoInState(demo, videoId) {
  return (demo?.longVideos || []).find(v => v.video_id === videoId)
    || (demo?.videos || []).find(v => v.video_id === videoId)
    || null;
}

function selectLightVideo(video) {
  if (!video) return;
  ++commentsRequest;
  resetCommentPages();
  comments.value = [];
  totalActiveComments.value = Number(video.comment_count) || 0;
  selectedVideo.value = video;
}

const demoCatalogStats = computed(() => {
  void demoModTick.value;
  const all = demoFeedManifest.value?.items || combinedDemoCatalog(getLoadedDemoModule()?.getSharedDemoState());
  const longCount = all.filter(v => v.long_demo).length;
  return { total: all.length, longCount, shortCount: all.length - longCount };
});

const filteredDemoVideos = computed(() => {
  void demoModTick.value;
  const pool = demoFeedManifest.value?.items || combinedDemoCatalog(getLoadedDemoModule()?.getSharedDemoState());
  if (!pool.length) return [];
  const q = searchQuery.value.trim().toLowerCase();
  const filtered = pool.filter(v => {
    if (demoFormatFilter.value === 'long' && !v.long_demo) return false;
    if (demoFormatFilter.value === 'short' && v.long_demo) return false;
    if (feedScope.value === 'following' && !followedAuthors.value.has(v.owner_id)) return false;
    if (activeChannel.value && v.channel_slug !== activeChannel.value) return false;
    return !q || v.title.toLowerCase().includes(q) || String(v.channel_name || '').toLowerCase().includes(q)
      || String(v.author_name || '').toLowerCase().includes(q)
      || String(v.original_title || '').toLowerCase().includes(q);
  });
  const list = [...filtered];
  if (sortBy.value === 'latest') {
    list.sort((a, b) => {
      // 默认把完整长片排在推荐前列，再按发布时间倒序
      const longDiff = Number(Boolean(b.long_demo)) - Number(Boolean(a.long_demo));
      if (longDiff !== 0) return longDiff;
      const dateDiff = Date.parse(String(b.published_at || b.created_at || '')) - Date.parse(String(a.published_at || a.created_at || ''));
      return Number.isFinite(dateDiff) && dateDiff !== 0 ? dateDiff : String(b.video_id || '').localeCompare(String(a.video_id || ''));
    });
  } else if (sortBy.value === 'plays') {
    list.sort((a, b) => (Number(b.play_count) || 0) - (Number(a.play_count) || 0));
  } else if (sortBy.value === 'danmu') {
    list.sort((a, b) => (Number(b.danmu_count) || 0) - (Number(a.danmu_count) || 0));
  } else if (sortBy.value === 'hot') {
    list.sort((a, b) => ((Number(b.play_count) || 0) + (Number(b.danmu_count) || 0) * 120)
      - ((Number(a.play_count) || 0) + (Number(a.danmu_count) || 0) * 120));
  }
  return list;
});

const visibleHistoryItems = computed(() =>
  showAllHistory.value ? historyItems.value : historyItems.value.slice(0, 5),
);

function selectSort(mode) {
  if (sortBy.value === mode) return;
  sortBy.value = mode;
  syncFilterUrl();
  void loadFeed(false);
}

function setFeedScope(scope) {
  if (scope === 'following' && !props.demoMode && !props.token) {
    requireSignedIn('查看已关注 UP 主的动态更新需要先登录工作区，或开启「免登录体验」试玩关注动态流。');
    return;
  }
  feedScope.value = scope;
  if (scope === 'all') activeChannel.value = '';
  emit('feed-scope-change', scope);
  void loadFeed(false);
}

async function loadTrending() {
  if (props.demoMode) {
    const manifest = await loadDemoFeedManifest();
    demoFeedManifest.value = manifest;
    trendingVideos.value = [...manifest.items]
      .sort((a, b) => ((Number(b.play_count) || 0) + (Number(b.danmu_count) || 0) * 120)
        - ((Number(a.play_count) || 0) + (Number(a.danmu_count) || 0) * 120))
      .slice(0, 6);
    hotSearches.value = Array.isArray(manifest.hotSearches) ? manifest.hotSearches.slice(0, 6) : [];
    return;
  }
  try {
    const [trendRes, hotRes] = await Promise.all([
      apiJson('/community/trending?limit=8', { token: props.token }),
      apiJson('/search/trending?limit=6', { token: props.token }).catch(() => null),
    ]);
    trendingVideos.value = Array.isArray(trendRes?.items) ? trendRes.items : [];
    hotSearches.value = Array.isArray(hotRes?.items) ? hotRes.items : [];
  } catch {
    trendingVideos.value = [];
  }
}

function applyHotSearch(term) {
  const clean = String(term || '').trim();
  if (!clean) return;
  searchQuery.value = clean;
  void loadFeed(false);
}

async function loadChannels() {
  if (props.demoMode) {
    const manifest = await loadDemoFeedManifest();
    demoFeedManifest.value = manifest;
    channels.value = manifest.channels;
    if (!hotSearches.value.length) hotSearches.value = manifest.hotSearches.slice(0, 6);
    return;
  }
  try {
    const res = await apiJson('/community/channels', { token: props.token });
    channels.value = Array.isArray(res?.items) ? res.items : [];
  } catch (err) {
    channels.value = [];
    errorText.value = String(err?.message || err);
  }
}

async function loadFeed(append = false) {
  const request = ++feedRequest;
  clearVideoPreview();
  if (!append) {
    ++commentsRequest;
    resetCommentPages();
    selectedVideo.value = null;
    videos.value = [];
    hasMore.value = false;
    heroIndex.value = 0;
    immersiveIndex.value = 0;
  }
  loading.value = true;
  errorText.value = '';
  try {
    if (props.demoMode) {
      const manifest = await loadDemoFeedManifest();
      if (request !== feedRequest) return;
      demoFeedManifest.value = manifest;
      const catalogPool = manifest.items;
      likedIds.value = new Set(catalogPool.filter(video => video.liked).map(video => video.video_id));
      favoritedIds.value = new Set(catalogPool.filter(video => video.favorited).map(video => video.video_id));
      followedAuthors.value = new Set(catalogPool.filter(video => video.following).map(video => video.owner_id));
      videos.value = filteredDemoVideos.value;
      hasMore.value = false;
      nextCursor.value = null;
      if (!selectedVideo.value && videos.value.length) {
        selectedVideo.value = videos.value[0];
        totalActiveComments.value = Number(selectedVideo.value.comment_count) || 0;
      }
      return;
    }

    if (feedScope.value === 'following' && props.token) {
      const page = await apiJson('/community/feed/following?limit=24', { token: props.token });
      if (request !== feedRequest) return;
      const incoming = Array.isArray(page?.items) ? page.items : [];
      videos.value = incoming;
      hasMore.value = false;
      nextCursor.value = null;
      if (!selectedVideo.value && videos.value.length) {
        await openVideo(videos.value[0]);
      }
      return;
    }

    const params = new URLSearchParams();
    if (activeChannel.value) params.set('channel', activeChannel.value);
    if (searchQuery.value.trim()) params.set('q', searchQuery.value.trim());
    if (sortBy.value && sortBy.value !== 'latest') params.set('sort', sortBy.value);
    if (append && nextCursor.value) {
      if (sortBy.value === 'latest' && nextCursor.value.createdAt && nextCursor.value.id) {
        params.set('beforeCreatedAt', nextCursor.value.createdAt);
        params.set('beforeId', nextCursor.value.id);
      } else if (sortBy.value !== 'latest' && nextCursor.value.metric !== undefined && nextCursor.value.id) {
        params.set('beforeMetric', String(nextCursor.value.metric));
        params.set('beforeId', nextCursor.value.id);
      }
    }
    const qs = params.toString() ? `?${params.toString()}` : '';
    const page = await apiJson(`/community/feed${qs}`, { token: props.token });
    if (request !== feedRequest) return;
    const incoming = Array.isArray(page?.items) ? page.items : [];
    if (append) {
      const seenIds = new Set(videos.value.map(v => v.video_id));
      videos.value = [...videos.value, ...incoming.filter(v => v?.video_id && !seenIds.has(v.video_id))];
    } else {
      videos.value = incoming;
    }

    const nextLiked = append ? new Set(likedIds.value) : new Set();
    const nextFav = append ? new Set(favoritedIds.value) : new Set();
    const nextFollow = append ? new Set(followedAuthors.value) : new Set();
    for (const v of incoming) {
      if (v.viewer_liked || v.liked) nextLiked.add(v.video_id);
      if (v.viewer_favorited || v.favorited) nextFav.add(v.video_id);
      if ((v.viewer_following || v.following) && v.owner_id) nextFollow.add(v.owner_id);
    }
    likedIds.value = nextLiked;
    favoritedIds.value = nextFav;
    followedAuthors.value = nextFollow;

    hasMore.value = Boolean(page?.has_more);
    if (hasMore.value && sortBy.value === 'latest' && page?.next_before_created_at && page?.next_before_id) {
      nextCursor.value = { createdAt: page.next_before_created_at, id: page.next_before_id };
    } else if (hasMore.value && sortBy.value !== 'latest' && page?.next_before_metric !== undefined && page?.next_before_id) {
      nextCursor.value = { metric: page.next_before_metric, id: page.next_before_id };
    } else {
      hasMore.value = false;
      nextCursor.value = null;
    }
    if (!selectedVideo.value && videos.value.length) {
      await openVideo(videos.value[0]);
    }
  } catch (err) {
    if (request === feedRequest) errorText.value = String(err?.message || err);
  } finally {
    if (request === feedRequest) loading.value = false;
  }
}

async function loadHistory() {
  if (props.demoMode) {
    const manifest = await loadDemoFeedManifest();
    demoFeedManifest.value = manifest;
    historyItems.value = manifest.history;
    return;
  }
  if (!props.token) return;
  try {
    const res = await apiJson('/community/history', { token: props.token });
    historyItems.value = Array.isArray(res?.items) ? res.items : [];
  } catch (err) {
    historyItems.value = [];
    historyError.value = String(err?.message || err);
  }
}

function shuffleFeed() {
  if (videos.value.length <= 1) return;
  shuffleSpinning.value = true;
  setTimeout(() => { shuffleSpinning.value = false; }, 440);
  const copy = [...videos.value];
  for (let i = copy.length - 1; i > 0; i -= 1) {
    const j = Math.floor(Math.random() * (i + 1));
    [copy[i], copy[j]] = [copy[j], copy[i]];
  }
  videos.value = copy;
  heroIndex.value = 0;
}

function clearSearchQuery() {
  if (!searchQuery.value) return;
  searchQuery.value = '';
  void loadFeed(false);
}

async function openVideo(video, explicitSort = null) {
  const request = ++commentsRequest;
  resetCommentPages();
  selectedVideo.value = video;
  const idx = videos.value.findIndex(v => v.video_id === video.video_id);
  if (idx >= 0) immersiveIndex.value = idx;
  comments.value = [];
  totalActiveComments.value = 0;
  if (props.demoMode) {
    const demo = await loadDemoState();
    const found = findDemoVideoInState(demo, video.video_id);
    const fullComments = [...(found?.comments || video.comments || [])];
    const base = fullComments;
    if ((explicitSort || commentSort.value) === 'hot') {
      base.sort((a, b) => Number(Boolean(b.is_pinned)) - Number(Boolean(a.is_pinned)) || (Number(b.like_count) || 0) - (Number(a.like_count) || 0));
    }
    if (request !== commentsRequest) return;
    if (found?.chapters) video.chapters = found.chapters;
    comments.value = base;
    const total = countCommentTree(comments.value);
    totalActiveComments.value = total;
    video.comment_count = total;
    return;
  }
  try {
    const sortQuery = explicitSort ? `?sort=${encodeURIComponent(explicitSort)}` : '';
    const res = await apiJson(`/community/videos/${encodeURIComponent(video.video_id)}/comments${sortQuery}`, { token: props.token });
    if (request !== commentsRequest) return;
    if (res?.source_version !== undefined && res.source_version !== video.source_version) {
      errorText.value = '课程已更新，请刷新课程列表。';
      return;
    }
    resetCommentPages(res);
    comments.value = Array.isArray(res?.items) ? res.items : [];
    const total = Number(res?.total_active ?? countCommentTree(comments.value));
    totalActiveComments.value = total;
    video.comment_count = total;
  } catch (err) {
    if (request === commentsRequest) errorText.value = String(err?.message || err);
  }
}

function onCommentSortChange(nextSort) {
  if (commentSort.value === nextSort) return;
  commentSort.value = nextSort;
  if (selectedVideo.value) {
    void openVideo(selectedVideo.value, nextSort);
  }
}

async function onToggleCommentLike(comment) {
  if (!comment?.comment_id) return;
  const liked = Boolean(comment.viewer_liked);
  if (props.demoMode) {
    await loadDemoState();
    comment.viewer_liked = !liked;
    comment.like_count = Math.max(0, (Number(comment.like_count) || 0) + (liked ? -1 : 1));
    return;
  }
  if (!props.token) {
    requireSignedIn('请先登录工作区后再为评论点赞。');
    return;
  }
  try {
    const res = await apiJson(`/community/comments/${encodeURIComponent(comment.comment_id)}/like`, {
      token: props.token,
      method: liked ? 'DELETE' : 'POST',
    });
    comment.viewer_liked = Boolean(res?.liked);
    comment.like_count = Number(res?.like_count ?? comment.like_count ?? 0);
  } catch (err) {
    errorText.value = String(err?.message || err);
  }
}

async function toggleReaction(video, kind) {
  const setRef = kind === 'LIKE' ? likedIds : favoritedIds;
  const field = kind === 'LIKE' ? 'like_count' : 'favorite_count';
  const active = setRef.value.has(video.video_id);
  triggerPop(`${kind}:${video.video_id}`);

  if (props.demoMode) {
    const demo = await loadDemoState();
    const fullVideo = findDemoVideoInState(demo, video.video_id);
    const fullActive = kind === 'LIKE' ? Boolean(fullVideo?.liked) : Boolean(fullVideo?.favorited);
    const nextActive = !fullActive;
    const next = new Set(setRef.value);
    if (nextActive) next.add(video.video_id);
    else next.delete(video.video_id);
    setRef.value = next;
    const nextCount = Math.max(0, (Number(video[field]) || 0) + (nextActive ? 1 : -1));
    video[field] = nextCount;
    if (kind === 'LIKE') video.liked = nextActive;
    if (kind === 'FAVORITE') video.favorited = nextActive;
    if (fullVideo) {
      fullVideo[field] = nextCount;
      if (kind === 'LIKE') fullVideo.liked = nextActive;
      if (kind === 'FAVORITE') fullVideo.favorited = nextActive;
    }
    return;
  }
  if (!props.token) {
    requireSignedIn(`请先登录工作区后再${kind === 'LIKE' ? '点赞' : '收藏'}课程，登录后将自动同步你的互动状态。`);
    return;
  }
  try {
    const res = await apiJson(`/community/videos/${encodeURIComponent(video.video_id)}/reactions/${kind}`, {
      token: props.token,
      method: active ? 'DELETE' : 'POST',
    });
    const next = new Set(setRef.value);
    if (res.active) next.add(video.video_id);
    else next.delete(video.video_id);
    setRef.value = next;
    video[field] = Number(res.count ?? video[field]);
  } catch (err) {
    errorText.value = String(err?.message || err);
  }
}

async function toggleFollow(video) {
  const ownerId = video?.owner_id;
  if (!ownerId) return;
  const following = followedAuthors.value.has(ownerId);
  if (props.demoMode) {
    const demo = await loadDemoState();
    const related = [...(demo?.videos || []), ...(demo?.longVideos || [])].filter(item => String(item.owner_id) === String(ownerId));
    const fullFollowing = related.length ? Boolean(related[0].following) : following;
    const nextFollowing = !fullFollowing;
    const next = new Set(followedAuthors.value);
    if (nextFollowing) next.add(ownerId);
    else next.delete(ownerId);
    followedAuthors.value = next;
    for (const item of related) item.following = nextFollowing;
    for (const item of demoFeedManifest.value?.items || []) {
      if (String(item.owner_id) === String(ownerId)) item.following = nextFollowing;
    }
    return;
  }
  if (!props.token) {
    requireSignedIn('请先登录工作区后再关注创作者，以便追踪后续公开课更新。');
    return;
  }
  try {
    const res = await apiJson(`/community/users/${encodeURIComponent(ownerId)}/follow`, {
      token: props.token,
      method: following ? 'DELETE' : 'POST',
    });
    const next = new Set(followedAuthors.value);
    if (res.following) next.add(ownerId);
    else next.delete(ownerId);
    followedAuthors.value = next;
  } catch (err) {
    errorText.value = String(err?.message || err);
  }
}

async function onPostComment({ body, parentId, replyToUserId, replyToUsername, onSuccess }) {
  if (!selectedVideo.value) return;
  if (!props.demoMode && !props.token) {
    requireSignedIn('请先登录工作区后再发表评论或回复讨论；也可以开启「免登录体验」试玩示例评论区。');
    return;
  }
  commentBusy.value = true;
  errorText.value = '';
  try {
    if (props.demoMode) {
      const demo = await loadDemoState();
      const targetId = selectedVideo.value.video_id;
      const demoVideo = findDemoVideoInState(demo, targetId);
      if (!demoVideo || selectedVideo.value.video_id !== targetId) return;
      if (!comments.value.length && demoVideo.comments?.length) {
        comments.value = [...demoVideo.comments];
      }
      const commentId = `cm-demo-${Date.now()}`;
      const created = {
        comment_id: commentId,
        video_id: selectedVideo.value.video_id,
        author_id: 999,
        author_name: '当前体验用户',
        parent_id: parentId || null,
        root_id: parentId || commentId,
        reply_to_user_id: replyToUserId || null,
        reply_to_username: replyToUsername || null,
        body,
        like_count: 0,
        status: 'ACTIVE',
        can_delete: true,
        created_at: new Date().toISOString(),
        replies: [],
      };
      if (parentId) {
        const root = comments.value.find(c => c.comment_id === parentId);
        if (root) {
          root.replies = [...(root.replies || []), created];
          root.reply_count = root.replies.length;
        }
      } else {
        comments.value = [created, ...comments.value];
      }
      demoVideo.comments = comments.value;
      rememberDemoPosts(demoVideo);
      const total = countCommentTree(comments.value);
      totalActiveComments.value = total;
      selectedVideo.value.comment_count = total;
      onSuccess?.();
      return;
    }

    await apiJson(`/community/videos/${encodeURIComponent(selectedVideo.value.video_id)}/comments`, {
      token: props.token,
      method: 'POST',
      body: {
        body,
        source_version: selectedVideo.value.source_version,
        parent_id: parentId || null,
        reply_to_user_id: replyToUserId || null,
      },
    });
    await openVideo(selectedVideo.value);
    onSuccess?.();
  } catch (err) {
    errorText.value = String(err?.message || err);
  } finally {
    commentBusy.value = false;
  }
}

async function onTogglePin(comment) {
  if (!selectedVideo.value || !comment?.comment_id) return;
  if (!props.demoMode && !props.token) {
    requireSignedIn('请先登录工作区后再管理评论置顶。');
    return;
  }
  try {
    if (props.demoMode) {
      const demo = await loadDemoState();
      const nextPinned = !comment.is_pinned;
      comments.value = comments.value.map(node => ({
        ...node,
        is_pinned: node.comment_id === comment.comment_id ? nextPinned : false,
      }));
      const demoVideo = findDemoVideoInState(demo, selectedVideo.value.video_id);
      if (demoVideo) { demoVideo.comments = comments.value; rememberDemoPosts(demoVideo); }
      return;
    }
    await apiJson(`/community/videos/${encodeURIComponent(selectedVideo.value.video_id)}/comments/${encodeURIComponent(comment.comment_id)}/pin`, {
      token: props.token,
      method: comment.is_pinned ? 'DELETE' : 'PUT',
    });
    await openVideo(selectedVideo.value, commentSort.value);
  } catch (err) {
    errorText.value = String(err?.message || err);
  }
}

async function onDeleteComment(commentId) {
  if (!selectedVideo.value) return;
  if (props.demoMode) {
    const demo = await loadDemoState();
    const nextComments = [];
    for (const node of comments.value) {
      if (node.comment_id === commentId) continue;
      const nextReplies = (node.replies || []).filter(r => r.comment_id !== commentId);
      nextComments.push({
        ...node,
        replies: nextReplies,
        reply_count: nextReplies.length,
      });
    }
    comments.value = nextComments;
    const demoVideo = findDemoVideoInState(demo, selectedVideo.value.video_id);
    if (demoVideo) { demoVideo.comments = nextComments; rememberDemoPosts(demoVideo); }
    const total = countCommentTree(nextComments);
    totalActiveComments.value = total;
    selectedVideo.value.comment_count = total;
    return;
  }
  if (!props.token) {
    requireSignedIn('请先登录工作区后再管理评论。');
    return;
  }
  try {
    await apiJson(`/community/comments/${encodeURIComponent(commentId)}`, {
      token: props.token,
      method: 'DELETE',
    });
    await openVideo(selectedVideo.value);
  } catch (err) {
    errorText.value = String(err?.message || err);
  }
}

async function onEditComment({commentId, body}) {
  if (!selectedVideo.value || !commentId || !String(body || '').trim()) return;
  if (props.demoMode) {
    const demo = await loadDemoState();
    const updatedAt = new Date().toISOString();
    for (const node of comments.value) {
      if (node.comment_id === commentId) { node.body = body; node.edited_at = updatedAt; }
      for (const reply of node.replies || []) {
        if (reply.comment_id === commentId) { reply.body = body; reply.edited_at = updatedAt; }
      }
    }
    const demoVideo = findDemoVideoInState(demo, selectedVideo.value.video_id);
    if (demoVideo) { demoVideo.comments = comments.value; rememberDemoPosts(demoVideo); }
    return;
  }
  if (!props.token) {
    requireSignedIn('请先登录工作区后再编辑评论。');
    return;
  }
  try {
    await apiJson(`/community/comments/${encodeURIComponent(commentId)}`, {
      token: props.token, method: 'PATCH', body: {body: String(body).trim()},
    });
    await openVideo(selectedVideo.value, commentSort.value);
  } catch (err) {
    errorText.value = String(err?.message || err);
  }
}

function onCommentSeek(ms) {
  if (!selectedVideo.value) return;
  const target = Math.max(0, Math.round(Number(ms) || 0));
  if (typeof window !== 'undefined') {
    try {
      const url = new URL(window.location.href);
      if (target > 0) url.searchParams.set('t', String(Math.floor(target / 1000)));
      else url.searchParams.delete('t');
      window.history.replaceState(window.history.state, '', `${url.pathname}${url.search}${url.hash}`);
    } catch {
      // Ignore history failures in embedded preview frames.
    }
  }
  openWorkbench({...selectedVideo.value, resume_ms: target, start_ms: target});
}

function selectChannel(slug) {
  feedScope.value = 'all';
  emit('feed-scope-change', 'all');
  activeChannel.value = slug;
  syncFilterUrl();
  void loadFeed(false);
}

function setViewMode(mode) {
  viewMode.value = mode;
  syncFilterUrl();
  if (mode === 'immersive' && immersiveVideo.value
    && (props.demoMode || selectedVideo.value?.video_id !== immersiveVideo.value.video_id)) {
    void openVideo(immersiveVideo.value);
  }
}

function selectHeroVideo(video, index) {
  heroIndex.value = index;
  selectLightVideo(video);
}

function stepImmersive(delta) {
  const total = videos.value.length;
  if (total <= 1) return;
  immersiveSlideDir.value = delta > 0 ? 'next' : 'prev';
  const nextIdx = (immersiveIndex.value + delta + total) % total;
  immersiveIndex.value = nextIdx;
  const target = videos.value[nextIdx];
  if (target) void openVideo(target);
}

function scrollToComments() {
  detailSectionRef.value?.scrollIntoView?.({ behavior: 'smooth', block: 'start' });
}

function isTypingTarget(target) {
  const tag = target?.tagName;
  return tag === 'INPUT' || tag === 'TEXTAREA' || tag === 'SELECT' || target?.isContentEditable === true;
}

function onWindowKeydown(event) {
  if (viewMode.value !== 'immersive' || event.defaultPrevented || event.isComposing) return;
  if (event.ctrlKey || event.metaKey || event.altKey || isTypingTarget(event.target)) return;
  if (event.key === 'ArrowDown') {
    event.preventDefault();
    stepImmersive(1);
  } else if (event.key === 'ArrowUp') {
    event.preventDefault();
    stepImmersive(-1);
  }
}

watch(heroCandidates, list => {
  if (heroIndex.value >= list.length) heroIndex.value = 0;
});

watch(() => props.initialQuery, next => {
  const clean = String(next || '');
  if (clean !== searchQuery.value) {
    searchQuery.value = clean;
    void loadFeed(false);
  }
});

watch(() => props.initialFeedScope, next => {
  const normalized = next === 'following' ? 'following' : 'all';
  if (normalized !== feedScope.value) {
    feedScope.value = normalized;
    void loadFeed(false);
  }
});

onMounted(async () => {
  window.addEventListener('keydown', onWindowKeydown);
  document.addEventListener('visibilitychange', onPageVisibilityChange);
  heroTimer = setInterval(() => {
    if (!heroPaused.value && showHeroMosaic.value && heroCandidates.value.length > 1) {
      stepHero(1);
    }
  }, 6000);
  await Promise.all([loadChannels(), loadFeed(false), loadTrending(), loadHistory()]);
});

onBeforeUnmount(() => {
  window.removeEventListener('keydown', onWindowKeydown);
  document.removeEventListener('visibilitychange', onPageVisibilityChange);
  if (heroTimer) clearInterval(heroTimer);
  clearVideoPreview();
  for (const timer of popTimers.values()) clearTimeout(timer);
  popTimers.clear();
});
</script>

<template>
  <section class="pf-community pf-discover" aria-label="学习社区" data-community-hub>
    <!-- 1. 全景插画顶图（自适应浅色晴空 / 夜间极光深色主题） -->
    <div class="pf-ui-pano-banner" data-pano-banner>
      <img :src="bannerImage" alt="" class="pf-ui-pano-banner__img" aria-hidden="true" />
      <div class="pf-ui-pano-banner__overlay">
        <div class="pf-ui-pano-banner__brand">
          <span class="pf-ui-pano-badge">发现新作</span>
          <p class="pf-ui-pano-tagline">技术现场，学习日常，还有生活里的好奇心。</p>
        </div>
        <div class="pf-ui-pano-banner__pills pf-tabular">
          <span>已加载 {{ videos.length }} 件作品<template v-if="demoMode && demoCatalogStats.longCount"> · 含 {{ demoCatalogStats.longCount }} 部完整原片</template></span>
        </div>
      </div>
    </div>

    <!-- 2. 现代视频社区经典三区频道导航条：左(动态/推荐圆标) · 中(频道矩阵) · 右(2×2 核心工作流直达) -->
    <div class="pf-ui-bnav-3zone">
      <div class="pf-ui-bnav-left" role="group" aria-label="信息流模式">
        <button
          type="button"
          class="pf-ui-circle-nav"
          :class="{ 'is-active': feedScope === 'following' }"
          data-feed-scope="following"
          @click="setFeedScope('following')"
        >
          <span class="pf-ui-circle-nav__icon is-pink"><Icon name="compass" :size="18" /></span>
          <span>动态</span>
        </button>
        <button
          type="button"
          class="pf-ui-circle-nav"
          :class="{ 'is-active': feedScope === 'all' && !activeChannel }"
          data-feed-scope="all"
          @click="setFeedScope('all')"
        >
          <span class="pf-ui-circle-nav__icon is-sky"><Icon name="flame" :size="18" /></span>
          <span>推荐</span>
        </button>
      </div>

      <nav class="pf-ui-bnav-channels" aria-label="视频分区">
        <button
          type="button"
          class="pf-chip-btn"
          :class="{ 'is-active': feedScope === 'all' && activeChannel === '' }"
          @click="selectChannel('')"
        >
          全部频道
        </button>
        <button
          v-for="ch in channels"
          :key="ch.slug"
          type="button"
          class="pf-chip-btn"
          :class="{ 'is-active': feedScope === 'all' && activeChannel === ch.slug }"
          :data-channel-slug="ch.slug"
          @click="selectChannel(ch.slug)"
        >
          {{ ch.name }}
        </button>
      </nav>

      <div class="pf-ui-bnav-tools" aria-label="核心工作流快捷直达">
        <button type="button" class="pf-ui-bnav-tool" @click="emit('open-workbench-tab')">
          <Icon name="target" :size="14" /><span>面试复盘</span>
        </button>
        <button type="button" class="pf-ui-bnav-tool" @click="emit('open-traces')">
          <Icon name="activity" :size="14" /><span>运行追踪</span>
        </button>
        <button type="button" class="pf-ui-bnav-tool" @click="emit('open-assistant')">
          <Icon name="sparkle" :size="14" /><span>个人助手</span>
        </button>
        <button type="button" class="pf-ui-bnav-tool" @click="emit('open-creator')">
          <Icon name="layers" :size="14" /><span>创作中心</span>
        </button>
      </div>
      <div v-if="hotSearches.length" class="pf-ui-hot-bar" aria-label="热门技术搜索" data-community-hot-bar>
        <span class="pf-ui-hot-bar__label"><Icon name="flame" :size="13" />热搜</span>
        <button
          v-for="item in hotSearches"
          :key="item.query"
          type="button"
          class="pf-ui-hot-pill"
          :class="{ 'is-active': searchQuery.trim() === item.query }"
          @click="applyHotSearch(item.query)"
        >
          {{ item.query }}
        </button>
      </div>
    </div>

    <!-- 3. 推荐控制行：标题 + 排序 + 换一换 + 网格/沉浸视图切换 -->
    <div class="pf-ui-feed-header">
      <div class="pf-ui-feed-header__left">
        <h2 class="pf-ui-feed-heading">{{ feedScope === 'following' ? '已关注 UP 动态' : '为你推荐' }}</h2>
        <div v-if="demoMode && demoCatalogStats.longCount" class="pf-ui-format-pills" role="group" aria-label="作品时长筛选" data-format-filter>
          <button type="button" class="pf-ui-sort-pill" :class="{ 'is-active': demoFormatFilter === 'all' }" @click="demoFormatFilter = 'all'; void loadFeed(false)">全部 ({{ demoCatalogStats.total }})</button>
          <button type="button" class="pf-ui-sort-pill" :class="{ 'is-active': demoFormatFilter === 'long' }" data-long-demo-entry @click="demoFormatFilter = 'long'; void loadFeed(false)">完整原片 ({{ demoCatalogStats.longCount }})</button>
          <button v-if="demoCatalogStats.shortCount" type="button" class="pf-ui-sort-pill" :class="{ 'is-active': demoFormatFilter === 'short' }" @click="demoFormatFilter = 'short'; void loadFeed(false)">精选短片 ({{ demoCatalogStats.shortCount }})</button>
        </div>
        <span v-if="searchQuery.trim()" class="pf-ui-active-query-pill" data-active-query-pill>
          <span>关键词：{{ searchQuery.trim() }}</span>
          <button type="button" aria-label="清除搜索筛选" @click="clearSearchQuery">×</button>
        </span>
      </div>

      <div class="pf-ui-toolbar-right">
        <div class="pf-ui-sort-pills" role="group" aria-label="排序方式" data-community-sort>
          <button
            v-for="opt in SORT_OPTIONS"
            :key="opt.id"
            type="button"
            class="pf-ui-sort-pill"
            :class="{ 'is-active': sortBy === opt.id }"
            :data-sort-mode="opt.id"
            @click="selectSort(opt.id)"
          >
            {{ opt.label }}
          </button>
        </div>

        <button
          type="button"
          class="pf-ui-shuffle-btn"
          :class="{ 'is-spinning': shuffleSpinning }"
          :disabled="videos.length <= 1"
          data-community-shuffle
          @click="shuffleFeed"
        >
          <Icon name="refresh" :size="14" /><span>换一换</span>
        </button>

        <div class="pf-view-switch" role="tablist" aria-label="视频浏览视图" data-community-view-switch>
          <button
            type="button"
            role="tab"
            class="pf-view-switch__btn"
            :class="{ 'is-active': viewMode === 'grid' }"
            :aria-selected="viewMode === 'grid' ? 'true' : 'false'"
            data-view-mode="grid"
            @click="setViewMode('grid')"
          >
            <Icon name="grid" :size="14" />网格
          </button>
          <button
            type="button"
            role="tab"
            class="pf-view-switch__btn"
            :class="{ 'is-active': viewMode === 'immersive' }"
            :aria-selected="viewMode === 'immersive' ? 'true' : 'false'"
            data-view-mode="immersive"
            @click="setViewMode('immersive')"
          >
            <Icon name="film" :size="14" />沉浸播放
          </button>
        </div>
      </div>
    </div>

    <p v-if="errorText" class="message alert-error" role="alert"><Icon name="alert" /><span>{{ errorText }}</span></p>
    <div v-if="authPrompt" class="message pf-auth-guidance" role="status" data-community-login-hint>
      <Icon name="lock" :size="15" />
      <span>{{ authPrompt }}</span>
      <button type="button" class="btn btn-ghost btn-sm" @click="authPrompt = ''">知道了</button>
    </div>

    <div v-if="loading && !videos.length" class="pf-ui-skeleton-grid" role="status" aria-label="正在载入课程">
      <div v-for="n in 8" :key="`sk-${n}`" class="pf-ui-skeleton-card">
        <div class="pf-ui-skeleton-box pf-ui-skeleton-cover"></div>
        <div class="pf-ui-skeleton-box pf-ui-skeleton-line"></div>
        <div class="pf-ui-skeleton-box pf-ui-skeleton-line is-short"></div>
      </div>
    </div>
    <div v-else-if="!videos.length && !errorText" class="panel empty" data-community-empty>
      <strong>{{ feedScope === 'following' ? '你关注的 UP 主暂未发布新公开课' : '当前筛选条件下暂无已发布课程视频' }}</strong>
      <p>{{ feedScope === 'following' ? '先去推荐广场关注感兴趣的硬核技术创作者吧。' : '可一键重置频道/排序/搜索筛选，或开启「免登录体验」浏览完整示例课程。' }}</p>
      <div class="pf-inline-actions pf-center-actions">
        <button v-if="feedScope === 'following'" type="button" class="btn btn-primary btn-sm" @click="setFeedScope('all')">回到为你推荐</button>
        <button v-if="activeChannel || searchQuery.trim() || sortBy !== 'latest'" type="button" class="btn btn-primary btn-sm" data-reset-feed-filters @click="resetFilters">重置筛选条件</button>
      </div>
    </div>

    <!-- 4. 视图 A：经典 现代视频社区非对称 Hero 拼图（左 2×2 轮播 + 右 3×2 六卡）+ 全宽 5 列发现流 -->
    <div v-else-if="viewMode === 'grid'" class="pf-ui-feed-showcase" data-community-grid>
      <section v-if="showHeroMosaic && heroVideo" class="pf-ui-hero-mosaic" aria-label="精选推荐首屏">
        <!-- 左 2×2 大轮播焦点卡（经典 现代视频社区上 16:9 完整无裁切图 + 下深色信息底栏结构，彻底杜绝封面裁切与文字叠压） -->
        <article
          class="pf-ui-hero-carousel"
          :class="`is-theme-${coverMetaFor(heroVideo).theme}`"
          data-community-hero
          @mouseenter="heroPaused = true"
          @mouseleave="heroPaused = false"
        >
          <div class="pf-comm-cover-frame">
            <div
              class="pf-ui-hero-carousel__media"
              role="button"
              tabindex="0"
              :aria-label="'播放：' + heroVideo.title"
              @keydown.enter.prevent="openWorkbench(heroVideo)"
              @keydown.space.prevent="openWorkbench(heroVideo)"
              @click="openWorkbench(heroVideo)"
              @mouseenter="scheduleVideoPreview(heroVideo)"
              @mousemove="onCoverMouseMove(heroVideo, $event)"
              @mouseleave="onCoverMouseLeave(heroVideo)"
            >
              <AudioCover v-if="heroVideo.media_kind === 'MP3' && !heroVideo.cover_url" :seed="heroVideo.video_id || heroVideo.title" />
              <CoverImage
                v-else
                :src="heroVideo.cover_url || ''"
                :srcset="heroVideo.cover_srcset || ''"
                :sizes="HERO_COVER_SIZES"
                :alt="heroVideo.title"
                loading="eager"
                fetchpriority="high"
                img-class="pf-ui-hero-carousel__img"
                :fallback-label="heroVideo.channel_name || '精选视频'"
                :cache-bust-on-retry="false"
              />
              <span
                v-if="hoverScrubSpriteStyleFor(heroVideo)"
                class="pf-ui-hero-carousel__sprite"
                :style="hoverScrubSpriteStyleFor(heroVideo)"
                aria-hidden="true"
              ></span>
              <video
                v-if="activePreviewId === heroVideo.video_id && (heroVideo.preview_url || heroVideo.playback_url)"
                :ref="setPreviewVideoEl"
                class="pf-comm-card__video-preview"
                :src="heroVideo.preview_url || heroVideo.playback_url"
                :muted="true"
                autoplay
                loop
                playsinline
                preload="none"
                aria-hidden="true"
              ></video>
              <span v-if="activePreviewId === heroVideo.video_id" class="pf-comm-card__preview-pill">预览</span>
              <div v-if="hoveredPreview[heroVideo.video_id]" class="pf-comm-card__preview" aria-hidden="true">
                <span class="pf-comm-card__preview-tip">
                  <code class="pf-tabular">{{ formatStamp(hoveredPreview[heroVideo.video_id].targetMs || 0) }}</code>
                  {{ hoveredPreview[heroVideo.video_id].chapter?.title || '拖动预览进度' }}
                </span>
                <div class="pf-comm-card__preview-rail">
                  <i :style="{ width: `${hoveredPreview[heroVideo.video_id].pct}%` }"></i>
                  <em v-for="ch in heroVideo.chapters || []" :key="ch.id" :style="{ left: chapterMarkerLeft(ch, heroVideo.duration_ms) }"></em>
                </div>
              </div>
              <span class="pf-ui-hero-carousel__dur pf-tabular">{{ formatDuration(heroVideo.duration_ms || 0) }}</span>
            </div>
          </div>
          <div class="pf-ui-hero-carousel__panel">
            <div class="pf-ui-hero-carousel__meta">
              <span class="pf-hero-pill">{{ heroVideo.media_kind === 'MP3' ? '音频' : (heroVideo.channel_name || '精选视频') }}</span>
              <span class="pf-tabular">{{ formatCount(heroVideo.play_count || 0) }} 播放 · {{ formatCount(heroVideo.danmu_count || 0) }} 弹幕</span>
            </div>
            <h3><span class="pf-ui-hero-carousel__title"
              role="button"
              tabindex="0"
              :aria-label="'播放：' + heroVideo.title"
              @keydown.enter.prevent="openWorkbench(heroVideo)"
              @keydown.space.prevent="openWorkbench(heroVideo)" @click="openWorkbench(heroVideo)">{{ heroVideo.title }}</span></h3>
            <p class="pf-ui-hero-carousel__sub">{{ heroVideo.author_name }} · {{ heroVideo.chapters?.[0]?.summary || coverMetaFor(heroVideo).headline }}</p>
            <div class="pf-ui-hero-carousel__foot">
              <div class="pf-ui-hero-carousel__cta">
                <button
                  type="button"
                  class="btn btn-primary btn-sm"
                  data-hero-study-btn
                  @click.stop="openWorkbench(heroVideo)"
                >
                  <Icon name="play" :size="14" />{{ resumeMs(heroVideo) ? `从 ${formatDuration(resumeMs(heroVideo))} 播放` : '播放' }}
                </button>
                <button
                  type="button"
                  class="pf-hero-ghost-btn pf-tabular"
                  :class="{ 'is-active': likedIds.has(heroVideo.video_id) }"
                  :data-like-btn="heroVideo.video_id"
                  @click.stop="toggleReaction(heroVideo, 'LIKE')"
                >
                  <Icon name="heart" :size="13" />{{ heroVideo.like_count || 0 }}
                </button>
                <button
                  type="button"
                  class="pf-hero-ghost-btn pf-tabular"
                  :class="{ 'is-active': favoritedIds.has(heroVideo.video_id) }"
                  :data-fav-btn="heroVideo.video_id"
                  @click.stop="toggleReaction(heroVideo, 'FAVORITE')"
                >
                  <Icon name="bookmark" :size="13" />{{ heroVideo.favorite_count || 0 }}
                </button>
                <button
                  type="button"
                  class="pf-hero-ghost-btn"
                  :data-card-comment-count="heroVideo.video_id"
                  @click.stop="openVideo(heroVideo); scrollToComments()"
                >
                  <Icon name="message" :size="13" />讨论 ({{ formatCount(heroVideo.comment_count || 0) }})
                </button>
              </div>
              <div class="pf-ui-hero-carousel__nav" @click.stop>
                <div class="pf-ui-carousel-dots" role="tablist" aria-label="切换轮播课程">
                  <button
                    v-for="(item, idx) in heroCandidates"
                    :key="item.video_id"
                    type="button"
                    role="tab"
                    class="pf-ui-carousel-dot"
                    :class="{ 'is-active': heroIndex === idx }"
                    :aria-selected="heroIndex === idx ? 'true' : 'false'"
                    :aria-label="`切换到第 ${idx + 1} 个精选：${item.title}`"
                    :data-hero-pick="item.video_id"
                    @click="selectHeroVideo(item, idx)"
                  ></button>
                </div>
                <div class="pf-ui-carousel-arrows">
                  <button type="button" class="pf-ui-carousel-arrow" aria-label="上一张焦点图" @click="stepHero(-1)">‹</button>
                  <button type="button" class="pf-ui-carousel-arrow" aria-label="下一张焦点图" @click="stepHero(1)">›</button>
                </div>
              </div>
            </div>
          </div>
        </article>

        <!-- 右 3×2 = 6 张清透 现代视频社区卡 -->
        <div class="pf-ui-hero-cards">
          <article
            v-for="(video, sideIdx) in heroSideVideos"
            :key="video.video_id"
            class="pf-comm-card pf-ui-feed-card"
            :class="{ 'is-selected': selectedVideo?.video_id === video.video_id }"
            :data-community-video="video.video_id"
          >
            <div class="pf-comm-cover-frame">
              <div
                class="pf-comm-card__cover"
                role="button"
                tabindex="0"
                :aria-label="'播放：' + video.title"
                @keydown.enter.prevent="openWorkbench(video)"
                @keydown.space.prevent="openWorkbench(video)"
                :class="[`is-theme-${coverMetaFor(video).theme}`, { 'is-previewing': Boolean(hoveredPreview[video.video_id]) }]"
                @click="openWorkbench(video)"
                @mouseenter="scheduleVideoPreview(video)"
                @mousemove="onCoverMouseMove(video, $event)"
                @mouseleave="onCoverMouseLeave(video)"
              >
                <AudioCover v-if="video.media_kind === 'MP3' && !video.cover_url" :seed="video.video_id || video.title" />
                <CoverImage
                  v-else
                  :src="video.cover_url || ''"
                  :srcset="video.cover_srcset || ''"
                  :sizes="CARD_COVER_SIZES"
                  :alt="video.title"
                  :loading="sideIdx < 2 ? 'eager' : 'lazy'"
                  img-class="pf-comm-card__img"
                  :fallback-label="video.channel_name || '精选课程'"
                />
                <span
                  v-if="hoverScrubSpriteStyleFor(video)"
                  class="pf-comm-card__sprite"
                  :style="hoverScrubSpriteStyleFor(video)"
                  aria-hidden="true"
                ></span>
                <video
                  v-if="activePreviewId === video.video_id"
                  :ref="setPreviewVideoEl"
                  class="pf-comm-card__video-preview"
                  :src="video.preview_url || video.playback_url"
                  :muted="true"
                  autoplay
                  loop
                  playsinline
                  preload="none"
                  aria-hidden="true"
                ></video>
                <span v-if="activePreviewId === video.video_id" class="pf-comm-card__preview-badge">预览</span>

                <div class="pf-comm-card__overlay-meta pf-tabular">
                  <span class="pf-comm-card__metric"><Icon name="play" :size="11" />{{ formatCount(video.play_count || 0) }}</span>
                  <span class="pf-comm-card__metric"><Icon name="message" :size="11" />{{ formatCount(video.danmu_count || 0) }}</span>
                  <span class="pf-comm-card__dur">{{ demoMode && !video.long_demo ? '片段 · ' : '' }}{{ formatDuration(video.duration_ms || 0) }}</span>
                </div>

                <div v-if="hoveredPreview[video.video_id]" class="pf-comm-card__preview" aria-hidden="true">
                  <span class="pf-comm-card__preview-tip">
                    <code class="pf-tabular">{{ formatStamp(hoveredPreview[video.video_id].targetMs || 0) }}</code>
                    {{ hoveredPreview[video.video_id].chapter?.title || '拖动预览进度' }}
                  </span>
                  <div class="pf-comm-card__preview-rail">
                    <i :style="{ width: `${hoveredPreview[video.video_id].pct}%` }"></i>
                    <em v-for="ch in video.chapters || []" :key="ch.id" :style="{ left: chapterMarkerLeft(ch, video.duration_ms) }"></em>
                  </div>
                </div>

                <span v-if="progressRatioFor(video) > 0" class="pf-comm-card__progress" aria-hidden="true">
                  <i :style="{ width: `${progressRatioFor(video)}%` }"></i>
                </span>
              </div>
              <button
                type="button"
                class="pf-ui-watchlater-btn"
                :class="{ 'is-saved': favoritedIds.has(video.video_id) }"
                :title="favoritedIds.has(video.video_id) ? '已加入收藏/稍后再看' : '加入稍后再看'"
                aria-label="稍后再看"
                @click.stop="toggleReaction(video, 'FAVORITE')"
              >
                <Icon :name="favoritedIds.has(video.video_id) ? 'check' : 'clock'" :size="13" />
              </button>
            </div>

            <div class="pf-ui-feed-card__body">
              <button type="button" class="pf-comm-card__title" @click="openWorkbench(video)">{{ video.title }}</button>
              <div class="pf-ui-feed-card__meta">
                <button
                  type="button"
                  class="pf-author-chip pf-ui-author-link"
                  :title="`查看 ${video.author_name || 'UP主'} 的个人空间`"
                  @click.stop="emit('open-space', video.owner_id)"
                >
                  <span class="pf-ui-up-tag">UP</span>
                  <span class="pf-author-name">{{ video.author_name || `创作者 #${video.owner_id}` }}</span>
                </button>
                <span v-if="video.created_at" class="pf-ui-feed-card__date pf-tabular">· {{ formatShortDate(video.created_at) }}</span>
                <button type="button" class="pf-ui-feed-card__cnum pf-tabular" :data-card-comment-count="video.video_id" title="查看并参与本课讨论" @click.stop="openVideo(video); scrollToComments()">{{ formatCount(video.comment_count || 0) }}评</button>
              </div>
              <div class="pf-ui-feed-card__bar">
                <button
                  type="button"
                  class="pf-ui-mini-act pf-tabular"
                  :class="{ 'is-active': likedIds.has(video.video_id), 'is-popping': poppingKeys.has(`LIKE:${video.video_id}`) }"
                  :data-like-btn="video.video_id"
                  @click.stop="toggleReaction(video, 'LIKE')"
                >
                  <Icon name="heart" :size="12" />{{ video.like_count || 0 }}
                </button>
                <button
                  type="button"
                  class="pf-ui-mini-act pf-tabular"
                  :class="{ 'is-active': favoritedIds.has(video.video_id), 'is-popping': poppingKeys.has(`FAVORITE:${video.video_id}`) }"
                  :data-fav-btn="video.video_id"
                  @click.stop="toggleReaction(video, 'FAVORITE')"
                >
                  <Icon name="bookmark" :size="12" />{{ video.favorite_count || 0 }}
                </button>
                <button
                  type="button"
                  class="pf-ui-mini-act"
                  :data-follow-btn="video.owner_id"
                  @click.stop="toggleFollow(video)"
                >
                  {{ followedAuthors.has(video.owner_id) ? '已关注' : '+关注' }}
                </button>
                <button type="button" class="pf-ui-mini-act is-study" :data-study-video="video.video_id" @click.stop="openWorkbench(video)">
                  {{ resumeMs(video) ? '续看' : '播放' }}
                </button>
              </div>
            </div>
          </article>
        </div>
      </section>

      <!-- 全宽 5 列发现视频网格 -->
      <div v-if="discoveryVideos.length" class="pf-ui-discovery-grid">
        <article
          v-for="video in discoveryVideos"
          :key="video.video_id"
          class="pf-comm-card pf-ui-feed-card"
          :class="{ 'is-selected': selectedVideo?.video_id === video.video_id }"
          :data-community-video="video.video_id"
        >
          <div class="pf-comm-cover-frame">
            <div
              class="pf-comm-card__cover"
              role="button"
              tabindex="0"
              :aria-label="'播放：' + video.title"
              @keydown.enter.prevent="openWorkbench(video)"
              @keydown.space.prevent="openWorkbench(video)"
              :class="[`is-theme-${coverMetaFor(video).theme}`, { 'is-previewing': Boolean(hoveredPreview[video.video_id]) }]"
              @click="openWorkbench(video)"
              @mouseenter="scheduleVideoPreview(video)"
              @mousemove="onCoverMouseMove(video, $event)"
              @mouseleave="onCoverMouseLeave(video)"
            >
              <AudioCover v-if="video.media_kind === 'MP3' && !video.cover_url" :seed="video.video_id || video.title" />
              <CoverImage
                v-else
                :src="video.cover_url || ''"
                :srcset="video.cover_srcset || ''"
                :sizes="CARD_COVER_SIZES"
                :alt="video.title"
                loading="lazy"
                img-class="pf-comm-card__img"
                :fallback-label="video.channel_name || '精选课程'"
              />
              <span
                v-if="hoverScrubSpriteStyleFor(video)"
                class="pf-comm-card__sprite"
                :style="hoverScrubSpriteStyleFor(video)"
                aria-hidden="true"
              ></span>
              <video
                v-if="activePreviewId === video.video_id"
                :ref="setPreviewVideoEl"
                class="pf-comm-card__video-preview"
                :src="video.preview_url || video.playback_url"
                :muted="true"
                autoplay
                loop
                playsinline
                preload="none"
                aria-hidden="true"
              ></video>
              <span v-if="activePreviewId === video.video_id" class="pf-comm-card__preview-badge">预览</span>

              <div class="pf-comm-card__overlay-meta pf-tabular">
                <span class="pf-comm-card__metric"><Icon name="play" :size="11" />{{ formatCount(video.play_count || 0) }}</span>
                <span class="pf-comm-card__metric"><Icon name="message" :size="11" />{{ formatCount(video.danmu_count || 0) }}</span>
                <span class="pf-comm-card__dur">{{ demoMode && !video.long_demo ? '片段 · ' : '' }}{{ formatDuration(video.duration_ms || 0) }}</span>
              </div>

              <div v-if="hoveredPreview[video.video_id]" class="pf-comm-card__preview" aria-hidden="true">
                <span class="pf-comm-card__preview-tip">
                  <code class="pf-tabular">{{ formatStamp(hoveredPreview[video.video_id].targetMs || 0) }}</code>
                  {{ hoveredPreview[video.video_id].chapter?.title || '拖动预览进度' }}
                </span>
                <div class="pf-comm-card__preview-rail">
                  <i :style="{ width: `${hoveredPreview[video.video_id].pct}%` }"></i>
                  <em v-for="ch in video.chapters || []" :key="ch.id" :style="{ left: chapterMarkerLeft(ch, video.duration_ms) }"></em>
                </div>
              </div>

              <span v-if="progressRatioFor(video) > 0" class="pf-comm-card__progress" aria-hidden="true">
                <i :style="{ width: `${progressRatioFor(video)}%` }"></i>
              </span>
            </div>
            <button
              type="button"
              class="pf-ui-watchlater-btn"
              :class="{ 'is-saved': favoritedIds.has(video.video_id) }"
              :title="favoritedIds.has(video.video_id) ? '已加入收藏/稍后再看' : '加入稍后再看'"
              aria-label="稍后再看"
              @click.stop="toggleReaction(video, 'FAVORITE')"
            >
              <Icon :name="favoritedIds.has(video.video_id) ? 'check' : 'clock'" :size="13" />
            </button>
          </div>

          <div class="pf-ui-feed-card__body">
            <button type="button" class="pf-comm-card__title" @click="openWorkbench(video)">{{ video.title }}</button>
            <div class="pf-ui-feed-card__meta">
              <button
                type="button"
                class="pf-author-chip pf-ui-author-link"
                :title="`查看 ${video.author_name || 'UP主'} 的个人空间`"
                @click.stop="emit('open-space', video.owner_id)"
              >
                <span class="pf-ui-up-tag">UP</span>
                <span class="pf-author-name">{{ video.author_name || `创作者 #${video.owner_id}` }}</span>
              </button>
              <span v-if="video.created_at" class="pf-ui-feed-card__date pf-tabular">· {{ formatShortDate(video.created_at) }}</span>
              <button type="button" class="pf-ui-feed-card__cnum pf-tabular" :data-card-comment-count="video.video_id" title="查看并参与本课讨论" @click.stop="openVideo(video); scrollToComments()">{{ formatCount(video.comment_count || 0) }}评</button>
            </div>
            <div class="pf-ui-feed-card__bar">
              <button
                type="button"
                class="pf-ui-mini-act pf-tabular"
                :class="{ 'is-active': likedIds.has(video.video_id), 'is-popping': poppingKeys.has(`LIKE:${video.video_id}`) }"
                :data-like-btn="video.video_id"
                @click.stop="toggleReaction(video, 'LIKE')"
              >
                <Icon name="heart" :size="12" />{{ video.like_count || 0 }}
              </button>
              <button
                type="button"
                class="pf-ui-mini-act pf-tabular"
                :class="{ 'is-active': favoritedIds.has(video.video_id), 'is-popping': poppingKeys.has(`FAVORITE:${video.video_id}`) }"
                :data-fav-btn="video.video_id"
                @click.stop="toggleReaction(video, 'FAVORITE')"
              >
                <Icon name="bookmark" :size="12" />{{ video.favorite_count || 0 }}
              </button>
              <button
                type="button"
                class="pf-ui-mini-act"
                :data-follow-btn="video.owner_id"
                @click.stop="toggleFollow(video)"
              >
                {{ followedAuthors.has(video.owner_id) ? '已关注' : '+关注' }}
              </button>
              <button type="button" class="pf-ui-mini-act is-study" :data-study-video="video.video_id" @click.stop="openWorkbench(video)">
                {{ resumeMs(video) ? '续看' : '播放' }}
              </button>
            </div>
          </div>
        </article>
      </div>

      <div v-if="hasMore" class="pf-load-more">
        <button type="button" class="btn btn-ghost btn-sm" :disabled="loading" @click="loadFeed(true)">加载更多作品</button>
      </div>
    </div>

    <!-- 5. 视图 B：单列沉浸播放流（保留 PitayaFlow 特色） -->
    <section
      v-else-if="viewMode === 'immersive' && immersiveVideo"
      class="pf-immersive-shell"
      aria-label="沉浸播放信息流"
      data-immersive-feed
    >
      <div class="pf-immersive-header">
        <span class="pf-badge pf-badge--brand pf-tabular" data-immersive-counter>
          第 {{ immersiveIndex + 1 }} / {{ videos.length }} 件作品
        </span>
        <span class="pf-kbd-hint">
          <kbd>↑</kbd><kbd>↓</kbd> 快速切课
        </span>
        <div class="pf-immersive-nav">
          <button type="button" class="btn btn-sm" :disabled="videos.length <= 1" aria-label="上一节课" data-immersive-prev @click="stepImmersive(-1)">
            <Icon name="chevron-up" :size="15" />上一课
          </button>
          <button type="button" class="btn btn-sm" :disabled="videos.length <= 1" aria-label="下一节课" data-immersive-next @click="stepImmersive(1)">
            <Icon name="chevron-down" :size="15" />下一课
          </button>
        </div>
      </div>

      <article
        :key="immersiveVideo.video_id"
        class="pf-immersive-card"
        :class="[`is-theme-${coverMetaFor(immersiveVideo).theme}`, `is-slide-${immersiveSlideDir}`]"
        :data-immersive-video="immersiveVideo.video_id"
      >
        <div class="pf-immersive-stage">
          <AudioCover v-if="immersiveVideo.media_kind === 'MP3' && !immersiveVideo.cover_url" :seed="immersiveVideo.video_id || immersiveVideo.title" />
          <CoverImage
            v-else
            ref="immersiveCoverRef"
            :key="immersiveVideo.video_id"
            class="pf-immersive-stage__cover"
            :src="immersiveVideo.cover_url || ''"
            :srcset="immersiveVideo.cover_srcset || ''"
            :sizes="HERO_COVER_SIZES"
            :alt="immersiveVideo.title"
            loading="eager"
            img-class="pf-immersive-stage__img"
            :show-retry="false"
            :show-fallback="false"
            :cache-bust-on-retry="false"
            @state-change="onImmersiveCoverState"
          />
          <div class="pf-immersive-stage__copy">
            <div class="pf-immersive-top">
              <span class="pf-hero-pill">{{ immersiveVideo.channel_name || '精选学习' }}</span>
              <span class="pf-hero-kicker pf-tabular">{{ coverMetaFor(immersiveVideo).tag }}</span>
              <span class="pf-hero-stat pf-tabular">{{ formatDuration(immersiveVideo.duration_ms || 0) }}</span>
            </div>
            <h2 class="pf-immersive-title" data-immersive-title>{{ immersiveVideo.title }}</h2>
            <div v-if="immersiveCoverState.state === 'error'" class="pf-inline-actions" role="status">
              <span>封面加载失败</span>
              <button type="button" class="btn btn-sm" data-immersive-cover-retry :disabled="immersiveCoverState.retryCount >= 2" @click="immersiveCoverRef?.retry?.()">重新加载封面</button>
            </div>
            <p class="pf-immersive-subtitle">{{ coverMetaFor(immersiveVideo).headline }} · {{ formatCount(immersiveVideo.play_count || 0) }} 播放 · {{ formatCount(immersiveVideo.danmu_count || 0) }} 弹幕</p>
            <ul v-if="immersiveVideo.chapters?.length" class="pf-immersive-chapters">
              <li v-for="ch in immersiveVideo.chapters" :key="ch.id">
                <button type="button" class="pf-immersive-chapter-jump" @click="openWorkbench({...immersiveVideo, resume_ms: ch.start_ms || 0, start_ms: ch.start_ms || 0})">
                  <code class="pf-tabular">{{ formatStamp(ch.start_ms || 0) }}</code>
                  <div><strong>{{ ch.title }}</strong><p>{{ ch.summary }}</p></div>
                </button>
              </li>
            </ul>
            <div class="pf-immersive-foot">
              <div class="pf-hero-author">
                <span class="pf-avatar-badge" :class="`is-theme-${coverMetaFor(immersiveVideo).theme}`" aria-hidden="true">{{ authorMonogram(immersiveVideo) }}</span>
                <strong>{{ immersiveVideo.author_name || `创作者 #${immersiveVideo.owner_id}` }}</strong>
                <button type="button" class="pf-hero-ghost-btn" :data-follow-btn="immersiveVideo.owner_id" @click="toggleFollow(immersiveVideo)">
                  {{ followedAuthors.has(immersiveVideo.owner_id) ? '已关注' : '+ 关注作者' }}
                </button>
              </div>
            </div>
          </div>

          <aside class="pf-immersive-rail" aria-label="课程快捷互动">
            <button type="button" class="pf-immersive-action pf-tabular" :class="{ 'is-active': likedIds.has(immersiveVideo.video_id), 'is-popping': poppingKeys.has(`LIKE:${immersiveVideo.video_id}`) }" data-immersive-like @click="toggleReaction(immersiveVideo, 'LIKE')">
              <span class="pf-immersive-action__circle"><Icon name="heart" :size="19" /></span>
              <span>{{ formatCount(immersiveVideo.like_count || 0) }}</span>
            </button>
            <button type="button" class="pf-immersive-action pf-tabular" :class="{ 'is-active': favoritedIds.has(immersiveVideo.video_id), 'is-popping': poppingKeys.has(`FAVORITE:${immersiveVideo.video_id}`) }" data-immersive-fav @click="toggleReaction(immersiveVideo, 'FAVORITE')">
              <span class="pf-immersive-action__circle"><Icon name="bookmark" :size="19" /></span>
              <span>{{ formatCount(immersiveVideo.favorite_count || 0) }}</span>
            </button>
            <button type="button" class="pf-immersive-action pf-tabular" data-immersive-comments @click="openVideo(immersiveVideo); scrollToComments()">
              <span class="pf-immersive-action__circle"><Icon name="message" :size="19" /></span>
              <span>{{ formatCount(immersiveVideo.comment_count || 0) }}</span>
            </button>
            <button type="button" class="pf-immersive-action is-primary" data-immersive-study @click="openWorkbench(immersiveVideo)">
              <span class="pf-immersive-action__circle"><Icon name="split" :size="19" /></span>
              <span>双栏精读</span>
            </button>
          </aside>
        </div>
      </article>
    </section>

    <!-- 6. 下方双栏探索区：左(当前选中课程讨论区) · 右(本周高能学习榜 + 最近学习记录) -->
    <div v-if="selectedVideo || trendingVideos.length || historyItems.length" class="pf-ui-lower-shelf">
      <section v-if="selectedVideo" ref="detailSectionRef" class="panel pf-community-detail">
        <div class="panel-head">
          <div>
            <h2>{{ selectedVideo.title }}</h2>
            <p class="muted">{{ selectedVideo.author_name }} · {{ selectedVideo.channel_name || '学习社区' }} · {{ formatDuration(selectedVideo.duration_ms || 0) }}</p>
          </div>
          <div class="panel-actions">
            <button type="button" class="btn btn-primary btn-sm" data-open-workbench-btn @click="openWorkbench(selectedVideo)">
              <Icon name="split" :size="15" />{{ resumeMs(selectedVideo) ? '从 ' + formatDuration(resumeMs(selectedVideo)) + ' 继续学习' : '打开播放器' }}
            </button>
          </div>
        </div>

        <CommentThread
            :next-cursor="commentCursor"
            @load-more="loadMoreComments"
            @load-replies="loadReplies"
          :key="selectedVideo.video_id + '-' + selectedVideo.source_version"
          :comments="comments"
          :total-active="totalActiveComments"
          :busy="commentBusy"
          :can-post="Boolean(token || demoMode)"
          :can-pin="demoMode || (viewerId !== null && String(viewerId) === String(selectedVideo.owner_id))"
          :video-owner-id="selectedVideo.owner_id"
          :max-ms="selectedVideo.duration_ms || undefined"
          :sort="commentSort"
          @submit="onPostComment"
          @edit="onEditComment"
          @delete="onDeleteComment"
          @toggle-pin="onTogglePin"
          @sort-change="onCommentSortChange"
          @toggle-like="onToggleCommentLike"
          @seek="onCommentSeek"
          @auth-required="requireSignedIn"
        />
      </section>

      <aside class="pf-community-side" aria-label="热门榜与学习观看历史">
        <section v-if="trendingVideos.length" class="panel panel-compact pf-ui-trending-card" data-community-trending>
          <div class="panel-head">
            <div class="panel-title">
              <span class="panel-icon pf-ui-trending-icon"><Icon name="flame" /></span>
              <div>
                <h3>本周高能学习榜</h3>
                <p class="muted">按播放与弹幕互动热度排序</p>
              </div>
            </div>
          </div>
          <ol class="pf-ui-trending-list">
            <li v-for="(item, idx) in trendingVideos.slice(0, 6)" :key="item.video_id" class="pf-ui-trending-item">
              <button type="button" class="pf-ui-trending-btn" @click="openWorkbench(item)">
                <span class="pf-ui-rank-badge pf-tabular" :class="`is-rank-${idx + 1}`">{{ idx + 1 }}</span>
                <span v-if="idx === 0" class="pf-ui-trending-hero">
                  <span class="pf-ui-trending-thumb">
                    <CoverImage
                      :src="item.cover_url || ''"
                      :srcset="item.cover_srcset || ''"
                      sizes="74px"
                      :alt="item.title"
                      :width="148"
                      :height="88"
                      loading="lazy"
                      :show-retry="false"
                      fallback-label="TOP 1"
                      :compact-fallback="true"
                    />
                  </span>
                  <span class="pf-ui-trending-copy">
                    <strong>{{ item.title }}</strong>
                    <small class="pf-tabular">{{ formatCount(item.play_count || 0) }} 播放 · {{ formatCount(item.danmu_count || 0) }} 弹幕</small>
                  </span>
                </span>
                <span v-else class="pf-ui-trending-copy">
                  <strong>{{ item.title }}</strong>
                  <small class="pf-tabular">{{ formatCount(item.play_count || 0) }} 播放 · {{ formatCount(item.danmu_count || 0) }} 弹幕</small>
                </span>
              </button>
            </li>
          </ol>
        </section>

        <section class="panel panel-compact">
          <div class="panel-head">
            <div class="panel-title">
              <span class="panel-icon"><Icon name="clock" /></span>
              <div>
                <h3>最近学习记录</h3>
                <p class="muted">{{ demoMode ? '仅展示示例进度' : (token ? `共 ${historyItems.length} 条播放记录` : '登录后同步观看进度') }}</p>
              </div>
            </div>
          </div>

          <p v-if="historyError" class="muted" role="alert">{{ historyError }}</p>
          <p v-else-if="!historyItems.length" class="muted">暂无观看历史记录。</p>
          <template v-else>
            <ul class="pf-history-list">
              <li v-for="entry in visibleHistoryItems" :key="entry.video_id" class="pf-history-item">
                <div class="pf-history-item__top">
                  <strong>{{ availableHistory(entry) ? entry.title : '原课程已更新或下架' }}</strong>
                  <span v-if="availableHistory(entry)" class="pf-badge" :class="entry.completed ? 'pf-badge--ok' : 'pf-badge--neutral'">
                    {{ entry.completed ? '已学完' : '学习中' }}
                  </span>
                </div>
                <div class="pf-bar-track" aria-hidden="true">
                  <span class="pf-bar-fill" :style="{ width: `${entry.duration_ms ? Math.min(100, Math.round((entry.position_ms / entry.duration_ms) * 100)) : 0}%` }"></span>
                </div>
                <div class="history-action">
                  <small class="muted pf-tabular">{{ formatDuration(entry.position_ms || 0) }} / {{ formatDuration(entry.duration_ms || 0) }}</small>
                  <button
                    v-if="availableHistory(entry)"
                    type="button"
                    class="pf-link-btn"
                    :data-resume-video="entry.video_id"
                    @click="openWorkbench(entry)"
                  >{{ resumeMs(entry) ? '继续学习' : '从头播放' }}</button>
                </div>
              </li>
            </ul>
            <button v-if="historyItems.length > 5" type="button" class="btn btn-ghost btn-sm pf-ui-history-more" @click="showAllHistory = !showAllHistory">
              {{ showAllHistory ? '收起历史' : `展开全部 ${historyItems.length} 条记录` }}
            </button>
          </template>
        </section>
      </aside>
    </div>
  </section>
</template>

<style scoped>
.pf-immersive-stage__cover {
  position: absolute;
  inset: 0;
  pointer-events: none;
}
.pf-comm-card__video-preview {
  position: absolute;
  inset: 0;
  width: 100%;
  height: 100%;
  object-fit: cover;
  z-index: 1;
  pointer-events: none;
}
.pf-comm-card__preview-badge {
  position: absolute;
  left: 0.55rem;
  top: 0.55rem;
  z-index: 2;
  padding: 0.15rem 0.38rem;
  border-radius: 999px;
  background: rgba(12, 18, 28, 0.72);
  color: #fff;
  font-size: 0.68rem;
  pointer-events: none;
}

.history-action {
  display: flex;
  align-items: center;
  justify-content: space-between;
  flex-wrap: wrap;
  gap: 0.5rem;
}
.history-action .pf-link-btn {
  padding-block: 0.3rem;
  font-weight: 600;
}
.pf-auth-guidance {
  background: var(--info-100);
  border: 1px solid var(--info-500);
  color: var(--info-700);
  border-radius: var(--radius-8);
  padding: var(--sp-3) var(--sp-4);
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: var(--sp-3);
}
</style>

<style src="./discovery.css"></style>
