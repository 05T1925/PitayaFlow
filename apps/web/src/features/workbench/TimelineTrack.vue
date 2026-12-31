<script setup>
import {computed, nextTick, ref, watch} from 'vue';
import {questionStatusLabel} from '../../lib/answer-status.js';
import Icon from '../../Icon.vue';
import {formatStamp} from '../../lib/format.js';

const props = defineProps({
  chapters: { type: Array, default: () => [] },
  currentMs: { type: Number, default: 0 },
  offset: { type: Number, default: 0 },
  follow: { type: Boolean, default: true },
  total: { type: Number, default: 0 },
  durationMs: { type: Number, default: 0 },
});

const emit = defineEmits(['seek']);

const trackEl = ref(null);
const itemRefs = new Map();

const activeChapterId = computed(() => {
  if (!props.follow || !props.chapters.length) return null;
  const now = Math.max(0, Number(props.currentMs) || 0);
  let matched = props.chapters[0].id;
  for (const ch of props.chapters) {
    const start = Number(ch.start_ms) || 0;
    const end = Number(ch.end_ms) || Number.MAX_SAFE_INTEGER;
    if (now >= start && now < end) return ch.id;
    if (now >= start) matched = ch.id;
  }
  return matched;
});

function setItemRef(id, el) {
  if (el) itemRefs.set(id, el);
  else itemRefs.delete(id);
}

/**
 * 仅滚动时间轴轨道自身容器，绝不调用全局 scrollIntoView，避免打断右侧报告阅读流。
 */
watch(activeChapterId, async nextId => {
  if (!nextId) return;
  await nextTick();
  const container = trackEl.value;
  const node = itemRefs.get(nextId);
  if (!container || !node || typeof container.scrollTo !== 'function') return;
  const targetTop = Math.max(0, node.offsetTop - Math.round((container.clientHeight || 200) / 3));
  container.scrollTo({ top: targetTop, behavior: 'smooth' });
});

function progressPercent(ch) {
  const total = Math.max(1, Number(props.durationMs) || 1);
  return Math.min(100, Math.max(0, Math.round(((Number(ch.start_ms) || 0) / total) * 100)));
}
</script>

<template>
  <section class="pf-timeline" aria-label="关键时间点与章节轨道" data-timeline-track>
    <header class="pf-timeline__head">
      <div>
        <h3>时间轴</h3>
        <p class="muted">选择片段，回到对应的播放位置</p>
      </div>
      <slot />
      <span class="pf-badge pf-badge--neutral pf-tabular">{{ total || chapters.length }} 个锚点</span>
    </header>

    <div ref="trackEl" class="pf-timeline__list" role="list">
      <button
        v-for="(chapter, index) in chapters"
        :key="chapter.id"
        :ref="el => setItemRef(chapter.id, el)"
        type="button"
        role="listitem"
        class="pf-timeline__item"
        :class="{ 'is-active': chapter.id === activeChapterId }"
        :data-chapter-id="chapter.id"
        :aria-current="chapter.id === activeChapterId ? 'true' : undefined"
        @click="emit('seek', chapter.start_ms)"
      >
        <div class="pf-timeline__rail" aria-hidden="true">
          <span class="pf-timeline__index pf-tabular">{{ String(offset + index + 1).padStart(2, '0') }}</span>
          <span class="pf-timeline__line"></span>
        </div>
        <div class="pf-timeline__body">
          <div class="pf-timeline__row">
            <span class="pf-time-pill pf-tabular">
              <Icon name="play" :size="11" />{{ formatStamp(chapter.start_ms || 0) }}
              <template v-if="chapter.end_ms">–{{ formatStamp(chapter.end_ms) }}</template>
            </span>
            <span v-if="chapter.status" class="status-badge" :class="chapter.status">
              {{ questionStatusLabel(chapter.status) }}
            </span>
            <span class="pf-timeline__pct pf-tabular">{{ progressPercent(chapter) }}%</span>
          </div>
          <strong class="pf-timeline__title">{{ chapter.title }}</strong>
          <p v-if="chapter.summary" class="pf-timeline__summary">{{ chapter.summary }}</p>
        </div>
      </button>
    </div>
  </section>
</template>
