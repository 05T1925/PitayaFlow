<script setup>
import {computed, onBeforeUnmount, onMounted, ref, watch} from 'vue';
import Icon from '../../Icon.vue';
import {danmuBody, prepareDanmuSend, retryableDanmuFailure} from '../../lib/danmu-send.js';
import {read as readPrefs, update as updatePrefs} from '../../lib/prefs.js';
import {apiJson} from '../shared/apiClient.js';
import {isQuestionDanmu} from '../community/useDanmuStream.js';

const COLOR_OPTIONS = [
  { id: 'white', label: '默认白', hex: '#FFFFFF' },
  { id: 'pink', label: '珊瑚粉', hex: '#FB7299' },
  { id: 'amber', label: '琥珀金', hex: '#FBBF24' },
  { id: 'emerald', label: '翠绿', hex: '#34D399' },
];

const MODE_OPTIONS = [
  { id: 'scroll', label: '滚动' },
  { id: 'top', label: '顶部' },
  { id: 'bottom', label: '底部' },
];

const DENSITY_OPTIONS = [
  { id: 'low', label: '精简', cap: 8, lanes: 4 },
  { id: 'medium', label: '标准', cap: 16, lanes: 6 },
  { id: 'high', label: '热闹', cap: 26, lanes: 8 },
];

const FONT_SIZE_OPTIONS = [
  { id: 'sm', label: '小', px: 13, laneHeight: 28 },
  { id: 'md', label: '中', px: 15, laneHeight: 32 },
  { id: 'lg', label: '大', px: 18, laneHeight: 36 },
];

const AREA_OPTIONS = [
  { id: 'quarter', label: '1/4', maxLanes: 2 },
  { id: 'half', label: '半屏', maxLanes: 4 },
  { id: 'three_quarters', label: '3/4', maxLanes: 6 },
  { id: 'full', label: '全屏', maxLanes: 8 },
];

const PINNED_LIFETIME_MS = 4500;
const SEEK_JUMP_THRESHOLD_MS = 1800;

function colorIdFromValue(raw) {
  if (!raw) return 'white';
  const low = String(raw).toLowerCase();
  if (low === 'pink' || low === '#fb7299') return 'pink';
  if (low === 'amber' || low === '#fbbf24') return 'amber';
  if (low === 'emerald' || low === '#34d399') return 'emerald';
  return 'white';
}

const props = defineProps({
  videoId: { type: String, required: true },
  sourceVersion: { type: Number, default: 1 },
  items: { type: Array, default: () => [] },
  liveQueue: { type: Array, default: () => [] },
  currentMs: { type: Number, default: 0 },
  paused: { type: Boolean, default: false },
  playbackRate: { type: Number, default: 1 },
  connectionStatus: { type: String, default: 'idle' },
  subscribers: { type: Number, default: 0 },
  token: { type: String, default: '' },
  demoMode: { type: Boolean, default: false },
  isReal: { type: Boolean, default: false },
});

const emit = defineEmits(['sent']);

const initialPrefs = readPrefs();
const stageHostRef = ref(null);
const settingsAnchorRef = ref(null);
const stageWidthPx = ref(720);
const enabled = ref(initialPrefs.danmakuEnabled ?? true);
const opacity = ref(initialPrefs.danmakuOpacity ?? 90);
const density = ref(initialPrefs.danmakuDensity || 'medium');
const fontSize = ref(initialPrefs.danmakuFontSize || 'md');
const speed = ref(initialPrefs.danmakuSpeed ?? 1);
const area = ref(initialPrefs.danmakuArea || 'half');
const syncRate = ref(initialPrefs.danmakuSyncRate ?? true);
const blockTop = ref(Boolean(initialPrefs.danmakuBlockTop));
const blockBottom = ref(Boolean(initialPrefs.danmakuBlockBottom));
const blockScroll = ref(Boolean(initialPrefs.danmakuBlockScroll));
const blockKeywords = ref(String(initialPrefs.danmakuBlockKeywords || ''));
const questionsOnly = ref(false);
const settingsOpen = ref(false);
const selectedColor = ref('white');
const selectedMode = ref('scroll');
const draftText = ref('');
const sending = ref(false);
const sendError = ref('');

