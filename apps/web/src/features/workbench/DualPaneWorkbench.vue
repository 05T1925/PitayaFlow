<script setup>
import {computed, nextTick, onBeforeUnmount, onMounted, ref, shallowRef, watch} from 'vue';
import {densityBuckets, storyboardFrame} from '../../lib/long-media.js';
import {useUnifiedPlayer} from '../../lib/useUnifiedPlayer.js';
import Icon from '../../Icon.vue';
import TimelineTrack from './TimelineTrack.vue';
import LiveDanmuStage from './LiveDanmuStage.vue';
import KeyframeFilmstrip from './KeyframeFilmstrip.vue';
import CourseStudy from './CourseStudy.vue';
import {rememberDemoPosts} from '../demo/demoInteractions.js';
import {originLabel} from '../../lib/narration.js';
import {useCommentPages} from '../community/useCommentPages.js';
import CommentThread from '../community/CommentThread.vue';
import {apiJson} from '../shared/apiClient.js';
import {formatCount, formatDuration, formatStamp} from '../../lib/format.js';
import {readWorkbenchSource, listDemoGapCards} from './workbenchSource.js';
import {useCoursePlayback} from './useCoursePlayback.js';
import {isQuestionDanmu, useDanmuStream} from '../community/useDanmuStream.js';
import {questionStatusLabel} from '../../lib/answer-status.js';
import {readPracticeDrafts, writePracticeDrafts} from '../../lib/practice-drafts.js';
import {read as readPrefs, update as updatePrefs} from '../../lib/prefs.js';
import {getLoadedDemoModule, loadDemoModule, loadSyntheticMediaEngine} from '../demo/demoLoader.js';
import {buildTimestampShareUrl, copyCaptionCitation, createCaptionReference, findActiveCaption, formatCaptionCitation, formatCaptionMarkdown, formatWebVtt, sortCaptions} from './caption-utils.js';

import {lazyPanel} from '../shared/lazyPanel.js';

// Keep interview and secondary tools off the normal playback path.
const EvidenceDiagnostics = lazyPanel(() => import('./EvidenceDiagnostics.vue'));
const UploadAndImportPanel = lazyPanel(() => import('./UploadAndImportPanel.vue'));
const PracticeDiffPanel = lazyPanel(() => import('./PracticeDiffPanel.vue'));
const GapCourseLinksPanel = lazyPanel(() => import('./GapCourseLinksPanel.vue'));
const MaterialExcerptDrawer = lazyPanel(() => import('./MaterialExcerptDrawer.vue'));
const SpeechFlowRadarPanel = lazyPanel(() => import('./SpeechFlowRadarPanel.vue'));
const AudienceFeedbackPanel = lazyPanel(() => import('./AudienceFeedbackPanel.vue'));

const props = defineProps({
  viewerId: { type: [String, Number], default: null },
  token: { type: String, default: '' },
  demoMode: { type: Boolean, default: false },
  playerReady: { type: Boolean, default: true },
  strictReal: { type: Boolean, default: false },
  mediaList: { type: Array, default: () => [] },
  selectedMedia: { type: Object, default: null },
  selectedVideo: { type: Object, default: null },
  transcript: { type: Object, default: null },
  interviewContext: { type: Object, default: null },
});

const emit = defineEmits([
  'time-change',
  'active-context',
  'open-session',
  'open-course',
  'return-interview',
  'open-library',
  'open-community',
  'open-space',
  'open-assistant',
  'open-trace',
  'imported',
]);

const WAVEFORM_BARS = [28, 46, 62, 38, 78, 92, 54, 42, 84, 68, 36, 72, 95, 60, 48, 80, 64, 40, 88, 74, 52, 66, 44, 58, 82, 48, 34, 62];
const PROGRESS_BARS = [...WAVEFORM_BARS, ...WAVEFORM_BARS.slice().reverse(), ...WAVEFORM_BARS];
const PLAYBACK_RATES = [0.5, 0.75, 1, 1.25, 1.5, 2];

const ROLE_LABELS = {
  INTERVIEWER: '面试官',
  ME: '我',
  UNKNOWN: '待确认',
};
const RELEVANCE_LABELS = { ON_TOPIC: '切题', PARTIALLY_OFF_TOPIC: '部分偏题', OFF_TOPIC: '明显答偏', UNCERTAIN: '待确认' };
const TIER_LABELS = { SOLID: '扎实', NEEDS_DEPTH: '待深入', HIGH_RISK: '高风险', INSUFFICIENT_EVIDENCE: '证据不足' };

const snapshot = ref({});
const refreshTick = ref(0);
const showGaps = ref(false);
const playbackError = ref('');
const history = useCoursePlayback();
const {historyError} = history;
const danmuStream = useDanmuStream();
const danmuQuestionsOnly = ref(false);
const selectedSourceId = ref('');
const activeTab = ref('report'); // 'report' | 'danmu' | 'evidence' | 'import'
const initialPrefs = readPrefs();
const currentMs = ref(12_000);
const playing = ref(false);
const volume = ref(initialPrefs.volume ?? 0.8);
const muted = ref(Boolean(initialPrefs.muted));
const bufferedPct = ref(0);
const widescreen = ref(false);
const shareCopied = ref(false);
const courseLiked = ref(false);
const courseFavorited = ref(false);
const courseFollowing = ref(false);
const courseLikeCount = ref(0);
const courseFavoriteCount = ref(0);
const reactionBusy = ref(false);
const followBusy = ref(false);
const remoteRelatedVideos = ref([]);
const remoteSeries = ref(null);
const seriesDrawerOpen = ref(true);
const dockedChatOpen = ref(false);
const dockedInput = ref('');
const dockedSending = ref(false);
const dockedMessages = ref([]);
const showHotkeyModal = ref(false);
const danmuDrawerOpen = ref(false);
const danmuDrawerQuery = ref('');
const stageCardRef = ref(null);
const danmuStageRef = ref(null);
const playbackRate = ref(Number(initialPrefs.playbackRate) || 1);
const lightsOut = ref(Boolean(initialPrefs.lightsOut));
const openPracticeId = ref(null);
const demoModuleRef = shallowRef(getLoadedDemoModule());
const syntheticSourceKey = ref('');
let liveTracesMod = null;
let liveTracesPromise = null;
function preloadLiveDemoTraces() {
  if (liveTracesMod) return Promise.resolve(liveTracesMod);
  liveTracesPromise ||= import('../trace/liveDemoTraces.js').then(mod => {
    liveTracesMod = mod;
    return mod;
  });
  return liveTracesPromise;
}

// S14: Progress scrubber hover preview + multi-P auto-next + canvas frame snapshot + watch-page comments
const scrubPreview = ref(null); // { pct, ms, chapterTitle }
const autoNextPart = ref(null);
const autoNextSeconds = ref(0);
let autoNextTimer = null;
const capturedFrame = ref(null); // { dataUrl, stamp, ms }
const syntheticStream = shallowRef(null);
const syntheticEngine = shallowRef(null);
const syntheticCanvasHost = ref(null);
const captionEnabled = ref(false);
const captionLanguage = ref('');
const previewForId = ref('');
const unavailableForId = ref('');
const failedSourceUrls = new Set();
const remoteDensity = ref(null);
const observedDuration = ref(null);

const captionNoteDraft = ref('');
const captionCopyNotice = ref('');
const captionTrackUrl = ref('');
const shareFallbackUrl = ref('');
const captionSourceVersion = ref(null);
const mediaFallbackToSynthetic = ref(false);
const danmuViewMode = ref('live');
const commentsSection = ref(null);
function jumpToComments() {
  commentsSection.value?.focus({preventScroll: true});
  commentsSection.value?.scrollIntoView({block: 'start'});
}
const watchComments = ref([]);
const {nextCursor: commentCursor, resetPages: resetCommentPages, loadMore: loadMoreComments, loadReplies} =
  useCommentPages({comments: watchComments, token: () => props.token, onError: message => { playbackError.value = message; }});
const watchCommentsTotal = ref(0);
const watchCommentSort = ref('hot');
const watchCommentBusy = ref(false);
const watchAuthPrompt = ref('');

async function ensureDemoModule() {
  if (!demoModuleRef.value) {
    demoModuleRef.value = getLoadedDemoModule() || await loadDemoModule();
  }
  return demoModuleRef.value;
}

function shouldUseSyntheticMedia(source) {
  if (source?.kind === 'VIDEO' && source.mediaKind === 'MP3') return false;
  return Boolean(source && (!source.playbackUrl || mediaFallbackToSynthetic.value === source.id));
}

function destroySyntheticMedia() {
  syntheticEngine.value?.destroy?.();
  syntheticEngine.value = null;
  syntheticStream.value = null;
  syntheticSourceKey.value = '';
}

async function ensureSyntheticMedia(source = currentSource.value) {
  if (!shouldUseSyntheticMedia(source)) {
    destroySyntheticMedia();
    return null;
  }
  const key = sourceKey.value;
  if (syntheticEngine.value && syntheticSourceKey.value === key) return syntheticEngine.value;
  destroySyntheticMedia();
  const mod = await loadSyntheticMediaEngine();
  const create = mod?.createSyntheticMediaEngine || mod?.default;
  if (typeof create !== 'function') return null;
  const title = String(source.title || 'PitayaFlow 学习演示');
  const lower = title.toLowerCase();
  const theme = lower.includes('音频') || lower.includes('波形') ? 'audio'
    : lower.includes('数据') || lower.includes('流') ? 'data'
      : lower.includes('架构') || lower.includes('系统') ? 'architecture' : 'code';
  const engine = create({
    durationMs: source.duration_ms,
    title,
    theme,
    chapters: source.chapters || [],
    segments: source.segments || [],
    interviewMode: source.kind === 'INTERVIEW',
    onTime: ms => {
      if (sourceKey.value !== key) return;
      currentMs.value = ms;
      emit('time-change', ms);
    },
  });
  if (sourceKey.value !== key) {
    engine?.destroy?.();
    return null;
  }
  syntheticEngine.value = engine;
  syntheticSourceKey.value = key;
  syntheticStream.value = engine?.stream || null;
  if (!syntheticStream.value && engine?.canvas) {
    void nextTick(() => {
      const host = syntheticCanvasHost.value;
      if (host && !host.contains(engine.canvas)) host.replaceChildren(engine.canvas);
    });
  }
  engine?.setTime?.(currentMs.value);
  engine?.setRate?.(playbackRate.value);
  engine?.setVolume?.(volume.value);
  engine?.setMuted?.(muted.value);
  return engine;
}

const drawerDanmuItems = computed(() => {
  const list = danmuStream.items.value || [];
  const q = danmuDrawerQuery.value.trim().toLowerCase();
  if (!q) return list.slice(0, 60);
  return list.filter(it => String(it?.text || '').toLowerCase().includes(q)).slice(0, 60);
});

function toggleLightsOut() {
  lightsOut.value = !lightsOut.value;
  updatePrefs({ lightsOut: lightsOut.value });
}

function onScrubberMouseMove(event) {
  const rect = event.currentTarget?.getBoundingClientRect?.();
  if (!rect || rect.width <= 0) return;
  const pct = Math.max(0, Math.min(100, ((event.clientX - rect.left) / rect.width) * 100));
  const duration = Math.max(1_000, Number(currentSource.value?.duration_ms) || 1_000);
  const ms = Math.round((pct / 100) * duration);
  const chapters = currentSource.value?.chapters || [];
  let chTitle = '';
  for (const ch of chapters) {
    if (ms >= (ch.start_ms || 0)) chTitle = ch.title || '';
  }
  scrubPreview.value = { pct, ms, chapterTitle: chTitle };
}

function onScrubberMouseLeave() {
  scrubPreview.value = null;
}

function chapterDotLeft(ch) {
  const duration = Math.max(1_000, Number(currentSource.value?.duration_ms) || 1_000);
  return `${Math.min(98, Math.max(2, Math.round(((ch.start_ms || 0) / duration) * 100)))}%`;
}

function clearAutoNext() {
  if (autoNextTimer !== null) {
    clearInterval(autoNextTimer);
    autoNextTimer = null;
  }
  autoNextPart.value = null;
  autoNextSeconds.value = 0;
}

function maybeStartAutoNext() {
  clearAutoNext();
  const series = activeSeries.value;
  if (!series?.items?.length || !currentSource.value?.id) return;
  const idx = series.items.findIndex(ep => ep.video_id === currentSource.value.id);
  if (idx < 0 || idx >= series.items.length - 1) return;
  const nextEp = series.items[idx + 1];
  autoNextPart.value = nextEp;
  autoNextSeconds.value = 5;
  autoNextTimer = setInterval(() => {
    autoNextSeconds.value -= 1;
    if (autoNextSeconds.value <= 0) {
      const target = autoNextPart.value;
      clearAutoNext();
      if (target) selectRelatedVideo(target);
    }
  }, 1000);
}

function captureVideoFrame() {
  const stamp = formatStamp(currentMs.value);
  let dataUrl = '';
  const el = mediaEl.value;
  if (!dataUrl && el && el.tagName === 'VIDEO' && el.videoWidth > 0 && el.videoHeight > 0) {
    try {
      const canvas = document.createElement('canvas');
      canvas.width = el.videoWidth;
      canvas.height = Math.round((el.videoHeight / el.videoWidth) * canvas.width);
      const ctx = canvas.getContext('2d');
      ctx?.drawImage(el, 0, 0, canvas.width, canvas.height);
      dataUrl = canvas.toDataURL('image/png');
    } catch {
      dataUrl = '';
    }
  }
  if (!dataUrl && syntheticEngine.value) {
    dataUrl = syntheticEngine.value.capturePngDataUrl?.() || '';
  }
  capturedFrame.value = { dataUrl, stamp, ms: currentMs.value };
}

function failLongOriginal() {
  const source = currentSource.value;
  if (!source?.rawRef?.long_demo || source.rawRef.is_preview) return false;
  unavailableForId.value = source.id;
  stopPlayback();
  if (!source.rawRef.legacy_preview?.playback_url) {
    playbackError.value = '出版方原片暂不可用，可稍后点击重试。';
  }
  return true;
}
function switchToLocalPreview() {
  const source = currentSource.value;
  if (!source?.rawRef?.long_demo || !source.rawRef.legacy_preview?.playback_url) return;
  previewForId.value = source.id;
  unavailableForId.value = source.id;
  playbackError.value = '';
  nextTick(() => mediaEl.value?.load?.());
}
function onStreamSourceError(url) {
  failedSourceUrls.add(url);
  const sources = currentSource.value?.streamSources || [];
  if (sources.length && (sources.at(-1).url === url || sources.every(s => failedSourceUrls.has(s.url)))) failLongOriginal();
}
function retryPlayback() {
  previewForId.value = '';
  unavailableForId.value = '';
  playbackError.value = '';
  failedSourceUrls.clear();
  refreshTick.value++;
  nextTick(() => mediaEl.value?.load?.());
}
function onMediaError(event) {
  if (event.target !== mediaEl.value) return;
  if (failLongOriginal()) return;
  if (currentSource.value?.isReal || props.strictReal) {
    playbackError.value = '真实媒体加载失败，请检查媒体权限或网络后重试。';
    stopPlayback();
    return;
  }
  playbackError.value = '演示媒体加载失败，请重试。';
}

function countTreeComments(list) {
  return (list || []).reduce((acc, c) => acc + 1 + (c.replies?.length || 0), 0);
}

let watchRevision = 0;
function saveWatchDemo(src) {
  const video = src.rawRef?.long_demo ? src.rawRef : getLoadedDemoModule()?.getSharedDemoState().videos.find(v => v.video_id === src.id);
  if (video && currentSource.value?.id === src.id) {
    video.comments = watchComments.value;
    rememberDemoPosts(video);
  }
}
function requireWatchSignIn() {
  if (!currentSource.value?.isReal || props.demoMode || props.token) return false;
  watchAuthPrompt.value = '请先登录，再点赞、收藏、讨论或提问。';
  return true;
}

async function loadWatchComments(videoId, sort = watchCommentSort.value) {
  if (videoId && videoId !== currentSource.value?.id) return;
  const ticket = ++watchRevision;
  resetCommentPages();
  if (!videoId) {
    watchComments.value = [];
    watchCommentsTotal.value = 0;
    return;
  }
  if (props.demoMode || !currentSource.value?.isReal) {
    const mod = await ensureDemoModule();
    if (ticket !== watchRevision) return;
    const demoVideo = currentSource.value?.rawRef?.long_demo ? currentSource.value.rawRef : (mod.getSharedDemoState().videos || []).find(v => v.video_id === videoId);
    const base = [...(demoVideo?.comments || [])];
    if (sort === 'hot') base.sort((a, b) => Number(Boolean(b.is_pinned)) - Number(Boolean(a.is_pinned)) || (Number(b.like_count) || 0) - (Number(a.like_count) || 0));
    watchComments.value = base;
    watchCommentsTotal.value = countTreeComments(base);
    return;
  }
  try {
    const res = await apiJson(`/community/videos/${encodeURIComponent(videoId)}/comments?sort=${encodeURIComponent(sort)}`, { token: props.token });
    if (ticket !== watchRevision) return;
    if (res?.source_version !== undefined && res.source_version !== currentSource.value?.source_version) throw new Error('作品已更新，请刷新讨论。');
    resetCommentPages(res);
    watchComments.value = Array.isArray(res?.items) ? res.items : [];
    watchCommentsTotal.value = Number(res?.total_active ?? countTreeComments(watchComments.value));
  } catch (error) {
    if (ticket !== watchRevision) return;
    playbackError.value = String(error?.message || error);
    watchComments.value = [];
    watchCommentsTotal.value = 0;
  }
}

async function onWatchPostComment({ body, parentId, replyToUserId, replyToUsername, onSuccess }) {
  if (requireWatchSignIn()) return;
  const src = currentSource.value;
  if (!src || src.kind !== 'VIDEO') return;
  watchCommentBusy.value = true;
  try {
    if (props.demoMode || !src.isReal) {
      const mod = await ensureDemoModule();
      if (src.id !== currentSource.value?.id) return;
      const cid = `cm-w-${Date.now()}`;
      const created = {
        comment_id: cid, video_id: src.id, author_id: 999, author_name: '当前学习者',
        parent_id: parentId || null, root_id: parentId || cid,
        reply_to_user_id: replyToUserId || null, reply_to_username: replyToUsername || null,
        body, like_count: 0, status: 'ACTIVE', can_delete: true, can_edit: true,
        created_at: new Date().toISOString(), replies: [],
      };
      if (parentId) {
        const root = watchComments.value.find(c => c.comment_id === parentId);
        if (root) root.replies = [...(root.replies || []), created];
      } else {
        watchComments.value = [created, ...watchComments.value];
      }
      const demoVideo = src.rawRef?.long_demo ? src.rawRef : (mod.getSharedDemoState().videos || []).find(v => v.video_id === src.id);
      if (demoVideo) { demoVideo.comments = watchComments.value; rememberDemoPosts(demoVideo); }
      watchCommentsTotal.value = countTreeComments(watchComments.value);
      onSuccess?.();
      return;
    }
    await apiJson(`/community/videos/${encodeURIComponent(src.id)}/comments`, {
      token: props.token, method: 'POST',
      body: { body, source_version: src.source_version || 1, parent_id: parentId || null, reply_to_user_id: replyToUserId || null },
    });
    await loadWatchComments(src.id, watchCommentSort.value);
    onSuccess?.();
  } catch (err) {
    playbackError.value = String(err?.message || err);
  } finally {
    watchCommentBusy.value = false;
  }
}

