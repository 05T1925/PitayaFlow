<script setup>
import {computed, ref, watch} from 'vue';
import Icon from '../../Icon.vue';
import {apiJson} from '../shared/apiClient.js';
import {formatStamp} from '../../lib/format.js';

const props = defineProps({
  mediaId: { type: String, default: '' },
  token: { type: String, default: '' },
  demoMode: { type: Boolean, default: false },
  isReal: { type: Boolean, default: false },
  segments: { type: Array, default: () => [] },
  questions: { type: Array, default: () => [] },
});

const emit = defineEmits(['seek']);

const expanded = ref(false);
const loading = ref(false);
const loadError = ref('');
const speechFlow = ref(null);
const weaknessRadar = ref(null);

const FILLER_RE = /(嗯+|呃+|啊+|就是说|然后呢?|那个|其实|怎么说呢|\b(?:um+|uh+|like|basically|you know)\b)/gi;

function computeDemoSpeechFlow(segments) {
  const meSegs = (segments || []).filter(s => String(s.role || '').toUpperCase() === 'ME');
  const interviewerSegs = (segments || []).filter(s => String(s.role || '').toUpperCase() === 'INTERVIEWER');
  const meMs = meSegs.reduce((sum, s) => sum + Math.max(0, (Number(s.end_ms) || 0) - (Number(s.start_ms) || 0)), 0);
  const interviewerMs = interviewerSegs.reduce((sum, s) => sum + Math.max(0, (Number(s.end_ms) || 0) - (Number(s.start_ms) || 0)), 0);
  const chars = meSegs.reduce((sum, s) => sum + String(s.text || '').replace(/\s+/g, '').length, 0);
  const minutes = meMs > 0 ? meMs / 60000 : 0.5;
  const cpm = meMs > 0 ? Math.round(chars / Math.max(minutes, 0.1)) : 0;
  const talkRatio = meMs + interviewerMs > 0 ? Number((meMs / (meMs + interviewerMs)).toFixed(2)) : 0;
  const pauses = [];
  let fillerTotal = 0;
  for (let i = 0; i < meSegs.length; i++) {
    const matches = String(meSegs[i].text || '').match(FILLER_RE);
    if (matches) fillerTotal += matches.length;
    if (i > 0) {
      const gap = (Number(meSegs[i].start_ms) || 0) - (Number(meSegs[i - 1].end_ms) || 0);
      if (gap >= 3000) pauses.push({ start_ms: Number(meSegs[i - 1].end_ms) || 0, gap_ms: gap });
    }
  }
  const hint = cpm > 260
    ? '语速偏快，核心架构数字建议放慢停顿半拍。'
    : cpm > 0 && cpm < 130
      ? '语速偏缓，可提前用结论先行模板压缩铺垫。'
      : '语速、停顿与发言占比整体平稳（体验演示统计）。';
  return {
    source: 'DEMO_LOCAL_ESTIMATE',
    candidate_ms: meMs,
    interviewer_ms: interviewerMs,
    chars_per_minute: cpm,
    candidate_talk_ratio: talkRatio,
    long_pause_count: pauses.length,
    long_pauses: pauses.slice(0, 4),
    filler_count: fillerTotal,
    tips: [hint],
  };
}

function computeDemoRadar(questions) {
  const counts = new Map();
  for (const q of questions || []) {
    for (const gap of q.gaps || []) {
      const clean = String(gap).trim();
      const label = clean.length > 72 ? `${clean.slice(0, 71)}…` : clean;
      counts.set(label, (counts.get(label) || 0) + 1);
    }
  }
  const topWeaknesses = [...counts.entries()].map(([gap, occurrences]) => ({ gap, occurrences }));
  return {
    source: 'DEMO_LOCAL_ESTIMATE',
    session_count: 1,
    total_questions: (questions || []).length,
    top_weaknesses: topWeaknesses.slice(0, 5),
  };
}

