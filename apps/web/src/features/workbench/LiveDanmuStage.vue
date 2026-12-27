<script setup>
import {computed, onBeforeUnmount, onMounted, ref} from 'vue';
import Icon from '../../Icon.vue';
import {assignLanes, densityCap, visibleAt, DANMAKU_TRAIL_MS} from '../../lib/danmaku.js';
import {danmuBody, prepareDanmuSend, retryableDanmuFailure} from '../../lib/danmu-send.js';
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
  { id: 'low', label: '精简', cap: 6, lanes: 3 },
  { id: 'medium', label: '标准', cap: 12, lanes: 5 },
  { id: 'high', label: '热闹', cap: 20, lanes: 7 },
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
  connectionStatus: { type: String, default: 'idle' },
  subscribers: { type: Number, default: 0 },
  token: { type: String, default: '' },
  demoMode: { type: Boolean, default: false },
  isReal: { type: Boolean, default: false },
});

const emit = defineEmits(['sent']);

const stageHostRef = ref(null);
const stageWidthPx = ref(680);
const enabled = ref(true);
const opacity = ref(90);
const density = ref('medium');
const halfScreenOnly = ref(true);
const questionsOnly = ref(false);
const settingsOpen = ref(false);
const selectedColor = ref('white');
const selectedMode = ref('scroll');
const draftText = ref('');
const sending = ref(false);
const sendError = ref('');
let pendingSend = null;
let resizeObserver = null;

function toggleEnabled() {
  enabled.value = !enabled.value;
}
defineExpose({ toggleEnabled, enabled });

onMounted(() => {
  if (typeof ResizeObserver !== 'undefined' && stageHostRef.value) {
    resizeObserver = new ResizeObserver(entries => {
      const w = entries[0]?.contentRect?.width;
      if (w && w > 240) stageWidthPx.value = Math.round(w);
    });
    resizeObserver.observe(stageHostRef.value);
  }
});
onBeforeUnmount(() => {
  resizeObserver?.disconnect?.();
  resizeObserver = null;
});

const densityMeta = computed(() => DENSITY_OPTIONS.find(d => d.id === density.value) || DENSITY_OPTIONS[1]);

const filteredPool = computed(() => {
  const map = new Map();
  for (const item of props.items || []) {
    if (!item?.danmu_id) continue;
    if (questionsOnly.value && !isQuestionDanmu(item.text)) continue;
    map.set(item.danmu_id, item);
  }
  const timeVisible = visibleAt([...map.values()], props.currentMs, { lead: 1500, trail: DANMAKU_TRAIL_MS });
  const visibleMap = new Map(timeVisible.map(item => [item.danmu_id, item]));
  // Newly received SSE / self-sent live danmu fly immediately across the stage.
  for (const live of (props.liveQueue || []).slice(-10)) {
    if (!live?.danmu_id) continue;
    if (questionsOnly.value && !isQuestionDanmu(live.text)) continue;
    if (!visibleMap.has(live.danmu_id)) {
      visibleMap.set(live.danmu_id, { ...live, playback_ms: props.currentMs });
    }
  }
  return densityCap([...visibleMap.values()], densityMeta.value.cap);
});

const scrollPool = computed(() => filteredPool.value.filter(i => (i.mode || 'scroll') === 'scroll'));
const topBullets = computed(() => filteredPool.value.filter(i => i.mode === 'top').slice(0, 3));
const bottomBullets = computed(() => filteredPool.value.filter(i => i.mode === 'bottom').slice(0, 2));

const stagedLayout = computed(() => assignLanes(scrollPool.value, {
  lanes: halfScreenOnly.value ? Math.min(4, densityMeta.value.lanes) : densityMeta.value.lanes,
  widthPx: stageWidthPx.value,
  speedPxPerMs: 0.11,
  charWidthPx: 14,
}));

const statusBadge = computed(() => {
  if (props.connectionStatus === 'connected') {
    return { label: `实时弹幕 · ${Math.max(1, props.subscribers)} 人在线`, tone: 'live' };
  }
  if (props.connectionStatus === 'reconnecting' || props.connectionStatus === 'connecting') {
    return { label: '弹幕流重连中…', tone: 'warn' };
  }
  if (props.connectionStatus === 'demo') {
    return { label: `体验模拟弹幕 · ${props.subscribers || 18} 人`, tone: 'demo' };
  }
  return { label: '弹幕就绪', tone: 'neutral' };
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
    if (!retryableDanmuFailure(err)) pendingSend = null;
    sendError.value = String(err?.message || err);
  } finally {
    sending.value = false;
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
        :style="{ '--danmu-opacity': (opacity / 100).toFixed(2) }"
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
          :style="{ top: `${10 + laneIndex * 30}px` }"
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
          <Icon name="info" :size="11" />弹幕为观众观点，不写入原片事实
        </span>
      </div>
    </div>

    <!-- 无缝黑底播放控制条插槽（置于 16:9 影院画面底部、白色弹幕发射条之上，还原 影院级播放器解剖结构） -->
    <div v-if="$slots.controls" class="pf-cinema-controls-slot">
      <slot name="controls" />
    </div>

    <!-- 播放器下方 双强调影院风单行精炼实时弹幕发射条 -->
    <div class="pf-danmu-bar pf-ui-danmu-slim-bar" data-danmu-composer>
      <div class="pf-danmu-bar__controls">
        <span class="pf-danmu-status" :class="`is-${statusBadge.tone}`" data-danmu-stream-status>
          <i></i>{{ Math.max(1, subscribers || (connectionStatus === 'demo' ? 18 : 1)) }} 人正在看，已装填 {{ items.length }} 条弹幕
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

        <div class="pf-danmu-settings-anchor">
          <button
            type="button"
            class="pf-danmu-icon-btn"
            :class="{ 'is-active': settingsOpen || questionsOnly }"
            aria-label="弹幕显示设置"
            title="弹幕透明度、密度与提问筛选"
            data-danmu-settings-btn
            @click="settingsOpen = !settingsOpen"
          >
            <Icon name="sliders" :size="14" />
          </button>

          <div v-if="settingsOpen" class="pf-danmu-popover" data-danmu-settings-panel>
            <div class="pf-danmu-popover__row">
              <span>透明度 <strong class="pf-tabular">{{ opacity }}%</strong></span>
              <input v-model.number="opacity" type="range" min="40" max="100" step="5" aria-label="弹幕透明度" data-danmu-opacity />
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
              <span>模式</span>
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
            <label class="pf-toggle-inline">
              <input v-model="halfScreenOnly" type="checkbox" />
              <span>半屏防挡字幕</span>
            </label>
            <label class="pf-toggle-inline">
              <input v-model="questionsOnly" type="checkbox" data-danmu-questions-only />
              <span>仅看提问弹幕</span>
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
