<script setup>
import {computed, ref, watch} from 'vue';
import FeedbackCounts from '../watch/FeedbackCounts.vue';
import {downloadFeedbackReport} from '../watch/feedbackReport.js';
import Icon from '../../Icon.vue';
import {apiJson} from '../shared/apiClient.js';
import {formatDateTime, formatStamp} from '../../lib/format.js';
import {parseTimestamps} from '../../lib/linkTimestamps.js';

const props = defineProps({
  videoId: { type: String, default: '' },
  token: { type: String, default: '' },
  demoMode: { type: Boolean, default: false },
  sourceVersion: { type: Number, default: null },
  isOwner: { type: Boolean, default: false },
  isReal: { type: Boolean, default: false },
  items: { type: Array, default: () => [] },
  currentMs: { type: Number, default: 0 },
  maxMs: { type: Number, default: 0 },
});

const emit = defineEmits(['seek']);
const busy = ref(false);
const notice = ref('');
const errorText = ref('');
const report = ref(null);
const focusKeyword = ref('');
const canReview = computed(() => props.isOwner && props.isReal && !props.demoMode && !!props.token);
let generation = 0;
watch(() => [props.videoId, props.sourceVersion, props.token, canReview.value], () => {
  generation += 1;
  report.value = null;
  focusKeyword.value = '';
  notice.value = '';
  errorText.value = '';
  busy.value = false;
});
const THEMES = [
  { key: 'clarity', label: '讲解清晰度', terms: ['清晰', '明白', '解释', '看懂', '清楚'] },
  { key: 'pace', label: '节奏与密度', terms: ['太快', '太慢', '节奏', '密度', '跟不上'] },
  { key: 'question', label: '追问与疑点', terms: ['为什么', '怎么', '疑问', '问题', '不懂'] },
  { key: 'highlight', label: '高能收获', terms: ['关键', '干货', '高能', '有用', '收藏'] },
];

function resolveItemPlaybackMs(item, text) {
  const maxMs = Number(props.maxMs) > 0 ? Number(props.maxMs) : undefined;
  const direct = item?.t_ref_ms ?? item?.playback_ms ?? item?.timestamp_ms ?? item?.start_ms;
  if (direct !== null && direct !== undefined && direct !== '') {
    const num = Number(direct);
    if (Number.isFinite(num) && num >= 0 && (maxMs === undefined || num <= maxMs)) {
      return Math.round(num);
    }
  }
  const parts = parseTimestamps(text, maxMs === undefined ? {} : { maxMs });
  const firstStamp = parts.find(part => part.type === 'timestamp');
  return firstStamp ? firstStamp.startMs : null;
}

function normalizeItems(source = props.items) {
  return (Array.isArray(source) ? source : []).filter(item => item?.status !== 'DELETED').map((item, index) => {
    const text = String(item?.text || item?.body || item?.content || '').trim();
    return {
      id: item?.danmu_id || item?.comment_id || item?.id || 'feedback-' + (index + 1),
      text,
      playbackMs: resolveItemPlaybackMs(item, text),
      isComment: Boolean(item?.comment_id),
    };
  }).filter(item => item.text);
}

const allRows = computed(() => normalizeItems(report.value
  ? report.value.question_clusters.flatMap(cluster => cluster.quotes || []) : props.items));