async function onWatchTogglePin(comment) {
  if (requireWatchSignIn()) return;
  const src = currentSource.value;
  if (!src || src.kind !== 'VIDEO' || !comment?.comment_id) return;
  if (props.demoMode || !src.isReal) {
    const nextPinned = !comment.is_pinned;
    watchComments.value = watchComments.value.map(node => ({
      ...node,
      is_pinned: node.comment_id === comment.comment_id ? nextPinned : false,
    }));
    saveWatchDemo(src);
    return;
  }
  watchCommentBusy.value = true;
  try {
    await apiJson(`/community/videos/${encodeURIComponent(src.id)}/comments/${encodeURIComponent(comment.comment_id)}/pin`, {
      token: props.token,
      method: comment.is_pinned ? 'DELETE' : 'PUT',
    });
    await loadWatchComments(src.id, watchCommentSort.value);
  } catch (err) {
    playbackError.value = String(err?.message || err);
  } finally {
    watchCommentBusy.value = false;
  }
}

async function onWatchEditComment({ commentId, body }) {
  if (requireWatchSignIn()) return;
  const src = currentSource.value;
  if (!src || !commentId) return;
  watchCommentBusy.value = true;
  try {
    if (props.demoMode || !src.isReal) {
      const nowIso = new Date().toISOString();
      for (const node of watchComments.value) {
        if (node.comment_id === commentId) { node.body = body; node.edited_at = nowIso; }
        for (const rep of node.replies || []) {
          if (rep.comment_id === commentId) { rep.body = body; rep.edited_at = nowIso; }
        }
      }
      saveWatchDemo(src);
      return;
    }
    await apiJson(`/community/comments/${encodeURIComponent(commentId)}`, {
      token: props.token, method: 'PATCH', body: { body },
    });
    await loadWatchComments(src.id, watchCommentSort.value);
  } catch (error) {
    if (currentSource.value?.id === src.id) playbackError.value = String(error?.message || error);
  } finally {
    watchCommentBusy.value = false;
  }
}

async function onWatchDeleteComment(commentId) {
  if (requireWatchSignIn()) return;
  const src = currentSource.value;
  if (!src || !commentId) return;
  if (props.demoMode || !src.isReal) {
    watchComments.value = watchComments.value.filter(n => n.comment_id !== commentId).map(n => ({
      ...n, replies: (n.replies || []).filter(r => r.comment_id !== commentId),
    }));
    watchCommentsTotal.value = countTreeComments(watchComments.value);
    saveWatchDemo(src);
    return;
  }
  try {
    await apiJson(`/community/comments/${encodeURIComponent(commentId)}`, { token: props.token, method: 'DELETE' });
    await loadWatchComments(src.id, watchCommentSort.value);
  } catch (error) {
    if (currentSource.value?.id === src.id) playbackError.value = String(error?.message || error);
  }
}

async function onWatchToggleCommentLike(comment) {
  if (requireWatchSignIn()) return;
  if (!comment?.comment_id) return;
  const liked = Boolean(comment.viewer_liked);
  if (props.demoMode || !currentSource.value?.isReal) {
    comment.viewer_liked = !liked;
    comment.like_count = Math.max(0, (Number(comment.like_count) || 0) + (liked ? -1 : 1));
    return;
  }
  const id = currentSource.value.id;
  try {
    const res = await apiJson(`/community/comments/${encodeURIComponent(comment.comment_id)}/like`, {
      token: props.token, method: liked ? 'DELETE' : 'POST',
    });
    comment.viewer_liked = Boolean(res?.liked);
    comment.like_count = Number(res?.like_count ?? comment.like_count ?? 0);
  } catch (error) {
    if (currentSource.value?.id === id) playbackError.value = String(error?.message || error);
  }
}

// Static media uses the complete authored set; service mode prefers the versioned server histogram.
const densityIsLocal = computed(() => Boolean(currentSource.value?.isReal && !remoteDensity.value));
const danmuSparklinePoints = computed(() => {
  if (!isCourse.value) return '';
  const source = currentSource.value;
  const counts = remoteDensity.value || densityBuckets(source.isReal ? danmuStream.items.value : source.danmaku, source.duration_ms);
  const max = Math.max(1, ...counts);
  return '0,24 ' + counts.map((count,i) => (i / 59 * 100).toFixed(1) + ',' + (24 - count / max * 20).toFixed(1)).join(' ') + ' 100,24';
});

function toggleMute() {
  muted.value = unifiedPlayer.toggleMute();
  if (mediaEl.value) mediaEl.value.muted = muted.value;
  syntheticEngine.value?.setMuted?.(muted.value);
}

function setVolumeLevel(next) {
  volume.value = unifiedPlayer.setVolume(next);
  muted.value = unifiedPlayer.muted.value;
  if (mediaEl.value) {
    mediaEl.value.volume = volume.value;
    mediaEl.value.muted = muted.value;
  }
  syntheticEngine.value?.setVolume?.(volume.value);
  syntheticEngine.value?.setMuted?.(muted.value);
}

function onMediaProgress(event) {
  const el = event?.target;
  if (!el || !el.duration || !el.buffered?.length) return;
  try {
    const end = el.buffered.end(el.buffered.length - 1);
    bufferedPct.value = Math.min(100, Math.max(0, Math.round((end / el.duration) * 100)));
  } catch {
    // ignore buffered range error
  }
}

async function togglePictureInPicture() {
  const el = mediaEl.value;
  if (!el || typeof document === 'undefined' || !document.pictureInPictureEnabled) return;
  try {
    if (document.pictureInPictureElement) {
      await document.exitPictureInPicture();
    } else if (typeof el.requestPictureInPicture === 'function') {
      await el.requestPictureInPicture();
    }
  } catch {
    // ignore unsupported PiP
  }
}

function toggleFullscreen() {
  const el = stageCardRef.value;
  if (!el || typeof document === 'undefined') return;
  if (document.fullscreenElement) {
    document.exitFullscreen?.().catch?.(() => {});
  } else {
    el.requestFullscreen?.().catch?.(() => {});
  }
}

async function copyShareLink() {
  const source = currentSource.value;
  const url = buildTimestampShareUrl(window.location.href, {
    videoId: source?.kind === 'VIDEO' ? source.id : '',
    mediaId: source?.kind === 'INTERVIEW' ? source.id : '',
    startMs: currentMs.value,
  });
  shareFallbackUrl.value = '';
  try {
    if (!navigator.clipboard?.writeText) throw new Error('clipboard unavailable');
    await navigator.clipboard.writeText(url);
    shareCopied.value = true;
    setTimeout(() => { shareCopied.value = false; }, 1800);
  } catch {
    shareFallbackUrl.value = url;
    shareCopied.value = false;
  }
}

async function toggleCourseReaction(kind) {
  const source = currentSource.value;
  if (!source || source.kind !== 'VIDEO' || reactionBusy.value || requireWatchSignIn()) return;
  const isLike = kind === 'LIKE';
  const current = isLike ? courseLiked.value : courseFavorited.value;
  if (!source.isReal || props.demoMode) {
    const mod = await ensureDemoModule();
    const shared = mod.getSharedDemoState();
    const demoItem = (shared.videos || []).find(v => v.video_id === source.id);
    if (isLike) {
      courseLiked.value = !current;
      courseLikeCount.value = Math.max(0, courseLikeCount.value + (current ? -1 : 1));
      if (demoItem) { demoItem.liked = courseLiked.value; demoItem.like_count = courseLikeCount.value; }
    } else {
      courseFavorited.value = !current;
      courseFavoriteCount.value = Math.max(0, courseFavoriteCount.value + (current ? -1 : 1));
      if (demoItem) { demoItem.favorited = courseFavorited.value; demoItem.favorite_count = courseFavoriteCount.value; }
    }
    return;
  }
  reactionBusy.value = true;
  try {
    const res = await apiJson(`/community/videos/${encodeURIComponent(source.id)}/reactions/${kind}`, {
      token: props.token,
      method: current ? 'DELETE' : 'POST',
    });
    if (isLike) {
      courseLiked.value = Boolean(res?.active);
      if (Number.isFinite(res?.count)) courseLikeCount.value = Number(res.count);
    } else {
      courseFavorited.value = Boolean(res?.active);
      if (Number.isFinite(res?.count)) courseFavoriteCount.value = Number(res.count);
    }
  } catch {
    if (isLike) courseLiked.value = !current;
    else courseFavorited.value = !current;
  } finally {
    reactionBusy.value = false;
  }
}

async function toggleCourseFollow() {
  const source = currentSource.value;
  const ownerId = source?.owner_id;
  if (!ownerId || followBusy.value || requireWatchSignIn()) return;
  if (!source.isReal || props.demoMode) {
    courseFollowing.value = !courseFollowing.value;
    return;
  }
  followBusy.value = true;
  try {
    const res = await apiJson(`/community/users/${encodeURIComponent(ownerId)}/follow`, {
      token: props.token,
      method: courseFollowing.value ? 'DELETE' : 'POST',
    });
    courseFollowing.value = Boolean(res?.following);
  } catch {
    courseFollowing.value = !courseFollowing.value;
  } finally {
    followBusy.value = false;
  }
}

function selectRelatedVideo(item) {
  if (!item) return;
  const vid = item.video_id || item.id;
  if (vid && SOURCES.value.some(s => s.id === vid)) {
    selectSource(vid);
    return;
  }
  if (vid) {
    emit('open-course', {
      video_id: vid,
      video_title: item.title,
      media_kind: item.media_kind,
      duration_ms: item.duration_ms,
      source_version: item.source_version || 1,
      start_ms: 0,
      end_ms: Number(item.duration_ms) || 0,
    });
  }
}

function onPlayerHotkey(e) {
  if (unifiedPlayer.handleKeydown(e)) return;
  const tag = e.target?.tagName;
  if (tag === 'INPUT' || tag === 'TEXTAREA' || tag === 'SELECT' || e.target?.isContentEditable) return;
  if (e.ctrlKey || e.metaKey || e.altKey || !currentSource.value) return;
  if (e.key === 'Escape') {
    if (showHotkeyModal.value) {
      showHotkeyModal.value = false;
      return;
    }
    if (lightsOut.value) {
      toggleLightsOut();
      return;
    }
  }
  if (e.key === '?' || (e.shiftKey && e.key === '/')) {
    e.preventDefault();
    showHotkeyModal.value = !showHotkeyModal.value;
  } else if (e.key >= '0' && e.key <= '9') {
    const pct = Number(e.key) / 10;
    seekTo(Math.round((currentSource.value.duration_ms || 0) * pct));
  } else if (e.key === 'f' || e.key === 'F') {
    toggleFullscreen();
  } else if (e.key === 'd' || e.key === 'D') {
    danmuStageRef.value?.toggleEnabled?.();
  } else if (e.key === 't' || e.key === 'T') {
    widescreen.value = !widescreen.value;
  }
}

onMounted(() => {
  window.addEventListener('keydown', onPlayerHotkey);
  if (props.demoMode) void preloadLiveDemoTraces();
});
const practiceDrafts = ref({});
const demoCoachInput = ref({});
const demoCoachTurns = ref({});
const mediaEl = ref(null);
let tickTimer = null;

function submitDemoFollowUp(question) {
  const answer = String(demoCoachInput.value[question.id] || '').trim();
  if (!answer) return;
  const existing = Array.isArray(demoCoachTurns.value[question.id]) ? demoCoachTurns.value[question.id] : [];
  if (existing.length >= 4) return;
  const turn = existing.length + 1;
  const gap = question.gaps?.[Math.min(turn - 1, Math.max(0, (question.gaps?.length || 1) - 1))] || '补充量化指标与故障边界';
  const nextFollowUp = turn === 1
    ? `结合你刚说的思路，如果流量突增 3 倍且依赖出现超时，如何围绕「${gap}」做兜底与验证？`
    : `第 ${turn} 轮深化：请说明该方案在一致性、吞吐与运维成本上的具体取舍，并指明你亲自验证过的指标。`;
  demoCoachTurns.value = {
    ...demoCoachTurns.value,
    [question.id]: [...existing, { turn, answer, follow_up: nextFollowUp }],
  };
  demoCoachInput.value = { ...demoCoachInput.value, [question.id]: '' };
}

const isRealLoggedIn = computed(() => Boolean(props.token && !props.demoMode));
const mediaMountAllowed = computed(() => Boolean(!currentSource.value?.isReal || currentSource.value.kind === 'VIDEO' || props.playerReady));
const hasNativeMedia = computed(() => Boolean(currentSource.value?.playbackUrl && mediaMountAllowed.value && !syntheticEngine.value));
const hasRealInputs = computed(() =>
  Boolean(props.selectedVideo || props.selectedMedia || (Array.isArray(props.mediaList) && props.mediaList.length > 0)),
);
const useOnlyRealSources = computed(() => !props.demoMode && (props.strictReal || (isRealLoggedIn.value && hasRealInputs.value)));

function mapDemoVideoToSource(video) {
  const chapters = Array.isArray(video.chapters) ? video.chapters : [];
  const captions = Array.isArray(video.captions) ? video.captions : [];
  const segments = Array.isArray(video.segments) && video.segments.length ? video.segments : captions;
  return {
    id: video.video_id,
    kind: 'VIDEO',
    mediaKind: video.media_kind === 'MP3' ? 'MP3' : 'MP4',
    title: video.title,
    description: video.description || video.summary_zh || '',
    subtitle: `${video.author_name || '学习社区'} · ${video.channel_name || '精选课程'}`,
    owner_id: video.owner_id || 201,
    author_name: video.author_name || '学习社区',
    author_bio: video.author_bio || '技术课程与工程实战分享，专注系统架构与面试证据复盘。',
    follower_count: Number(video.follower_count) || 0,
    channel_name: video.channel_name || '精选课程',
    cover_url: video.cover_url || null,
    cover_sprite: video.cover_sprite || null,
    play_count: Number(video.play_count) || 0,
    danmu_count: Number(video.danmu_count) || (video.danmaku?.length || 0),
    like_count: Number(video.like_count) || 0,
    favorite_count: Number(video.favorite_count) || 0,
    created_at: video.created_at || '',
    rawRef: video,
    duration_ms: Number(video.duration_ms) || 0,
    source_version: Number(video.source_version) || 1,
    isReal: false,
    playbackUrl: video.playback_url || null,
    streamSources: video.stream_sources || [],
    captionTracks: video.caption_tracks || [],
    storyboard: video.storyboard || null,
    previewUrl: video.preview_url || video.playback_url || null,
    hasAudio: video.has_audio !== false,
    licenseAttribution: video.license_attribution || '',
    captions,
    chapters,
    keyframes: Array.isArray(video.keyframes) ? video.keyframes : [],
    danmaku: Array.isArray(video.danmaku) ? video.danmaku : [],
    segments,
    questions: [],
    evidence_report: video.evidence_report || null,
  };
}

const narrationOrigins = new Set(['ASR', 'PUBLISHER_ASR', 'COMMUNITY_SUB', 'AUTHOR_FILE', 'LOCAL_ASR', 'MANUAL', 'SYNTHETIC', 'SYNTHETIC_SCRIPT']);
const QUOTABLE_TYPES = new Set(['NARRATION', 'VISUAL']);

// 视频需要保留版本化片段的 origin 和 time_precision，通用转写映射只保留文本与时间。
async function readCourseSegments(source, signal) {
  const namespace = props.token ? '/videos/' : '/public/videos/';
  const path = namespace + encodeURIComponent(source.id) + '/segments?sourceVersion=' + source.source_version;
  const rows = await apiJson(path, {token: props.token, signal});
  const segments = rows.map((row, index) => ({
    segment_id: row.segment_id ?? row.id ?? 'segment-' + (index + 1),
    source_type: row.source_type, origin: row.origin, time_precision: row.time_precision,
    start_ms: Number(row.start_ms ?? row.startMs ?? 0), end_ms: Number(row.end_ms ?? row.endMs ?? 0),
    text: row.text || '', role: row.role,
  }));
  return {segments};
}

function openFullAssistant() {
  const source = currentSource.value;
  if (!source?.id) return;
  if (source.kind === 'VIDEO') {
    if (!Number.isSafeInteger(source.source_version)) return;
    emit('open-assistant', '__FULL__', {
      videoId: source.id,
      sourceVersion: source.source_version,
      playbackMs: Math.max(0, Math.round(currentMs.value)),
      title: source.title,
    });
    return;
  }
  if (source.kind === 'INTERVIEW') {
    emit('open-assistant', '__FULL__', {
      mediaId: source.id,
      playbackMs: Math.max(0, Math.round(currentMs.value)),
      title: source.title,
    });
  }
}

function buildRealVideoSource(video) {
  const cached = snapshot.value.key === `VIDEO:${video.video_id}:${video.source_version}` ? snapshot.value : {};
  const rawSegments = (cached.segments || []).filter(
    segment => QUOTABLE_TYPES.has(segment.source_type) || (!segment.source_type && !segment.origin),
  );
  const captions = rawSegments.filter(segment => segment.source_type === 'NARRATION' && narrationOrigins.has(segment.origin));
  const chapters = rawSegments.map((seg, i) => ({
    id: seg.segment_id,
    title: `片段 ${i + 1}`,
    start_ms: seg.start_ms,
    end_ms: seg.end_ms,
    summary: seg.text,
  }));
  return {
    id: video.video_id,
    kind: 'VIDEO',
    mediaKind: video.media_kind === 'MP3' ? 'MP3' : 'MP4',
    title: video.title || video.video_id,
    subtitle: `${video.author_name || '学习社区'} · ${video.channel_name || (video.media_kind === 'MP3' ? '公开音频' : '公开视频')}`,
    owner_id: video.owner_id || null,
    author_name: video.author_name || '学习社区',
    author_bio: video.author_bio || '学习社区创作者，公开作品与私人面试资料分别管理。',
    follower_count: Number(video.follower_count) || 0,
    channel_name: video.channel_name || (video.media_kind === 'MP3' ? '公开音频' : '公开视频'),
    cover_url: video.cover_url || null,
    play_count: Number(video.play_count) || 0,
    danmu_count: Number(video.danmu_count) || 0,
    like_count: Number(video.like_count) || 0,
    favorite_count: Number(video.favorite_count) || 0,
    created_at: video.created_at || '',
    duration_ms: Number(video.duration_ms) || 0,
    source_version: Number(video.source_version) || 1,
    isReal: true,
    hasAudio: video.has_audio !== false,
    playbackUrl: `/api/v1/videos/${encodeURIComponent(video.video_id)}/play?sourceVersion=${video.source_version}`,
    // Community listings omit status. The versioned public segments request gates the study panel.
    rawRef: {...video, status: video.status ?? 'PUBLISHED'},
    chapters,
    captions,
    keyframes: [],
    danmaku: Array.isArray(video.danmaku) ? video.danmaku : [],
    segments: rawSegments,
    questions: [],
    evidence_report: null,
    loading: Boolean(cached.loading),
    loadError: cached.error || '',
    hasReview: chapters.length > 0,
  };
}

