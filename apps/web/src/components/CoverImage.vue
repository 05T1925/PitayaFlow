<script setup>
import {computed, ref, watch} from 'vue';
import Icon from '../Icon.vue';

/**
 * CoverImage — 统一封面加载状态机（仅负责 canonical poster）。
 * 5 态：idle | loading | loaded | error | retrying
 * 主图失败时呈现带显式重试按钮的降级占位块，绝不静默拿低清 sprite 顶替。
 */
const props = defineProps({
  src: { type: String, default: '' },
  srcset: { type: String, default: '' },
  sizes: { type: String, default: '' },
  alt: { type: String, default: '' },
  width: { type: [Number, String], default: 960 },
  height: { type: [Number, String], default: 540 },
  loading: { type: String, default: 'lazy' },
  fetchpriority: { type: String, default: '' },
  fallbackLabel: { type: String, default: '精选课程' },
  fallbackIcon: { type: String, default: 'video' },
  imgClass: { type: String, default: '' },
  showRetry: { type: Boolean, default: true },
  showFallback: { type: Boolean, default: true },
  compactFallback: { type: Boolean, default: false },
  retryButtonClass: { type: String, default: 'btn btn-ghost btn-sm pf-comm-cover-retry' },
  cacheBustOnRetry: { type: Boolean, default: true },
  maxRetries: { type: Number, default: 2 },
});

const emit = defineEmits(['load', 'error', 'state-change']);

const state = ref('idle');
const retryCount = ref(0);
const lastErrorReason = ref('');
const renderEpoch = ref(0);

const cleanSrc = computed(() => String(props.src || '').trim());

function appendRetryParam(url, attempt) {
  if (!url || attempt <= 0 || !props.cacheBustOnRetry) return url;
  const hashIndex = url.indexOf('#');
  const base = hashIndex >= 0 ? url.slice(0, hashIndex) : url;
  const hash = hashIndex >= 0 ? url.slice(hashIndex) : '';
  const stripped = base.replace(/([?&])pf_retry=\d+(&?)/, (_, prefix, trailing) =>
    (trailing ? prefix : '')).replace(/[?&]$/, '');
  const sep = stripped.includes('?') ? '&' : '?';
  return `${stripped}${sep}pf_retry=${attempt}${hash}`;
}

const resolvedSrc = computed(() => appendRetryParam(cleanSrc.value, retryCount.value));

const resolvedSrcset = computed(() => {
  const raw = String(props.srcset || '').trim();
  if (!raw) return undefined;
  if (retryCount.value <= 0 || !props.cacheBustOnRetry) return raw;
  return raw.split(',').map(part => {
    const trimmed = part.trim();
    if (!trimmed) return '';
    const [url, ...desc] = trimmed.split(/\s+/);
    const busted = appendRetryParam(url, retryCount.value);
    return desc.length ? `${busted} ${desc.join(' ')}` : busted;
  }).filter(Boolean).join(', ') || undefined;
});

function emitState() {
  emit('state-change', {
    state: state.value,
    retryCount: retryCount.value,
    lastErrorReason: lastErrorReason.value,
  });
}

function syncForSrc(url) {
  retryCount.value = 0;
  renderEpoch.value += 1;
  if (url) {
    state.value = 'loading';
    lastErrorReason.value = '';
  } else {
    state.value = 'idle';
    lastErrorReason.value = 'MISSING_URL';
  }
  emitState();
}

watch(cleanSrc, syncForSrc, { immediate: true });

function onLoad(event) {
  state.value = 'loaded';
  lastErrorReason.value = '';
  emit('load', event);
  emitState();
}

function onError(event) {
  state.value = 'error';
  lastErrorReason.value = 'NETWORK_OR_DECODE';
  emit('error', event);
  emitState();
}

function retry() {
  if (!cleanSrc.value || retryCount.value >= props.maxRetries) return false;
  retryCount.value += 1;
  renderEpoch.value += 1;
  state.value = 'retrying';
  emitState();
  return true;
}

defineExpose({ retry, state, retryCount, lastErrorReason });
</script>

<template>
  <span
    class="pf-cover-image"
    :data-cover-state="state"
    :data-cover-retries="retryCount"
    :data-cover-error-reason="lastErrorReason || undefined"
  >
    <img
      v-if="resolvedSrc && state !== 'error'"
      :key="`${renderEpoch}:${resolvedSrc}`"
      :src="resolvedSrc"
      :srcset="resolvedSrcset"
      :sizes="sizes || undefined"
      :alt="alt"
      :width="width"
      :height="height"
      :loading="loading"
      :fetchpriority="fetchpriority || undefined"
      decoding="async"
      :class="['pf-cover-image__img', imgClass]"
      @load="onLoad"
      @error="onError"
    />
    <span
      v-else-if="showFallback"
      class="pf-ui-card__cover-fallback pf-cover-image__fallback"
      :class="{ 'is-compact': compactFallback }"
      :role="state === 'error' ? 'status' : undefined"
    >
      <Icon v-if="!compactFallback" :name="fallbackIcon" :size="24" />
      <span v-if="state === 'error' || fallbackLabel">
        {{ state === 'error' ? '封面加载失败' : fallbackLabel }}
      </span>
      <button
        v-if="state === 'error' && showRetry"
        type="button"
        :class="retryButtonClass"
        :disabled="retryCount >= maxRetries"
        data-cover-retry
        @click.stop.prevent="retry"
      >
        {{ retryCount >= maxRetries ? `已重试 (${retryCount}/${maxRetries})` : `重试封面 (${retryCount}/${maxRetries})` }}
      </button>
    </span>
  </span>
</template>

<style scoped>
.pf-cover-image {
  position: relative;
  display: block;
  width: 100%;
  height: 100%;
}
.pf-cover-image__img {
  display: block;
  width: 100%;
  height: 100%;
  object-fit: cover;
}
.pf-cover-image__fallback {
  position: relative;
  width: 100%;
  height: 100%;
  display: flex;
  flex-direction: column;
  align-items: center;
  justify-content: center;
  gap: 6px;
  padding: 8px;
  text-align: center;
}
.pf-cover-image__fallback.is-compact {
  padding: 2px;
  gap: 0;
  font-size: 10px;
}
</style>