async function loadAnalytics(fetchRemote = false) {
  if (!props.mediaId) return;
  loadError.value = '';
  if (props.demoMode || !props.isReal) {
    speechFlow.value = computeDemoSpeechFlow(props.segments);
    weaknessRadar.value = computeDemoRadar(props.questions);
    return;
  }
  // In real mode, show local client-side estimate only until user opens the radar or server responds;
  // never silently pretend a failed remote call succeeded.
  if (!speechFlow.value) {
    speechFlow.value = computeDemoSpeechFlow(props.segments);
    weaknessRadar.value = computeDemoRadar(props.questions);
  }
  if (!fetchRemote || !props.token) {
    return;
  }
  loading.value = true;
  try {
    const [flowRes, radarRes] = await Promise.allSettled([
      apiJson(`/media/${encodeURIComponent(props.mediaId)}/speech-flow`, { token: props.token }),
      apiJson('/analytics/weakness-radar', { token: props.token }),
    ]);
    const errors = [];
    if (flowRes.status === 'fulfilled' && flowRes.value) {
      speechFlow.value = flowRes.value;
    } else if (flowRes.status === 'rejected') {
      errors.push(`表达节奏读取失败：${flowRes.reason?.message || flowRes.reason}`);
    }
    if (radarRes.status === 'fulfilled' && radarRes.value) {
      weaknessRadar.value = radarRes.value;
    } else if (radarRes.status === 'rejected') {
      errors.push(`跨场薄弱点雷达读取失败：${radarRes.reason?.message || radarRes.reason}`);
    }
    loadError.value = errors.join('；');
  } finally {
    loading.value = false;
  }
}

watch(() => [props.mediaId, props.segments?.length, props.questions?.length], () => loadAnalytics(expanded.value), { immediate: true });
watch(expanded, isOpen => {
  if (isOpen) loadAnalytics(true);
});

const talkRatioPct = computed(() => {
  const raw = speechFlow.value?.candidate_talk_ratio;
  if (raw === null || raw === undefined || Number.isNaN(Number(raw))) return 0;
  return Math.round(Number(raw) * 100);
});
const tipsList = computed(() => {
  if (Array.isArray(speechFlow.value?.tips) && speechFlow.value.tips.length) {
    return speechFlow.value.tips;
  }
  return speechFlow.value?.pacing_hint ? [speechFlow.value.pacing_hint] : [];
});
const topGaps = computed(() => {
  const list = weaknessRadar.value?.top_weaknesses || weaknessRadar.value?.recurring_gaps || [];
  return Array.isArray(list) ? list.slice(0, 5) : [];
});
const analyzedSessions = computed(() =>
  weaknessRadar.value?.session_count ?? weaknessRadar.value?.sessions_analyzed ?? weaknessRadar.value?.total_sessions ?? 0,
);
const sourceBadge = computed(() =>
  speechFlow.value?.source === 'SERVER_DETERMINISTIC'
    ? '服务端轨 A 确定性统计 · 零模型消耗'
    : '本地时间轴预览 · 展开拉取服务端跨场统计',
);
</script>

