<script setup>
import {computed, ref, watch} from 'vue';
import Icon from '../../Icon.vue';
import {formatStamp} from '../../lib/format.js';
import {apiJson} from '../shared/apiClient.js';

const props = defineProps({
  videoId: { type: String, required: true },
  sourceVersion: { type: Number, default: 1 },
  token: { type: String, default: '' },
  demoMode: { type: Boolean, default: false },
  isReal: { type: Boolean, default: false },
  chapters: { type: Array, default: () => [] },
  keyframes: { type: Array, default: () => [] },
  currentMs: { type: Number, default: 0 },
});

const emit = defineEmits(['seek']);

const loading = ref(false);
const errorText = ref('');
const remoteFrames = ref([]);

const displayFrames = computed(() => {
  if (props.isReal && !props.demoMode && props.token) {
    return remoteFrames.value;
  }
  if (Array.isArray(props.keyframes) && props.keyframes.length) {
    return props.keyframes;
  }
  return (props.chapters || []).slice(0, 8).map((ch, idx) => ({
    unit_key: `demo-kf-${idx + 1}`,
    start_ms: Number(ch.start_ms) || 0,
    text: ch.summary || ch.title || `关键画面 #${idx + 1}`,
    label: ch.title || `关键帧 ${idx + 1}`,
  }));
});

function hasSprite(frame) {
  if (!frame?.sprite_url) return false;
  if (Number(frame.sprite_cols) > 0 && Number(frame.sprite_rows) > 0) return true;
  return Number(frame.sprite_count) > 0 && frame.sprite_index !== undefined;
}

function isCurrentFrame(frame, idx) {
  const start = Number(frame.start_ms) || 0;
  const next = displayFrames.value[idx + 1];
  const nextStart = next ? Number(next.start_ms) || Number.MAX_SAFE_INTEGER : Number.MAX_SAFE_INTEGER;
  return props.currentMs >= start && props.currentMs < nextStart;
}

function spriteStyle(frame) {
  if (Number(frame?.sprite_cols) > 0 && Number(frame?.sprite_rows) > 0) {
    const cols = Math.max(1, Number(frame.sprite_cols));
    const rows = Math.max(1, Number(frame.sprite_rows));
    const col = Math.max(0, Math.min(cols - 1, Number(frame.sprite_col) || 0));
    const row = Math.max(0, Math.min(rows - 1, Number(frame.sprite_row) || 0));
    const posX = cols > 1 ? `${(col / (cols - 1)) * 100}%` : '0%';
    const posY = rows > 1 ? `${(row / (rows - 1)) * 100}%` : '0%';
    return {
      backgroundImage: `url(${frame.sprite_url})`,
      backgroundSize: `${cols * 100}% ${rows * 100}%`,
      backgroundPosition: `${posX} ${posY}`,
    };
  }
  const count = Number(frame?.sprite_count) || 0;
  const index = Math.max(0, Math.min(count - 1, Number(frame?.sprite_index) || 0));
  const position = count === 3 ? ['0%', '50%', '100%'][index] : String((index / Math.max(1, count - 1)) * 100) + '%';
  return {
    backgroundImage: 'url(' + frame.sprite_url + ')',
    backgroundSize: String(count * 100) + '% 100%',
    backgroundPosition: position + ' center',
  };
}

async function loadKeyframes() {
  if (!props.isReal || props.demoMode || !props.token || !props.videoId) {
    remoteFrames.value = [];
    return;
  }
  loading.value = true;
  errorText.value = '';
  try {
    const res = await apiJson(
      `/videos/${encodeURIComponent(props.videoId)}/keyframes?sourceVersion=${props.sourceVersion}`,
      { token: props.token },
    );
    remoteFrames.value = Array.isArray(res?.items) ? res.items : [];
  } catch (err) {
    remoteFrames.value = [];
    errorText.value = String(err?.message || err);
  } finally {
    loading.value = false;
  }
}

watch(() => [props.videoId, props.sourceVersion, props.isReal, props.demoMode, props.token], () => {
  void loadKeyframes();
}, { immediate: true });
</script>

<template>
  <section class="pf-keyframe-panel" data-workbench-panel="keyframes" data-keyframe-filmstrip>
    <header class="pf-report-banner">
      <div>
        <h3>关键帧视觉索引 <small class="pf-tabular">共 {{ displayFrames.length }} 帧</small></h3>
        <p class="muted">基于 FFmpeg 关键帧场景检测与去重抽帧，点击任意画面直达对应毫秒位置。</p>
      </div>
      <button v-if="isReal && !demoMode && token" type="button" class="btn btn-ghost btn-sm" :disabled="loading" @click="loadKeyframes">
        <Icon name="refresh" :size="13" />刷新
      </button>
    </header>

    <p v-if="loading" role="status" class="muted">正在加载关键帧缩略图…</p>
    <p v-else-if="errorText" class="message alert-error" role="alert">{{ errorText }}</p>
    <div v-else-if="!displayFrames.length" class="pf-empty-inline">
      <p class="muted">该视频版本暂未提取关键帧视觉索引，可由创作者触发 visual-index 后查看缩略图墙。</p>
    </div>
    <div v-else class="pf-ui-kf-grid">
      <button
        v-for="(frame, idx) in displayFrames"
        :key="frame.unit_key || frame.segment_id || idx"
        type="button"
        class="pf-ui-kf-card"
        :class="{ 'is-active': isCurrentFrame(frame, idx) }"
        :data-keyframe-item="frame.unit_key || idx"
        @click="emit('seek', frame.start_ms || 0)"
      >
        <div class="pf-ui-kf-thumb">
          <div
            v-if="hasSprite(frame)"
            class="pf-ui-kf-thumb__sprite"
            :style="spriteStyle(frame)"
            role="img"
            :aria-label="frame.label || frame.text || '关键帧 ' + (idx + 1)"
          ></div>
          <img
            v-else-if="frame.thumbnail_url"
            :src="frame.thumbnail_url"
            :alt="frame.label || frame.text || `关键帧 ${idx + 1}`"
            loading="lazy"
          />
          <div v-else class="pf-ui-kf-thumb__placeholder">
            <Icon name="film" :size="20" />
            <div>{{ frame.label || `关键场景 #${idx + 1}` }}</div>
          </div>
          <span class="pf-ui-kf-stamp pf-tabular">{{ formatStamp(frame.start_ms || 0) }}</span>
        </div>
        <div class="pf-ui-kf-meta">
          <strong v-if="frame.label" class="pf-ui-kf-title">{{ frame.label }}</strong>
          <span class="pf-ui-kf-caption">{{ frame.text }}</span>
        </div>
      </button>
    </div>
  </section>
</template>
