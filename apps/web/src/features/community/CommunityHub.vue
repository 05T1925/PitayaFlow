<script setup>
import {computed, onBeforeUnmount, onMounted, ref, watch} from 'vue';
import Icon from '../../Icon.vue';
import CommentThread from './CommentThread.vue';
import {formatCount, formatDuration, formatStamp} from '../../lib/format.js';
import {apiJson} from '../shared/apiClient.js';
import {createDemoState} from '../demo/demoData.js';

const props = defineProps({
  token: { type: String, default: '' },
  demoMode: { type: Boolean, default: false },
  initialQuery: { type: String, default: '' },
});

const emit = defineEmits(['open-workbench', 'open-space']);

const demoState = createDemoState();
const channels = ref([]);
const activeChannel = ref('');
const sortBy = ref('latest'); // 'latest' | 'hot' | 'plays' | 'danmu'
const searchQuery = ref(props.initialQuery || '');
const viewMode = ref('grid'); // 'grid' | 'immersive'
const videos = ref([]);
const trendingVideos = ref([]);
const showAllHistory = ref(false);
const hasMore = ref(false);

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
const poppingKeys = ref(new Set());
const comments = ref([]);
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
};

const historyMap = computed(() => {
  const map = new Map();
  for (const item of historyItems.value) {
    if (item?.video_id) map.set(item.video_id, item);
  }
  return map;
});

const heroCandidates = computed(() => videos.value.slice(0, 4));
const heroVideo = computed(() => {
  const list = heroCandidates.value;
  if (!list.length) return null;
  return list[Math.min(heroIndex.value, list.length - 1)] || list[0];
});

const immersiveVideo = computed(() => {
  if (!videos.value.length) return null;
  const idx = Math.max(0, Math.min(immersiveIndex.value, videos.value.length - 1));
  return videos.value[idx] || videos.value[0];
});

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

function onCoverMouseMove(video, event) {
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
  hoveredPreview.value = {
    ...hoveredPreview.value,
    [video.video_id]: { pct, targetMs, chapter: activeChapter || chapters[0] || null },
  };
}

function onCoverMouseLeave(video) {
  if (!hoveredPreview.value[video.video_id]) return;
  const next = { ...hoveredPreview.value };
  delete next[video.video_id];
  hoveredPreview.value = next;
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
  return entry && !entry.completed && entry.position_ms < entry.duration_ms ? entry.position_ms : 0;
}

function requireSignedIn(message) {
  errorText.value = '';
  authPrompt.value = message;
}

function openWorkbench(video) {
  if (!props.demoMode && !props.token) {
    requireSignedIn('播放课程视频与进入双栏精读需要先登录工作区，也可开启「免登录体验」浏览完整示例课程。');
    return;
  }
  authPrompt.value = '';
  emit('open-workbench', { ...video, resume_ms: resumeMs(video) });
}

function countCommentTree(list) {
  return (list || []).reduce((acc, c) => acc + 1 + (c.replies?.length || 0), 0);
}

const filteredDemoVideos = computed(() => {
  const q = searchQuery.value.trim().toLowerCase();
  const filtered = demoState.videos.filter(v => {
    if (activeChannel.value && v.channel_slug !== activeChannel.value) return false;
    return !q || v.title.toLowerCase().includes(q) || String(v.channel_name || '').toLowerCase().includes(q);
  });
  const list = [...filtered];
  if (sortBy.value === 'plays') {
    list.sort((a, b) => (Number(b.play_count) || 0) - (Number(a.play_count) || 0));
  } else if (sortBy.value === 'danmu') {
    list.sort((a, b) => (Number(b.danmu_count) || 0) - (Number(a.danmu_count) || 0));
  } else if (sortBy.value === 'hot') {
    list.sort((a, b) => ((Number(b.play_count) || 0) + (Number(b.danmu_count) || 0) * 3)
      - ((Number(a.play_count) || 0) + (Number(a.danmu_count) || 0) * 3));
  }
  return list;
});

const visibleHistoryItems = computed(() =>
  showAllHistory.value ? historyItems.value : historyItems.value.slice(0, 5),
);

function selectSort(mode) {
  if (sortBy.value === mode) return;
  sortBy.value = mode;
  void loadFeed(false);
}

async function loadTrending() {
  if (props.demoMode) {
    trendingVideos.value = [...demoState.videos]
      .sort((a, b) => ((Number(b.play_count) || 0) + (Number(b.danmu_count) || 0) * 3)
        - ((Number(a.play_count) || 0) + (Number(a.danmu_count) || 0) * 3))
      .slice(0, 6);
    return;
  }
  try {
    const res = await apiJson('/community/trending?limit=8', { token: props.token });
    trendingVideos.value = Array.isArray(res?.items) ? res.items : [];
  } catch {
    trendingVideos.value = [];
  }
}