/**
 * 有状态在屏弹幕调度器：
 * - 滚动弹幕一旦发射即锁定轨道并按精确像素位移 `--danmu-travel` 完整飞越整个舞台，
 *   绝不在 `currentMs` 推进时中途卸载或跳轨重启，只在 `@animationend` 或显式 seek/切视频时回收；
 * - 顶部/底部固定弹幕按 4.5s 驻留回收；
 * - 用户自己发送的弹幕（is_self）拥有最高轨道优先级且永不被密度上限丢弃；
 *   若发送时处于暂停状态，则以居中预览态立即显示在舞台上，恢复播放时自然飞过。
 */
const activeScroll = ref([]);
const activePinned = ref([]);
const launchedIds = new Set();
const laneEnterFreeAt = new Map(); // laneIndex -> timestamp(perfMs) when tail clears right edge
const laneFinishAt = new Map(); // laneIndex -> timestamp(perfMs) when bullet fully leaves left edge
const cleanupTimers = new Map();
let lastPlayheadMs = null;
let flightSeq = 0;
let pendingSend = null;
let binding = 0;
let resizeObserver = null;

const densityMeta = computed(() => DENSITY_OPTIONS.find(d => d.id === density.value) || DENSITY_OPTIONS[1]);
const fontMeta = computed(() => FONT_SIZE_OPTIONS.find(f => f.id === fontSize.value) || FONT_SIZE_OPTIONS[1]);
const areaMeta = computed(() => AREA_OPTIONS.find(a => a.id === area.value) || AREA_OPTIONS[1]);
const maxLanes = computed(() => Math.max(1, Math.min(areaMeta.value.maxLanes, densityMeta.value.lanes)));
const blockWordList = computed(() =>
  String(blockKeywords.value || '')
    .split(/[,，;\s]+/)
    .map(w => w.trim().toLowerCase())
    .filter(Boolean),
);

const effectiveSpeedPxPerMs = computed(() => {
  const base = 0.115 * Math.max(0.6, Math.min(1.6, Number(speed.value) || 1));
  const rateFactor = syncRate.value ? Math.max(0.75, Math.min(2, Number(props.playbackRate) || 1)) : 1;
  return base * rateFactor;
});

function passesFilters(item) {
  if (!item?.danmu_id) return false;
  const mode = item.mode || 'scroll';
  if (mode === 'top' && blockTop.value) return false;
  if (mode === 'bottom' && blockBottom.value) return false;
  if (mode === 'scroll' && blockScroll.value) return false;
  if (questionsOnly.value && !isQuestionDanmu(item.text)) return false;
  if (blockWordList.value.length) {
    const lower = String(item.text || '').toLowerCase();
    for (const kw of blockWordList.value) {
      if (lower.includes(kw)) return false;
    }
  }
  return true;
}

function nowPerf() {
  return typeof performance !== 'undefined' ? performance.now() : Date.now();
}

function clearFlightTimers() {
  for (const timer of cleanupTimers.values()) clearTimeout(timer);
  cleanupTimers.clear();
}

function resetStage() {
  clearFlightTimers();
  activeScroll.value = [];
  activePinned.value = [];
  launchedIds.clear();
  laneEnterFreeAt.clear();
  laneFinishAt.clear();
}

function retireScroll(flightKey) {
  const timer = cleanupTimers.get(flightKey);
  if (timer) {
    clearTimeout(timer);
    cleanupTimers.delete(flightKey);
  }
  activeScroll.value = activeScroll.value.filter(entry => entry.flightKey !== flightKey);
}

function retirePinned(flightKey) {
  const timer = cleanupTimers.get(flightKey);
  if (timer) {
    clearTimeout(timer);
    cleanupTimers.delete(flightKey);
  }
  activePinned.value = activePinned.value.filter(entry => entry.flightKey !== flightKey);
}