const focusTerms = computed(() =>
  focusKeyword.value.trim().toLocaleLowerCase().split(/[\s,，、；;]+/).filter(Boolean),
);
const rows = computed(() => {
  if (!focusTerms.value.length) return allRows.value;
  return allRows.value.filter(item => {
    const hay = item.text.toLocaleLowerCase();
    return focusTerms.value.some(term => hay.includes(term));
  });
});
const timedRows = computed(() => rows.value.filter(row => Number.isFinite(row.playbackMs) && row.playbackMs >= 0));
const clusters = computed(() => {
  if (report.value) {
    return report.value.question_clusters.map((group, index) => {
      const normalized = normalizeItems(group.quotes || []);
      const filtered = focusTerms.value.length
        ? normalized.filter(item => focusTerms.value.some(term => item.text.toLocaleLowerCase().includes(term)))
        : normalized;
      return {
        key: index,
        label: [group.topic || (group.source === 'DANMU' ? '弹幕提问' : '评论提问'), group.timestamp_label].filter(Boolean).join(' · '),
        count: focusTerms.value.length ? filtered.length : group.question_count,
        participants: group.participant_count,
        items: filtered,
      };
    }).filter(group => !focusTerms.value.length || group.items.length > 0);
  }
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
  return [
    { label: report.value ? '代表引文' : '已载入讨论', value: total },
    { label: '主题数量', value: uniqueThemes },
    { label: '时间锚点', value: timedRows.value.length },
    { label: '已播放至', value: formatStamp(props.currentMs) },
  ];
});
const distribution = computed(() => {
  const max = Math.max(1, Number(props.maxMs) || rows.value.reduce((latest, item) => Math.max(latest, item.playbackMs), 0));
  const buckets = Array.from({length: 12}, (_, index) => ({ index, count: 0, startMs: Math.round((index / 12) * max) }));
  for (const item of timedRows.value) {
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
    const quotes = cluster.items.map(item => '<blockquote>' + escapeHtml(item.text)
      + (item.playbackMs === null ? '' : ' · ' + escapeHtml(formatStamp(item.playbackMs))) + '</blockquote>').join('');
    return '<section><h2>' + escapeHtml(cluster.label) + ' <small>' + cluster.count + ' 条</small></h2>' + quotes + '</section>';
  }).join('');
  return `<!doctype html><html lang="zh-CN"><head><meta charset="utf-8"><meta name="viewport" content="width=device-width,initial-scale=1"><meta http-equiv="Content-Security-Policy" content="default-src 'none'; style-src 'unsafe-inline'; img-src data:; base-uri 'none'"><title>观众反馈洞察</title><style>body{font:15px/1.6 system-ui,sans-serif;max-width:900px;margin:32px auto;padding:0 18px;color:#1f2937}section{border-top:1px solid #d1d5db;padding:16px 0}blockquote{margin:8px 0;padding:8px 12px;border-left:3px solid #0f766e;background:#f0fdfa}small{color:#64748b}</style></head><body><h1>观众反馈洞察 · 模拟互动</h1><p>观点仅供反馈分析，不构成视频事实。</p>${cards}</body></html>`;
}
async function exportReport() {
  const request = generation;
  busy.value = true;
  notice.value = '';
  errorText.value = '';
  try {
    if (canReview.value) {
      await downloadFeedbackReport(report.value, props.token);
    } else if (props.demoMode) {
      const blob = new Blob([reportHtml()], {type: 'text/html;charset=utf-8'});
      const url = URL.createObjectURL(blob);
      const anchor = document.createElement('a');
      anchor.href = url;
      anchor.download = 'audience-feedback-demo.html';
      anchor.click();
      URL.revokeObjectURL(url);
    }
    if (request === generation) notice.value = '已生成离线反馈洞察 HTML 报告。';
  } catch (error) {
    if (request !== generation) return;
    if (error?.status === 404 || error?.status === 409) {
      report.value = null;
      errorText.value = '当前报告已失效，请重新生成。';
    } else {
      errorText.value = String(error?.message || error);
    }
  } finally {
    if (request === generation) busy.value = false;
  }
}
async function refreshReport() {
  if (!canReview.value || !props.videoId) return;
  const request = ++generation;
  busy.value = true;
  notice.value = '';
  errorText.value = '';
  report.value = null;
  try {
    const result = await apiJson('/creator/watch/videos/' + encodeURIComponent(props.videoId) + '/feedback-report', {token: props.token});
    if (request !== generation) return;
    if (result.video_id !== props.videoId || (props.sourceVersion !== null && result.source_version !== props.sourceVersion)
        || result.status !== 'READY' || !result.report_id || !result.snapshot_id || !Array.isArray(result.question_clusters)) {
      throw new Error('反馈快照无效，请到评论值守重新生成。');
    }
    report.value = result;
    notice.value = '正在查看作者报告，生成于 ' + formatDateTime(result.created_at);
  } catch (error) {
    if (request === generation) {
      errorText.value = error.status === 404 ? '当前版本暂无有效报告，请到评论值守生成。' : String(error?.message || error);
    }
  } finally {
    if (request === generation) busy.value = false;
  }
}
</script>