async function loadChannels() {
  if (props.demoMode) {
    channels.value = demoState.channels;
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
  if (!append) {
    ++commentsRequest;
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
      videos.value = filteredDemoVideos.value;
      const nextLiked = new Set(likedIds.value);
      const nextFav = new Set(favoritedIds.value);
      const nextFollow = new Set(followedAuthors.value);
      for (const v of demoState.videos) {
        if (v.liked) nextLiked.add(v.video_id);
        if (v.favorited) nextFav.add(v.video_id);
        if (v.following) nextFollow.add(v.owner_id);
        v.comment_count = countCommentTree(v.comments);
      }
      likedIds.value = nextLiked;
      favoritedIds.value = nextFav;
      followedAuthors.value = nextFollow;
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
    if (append && nextCursor.value && sortBy.value === 'latest') {
      params.set('beforeCreatedAt', nextCursor.value.createdAt);
      params.set('beforeId', nextCursor.value.id);
    }
    const qs = params.toString() ? `?${params.toString()}` : '';
    const page = await apiJson(`/community/feed${qs}`, { token: props.token });
    if (request !== feedRequest) return;
    const incoming = Array.isArray(page?.items) ? page.items : [];
    videos.value = append ? [...videos.value, ...incoming] : incoming;

    // 消费后端 viewer_liked / viewer_favorited / viewer_following 实现刷新持久化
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
    nextCursor.value = page?.has_more && page?.next_before_created_at && page?.next_before_id
      ? { createdAt: page.next_before_created_at, id: page.next_before_id }
      : null;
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
    historyItems.value = demoState.history.map(entry => ({
      ...entry,
      source_version: demoState.videos.find(video => video.video_id === entry.video_id)?.source_version,
    }));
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
  const rotated = [...videos.value.slice(2), ...videos.value.slice(0, 2)];
  videos.value = rotated;
  heroIndex.value = 0;
}

function clearSearchQuery() {
  if (!searchQuery.value) return;
  searchQuery.value = '';
  void loadFeed(false);
}

async function openVideo(video, explicitSort = null) {
  const request = ++commentsRequest;
  selectedVideo.value = video;
  const idx = videos.value.findIndex(v => v.video_id === video.video_id);
  if (idx >= 0) immersiveIndex.value = idx;
  comments.value = [];
  totalActiveComments.value = 0;
  if (props.demoMode) {
    const found = demoState.videos.find(v => v.video_id === video.video_id);
    const base = [...(found?.comments || [])];
    if ((explicitSort || commentSort.value) === 'hot') {
      base.sort((a, b) => (Number(b.like_count) || 0) - (Number(a.like_count) || 0));
    }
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
    const next = new Set(setRef.value);
    if (active) next.delete(video.video_id);
    else next.add(video.video_id);
    setRef.value = next;
    video[field] = Math.max(0, (Number(video[field]) || 0) + (active ? -1 : 1));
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
    const next = new Set(followedAuthors.value);
    if (following) next.delete(ownerId);
    else next.add(ownerId);
    followedAuthors.value = next;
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

async function onPostComment({ body, parentId, replyToUserId, replyToUsername }) {
  if (!selectedVideo.value) return;
  if (!props.demoMode && !props.token) {
    requireSignedIn('请先登录工作区后再发表评论或回复讨论；也可以开启「免登录体验」试玩示例评论区。');
    return;
  }
  commentBusy.value = true;
  errorText.value = '';
  try {
    if (props.demoMode) {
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
      const demoVideo = demoState.videos.find(v => v.video_id === selectedVideo.value.video_id);
      if (demoVideo) demoVideo.comments = comments.value;
      const total = countCommentTree(comments.value);
      totalActiveComments.value = total;
      selectedVideo.value.comment_count = total;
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
  } catch (err) {
    errorText.value = String(err?.message || err);
  } finally {
    commentBusy.value = false;
  }
}

async function onDeleteComment(commentId) {
  if (!selectedVideo.value) return;
  if (props.demoMode) {
    const nextComments = [];
    for (const node of comments.value) {
      if (node.comment_id === commentId) {
        continue;
      }
      const nextReplies = (node.replies || []).filter(r => r.comment_id !== commentId);
      nextComments.push({
        ...node,
        replies: nextReplies,
        reply_count: nextReplies.length,
      });
    }
    comments.value = nextComments;
    const demoVideo = demoState.videos.find(v => v.video_id === selectedVideo.value.video_id);
    if (demoVideo) demoVideo.comments = nextComments;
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

function selectChannel(slug) {
  activeChannel.value = slug;
  void loadFeed(false);
}

function setViewMode(mode) {
  viewMode.value = mode;
  if (mode === 'immersive' && immersiveVideo.value && selectedVideo.value?.video_id !== immersiveVideo.value.video_id) {
    void openVideo(immersiveVideo.value);
  }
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

onMounted(async () => {
  window.addEventListener('keydown', onWindowKeydown);
  await Promise.all([loadChannels(), loadFeed(false), loadTrending(), loadHistory()]);
});

onBeforeUnmount(() => {
  window.removeEventListener('keydown', onWindowKeydown);
  for (const timer of popTimers.values()) clearTimeout(timer);
  popTimers.clear();
});
</script>

<template>
  <section class="pf-community" aria-label="学习社区" data-community-hub>
    <!-- B站式顶部分区栏 + 网格/沉浸视图切换（全站搜索已提升至顶部统一搜索栏） -->
    <div class="pf-community-toolbar bili-channel-strip">
      <nav class="pf-channel-bar" aria-label="求学求职频道">
        <button
          type="button"
          class="pf-chip-btn"
          :class="{ 'is-active': activeChannel === '' }"
          @click="selectChannel('')"
        >
          全部频道
        </button>
        <button
          v-for="ch in channels"
          :key="ch.slug"
          type="button"
          class="pf-chip-btn"
          :class="{ 'is-active': activeChannel === ch.slug }"
          :data-channel-slug="ch.slug"
          @click="selectChannel(ch.slug)"
        >
          {{ ch.name }}
        </button>
      </nav>

      <div class="bili-toolbar-right">
        <div class="bili-sort-pills" role="group" aria-label="排序方式" data-community-sort>
          <button
            v-for="opt in SORT_OPTIONS"
            :key="opt.id"
            type="button"
            class="bili-sort-pill"
            :class="{ 'is-active': sortBy === opt.id }"
            :data-sort-mode="opt.id"
            @click="selectSort(opt.id)"
          >
            {{ opt.label }}
          </button>
        </div>
        <span v-if="searchQuery.trim()" class="bili-active-query-pill" data-active-query-pill>
          <span>关键词：{{ searchQuery.trim() }}</span>
          <button type="button" aria-label="清除搜索筛选" @click="clearSearchQuery">×</button>
        </span>
        <button
          type="button"
          class="bili-shuffle-btn"
          :class="{ 'is-spinning': shuffleSpinning }"
          :disabled="videos.length <= 1"
          data-community-shuffle
          @click="shuffleFeed"
        >
          <Icon name="refresh" :size="14" /><span>换一换</span>
        </button>
        <div class="pf-view-switch" role="tablist" aria-label="课程浏览视图" data-community-view-switch>
          <button
            type="button"
            role="tab"
            class="pf-view-switch__btn"
            :class="{ 'is-active': viewMode === 'grid' }"
            :aria-selected="viewMode === 'grid' ? 'true' : 'false'"
            data-view-mode="grid"
            @click="setViewMode('grid')"
          >
            <Icon name="grid" :size="14" />网格广场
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
            <Icon name="film" :size="14" />沉浸刷课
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

    <!-- 精选推荐头图横幅卡（仅网格视图展示） -->
    <section
      v-if="viewMode === 'grid' && heroVideo"
      class="pf-hero-banner"
      :class="`is-theme-${coverMetaFor(heroVideo).theme}`"
      aria-label="精选推荐课程"
      data-community-hero
    >
      <div class="pf-hero-stage">
        <img
          v-if="heroVideo.cover_url"
          :src="heroVideo.cover_url"
          :alt="heroVideo.title"
          class="pf-hero-stage__img"
        />
        <svg
          v-else
          class="pf-hero-stage__art"
          viewBox="0 0 640 360"
          preserveAspectRatio="xMidYMid slice"
          aria-hidden="true"
        >
          <defs>
            <pattern :id="`hero-grid-${heroVideo.video_id}`" width="28" height="28" patternUnits="userSpaceOnUse">
              <path d="M 28 0 L 0 0 0 28" fill="none" stroke="var(--cover-grid)" stroke-width="1" />
            </pattern>
          </defs>
          <rect width="640" height="360" :fill="`url(#hero-grid-${heroVideo.video_id})`" />
          <circle cx="510" cy="110" r="130" fill="var(--cover-sys-accent)" opacity="0.16" />
          <circle cx="430" cy="250" r="92" fill="var(--cover-sys-sub)" opacity="0.14" />
          <line x1="390" y1="120" x2="510" y2="85" stroke="var(--cover-sys-sub)" stroke-width="2" stroke-dasharray="6 4" opacity="0.65" />
          <line x1="390" y1="120" x2="480" y2="215" stroke="var(--cover-sys-accent)" stroke-width="2" opacity="0.7" />
          <line x1="510" y1="85" x2="570" y2="175" stroke="var(--cover-ink)" stroke-width="1.5" opacity="0.35" />
          <circle cx="390" cy="120" r="11" fill="var(--cover-sys-accent)" />
          <circle cx="510" cy="85" r="8" fill="var(--cover-sys-sub)" />
          <circle cx="480" cy="215" r="9" fill="var(--cover-sys-sub)" opacity="0.85" />
          <circle cx="570" cy="175" r="6" fill="var(--cover-ink)" opacity="0.7" />
        </svg>

        <div class="pf-hero-content">
          <div class="pf-hero-meta-row">
            <span class="pf-hero-pill">{{ heroVideo.channel_name || '精选公开课' }}</span>
            <span class="pf-hero-kicker pf-tabular">{{ coverMetaFor(heroVideo).tag }}</span>
            <span class="pf-hero-stat pf-tabular">{{ formatDuration(heroVideo.duration_ms || 0) }}</span>
          </div>

          <h2 class="pf-hero-title">{{ heroVideo.title }}</h2>

          <div class="pf-hero-author">
            <span class="pf-avatar-badge" :class="`is-theme-${coverMetaFor(heroVideo).theme}`" aria-hidden="true">
              {{ authorMonogram(heroVideo) }}
            </span>
            <strong>{{ heroVideo.author_name || `创作者 #${heroVideo.owner_id}` }}</strong>
            <span class="pf-hero-dot">·</span>
            <span class="pf-tabular">{{ formatCount(heroVideo.play_count || 0) }} 播放</span>
            <span class="pf-hero-dot">·</span>
            <span class="pf-tabular">{{ formatCount(heroVideo.danmu_count || 0) }} 弹幕</span>
          </div>

          <ul v-if="heroVideo.chapters?.length" class="pf-hero-chapters">
            <li v-for="ch in heroVideo.chapters.slice(0, 2)" :key="ch.id">
              <code class="pf-tabular">{{ formatStamp(ch.start_ms || 0) }}</code>
              <span>{{ ch.title }}</span>
            </li>
          </ul>

          <div class="pf-hero-actions">
            <button
              type="button"
              class="btn btn-primary btn-sm"
              data-hero-study-btn
              @click="openWorkbench(heroVideo)"
            >
              <Icon name="play" :size="14" />{{ resumeMs(heroVideo) ? `从 ${formatDuration(resumeMs(heroVideo))} 立即精读` : '立即精读' }}
            </button>
            <button
              type="button"
              class="pf-hero-ghost-btn"
              @click="openVideo(heroVideo); scrollToComments()"
            >
              <Icon name="message" :size="14" />查看讨论 ({{ formatCount(heroVideo.comment_count || 0) }})
            </button>
          </div>
        </div>
      </div>

      <div v-if="heroCandidates.length > 1" class="pf-hero-rail" role="tablist" aria-label="切换精选课程">
        <header class="pf-hero-rail__head">
          <span>精选焦点</span>
          <small class="pf-tabular">{{ heroIndex + 1 }} / {{ heroCandidates.length }}</small>
        </header>
        <button
          v-for="(item, idx) in heroCandidates"
          :key="item.video_id"
          type="button"
          role="tab"
          class="pf-hero-rail__item"
          :class="{ 'is-active': heroIndex === idx }"
          :aria-selected="heroIndex === idx ? 'true' : 'false'"
          :data-hero-pick="item.video_id"
          @click="heroIndex = idx; openVideo(item)"
        >
          <span class="pf-hero-rail__ch">{{ item.channel_name || '精选' }}</span>
          <strong class="pf-hero-rail__title">{{ item.title }}</strong>
          <small class="pf-tabular">{{ formatCount(item.play_count || 0) }} 播放 · {{ formatDuration(item.duration_ms || 0) }}</small>
        </button>
      </div>
    </section>

    <div class="pf-community-layout">
      <div class="pf-community-main">
        <div v-if="loading && !videos.length" class="bili-skeleton-grid" role="status" aria-label="正在载入课程">
          <div v-for="n in 4" :key="`sk-${n}`" class="bili-skeleton-card">
            <div class="bili-skeleton-box bili-skeleton-cover"></div>
            <div class="bili-skeleton-box bili-skeleton-line"></div>
            <div class="bili-skeleton-box bili-skeleton-line is-short"></div>
          </div>
        </div>
        <div v-else-if="!videos.length && !errorText" class="empty">
          <strong>当前频道暂无已发布课程视频</strong>
          <p>切换频道、清空搜索词，或开启「免登录体验」浏览完整示例课程。</p>
        </div>

        <!-- 视图 A：高密度 3 列网格广场 -->
        <div v-else-if="viewMode === 'grid'" class="pf-community-grid" data-community-grid>
          <article
            v-for="video in videos"
            :key="video.video_id"
            class="pf-comm-card"
            :class="{ 'is-selected': selectedVideo?.video_id === video.video_id }"
            :data-community-video="video.video_id"
          >
            <div
              class="pf-comm-card__cover"
              :class="[`is-theme-${coverMetaFor(video).theme}`, { 'is-previewing': Boolean(hoveredPreview[video.video_id]) }]"
              @click="openVideo(video)"
              @mousemove="onCoverMouseMove(video, $event)"
              @mouseleave="onCoverMouseLeave(video)"
            >
              <img
                v-if="video.cover_url"
                :src="video.cover_url"
                :alt="video.title"
                class="pf-comm-card__img"
                loading="lazy"
              />
              <svg
                v-else
                class="pf-comm-card__art"
                viewBox="0 0 320 180"
                preserveAspectRatio="xMidYMid slice"
                aria-hidden="true"
              >
                <defs>
                  <pattern :id="`grid-${video.video_id}`" width="24" height="24" patternUnits="userSpaceOnUse">
                    <path d="M 24 0 L 0 0 0 24" fill="none" stroke="var(--cover-grid)" stroke-width="1" />
                  </pattern>
                </defs>
                <rect width="320" height="180" :fill="`url(#grid-${video.video_id})`" />
                <!-- 系统设计：分布式共识节点拓扑 -->
                <g v-if="coverMetaFor(video).theme === 'sys'">
                  <circle cx="238" cy="54" r="56" fill="var(--cover-sys-accent)" opacity="0.16" />
                  <circle cx="76" cy="146" r="46" fill="var(--cover-sys-sub)" opacity="0.14" />
                  <line x1="176" y1="62" x2="246" y2="48" stroke="var(--cover-sys-sub)" stroke-width="1.6" stroke-dasharray="4 3" opacity="0.7" />
                  <line x1="176" y1="62" x2="232" y2="112" stroke="var(--cover-sys-accent)" stroke-width="1.6" opacity="0.75" />
                  <line x1="246" y1="48" x2="282" y2="96" stroke="var(--cover-sys-sub)" stroke-width="1.4" opacity="0.55" />
                  <circle cx="176" cy="62" r="9" fill="var(--cover-sys-accent)" />
                  <circle cx="246" cy="48" r="6" fill="var(--cover-sys-sub)" />
                  <circle cx="232" cy="112" r="7" fill="var(--cover-sys-sub)" opacity="0.9" />
                  <circle cx="282" cy="96" r="5" fill="var(--cover-ink)" opacity="0.75" />
                </g>
                <!-- 后端工程：性能吞吐柱状与延迟曲线 -->
                <g v-else-if="coverMetaFor(video).theme === 'be'">
                  <circle cx="250" cy="46" r="54" fill="var(--cover-be-accent)" opacity="0.15" />
                  <rect x="176" y="96" width="14" height="44" rx="4" fill="var(--cover-be-accent)" opacity="0.5" />
                  <rect x="198" y="74" width="14" height="66" rx="4" fill="var(--cover-be-accent)" opacity="0.72" />
                  <rect x="220" y="56" width="14" height="84" rx="4" fill="var(--cover-be-accent)" opacity="0.9" />
                  <rect x="242" y="82" width="14" height="58" rx="4" fill="var(--cover-be-sub)" opacity="0.82" />
                  <rect x="264" y="66" width="14" height="74" rx="4" fill="var(--cover-be-accent)" opacity="0.65" />
                  <path d="M168 112 Q204 62 238 80 T296 46" fill="none" stroke="var(--cover-be-sub)" stroke-width="2.2" />
                </g>
                <!-- AI 工程：上下文环与证据链节点 -->
                <g v-else-if="coverMetaFor(video).theme === 'ai'">
                  <circle cx="244" cy="86" r="52" fill="none" stroke="var(--cover-ai-accent)" stroke-width="10" stroke-dasharray="92 240" opacity="0.85" />
                  <circle cx="244" cy="86" r="52" fill="none" stroke="var(--cover-ai-sub)" stroke-width="10" stroke-dasharray="64 260" stroke-dashoffset="-100" opacity="0.85" />
                  <circle cx="244" cy="86" r="30" fill="var(--cover-ai-accent)" opacity="0.16" />
                  <rect x="156" y="44" width="46" height="10" rx="5" fill="var(--cover-ai-sub)" opacity="0.65" />
                  <rect x="156" y="62" width="32" height="8" rx="4" fill="var(--cover-ai-accent)" opacity="0.55" />
                </g>
                <!-- 算法精讲：最短路加权有向图 -->
                <g v-else-if="coverMetaFor(video).theme === 'algo'">
                  <circle cx="236" cy="76" r="54" fill="var(--cover-algo-accent)" opacity="0.14" />
                  <path d="M162 114 L208 58 L266 72 L292 124" fill="none" stroke="var(--cover-algo-accent)" stroke-width="2.4" />
                  <path d="M162 114 L224 126 L266 72" fill="none" stroke="var(--cover-algo-sub)" stroke-width="1.5" stroke-dasharray="4 3" opacity="0.7" />
                  <circle cx="162" cy="114" r="7" fill="var(--cover-algo-accent)" />
                  <circle cx="208" cy="58" r="8" fill="var(--cover-algo-sub)" />
                  <circle cx="266" cy="72" r="9" fill="var(--cover-algo-accent)" />
                  <circle cx="224" cy="126" r="5" fill="var(--cover-ink)" opacity="0.75" />
                  <circle cx="292" cy="124" r="6" fill="var(--cover-algo-sub)" />
                </g>
                <!-- 前端工程：浏览器渲染合成层叠片 -->
                <g v-else-if="coverMetaFor(video).theme === 'fe'">
                  <circle cx="244" cy="64" r="50" fill="var(--cover-fe-accent)" opacity="0.14" />
                  <rect x="172" y="92" width="112" height="44" rx="8" fill="var(--cover-fe-sub)" opacity="0.28" stroke="var(--cover-fe-sub)" stroke-width="1.4" />
                  <rect x="184" y="70" width="112" height="44" rx="8" fill="var(--cover-fe-accent)" opacity="0.34" stroke="var(--cover-fe-accent)" stroke-width="1.5" />
                  <rect x="196" y="48" width="102" height="40" rx="8" fill="var(--cover-card-glass)" stroke="var(--cover-ink)" stroke-width="1.2" opacity="0.85" />
                  <line x1="210" y1="64" x2="262" y2="64" stroke="var(--cover-fe-accent)" stroke-width="3" stroke-linecap="round" />
                  <line x1="210" y1="74" x2="244" y2="74" stroke="var(--cover-fe-sub)" stroke-width="2.4" stroke-linecap="round" />
                </g>
                <!-- 面试复盘：声波频谱与 STAR 锚点 -->
                <g v-else>
                  <circle cx="246" cy="54" r="50" fill="var(--cover-iv-accent)" opacity="0.16" />
                  <rect x="172" y="84" width="6" height="28" rx="3" fill="var(--cover-iv-accent)" opacity="0.65" />
                  <rect x="184" y="66" width="6" height="54" rx="3" fill="var(--cover-iv-sub)" opacity="0.85" />
                  <rect x="196" y="76" width="6" height="38" rx="3" fill="var(--cover-iv-accent)" opacity="0.75" />
                  <rect x="208" y="54" width="6" height="70" rx="3" fill="var(--cover-iv-accent)" />
                  <rect x="220" y="70" width="6" height="44" rx="3" fill="var(--cover-iv-sub)" opacity="0.8" />
                  <rect x="232" y="60" width="6" height="60" rx="3" fill="var(--cover-iv-accent)" opacity="0.9" />
                  <rect x="244" y="78" width="6" height="36" rx="3" fill="var(--cover-iv-sub)" opacity="0.7" />
                  <rect x="256" y="64" width="6" height="52" rx="3" fill="var(--cover-iv-accent)" opacity="0.85" />
                  <rect x="268" y="82" width="6" height="28" rx="3" fill="var(--cover-iv-sub)" opacity="0.65" />
                </g>
              </svg>

              <div v-if="!video.cover_url" class="pf-comm-card__motif">
                <span class="pf-comm-card__kicker">{{ coverMetaFor(video).tag }}</span>
                <strong class="pf-comm-card__headline">{{ coverMetaFor(video).headline }}</strong>
              </div>

              <span class="pf-comm-card__channel">{{ video.channel_name || '精选学习' }}</span>

              <!-- 封面底部状态角标：播放量 / 弹幕数 / 时长 -->
              <div class="pf-comm-card__overlay-meta pf-tabular">
                <span class="pf-comm-card__metric">{{ formatCount(video.play_count || 0) }} 播放</span>
                <span class="pf-comm-card__metric">{{ formatCount(video.danmu_count || 0) }} 弹幕</span>
                <span class="pf-comm-card__dur">{{ formatDuration(video.duration_ms || 0) }}</span>
              </div>

              <!-- 悬停动态高亮章节时间点预览条 -->
              <div
                v-if="hoveredPreview[video.video_id]"
                class="pf-comm-card__preview"
                aria-hidden="true"
              >
                <span v-if="hoveredPreview[video.video_id].chapter" class="pf-comm-card__preview-tip">
                  <code class="pf-tabular">{{ formatStamp(hoveredPreview[video.video_id].chapter.start_ms || 0) }}</code>
                  {{ hoveredPreview[video.video_id].chapter.title }}
                </span>
                <div class="pf-comm-card__preview-rail">
                  <i :style="{ width: `${hoveredPreview[video.video_id].pct}%` }"></i>
                  <em
                    v-for="ch in video.chapters || []"
                    :key="ch.id"
                    :style="{ left: chapterMarkerLeft(ch, video.duration_ms) }"
                  ></em>
                </div>
              </div>

              <span
                v-if="progressRatioFor(video) > 0"
                class="pf-comm-card__progress"
                aria-hidden="true"
              >
                <i :style="{ width: `${progressRatioFor(video)}%` }"></i>
              </span>
            </div>

            <div class="pf-comm-card__body">
              <button type="button" class="pf-comm-card__title" @click="openVideo(video)">{{ video.title }}</button>
              <div class="pf-comm-card__author">
                <button
                  type="button"
                  class="pf-author-chip bili-author-link"
                  :title="`查看 ${video.author_name || 'UP主'} 的个人空间`"
                  @click.stop="emit('open-space', video.owner_id)"
                >
                  <span class="bili-up-tag">UP</span>
                  <span class="pf-author-name">{{ video.author_name || `创作者 #${video.owner_id}` }}</span>
                </button>
                <button
                  type="button"
                  class="pf-link-btn"
                  :data-follow-btn="video.owner_id"
                  @click="toggleFollow(video)"
                >
                  {{ followedAuthors.has(video.owner_id) ? '已关注' : '+ 关注' }}
                </button>
              </div>
              <div class="pf-comm-card__stats pf-tabular">
                <span :data-card-comment-count="video.video_id">{{ formatCount(video.comment_count || 0) }} 评论</span>
                <span>{{ video.channel_name || '技术精选' }}</span>
              </div>
              <div class="pf-comm-card__actions">
                <button
                  type="button"
                  class="pf-comm-act pf-tabular"
                  :class="{ 'is-active': likedIds.has(video.video_id), 'is-popping': poppingKeys.has(`LIKE:${video.video_id}`) }"
                  :data-like-btn="video.video_id"
                  @click="toggleReaction(video, 'LIKE')"
                >
                  <Icon name="heart" :size="13" /><span>赞 {{ video.like_count || 0 }}</span>
                </button>
                <button
                  type="button"
                  class="pf-comm-act pf-tabular"
                  :class="{ 'is-active': favoritedIds.has(video.video_id), 'is-popping': poppingKeys.has(`FAVORITE:${video.video_id}`) }"
                  :data-fav-btn="video.video_id"
                  @click="toggleReaction(video, 'FAVORITE')"
                >
                  <Icon name="bookmark" :size="13" /><span>收藏 {{ video.favorite_count || 0 }}</span>
                </button>
                <button type="button" class="pf-comm-act" :data-study-video="video.video_id" @click="openWorkbench(video)">
                  <Icon name="play" :size="13" /><span>{{ resumeMs(video) ? '继续学习' : '开始学习' }}</span>
                </button>
              </div>
            </div>
          </article>
        </div>

        <!-- 视图 B：单列沉浸刷课流 -->
        <section
          v-else-if="viewMode === 'immersive' && immersiveVideo"
          class="pf-immersive-shell"
          aria-label="沉浸刷课信息流"
          data-immersive-feed
        >
          <div class="pf-immersive-header">
            <span class="pf-badge pf-badge--brand pf-tabular" data-immersive-counter>
              第 {{ immersiveIndex + 1 }} / {{ videos.length }} 课
            </span>
            <span class="pf-kbd-hint">
              <kbd>↑</kbd><kbd>↓</kbd> 快速切课
            </span>
            <div class="pf-immersive-nav">
              <button
                type="button"
                class="btn btn-sm"
                :disabled="videos.length <= 1"
                aria-label="上一节课"
                data-immersive-prev
                @click="stepImmersive(-1)"
              >
                <Icon name="chevron-up" :size="15" />上一课
              </button>
              <button
                type="button"
                class="btn btn-sm"
                :disabled="videos.length <= 1"
                aria-label="下一节课"
                data-immersive-next
                @click="stepImmersive(1)"
              >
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
              <img
                v-if="immersiveVideo.cover_url"
                :src="immersiveVideo.cover_url"
                :alt="immersiveVideo.title"
                class="pf-immersive-stage__img"
              />
              <div class="pf-immersive-stage__copy">
                <div class="pf-immersive-top">
                  <span class="pf-hero-pill">{{ immersiveVideo.channel_name || '精选学习' }}</span>
                  <span class="pf-hero-kicker pf-tabular">{{ coverMetaFor(immersiveVideo).tag }}</span>
                  <span class="pf-hero-stat pf-tabular">{{ formatDuration(immersiveVideo.duration_ms || 0) }}</span>
                </div>

                <h2 class="pf-immersive-title" data-immersive-title>{{ immersiveVideo.title }}</h2>
                <p class="pf-immersive-subtitle">{{ coverMetaFor(immersiveVideo).headline }} · {{ formatCount(immersiveVideo.play_count || 0) }} 播放 · {{ formatCount(immersiveVideo.danmu_count || 0) }} 弹幕</p>

                <ul v-if="immersiveVideo.chapters?.length" class="pf-immersive-chapters">
                  <li v-for="ch in immersiveVideo.chapters" :key="ch.id">
                    <code class="pf-tabular">{{ formatStamp(ch.start_ms || 0) }}</code>
                    <div>
                      <strong>{{ ch.title }}</strong>
                      <p>{{ ch.summary }}</p>
                    </div>
                  </li>
                </ul>

                <div class="pf-immersive-foot">
                  <div class="pf-hero-author">
                    <span class="pf-avatar-badge" :class="`is-theme-${coverMetaFor(immersiveVideo).theme}`" aria-hidden="true">
                      {{ authorMonogram(immersiveVideo) }}
                    </span>
                    <strong>{{ immersiveVideo.author_name || `创作者 #${immersiveVideo.owner_id}` }}</strong>
                    <button
                      type="button"
                      class="pf-hero-ghost-btn"
                      :data-follow-btn="immersiveVideo.owner_id"
                      @click="toggleFollow(immersiveVideo)"
                    >
                      {{ followedAuthors.has(immersiveVideo.owner_id) ? '已关注' : '+ 关注作者' }}
                    </button>
                  </div>
                </div>
              </div>

              <!-- 右侧悬浮竖排互动工具条 -->
              <aside class="pf-immersive-rail" aria-label="课程快捷互动">
                <button
                  type="button"
                  class="pf-immersive-action pf-tabular"
                  :class="{ 'is-active': likedIds.has(immersiveVideo.video_id), 'is-popping': poppingKeys.has(`LIKE:${immersiveVideo.video_id}`) }"
                  data-immersive-like
                  @click="toggleReaction(immersiveVideo, 'LIKE')"
                >
                  <span class="pf-immersive-action__circle"><Icon name="heart" :size="19" /></span>
                  <span>{{ formatCount(immersiveVideo.like_count || 0) }}</span>
                </button>

                <button
                  type="button"
                  class="pf-immersive-action pf-tabular"
                  :class="{ 'is-active': favoritedIds.has(immersiveVideo.video_id), 'is-popping': poppingKeys.has(`FAVORITE:${immersiveVideo.video_id}`) }"
                  data-immersive-fav
                  @click="toggleReaction(immersiveVideo, 'FAVORITE')"
                >
                  <span class="pf-immersive-action__circle"><Icon name="bookmark" :size="19" /></span>
                  <span>{{ formatCount(immersiveVideo.favorite_count || 0) }}</span>
                </button>

                <button
                  type="button"
                  class="pf-immersive-action pf-tabular"
                  data-immersive-comments
                  @click="openVideo(immersiveVideo); scrollToComments()"
                >
                  <span class="pf-immersive-action__circle"><Icon name="message" :size="19" /></span>
                  <span>{{ formatCount(immersiveVideo.comment_count || 0) }}</span>
                </button>

                <button
                  type="button"
                  class="pf-immersive-action is-primary"
                  data-immersive-study
                  @click="openWorkbench(immersiveVideo)"
                >
                  <span class="pf-immersive-action__circle"><Icon name="split" :size="19" /></span>
                  <span>双栏精读</span>
                </button>
              </aside>
            </div>
          </article>
        </section>

        <div v-if="hasMore" class="pf-load-more">
          <button type="button" class="btn btn-ghost btn-sm" :disabled="loading" @click="loadFeed(true)">加载更多课程</button>
        </div>

        <section v-if="selectedVideo" ref="detailSectionRef" class="panel pf-community-detail">
          <div class="panel-head">
            <div>
              <h2>{{ selectedVideo.title }}</h2>
              <p class="muted">{{ selectedVideo.author_name }} · {{ selectedVideo.channel_name || '学习社区' }} · {{ formatDuration(selectedVideo.duration_ms || 0) }}</p>
            </div>
            <div class="panel-actions">
              <button type="button" class="btn btn-primary btn-sm" data-open-workbench-btn @click="openWorkbench(selectedVideo)">
                <Icon name="split" :size="15" />{{ resumeMs(selectedVideo) ? '从 ' + formatDuration(resumeMs(selectedVideo)) + ' 继续学习' : '在双栏工作台精读' }}
              </button>
            </div>
          </div>

          <CommentThread
            :key="selectedVideo.video_id + '-' + selectedVideo.source_version"
            :comments="comments"
            :total-active="totalActiveComments"
            :busy="commentBusy"
            :can-post="Boolean(token || demoMode)"
            :video-owner-id="selectedVideo.owner_id"
            :sort="commentSort"
            @submit="onPostComment"
            @delete="onDeleteComment"
            @sort-change="onCommentSortChange"
            @toggle-like="onToggleCommentLike"
            @auth-required="requireSignedIn"
          />
        </section>
      </div>

      <aside class="pf-community-side" aria-label="热门榜与学习观看历史">
        <!-- B站风本周高能学习榜 -->
        <section v-if="trendingVideos.length" class="panel panel-compact bili-trending-card" data-community-trending>
          <div class="panel-head">
            <div class="panel-title">
              <span class="panel-icon bili-trending-icon"><Icon name="flame" /></span>
              <div>
                <h3>本周高能学习榜</h3>
                <p class="muted">按播放与弹幕互动热度排序</p>
              </div>
            </div>
          </div>
          <ol class="bili-trending-list">
            <li v-for="(item, idx) in trendingVideos.slice(0, 6)" :key="item.video_id" class="bili-trending-item">
              <button type="button" class="bili-trending-btn" @click="openWorkbench(item)">
                <span class="bili-rank-badge pf-tabular" :class="`is-rank-${idx + 1}`">{{ idx + 1 }}</span>
                <span v-if="idx === 0" class="bili-trending-hero">
                  <span class="bili-trending-thumb">
                    <img v-if="item.cover_url" :src="item.cover_url" :alt="item.title" loading="lazy" />
                    <span v-else>TOP 1</span>
                  </span>
                  <span class="bili-trending-copy">
                    <strong>{{ item.title }}</strong>
                    <small class="pf-tabular">{{ formatCount(item.play_count || 0) }} 播放 · {{ formatCount(item.danmu_count || 0) }} 弹幕</small>
                  </span>
                </span>
                <span v-else class="bili-trending-copy">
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
                <p class="muted">{{ demoMode ? "仅展示示例进度" : (token ? `共 ${historyItems.length} 条播放记录` : "登录后同步观看进度") }}</p>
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
                  <span
                    class="pf-bar-fill"
                    :style="{ width: `${entry.duration_ms ? Math.min(100, Math.round((entry.position_ms / entry.duration_ms) * 100)) : 0}%` }"
                  ></span>
                </div>
                <div class="history-action">
                  <small class="muted pf-tabular">
                    {{ formatDuration(entry.position_ms || 0) }} / {{ formatDuration(entry.duration_ms || 0) }}
                  </small>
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
            <button
              v-if="historyItems.length > 5"
              type="button"
              class="btn btn-ghost btn-sm bili-history-more"
              @click="showAllHistory = !showAllHistory"
            >
              {{ showAllHistory ? '收起历史' : `展开全部 ${historyItems.length} 条记录` }}
            </button>
          </template>
        </section>
      </aside>
    </div>
  </section>
</template>

<style scoped>
.pf-comm-card__actions .pf-comm-act[data-study-video] {
  flex: 1.3;
  background: var(--brand-50);
  color: var(--brand-600);
  border-color: var(--brand-400);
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