function pickScrollLane(now, enterDurationMs, totalDurationMs, force = false) {
  const lanes = maxLanes.value;
  let chosen = -1;
  // 第一轮：优先找前一条弹幕尾部已完全进入屏幕且不会追尾碰撞的轨道
  for (let i = 0; i < lanes; i += 1) {
    const enterFree = laneEnterFreeAt.get(i) ?? -Infinity;
    const prevFinish = laneFinishAt.get(i) ?? -Infinity;
    const safeNoCatchup = (now + totalDurationMs) >= prevFinish;
    if (enterFree <= now && safeNoCatchup) {
      chosen = i;
      break;
    }
  }
  // 第二轮：宽松选尾部已进屏的轨道
  if (chosen < 0) {
    for (let i = 0; i < lanes; i += 1) {
      if ((laneEnterFreeAt.get(i) ?? -Infinity) <= now) {
        chosen = i;
        break;
      }
    }
  }
  // 强制模式（如用户自己刚发送的弹幕）：即使满轨也选择最早腾空的轨道，绝不丢弃
  if (chosen < 0 && force) {
    let earliest = Infinity;
    for (let i = 0; i < lanes; i += 1) {
      const t = laneEnterFreeAt.get(i) ?? 0;
      if (t < earliest) {
        earliest = t;
        chosen = i;
      }
    }
    if (chosen < 0) chosen = 0;
  }
  if (chosen >= 0) {
    laneEnterFreeAt.set(chosen, now + enterDurationMs + 260);
    laneFinishAt.set(chosen, now + totalDurationMs);
  }
  return chosen;
}

function launchBullet(item, { force = false, delayOffsetMs = 0 } = {}) {
  if (!enabled.value || !passesFilters(item)) return false;
  const id = String(item.danmu_id);
  const mode = ['top', 'bottom'].includes(item.mode) ? item.mode : 'scroll';

  if (mode === 'top' || mode === 'bottom') {
    const limit = mode === 'top' ? 3 : 2;
    const sameMode = activePinned.value.filter(b => b.mode === mode);
    if (!force && sameMode.length >= limit) return false;
    if (activePinned.value.some(b => String(b.danmu_id) === id)) return false;
    const flightKey = `pin-${++flightSeq}-${id}`;
    launchedIds.add(id);
    const next = [...activePinned.value];
    if (force && sameMode.length >= limit) {
      const oldest = sameMode[0];
      const idx = next.findIndex(b => b.flightKey === oldest.flightKey);
      if (idx >= 0) next.splice(idx, 1);
    }
    next.push({ ...item, mode, flightKey });
    activePinned.value = next;
    if (!props.paused) {
      const timer = setTimeout(() => retirePinned(flightKey), PINNED_LIFETIME_MS);
      cleanupTimers.set(flightKey, timer);
    }
    return true;
  }

  // 滚动弹幕
  if (!force && activeScroll.value.length >= densityMeta.value.cap) return false;
  if (activeScroll.value.some(b => String(b.danmu_id) === id)) return false;

  const charCount = Math.max(2, [...String(item.text || '')].length);
  const estimatedWidth = Math.round(charCount * fontMeta.value.px + 32);
  const width = Math.max(320, Number(stageWidthPx.value) || 720);
  const travelPx = width + estimatedWidth + 48;
  const speedPx = Math.max(0.05, effectiveSpeedPxPerMs.value);
  const durationMs = Math.max(4800, Math.round(travelPx / speedPx));
  const enterDurationMs = Math.round((estimatedWidth + 28) / speedPx);
  const now = nowPerf();
  const lane = pickScrollLane(now, enterDurationMs, durationMs, force || Boolean(item.is_self));
  if (lane < 0) return false;

  const flightKey = `scr-${++flightSeq}-${id}`;
  launchedIds.add(id);
  // 若暂停态用户主动发射滚动弹幕，先以屏内可见预览态渲染，点击播放后自动进入飞行
  const pausedPreview = Boolean(props.paused && force && item.is_self);
  const clampedDelay = Math.max(0, Math.min(durationMs - 1200, Math.round(delayOffsetMs)));
  const entry = {
    ...item,
    mode: 'scroll',
    lane,
    durationMs,
    travelPx,
    delayMs: clampedDelay > 0 ? -clampedDelay : 0,
    pausedPreview,
    flightKey,
  };
  activeScroll.value = [...activeScroll.value, entry];
  // 兜底回收定时器（浏览器环境下动画结束会提前触发 @animationend；暂停时不提前销毁）
  if (!props.paused) {
    const remaining = Math.max(1500, durationMs - clampedDelay) + 2400;
    const timer = setTimeout(() => retireScroll(flightKey), remaining);
    cleanupTimers.set(flightKey, timer);
  }
  return true;
}