<template>
  <section class="pf-audience-feedback" data-audience-feedback-panel>
    <div class="pf-opinion-disclaimer" role="note"><Icon name="info" :size="15" /><span>观众弹幕与评论是独立观点反馈，不会自动写入视频事实证据层。</span></div>
    <header class="pf-subcard__head">
      <div>
        <h3>观众反馈洞察</h3>
        <p class="muted">{{ report ? '按报告主题查看代表引文。' : '根据当前已加载的公开讨论归类。' }}点击弹幕或评论时间码回看原片。</p>
      </div>
      <div v-if="canReview || demoMode" class="pf-inline-actions">
        <button v-if="canReview" type="button" class="btn btn-ghost btn-sm" :disabled="busy"
                data-refresh-feedback @click="refreshReport"><Icon name="refresh" :size="14" />刷新作者报告</button>
        <button v-if="report || demoMode" type="button" class="btn btn-primary btn-sm" :disabled="busy"
                data-export-feedback @click="exportReport"><Icon name="download" :size="14" />导出 HTML</button>
      </div>
    </header>
    <div class="pf-audience-focus-bar">
      <input
        v-model="focusKeyword"
        type="search"
        maxlength="80"
        placeholder="聚焦关键词过滤弹幕与评论（支持空格多词）…"
        aria-label="聚焦关键词过滤观众反馈"
        data-audience-focus-input
      />
      <button v-if="focusKeyword" type="button" class="btn btn-ghost btn-sm" data-audience-focus-clear @click="focusKeyword = ''">清空</button>
    </div>
    <FeedbackCounts v-if="report" :report="report" />
    <p v-if="report && !clusters.length" class="muted">这份报告未发现明显的观众疑问。</p>
    <p v-if="notice" class="message alert-success" role="status">{{ notice }}</p><p v-if="errorText" class="message alert-error" role="alert">{{ errorText }}</p>
    <div class="pf-overview-kpis pf-tabular" data-audience-feedback-metrics><div v-for="item in metrics" :key="item.label" class="panel panel-compact pf-kpi-card"><span>{{ item.label }}</span><strong>{{ item.value }}</strong></div></div>
    <div v-if="timedRows.length" class="pf-feedback-distribution" role="list" aria-label="反馈时间分布"><button v-for="bucket in distribution" :key="bucket.index" type="button" class="pf-feedback-distribution__bar" :style="{height: bucket.height + '%'}" :title="formatStamp(bucket.startMs) + ' · ' + bucket.count + ' 条'" @click="seek(bucket.startMs)"><span v-if="bucket.count">{{ bucket.count }}</span></button></div>
    <div class="pf-feedback-clusters"><article v-for="cluster in clusters" :key="cluster.key" class="panel panel-compact pf-feedback-cluster"><header><h4>{{ cluster.label }}</h4><span class="pf-badge pf-badge--neutral pf-tabular">{{ cluster.count }} 条 · {{ report ? cluster.participants + ' 位观众' : cluster.ratio + '%' }}</span></header><blockquote v-for="item in cluster.items" :key="item.id"><p>{{ item.text }}</p><button v-if="item.playbackMs !== null" type="button" class="pf-time-pill pf-tabular" @click="seek(item.playbackMs)">{{ formatStamp(item.playbackMs) }}</button></blockquote><p v-if="!cluster.items.length" class="muted">暂无匹配反馈</p></article></div>
  </section>
</template>
