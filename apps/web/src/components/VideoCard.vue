<script setup>
import {computed} from 'vue';
import Icon from '../Icon.vue';
import CoverImage from './CoverImage.vue';
import Tag from '../ui/Tag.vue';
import Skeleton from '../ui/Skeleton.vue';
import {formatCount,formatDuration} from '../lib/format.js';

/**
 * VideoCard — 浏览侧统一卡片：16:9 封面、右下时长角标、左下播放/弹幕数、
 * 两行标题截断、hover 抬升；loading 时渲染骨架。
 *
 * 只接收展示数据，不发起请求；点击由父级决定语义（打开场次 / 选择视频）。
 * 计数缺失时显示 "—" 而不是编造数字。
 */
const props = defineProps({
  title: { type: String, required: true },
  meta: { type: String, default: '' },
  durationMs: { type: Number, default: null },
  playCount: { type: Number, default: null },
  danmuCount: { type: Number, default: null },
  kind: { type: String, default: 'WAV' }, // WAV | MP4 | VIDEO
  loading: { type: Boolean, default: false },
  active: { type: Boolean, default: false },
  tag: { type: String, default: '' },
  tagTone: { type: String, default: 'neutral' },
  showCounts: { type: Boolean, default: true },
  coverUrl: { type: String, default: null },
  coverSrcset: { type: String, default: '' },
  coverSizes: { type: String, default: '(max-width: 768px) 94vw, (max-width: 1200px) 32vw, 280px' },
  coverLoading: { type: String, default: 'lazy' },
  fetchpriority: { type: String, default: '' },
  compact: { type: Boolean, default: false },
});
defineEmits(['click']);

const isVideo = computed(() => props.kind === 'MP4' || props.kind === 'VIDEO');
const duration = computed(() => {
  if (props.durationMs === null || props.durationMs === undefined) return '';
  return formatDuration(Math.round(props.durationMs / 1000) * 1000);
});
const hasCounts = computed(() => props.playCount !== null && props.playCount !== undefined
  || props.danmuCount !== null && props.danmuCount !== undefined);
const counts = computed(() => {
  const play = props.playCount === null || props.playCount === undefined ? '—' : formatCount(props.playCount);
  const danmu = props.danmuCount === null || props.danmuCount === undefined ? '—' : formatCount(props.danmuCount);
  return { play, danmu };
});
</script>

<template>
  <button
    type="button"
    class="media-card video-card"
    :class="{ active: props.active, 'is-loading': props.loading, 'video-card--compact': props.compact }"
    :aria-busy="props.loading ? 'true' : 'false'"
    :aria-label="props.loading ? '正在载入卡片' : props.title"
    :disabled="props.loading"
    @click="$emit('click', $event)"
  >
    <span class="video-card__cover" :class="`video-card__cover--${isVideo ? 'video' : 'audio'}`">
      <template v-if="props.loading">
        <Skeleton variant="card" />
      </template>
      <template v-else>
        <CoverImage
          v-if="props.coverUrl"
          :src="props.coverUrl"
          :srcset="props.coverSrcset"
          :sizes="props.coverSizes"
          alt=""
          :loading="props.coverLoading"
          :fetchpriority="props.fetchpriority"
          img-class="video-card__cover-img"
          :fallback-icon="isVideo ? 'video' : 'mic'"
          fallback-label=""
          :show-retry="false"
        />
        <Icon v-else :name="isVideo ? 'video' : 'mic'" :size="30" />
        <span v-if="duration" class="video-card__duration">{{ duration }}</span>
        <span v-if="props.showCounts" class="video-card__counts">
          <template v-if="hasCounts">
            <span class="video-card__count" title="播放数"><Icon name="play" :size="11" />{{ counts.play }}</span>
            <span class="video-card__count" title="弹幕数"><Icon name="message" :size="11" />{{ counts.danmu }}</span>
          </template>
          <span v-else class="video-card__count video-card__count--unknown" title="列表接口未返回播放/弹幕计数">计数未提供</span>
        </span>
        <span v-if="props.tag" class="video-card__tag"><Tag :tone="props.tagTone" size="sm">{{ props.tag }}</Tag></span>
      </template>
    </span>
    <span class="video-card__body">
      <template v-if="props.loading">
        <Skeleton variant="title" />
        <Skeleton variant="text" />
      </template>
      <template v-else>
        <strong class="video-card__title">{{ props.title }}</strong>
        <small v-if="props.meta" class="video-card__meta">{{ props.meta }}</small>
      </template>
    </span>
  </button>
</template>