function collectDueItems(lowerMs, upperMs) {
  const byId = new Map();
  for (const item of props.items || []) {
    if (!item?.danmu_id) continue;
    const t = Number(item.playback_ms);
    if (!Number.isFinite(t) || t < lowerMs || t > upperMs) continue;
    byId.set(String(item.danmu_id), item);
  }
  for (const live of (props.liveQueue || []).slice(-16)) {
    if (!live?.danmu_id) continue;
    const t = Number(live.playback_ms);
    if (!Number.isFinite(t) || t < lowerMs || t > upperMs) continue;
    byId.set(String(live.danmu_id), live);
  }
  return [...byId.values()].sort((a, b) =>
    (Number(b.is_self === true) - Number(a.is_self === true))
    || (Number(a.playback_ms) - Number(b.playback_ms))
    || String(a.danmu_id).localeCompare(String(b.danmu_id)),
  );
}

function syncTimeline(nextMs, { forceReset = false } = {}) {
  const current = Math.max(0, Number(nextMs) || 0);
  if (!enabled.value) {
    resetStage();
    lastPlayheadMs = current;
    return;
  }
  const jumped = forceReset
    || lastPlayheadMs === null
    || current < lastPlayheadMs - 250
    || current - lastPlayheadMs > SEEK_JUMP_THRESHOLD_MS;

  if (jumped) {
    resetStage();
    // 刚切入某时间点：把该点前 2.2s 到后 0.6s 内的弹幕自然分布入场，避免画面空窗
    const due = collectDueItems(Math.max(0, current - 2200), current + 600);
    for (const item of due) {
      const elapsed = Math.max(0, current - (Number(item.playback_ms) || 0));
      launchBullet(item, { force: Boolean(item.is_self), delayOffsetMs: elapsed });
    }
    lastPlayheadMs = current;
    return;
  }

  const lower = Math.max(0, lastPlayheadMs - 250);
  const upper = current + 450;
  const due = collectDueItems(lower, upper);
  for (const item of due) {
    if (launchedIds.has(String(item.danmu_id))) continue;
    launchBullet(item, { force: Boolean(item.is_self) });
  }
  lastPlayheadMs = current;
}

const visibleScrollByLane = computed(() => {
  const count = maxLanes.value;
  const lanes = Array.from({ length: count }, () => []);
  for (const entry of activeScroll.value) {
    if (!passesFilters(entry)) continue;
    const idx = Math.max(0, Math.min(count - 1, entry.lane));
    lanes[idx].push(entry);
  }
  return lanes;
});
const topBullets = computed(() => activePinned.value.filter(i => i.mode === 'top' && passesFilters(i)).slice(0, 3));
const bottomBullets = computed(() => activePinned.value.filter(i => i.mode === 'bottom' && passesFilters(i)).slice(0, 2));

watch(() => [props.videoId, props.sourceVersion, props.token, props.demoMode], () => {
  binding += 1;
  pendingSend = null;
  sending.value = false;
  draftText.value = '';
  sendError.value = '';
  lastPlayheadMs = null;
  syncTimeline(props.currentMs, { forceReset: true });
});

watch(() => props.currentMs, ms => {
  syncTimeline(ms);
});

watch(() => props.items, () => {
  // 新加载了一批历史弹幕或种子弹幕时，补射当前窗口内尚未发射的弹幕
  const current = Math.max(0, Number(props.currentMs) || 0);
  const due = collectDueItems(Math.max(0, current - 2200), current + 600);
  for (const item of due) {
    if (launchedIds.has(String(item.danmu_id))) continue;
    const elapsed = Math.max(0, current - (Number(item.playback_ms) || 0));
    launchBullet(item, { force: Boolean(item.is_self), delayOffsetMs: elapsed });
  }
});