<template>
  <section class="pf-speech-radar" data-speech-flow-radar>
    <div class="pf-speech-radar__head">
      <div class="pf-speech-radar__title">
        <Icon name="activity" :size="15" />
        <strong>表达节奏 &amp; 跨场薄弱点雷达</strong>
        <span class="pf-badge pf-badge--muted">{{ sourceBadge }}</span>
      </div>
      <button type="button" class="btn btn-ghost btn-sm" data-toggle-speech-radar @click="expanded = !expanded">
        {{ expanded ? '收起详情' : '展开雷达' }}
      </button>
    </div>

    <p v-if="loadError" class="pf-speech-error" role="alert" data-speech-radar-error>
      <Icon name="alert" :size="13" /><span>{{ loadError }}</span>
    </p>

    <div v-if="speechFlow" class="pf-speech-kpis">
      <div class="pf-speech-kpi">
        <small>候选人语速</small>
        <strong class="pf-tabular">{{ speechFlow.chars_per_minute ?? speechFlow.wpm ?? '—' }} 字/分</strong>
      </div>
      <div class="pf-speech-kpi">
        <small>发言占比</small>
        <strong class="pf-tabular">{{ talkRatioPct }}%</strong>
      </div>
      <div class="pf-speech-kpi">
        <small>长停顿 (≥3s)</small>
        <strong class="pf-tabular">{{ speechFlow.long_pause_count ?? 0 }} 次</strong>
      </div>
      <div class="pf-speech-kpi">
        <small>口头禅频次</small>
        <strong class="pf-tabular">{{ speechFlow.filler_count ?? 0 }} 次</strong>
      </div>
    </div>

    <div v-if="expanded" class="pf-speech-radar__body">
      <div v-if="tipsList.length" class="pf-speech-tips">
        <p v-for="(tip, idx) in tipsList" :key="idx" class="muted pf-speech-hint">
          • {{ tip }}
        </p>
      </div>

      <div v-if="speechFlow?.top_fillers?.length" class="pf-speech-pauses">
        <small class="muted">高频口头禅：</small>
        <span v-for="f in speechFlow.top_fillers" :key="f.token" class="pf-badge pf-badge--muted pf-tabular">
          「{{ f.token }}」×{{ f.count }}
        </span>
      </div>

      <div v-if="speechFlow?.long_pauses?.length" class="pf-speech-pauses">
        <small class="muted">停顿定位：</small>
        <button
          v-for="(pause, idx) in speechFlow.long_pauses"
          :key="idx"
          type="button"
          class="pf-time-pill pf-tabular"
          @click="emit('seek', pause.start_ms)"
        >
          {{ formatStamp(pause.start_ms) }} (+{{ Math.round((pause.gap_ms ?? pause.duration_ms ?? 0) / 1000) }}s)
        </button>
      </div>

      <div v-if="topGaps.length" class="pf-radar-list">
        <small class="muted">跨场高频缺口（已分析 {{ analyzedSessions }} 场）：</small>
        <div class="pf-radar-bars">
          <div v-for="(item, idx) in topGaps" :key="idx" class="pf-radar-row">
            <span class="pf-radar-row__label">{{ item.gap || item.theme || item.topic || item.label }}</span>
            <span class="pf-radar-row__count pf-tabular">{{ item.occurrences ?? item.count ?? 1 }} 次</span>
          </div>
        </div>
      </div>
      <p v-else-if="!loading" class="muted">跨场统计将在累计更多复盘报告后自动聚合薄弱主题。</p>
    </div>
  </section>
</template>

<style scoped>
.pf-speech-radar {
  border: 1px solid var(--border-1);
  background: var(--surface-1);
  color: var(--text-body);
  border-radius: 12px;
  padding: 12px 14px;
  margin-bottom: 12px;
  display: flex;
  flex-direction: column;
  gap: 10px;
}
.pf-speech-radar__head {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 8px;
  flex-wrap: wrap;
}
.pf-speech-radar__title {
  display: inline-flex;
  align-items: center;
  gap: 6px;
  font-size: 13px;
  color: var(--text-strong);
  flex-wrap: wrap;
}
.pf-speech-error {
  margin: 0;
  padding: 6px 10px;
  border-radius: 8px;
  background: var(--danger-100);
  color: var(--danger-700);
  font-size: 12px;
  display: flex;
  align-items: center;
  gap: 6px;
}
.pf-speech-kpis {
  display: grid;
  grid-template-columns: repeat(4, minmax(0, 1fr));
  gap: 8px;
}
.pf-speech-kpi {
  background: var(--surface-2);
  border: 1px solid var(--border-1);
  border-radius: 8px;
  padding: 8px 10px;
  display: flex;
  flex-direction: column;
  gap: 2px;
}
.pf-speech-kpi small {
  font-size: 11px;
  color: var(--text-muted);
}
.pf-speech-kpi strong {
  font-size: 15px;
  color: var(--text-strong);
}
.pf-speech-radar__body {
  border-top: 1px solid var(--border-1);
  padding-top: 10px;
  display: flex;
  flex-direction: column;
  gap: 8px;
}
.pf-speech-tips {
  display: flex;
  flex-direction: column;
  gap: 4px;
}
.pf-speech-hint {
  margin: 0;
  font-size: 12px;
}
.pf-speech-pauses {
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  gap: 6px;
}
.pf-radar-bars {
  display: flex;
  flex-direction: column;
  gap: 6px;
  margin-top: 4px;
}
.pf-radar-row {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 10px;
  font-size: 12px;
  background: var(--surface-2);
  border: 1px solid var(--border-1);
  color: var(--text-body);
  padding: 6px 10px;
  border-radius: 8px;
}
.pf-radar-row__label {
  min-width: 0;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}
.pf-radar-row__count {
  color: var(--brand-600);
  font-weight: 600;
  flex-shrink: 0;
}
@media (max-width: 640px) {
  .pf-speech-kpis {
    grid-template-columns: repeat(2, minmax(0, 1fr));
  }
}
</style>
