<script setup>
import {computed, nextTick, ref, watch} from 'vue';
import VideoQa from '../../VideoQa.vue';
import LearningCards from '../../LearningCards.vue';
import CourseNotesPanel from './CourseNotesPanel.vue';
import Icon from '../../Icon.vue';
import {formatStamp} from '../../lib/format.js';
import {apiJson} from '../shared/apiClient.js';

const props = defineProps({
  source: { type: Object, required: true },
  positionMs: { type: Number, default: 0 },
  token: { type: String, default: '' },
  captions: { type: Array, default: () => [] },
  captionTracks: { type: Array, default: () => [] },
  captionLanguage: { type: String, default: '' },
});
const emit = defineEmits(['seek', 'retry', 'open-interview', 'open-course', 'change-caption-language']);

const query = ref('');
const cardsPanel = ref(null);
const search = ref(null);
const page = ref(0);
const pageSize = 60;
const showAllChapters = ref(false);
const qaAnchorRef = ref(null);
const notesAnchorRef = ref(null);
const cardsAnchorRef = ref(null);
const scriptAnchorRef = ref(null);
const studyView = ref('transcript');
const audioOnly = computed(() => props.source.mediaKind === 'MP3');
const contextLoading = ref(false);
const contextError = ref('');
const contextItems = ref([]);
const contextCoverage = ref({ asr: true, keyframe: false, ocr: false });
const demoImpactOpen = ref(false);
const demoOverwriteManual = ref(false);
const demoRecomputeSummary = ref('');
const demoRecomputedNos = ref([]);

const demoImpactChapters = computed(() => {
  const raw = Array.isArray(props.source.chapters) ? props.source.chapters : [];
  const base = raw.length >= 3
    ? raw.slice(0, 6).map((ch, idx) => ({
        chapter_no: idx + 1,
        title: ch.title || `第 ${idx + 1} 章`,
      }))
    : [
        { chapter_no: 1, title: raw[0]?.title || '第 1 章 · 核心概念与问题背景' },
        { chapter_no: 2, title: raw[1]?.title || '第 2 章 · 关键参数与人工修订要点' },
        { chapter_no: 3, title: raw[2]?.title || '第 3 章 · 工程实践与边界收敛' },
      ];
  return base.map(ch => {
    if (ch.chapter_no === 1) {
      return { ...ch, impact_type: 'TEXT_CHANGED', impact_label: '正文变化', manual_protected: false, rev: demoRecomputedNos.value.includes(1) ? 2 : 1 };
    }
    if (ch.chapter_no === 2) {
      return { ...ch, impact_type: 'BOUNDARY_DRIFT', impact_label: '边界漂移', manual_protected: true, rev: demoRecomputedNos.value.includes(2) ? 3 : 2 };
    }
    return { ...ch, impact_type: 'REUSABLE', impact_label: '可复用重绑', manual_protected: false, rev: 1 };
  });
});

const demoImpactSummary = computed(() => {
  const list = demoImpactChapters.value;
  const total = list.length;
  const reusable = list.filter(c => c.impact_type === 'REUSABLE').length;
  const protectedManual = list.filter(c => c.manual_protected && !demoOverwriteManual.value).length;
  const recompute = list.filter(c => c.impact_type !== 'REUSABLE' && (!c.manual_protected || demoOverwriteManual.value)).length;
  return {
    total,
    reusable,
    reusablePct: total > 0 ? Math.round((reusable / total) * 100) : 0,
    recompute,
    review: 0,
    protectedManual,
  };
});

function runDemoRecomputeAffected() {
  const affected = demoImpactChapters.value
    .filter(c => c.impact_type !== 'REUSABLE' && (!c.manual_protected || demoOverwriteManual.value))
    .map(c => c.chapter_no);
  demoRecomputedNos.value = affected;
  const s = demoImpactSummary.value;
  demoRecomputeSummary.value = `演示态局部重算完成：复用 ${s.reusable} 章 / 重算 ${affected.length} 章 / 保留人工修订 ${s.protectedManual} 章（零网络请求）。`;
}