watch(() => props.liveQueue, queue => {
  const current = Math.max(0, Number(props.currentMs) || 0);
  for (const live of (queue || []).slice(-10)) {
    if (!live?.danmu_id) continue;
    const id = String(live.danmu_id);
    if (launchedIds.has(id)) continue;
    const t = Number(live.playback_ms);
    if (live.is_self || (Number.isFinite(t) && Math.abs(t - current) <= 4500)) {
      launchBullet(live, { force: Boolean(live.is_self) });
    }
  }
});

watch(() => props.paused, isPaused => {
  if (isPaused) {
    // 暂停时取消兜底清理定时器，避免画面定格期间弹幕被误删
    clearFlightTimers();
    return;
  }
  // 恢复播放时：解除暂停态自发预览定格，让其自然飞出屏幕，并为所有在屏弹幕补设兜底清理
  activeScroll.value = activeScroll.value.map(entry => {
    const next = entry.pausedPreview ? { ...entry, pausedPreview: false } : entry;
    const timer = setTimeout(() => retireScroll(next.flightKey), next.durationMs + 2400);
    cleanupTimers.set(next.flightKey, timer);
    return next;
  });
  for (const entry of activePinned.value) {
    const timer = setTimeout(() => retirePinned(entry.flightKey), PINNED_LIFETIME_MS);
    cleanupTimers.set(entry.flightKey, timer);
  }
});

watch(enabled, isOn => {
  if (!isOn) resetStage();
  else syncTimeline(props.currentMs, { forceReset: true });
});

function persistDanmuPrefs() {
  updatePrefs({
    danmakuEnabled: enabled.value,
    danmakuOpacity: opacity.value,
    danmakuDensity: density.value,
    danmakuFontSize: fontSize.value,
    danmakuSpeed: speed.value,
    danmakuArea: area.value,
    danmakuSyncRate: syncRate.value,
    danmakuBlockTop: blockTop.value,
    danmakuBlockBottom: blockBottom.value,
    danmakuBlockScroll: blockScroll.value,
    danmakuBlockKeywords: blockKeywords.value,
  });
}

watch(
  [enabled, opacity, density, fontSize, speed, area, syncRate, blockTop, blockBottom, blockScroll, blockKeywords],
  () => persistDanmuPrefs(),
);

function toggleEnabled() {
  enabled.value = !enabled.value;
}
function setDraftText(text) {
  draftText.value = String(text || '');
}
defineExpose({ toggleEnabled, enabled, setDraftText });

function onDocClick(event) {
  if (settingsOpen.value && !settingsAnchorRef.value?.contains?.(event.target)) {
    settingsOpen.value = false;
  }
}
function onDocKeydown(event) {
  if (settingsOpen.value && event.key === 'Escape') {
    settingsOpen.value = false;
  }
}

onMounted(() => {
  document.addEventListener('click', onDocClick);
  document.addEventListener('keydown', onDocKeydown);
  if (stageHostRef.value?.clientWidth > 240) {
    stageWidthPx.value = Math.round(stageHostRef.value.clientWidth);
  }
  if (typeof ResizeObserver !== 'undefined' && stageHostRef.value) {
    resizeObserver = new ResizeObserver(entries => {
      const w = entries[0]?.contentRect?.width;
      if (w && w > 240) stageWidthPx.value = Math.round(w);
    });
    resizeObserver.observe(stageHostRef.value);
  }
  syncTimeline(props.currentMs, { forceReset: true });
});
onBeforeUnmount(() => {
  document.removeEventListener('click', onDocClick);
  document.removeEventListener('keydown', onDocKeydown);
  resizeObserver?.disconnect?.();
  resizeObserver = null;
  clearFlightTimers();
});

