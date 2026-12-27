<script setup>
import {computed, ref} from 'vue';
import Icon from '../../Icon.vue';
import {apiJson} from '../shared/apiClient.js';
import {formatStamp} from '../../lib/format.js';

const props = defineProps({
  videoId: { type: String, default: '' },
  token: { type: String, default: '' },
  demoMode: { type: Boolean, default: false },
  isReal: { type: Boolean, default: false },
  items: { type: Array, default: () => [] },
  currentMs: { type: Number, default: 0 },
  maxMs: { type: Number, default: 0 },
});

const emit = defineEmits(['seek']);
const busy = ref(false);
const notice = ref('');
const errorText = ref('');
const reportItems = ref([]);
const THEMES = [
  { key: 'clarity', label: '讲解清晰度', terms: ['清晰', '明白', '解释', '看懂', '清楚'] },
  { key: 'pace', label: '节奏与密度', terms: ['太快', '太慢', '节奏', '密度', '跟不上'] },
  { key: 'question', label: '追问与疑点', terms: ['为什么', '怎么', '疑问', '问题', '不懂'] },
  { key: 'highlight', label: '高能收获', terms: ['关键', '干货', '高能', '有用', '收藏'] },
];

function normalizeItems(source = props.items) {
  return (Array.isArray(source) ? source : []).map((item, index) => ({
    id: item?.danmu_id || item?.comment_id || item?.id || 'feedback-' + (index + 1),
    text: String(item?.text || item?.body || item?.content || '').trim(),
    playbackMs: Math.max(0, Number(item?.playback_ms ?? item?.timestamp_ms ?? item?.start_ms ?? 0) || 0),
  })).filter(item => item.text);
}

const rows = computed(() => normalizeItems(reportItems.value.length ? reportItems.value : props.items));
const clusters = computed(() => {
  const matchedIds = new Set();
  const base = THEMES.map(theme => {
    const matched = rows.value.filter(item => theme.terms.some(term => item.text.includes(term)));
    matched.forEach(item => matchedIds.add(item.id));
    return {
      ...theme,
      count: matched.length,
      items: matched.slice(0, 4),
      ratio: rows.value.length ? Math.round((matched.length / rows.value.length) * 100) : 0,
    };
  });
  const uncategorized = rows.value.filter(item => !matchedIds.has(item.id));
  if (uncategorized.length) {
    base.push({
      key: 'general',
      label: '常规笔记与讨论',
      terms: [],
      count: uncategorized.length,
      items: uncategorized.slice(0, 4),
      ratio: rows.value.length ? Math.round((uncategorized.length / rows.value.length) * 100) : 0,
    });
  }
  return base;
});
const metrics = computed(() => {
  const total = rows.value.length;
  const uniqueThemes = clusters.value.filter(item => item.count > 0).length;
  const active = rows.value.filter(item => item.playbackMs <= Math.max(0, props.currentMs) + 30_000).length;
  return [
    { label: '反馈总量', value: total },
    { label: '主题数量', value: uniqueThemes },
    { label: '已播放覆盖', value: total ? Math.round((active / total) * 100) + '%' : '0%' },
    { label: '时间锚点', value: rows.value.filter(item => item.playbackMs > 0).length },
  ];
});
const distribution = computed(() => {
  const max = Math.max(1, Number(props.maxMs) || rows.value.reduce((latest, item) => Math.max(latest, item.playbackMs), 0));
  const buckets = Array.from({length: 12}, (_, index) => ({ index, count: 0, startMs: Math.round((index / 12) * max) }));
  for (const item of rows.value) {
    buckets[Math.min(11, Math.floor((item.playbackMs / max) * 12))].count += 1;
  }
  const peak = Math.max(1, ...buckets.map(item => item.count));
  return buckets.map(item => ({ ...item, height: Math.max(8, Math.round((item.count / peak) * 100)) }));
});