const activeTrack = computed(() =>
  (props.captionTracks || []).find(t => t.lang === props.captionLanguage) || props.captionTracks?.[0] || null,
);

const activeSegments = computed(() => {
  if (Array.isArray(props.captions) && props.captions.length) return props.captions;
  return Array.isArray(props.source.segments) ? props.source.segments : [];
});

const matches = computed(() => {
  const needle = query.value.trim().toLocaleLowerCase();
  return activeSegments.value.filter(item => !needle || String(item.text || '').toLocaleLowerCase().includes(needle));
});

const totalPages = computed(() => Math.max(1, Math.ceil(matches.value.length / pageSize)));
const pagedMatches = computed(() => matches.value.slice(page.value * pageSize, (page.value + 1) * pageSize));

const contextFrames = computed(() => {
  const frames = Array.isArray(props.source.keyframes) && props.source.keyframes.length
    ? props.source.keyframes : (props.source.chapters || []);
  return frames.map((frame, index) => ({
    id: frame.unit_key || frame.id || `frame-${index + 1}`,
    start_ms: Number(frame.start_ms ?? frame.startMs ?? 0),
    title: frame.label || frame.title || `关键帧 ${index + 1}`,
    text: frame.text || frame.summary || '',
    thumbnail_url: frame.thumbnail_url || frame.thumbnailUrl || '',
    sprite_url: frame.sprite_url || '',
    sprite_cols: Number(frame.sprite_cols) || 0,
    sprite_rows: Number(frame.sprite_rows) || 0,
    sprite_col: Number(frame.sprite_col) || 0,
    sprite_row: Number(frame.sprite_row) || 0,
    sprite_count: Number(frame.sprite_count) || 0,
    sprite_index: frame.sprite_index,
  }));
});

function hasFrameSprite(frame) {
  if (!frame?.sprite_url) return false;
  if (frame.sprite_cols > 0 && frame.sprite_rows > 0) return true;
  return frame.sprite_count > 0 && frame.sprite_index !== undefined;
}

function frameSpriteStyle(frame) {
  if (frame.sprite_cols > 0 && frame.sprite_rows > 0) {
    const cols = Math.max(1, frame.sprite_cols);
    const rows = Math.max(1, frame.sprite_rows);
    const col = Math.max(0, Math.min(cols - 1, frame.sprite_col || 0));
    const row = Math.max(0, Math.min(rows - 1, frame.sprite_row || 0));
    return {
      backgroundImage: `url(${frame.sprite_url})`,
      backgroundSize: `${cols * 100}% ${rows * 100}%`,
      backgroundPosition: `${cols > 1 ? (col / (cols - 1)) * 100 : 0}% ${rows > 1 ? (row / (rows - 1)) * 100 : 0}%`,
    };
  }
  const count = Math.max(1, frame.sprite_count || 1);
  const index = Math.max(0, Math.min(count - 1, Number(frame.sprite_index) || 0));
  const pos = count === 3 ? ['0%', '50%', '100%'][index] : `${(index / Math.max(1, count - 1)) * 100}%`;
  return {
    backgroundImage: `url(${frame.sprite_url})`,
    backgroundSize: `${count * 100}% 100%`,
    backgroundPosition: `${pos} center`,
  };
}

function nearestFrame(startMs) {
  return contextFrames.value.reduce((nearest, item) => {
    if (!nearest) return item;
    return Math.abs(item.start_ms - startMs) < Math.abs(nearest.start_ms - startMs) ? item : nearest;
  }, null);
}

