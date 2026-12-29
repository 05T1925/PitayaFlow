<script setup>
import {computed, onBeforeUnmount, onMounted, ref, watch} from 'vue';
import Icon from '../../Icon.vue';
import {assignLanes, densityCap, visibleAt, DANMAKU_TRAIL_MS} from '../../lib/danmaku.js';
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
  { id: 'low', label: '精简', cap: 6, lanes: 4 },
  { id: 'medium', label: '标准', cap: 12, lanes: 6 },
  { id: 'high', label: '热闹', cap: 20, lanes: 8 },
];

const FONT_SIZE_OPTIONS = [
  { id: 'sm', label: '小', px: 13, laneHeight: 26 },
  { id: 'md', label: '中', px: 15, laneHeight: 30 },
  { id: 'lg', label: '大', px: 18, laneHeight: 34 },
];

const AREA_OPTIONS = [
  { id: 'quarter', label: '1/4', maxLanes: 2 },
  { id: 'half', label: '半屏', maxLanes: 4 },
  { id: 'three_quarters', label: '3/4', maxLanes: 6 },
  { id: 'full', label: '全屏', maxLanes: 8 },
];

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
const stageWidthPx = ref(680);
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
let pendingSend = null;
let binding = 0;
watch(() => [props.videoId, props.sourceVersion, props.token, props.demoMode], () => {
  binding += 1;
  pendingSend = null;
  sending.value = false;
  draftText.value = '';
  sendError.value = '';
});
let resizeObserver = null;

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
  if (typeof ResizeObserver !== 'undefined' && stageHostRef.value) {
    resizeObserver = new ResizeObserver(entries => {
      const w = entries[0]?.contentRect?.width;
      if (w && w > 240) stageWidthPx.value = Math.round(w);
    });
    resizeObserver.observe(stageHostRef.value);
  }
});
onBeforeUnmount(() => {
  document.removeEventListener('click', onDocClick);
  document.removeEventListener('keydown', onDocKeydown);
  resizeObserver?.disconnect?.();
  resizeObserver = null;
});

const densityMeta = computed(() => DENSITY_OPTIONS.find(d => d.id === density.value) || DENSITY_OPTIONS[1]);
const fontMeta = computed(() => FONT_SIZE_OPTIONS.find(f => f.id === fontSize.value) || FONT_SIZE_OPTIONS[1]);
const areaMeta = computed(() => AREA_OPTIONS.find(a => a.id === area.value) || AREA_OPTIONS[1]);
const blockWordList = computed(() =>
  String(blockKeywords.value || '')
    .split(/[,，;\s]+/)
    .map(w => w.trim().toLowerCase())
    .filter(Boolean),
);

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

const filteredPool = computed(() => {
  const map = new Map();
  for (const item of props.items || []) {
    if (!passesFilters(item)) continue;
    map.set(item.danmu_id, item);
  }
  const timeVisible = visibleAt([...map.values()], props.currentMs, { lead: 1500, trail: DANMAKU_TRAIL_MS });
  const visibleMap = new Map(timeVisible.map(item => [item.danmu_id, item]));
  for (const live of (props.liveQueue || []).slice(-10)) {
    // A live event keeps the sender's timestamp, even for a viewer at a different position.
    if (!passesFilters(live) || live.playback_ms > props.currentMs + 1500 ||
        live.playback_ms < props.currentMs - DANMAKU_TRAIL_MS) continue;
    if (!visibleMap.has(live.danmu_id)) {
      visibleMap.set(live.danmu_id, live);
    }
  }
  return densityCap([...visibleMap.values()], densityMeta.value.cap);
});

const scrollPool = computed(() => filteredPool.value.filter(i => (i.mode || 'scroll') === 'scroll'));
const topBullets = computed(() => filteredPool.value.filter(i => i.mode === 'top').slice(0, 3));
const bottomBullets = computed(() => filteredPool.value.filter(i => i.mode === 'bottom').slice(0, 2));

const effectiveSpeedPxPerMs = computed(() => {
  const base = 0.11 * Math.max(0.6, Math.min(1.6, Number(speed.value) || 1));
  const rateFactor = syncRate.value ? Math.max(0.75, Math.min(2, Number(props.playbackRate) || 1)) : 1;
  return base * rateFactor;
});

const stagedLayout = computed(() => assignLanes(scrollPool.value, {
  lanes: Math.min(areaMeta.value.maxLanes, densityMeta.value.lanes),
  widthPx: stageWidthPx.value,
  speedPxPerMs: effectiveSpeedPxPerMs.value,
  charWidthPx: fontMeta.value.px,
}));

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
    emit('sent', {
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
    });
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

      <!-- 多轨道防重叠飘过弹幕 + 顶部/底部固定弹幕画面层 -->
      <div
        v-if="enabled"
        class="pf-danmu-overlay"
        :class="{ 'is-paused': paused }"
        :style="{ '--danmu-opacity': (opacity / 100).toFixed(2), '--danmu-font-size': `${fontMeta.px}px` }"
        data-danmu-stage
        aria-live="off"
      >
        <div v-if="topBullets.length" class="pf-danmu-pinned is-top">
          <span
            v-for="entry in topBullets"
            :key="`top-${entry.danmu_id}`"
            class="pf-danmu-pinned-bullet"
            :class="[`is-color-${colorIdFromValue(entry.color)}`, { 'is-self': entry.is_self }]"
          >{{ entry.text }}</span>
        </div>

        <div
          v-for="(lane, laneIndex) in stagedLayout.lanes"
          :key="`dm-lane-${laneIndex}`"
          class="pf-danmu-lane"
          :style="{ top: `${10 + laneIndex * fontMeta.laneHeight}px` }"
        >
          <span
            v-for="entry in lane"
            :key="entry.danmu_id"
            class="pf-danmu-bullet"
            :class="[`is-color-${colorIdFromValue(entry.color)}`, { 'is-self': entry.is_self, 'is-question': isQuestionDanmu(entry.text) }]"
            :style="{ animationDuration: `${entry.durationMs}ms` }"
            :data-danmu-bullet="entry.danmu_id"
          >
            {{ entry.text }}
          </span>
        </div>

        <div v-if="bottomBullets.length" class="pf-danmu-pinned is-bottom">
          <span
            v-for="entry in bottomBullets"
            :key="`bot-${entry.danmu_id}`"
            class="pf-danmu-pinned-bullet"
            :class="[`is-color-${colorIdFromValue(entry.color)}`, { 'is-self': entry.is_self }]"
          >{{ entry.text }}</span>
        </div>

        <span class="pf-danmu-disclaimer-pill" data-danmu-disclaimer>
          <span v-if="demoMode || items.some(i => i.origin === 'PRE_AUTHORED_DEMO')" data-prewritten-badge>预写演示互动 · </span><Icon name="info" :size="11" />弹幕为观众观点，不写入原片事实
        </span>
      </div>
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
          :placeholder="canSend ? '发条弹幕，一起聊聊（观众观点，不写入原片事实）' : '登录后可发送实时弹幕'"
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