const statusBadge = computed(() => {
  const viewerCount = Math.max(1, props.subscribers || (props.connectionStatus === 'demo' ? 18 : 1));
  if (props.connectionStatus === 'connected') {
    return { label: `${viewerCount} 人正在看，已装填 ${props.items.length} 条弹幕`, tone: 'live' };
  }
  if (props.connectionStatus === 'reconnecting' || props.connectionStatus === 'connecting') {
    return { label: `弹幕重连中 · 已装填 ${props.items.length} 条`, tone: 'warn' };
  }
  if (props.connectionStatus === 'demo') {
    return { label: `模拟互动 · ${props.items.length} 条弹幕`, tone: 'demo' };
  }
  return { label: `本地已载入 ${props.items.length} 条弹幕`, tone: 'neutral' };
});

const canSend = computed(() => Boolean((props.demoMode || !props.isReal) || props.token));

async function submitDanmu() {
  const clean = draftText.value.trim();
  if (!clean || sending.value || !canSend.value) return;
  sendError.value = '';
  const color = selectedColor.value;
  const colorHex = COLOR_OPTIONS.find(c => c.id === color)?.hex || '#FFFFFF';
  const mode = selectedMode.value;
  if (!enabled.value) enabled.value = true;

  if (props.demoMode || !props.isReal) {
    const localItem = {
      danmu_id: `dm-self-${Date.now()}-${Math.random().toString(36).slice(2, 7)}`,
      video_id: props.videoId,
      source_version: props.sourceVersion,
      playback_ms: Math.max(0, Math.round(Number(props.currentMs) || 0)),
      text: clean,
      color,
      mode,
      is_self: true,
      is_live: true,
    };
    draftText.value = '';
    launchBullet(localItem, { force: true });
    emit('sent', localItem);
    return;
  }

  const ticket = binding;
  sending.value = true;
  try {
    const send = prepareDanmuSend(pendingSend, {
      videoId: props.videoId,
      sourceVersion: props.sourceVersion,
      text: clean,
      playbackMs: Math.max(0, Math.round(Number(props.currentMs) || 0)),
    });
    pendingSend = send;
    const created = await apiJson(`/videos/${encodeURIComponent(send.videoId)}/danmu`, {
      token: props.token,
      method: 'POST',
      body: { ...danmuBody(send), color: colorHex, mode },
    });
    if (ticket !== binding) return;
    pendingSend = null;
    draftText.value = '';
    const payload = {
      ...(created || {}),
      danmu_id: String(created?.danmu_id ?? send.clientEventId),
      video_id: send.videoId,
      source_version: send.sourceVersion,
      playback_ms: Number(created?.playback_ms ?? send.playbackMs),
      text: created?.text ?? send.text,
      color,
      mode: created?.mode || mode,
      is_self: true,
      is_live: true,
    };
    launchBullet(payload, { force: true });
    emit('sent', payload);
  } catch (err) {
    if (ticket !== binding) return;
    if (!retryableDanmuFailure(err)) pendingSend = null;
    sendError.value = String(err?.message || err);
  } finally {
    if (ticket === binding) sending.value = false;
  }
}
</script>