const fusionRows = computed(() => {
  if (contextItems.value.length) return contextItems.value;
  const chapters = Array.isArray(props.source.chapters) ? props.source.chapters : [];
  const segs = activeSegments.value;

  // 有章节划分的长片/课程：按章节聚合真实语音片段 + 对应真实关键帧，信息密度远胜零碎单句
  if (chapters.length && segs.length > 20) {
    return chapters.map((ch, idx) => {
      const start = Number(ch.start_ms) || 0;
      const end = Number(ch.end_ms) || Number(props.source.duration_ms) || Number.MAX_SAFE_INTEGER;
      const inChapter = segs.filter(s => (Number(s.start_ms) || 0) >= start && (Number(s.start_ms) || 0) < end);
      const excerpt = inChapter.slice(0, 3).map(s => String(s.text || '').trim()).filter(Boolean).join(' ');
      return {
        id: ch.id || `fusion-ch-${idx + 1}`,
        start_ms: start,
        end_ms: end < Number.MAX_SAFE_INTEGER ? end : null,
        speaker: ch.title || `章节 ${idx + 1}`,
        summary: ch.summary || '',
        text: excerpt || ch.summary || '点击跳播查看该片段画面',
        cueCount: inChapter.length,
        frame: nearestFrame(start),
      };
    });
  }
  if (segs.length) {
    return segs.slice(0, 40).map((segment, index) => {
      const start = Number(segment.start_ms) || 0;
      return {
        id: segment.segment_id || `fusion-${index + 1}`,
        start_ms: start,
        end_ms: Number(segment.end_ms) || null,
        text: segment.text || '',
        speaker: segment.role || '讲解',
        cueCount: 1,
        frame: nearestFrame(start),
      };
    });
  }
  // 无对白纯画面电影（如开源 CG 短片）：按关键帧与章节生成画面时序卡
  if (contextFrames.value.length) {
    return contextFrames.value.map((frame, index) => ({
      id: frame.id || `fusion-vis-${index + 1}`,
      start_ms: frame.start_ms,
      end_ms: null,
      speaker: frame.title,
      text: frame.text || '无对白原片画面采样，点击直接跳播',
      cueCount: 0,
      frame,
    }));
  }
  return [];
});

/** 面向离线/体验态的确定性主题关键词提取，方便一键反查本片逐字稿。 */
const extractedKeywords = computed(() => {
  const tags = Array.isArray(props.source.rawRef?.tags) ? props.source.rawRef.tags : [];
  if (tags.length) return tags.slice(0, 8);
  const freq = new Map();
  const stop = new Set(['that', 'this', 'with', 'from', 'have', 'they', 'will', 'what', 'when', 'your', 'about', 'there', 'their', 'which', 'would', 'could', 'should', 'going', 'really', 'actually', 'because', 'something', 'just', 'very', 'some', 'more', 'here', 'also', 'into', 'like', 'then', 'than', 'only', 'well', 'know', 'want', 'think']);
  for (const seg of activeSegments.value.slice(0, 260)) {
    const words = String(seg.text || '').match(/[A-Za-z][A-Za-z0-9_+.-]{3,}|[\u4e00-\u9fff]{2,5}/g) || [];
    for (const raw of words) {
      const key = raw.toLowerCase();
      if (stop.has(key)) continue;
      freq.set(raw, (freq.get(raw) || 0) + 1);
    }
  }
  return [...freq.entries()].sort((a, b) => b[1] - a[1]).slice(0, 6).map(([word]) => word);
});

const visibleChapters = computed(() => {
  const list = props.source.chapters || [];
  return showAllChapters.value || list.length <= 6 ? list : list.slice(0, 6);
});

function isCurrentSegment(item) {
  const start = Number(item.start_ms) || 0;
  const end = Number(item.end_ms) || start + 2500;
  return props.positionMs >= start && props.positionMs < end;
}

watch(query, () => { page.value = 0; });
watch(activeSegments, () => { page.value = 0; });
watch(() => props.positionMs, ms => {
  if (query.value.trim()) return;
  const at = activeSegments.value.findIndex(c => ms >= (Number(c.start_ms) || 0) && ms < (Number(c.end_ms) || (Number(c.start_ms) || 0) + 1));
  if (at >= 0) page.value = Math.floor(at / pageSize);
});