function seek(ms) { emit('seek', Math.max(0, Math.round(Number(ms) || 0))); }
function escapeHtml(value) {
  return String(value ?? '').replace(/[&<>"']/g, char => ({'&': '&amp;', '<': '&lt;', '>': '&gt;', '"': '&quot;', "'": '&#39;'}[char]));
}
function reportHtml() {
  const cards = clusters.value.map(cluster => {
    const quotes = cluster.items.map(item => '<blockquote>' + escapeHtml(item.text) + ' <a href="#t-' + item.playbackMs + '">' + escapeHtml(formatStamp(item.playbackMs)) + '</a></blockquote>').join('');
    return '<section><h2>' + escapeHtml(cluster.label) + ' <small>' + cluster.count + ' 条</small></h2>' + quotes + '</section>';
  }).join('');
  return `<!doctype html><html lang="zh-CN"><head><meta charset="utf-8"><meta name="viewport" content="width=device-width,initial-scale=1"><meta http-equiv="Content-Security-Policy" content="default-src 'none'; style-src 'unsafe-inline'; img-src data:; base-uri 'none'"><title>观众反馈洞察</title><style>body{font:15px/1.6 system-ui,sans-serif;max-width:900px;margin:32px auto;padding:0 18px;color:#1f2937}section{border-top:1px solid #d1d5db;padding:16px 0}blockquote{margin:8px 0;padding:8px 12px;border-left:3px solid #0f766e;background:#f0fdfa}small{color:#64748b}</style></head><body><h1>观众反馈洞察</h1><p>观点仅供反馈分析，不构成视频事实。</p>${cards}</body></html>`;
}
async function exportReport() {
  busy.value = true;
  notice.value = '';
  errorText.value = '';
  try {
    if (props.isReal && props.token && !props.demoMode && props.videoId) {
      const response = await fetch('/api/v1/videos/' + encodeURIComponent(props.videoId) + '/watch/feedback-report/export.html', { headers: { Authorization: 'Bearer ' + props.token }, cache: 'no-store' });
      if (!response.ok) throw new Error('HTTP ' + response.status);
      const blob = await response.blob();
      const url = URL.createObjectURL(blob);
      const anchor = document.createElement('a');
      anchor.href = url;
      anchor.download = 'audience-feedback-' + props.videoId + '.html';
      anchor.click();
      URL.revokeObjectURL(url);
    } else {
      const blob = new Blob([reportHtml()], {type: 'text/html;charset=utf-8'});
      const url = URL.createObjectURL(blob);
      const anchor = document.createElement('a');
      anchor.href = url;
      anchor.download = 'audience-feedback-demo.html';
      anchor.click();
      URL.revokeObjectURL(url);
    }
    notice.value = '已生成离线反馈洞察 HTML 报告。';
  } catch (error) {
    errorText.value = String(error?.message || error);
  } finally {
    busy.value = false;
  }
}
async function refreshReport() {
  if (!props.isReal || !props.token || !props.videoId) return;
  busy.value = true;
  try {
    const result = await apiJson('/creator/watch/videos/' + encodeURIComponent(props.videoId) + '/feedback-report', {token: props.token});
    const nextItems = result?.items || result?.feedback || result?.danmu || result?.comments;
    if (Array.isArray(nextItems)) reportItems.value = nextItems;
    notice.value = '已刷新观众反馈报告。';
  } catch (error) {
    errorText.value = String(error?.message || error);
  } finally {
    busy.value = false;
  }
}
</script>

<template>
  <section class="pf-audience-feedback" data-audience-feedback-panel>
    <div class="pf-opinion-disclaimer" role="note"><Icon name="info" :size="15" /><span>观众弹幕与评论是独立观点反馈，不会自动写入视频事实证据层。</span></div>
    <header class="pf-subcard__head"><div><h3>观众反馈洞察</h3><p class="muted">按时间分布与主题聚类回看反馈，点击时间码可直跳播放器。</p></div><div class="pf-inline-actions"><button type="button" class="btn btn-ghost btn-sm" :disabled="busy" @click="refreshReport"><Icon name="refresh" :size="14" />刷新</button><button type="button" class="btn btn-primary btn-sm" :disabled="busy" @click="exportReport"><Icon name="download" :size="14" />导出 HTML</button></div></header>
    <p v-if="notice" class="message alert-success" role="status">{{ notice }}</p><p v-if="errorText" class="message alert-error" role="alert">{{ errorText }}</p>
    <div class="pf-overview-kpis pf-tabular" data-audience-feedback-metrics><div v-for="item in metrics" :key="item.label" class="panel panel-compact pf-kpi-card"><span>{{ item.label }}</span><strong>{{ item.value }}</strong></div></div>
    <div class="pf-feedback-distribution" role="list" aria-label="反馈时间分布"><button v-for="bucket in distribution" :key="bucket.index" type="button" class="pf-feedback-distribution__bar" :style="{height: bucket.height + '%'}" :title="formatStamp(bucket.startMs) + ' · ' + bucket.count + ' 条'" @click="seek(bucket.startMs)"><span v-if="bucket.count">{{ bucket.count }}</span></button></div>
    <div class="pf-feedback-clusters"><article v-for="cluster in clusters" :key="cluster.key" class="panel panel-compact pf-feedback-cluster"><header><h4>{{ cluster.label }}</h4><span class="pf-badge pf-badge--neutral pf-tabular">{{ cluster.count }} 条 · {{ cluster.ratio }}%</span></header><blockquote v-for="item in cluster.items" :key="item.id"><p>{{ item.text }}</p><button type="button" class="pf-time-pill pf-tabular" @click="seek(item.playbackMs)">{{ formatStamp(item.playbackMs) }}</button></blockquote><p v-if="!cluster.items.length" class="muted">暂无匹配反馈</p></article></div>
  </section>
</template>
