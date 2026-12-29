<script setup>
import {onMounted, ref} from 'vue';
import {loadLongDemoIndex, mapLongVideo, longMediaUrl} from './longDemo.js';
import {loadDemoModule} from './demoLoader.js';
import {formatDuration} from '../../lib/format.js';
import VideoCard from '../../components/VideoCard.vue';
const emit = defineEmits(['open']);
const videos = ref([]), error = ref('');
onMounted(async () => {
  try {
    const [index, demo] = await Promise.all([loadLongDemoIndex(), loadDemoModule()]);
    videos.value = index.items.map(item => mapLongVideo(item, demo.DEMO_VIDEOS.find(v => v.video_id === item.legacy_demo_id)));
  } catch (e) { error.value = e.message; }
});
</script>
<template>
  <section aria-label="完整长片" data-long-demo-shelf>
    <h2>完整长片</h2>
    <p class="muted">出版方完整原片 · 同源字幕 · <span class="pf-badge pf-badge--neutral">预写演示互动</span></p>
    <p v-if="error" role="alert">{{ error }}</p>
    <div class="long-demo-grid">
      <article v-for="video in videos" :key="video.id">
        <button v-if="video.storyboard?.pages?.length" class="media-card video-card" type="button" @click="emit('open', video)">
          <span class="video-card__cover long-first-frame"><img :src="longMediaUrl(video.storyboard.pages[0].src)" alt="" loading="lazy" :style="{width:(video.storyboard.columns * 100) + '%'}" />
            <span class="video-card__duration">{{ formatDuration(video.duration_ms) }} · 完整版</span>
          </span>
          <span class="video-card__body"><strong>{{ video.title }}</strong></span>
        </button>
        <VideoCard v-else :title="video.title" :duration-ms="video.duration_ms" :cover-url="video.cover_url" :kind="video.media_kind" :meta="video.publisher" tag="完整版" :danmu-count="video.danmu_count" @click="emit('open', video)" />
        <small>{{ formatDuration(video.duration_ms) }}{{ video.duration_origin === 'TRANSCRIPT_ESTIMATE' ? '（字幕估算）' : '' }} · {{ video.publisher }} · <a :href="video.license_url" target="_blank" rel="noopener noreferrer">{{ video.license }}</a></small>
        <p class="muted">{{ video.caption_tracks.map(c => c.label).join(' / ') || '暂无字幕' }} · 弹幕 {{ video.danmu_count }} · 评论及回复 {{ video.comment_count }}</p>
      </article>
    </div>
  </section>
</template>
<style scoped>
.long-first-frame {position:relative;overflow:hidden;}
.long-first-frame img {max-width:none;height:auto;position:absolute;left:0;top:0;}
.long-demo-grid { display:grid; grid-template-columns:repeat(auto-fill,minmax(240px,1fr)); gap:16px; }
</style>