async function loadContext(signal) {
  contextLoading.value = false;
  contextError.value = '';
  contextItems.value = [];
  contextCoverage.value = { asr: Boolean(activeSegments.value.length), keyframe: Boolean(contextFrames.value.length), ocr: false };
  if (audioOnly.value || !props.source.isReal || !props.token || !props.source.id) return;
  contextLoading.value = true;
  try {
    const result = await apiJson(`/videos/${encodeURIComponent(props.source.id)}/context`, { token: props.token, signal });
    if (signal.aborted) return;
    const rows = Array.isArray(result?.items) ? result.items : Array.isArray(result?.timeline) ? result.timeline : [];
    contextItems.value = rows.map((row, index) => ({
      id: row.id || row.segment_id || `context-${index + 1}`,
      start_ms: Number(row.start_ms ?? row.startMs ?? 0),
      text: row.text || row.transcript || row.asr_text || '',
      speaker: row.role || row.speaker || '讲解',
      frame: row.keyframe || row.visual || row.frame || null,
    }));
    contextCoverage.value = {
      asr: result?.coverage?.asr !== false && contextItems.value.some(row => row.text),
      keyframe: result?.coverage?.keyframe === true || contextItems.value.some(row => row.frame),
      ocr: result?.coverage?.ocr === true || contextItems.value.some(row => row.frame?.ocr_text || row.ocr_text),
    };
  } catch (error) {
    if (!signal.aborted) contextError.value = String(error?.message || error);
  } finally {
    if (!signal.aborted) contextLoading.value = false;
  }
}
watch(() => [props.source.id, props.source.source_version, props.source.isReal, props.token], (_, __, cleanup) => {
  studyView.value = 'transcript';
  showAllChapters.value = false;
  demoImpactOpen.value = false;
  demoOverwriteManual.value = false;
  demoRecomputeSummary.value = '';
  demoRecomputedNos.value = [];
  query.value = '';
  page.value = 0;
  const controller = new AbortController();
  cleanup(() => controller.abort());
  void loadContext(controller.signal);
}, { immediate: true });

function findText(question) {
  query.value = question;
  studyView.value = 'transcript';
  nextTick(() => {
    scriptAnchorRef.value?.scrollIntoView?.({ block: 'nearest' });
    search.value?.select?.();
  });
}
function jumpToSection(element) {
  element?.scrollIntoView?.({ block: 'start' });
}
</script>