<template>
  <div class="pf-danmu-wrap" data-live-danmu-stage>
    <div ref="stageHostRef" class="pf-danmu-stage-host">
      <slot />

      <!-- 多轨道防重叠全程飞行弹幕 + 顶部/底部固定弹幕画面层 -->
      <div
        v-if="enabled && (activeScroll.length || activePinned.length)"
        class="pf-danmu-overlay"
        :class="{ 'is-paused': paused }"
        :style="{ '--danmu-opacity': (opacity / 100).toFixed(2), '--danmu-font-size': `${fontMeta.px}px` }"
        data-danmu-stage
        aria-live="off"
      >
        <div v-if="topBullets.length" class="pf-danmu-pinned is-top">
          <span
            v-for="entry in topBullets"
            :key="entry.flightKey"
            class="pf-danmu-pinned-bullet"
            :class="[`is-color-${colorIdFromValue(entry.color)}`, { 'is-self': entry.is_self }]"
            :data-danmu-bullet="entry.danmu_id"
          >{{ entry.text }}</span>
        </div>

        <div
          v-for="(lane, laneIndex) in visibleScrollByLane"
          :key="`dm-lane-${laneIndex}`"
          class="pf-danmu-lane"
          :style="{ top: `${10 + laneIndex * fontMeta.laneHeight}px`, height: `${fontMeta.laneHeight}px` }"
        >
          <span
            v-for="entry in lane"
            :key="entry.flightKey"
            class="pf-danmu-bullet"
            :class="[
              `is-color-${colorIdFromValue(entry.color)}`,
              { 'is-self': entry.is_self, 'is-question': isQuestionDanmu(entry.text), 'is-paused-preview': entry.pausedPreview },
            ]"
            :style="{
              '--danmu-travel': `-${entry.travelPx}px`,
              animationDuration: `${entry.durationMs}ms`,
              animationDelay: `${entry.delayMs}ms`,
            }"
            :data-danmu-bullet="entry.danmu_id"
            @animationend="retireScroll(entry.flightKey)"
          >
            {{ entry.text }}
          </span>
        </div>

        <div v-if="bottomBullets.length" class="pf-danmu-pinned is-bottom">
          <span
            v-for="entry in bottomBullets"
            :key="entry.flightKey"
            class="pf-danmu-pinned-bullet"
            :class="[`is-color-${colorIdFromValue(entry.color)}`, { 'is-self': entry.is_self }]"
            :data-danmu-bullet="entry.danmu_id"
          >{{ entry.text }}</span>
        </div>

      </div>
      <span v-if="enabled" class="pf-danmu-disclaimer-pill" data-danmu-disclaimer :style="{opacity: opacity / 100}">
        <span v-if="demoMode || items.some(i => i.origin === 'PRE_AUTHORED_DEMO')" data-prewritten-badge>预写演示互动 · </span><Icon name="info" :size="11" />弹幕为观众观点，不写入原片事实
      </span>
    </div>

    <!-- 无缝黑底播放控制条插槽 -->
    <div v-if="$slots.controls" class="pf-cinema-controls-slot">
      <slot name="controls" />
    </div>

    <!-- 播放器下方单行精炼实时弹幕发射条 -->
    <div class="pf-danmu-bar pf-ui-danmu-slim-bar" data-danmu-composer>
      <div class="pf-danmu-bar__controls">
        <span class="pf-danmu-status" :class="`is-${statusBadge.tone}`" data-danmu-stream-status>
          <i></i>{{ statusBadge.label }}
        </span>

        <button
          type="button"
          class="pf-danmu-switch"
          :class="{ 'is-on': enabled }"
          :aria-pressed="enabled ? 'true' : 'false'"
          data-danmu-toggle
          @click="enabled = !enabled"
        >
          <span>弹</span>
          <small>{{ enabled ? '开' : '关' }}</small>
        </button>

        <div ref="settingsAnchorRef" class="pf-danmu-settings-anchor">
          <button
            type="button"
            class="pf-danmu-icon-btn"
            :class="{ 'is-active': settingsOpen || questionsOnly || Boolean(blockWordList.length) }"
            aria-label="弹幕显示设置"
            title="弹幕透明度、字号、速度、区域与屏蔽词"
            data-danmu-settings-btn
            @click="settingsOpen = !settingsOpen"
          >
            <Icon name="sliders" :size="14" />
          </button>

          <div v-if="settingsOpen" class="pf-danmu-popover pf-danmu-popover--up" role="dialog" aria-label="高级弹幕设置" data-danmu-settings-panel>
            <div class="pf-danmu-popover__row">
              <span>透明度 <strong class="pf-tabular">{{ opacity }}%</strong></span>
              <input v-model.number="opacity" type="range" min="30" max="100" step="5" aria-label="弹幕透明度" data-danmu-opacity />
            </div>
            <div class="pf-danmu-popover__row">
              <span>速度 <strong class="pf-tabular">{{ speed.toFixed(1) }}x</strong></span>
              <input v-model.number="speed" type="range" min="0.6" max="1.6" step="0.1" aria-label="弹幕速度" data-danmu-speed />
            </div>
            <div class="pf-danmu-popover__row">
              <span>字号</span>
              <div class="pf-danmu-density-group">
                <button
                  v-for="opt in FONT_SIZE_OPTIONS"
                  :key="opt.id"
                  type="button"
                  class="pf-danmu-density-btn"
                  :class="{ 'is-active': fontSize === opt.id }"
                  :data-danmu-fontsize="opt.id"
                  @click="fontSize = opt.id"
                >
                  {{ opt.label }}
                </button>
              </div>
            </div>
            <div class="pf-danmu-popover__row">
              <span>显示区域</span>
              <div class="pf-danmu-density-group">
                <button
                  v-for="opt in AREA_OPTIONS"
                  :key="opt.id"
                  type="button"
                  class="pf-danmu-density-btn"
                  :class="{ 'is-active': area === opt.id }"
                  :data-danmu-area="opt.id"
                  @click="area = opt.id"
                >
                  {{ opt.label }}
                </button>
              </div>
            </div>
            <div class="pf-danmu-popover__row">
              <span>密度</span>
              <div class="pf-danmu-density-group">
                <button
                  v-for="opt in DENSITY_OPTIONS"
                  :key="opt.id"
                  type="button"
                  class="pf-danmu-density-btn"
                  :class="{ 'is-active': density === opt.id }"
                  :data-danmu-density="opt.id"
                  @click="density = opt.id"
                >
                  {{ opt.label }}
                </button>
              </div>
            </div>
            <div class="pf-danmu-popover__row">
              <span>发射位置</span>
              <div class="pf-danmu-density-group">
                <button
                  v-for="m in MODE_OPTIONS"
                  :key="m.id"
                  type="button"
                  class="pf-danmu-density-btn"
                  :class="{ 'is-active': selectedMode === m.id }"
                  :data-danmu-mode="m.id"
                  @click="selectedMode = m.id"
                >
                  {{ m.label }}
                </button>
              </div>
            </div>
            <div class="pf-danmu-block-row">
              <label class="pf-toggle-inline"><input v-model="blockTop" type="checkbox" /><span>屏蔽顶部</span></label>
              <label class="pf-toggle-inline"><input v-model="blockBottom" type="checkbox" /><span>屏蔽底部</span></label>
              <label class="pf-toggle-inline"><input v-model="blockScroll" type="checkbox" /><span>屏蔽滚动</span></label>
            </div>
            <label class="pf-toggle-inline">
              <input v-model="syncRate" type="checkbox" />
              <span>弹幕随视频倍速同步</span>
            </label>
            <label class="pf-toggle-inline">
              <input v-model="questionsOnly" type="checkbox" data-danmu-questions-only />
              <span>仅看提问弹幕</span>
            </label>
            <label class="pf-danmu-kw-field">
              <span>关键词屏蔽（逗号或空格分隔）</span>
              <input v-model="blockKeywords" type="text" maxlength="240" placeholder="如：剧透, 打卡" data-danmu-block-keywords />
            </label>
          </div>
        </div>

        <div class="pf-danmu-colors" role="radiogroup" aria-label="弹幕颜色">
          <button
            v-for="opt in COLOR_OPTIONS"
            :key="opt.id"
            type="button"
            class="pf-danmu-swatch"
            :class="[`is-color-${opt.id}`, { 'is-active': selectedColor === opt.id }]"
            :aria-label="opt.label"
            :aria-checked="selectedColor === opt.id ? 'true' : 'false'"
            role="radio"
            :title="opt.label"
            :data-danmu-color="opt.id"
            @click="selectedColor = opt.id"
          ></button>
        </div>
      </div>

      <form class="pf-danmu-form" @submit.prevent="submitDanmu">
        <input
          v-model="draftText"
          type="text"
          maxlength="160"
          :disabled="!canSend || sending"
          :placeholder="canSend ? '发条弹幕，一起聊聊（回车即发，暂停也可见）' : '登录后可发送实时弹幕'"
          aria-label="输入实时弹幕"
          data-danmu-input
        />
        <button
          type="submit"
          class="btn btn-primary btn-sm pf-danmu-send-btn"
          :disabled="!canSend || sending || !draftText.trim()"
          data-danmu-send
        >
          {{ sending ? '发送中…' : '发送' }}
        </button>
      </form>
      <p v-if="sendError" class="pf-danmu-err" role="alert">{{ sendError }}</p>
    </div>
  </div>
</template>