function buildRealMediaSource(mediaItem) {
  const mediaId = mediaItem.media_id;
  const cached = snapshot.value.key === `INTERVIEW:${mediaId}:1` ? snapshot.value : {};
  const segments = cached.segments || [];
  const questions = Array.isArray(cached.questions) ? cached.questions : [];
  const chapters = questions.length
    ? questions.map((q, idx) => ({
        id: q.id || `rq-${idx + 1}`,
        title: `Q${idx + 1} · ${q.title}`,
        start_ms: q.start_ms || 0,
        end_ms: q.end_ms || 0,
        status: q.status,
        summary: q.quote_text || q.advice || '',
      }))
    : segments.slice(0, 10).map((seg, i) => ({
        id: seg.segment_id || `rm-ch-${i + 1}`,
        title: `片段 ${String(i + 1).padStart(2, '0')} · ${ROLE_LABELS[seg.role] || '待确认'}`,
        start_ms: seg.start_ms,
        end_ms: seg.end_ms,
        summary: seg.text,
      }));

  return {
    id: mediaId,
    kind: 'INTERVIEW',
    mediaKind: String(mediaItem.kind || 'WAV').toUpperCase(),
    title: mediaItem.filename || mediaId,
    subtitle: `${String(mediaItem.kind || 'WAV').toUpperCase()} · 私有面试素材`,
    duration_ms: cached.duration || Number(mediaItem.duration_ms) || segments.at(-1)?.end_ms || 0,
    source_version: 1,
    isReal: true,
    playbackUrl: `/api/v1/media/${encodeURIComponent(mediaId)}/play`,
    rawRef: mediaItem,
    chapters,
    segments,
    captions: segments.map(segment => ({
      segment_id: segment.segment_id,
      start_ms: segment.start_ms,
      end_ms: segment.end_ms,
      text: segment.text,
      source_type: segment.source_type === 'MANUAL_NARRATION' ? 'MANUAL_NARRATION' : 'ASR',
    })),
    questions,
    materials: [],
    evidence_report: null,
    loading: Boolean(cached.loading),
    loadError: cached.error || '',
    stale: cached.stale,
    revision: cached.revision,
    reviewTaskId: cached.reviewTaskId,
    allowPracticeStale: Boolean(cached.allowPracticeStale),
  };
}

const SOURCES = computed(() => {
  const list = [];
  const seen = new Set();

  if (useOnlyRealSources.value) {
    if (props.selectedVideo?.video_id && Number.isSafeInteger(props.selectedVideo.source_version) && props.selectedVideo.source_version > 0) {
      seen.add(props.selectedVideo.video_id);
      list.push(buildRealVideoSource(props.selectedVideo));
    }
    if (props.token && props.selectedMedia?.media_id && !seen.has(props.selectedMedia.media_id)) {
      seen.add(props.selectedMedia.media_id);
      list.push(buildRealMediaSource(props.selectedMedia));
    }
    for (const item of props.token ? props.mediaList : []) {
      if (item?.media_id && !seen.has(item.media_id)) {
        seen.add(item.media_id);
        list.push(buildRealMediaSource(item));
      }
    }
    return list;
  }

  // 体验模式或独立单元测试默认样本（惰性加载，严格实态下零引入 demoData 体积）
  const mod = demoModuleRef.value;
  if (!mod) {
    void ensureDemoModule();
    if (props.selectedVideo?.video_id) {
      seen.add(props.selectedVideo.video_id);
      list.push(mapDemoVideoToSource(props.selectedVideo));
    }
    return list;
  }
  const sharedState = mod.getSharedDemoState();
  const sharedVideos = sharedState.videos || [];
  const sharedLongVideos = sharedState.longVideos || [];
  const demoInterview = mod.DEMO_INTERVIEW_SESSION;
  const explicitVideoId = props.selectedVideo?.video_id || selectedSourceId.value || '';
  if (demoInterview && !seen.has(demoInterview.media_id)) {
    seen.add(demoInterview.media_id);
    list.push({
      id: demoInterview.media_id,
      kind: 'INTERVIEW',
      mediaKind: 'MP3',
      title: demoInterview.filename,
      subtitle: 'MP3 · 私有面试素材',
      duration_ms: demoInterview.duration_ms,
      source_version: 1,
      isReal: false,
      playbackUrl: demoInterview.playback_url,
      previewUrl: demoInterview.preview_url,
      hasAudio: true,
      licenseAttribution: demoInterview.license_attribution,
      chapters: demoInterview.chapters,
      segments: demoInterview.segments,
      questions: demoInterview.questions,
      captions: demoInterview.captions || [],
      materials: demoInterview.materials || [],
      evidence_report: demoInterview.evidence_report,
      hasReview: true,
    });
  }
  if (props.selectedVideo?.video_id
    && !sharedLongVideos.some(v => v.video_id === props.selectedVideo.video_id)
    && !sharedVideos.some(v => v.video_id === props.selectedVideo.video_id)) {
    seen.add(props.selectedVideo.video_id);
    list.push(mapDemoVideoToSource(props.selectedVideo));
  }
  if (!seen.has(demoInterview.media_id)) {
    seen.add(demoInterview.media_id);
    list.push({
      id: demoInterview.media_id,
      kind: 'INTERVIEW',
      mediaKind: 'MP3',
      title: demoInterview.filename,
      subtitle: 'MP3 · 合成三人角色技术面试对话 · 含五态逐题复盘与证据核验',
      duration_ms: demoInterview.duration_ms,
      source_version: 1,
      isReal: false,
      playbackUrl: demoInterview.playback_url,
      previewUrl: demoInterview.preview_url,
      hasAudio: true,
      licenseAttribution: demoInterview.license_attribution,
      chapters: demoInterview.chapters,
      segments: demoInterview.segments,
      questions: demoInterview.questions,
      captions: demoInterview.captions || [],
      materials: demoInterview.materials || [],
      evidence_report: demoInterview.evidence_report,
      hasReview: true,
    });
  }
  for (const video of sharedLongVideos) {
    if (!seen.has(video.video_id)) {
      seen.add(video.video_id);
      list.push(mapDemoVideoToSource(video));
    }
  }
  const replacedLegacy = new Set(sharedLongVideos.map(v => v.legacy_demo_id).filter(Boolean));
  for (const video of sharedVideos) {
    if (replacedLegacy.has(video.video_id) && video.video_id !== explicitVideoId) continue;
    if (!seen.has(video.video_id)) {
      seen.add(video.video_id);
      list.push(mapDemoVideoToSource(video));
    }
  }
  return list;
});

const currentSource = computed(() => {
  if (!SOURCES.value.length) return null;
  const found = SOURCES.value.find(item => item.id === selectedSourceId.value);
  let source = found || SOURCES.value[0];
  if (previewForId.value === source.id && source.rawRef?.legacy_preview) {
    const preview = mapDemoVideoToSource({...source.rawRef.legacy_preview, video_id: source.id, source_version: 2});
    preview.title += '（片段预览）';
    preview.rawRef = {...preview.rawRef, long_demo: true, is_preview: true};
    preview.danmaku = preview.danmaku.map(d => ({...d, video_id: source.id, source_version: 2}));
    source = preview;
  }
  const observed = observedDuration.value;
  return observed?.id === source.id && observed.version === source.source_version ? {...source, duration_ms: observed.ms} : source;
});

/**
 * 外部出版方 CDN（如 video.fosdem.org）不返回 Access-Control-Allow-Origin，若加 crossorigin="anonymous"
 * 浏览器会直接阻断视频流并触发降级回退；仅在同源或自部署播放 URL 上保留 anonymous 以支持本地导帧。
 */