<template>
  <section class="pf-study" data-workbench-panel="report">
    <header class="pf-report-banner">
      <div>
        <h3>课程原文与解析 <small>{{ audioOnly ? '音频' : '视频' }} v{{ source.source_version }}</small></h3>
        <p class="muted">全文逐字稿检索、章节要点划分与音画时序对齐；观众弹幕与评论独立展示。</p>
      </div>
    </header>
    <p v-if="source.loading" role="status">正在载入课程讲解…</p>
    <p v-else-if="source.loadError" class="message alert-error" role="alert">
      {{ source.loadError }} <button class="btn btn-sm" @click="$emit('retry')">重试</button>
    </p>
    <template v-else>
      <div v-if="!audioOnly" class="pf-view-switch pf-inline-actions" role="tablist" aria-label="课程内容视图" data-course-study-subtabs>
        <button type="button" class="pf-view-switch__btn" :class="{ 'is-active': studyView === 'transcript' }" :aria-selected="studyView === 'transcript'" role="tab" @click="studyView = 'transcript'">精读原文与分章</button>
        <button type="button" class="pf-view-switch__btn" :class="{ 'is-active': studyView === 'fusion' }" :aria-selected="studyView === 'fusion'" role="tab" data-study-fusion-tab @click="studyView = 'fusion'">音画融合时序卡 ({{ fusionRows.length }})</button>
        <span class="pf-badge pf-badge--neutral" data-multimodal-coverage>
          {{ activeSegments.length ? 'ASR 逐字稿' : '纯画面原片' }} · {{ contextFrames.length ? '真实关键帧' : '时间锚点' }}
        </span>
      </div>

      <section v-if="!audioOnly && studyView === 'fusion'" class="pf-subcard pf-fusion-timeline" data-audio-visual-fusion>
        <header class="pf-subcard__head">
          <div>
            <h4>音画融合时序卡</h4>
            <p class="muted">真实关键帧画面、章节主题与语音原文按毫秒对齐，点击任意卡片精准跳播。</p>
          </div>
          <span v-if="contextLoading" class="muted" role="status">正在加载音画上下文…</span>
        </header>
        <p v-if="contextError" class="muted">真实上下文暂不可用，已展示本地确定性对齐。</p>
        <div v-if="fusionRows.length" class="pf-fusion-timeline__list">
          <button
            v-for="row in fusionRows"
            :key="row.id"
            type="button"
            class="pf-fusion-timeline__row"
            :class="{ 'is-active': positionMs >= row.start_ms && (!row.end_ms || positionMs < row.end_ms) }"
            @click="$emit('seek', row.start_ms)"
          >
            <time class="pf-time-pill pf-tabular">
              {{ formatStamp(row.start_ms) }}<template v-if="row.end_ms">–{{ formatStamp(row.end_ms) }}</template>
            </time>
            <span class="pf-fusion-timeline__speech">
              <strong>{{ row.speaker }}<small v-if="row.cueCount > 1" class="muted"> · {{ row.cueCount }} 条逐字稿</small></strong>
              <span v-if="row.summary && row.summary !== row.text" class="pf-fusion-timeline__summary">{{ row.summary }}</span>
              <span class="pf-fusion-timeline__excerpt">{{ row.text || '该时间点暂无转写' }}</span>
            </span>
            <span class="pf-fusion-timeline__frame">
              <span
                v-if="hasFrameSprite(row.frame)"
                class="pf-fusion-timeline__sprite"
                :style="frameSpriteStyle(row.frame)"
                role="img"
                :aria-label="row.frame.title || '关键帧'"
              ></span>
              <img v-else-if="row.frame?.thumbnail_url || row.frame?.thumbnailUrl" :src="row.frame.thumbnail_url || row.frame.thumbnailUrl" :alt="row.frame.title || row.frame.label || '关键帧'" loading="lazy" />
              <span v-else>{{ row.frame?.title || row.frame?.label || '时间锚点' }}</span>
            </span>
          </button>
        </div>
        <p v-else class="muted">暂无可对齐的音画片段。</p>
      </section>

      <div v-else>
        <nav class="pf-ui-study-anchors" aria-label="课程精读分区跳转" data-course-study-anchors>
          <button v-if="source.isReal && token" type="button" class="pf-ui-study-anchor-pill" @click="jumpToSection(qaAnchorRef)">证据问答</button>
          <button type="button" class="pf-ui-study-anchor-pill" @click="jumpToSection(notesAnchorRef)">内容解析与分章 ({{ source.chapters?.length || 0 }})</button>
          <button v-if="source.isReal && token" type="button" class="pf-ui-study-anchor-pill" @click="jumpToSection(cardsAnchorRef)">学习卡</button>
          <button type="button" class="pf-ui-study-anchor-pill" @click="jumpToSection(scriptAnchorRef)">逐字稿精读 ({{ matches.length }})</button>
        </nav>

        <template v-if="source.isReal && token">
          <div ref="qaAnchorRef"><VideoQa :key="source.id + '-' + source.source_version" :video="source.rawRef" :position-ms="positionMs" :token="token" @seek="$emit('seek', $event)" @search="findText" /></div>
          <div ref="notesAnchorRef"><CourseNotesPanel :video="source.rawRef" :token="token" @seek="$emit('seek', $event)" @card-created="cardsPanel?.refresh()" /></div>
          <div ref="cardsAnchorRef"><LearningCards ref="cardsPanel" :video="source.rawRef" :token="token" :segments="activeSegments" @seek="$emit('seek', $event)" @open-interview="emit('open-interview', $event)" @open-course="emit('open-course', $event)" /></div>
        </template>

        <section v-else ref="notesAnchorRef" class="panel pf-demo-notes" data-demo-course-notes>
          <div class="pf-demo-notes__head">
            <div>
              <h4>内容解析与片段划分</h4>
              <p class="muted">{{ source.description || '按原片真实时间轴切分章节并对齐逐字稿要点，点击任意片段直达对应秒数。' }}</p>
            </div>
            <div class="pf-inline-actions">
              <span class="pf-badge pf-badge--neutral pf-tabular">
                {{ source.chapters?.length || 0 }} 个片段 · {{ activeSegments.length }} 条逐字稿
              </span>
              <button
                type="button"
                class="btn btn-sm"
                :aria-expanded="demoImpactOpen ? 'true' : 'false'"
                data-toggle-demo-notes-impact
                @click="demoImpactOpen = !demoImpactOpen"
              >
                {{ demoImpactOpen ? '收起字幕修订影响预览' : '字幕修订影响预览（演示）' }}
              </button>
            </div>
          </div>

          <section v-if="demoImpactOpen" class="pf-demo-impact-panel" data-demo-notes-impact aria-label="字幕修订影响预览演示">
            <header class="pf-subcard__head">
              <div>
                <strong>模拟字幕变更：第 1 章正文修订后的局部影响预览</strong>
                <p class="muted">纯前端确定性演示（零网络请求）：展示受影响重算、人工修订保护与其余章节无损复用重绑。</p>
              </div>
              <button
                type="button"
                class="btn btn-primary btn-sm"
                data-demo-recompute-affected
                @click="runDemoRecomputeAffected"
              >
                局部重算受影响章节（保留人工修订）
              </button>
            </header>
            <div class="pf-demo-impact-summary pf-tabular" data-demo-impact-summary>
              <span class="pf-badge pf-badge--neutral">总章数 {{ demoImpactSummary.total }}</span>
              <span class="pf-badge pf-badge--ok">可复用重绑 {{ demoImpactSummary.reusable }} 章（{{ demoImpactSummary.reusablePct }}%）</span>
              <span class="pf-badge pf-badge--warn">需重算 {{ demoImpactSummary.recompute }} 章</span>
              <span class="pf-badge pf-badge--accent">受保护人工修订 {{ demoImpactSummary.protectedManual }} 章</span>
            </div>
            <ul class="pf-demo-impact-list">
              <li v-for="ch in demoImpactChapters" :key="`demo-imp-${ch.chapter_no}`" class="pf-impact-row" :data-demo-impact-chapter="ch.chapter_no">
                <div class="pf-impact-row__main">
                  <strong>第 {{ ch.chapter_no }} 章 · {{ ch.title }}</strong>
                  <span class="pf-badge" :class="ch.impact_type === 'REUSABLE' ? 'pf-badge--ok' : 'pf-badge--warn'">
                    {{ ch.impact_label }}
                  </span>
                  <span v-if="ch.manual_protected" class="pf-badge pf-badge--accent">🔒 人工修订受保护</span>
                  <small class="muted pf-tabular">r{{ ch.rev }}</small>
                </div>
                <label v-if="ch.manual_protected" class="pf-toggle-inline">
                  <input
                    v-model="demoOverwriteManual"
                    type="checkbox"
                    :data-demo-overwrite-manual="ch.chapter_no"
                  />
                  <span>允许覆盖人工修订</span>
                </label>
              </li>
            </ul>
            <p v-if="demoRecomputeSummary" class="message alert-success" role="status" data-demo-recompute-summary>
              {{ demoRecomputeSummary }}
            </p>
          </section>

          <div v-if="extractedKeywords.length && activeSegments.length" class="pf-demo-notes__tags">
            <span class="muted">核心词快搜：</span>
            <button
              v-for="kw in extractedKeywords"
              :key="kw"
              type="button"
              class="pf-ui-hot-pill"
              @click="findText(kw)"
            >
              {{ kw }}
            </button>
          </div>

          <ul v-if="visibleChapters.length" class="pf-plain-list pf-chapter-notes-list">
            <li v-for="(ch, idx) in visibleChapters" :key="ch.id" class="pf-chapter-note-item">
              <button type="button" class="quote-btn compact pf-tabular" @click="$emit('seek', ch.start_ms)">
                {{ String(idx + 1).padStart(2, '0') }} · {{ formatStamp(ch.start_ms) }}<template v-if="ch.end_ms">–{{ formatStamp(ch.end_ms) }}</template>
              </button>
              <div class="pf-chapter-note-item__body">
                <strong>{{ ch.title }}</strong>
                <span v-if="ch.summary" class="muted">{{ ch.summary }}</span>
              </div>
            </li>
          </ul>
          <button
            v-if="(source.chapters?.length || 0) > 6"
            type="button"
            class="btn btn-ghost btn-sm"
            @click="showAllChapters = !showAllChapters"
          >
            {{ showAllChapters ? '收起部分章节' : `展开全部 ${source.chapters.length} 个章节划分` }}
          </button>
        </section>

        <section ref="scriptAnchorRef" class="pf-transcript-box" aria-label="字幕逐字稿" data-transcript-panel>
          <div class="pf-transcript-box__toolbar">
            <div class="pf-transcript-box__title">
              <h4><Icon name="file" :size="15" />字幕 / 逐字稿</h4>
              <span v-if="activeTrack" class="pf-badge pf-badge--neutral">{{ activeTrack.label }}</span>
            </div>
            <label v-if="captionTracks.length" class="pf-transcript-lang">
              <span>字幕语言</span>
              <select
                :value="captionLanguage"
                aria-label="字幕语言"
                @change="emit('change-caption-language', $event.target.value)"
              >
                <option v-for="track in captionTracks" :key="track.lang" :value="track.lang">
                  {{ track.lang }} · {{ track.label }}
                </option>
              </select>
            </label>
          </div>

          <div class="pf-transcript-box__searchbar">
            <input
              ref="search"
              v-model="query"
              type="search"
              aria-label="搜索字幕"
              placeholder="搜索本片逐字稿关键词（回车或点击即可跳播）"
            />
            <div class="pf-transcript-pager pf-tabular">
              <span>{{ matches.length }} 条 · 第 {{ page + 1 }} / {{ totalPages }} 页</span>
              <button type="button" class="btn btn-ghost btn-sm" :disabled="page === 0" @click="page--">上一页</button>
              <button type="button" class="btn btn-ghost btn-sm" :disabled="page + 1 >= totalPages" @click="page++">下一页</button>
            </div>
          </div>

          <ol v-if="pagedMatches.length" class="pf-study-list pf-transcript-ol">
            <li v-for="item in pagedMatches" :key="item.segment_id || item.start_ms">
              <button
                type="button"
                class="pf-study-row"
                :class="{ 'is-current': isCurrentSegment(item) }"
                :aria-current="isCurrentSegment(item) ? 'true' : undefined"
                @click="$emit('seek', item.start_ms)"
              >
                <time class="pf-tabular">{{ formatStamp(item.start_ms) }}</time>
                <span>{{ item.text }}</span>
              </button>
            </li>
          </ol>
          <p v-else class="muted pf-empty-inline">
            {{ query ? '没有匹配原文，试试缩短关键词。' : '本作品为无对白原片或暂未配置字幕，可结合上方「关键帧」与「音画融合时序卡」浏览。' }}
          </p>
        </section>
      </div>
    </template>
  </section>
</template>
