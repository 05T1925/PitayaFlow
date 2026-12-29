<script setup>
import {computed, ref, watch} from 'vue';
import {formatStamp} from '../../lib/format.js';
const props = defineProps({captions: {type:Array,default:()=>[]}, currentMs:{type:Number,default:0}});
const emit = defineEmits(['seek']);
const query = ref(''), page = ref(0);
const pageSize = 60;
const matches = computed(() => props.captions.filter(c => c.text.toLowerCase().includes(query.value.trim().toLowerCase())));
const visible = computed(() => matches.value.slice(page.value * pageSize, (page.value + 1) * pageSize));
watch(query, () => { page.value = 0; });
watch(() => props.captions, () => { page.value = 0; });
watch(() => props.currentMs, ms => {
  if (query.value) return;
  const at = props.captions.findIndex(c => ms >= c.start_ms && ms < c.end_ms);
  if (at >= 0) page.value = Math.floor(at / pageSize);
});
</script>
<template>
  <section aria-label="字幕逐字稿" data-transcript-panel>
    <h3>字幕 / 逐字稿</h3>
    <input v-model="query" type="search" aria-label="搜索字幕" placeholder="搜索本片字幕" />
    <span>{{ matches.length }} 条 · 第 {{ page + 1 }} / {{ Math.max(1, Math.ceil(matches.length / pageSize)) }} 页</span>
    <button :disabled="page === 0" @click="page--">上一页</button>
    <button :disabled="(page+1)*pageSize >= matches.length" @click="page++">下一页</button>
    <ol class="transcript-segments">
      <li v-for="caption in visible" :key="caption.segment_id || caption.start_ms">
        <button type="button" :aria-current="currentMs >= caption.start_ms && currentMs < caption.end_ms ? 'true' : undefined" @click="emit('seek', caption.start_ms)">{{ formatStamp(caption.start_ms) }} · {{ caption.text }}</button>
      </li>
    </ol>
  </section>
</template>
<style scoped>
.transcript-segments {max-height:360px; overflow:auto; padding:0; list-style:none;}
.transcript-segments button {text-align:left; padding:8px; width:100%;}
</style>