const mediaCrossOrigin = computed(() => {
  const source = currentSource.value;
  if (!source) return 'anonymous';
  const urls = source.streamSources?.length
    ? source.streamSources.map(item => String(item?.url || ''))
    : [String(unifiedPlayer.activeSrc.value || source.playbackUrl || '')];
  const origin = typeof window !== 'undefined' ? window.location.origin : '';
  const hasExternalOrigin = urls.some(url => /^https?:\/\//i.test(url) && (!origin || !url.startsWith(origin)));
  return hasExternalOrigin ? undefined : 'anonymous';
});

const mediaInfoLabel = computed(() => {
  const source = currentSource.value;
  if (!source) return '';
  if (source.kind === 'VIDEO' && source.mediaKind === 'MP3') {
    return formatDuration(source.duration_ms || 0) + ' · MP3 音频 · ' + (captionList.value.length ? '有字幕' : '暂无字幕');
  }
  const streams = source.rawRef?.media_streams;
  const size = streams?.video_width && streams?.video_height ? String(streams.video_width) + '×' + String(streams.video_height) : (source.kind === 'VIDEO' ? '视频' : '音频');
  const audioSource = source.rawRef?.audio_source || (source.kind === 'INTERVIEW' && !source.isReal ? 'SYNTHETIC_DEMO_DIALOGUE' : '原片音轨');
  const audio = {
    ORIGINAL_AMBIENT: '环境原声',
    ORIGINAL_SPEECH: '原声演讲',
    ORIGINAL_SOUNDTRACK: '原片配乐',
    SYNTHETIC_DEMO_DIALOGUE: '合成对话',
  }[audioSource] || audioSource;
  const caption = !captionList.value.length ? '暂无字幕' : captionList.value[0]?.origin === 'SCENE_NOTES' ? '画面注记' : '有字幕';
  return formatDuration(source.duration_ms || 0) + ' · ' + size + ' · ' + (source.hasAudio === false ? '无声视频' : audio) + ' · ' + caption;
});

const selectedCaptionTrack = computed(() => currentSource.value?.captionTracks?.find(c => c.lang === captionLanguage.value) || currentSource.value?.captionTracks?.[0]);
// Media duration changes do not replace the evidence. Keep the native WebVTT
// track and its sorted cues until the source captions themselves change.
const sourceCaptions = computed(() => currentSource.value?.captions);
const captionList = computed(() => {
  const track = selectedCaptionTrack.value;
  return sortCaptions(track ? track.cues.map((c,i) => ({...c, segment_id: currentSource.value.id + '-cap-' + i, origin: track.origin})) : sourceCaptions.value || []);
});
// 逐字稿组件在空字幕时回退到 segments。旧版无类型、无出处的片段仅供文本检索和定位。
const studySource = computed(() => {
  const source = currentSource.value;
  if (!source?.isReal || source.kind !== 'VIDEO' || source.captions.length) return source;
  const legacy = source.segments.filter(segment => !segment.source_type && !segment.origin);
  return {...source, segments: legacy};
});
const storyboardPreview = computed(() => storyboardFrame(currentSource.value?.storyboard, scrubPreview.value?.ms || 0));
function storyboardStyle(frame) {
  const base = String(import.meta.env.BASE_URL || '/').replace(/\/?$/, '/');
  return {width: frame.width + 'px', height: frame.height + 'px', backgroundImage: 'url(' + base + 'demo-media-long/' + String(frame.src).replace(/^long\//, '') + ')', backgroundPosition: frame.x + 'px ' + frame.y + 'px'};
}

function captionOrigin(caption) {
  if (selectedCaptionTrack.value) return selectedCaptionTrack.value.label;
  const demoLabels = {
    FOSDEM_OFFICIAL_VTT: '原片字幕',
    OFFICIAL_TRANSCRIPT: '原片文稿',
    SCENE_NOTES: '画面注记',
    PUBLISHER_MACHINE_TRANSCRIPT: '出版方自动字幕',
    PUBLISHER_TRANSCRIPT: '出版方逐字稿',
    COMMUNITY_SUBTITLE: '社区字幕',
    LOCAL_WHISPER_ASR: '本地识别字幕',
    SYNTHETIC_DEMO_DIALOGUE: '合成对话',
  };
  if (demoLabels[caption?.origin]) return demoLabels[caption.origin];
  const mapped = originLabel(caption);
  if (mapped !== '来源待确认') return mapped;
  return caption?.source_type === 'ASR' ? '语音转写' : '字幕';
}
const activeCaption = computed(() => captionEnabled.value ? findActiveCaption(captionList.value, currentMs.value) : null);
const activeCaptionReference = computed(() => createCaptionReference({
  videoId: currentSource.value?.kind === 'VIDEO' ? currentSource.value.id : '',
  mediaId: currentSource.value?.kind === 'INTERVIEW' ? currentSource.value.id : '',
  sourceVersion: currentSource.value?.source_version || 1,
  caption: activeCaption.value,
}));

// Keep WebVTT accessible to the player, with a single visible caption layer controlled by CC.
function prepareTrack(el) {
  if (el?.track && el.track.mode === 'disabled') el.track.mode = 'hidden';
}
function revokeCaptionTrack() {
  if (captionTrackUrl.value) URL.revokeObjectURL(captionTrackUrl.value);
  captionTrackUrl.value = '';
}

watch(captionList, captions => {
  revokeCaptionTrack();
  if (selectedCaptionTrack.value) return;
  if (typeof URL === 'undefined' || typeof Blob === 'undefined' || !captions.length) return;
  captionTrackUrl.value = URL.createObjectURL(new Blob([formatWebVtt(captions)], {type: 'text/vtt;charset=utf-8'}));
}, {immediate: true});

function toggleCaptions() {
  if (!captionList.value.length) return;
  captionEnabled.value = !captionEnabled.value;
  unifiedPlayer.toggleCaptions(captionEnabled.value);
}

watch(captionLanguage, language => unifiedPlayer.setCaptionLanguage(language));

async function copyActiveCaption() {
  if (!activeCaptionReference.value) return;
  const copied = await copyCaptionCitation(activeCaptionReference.value);
  captionCopyNotice.value = copied ? '已复制时间戳字幕' : '复制不可用，请手动选择字幕';
  setTimeout(() => { captionCopyNotice.value = ''; }, 1800);
}

function downloadText(filename, content, type) {
  if (typeof document === 'undefined' || typeof URL === 'undefined') return;
  const url = URL.createObjectURL(new Blob([content], {type}));
  const anchor = document.createElement('a');
  anchor.href = url;
  anchor.download = filename;
  anchor.click();
  URL.revokeObjectURL(url);
}

function exportCaptionsVtt() {
  if (!captionList.value.length) return;
  downloadText('pitayaflow-captions.vtt', formatWebVtt(captionList.value), 'text/vtt;charset=utf-8');
}

function exportCaptionNotes() {
  if (!captionList.value.length) return;
  downloadText('pitayaflow-caption-notes.md', formatCaptionMarkdown(captionList.value, currentSource.value?.title || '字幕引用笔记'), 'text/markdown;charset=utf-8');
}

function saveInterviewNote() {
  if (!currentSource.value || !captionNoteDraft.value.trim()) return;
  try {
    const key = 'pf-interview-notes:' + currentSource.value.id;
    localStorage.setItem(key, captionNoteDraft.value);
    captionCopyNotice.value = '面试本地笔记已保存';
    setTimeout(() => { captionCopyNotice.value = ''; }, 1800);
  } catch {
    captionCopyNotice.value = '当前浏览器无法保存本地笔记';
  }
}

function quoteCaptionToNote() {
  if (!activeCaptionReference.value) return;
  const citation = formatCaptionCitation(activeCaptionReference.value);
  captionNoteDraft.value = captionNoteDraft.value ? `${captionNoteDraft.value}\n${citation}` : citation;
  if (isCourse.value && activeTab.value !== 'report') {
    activeTab.value = 'report';
  }
  captionCopyNotice.value = '已引用到学习笔记';
  setTimeout(() => { captionCopyNotice.value = ''; }, 1800);
}

function quoteCaptionToDanmu() {
  if (!activeCaptionReference.value) return;
  danmuStageRef.value?.setDraftText?.(formatCaptionCitation(activeCaptionReference.value));
}

const currentDraftScope = computed(() => currentSource.value?.id || 'workbench-default');
watch(currentDraftScope, scope => {
  practiceDrafts.value = readPracticeDrafts(scope);
}, { immediate: true });
watch(practiceDrafts, value => {
  writePracticeDrafts(currentDraftScope.value, value);
}, { deep: true });

const progressPct = computed(() => {
  const duration = Math.max(1, Number(currentSource.value?.duration_ms) || 1);
  return Math.min(100, Math.max(0, Math.round((currentMs.value / duration) * 100)));
});

const isCourse = computed(() => currentSource.value?.kind === 'VIDEO');
const publicAudio = computed(() => isCourse.value && currentSource.value?.mediaKind === 'MP3');
// Anonymous viewers have exactly one public source. Keep the picker for
// signed-in users, whose private library may still be loading, and demos.
const singlePublicSource = computed(() => !props.token && isCourse.value && currentSource.value.isReal && SOURCES.value.length === 1);

const relatedLocalCourses = computed(() => {
  if (!isCourse.value) return [];
  if (remoteRelatedVideos.value.length) return remoteRelatedVideos.value;
  const curId = currentSource.value?.id;
  return SOURCES.value.filter(s => s.kind === 'VIDEO' && s.id !== curId).slice(0, 6);
});

/** 当前课程所属多 P 合集（真实态来自 /community/videos/:id/series，体验态来自 DEMO_SERIES）。 */
const activeSeries = computed(() => {
  if (!isCourse.value) return null;
  if (remoteSeries.value?.items?.length) return remoteSeries.value;
  if (!currentSource.value?.isReal || props.demoMode) {
    const mod = demoModuleRef.value;
    if (!mod) return null;
    const curId = currentSource.value?.id;
    const found = mod.DEMO_SERIES.find(s => s.video_ids.includes(curId));
    if (!found) return null;
    const allVids = mod.getSharedDemoState().videos || [];
    const items = found.video_ids
      .map((vid, idx) => {
        const v = allVids.find(entry => entry.video_id === vid);
        if (!v) return null;
        return {
          position: idx + 1,
          video_id: v.video_id,
          title: v.title,
          duration_ms: v.duration_ms,
          source_version: v.source_version,
        };
      })
      .filter(Boolean);
    return items.length > 1 ? { ...found, items } : null;
  }
  return null;
});

/** 私有面试波形条：按真实句段密度与说话角色动态生成 64 根可点击 Seek 的能量柱。 */
const dynamicWaveformBars = computed(() => {
  const segs = currentSource.value?.segments || [];
  const duration = Math.max(1_000, Number(currentSource.value?.duration_ms) || 1_000);
  const count = 64;
  if (!segs.length) return PROGRESS_BARS.slice(0, count).map((h, i) => ({ height: h, ms: Math.round((i / count) * duration), role: 'ME' }));
  return Array.from({ length: count }, (_, idx) => {
    const ms = Math.round(((idx + 0.5) / count) * duration);
    const matched = segs.find(s => ms >= (s.start_ms ?? s.startMs ?? 0) && ms <= (s.end_ms ?? s.endMs ?? 0));
    if (!matched) return { height: 18, ms, role: 'SILENCE' };
    const textLen = String(matched.text || '').length;
    const seed = (idx * 37 + textLen * 13) % 42;
    const height = Math.min(96, Math.max(32, 34 + Math.min(36, Math.round(textLen / 3)) + (seed % 24)));
    return { height, ms, role: matched.role || 'ME' };
  });
});

async function sendDockedPrompt(explicitText = null) {
  const clean = String(explicitText ?? dockedInput.value ?? '').trim();
  if (!clean || dockedSending.value || requireWatchSignIn()) return;
  dockedChatOpen.value = true;
  dockedInput.value = '';
  dockedMessages.value = [...dockedMessages.value, { id: `du-${Date.now()}`, role: 'user', text: clean }];
  dockedSending.value = true;
  const startedAt = typeof performance !== 'undefined' ? performance.now() : Date.now();
  try {
    const src = currentSource.value;
    if (!props.demoMode && props.token && src) {
      const res = await apiJson('/companion/chat', {
        token: props.token,
        method: 'POST',
        body: {
          message: clean,
          video_id: src.kind === 'VIDEO' ? src.id : null,
          source_version: src.kind === 'VIDEO' ? src.source_version : null,
          played_ms: currentMs.value,
          history: dockedMessages.value.slice(-5, -1).map(m => ({ role: m.role, content: m.text })),
          persist: true,
        },
      });
      dockedMessages.value = [...dockedMessages.value, {
        id: `da-${Date.now() + 1}`,
        role: 'assistant',
        text: String(res?.reply || '已检索当前课程上下文。'),
        citations: Array.isArray(res?.citations) ? res.citations.slice(0, 2) : [],
        attemptId: res?.attempt_id || null,
      }];
      return;
    }
    const isDanmu = /弹幕|高能|讨论最多|几条/i.test(clean);
    const chapters = src?.chapters || [];
    const activeChapter = [...chapters].reverse().find(c => currentMs.value >= (c.start_ms || 0)) || chapters[0];
    let reply = '';
    let citations = [];
    if (isDanmu) {
      const dmList = danmuStream.items.value || src?.danmaku || [];
      const dur = Math.max(1, Number(src?.duration_ms) || 1);
      const buckets = densityBuckets(dmList, dur, 20);
      let peakIdx = 0;
      for (let i = 1; i < buckets.length; i += 1) {
        if (buckets[i] > buckets[peakIdx]) peakIdx = i;
      }
      const peakMs = Math.round((peakIdx / 20) * dur);
      const peakChapter = [...chapters].reverse().find(c => peakMs >= (c.start_ms || 0)) || activeChapter;
      const sampleQuotes = dmList
        .filter(d => Math.abs((d.playback_ms || 0) - peakMs) <= dur / 12)
        .slice(0, 2)
        .map(d => `「${String(d.text || '').slice(0, 24)}」`)
        .join('、');
      reply = `《${src?.title || '本课'}》共装填 ${dmList.length} 条弹幕（观众观点，不写入原片事实）。讨论最密集时段在 ${formatStamp(peakMs)}（${peakChapter?.title || '核心段落'}），代表弹幕：${sampleQuotes || '可点击下方时间胶囊跳回查看'}。`;
      citations = [{ start_ms: peakMs, text: peakChapter?.title || '弹幕高能时段' }];
    } else {
      // 在真实逐字稿与章节摘要中检索与提问最相关的证据句段
      const tokens = clean.toLowerCase().match(/[a-z0-9_+.-]{2,}|[\u4e00-\u9fff]{2,}/g) || [];
      const scoredCues = (captionList.value || [])
        .map(cue => {
          const hay = String(cue.text || '').toLowerCase();
          let score = 0;
          for (const t of tokens) if (hay.includes(t)) score += t.length >= 4 ? 3 : 2;
          return { cue, score };
        })
        .filter(entry => entry.score > 0)
        .sort((a, b) => b.score - a.score)
        .slice(0, 3);
      if (scoredCues.length) {
        reply = `在《${src?.title || '本片'}》真实逐字稿中命中 ${scoredCues.length} 处相关原话（当前锚点 ${formatStamp(currentMs.value)}）：${scoredCues.map(s => `[${formatStamp(s.cue.start_ms)}] ${String(s.cue.text).slice(0, 56)}`).join('；')}。点击下方时间胶囊可直达回听。`;
        citations = scoredCues.map(s => ({ start_ms: s.cue.start_ms, text: s.cue.text }));
      } else {
        const nearby = (captionList.value || [])
          .filter(c => Math.abs((c.start_ms || 0) - currentMs.value) <= 35_000)
          .slice(0, 2);
        reply = `已锚定 ${formatStamp(currentMs.value)}《${activeChapter?.title || src?.title || '当前片段'}》：${activeChapter?.summary || src?.description || '建议按问题背景→核心机制→量化取舍三段复盘。'}${nearby.length ? ` 附近原话：「${nearby.map(c => c.text).join(' ').slice(0, 90)}…」` : ''}`;
        citations = [
          ...(activeChapter ? [{ start_ms: activeChapter.start_ms || 0, text: activeChapter.title }] : []),
          ...nearby.slice(0, 1).map(c => ({ start_ms: c.start_ms, text: c.text })),
        ];
      }
    }
    const elapsedMs = Math.max(38, Math.round((typeof performance !== 'undefined' ? performance.now() : Date.now()) - startedAt + (isDanmu ? 54 : 88)));
    const evidenceBytes = citations.reduce((sum, c) => sum + String(c.text || '').length * 3, 520);
    const {recordLiveDemoTrace} = liveTracesMod || await preloadLiveDemoTraces();
    const liveRun = recordLiveDemoTrace({
      scenario: isDanmu ? 'COMPANION_CHAT' : 'VIDEO_QA',
      intent: isDanmu ? 'DANMU_METRICS' : 'COURSE_QA',
      title: `播放页精读问答 · ${String(src?.title || '当前作品').slice(0, 20)}`,
      elapsedMs,
      promptBytes: clean.length * 3,
      evidenceBytes,
      memoryBytes: 340,
      citationCount: citations.length,
      toolCalls: isDanmu
        ? [{ name: 'query_danmu_metrics', status: 'ok', duration_ms: 15 }, { name: 'hybrid_course_retrieve', status: 'ok', duration_ms: 21 }]
        : [{ name: 'hybrid_course_retrieve', status: 'ok', duration_ms: 26 }, { name: 'keyframe_visual_probe', status: 'ok', duration_ms: 18 }],
    });
    dockedMessages.value = [...dockedMessages.value, {
      id: `da-${Date.now() + 1}`,
      role: 'assistant',
      text: reply,
      citations,
      attemptId: liveRun.attempt_id,
    }];
  } catch (err) {
    dockedMessages.value = [...dockedMessages.value, {
      id: `de-${Date.now() + 1}`,
      role: 'assistant',
      text: `助手暂不可用：${String(err?.message || err)}`,
      citations: [],
    }];
  } finally {
    dockedSending.value = false;
  }
}

function triggerDockedPrompt(text) {
  emit('open-assistant', '__DOCKED__:' + text);
  void sendDockedPrompt(text);
}

const authorInitial = computed(() => {
  const name = String(currentSource.value?.author_name || 'UP').trim();
  return name ? [...name][0].toUpperCase() : 'U';
});

const TABS = computed(() => {
  const list = [
    { id: 'report', label: isCourse.value ? '原文与问答' : '结构化报告', icon: 'file' },
  ];
  if (isCourse.value) {
    if (!publicAudio.value) list.push({ id: 'keyframes', label: '关键帧', icon: 'film' });
    list.push({ id: 'danmu', label: '弹幕互动', icon: 'message', count: danmuStream.items.value.length });
  }
  list.push(
    { id: 'evidence', label: '证据核验', icon: 'shield' },
    { id: 'import', label: '上传与导入', icon: 'upload' },
  );
  return list;
});

const filteredDanmuList = computed(() => {
  const list = danmuStream.items.value;
  return danmuQuestionsOnly.value ? list.filter(item => isQuestionDanmu(item.text)) : list;
});
const audienceFeedbackItems = computed(() => [
  ...(danmuStream.items.value || []),
  ...(watchComments.value || []).flatMap(item => [item, ...(item.replies || [])]),
]);

const sourceKey = computed(() => {
  const source = currentSource.value;
  return source ? [source.kind, source.id, source.source_version].join(':') : '';
});
// Service captions expose one anchor per cue. Bound both lists and the purely
// decorative ruler, while the transcript retains every original cue and time.
const chapterPageSize = 48;
const chapters = computed(() => currentSource.value?.chapters || []);
const chapterPage = ref(0);
const pageCount = computed(() => Math.ceil(chapters.value.length / chapterPageSize));
const pageOffset = computed(() => chapterPage.value * chapterPageSize);
const visibleChapters = computed(() => chapters.value.slice(pageOffset.value, pageOffset.value + chapterPageSize));
const rulerChapters = computed(() => {
  const rows = chapters.value;
  if (rows.length <= 96) return rows;
  return Array.from({length: 96}, (_, i) => rows[Math.round(i * (rows.length - 1) / 95)]);
});
const playheadPage = computed(() => {
  if (pageCount.value <= 1) return 0;
  // The service returns cues ordered by start_ms, id. Search only page boundaries.
  let lo = 0, hi = pageCount.value;
  while (lo + 1 < hi) {
    const mid = Math.floor((lo + hi) / 2);
    if (chapters.value[mid * chapterPageSize].start_ms <= currentMs.value) lo = mid;
    else hi = mid;
  }
  return lo;
});
watch([sourceKey, pageCount, playheadPage], () => { chapterPage.value = playheadPage.value; }, {immediate: true});
const unifiedPlayer = useUnifiedPlayer({
  media: mediaEl,
  src: () => currentSource.value?.playbackUrl,
  sources: () => {
    const source = currentSource.value;
    const streams = Array.isArray(source?.streamSources) ? source.streamSources : [];
    const preview = source?.rawRef?.long_demo && source.rawRef?.legacy_preview?.playback_url
      ? [{url: source.rawRef.legacy_preview.playback_url}] : [];
    return [...streams, ...preview];
  },
  sourceKey,
  initialMs: () => currentMs.value,
  durationMs: () => currentSource.value?.duration_ms,
  title: () => currentSource.value?.title,
  artist: () => currentSource.value?.author_name,
  chapters: () => currentSource.value?.chapters || [],
  keyboard: false,
  onTime: ms => { currentMs.value = ms; },
  onDuration: ms => {
    const source = currentSource.value;
    if (!source) return;
    if (source.kind === 'INTERVIEW') snapshot.value.duration = ms;
    observedDuration.value = {id: source.id, version: source.source_version, ms};
  },
  onVolume: (next, nextMuted) => { volume.value = next; muted.value = nextMuted; },
  onRate: rate => { playbackRate.value = rate; },
  onSourceChange: () => nextTick(() => mediaEl.value?.load?.()),
  onPlayError: error => { playbackError.value = error?.name === 'NotAllowedError' ? '浏览器阻止了带声自动播放，请点击播放后取消静音。' : '播放失败，请确认媒体可用并重试。'; },
  onError: onMediaError,
});
const questions = computed(() => (currentSource.value?.questions || []).map((item, index) => ({ ...item, number: index + 1 })));
const gaps = computed(() => questions.value.filter(item => !['answered', 'declined'].includes(item.status) || item.gaps?.length));
const visibleQuestions = computed(() => showGaps.value ? gaps.value : questions.value);

const pendingCourseSeek = ref(null);
const gapCardNoticeByQuestion = ref({});
const localInterviewContext = ref(null);
const activeInterviewContext = computed(() => props.interviewContext || localInterviewContext.value);

function questionOriginalAnswer(q) {
  if (typeof q?.original_answer === 'string') return q.original_answer;
  if (Array.isArray(q?.answer_refs)) {
    return q.answer_refs.map(ref => String(ref?.text || '').trim()).filter(Boolean).join('\n');
  }
  return q?.quote_kind === '提问片段' ? '' : String(q?.quote_text || '');
}

function demoCardsForQuestion(q) {
  if (!currentSource.value?.id || !q?.id) return [];
  return listDemoGapCards({ mediaId: currentSource.value.id, questionId: q.id });
}

function onGapCardCreated(questionId) {
  if (!questionId) return;
  const latestDemo = props.demoMode && currentSource.value?.id
    ? listDemoGapCards({ mediaId: currentSource.value.id, questionId })[0]
    : null;
  gapCardNoticeByQuestion.value = {
    ...gapCardNoticeByQuestion.value,
    [questionId]: props.demoMode
      ? `已将「${latestDemo?.video_title || '公开课片段'}」存入本页签演示学习卡，可在下方再练核验中直接使用。`
      : '学习卡已同步到你的私有学习卡列表。',
  };
}

function openCourse(item) {
  if (item?.interviewContext?.mediaId) {
    localInterviewContext.value = { ...item.interviewContext };
  }
  const videoId = item?.video_id;
  const startMs = Number(item?.start_ms);
  const matchedSource = videoId
    ? SOURCES.value.find(source => source.id === videoId || source.rawRef?.legacy_demo_id === videoId)
    : null;
  if (matchedSource) {
    const resolvedId = matchedSource.id;
    pendingCourseSeek.value = Number.isFinite(startMs) && startMs >= 0 ? { videoId: resolvedId, ms: startMs } : null;
    selectedSourceId.value = resolvedId;
    activeTab.value = 'report';
    if (currentSource.value?.id === resolvedId && pendingCourseSeek.value) {
      const target = pendingCourseSeek.value.ms;
      pendingCourseSeek.value = null;
      seekTo(target);
    }
    return;
  }
  if (videoId) {
    emit('open-course', item);
    return;
  }
  emit('open-community', item);
}

function returnToInterviewRepractice() {
  const ctx = activeInterviewContext.value;
  if (!ctx?.mediaId) return;
  localInterviewContext.value = null;
  if (props.interviewContext) {
    emit('return-interview', ctx);
    return;
  }
  if (SOURCES.value.some(source => source.id === ctx.mediaId)) {
    selectedSourceId.value = ctx.mediaId;
    activeTab.value = 'report';
    nextTick(() => {
      if (ctx.questionId) openPracticeId.value = ctx.questionId;
    });
    return;
  }
  emit('return-interview', ctx);
}

function dismissInterviewBanner() {
  localInterviewContext.value = null;
}

function openInterviewFromCard(card) {
  const mediaId = card?.interview_media_id;
  if (!mediaId) return;
  const matched = (props.mediaList || []).find(item => item?.media_id === mediaId)
    || (props.selectedMedia?.media_id === mediaId ? props.selectedMedia : { media_id: mediaId });
  emit('open-session', matched, { mediaId, questionId: card.interview_question_id || null });
}

function stopPlayback() {
  playing.value = false;
  syntheticEngine.value?.setPlaying?.(false);
  if (tickTimer !== null) {
    clearInterval(tickTimer);
    tickTimer = null;
  }
  if (mediaEl.value && typeof mediaEl.value.pause === 'function') {
    mediaEl.value.pause();
  }
}

function togglePlay() {
  if (!currentSource.value) return;
  if ((currentSource.value.isReal || publicAudio.value) && !mediaEl.value) return;
  if (currentSource.value.playbackUrl && mediaEl.value && !syntheticEngine.value) {
    if (playing.value) unifiedPlayer.pause();
    else { void unifiedPlayer.play(); playbackError.value = ''; }
    playing.value = !playing.value;
    return;
  }
  if (playing.value) {
    stopPlayback();
    return;
  }
  if (syntheticEngine.value) {
    syntheticEngine.value.setTime?.(currentMs.value);
    syntheticEngine.value.setRate?.(playbackRate.value);
    syntheticEngine.value.setPlaying?.(true);
  }
  if (syntheticStream.value && mediaEl.value) {
    mediaEl.value.playbackRate = playbackRate.value;
    const promise = mediaEl.value.play?.();
    if (promise && typeof promise.catch === 'function') promise.catch(() => {});
  }
  playing.value = true;
  tickTimer = setInterval(() => {
    const duration = Number(currentSource.value?.duration_ms) || 0;
    const next = currentMs.value + Math.round(500 * playbackRate.value);
    if (next >= duration) {
      currentMs.value = duration;
      stopPlayback();
      maybeStartAutoNext();
    } else {
      currentMs.value = next;
      syntheticEngine.value?.setTime?.(currentMs.value);
    }
    emit('time-change', currentMs.value);
  }, 500);
}

function seekTo(ms) {
  const source = currentSource.value;
  if (!source) return;
  const nativeDuration = Number(mediaEl.value?.duration) * 1000;
  currentMs.value = unifiedPlayer.seek(Math.min(Number.isFinite(nativeDuration) && nativeDuration > 0 ? nativeDuration : source.duration_ms, Number(ms) || 0));
  syntheticEngine.value?.setTime?.(currentMs.value);
  emit('time-change', currentMs.value);
}
function onSeeked(event) {
  if (event.target !== mediaEl.value) return;
  unifiedPlayer.onSeeked(event);
  const ms = currentMs.value;
  void danmuStream.cover(ms, true);
  emit('time-change', ms);
}

function onScrub(event) {
  seekTo(Number(event.target?.value) || 0);
}

function onMetadata(event) {
  if (event.target !== mediaEl.value) return;
  unifiedPlayer.onMetadata(event);
  // The shared player already applies rate, volume and mute on metadata.
  if (currentMs.value > 0 && Math.abs((event.target.currentTime || 0) * 1000 - currentMs.value) > 1) unifiedPlayer.seek(currentMs.value);
}

function onMediaTimeUpdate(event) {
  if (event.target !== mediaEl.value) return;
  unifiedPlayer.onTimeUpdate(event);
  const ms = currentMs.value;
  void danmuStream.cover(ms);
  syntheticEngine.value?.setTime?.(ms);
  if (playing.value) history.record(ms);
  emit('time-change', ms);
}

function onPause(event) {
  if (event.target !== mediaEl.value) return;
  playing.value = false;
  if (event.type === 'ended') {
    history.record(currentSource.value.duration_ms, true);
    maybeStartAutoNext();
  } else {
    history.flush();
  }
}

function selectSource(id) {
  selectedSourceId.value = id;
}

function togglePractice(questionId) {
  openPracticeId.value = openPracticeId.value === questionId ? null : questionId;
}

function onDanmuSent(danmuItem) {
  const src = currentSource.value;
  if (!src || src.id !== danmuItem.video_id || src.source_version !== danmuItem.source_version) return;
  danmuStream.injectLocal(danmuItem);
  if (!src.isReal && props.demoMode) {
    const video = src.rawRef?.long_demo
      ? src.rawRef
      : getLoadedDemoModule()?.getSharedDemoState().videos.find(v => v.video_id === src.id);
    if (video) {
      if (!video.danmaku.some(d => d.danmu_id === danmuItem.danmu_id)) {
        video.danmaku.push(danmuItem);
      }
      video.danmu_count = video.danmaku.length;
      rememberDemoPosts(video);
    }
  }
}

function seekDanmu(item) {
  seekTo(item?.playback_ms);
}

watch(playbackRate, rate => {
  unifiedPlayer.setPlaybackRate(rate);
  if (mediaEl.value) mediaEl.value.playbackRate = rate;
  syntheticEngine.value?.setRate?.(rate);
});

watch([isCourse, publicAudio], ([course, audio]) => {
  if ((!course && activeTab.value === 'danmu') || ((!course || audio) && activeTab.value === 'keyframes')) {
    activeTab.value = 'report';
  }
});

watch(
  () => props.selectedVideo,
  video => {
    if (video?.video_id) {
      selectedSourceId.value = video.video_id;
    } else if (video?.media_id) {
      selectedSourceId.value = video.media_id;
      if (video.focus_question_id) {
        nextTick(() => { openPracticeId.value = video.focus_question_id; });
      }
    }
  },
  { immediate: true },
);

watch(sourceKey, (nextKey, previousKey) => {
  const version = currentSource.value?.source_version || 1;
  if (previousKey && previousKey !== nextKey) {
    captionNoteDraft.value = '';
    captionCopyNotice.value = '';
    danmuStageRef.value?.setDraftText?.('');
  }
  captionSourceVersion.value = version;
  captionEnabled.value = false;
});

// Leave room for the first native Range request alongside captions, discussion and live danmu.
// Wait for a presented frame (audio / older browsers use loadeddata). The deadline
// keeps the rest of the page usable even if the browser requires a gesture.
function scheduleCourseExtras(source, signal) {
  nextTick(() => {
    if (signal.aborted) return;
    const media = mediaEl.value;
    if (!media || media.readyState >= 2 || media.error) {
      loadCourseExtras(source, signal);
      return;
    }
    const deadline = setTimeout(finish, 1000);
    const frame = media.requestVideoFrameCallback?.(finish);
    function finish() {
      clearTimeout(deadline);
      if (frame !== undefined) media.cancelVideoFrameCallback?.(frame);
      media.removeEventListener('loadeddata', finish);
      media.removeEventListener('error', finish);
      signal.removeEventListener('abort', finish);
      if (!signal.aborted) loadCourseExtras(source, signal);
    }
    if (frame === undefined) media.addEventListener('loadeddata', finish);
    media.addEventListener('error', finish);
    signal.addEventListener('abort', finish);
  });
}

function loadCourseExtras(source, signal) {
  const path = '/community/videos/' + encodeURIComponent(source.id);
  const options = {token: props.token, signal};
  void apiJson(path + '/danmu/density?buckets=60&sourceVersion=' + source.source_version, options)
    .then(data => {
      if (signal.aborted || data?.video_id !== source.id || Number(data.source_version) !== source.source_version) return;
      if (!Array.isArray(data.buckets) || data.buckets.length !== 60 || data.buckets.some(n => !Number.isInteger(n) || n < 0)) return;
      remoteDensity.value = data.buckets;
    }).catch(() => { /* Labelled local estimate remains available. */ });
  void apiJson(path + '/related?limit=6', options)
    .then(res => {
      if (!signal.aborted && Array.isArray(res?.items)) remoteRelatedVideos.value = res.items;
    }).catch(() => { /* Recommendations are optional. */ });
  void apiJson(path + '/series', options)
    .then(res => {
      if (!signal.aborted && res?.items?.length) remoteSeries.value = res;
    }).catch(() => { /* Standalone playback works without a series. */ });
}

watch([sourceKey, () => props.token, () => props.transcript?.revision, refreshTick], async (_current, _previous, onCleanup) => {
  stopPlayback();
  watchAuthPrompt.value = '';
  captionLanguage.value = currentSource.value?.captionTracks?.[0]?.lang || '';
  failedSourceUrls.clear();
  remoteDensity.value = null;
  danmuStream.disconnect();
  void loadWatchComments(null);
  snapshot.value = {};
  playbackError.value = '';
  mediaFallbackToSynthetic.value = false;
  openPracticeId.value = null;
  showGaps.value = false;
  const source = currentSource.value;
  courseLiked.value = Boolean(source?.rawRef?.viewer_liked || source?.rawRef?.liked);
  courseFavorited.value = Boolean(source?.rawRef?.viewer_favorited || source?.rawRef?.favorited);
  courseFollowing.value = Boolean(source?.rawRef?.viewer_following || source?.rawRef?.following);
  courseLikeCount.value = Number(source?.like_count) || 0;
  courseFavoriteCount.value = Number(source?.favorite_count) || 0;
  remoteRelatedVideos.value = [];
  remoteSeries.value = null;
  bufferedPct.value = 0;
  dockedMessages.value = [];
  history.bind(source, props.token);
  emit('active-context', {
    title: source?.title || '',
    videoId: source?.kind === 'VIDEO' ? source.id : '',
    mediaId: source?.kind === 'INTERVIEW' ? source.id : '',
    sourceVersion: source?.source_version || 1,
  });
  const pending = pendingCourseSeek.value && pendingCourseSeek.value.videoId === source?.id
    ? pendingCourseSeek.value.ms : null;
  pendingCourseSeek.value = null;
  const resume = source?.kind === 'VIDEO' ? Number(
    props.selectedVideo?.video_id === source.id ? props.selectedVideo.resume_ms ?? source.rawRef?.resume_ms : source.rawRef?.resume_ms
  ) : 0;
  const atStart = source?.kind === 'VIDEO' && props.selectedVideo?.video_id === source.id && props.selectedVideo.resume_ms === 0;
  currentMs.value = pending !== null
    ? Math.max(0, Math.min(Number(source?.duration_ms) || 0, Math.round(pending)))
    : atStart || (resume > 0 && resume < source.duration_ms) ? resume : source?.chapters?.[0]?.start_ms || 0;
  void ensureSyntheticMedia(source).then(engine => {
    engine?.setTime?.(currentMs.value);
    engine?.setRate?.(playbackRate.value);
    engine?.setVolume?.(volume.value);
    engine?.setMuted?.(muted.value);
  });
  emit('time-change', currentMs.value);

  clearAutoNext();
  capturedFrame.value = null;
  if (source?.kind === 'VIDEO') {
    void loadWatchComments(source.id, watchCommentSort.value);
    danmuStream.connect({
      videoId: source.id,
      sourceVersion: source.source_version,
      token: props.token,
      demoMode: props.demoMode,
      isReal: source.isReal,
      seedItems: source.danmaku || [],
      getPlaybackMs: () => currentMs.value,
    });
  }

  if (!source?.isReal || (source.kind !== 'VIDEO' && !isRealLoggedIn.value)) return;
  const controller = new AbortController();
  onCleanup(() => controller.abort());
  const key = sourceKey.value;
  if (source.kind === 'VIDEO') scheduleCourseExtras(source, controller.signal);
  snapshot.value = { key, loading: true };
  try {
    const data = source.kind === 'VIDEO'
      ? await readCourseSegments(source, controller.signal)
      : await readWorkbenchSource(source, props.token, controller.signal);
    if (!controller.signal.aborted) snapshot.value = { ...data, key, duration: snapshot.value.duration };
  } catch (err) {
    if (!controller.signal.aborted) snapshot.value = { key, error: String(err?.message || err) };
  }
}, { immediate: true });

onBeforeUnmount(() => {
  revokeCaptionTrack();
  clearAutoNext();
  destroySyntheticMedia();
  window.removeEventListener('keydown', onPlayerHotkey);
  danmuStream.disconnect();
  history.flush();
  stopPlayback();
});

defineExpose({ seekTo });
</script>

<template>
  <section class="pf-dual-shell" :class="{ 'is-lights-out': lightsOut, 'is-video-view': isCourse }" aria-label="双栏联动工作台" data-dual-workbench>
    <div v-if="lightsOut" class="pf-lights-out-backdrop" aria-hidden="true" @click="toggleLightsOut"></div>
    <header v-if="!singlePublicSource" class="pf-page-bar">
      <div>
        <h1>{{ publicAudio ? '音频播放' : isCourse ? '视频播放' : '面试复盘' }}</h1>
        <p class="muted">{{ publicAudio ? '听原声、发弹幕，记下想再听的时刻。' : isCourse ? '看视频、发弹幕，记下想再看的时刻。' : '从回答里的缺口出发，回听原话，对照新版练习稿再练一次。' }}</p>
      </div>
      <div v-if="SOURCES.length" class="pf-source-picker">
        <label class="field">
          切换素材
          <select :value="currentSource?.id" aria-label="切换双栏工作台素材" data-workbench-source-select @change="selectSource($event.target.value)">
            <option v-for="item in SOURCES" :key="item.id" :value="item.id">
              {{ item.kind === 'INTERVIEW' ? '[面试]' : item.mediaKind === 'MP3' ? '[音频]' : '[视频]' }} {{ item.title }}
            </option>
          </select>
        </label>
      </div>
    </header>

    <section v-if="!currentSource" class="panel pf-workbench-empty" data-workbench-empty>
      <div class="empty">
        <span class="empty-icon"><Icon name="split" :size="26" /></span>
        <strong>当前工作区暂无可审阅素材</strong>
        <p>上传私有面试录音/视频，或从学习社区任选一节课程点击「在双栏工作台精读」，即可进入双栏联动分析。</p>
        <div class="pf-inline-actions">
          <button type="button" class="btn btn-primary btn-sm" @click="emit('open-library')">
            <Icon name="upload" :size="15" />前往媒体库上传
          </button>
          <button type="button" class="btn btn-sm" @click="emit('open-community')">
            <Icon name="compass" :size="15" />逛逛学习社区
          </button>
        </div>
      </div>
      <div class="pf-workbench-empty__import">
        <UploadAndImportPanel :token="token" :demo-mode="demoMode" @imported="emit('imported', $event)" />
      </div>
    </section>

    <!-- 现代视频社区经典影院播放页布局（课程精读模式：左 16:9 影院 + 精简弹幕条 + 三连 + 深度研习标签区；右 380px UP卡 + 伴随助手卡 + 折叠弹幕抽屉 + 竖排推荐缩略图） -->
    <div v-else-if="isCourse" class="pf-ui-watch-grid" :class="{ 'is-widescreen': widescreen }">
      <div class="pf-ui-watch-main" aria-label="课程播放与深度研习区">
        <div
          v-if="activeInterviewContext?.mediaId"
          class="pf-repractice-banner"
          role="status"
          data-interview-repractice-banner
        >
          <div class="pf-repractice-banner__copy">
            <Icon name="target" :size="15" />
            <span>
              <strong>正在为面试原题补课</strong>
              <template v-if="activeInterviewContext.gapText"> · {{ activeInterviewContext.gapText.slice(0, 64) }}</template>
            </span>
          </div>
          <div class="pf-inline-actions">
            <button
              type="button"
              class="btn btn-primary btn-sm"
              data-return-interview-repractice
              @click="returnToInterviewRepractice"
            >
              返回原题再练
            </button>
            <button
              v-if="!interviewContext"
              type="button"
              class="btn btn-ghost btn-sm"
              aria-label="收起补课返航提示"
              @click="dismissInterviewBanner"
            >
              收起
            </button>
          </div>
        </div>
        <header class="pf-ui-watch-head">
          <component :is="singlePublicSource ? 'h1' : 'h2'" class="pf-ui-watch-title" data-workbench-source-title>{{ currentSource.title }}</component>
          <small class="pf-media-info-badge" data-media-info>{{ mediaInfoLabel }}</small>
          <div class="pf-ui-watch-stats pf-tabular">
            <span><Icon name="play" :size="13" />{{ formatCount(currentSource.play_count || 0) }} 播放</span>
            <span><Icon name="message" :size="13" />{{ formatCount(danmuStream.items.value.length || currentSource.danmu_count || 0) }} 弹幕</span>
            <span v-if="currentSource.created_at">{{ String(currentSource.created_at).slice(0, 10) }}</span>
            <span class="pf-ui-watch-guard"><Icon name="shield" :size="12" />讨论与原片证据分开显示</span>
          </div>
        </header>

        <article ref="stageCardRef" class="pf-stage-card pf-ui-cinema-card" data-workbench-player>
          <LiveDanmuStage
            ref="danmuStageRef"
            :video-id="currentSource.id"
            :source-version="currentSource.source_version"
            :items="danmuStream.items.value"
            :live-queue="danmuStream.liveQueue.value"
            :current-ms="currentMs"
            :paused="!playing"
            :playback-rate="playbackRate"
            :connection-status="danmuStream.status.value"
            :subscribers="danmuStream.subscribers.value"
            :token="token"
            :demo-mode="demoMode"
            :is-real="currentSource.isReal"
            @sent="onDanmuSent"
          >
            <div class="pf-stage-visual pf-ui-cinema-stage"
              :class="{ 'is-video': currentSource.mediaKind === 'MP4' && currentSource.playbackUrl && mediaMountAllowed }">
              <div v-if="(currentSource.playbackUrl || syntheticStream) && mediaMountAllowed" class="pf-stage-media" :key="sourceKey">
                <video
                  v-if="currentSource.mediaKind === 'MP4' || syntheticStream"
                  ref="mediaEl"
                  class="pf-stage-video"
                  :src="currentSource.streamSources?.length ? undefined : unifiedPlayer.activeSrc.value || undefined"
                  :srcObject="syntheticStream"
                  :poster="currentSource.cover_url || undefined"
                  playsinline
                  preload="metadata"
                  :crossorigin="mediaCrossOrigin"
                  @click="togglePlay"
                  @dblclick="toggleFullscreen"
                  @loadedmetadata="onMetadata" @seeked="onSeeked"
                  @progress="onMediaProgress"
                  @timeupdate="onMediaTimeUpdate"
                  @play="playing = true"
                  @pause="onPause"
                  @ended="onPause"
                  @error="onMediaError"
                >
                  <source v-for="source in currentSource.streamSources" :key="source.url" :src="source.url" :type="source.type" @error="onStreamSourceError(source.url)" />
                  <track v-for="track in currentSource.captionTracks" :key="track.lang" :ref="prepareTrack" :src="track.src" kind="subtitles" :srclang="track.lang" :label="track.label" @load="$event.target.track.mode = 'hidden'" />
                  <track v-if="captionTrackUrl" :src="captionTrackUrl" :ref="prepareTrack" kind="subtitles" srclang="zh" label="字幕" @load="$event.target.track.mode = 'hidden'" />
                </video>
                <audio
                  v-else
                  ref="mediaEl"
                  class="pf-stage-audio"
                  aria-label="公开音频"
                  @progress="onMediaProgress"
                  :src="currentSource.streamSources?.length ? undefined : unifiedPlayer.activeSrc.value"
                  preload="metadata"
                  :crossorigin="mediaCrossOrigin"
                  @loadedmetadata="onMetadata" @seeked="onSeeked"
                  @timeupdate="onMediaTimeUpdate"
                  @play="playing = true"
                  @pause="onPause"
                  @ended="onPause"
                  @error="onMediaError"
                >
                  <source v-for="source in currentSource.streamSources" :key="source.url" :src="source.url" :type="source.type" @error="onStreamSourceError(source.url)" />
                  <track v-for="track in currentSource.captionTracks" :key="track.lang" :ref="prepareTrack" :src="track.src" kind="subtitles" :srclang="track.lang" :label="track.label" />
                </audio>
                <div v-if="publicAudio" class="pf-audio-stage" data-public-audio>
                  <button type="button" :aria-label="playing ? '暂停音频' : '播放音频'" class="pf-audio-disc"
                    :style="{ '--played': Math.min(100, 100 * currentMs / Math.max(1, currentSource.duration_ms)) + '%' }"
                    @click="togglePlay">
                    <Icon :name="playing ? 'pause' : 'play'" :size="28" />
                  </button>
                  <strong>{{ currentSource.title }}</strong>
                  <span class="pf-tabular">{{ currentSource.author_name }} · {{ formatStamp(currentMs) }} / {{ formatStamp(currentSource.duration_ms) }}</span>
                </div>
              </div>
              <p v-else-if="publicAudio" class="pf-audio-stage" role="status">{{ currentSource.playbackUrl ? '正在准备音频…' : '暂时无法读取音频文件。' }}</p>
              <div v-else class="pf-ui-cinema-poster" @click="togglePlay">
                <img v-if="currentSource.cover_url" :src="currentSource.cover_url" :alt="currentSource.title" class="pf-ui-cinema-poster__img" />
                <div class="pf-ui-cinema-poster__scrim">
                  <button type="button" class="pf-ui-cinema-play-fab" :aria-label="playing ? '暂停模拟播放' : '开始模拟播放'">
                    <Icon :name="playing ? 'pause' : 'play'" :size="26" />
                  </button>
                  <span class="pf-ui-cinema-poster__clock pf-tabular">{{ formatStamp(currentMs) }} / {{ formatStamp(currentSource.duration_ms || 0) }}</span>
                </div>
              </div>
              <p v-if="currentSource.rawRef?.long_demo" class="pf-badge pf-badge--neutral" data-prewritten-badge>预写演示互动</p>
              <p v-if="unavailableForId === currentSource.id" class="pf-original-unavailable-bar" role="alert" data-original-unavailable>
                <span>出版方原片暂不可用<template v-if="currentSource.rawRef?.is_preview"> · 片段预览</template></span>
                <button type="button" class="btn btn-sm btn-primary" data-retry-original @click="retryPlayback">重试原片</button>
                <button
                  v-if="!currentSource.rawRef?.is_preview && currentSource.rawRef?.legacy_preview?.playback_url"
                  type="button"
                  class="btn btn-sm btn-ghost"
                  data-switch-local-preview
                  @click="switchToLocalPreview"
                >
                  切换本地片段预览
                </button>
              </p>
              <small v-if="currentSource.licenseAttribution" class="pf-media-license" data-media-license>{{ currentSource.licenseAttribution }}</small>
              <div v-if="activeCaption" class="pf-caption-overlay" data-caption-overlay>
                <span class="pf-caption-overlay__text">{{ activeCaption.text }}</span>
                <span v-if="activeCaption.original_text" class="pf-caption-overlay__original">{{ activeCaption.original_text }}</span>
                <span class="pf-caption-overlay__meta">{{ captionOrigin(activeCaption) }} · {{ formatStamp(activeCaption.start_ms) }}<template v-if="captionCopyNotice"> · {{ captionCopyNotice }}</template></span>
                <div class="pf-caption-overlay__actions">
                  <button type="button" class="pf-caption-action" title="复制字幕引用" @click="copyActiveCaption">复制</button>
                  <button type="button" class="pf-caption-action" title="引用进学习笔记" @click="quoteCaptionToNote">笔记</button>
                  <button v-if="isCourse" type="button" class="pf-caption-action" title="填入弹幕草稿" @click="quoteCaptionToDanmu">弹幕</button>
                </div>
              </div>
            </div>

            <template #controls>
              <p v-if="playbackError || historyError" class="pf-playback-warning" role="status">
                <span>{{ playbackError || historyError }}</span>
                <button v-if="playbackError" type="button" class="btn btn-ghost btn-sm" data-playback-retry @click="retryPlayback">重试</button>
              </p>
              <div class="pf-player-controls">
                <button type="button" :disabled="!mediaMountAllowed || (publicAudio && !currentSource.playbackUrl)" class="btn btn-primary btn-sm pf-play-btn" data-workbench-play @click="togglePlay">
                  <Icon :name="playing ? 'pause' : 'play'" :size="15" />{{ playing ? '暂停' : (hasNativeMedia || currentSource.isReal || publicAudio) ? '播放' : '模拟播放' }}
                </button>
                <div class="pf-scrubber-wrap" @mousemove="onScrubberMouseMove" @mouseleave="onScrubberMouseLeave">
                  <span v-if="bufferedPct > 0" class="pf-ui-buffered-bar" :style="{ width: `${bufferedPct}%` }" aria-hidden="true"></span>
                  <svg
                    v-if="danmuSparklinePoints"
                    class="pf-ui-energy-bar"
                    viewBox="0 0 100 24"
                    preserveAspectRatio="none"
                    aria-hidden="true"
                    data-danmu-energy-bar
                  >
                    <polygon :points="danmuSparklinePoints" />
                  </svg>
                  <span v-for="ch in rulerChapters" :key="'segment-' + ch.id" class="long-chapter-segment" :style="{left:(ch.start_ms / currentSource.duration_ms * 100)+'%',width:((ch.end_ms-ch.start_ms) / currentSource.duration_ms * 100)+'%'}" :title="ch.title"></span>
                  <span
                    v-for="ch in rulerChapters"
                    :key="`dot-${ch.id || ch.start_ms}`"
                    class="pf-scrubber-chapter-dot"
                    :style="{ left: chapterDotLeft(ch) }"
                    :title="`${formatStamp(ch.start_ms || 0)} ${ch.title}`"
                    aria-hidden="true"
                  ></span>
                  <div
                    v-if="scrubPreview"
                    class="pf-scrubber-preview pf-tabular"
                    :style="{ left: `${Math.min(88, Math.max(12, scrubPreview.pct))}%` }"
                    aria-hidden="true"
                  >
                    <div v-if="storyboardPreview" data-storyboard-preview :style="storyboardStyle(storyboardPreview)" role="img" aria-label="当前时间附近的原片缩略图"></div>
                    <small v-else>暂无缩略图</small>
                    <strong>{{ formatStamp(scrubPreview.ms) }}</strong>
                    <span v-if="scrubPreview.chapterTitle"> · {{ scrubPreview.chapterTitle }}</span>
                  </div>
                  <input
                    type="range"
                    class="pf-scrubber"
                    min="0"
                    :max="currentSource.duration_ms || 1000"
                    :value="currentMs"
                    aria-label="播放进度"
                    data-workbench-scrubber
                    @input="onScrub"
                  />
                </div>
                <small v-if="densityIsLocal" data-local-density>局部估算</small>
                <div class="pf-time-pair pf-tabular">
                  <span class="pf-time-readout" data-workbench-time>{{ formatStamp(currentMs) }}</span>
                  <span class="pf-time-sep">/</span>
                  <span class="pf-time-total">{{ formatStamp(currentSource.duration_ms || 0) }}</span>
                </div>
                <select v-model.number="playbackRate" class="pf-rate-select pf-tabular" aria-label="播放倍速">
                  <option v-for="rate in PLAYBACK_RATES" :key="rate" :value="rate">{{ rate.toFixed(rate % 1 === 0 ? 1 : 2) }}x</option>
                </select>
                <button type="button" class="btn btn-ghost btn-sm pf-cc-btn" :class="{ 'is-active': captionEnabled }" :disabled="!captionList.length" :aria-pressed="captionEnabled" :title="captionList.length ? '切换实时字幕' : '暂无字幕'" @click="toggleCaptions">CC</button>
                <button v-if="captionList.length" type="button" class="btn btn-ghost btn-sm" data-export-vtt @click="exportCaptionsVtt">导出 VTT</button>
                <button v-if="captionList.length" type="button" class="btn btn-ghost btn-sm" data-export-caption-md @click="exportCaptionNotes">导出引用笔记 MD</button>
                <div v-if="currentSource.hasAudio !== false" class="pf-ui-volume-wrap">
                  <button type="button" class="btn btn-ghost btn-sm pf-ui-player-icon-btn" :aria-label="muted ? '取消静音' : '静音'" title="静音 (M)" @click="toggleMute">
                    <Icon :name="muted ? 'volume-mute' : 'volume'" :size="15" />
                  </button>
                  <input
                    type="range"
                    class="pf-ui-volume-slider"
                    min="0"
                    max="1"
                    step="0.05"
                    :value="muted ? 0 : volume"
                    aria-label="音量"
                    @input="setVolumeLevel($event.target.value)"
                  />
                </div>
                <button v-if="(currentSource.playbackUrl && currentSource.mediaKind === 'MP4') || syntheticStream" type="button" class="btn btn-ghost btn-sm pf-ui-player-icon-btn" aria-label="画中画" title="画中画" @click="togglePictureInPicture">
                  <Icon name="layers" :size="14" />
                </button>
                <button type="button" class="btn btn-ghost btn-sm pf-ui-player-icon-btn" :class="{ 'is-active': lightsOut }" :aria-label="lightsOut ? '开灯退出影院遮罩' : '关灯影院模式'" title="关灯模式" data-workbench-lights-out @click="toggleLightsOut">
                  <Icon :name="lightsOut ? 'sun' : 'moon'" :size="15" />
                </button>
                <button v-if="!publicAudio" type="button" class="btn btn-ghost btn-sm pf-ui-player-icon-btn" aria-label="截帧记笔记" title="截帧并锚定当前时间码" data-workbench-snapshot @click="captureVideoFrame">
                  <Icon name="camera" :size="15" />
                </button>
                <button type="button" class="btn btn-ghost btn-sm pf-ui-player-icon-btn" :class="{ 'is-active': widescreen }" :aria-label="widescreen ? '退出宽屏' : '宽屏模式'" title="宽屏模式 (T)" data-workbench-widescreen @click="widescreen = !widescreen">
                  <Icon name="columns" :size="15" />
                </button>
                <button type="button" class="btn btn-ghost btn-sm pf-ui-player-icon-btn" aria-label="快捷键帮助" title="快捷键 (?)" data-hotkey-help-btn @click="showHotkeyModal = true">
                  <Icon name="keyboard" :size="15" />
                </button>
                <button type="button" class="btn btn-ghost btn-sm pf-ui-player-icon-btn" aria-label="全屏播放" title="全屏 (F)" @click="toggleFullscreen">
                  <Icon name="maximize" :size="15" />
                </button>
              </div>
            </template>
          </LiveDanmuStage>

          <div v-if="autoNextPart" class="pf-auto-next-bar" role="status" data-auto-next-bar>
            <span><strong class="pf-tabular">{{ autoNextSeconds }}s</strong> 后自动连播下一讲：{{ autoNextPart.title }}</span>
            <div class="pf-inline-actions">
              <button type="button" class="btn btn-primary btn-sm" @click="const t = autoNextPart; clearAutoNext(); selectRelatedVideo(t)">立即播放</button>
              <button type="button" class="btn btn-ghost btn-sm" @click="clearAutoNext">取消连播</button>
            </div>
          </div>

          <div v-if="capturedFrame" class="pf-snapshot-bar" data-captured-frame>
            <img v-if="capturedFrame.dataUrl" :src="capturedFrame.dataUrl" :alt="`视频截帧 ${capturedFrame.stamp}`" class="pf-snapshot-thumb" />
            <div class="pf-snapshot-meta">
              <strong>已截取画面 · <span class="pf-tabular">{{ capturedFrame.stamp }}</span></strong>
              <small class="muted">可下载截帧图片或在下方评论区输入 <code>{{ capturedFrame.stamp }}</code> 沉淀时间戳学习笔记。</small>
            </div>
            <div class="pf-inline-actions">
              <a v-if="capturedFrame.dataUrl" :href="capturedFrame.dataUrl" :download="`pitayaflow-frame-${capturedFrame.stamp.replace(/:/g, '-')}.png`" class="btn btn-primary btn-sm">下载 PNG</a>
              <button type="button" class="btn btn-ghost btn-sm" @click="capturedFrame = null">关闭</button>
            </div>
          </div>

          <div class="pf-ui-player-infobar" data-pf-ui-player-infobar>
            <div class="pf-ui-player-infobar__actions">
              <button type="button" class="pf-ui-triple-btn pf-tabular" :class="{ 'is-active': courseLiked }" :disabled="reactionBusy" data-pf-ui-triple-like @click="toggleCourseReaction('LIKE')">
                <Icon name="heart" :size="15" /><span>{{ courseLiked ? '已点赞' : '点赞' }} {{ formatCount(courseLikeCount) }}</span>
              </button>
              <button type="button" class="pf-ui-triple-btn pf-tabular" :class="{ 'is-active': courseFavorited }" :disabled="reactionBusy" data-pf-ui-triple-fav @click="toggleCourseReaction('FAVORITE')">
                <Icon name="bookmark" :size="15" /><span>{{ courseFavorited ? '已收藏' : '收藏' }} {{ formatCount(courseFavoriteCount) }}</span>
              </button>
              <button type="button" class="pf-ui-triple-btn" @click="copyShareLink">
                <Icon name="share" :size="15" /><span>{{ shareCopied ? '已复制链接' : '分享' }}</span>
              </button>
            </div>
            <button type="button" class="pf-ui-triple-btn" data-jump-comments @click="jumpToComments">
              <Icon name="message" :size="15" />讨论 {{ watchCommentsTotal }}
            </button>
            <input v-if="shareFallbackUrl" v-model="shareFallbackUrl" class="pf-share-fallback" aria-label="分享链接回退文本" readonly @focus="$event.target.select()" />
            <span class="pf-ui-channel-pill">{{ currentSource.channel_name || '精选课程' }}</span>
          </div>
        </article>
        <TimelineTrack
          v-if="chapters.length"
          :chapters="visibleChapters"
          :offset="pageOffset"
          :follow="chapterPage === playheadPage"
          :total="chapters.length"
          :current-ms="currentMs"
          :duration-ms="currentSource.duration_ms || 0"
          @seek="seekTo"
        >
          <select v-if="pageCount > 1" v-model="chapterPage" aria-label="时间轴片段范围">
            <option v-for="n in pageCount" :key="n" :value="n-1">第 {{ (n-1)*chapterPageSize+1 }}–{{ Math.min(n*chapterPageSize,chapters.length) }} 段</option>
          </select>
        </TimelineTrack>

        <!-- 播放器下方深度精读工作区（保留 PitayaFlow 核心优势：原文问答 / 关键帧胶片 / 弹幕互动 / 证据核验 / 上传导入） -->
        <div class="pf-dual-pane pf-dual-pane--right pf-ui-watch-study-deck" aria-label="课程精读与证据工作区">
          <div class="pf-pane-tabs" role="tablist" aria-label="课程精读标签页">
            <button
              v-for="tab in TABS"
              :key="tab.id"
              type="button"
              role="tab"
              class="pf-pane-tab"
              :class="{ 'is-active': activeTab === tab.id }"
              :aria-selected="activeTab === tab.id ? 'true' : 'false'"
              :data-workbench-tab="tab.id"
              @click="activeTab = tab.id"
            >
              <Icon :name="tab.icon" :size="15" />
              <span>{{ tab.label }}</span>
              <small v-if="typeof tab.count === 'number'" class="pf-pane-tab__count pf-tabular">{{ tab.count }}</small>
            </button>
          </div>

          <div class="pf-pane-content">
            <div v-if="activeTab === 'report' && (captionNoteDraft || captionEnabled)" class="pf-caption-note-dock">
              <div style="display: flex; align-items: center; justify-content: space-between; gap: 8px; margin-bottom: 6px;">
                <strong style="font-size: var(--fs-13);">字幕引用学习笔记</strong>
                <div class="pf-inline-actions">
                  <button v-if="currentSource.kind === 'INTERVIEW' && captionNoteDraft" type="button" class="btn btn-primary btn-sm" data-save-interview-note @click="saveInterviewNote">保存本地笔记</button>
                  <button v-if="captionNoteDraft" type="button" class="btn btn-ghost btn-sm" @click="captionNoteDraft = ''">清空草稿</button>
                </div>
              </div>
              <textarea v-model="captionNoteDraft" rows="2" class="pf-input" data-caption-note-input placeholder="点击播放器字幕条「笔记」后自动带入带时间戳引用，可在此补充学习笔记"></textarea>
            </div>
            <CourseStudy
              :position-ms="currentMs"
              v-show="activeTab === 'report'"
              :key="sourceKey"
              :source="studySource"
              :token="token"
              :captions="captionList"
              :caption-tracks="currentSource.captionTracks || []"
              :caption-language="captionLanguage"
              @change-caption-language="lang => { captionLanguage = lang; }"
              @seek="seekTo"
              @retry="refreshTick++"
              @open-interview="openInterviewFromCard"
              @open-course="openCourse"
            />

            <KeyframeFilmstrip
              v-if="activeTab === 'keyframes'"
              :video-id="currentSource.id"
              :source-version="currentSource.source_version"
              :token="token"
              :demo-mode="demoMode"
              :is-real="currentSource.isReal"
              :chapters="currentSource.chapters || []"
              :keyframes="currentSource.keyframes || []"
              :current-ms="currentMs"
              @seek="seekTo"
            />

            <section v-if="activeTab === 'danmu'" class="pf-danmu-panel" data-workbench-panel="danmu">
              <header class="pf-report-banner">
                <div>
                  <button v-if="danmuStream.historyError.value" type="button" class="btn btn-ghost btn-sm" @click="danmuStream.cover(currentMs, true)">历史弹幕加载失败，点击重试</button>
                  <h3>实时弹幕互动 <small class="pf-tabular">共 {{ danmuStream.items.value.length }} 条</small></h3>
                  <p class="muted">点击任意弹幕即可跳播至对应秒数。弹幕为观众观点，不写入原片事实。</p>
                </div>
                <div class="pf-review-filters" aria-label="弹幕视图">
                  <button type="button" :aria-pressed="danmuViewMode === 'live'" @click="danmuViewMode = 'live'">实时弹幕流</button>
                  <button type="button" :aria-pressed="danmuViewMode === 'insight'" @click="danmuViewMode = 'insight'">观众反馈洞察</button>
                </div>
                <div v-if="danmuViewMode === 'live'" class="pf-review-filters" aria-label="筛选弹幕">
                  <button type="button" :aria-pressed="!danmuQuestionsOnly" @click="danmuQuestionsOnly = false">全部</button>
                  <button type="button" :aria-pressed="danmuQuestionsOnly" @click="danmuQuestionsOnly = true">仅看提问</button>
                </div>
              </header>
              <AudienceFeedbackPanel
                v-if="danmuViewMode === 'insight'"
                :source-version="currentSource.source_version"
                :is-owner="viewerId !== null && String(viewerId) === String(currentSource.owner_id)"
                :video-id="currentSource.id"
                :token="token"
                :demo-mode="demoMode"
                :is-real="currentSource.isReal"
                :items="audienceFeedbackItems"
                :current-ms="currentMs"
                :max-ms="currentSource.duration_ms"
                @seek="seekTo"
              />
              <template v-else>
              <div class="pf-opinion-disclaimer" role="note">
                <Icon name="info" :size="15" />
                <span>弹幕仅反映观众即时讨论与提问，不写入作品事实索引或个人面试复盘数据。</span>
              </div>
              <ul v-if="filteredDanmuList.length" class="pf-danmu-list" data-danmu-sidebar-list>
                <li v-for="item in filteredDanmuList" :key="item.danmu_id">
                  <button type="button" class="pf-danmu-row" :class="{ 'is-self': item.is_self }" :data-danmu-row="item.danmu_id" @click="seekDanmu(item)">
                    <time class="pf-time-pill pf-tabular">{{ formatStamp(item.playback_ms) }}</time>
                    <span class="pf-danmu-row__text">{{ item.text }}</span>
                    <span v-if="isQuestionDanmu(item.text)" class="pf-badge pf-badge--accent">提问</span>
                    <span v-if="item.is_self" class="pf-badge pf-badge--brand">我发送的</span>
                  </button>
                </li>
              </ul>
              <p v-else class="pf-empty-inline muted">暂无弹幕，可在播放器下方发射第一条。</p>
              </template>
            </section>

            <EvidenceDiagnostics
              v-else-if="activeTab === 'evidence'"
              :key="'evidence-' + sourceKey"
              :token="token"
              :demo-mode="demoMode"
              :video-id="currentSource.kind === 'VIDEO' ? currentSource.id : ''"
              :segments="currentSource.segments || []"
              :initial-report="currentSource.evidence_report"
              @seek="seekTo"
            />

            <UploadAndImportPanel
              v-else-if="activeTab === 'import'"
              :token="token"
              :demo-mode="demoMode"
              @imported="emit('imported', $event)"
            />
          </div>
        </div>

        <!-- S14 P0 修复：课程播放页左列直挂楼中楼评论区（支持时间码点击跳播、编辑、点赞） -->
        <p v-if="watchAuthPrompt" class="message" role="status" data-watch-auth-prompt>{{ watchAuthPrompt }}</p>
        <div ref="commentsSection" tabindex="-1" class="panel panel-compact pf-watch-comments-card" data-watch-comment-section>
          <CommentThread
            :next-cursor="commentCursor"
            @load-more="loadMoreComments"
            @load-replies="loadReplies"
            :comments="watchComments"
            :total-active="watchCommentsTotal"
            :busy="watchCommentBusy"
            :can-post="Boolean(token || demoMode)"
            :can-pin="demoMode || (Boolean(token) && viewerId !== null && String(viewerId) === String(currentSource.owner_id))"
            :video-owner-id="currentSource.owner_id"
            :max-ms="currentSource.duration_ms || undefined"
            :current-ms="currentMs"
            :sort="watchCommentSort"
            @sort-change="s => { watchCommentSort = s; void loadWatchComments(currentSource.id, s); }"
            @submit="onWatchPostComment"
            @edit="onWatchEditComment"
            @delete="onWatchDeleteComment"
            @toggle-pin="onWatchTogglePin"
            @toggle-like="onWatchToggleCommentLike"
            @seek="seekTo"
          />
        </div>
      </div>

      <!-- 右侧 380px 现代视频社区经典栏：UP主信息卡 · 伴随个人助手快捷卡 · 可折叠弹幕抽屉 · 竖排推荐缩略图 -->
      <aside class="pf-ui-watch-side" aria-label="创作者、个人助手与推荐课程">
        <section class="pf-ui-up-card" data-watch-up-card>
          <button type="button" class="pf-ui-up-card__avatar" :title="`进入 ${currentSource.author_name} 空间`" @click="currentSource.owner_id && emit('open-space', currentSource.owner_id)">
            {{ authorInitial }}
          </button>
          <div class="pf-ui-up-card__info">
            <button type="button" class="pf-ui-up-card__name" @click="currentSource.owner_id && emit('open-space', currentSource.owner_id)">
              <strong>{{ currentSource.author_name }}</strong>
              <span class="pf-ui-up-tag">UP</span>
            </button>
            <p class="pf-ui-up-card__bio">{{ currentSource.author_bio }}</p>
            <div class="pf-ui-up-card__foot">
              <small v-if="currentSource.follower_count" class="muted pf-tabular">{{ formatCount(currentSource.follower_count) }} 粉丝</small>
              <button
                type="button"
                class="btn btn-sm"
                :class="courseFollowing ? 'btn-ghost' : 'btn-primary'"
                :disabled="followBusy"
                data-watch-follow-btn
                @click="toggleCourseFollow"
              >
                {{ courseFollowing ? '已关注' : '+ 关注' }}
              </button>
            </div>
          </div>
        </section>

        <section class="pf-ui-docked-assistant" data-docked-assistant>
          <div class="pf-ui-docked-assistant__head">
            <span class="pf-ui-docked-assistant__title"><Icon name="sparkle" :size="15" />个人助手</span>
            <span class="pf-ui-docked-assistant__time pf-tabular">{{ formatStamp(currentMs) }}</span>
            <button type="button" class="pf-ui-docked-assistant__open" :title="dockedChatOpen ? '收起内嵌对话' : '原地展开对话'" @click="dockedChatOpen = !dockedChatOpen">
              {{ dockedChatOpen ? '−' : '+' }}
            </button>
            <button type="button" class="pf-ui-docked-assistant__open" aria-label="打开全页个人助手" title="打开全页助手" data-docked-open-full-assistant @click="openFullAssistant">↗</button>
          </div>
          <p class="muted pf-ui-docked-assistant__sub">已自动锁定当前课程与播放时间锚点，点击一键提问或直接在下方对话：</p>
          <div class="pf-ui-docked-assistant__prompts">
            <button type="button" class="pf-ui-docked-prompt" @click="dockedChatOpen = true; triggerDockedPrompt('这件作品的弹幕有多少条，哪一段讨论最多？')">
              查看弹幕密集时段
            </button>
            <button v-if="captionList.length" type="button" class="pf-ui-docked-prompt" @click="dockedChatOpen = true; triggerDockedPrompt('把当前片段整理成 60 秒面试口播复习卡')">
              生成 60 秒面试口播卡
            </button>
          </div>
          <div v-if="dockedChatOpen" class="pf-ui-docked-chat" data-docked-inline-chat>
            <div v-if="dockedMessages.length" class="pf-ui-docked-chat__list">
              <div v-for="m in dockedMessages" :key="m.id" class="pf-ui-docked-msg" :class="`is-${m.role}`">
                <p>{{ m.text }}</p>
                <div v-if="m.citations?.length" class="pf-ui-docked-cites">
                  <button v-for="(c, idx) in m.citations" :key="idx" type="button" class="pf-time-pill pf-tabular" @click="seekTo(c.start_ms || 0)">
                    {{ formatStamp(c.start_ms || 0) }} {{ String(c.text || '').slice(0, 14) }}
                  </button>
                </div>
                <button
                  v-if="m.attemptId"
                  type="button"
                  class="pf-trace-deeplink"
                  data-docked-open-trace
                  @click="emit('open-trace', m.attemptId)"
                >
                  查看执行过程 ↗
                </button>
              </div>
            </div>
            <form class="pf-ui-docked-form" @submit.prevent="sendDockedPrompt()">
              <input v-model="dockedInput" type="text" placeholder="针对当前时间点直接提问…" aria-label="内嵌伴随助手提问" />
              <button type="submit" class="btn btn-primary btn-sm" :disabled="dockedSending || !dockedInput.trim()">
                {{ dockedSending ? '…' : '发' }}
              </button>
            </form>
          </div>
        </section>

        <!-- 课程多 P 合集 / 章节选集卡 -->
        <section v-if="activeSeries || (currentSource.chapters && currentSource.chapters.length)" class="pf-ui-danmu-drawer" data-course-series-drawer>
          <button
            type="button"
            class="pf-ui-danmu-drawer__summary"
            :aria-expanded="seriesDrawerOpen ? 'true' : 'false'"
            @click="seriesDrawerOpen = !seriesDrawerOpen"
          >
            <span>{{ activeSeries ? `合集选集（${activeSeries.items.length}P）` : `课程章节大纲（${currentSource.chapters.length} 节）` }}</span>
            <small class="muted">{{ seriesDrawerOpen ? '收起' : '展开' }}</small>
          </button>
          <div v-if="seriesDrawerOpen" class="pf-ui-series-list">
            <template v-if="activeSeries">
              <p class="pf-ui-series-title muted">{{ activeSeries.title }}</p>
              <button
                v-for="ep in activeSeries.items"
                :key="ep.video_id"
                type="button"
                class="pf-ui-series-row"
                :class="{ 'is-active': ep.video_id === currentSource.id }"
                @click="selectRelatedVideo(ep)"
              >
                <span class="pf-badge pf-badge--neutral pf-tabular">P{{ ep.position }}</span>
                <span class="pf-ui-series-row__name">{{ ep.title }}</span>
                <time class="muted pf-tabular">{{ formatDuration(ep.duration_ms || 0) }}</time>
              </button>
            </template>
            <template v-else>
              <select v-if="pageCount > 1" v-model="chapterPage" aria-label="章节大纲片段范围">
                <option v-for="n in pageCount" :key="n" :value="n-1">第 {{ (n-1)*chapterPageSize+1 }}–{{ Math.min(n*chapterPageSize,chapters.length) }} 段</option>
              </select>
              <button
                v-for="ch in visibleChapters"
                :key="ch.id"
                type="button"
                class="pf-ui-series-row"
                :class="{ 'is-active': currentMs >= (ch.start_ms || 0) && currentMs < (ch.end_ms || Infinity) }"
                @click="seekTo(ch.start_ms || 0)"
              >
                <time class="pf-time-pill pf-tabular">{{ formatStamp(ch.start_ms || 0) }}</time>
                <span class="pf-ui-series-row__name">{{ ch.title }}</span>
              </button>
            </template>
          </div>
        </section>

        <section class="pf-ui-danmu-drawer" data-danmu-drawer>
          <button
            type="button"
            class="pf-ui-danmu-drawer__summary"
            :aria-expanded="danmuDrawerOpen ? 'true' : 'false'"
            data-danmu-drawer-toggle
            @click="danmuDrawerOpen = !danmuDrawerOpen"
          >
            <span>弹幕列表（<span class="pf-tabular">{{ danmuStream.items.value.length }}</span> 条）</span>
            <small class="muted">{{ danmuDrawerOpen ? '收起' : '展开' }}</small>
          </button>
          <div v-if="danmuDrawerOpen" class="pf-ui-danmu-table" data-danmu-drawer-body>
            <input
              v-model="danmuDrawerQuery"
              type="search"
              class="pf-danmu-drawer-search"
              placeholder="搜索弹幕关键字跳播…"
              aria-label="过滤弹幕列表"
              data-danmu-drawer-search
            />
            <button
              v-for="item in drawerDanmuItems"
              :key="`dr-${item.danmu_id}`"
              type="button"
              class="pf-ui-danmu-table__row"
              @click="seekTo(item.playback_ms)"
            >
              <time class="pf-tabular muted">{{ formatStamp(item.playback_ms) }}</time>
              <span class="pf-ui-danmu-table__text">{{ item.text }}</span>
              <span v-if="isQuestionDanmu(item.text)" class="pf-badge pf-badge--accent">问</span>
            </button>
            <p v-if="!drawerDanmuItems.length" class="pf-empty-inline muted">
              {{ danmuDrawerQuery.trim() ? '未找到匹配关键字的弹幕。' : '暂无弹幕，可在播放器下方发射第一条。' }}
            </p>
          </div>
        </section>

        <section v-if="relatedLocalCourses.length" class="pf-ui-related-panel" data-related-courses>
          <h4>推荐作品</h4>
          <div class="pf-ui-related-list">
            <button
              v-for="item in relatedLocalCourses"
              :key="item.video_id || item.id"
              type="button"
              class="pf-ui-related-card"
              @click="selectRelatedVideo(item)"
            >
              <div class="pf-ui-related-card__thumb">
                <img v-if="item.cover_url" :src="item.cover_url" :alt="item.title" loading="lazy" />
                <span
                  v-else-if="item.cover_sprite?.sprite_url"
                  class="pf-ui-related-card__sprite"
                  :style="{
                    backgroundImage: `url(${item.cover_sprite.sprite_url})`,
                    backgroundSize: `${item.cover_sprite.sprite_cols * 100}% ${item.cover_sprite.sprite_rows * 100}%`,
                    backgroundPosition: `${item.cover_sprite.sprite_cols > 1 ? (item.cover_sprite.sprite_col / (item.cover_sprite.sprite_cols - 1)) * 100 : 0}% ${item.cover_sprite.sprite_rows > 1 ? (item.cover_sprite.sprite_row / (item.cover_sprite.sprite_rows - 1)) * 100 : 0}%`,
                  }"
                  role="img"
                  :aria-label="item.title"
                ></span>
                <span v-else class="pf-ui-related-card__fallback"><Icon :name="(item.media_kind || item.mediaKind) === 'MP3' ? 'mic' : 'video'" :size="18" /></span>
                <span class="pf-ui-related-card__dur pf-tabular">{{ formatDuration(item.duration_ms || 0) }}</span>
              </div>
              <div class="pf-ui-related-card__meta">
                <strong class="pf-ui-related-card__title">{{ item.title }}</strong>
                <span class="pf-ui-related-card__up"><span class="pf-ui-up-tag">UP</span> {{ item.author_name || '学习社区' }}</span>
                <small class="muted pf-tabular">▶ {{ formatCount(item.play_count || 0) }} · 💬 {{ formatCount(item.danmu_count || 0) }}</small>
              </div>
            </button>
          </div>
        </section>
      </aside>
    </div>

    <!-- 私有面试复盘模式：保留 PitayaFlow 双轨复盘高密度工作台 -->
    <div v-else class="pf-dual-grid" :class="{ 'is-widescreen': widescreen }">
      <div class="pf-dual-pane pf-dual-pane--left" aria-label="媒体播放与章节轨道">
        <article ref="stageCardRef" class="pf-stage-card" data-workbench-player>
          <div class="pf-stage-visual">
            <div class="pf-stage-visual__top">
              <span class="pf-badge pf-badge--brand">面试原声</span>
              <span class="pf-stage-clock pf-tabular">{{ formatStamp(currentMs) }} / {{ formatStamp(currentSource.duration_ms || 0) }}</span>
              <button type="button" class="btn btn-ghost btn-sm" data-interview-open-full-assistant @click="openFullAssistant">全页助手 ↗</button>
            </div>
            <h2 class="pf-stage-visual__title" data-workbench-source-title>{{ currentSource.title }}</h2>
            <small class="pf-media-info-badge" data-media-info>{{ mediaInfoLabel }}</small>
            <p class="pf-stage-visual__hint">{{ currentSource.subtitle || '原始音视频是唯一事实依据；点击下方章节或右侧任一时间戳即时跳转定位。' }}</p>
            <div v-if="(currentSource.playbackUrl || syntheticStream) && mediaMountAllowed" class="pf-stage-media" :key="sourceKey">
              <video
                v-if="currentSource.mediaKind === 'MP4' || syntheticStream"
                ref="mediaEl"
                class="pf-stage-video"
                :src="currentSource.streamSources?.length ? undefined : unifiedPlayer.activeSrc.value || undefined"
                :srcObject="syntheticStream"
                :poster="currentSource.cover_url || undefined"
                playsinline
                preload="metadata"
                :crossorigin="mediaCrossOrigin"
                @loadedmetadata="onMetadata" @seeked="onSeeked"
                @timeupdate="onMediaTimeUpdate"
                @play="playing = true"
                @pause="onPause"
                @ended="onPause"
                @error="onMediaError"
              >
                <source v-for="source in currentSource.streamSources" :key="source.url" :src="source.url" :type="source.type" @error="onStreamSourceError(source.url)" />
                <track v-if="captionTrackUrl" :src="captionTrackUrl" :ref="prepareTrack" kind="subtitles" srclang="zh" label="字幕" @load="$event.target.track.mode = 'hidden'" />
              </video>
              <audio
                v-else
                ref="mediaEl"
                class="pf-stage-audio"
                :src="currentSource.streamSources?.length ? undefined : unifiedPlayer.activeSrc.value"
                preload="metadata"
                :crossorigin="mediaCrossOrigin"
                @loadedmetadata="onMetadata" @seeked="onSeeked"
                @timeupdate="onMediaTimeUpdate"
                @play="playing = true"
                @pause="onPause"
                @ended="onPause"
                @error="onMediaError"
              >
                <source v-for="source in currentSource.streamSources" :key="source.url" :src="source.url" :type="source.type" @error="onStreamSourceError(source.url)" />
              </audio>
            </div>
            <small v-if="currentSource.licenseAttribution" class="pf-media-license" data-media-license>{{ currentSource.licenseAttribution }}</small>
              <div v-if="activeCaption" class="pf-caption-overlay pf-caption-overlay--inline" data-caption-overlay>
                <span class="pf-caption-overlay__text">{{ activeCaption.text }}</span>
                <span v-if="activeCaption.original_text" class="pf-caption-overlay__original">{{ activeCaption.original_text }}</span>
                <span class="pf-caption-overlay__meta">{{ captionOrigin(activeCaption) }} · {{ formatStamp(activeCaption.start_ms) }}</span>
                <div class="pf-caption-overlay__actions">
                  <button type="button" class="pf-caption-action" @click="copyActiveCaption">复制</button>
                  <button type="button" class="pf-caption-action" @click="quoteCaptionToNote">笔记</button>
                  <button v-if="isCourse" type="button" class="pf-caption-action" @click="quoteCaptionToDanmu">弹幕</button>
                </div>
              </div>
            <div v-if="!syntheticStream && syntheticEngine && syntheticEngine.canvas" ref="syntheticCanvasHost" class="pf-stage-media pf-synthetic-canvas-stage" role="img" aria-label="合成板书舞台"></div>
            <div v-if="!syntheticStream && !syntheticEngine && (!currentSource.playbackUrl || currentSource.mediaKind !== 'MP4')" class="pf-stage-wave" role="group" aria-label="音频动态波形（点击定位）">
              <button
                v-for="(bar, idx) in dynamicWaveformBars"
                :key="idx"
                type="button"
                class="pf-stage-wave__bar"
                :class="[`is-role-${String(bar.role || 'me').toLowerCase()}`, { 'is-passed': (idx / dynamicWaveformBars.length) * 100 <= progressPct }]"
                :style="{ height: `${bar.height}%` }"
                :title="`跳至 ${formatStamp(bar.ms)}`"
                :aria-label="`跳至 ${formatStamp(bar.ms)}`"
                @click="seekTo(bar.ms)"
              ></button>
            </div>
          </div>
          <p v-if="playbackError || historyError" class="pf-playback-warning" role="status">
            <span>{{ playbackError || historyError }}</span>
            <button v-if="playbackError" type="button" class="btn btn-ghost btn-sm" data-playback-retry @click="retryPlayback">重试</button>
          </p>
          <div class="pf-player-controls">
            <button type="button" :disabled="!mediaMountAllowed" class="btn btn-primary btn-sm pf-play-btn" data-workbench-play @click="togglePlay">
              <Icon :name="playing ? 'pause' : 'play'" :size="15" />{{ playing ? '暂停' : (hasNativeMedia || currentSource.isReal) ? '播放' : '模拟播放' }}
            </button>
            <div class="pf-scrubber-wrap">
              <input
                type="range"
                class="pf-scrubber"
                min="0"
                :max="currentSource.duration_ms || 1000"
                :value="currentMs"
                aria-label="播放进度"
                data-workbench-scrubber
                @input="onScrub"
              />
            </div>
            <div class="pf-time-pair pf-tabular">
              <span class="pf-time-readout" data-workbench-time>{{ formatStamp(currentMs) }}</span>
              <span class="pf-time-sep">/</span>
              <span class="pf-time-total">{{ formatStamp(currentSource.duration_ms || 0) }}</span>
            </div>
            <select v-model.number="playbackRate" class="pf-rate-select pf-tabular" aria-label="播放倍速">
              <option v-for="rate in PLAYBACK_RATES" :key="rate" :value="rate">{{ rate.toFixed(rate % 1 === 0 ? 1 : 2) }}x</option>
            </select>
            <button type="button" class="btn btn-ghost btn-sm pf-cc-btn" :class="{ 'is-active': captionEnabled }" :disabled="!captionList.length" :aria-pressed="captionEnabled" :title="captionList.length ? '切换实时字幕' : '暂无字幕'" @click="toggleCaptions">CC</button>
            <button v-if="captionList.length" type="button" class="btn btn-ghost btn-sm" data-export-vtt @click="exportCaptionsVtt">导出 VTT</button>
            <button v-if="captionList.length" type="button" class="btn btn-ghost btn-sm" data-export-caption-md @click="exportCaptionNotes">导出引用笔记 MD</button>
            <button type="button" class="btn btn-ghost btn-sm pf-ui-player-icon-btn" :aria-label="muted ? '取消静音' : '静音'" title="静音 (M)" @click="toggleMute">
              <Icon :name="muted ? 'volume-mute' : 'volume'" :size="15" />
            </button>
            <input
              type="range"
              class="pf-ui-volume-slider"
              min="0"
              max="1"
              step="0.05"
              :value="muted ? 0 : volume"
              aria-label="音量"
              @input="setVolumeLevel($event.target.value)"
            />
            <button v-if="syntheticStream || (currentSource.playbackUrl && currentSource.mediaKind === 'MP4')" type="button" class="btn btn-ghost btn-sm pf-ui-player-icon-btn" aria-label="画中画" title="画中画" @click="togglePictureInPicture">
              <Icon name="layers" :size="14" />
            </button>
            <button type="button" class="btn btn-ghost btn-sm pf-ui-player-icon-btn" aria-label="截帧记笔记" title="截帧并锚定当前时间码" data-workbench-snapshot @click="captureVideoFrame">
              <Icon name="camera" :size="15" />
            </button>
            <button type="button" class="btn btn-ghost btn-sm pf-ui-player-icon-btn" :class="{ 'is-active': widescreen }" :aria-label="widescreen ? '退出宽屏' : '宽屏模式'" title="宽屏模式 (T)" data-workbench-widescreen @click="widescreen = !widescreen">
              <Icon name="columns" :size="15" />
            </button>
            <button type="button" class="btn btn-ghost btn-sm pf-ui-player-icon-btn" aria-label="快捷键帮助" title="快捷键 (?)" data-hotkey-help-btn @click="showHotkeyModal = true">
              <Icon name="keyboard" :size="15" />
            </button>
            <button type="button" class="btn btn-ghost btn-sm pf-ui-player-icon-btn" aria-label="全屏播放" title="全屏 (F)" @click="toggleFullscreen">
              <Icon name="maximize" :size="15" />
            </button>
          </div>
        </article>

        <div v-if="capturedFrame" class="pf-snapshot-bar" data-captured-frame>
          <img v-if="capturedFrame.dataUrl" :src="capturedFrame.dataUrl" :alt="`音视频截帧 ${capturedFrame.stamp}`" class="pf-snapshot-thumb" />
          <div class="pf-snapshot-meta">
            <strong>已截取画面 · <span class="pf-tabular">{{ capturedFrame.stamp }}</span></strong>
            <small class="muted">可下载截帧图片或在下方复盘区引用该时间码。</small>
          </div>
          <div class="pf-inline-actions">
            <a v-if="capturedFrame.dataUrl" :href="capturedFrame.dataUrl" :download="`pitayaflow-frame-${capturedFrame.stamp.replace(/:/g, '-')}.png`" class="btn btn-primary btn-sm">下载 PNG</a>
            <button type="button" class="btn btn-ghost btn-sm" @click="capturedFrame = null">关闭</button>
          </div>
        </div>

        <TimelineTrack
          :chapters="currentSource.chapters || []"
          :current-ms="currentMs"
          :duration-ms="currentSource.duration_ms || 0"
          @seek="seekTo"
        />
      </div>

      <!-- 右栏：面试复盘标签页（结构化报告 · 证据核验 · 上传导入） -->
      <div class="pf-dual-pane pf-dual-pane--right" aria-label="报告核验与导入工作区">
        <div class="pf-pane-tabs" role="tablist" aria-label="工作台右侧标签页">
          <button
            v-for="tab in TABS"
            :key="tab.id"
            type="button"
            role="tab"
            class="pf-pane-tab"
            :class="{ 'is-active': activeTab === tab.id }"
            :aria-selected="activeTab === tab.id ? 'true' : 'false'"
            :data-workbench-tab="tab.id"
            @click="activeTab = tab.id"
          >
            <Icon :name="tab.icon" :size="15" />
            <span>{{ tab.label }}</span>
            <small v-if="typeof tab.count === 'number'" class="pf-pane-tab__count pf-tabular">{{ tab.count }}</small>
          </button>
        </div>

        <div class="pf-pane-content">
          <section v-if="activeTab === 'report'" class="pf-report-panel" data-workbench-panel="report">
            <header class="pf-report-banner">
              <div>
                <h3>逐题复盘 <small v-if="currentSource.revision">转写 v{{ currentSource.revision }}</small></h3>
                <p class="muted">作答状态只描述录音中的回应。练习建议需自行核实。</p>
              </div>
              <div v-if="questions.length" class="pf-review-filters" aria-label="筛选题目">
                <button type="button" :aria-pressed="!showGaps" @click="showGaps = false">全部 {{ questions.length }}</button>
                <button type="button" :aria-pressed="showGaps" @click="showGaps = true">待核对 {{ gaps.length }}</button>
              </div>
            </header>
            <section v-if="isCourse" class="pf-caption-note-dock" data-caption-note-dock>
              <div class="pf-subcard__head"><strong>字幕引用笔记</strong><span class="muted">{{ captionCopyNotice || (captionList.length ? 'CC 开启后可引用当前句段' : '暂无字幕') }}</span></div>
              <textarea v-model="captionNoteDraft" rows="2" class="pf-input" data-caption-note-input placeholder="引用字幕后可在这里继续补充学习笔记"></textarea>
              <button v-if="currentSource.kind === 'INTERVIEW'" type="button" class="btn btn-primary btn-sm" data-save-interview-note @click="saveInterviewNote">保存本地笔记</button>
            </section>

            <!-- 轨 A 确定性表达节奏与跨场薄弱点雷达（零模型消耗） -->
            <SpeechFlowRadarPanel
              :media-id="currentSource.id"
              :token="token"
              :demo-mode="demoMode"
              :is-real="currentSource.isReal"
              :segments="currentSource.segments || []"
              :questions="questions"
              @seek="seekTo"
            />

            <!-- 超长材料按题摘录预览（UTF-8 字节预算透明披露） -->
            <MaterialExcerptDrawer
              :media-id="currentSource.id"
              :questions="questions"
              :demo-materials="currentSource.materials || []"
              :token="token"
              :demo-mode="demoMode"
              :is-real="currentSource.isReal"
            />

            <p v-if="currentSource.loading" class="muted">正在拉取最新复盘与片段证据…</p>
            <p v-else-if="currentSource.loadError" class="message alert-error" role="alert">
              <Icon name="alert" /><span>{{ currentSource.loadError }}</span><button type="button" class="btn btn-sm" @click="retryPlayback">重试</button>
            </p>

            <div v-else-if="!currentSource.questions?.length" class="pf-empty-inline" data-workbench-no-review>
              <p><strong>{{ currentSource.stale ? '输入已更新，旧版报告已收起' : '还没有逐题复盘报告' }}</strong></p>
              <p class="muted">{{ currentSource.stale ? '请到单场复盘查看历史，核对转写、题界、材料与练习稿后重新生成。' : '完成转写与说话人确认后，在单场复盘生成报告。' }}</p>
              <div v-if="currentSource.kind === 'INTERVIEW' && currentSource.rawRef" class="pf-inline-actions pf-center-actions">
                <button type="button" class="btn btn-primary btn-sm" @click="emit('open-session', currentSource.rawRef)">
                  <Icon name="target" :size="15" />前往单场复盘生成报告
                </button>
              </div>
            </div>

            <p v-else-if="!visibleQuestions.length" class="pf-empty-inline">当前没有需要核对的题目。</p>
            <div v-else class="pf-question-stack">
              <article
                v-for="q in visibleQuestions"
                :key="q.id"
                class="pf-report-card"
                :data-report-question="q.id"
              >
                <div class="pf-report-card__head">
                  <span class="q-index pf-tabular">Q{{ q.number }}</span>
                  <h4>{{ q.title }}</h4>
                  <span class="status-badge" :class="q.status">{{ questionStatusLabel(q.status) }}</span>
                  <button
                    type="button"
                    class="pf-time-pill pf-tabular"
                    v-if="Number.isFinite(q.start_ms)"
                    :data-report-jump="q.id"
                    @click="seekTo(q.start_ms)"
                  >
                    <Icon name="play" :size="11" />{{ formatStamp(q.start_ms || 0) }}
                  </button>
                </div>

                <blockquote v-if="q.quote_text" class="pf-report-quote" @click="seekTo(q.start_ms)">
                  <small v-if="q.quote_kind">{{ q.quote_kind }}</small>「{{ q.quote_text }}」
                </blockquote>

                <div class="qa-grid">
                  <div class="qa-box covered">
                    <span class="qa-label">已覆盖要点</span>
                    <ul v-if="q.covered_points?.length" class="pf-plain-list">
                      <li v-for="(pt, idx) in q.covered_points" :key="idx">
                        <button
                          v-if="typeof pt === 'object' && pt !== null && pt.start_ms != null"
                          type="button"
                          class="quote-btn compact"
                          @click="seekTo(pt.start_ms)"
                        >
                          {{ pt.summary }}
                        </button>
                        <span v-else>{{ typeof pt === 'string' ? pt : (pt?.summary || pt?.quote || '') }}</span>
                      </li>
                    </ul>
                    <span v-else class="muted">无明确覆盖项</span>
                  </div>

                  <div class="qa-box gap">
                    <span class="qa-label">缺口 / 待核对</span>
                    <ul v-if="q.gaps?.length" class="pf-plain-list">
                      <li v-for="(gap, idx) in q.gaps" :key="idx">{{ gap }}</li>
                    </ul>
                    <span v-else class="muted">暂无明显缺口</span>
                  </div>
                </div>

                <section v-if="q.quality_diagnosis?.ai_label === 'AI_SUGGESTION'" class="quality-diagnosis" data-workbench-quality-diagnosis>
                  <div class="pf-report-card__head">
                    <strong><Icon name="sparkle" :size="13" />轨 B AI 质量诊断</strong>
                    <span class="pf-badge pf-badge--accent">AI_SUGGESTION</span>
                    <span class="pf-badge">{{ RELEVANCE_LABELS[q.quality_diagnosis.relevance_flag] || q.quality_diagnosis.relevance_flag }}</span>
                    <span class="pf-badge">{{ TIER_LABELS[q.quality_diagnosis.diagnostic_tier] || q.quality_diagnosis.diagnostic_tier }}</span>
                  </div>
                  <p>考察意图：{{ q.quality_diagnosis.question_intent }}</p>
                  <p v-if="q.quality_diagnosis.technical_risks?.length">技术风险：{{ q.quality_diagnosis.technical_risks.join('；') }}</p>
                  <p v-if="q.quality_diagnosis.star_gaps?.length">STAR 缺口：{{ q.quality_diagnosis.star_gaps.join('；') }}</p>
                  <small class="muted">{{ q.quality_diagnosis.disclaimer || 'AI 诊断建议仅供参考，不代表客观事实或录音评分' }}</small>
                </section>

                <GapCourseLinksPanel
                  v-if="currentSource.kind === 'INTERVIEW' && q.gaps?.length"
                  :media-id="currentSource.id"
                  :question-id="q.id"
                  :question-text="q.title"
                  :gaps="q.gaps"
                  :token="token"
                  :demo-mode="demoMode"
                  :is-real="currentSource.isReal"
                  :allow-demo-save="true"
                  @open-course="openCourse"
                  @card-created="onGapCardCreated(q.id)"
                />
                <p v-if="gapCardNoticeByQuestion[q.id]" class="muted" role="status">{{ gapCardNoticeByQuestion[q.id] }}</p>
                <div v-if="demoMode && demoCardsForQuestion(q).length" class="pf-demo-saved-cards" data-demo-saved-gap-cards>
                  <small class="muted">本页签已存公开课补课依据（{{ demoCardsForQuestion(q).length }} 张）：</small>
                  <span v-for="card in demoCardsForQuestion(q)" :key="card.card_id" class="pf-badge pf-badge--ok">
                    {{ card.video_title }} · {{ formatStamp(card.start_ms || 0) }}
                  </span>
                </div>

                <p v-if="q.advice" class="pf-advice-note"><Icon name="sparkle" :size="14" />{{ q.advice }}</p>

                <div v-if="currentSource.isReal" class="pf-practice-inline">
                  <p v-if="q.practice_prompt"><strong>练习建议</strong> · {{ q.practice_prompt }}</p>
                  <p v-if="q.practice_outline" class="muted">{{ q.practice_outline }}</p>
                  <div class="pf-inline-actions">
                    <button type="button" class="btn btn-sm" :data-open-question="q.id"
                      @click="emit('open-session', currentSource.rawRef, {mediaId: currentSource.id, taskId: currentSource.reviewTaskId, questionId: q.id, ...(currentSource.allowPracticeStale ? {allowPracticeStale: true} : {})})">
                      <Icon name="edit" :size="14" />打开本题与练习稿
                    </button>
                    <button type="button" class="btn btn-ghost btn-sm" :data-toggle-practice-diff="q.id" @click="togglePractice(q.id)">
                      <Icon name="columns" :size="14" />{{ openPracticeId === q.id ? '收起原回答对照' : '原回答 vs 练习稿对照' }}
                    </button>
                  </div>
                  <div v-if="openPracticeId === q.id" class="pf-practice-drawer">
                    <textarea
                      v-model="practiceDrafts[q.id]"
                      rows="3"
                      placeholder="在此试写新版口述稿，点击下方按钮调用服务端零打分对比原回答与缺口覆盖…"
                      :data-practice-draft-input="q.id"
                    ></textarea>
                    <PracticeDiffPanel
                      :media-id="currentSource.id"
                      :question-id="q.id"
                      :original-answer="questionOriginalAnswer(q)"
                      :revised-answer="practiceDrafts[q.id] || ''"
                      :gaps="q.gaps || []"
                      :token="token"
                      :demo-mode="demoMode"
                      :is-real="currentSource.isReal"
                      :show-repractice-check="true"
                    />
                  </div>
                </div>
                <div v-else-if="q.practice_prompt || q.gaps?.length" class="pf-practice-inline">
                  <button type="button" class="btn btn-ghost btn-sm" :data-toggle-practice-diff="q.id" @click="togglePractice(q.id)">
                    <Icon name="edit" :size="14" />{{ openPracticeId === q.id ? '收起追问练习与对照' : '展开追问练习与对照' }}
                  </button>
                  <div v-if="openPracticeId === q.id" class="pf-practice-drawer">
                    <p v-if="q.practice_prompt"><strong>追问场景：</strong>{{ q.practice_prompt }}</p>
                    <p v-if="q.practice_outline" class="muted"><strong>参考结构：</strong>{{ q.practice_outline }}</p>
                    <textarea
                      v-model="practiceDrafts[q.id]"
                      rows="3"
                      placeholder="输入新版口述草稿（体验草稿仅在当前页面保留，可点击下方对照原回答与缺口变化）…"
                      :data-practice-draft-input="q.id"
                    ></textarea>
                    <PracticeDiffPanel
                      :media-id="currentSource.id"
                      :question-id="q.id"
                      :original-answer="questionOriginalAnswer(q)"
                      :revised-answer="practiceDrafts[q.id] || ''"
                      :gaps="q.gaps || []"
                      :token="token"
                      :demo-mode="demoMode"
                      :is-real="false"
                      :show-repractice-check="true"
                      :reference-cards="demoCardsForQuestion(q)"
                    />
                    <section class="follow-up-coach" data-workbench-demo-coach>
                      <h5><Icon name="message" :size="13" />轨 B 多轮追问演练（{{ (demoCoachTurns[q.id] || []).length }}/4 轮 · AI_SUGGESTION 体验）</h5>
                      <ol v-if="(demoCoachTurns[q.id] || []).length" class="follow-up-history">
                        <li v-for="item in demoCoachTurns[q.id]" :key="item.turn">
                          <span>第 {{ item.turn }} 轮我：{{ item.answer }}</span>
                          <em>追问：{{ item.follow_up }}</em>
                        </li>
                      </ol>
                      <div v-if="(demoCoachTurns[q.id] || []).length < 4" class="pf-inline-actions">
                        <input
                          v-model="demoCoachInput[q.id]"
                          type="text"
                          class="pf-input"
                          placeholder="输入你的追问应答，体验最多 4 轮追问教练…"
                          :aria-label="`${q.id} 模拟追问应答`"
                          @keyup.enter="submitDemoFollowUp(q)"
                        />
                        <button type="button" class="btn btn-sm" :disabled="!String(demoCoachInput[q.id] || '').trim()" @click="submitDemoFollowUp(q)">
                          发送追问演练
                        </button>
                      </div>
                      <small class="muted">体验模式本地模拟 4 轮追问；登录并开启服务端模型模式后接入真实追问教练网关。</small>
                    </section>
                  </div>
                </div>
              </article>
            </div>
          </section>

          <EvidenceDiagnostics
            v-else-if="activeTab === 'evidence'"
            :key="'evidence-' + sourceKey"
            :token="token"
            :demo-mode="demoMode"
            :video-id="currentSource.kind === 'VIDEO' ? currentSource.id : ''"
            :segments="currentSource.segments || []"
            :initial-report="currentSource.evidence_report"
            @seek="seekTo"
          />

          <UploadAndImportPanel
            v-else-if="activeTab === 'import'"
            :token="token"
            :demo-mode="demoMode"
            @imported="emit('imported', $event)"
          />
        </div>
      </div>
    </div>

    <!-- 快捷键帮助弹层 (?) -->
    <div v-if="showHotkeyModal" class="pf-ui-hotkey-backdrop" role="dialog" aria-modal="true" aria-label="播放器快捷键帮助" data-hotkey-modal @click.self="showHotkeyModal = false">
      <div class="pf-ui-hotkey-card">
        <div class="pf-ui-comment-toolbar">
          <h3><Icon name="keyboard" :size="16" />播放器快捷键</h3>
          <button type="button" class="btn btn-ghost btn-sm" @click="showHotkeyModal = false">关闭</button>
        </div>
        <div class="pf-ui-hotkey-grid">
          <div class="pf-ui-hotkey-row"><span>播放 / 暂停</span><kbd>Space</kbd></div>
          <div class="pf-ui-hotkey-row"><span>快进 / 后退 5s</span><kbd>← / →</kbd></div>
          <div class="pf-ui-hotkey-row"><span>音量增减 10%</span><kbd>↑ / ↓</kbd></div>
          <div class="pf-ui-hotkey-row"><span>切换播放倍速</span><kbd>[ / ]</kbd></div>
          <div class="pf-ui-hotkey-row"><span>跳转至 0%–90%</span><kbd>0 – 9</kbd></div>
          <div class="pf-ui-hotkey-row"><span>宽屏切换</span><kbd>T</kbd></div>
          <div class="pf-ui-hotkey-row"><span>全屏切换</span><kbd>F</kbd></div>
          <div class="pf-ui-hotkey-row"><span>开关弹幕</span><kbd>D</kbd></div>
          <div class="pf-ui-hotkey-row"><span>静音切换</span><kbd>M</kbd></div>
          <div class="pf-ui-hotkey-row"><span>打开 / 关闭帮助</span><kbd>?</kbd></div>
        </div>
      </div>
    </div>
  </section>
</template>

<style scoped>
.pf-audio-stage {
  position: absolute;
  inset: 0;
  display: grid;
  place-content: center;
  grid-template-columns: minmax(0, 1fr);
  justify-items: center;
  gap: var(--sp-2);
  padding: var(--sp-4);
  background: radial-gradient(ellipse at top left, color-mix(in srgb, var(--accent-sky) 28%, transparent), transparent 70%),
    radial-gradient(ellipse at bottom right, color-mix(in srgb, var(--brand-400) 24%, transparent), transparent 70%), var(--cinema-bg);
  color: var(--cinema-ctrl-fg);
  text-align: center;
}
.pf-audio-stage strong, .pf-audio-stage span { max-width: 100%; overflow: hidden; text-overflow: ellipsis; white-space: nowrap; }
.pf-audio-stage strong { font-size: clamp(16px, 2vw, 24px); }
.pf-audio-stage span { opacity: .82; font-size: var(--fs-13); }
.pf-audio-disc {
  display: grid;
  place-content: center;
  width: clamp(60px, 10vw, 108px);
  aspect-ratio: 1;
  border: 0;
  color: inherit;
  border-radius: 50%;
  background: radial-gradient(closest-side, var(--player-bg) 88%, transparent 90%),
    conic-gradient(var(--brand-500) var(--played), color-mix(in srgb, currentColor 22%, transparent) 0);
}
.pf-watch-comments-card { scroll-margin-top: 86px; }
.is-video-view .pf-ui-player-infobar { gap: 6px; flex-wrap: wrap; }
.is-video-view .pf-player-controls { flex-wrap: wrap; gap: 6px; }
.is-video-view .pf-player-controls .btn { color: var(--cinema-ctrl-fg); }
.is-video-view .pf-player-controls .btn:disabled { opacity: .62; }
@media (max-width: 760px) {
  .is-video-view.pf-dual-shell { max-width: 100%; overflow-x: clip; }
  .is-video-view .pf-page-bar { margin-bottom: 6px; padding-bottom: 6px; min-width: 0; max-width: 100%; }
  .is-video-view .pf-page-bar > div:first-child { display: none; }
  .is-video-view .pf-source-picker { width: 100%; min-width: 0; max-width: 100%; overflow: hidden; }
  .is-video-view .pf-source-picker label { display: flex; flex-direction: row; align-items: center; gap: 6px; white-space: nowrap; min-width: 0; max-width: 100%; }
  .is-video-view .pf-source-picker select { min-width: 0; width: 0; max-width: 100%; flex: 1 1 auto; overflow: hidden; text-overflow: ellipsis; }
  .is-video-view .pf-ui-watch-grid,
  .is-video-view .pf-ui-watch-main { min-width: 0; max-width: 100%; }
  .is-video-view .pf-ui-watch-main { gap: 10px; }
  .is-video-view .pf-ui-watch-title { font-size: 18px; }
  .is-video-view .pf-player-controls { gap: 4px; padding: 6px 8px; }
  .is-video-view .pf-player-controls .pf-scrubber-wrap { order: -1; flex-basis: 100%; }
  .is-video-view .pf-player-controls .pf-ui-volume-wrap { margin-left: 0; }
  .is-video-view .pf-player-controls .pf-ui-volume-wrap input { width: 52px; }
  .is-video-view .pf-player-controls .btn { padding-inline: 7px; min-height: 32px; }
  .is-video-view .pf-ui-player-infobar .pf-ui-channel-pill { display: none; }
}

.pf-media-license {
  display: inline-flex;
  align-items: center;
  margin: 0.45rem 0.65rem 0.25rem;
  padding: 0.18rem 0.55rem;
  border-radius: 999px;
  background: rgba(15, 23, 42, 0.72);
  color: rgba(241, 245, 249, 0.92);
  font-size: 0.72rem;
  line-height: 1.4;
}
.long-chapter-segment {position:absolute;bottom:0;height:3px;background:currentColor;opacity:.25;border-right:2px solid currentColor;pointer-events:none;}
</style>
