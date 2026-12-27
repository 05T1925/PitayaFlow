<script setup>
import {computed, onMounted, ref, watch} from 'vue';
import {formatTimecode} from '../../lib/format.js';
import {courseNotesFilename, exportCourseNotesMarkdown} from '../../lib/course-notes-export.js';
import {httpError} from '../../lib/http-error.js';
import {notifyUnauthorized} from '../../lib/apiClient.js';

const props = defineProps({
  token: {type: String, default: ''},
  video: {type: Object, default: null},
});

const emit = defineEmits(['seek', 'card-created']);

const loading = ref(false);
const generating = ref(false);
const revisingChapter = ref(0);
const savingCardKey = ref('');
const notes = ref(null);
const errorText = ref('');
const noticeText = ref('');
const openAnswers = ref(new Set());
const reviseDrafts = ref({});
const generationMode = ref('EXTRACTIVE_LOCAL');
const viewMode = ref('list'); // 'list' | 'mindmap'

const FALLBACK_LABELS = {
  NOTES_MODEL_DISABLED: '服务端未开启模型模式',
  MODEL_UNCONFIGURED: '未配置辅助模型',
  MODEL_ENDPOINT_BLOCKED: '模型地址未通过安全校验',
  MODEL_CROSS_CHAPTER_CITATION: '模型存在越界引用已拦截',
  MODEL_EMPTY_GROUNDED_POINTS: '模型缺少有效原文引用',
  MODEL_INVALID_STRUCTURE: '模型返回结构不合格',
  MODEL_INVALID_JSON: '模型返回格式异常',
  MODEL_TIMEOUT: '模型调用超时',
  MODEL_INTERRUPTED: '模型调用中断',
  MODEL_NETWORK_ERROR: '模型网络连接失败',
};

function formatFallback(reason) {
  if (!reason) return '';
  if (reason.startsWith('MODEL_HTTP_')) return `模型请求失败（HTTP ${reason.slice(11)}）`;
  return FALLBACK_LABELS[reason] || reason;
}

const canOperate = computed(() => Boolean(props.token && props.video?.video_id));

async function callApi(path, options = {}) {
  const headers = new Headers(options.headers || {});
  if (props.token) headers.set('Authorization', `Bearer ${props.token}`);
  const response = await fetch(`/api/v1${path}`, {...options, headers, cache: 'no-store'});
  if (response.status === 401) notifyUnauthorized();
  if (!response.ok) throw await httpError(response);
  return response.status === 204 ? null : response.json();
}

async function loadLatest() {
  if (!canOperate.value) {
    notes.value = null;
    return;
  }
  loading.value = true;
  errorText.value = '';
  try {
    const data = await callApi(`/videos/${encodeURIComponent(props.video.video_id)}/course-notes`);
    notes.value = data?.exists ? data : null;
    if (data?.exists && ['EXTRACTIVE_LOCAL', 'MODEL_GENERATED'].includes(data.generation_mode)) {
      generationMode.value = data.generation_mode;
    }
  } catch (err) {
    errorText.value = String(err?.message || err);
  } finally {
    loading.value = false;
  }
}

async function generateNotes() {
  if (!canOperate.value) return;
  generating.value = true;
  errorText.value = '';
  noticeText.value = '';
  try {
    const data = await callApi(`/videos/${encodeURIComponent(props.video.video_id)}/course-notes`, {
      method: 'POST',
      headers: {'Content-Type': 'application/json'},
      body: JSON.stringify({source_version: Number(props.video.source_version) || 1, generation_mode: generationMode.value}),
    });
    notes.value = data;
    noticeText.value = data?.generation_mode === 'MODEL_GENERATED'
      ? `已生成 ${data?.total_chapters ?? 0} 章受控模型课程笔记（每条引文由服务端回填）。`
      : `已生成 ${data?.total_chapters ?? 0} 章本地课程笔记（每条已绑定原片时间码）。`;
  } catch (err) {
    errorText.value = String(err?.message || err);
  } finally {
    generating.value = false;
  }
}

async function reviseChapter(chapterNo) {
  if (!notes.value?.notes_id || notes.value.read_only) return;
  revisingChapter.value = chapterNo;
  errorText.value = '';
  noticeText.value = '';
  try {
    const instruction = String(reviseDrafts.value[chapterNo] || '').trim();
    const updated = await callApi(
      `/course-notes/${encodeURIComponent(notes.value.notes_id)}/chapters/${chapterNo}/revise`,
      {
        method: 'POST',
        headers: {'Content-Type': 'application/json'},
        body: JSON.stringify({instruction: instruction || null, generation_mode: generationMode.value}),
      },
    );
    notes.value = updated;
    reviseDrafts.value[chapterNo] = '';
    noticeText.value = `第 ${chapterNo} 章已局部重算，其余章节保持原修订版本未改动。`;
  } catch (err) {
    errorText.value = String(err?.message || err);
  } finally {
    revisingChapter.value = 0;
  }
}

async function saveAsLearningCard(point, key) {
  const cite = Array.isArray(point?.citations) ? point.citations[0] : null;
  if (!canOperate.value || !cite?.segment_id) return;
  savingCardKey.value = key;
  errorText.value = '';
  noticeText.value = '';
  try {
    await callApi('/learning-cards', {
      method: 'POST',
      headers: {'Content-Type': 'application/json'},
      body: JSON.stringify({
        videoId: props.video.video_id,
        sourceVersion: Number(notes.value?.source_version || props.video.source_version || 1),
        segmentId: Number(cite.segment_id),
        source_kind: 'COURSE_NOTE',
        question: point.question || `课程笔记要点 · ${formatTimecode(cite.start_ms)}`,
        note: point.answer || point.text || '',
      }),
    });
    noticeText.value = `已沉淀为私有学习卡（绑定 ${formatTimecode(cite.start_ms)} 片段），可在学习卡列表安排间隔复习。`;
    emit('card-created');
  } catch (err) {
    errorText.value = String(err?.message || err);
  } finally {
    savingCardKey.value = '';
  }
}

function toggleAnswer(key) {
  const next = new Set(openAnswers.value);
  if (next.has(key)) next.delete(key);
  else next.add(key);
  openAnswers.value = next;
}

function downloadMarkdown() {
  if (!notes.value) return;
  const md = exportCourseNotesMarkdown(notes.value);
  const blob = new Blob([md], {type: 'text/markdown;charset=utf-8'});
  const url = URL.createObjectURL(blob);
  const anchor = document.createElement('a');
  anchor.href = url;
  anchor.download = courseNotesFilename(notes.value);
  anchor.click();
  setTimeout(() => URL.revokeObjectURL(url), 1000);
}

onMounted(loadLatest);
watch(() => [props.token, props.video?.video_id, props.video?.source_version], loadLatest);
</script>

<template>
  <section class="cn-panel" aria-label="确定性课程笔记">
    <header class="cn-head">
      <div>
        <h4>分章课程笔记</h4>
        <p class="cn-sub">按讲解停顿确定性分章，每条要点/自测题严格绑定真实时间码，支持单章局部修订与一键沉淀学习卡。</p>
      </div>
      <div class="cn-head-actions">
        <label class="cn-mode">生成模式
          <select v-model="generationMode" :disabled="generating || revisingChapter !== 0">
            <option value="EXTRACTIVE_LOCAL">本地原文抽取（默认）</option>
            <option value="MODEL_GENERATED">受控模型归纳</option>
          </select>
        </label>
        <button type="button" class="btn btn-sm btn-primary" :disabled="!canOperate || generating" @click="generateNotes">
          {{ generating ? '生成中…' : (notes ? '刷新 / 生成新版' : '生成分章笔记') }}
        </button>
        <button v-if="notes" type="button" class="btn btn-sm" @click="viewMode = viewMode === 'mindmap' ? 'list' : 'mindmap'" data-notes-mindmap-toggle>
          {{ viewMode === 'mindmap' ? '列表视图' : '思维导图视图' }}
        </button>
        <button v-if="notes" type="button" class="btn btn-sm" @click="downloadMarkdown">导出 Markdown</button>
      </div>
    </header>

    <p v-if="errorText" class="message alert-error" role="alert">{{ errorText }}</p>
    <p v-if="noticeText" class="message" role="status">{{ noticeText }}</p>
    <p v-if="loading" class="muted">正在读取课程笔记…</p>

    <div v-else-if="notes" class="cn-body">
      <div class="cn-meta">
        <span>已完成 {{ notes.ready_chapters }}/{{ notes.total_chapters }} 章</span>
        <span>规则 {{ notes.plan_rule }}</span>
        <span>{{ notes.generation_mode === 'MODEL_GENERATED' ? '模型归纳（引用已校验）' : '本地确定性原文抽取' }}</span>
        <span v-if="notes.fallback_reason" class="cn-fallback">已回退：{{ formatFallback(notes.fallback_reason) }}</span>
        <span v-if="notes.read_only" class="cn-stale">只读 · {{ notes.notice }}</span>
      </div>

      <div v-if="viewMode === 'mindmap'" class="cn-mindmap" data-notes-mindmap>
        <div class="cn-mindmap__root">
          <strong>{{ video?.title || '课程知识导图' }}</strong>
          <small class="muted">{{ notes.total_chapters }} 章 · 点击任意时间戳即时回看原片</small>
        </div>
        <ul class="cn-mindmap__branches">
          <li v-for="ch in notes.chapters" :key="`mm-${ch.chapter_no}`" class="cn-mindmap__branch">
            <div class="cn-mindmap__node cn-mindmap__node--chapter">
              <strong>第 {{ ch.chapter_no }} 章 · {{ ch.title }}</strong>
              <button type="button" class="cn-time-btn pf-tabular" @click="emit('seek', ch.start_ms)">
                ▶ {{ formatTimecode(ch.start_ms) }}
              </button>
            </div>
            <ul v-if="ch.key_points?.length || ch.mistakes?.length" class="cn-mindmap__leaves">
              <li v-for="(pt, idx) in ch.key_points || []" :key="`mm-kp-${ch.chapter_no}-${idx}`" class="cn-mindmap__leaf">
                <span>{{ pt.text }}</span>
                <button
                  v-if="pt.citations?.[0]"
                  type="button"
                  class="cn-time-btn pf-tabular"
                  @click="emit('seek', pt.citations[0].start_ms)"
                >
                  {{ formatTimecode(pt.citations[0].start_ms) }}
                </button>
              </li>
              <li v-for="(m, idx) in ch.mistakes || []" :key="`mm-m-${ch.chapter_no}-${idx}`" class="cn-mindmap__leaf cn-mindmap__leaf--warn">
                <span>易错：{{ m.text }}</span>
                <button
                  v-if="m.citations?.[0]"
                  type="button"
                  class="cn-time-btn pf-tabular"
                  @click="emit('seek', m.citations[0].start_ms)"
                >
                  {{ formatTimecode(m.citations[0].start_ms) }}
                </button>
              </li>
            </ul>
          </li>
        </ul>
      </div>

      <template v-else>
      <article v-for="ch in notes.chapters" :key="ch.chapter_no" class="cn-chapter" :data-chapter-no="ch.chapter_no">
        <header class="cn-ch-head">
          <div>
            <strong>{{ ch.title }}</strong>
            <small class="cn-mode-badge">{{ ch.generation_mode === 'MODEL_GENERATED' ? '模型归纳' : '本地抽取' }}</small>
            <small class="pf-tabular">
              {{ formatTimecode(ch.start_ms) }}–{{ formatTimecode(ch.end_ms) }} · {{ ch.unit_count }} 段 · r{{ ch.rev }}
            </small>
          </div>
          <span v-if="ch.fallback_reason" class="cn-fallback">已回退：{{ formatFallback(ch.fallback_reason) }}</span>
          <button type="button" class="cn-time-btn pf-tabular" @click="emit('seek', ch.start_ms)">
            ▶ {{ formatTimecode(ch.start_ms) }}
          </button>
        </header>

        <p v-if="ch.instruction && ch.matched_unit_count === 0" class="muted">本章未命中修订关键词，按原时间顺序展示。</p>
        <p v-if="ch.status === 'NO_EVIDENCE'" class="muted">本章暂无可用讲解片段。</p>
        <template v-else>
          <div v-if="ch.key_points?.length" class="cn-block">
            <h5>核心要点</h5>
            <ul class="cn-list">
              <li v-for="(pt, idx) in ch.key_points" :key="idx" class="cn-item">
                <span>{{ pt.text }}</span>
                <span class="cn-cites">
                  <button
                    v-for="cite in pt.citations || []"
                    :key="cite.unit_id"
                    type="button"
                    class="cn-time-btn pf-tabular"
                    @click="emit('seek', cite.start_ms)"
                  >
                    {{ formatTimecode(cite.start_ms) }}
                  </button>
                  <button
                    v-if="pt.citations?.length"
                    type="button"
                    class="cn-card-btn"
                    :disabled="savingCardKey === `${ch.chapter_no}-kp-${idx}`"
                    @click="saveAsLearningCard(pt, `${ch.chapter_no}-kp-${idx}`)"
                  >
                    + 存学习卡
                  </button>
                </span>
              </li>
            </ul>
          </div>

          <div v-if="ch.self_test?.length" class="cn-block">
            <h5>自测题（答案默认折叠）</h5>
            <ul class="cn-list">
              <li v-for="(q, idx) in ch.self_test" :key="idx" class="cn-item">
                <div>
                  <strong>{{ q.question }}</strong>
                  <div class="cn-quiz-bar">
                    <button type="button" class="cn-link-btn" @click="toggleAnswer(`${ch.chapter_no}-q-${idx}`)">
                      {{ openAnswers.has(`${ch.chapter_no}-q-${idx}`) ? '隐藏参考要点' : '查看参考要点' }}
                    </button>
                    <button
                      v-for="cite in q.citations || []"
                      :key="cite.unit_id"
                      type="button"
                      class="cn-time-btn pf-tabular"
                      @click="emit('seek', cite.start_ms)"
                    >
                      {{ formatTimecode(cite.start_ms) }}
                    </button>
                  </div>
                  <p v-if="openAnswers.has(`${ch.chapter_no}-q-${idx}`)" class="cn-answer">{{ q.answer }}</p>
                </div>
              </li>
            </ul>
          </div>

          <div v-if="ch.mistakes?.length" class="cn-block">
            <h5>易错提示</h5>
            <ul class="cn-list">
              <li v-for="(m, idx) in ch.mistakes" :key="idx" class="cn-item">
                <span>{{ m.text }}</span>
                <span class="cn-cites">
                  <button
                    v-for="cite in m.citations || []"
                    :key="cite.unit_id"
                    type="button"
                    class="cn-time-btn pf-tabular"
                    @click="emit('seek', cite.start_ms)"
                  >
                    {{ formatTimecode(cite.start_ms) }}
                  </button>
                </span>
              </li>
            </ul>
          </div>
        </template>

        <div v-if="!notes.read_only && ch.revision_count < ch.max_revisions" class="cn-revise">
          <input
            v-model="reviseDrafts[ch.chapter_no]"
            type="text"
            maxlength="200"
            placeholder="输入本章聚焦关键词（如：复杂度 / 状态转移），仅重算本章…"
          />
          <button
            type="button"
            class="btn btn-sm"
            :disabled="revisingChapter === ch.chapter_no"
            @click="reviseChapter(ch.chapter_no)"
          >
            {{ revisingChapter === ch.chapter_no ? '重算中…' : `修订本章 (${ch.revision_count}/${ch.max_revisions})` }}
          </button>
        </div>
      </article>
      </template>
    </div>

    <p v-else class="muted">当前视频尚未生成分章笔记；点击右上角「生成分章笔记」即可基于真实讲解片段生成。</p>
  </section>
</template>

<style scoped>
.cn-panel { border: 1px solid var(--border-1); border-radius: 12px; padding: 12px; display: grid; gap: 10px; background: var(--surface-2); }
.cn-head { display: flex; justify-content: space-between; align-items: flex-start; gap: 10px; flex-wrap: wrap; }
.cn-head h4 { margin: 0; font-size: 14px; }
.cn-sub { margin: 4px 0 0; font-size: 12px; color: var(--text-muted); }
.cn-head-actions { display: flex; gap: 6px; flex-wrap: wrap; }
.cn-mode { display: inline-flex; align-items: center; gap: 5px; font-size: 12px; color: var(--text-muted); }
.cn-mode select { padding: 4px 6px; border: 1px solid var(--border-1); border-radius: 6px; background: var(--surface-1); color: var(--text-body); }
.cn-meta { display: flex; gap: 10px; flex-wrap: wrap; font-size: 12px; color: var(--text-muted); }
.cn-stale { color: var(--danger-700); font-weight: 600; }
.cn-fallback { color: var(--danger-700); font-size: 11px; }
.cn-body { display: grid; gap: 10px; }
.cn-chapter { border: 1px solid var(--border-1); border-radius: 10px; padding: 10px; background: var(--surface-1); display: grid; gap: 8px; }
.cn-ch-head { display: flex; justify-content: space-between; align-items: center; gap: 8px; }
.cn-ch-head small { display: block; color: var(--text-muted); font-size: 11px; margin-top: 2px; }
.cn-mode-badge { display: inline-block; width: fit-content; color: var(--accent-warm); }
.cn-block h5 { margin: 0 0 4px; font-size: 12px; color: var(--text-muted); }
.cn-list { margin: 0; padding-left: 16px; display: grid; gap: 6px; font-size: 13px; }
.cn-item { display: flex; justify-content: space-between; gap: 8px; align-items: flex-start; flex-wrap: wrap; }
.cn-cites, .cn-quiz-bar { display: inline-flex; gap: 6px; align-items: center; flex-wrap: wrap; }
.cn-time-btn, .cn-card-btn, .cn-link-btn { padding: 2px 7px; border-radius: 6px; border: 1px solid var(--border-1); background: var(--surface-2); color: var(--text-body); font-size: 11px; cursor: pointer; }
.cn-answer { margin: 6px 0 0; padding: 6px 8px; border-radius: 6px; background: var(--surface-2); font-size: 12px; }
.cn-revise { display: flex; gap: 6px; align-items: center; padding-top: 6px; border-top: 1px dashed var(--border-1); }
.cn-revise input { flex: 1; min-width: 0; padding: 5px 8px; border-radius: 6px; border: 1px solid var(--border-1); background: var(--surface-1); color: var(--text-body); font-size: 12px; }
.cn-mindmap { display: grid; gap: 12px; padding: 10px; border-radius: 10px; background: var(--surface-1); border: 1px solid var(--border-1); }
.cn-mindmap__root { display: flex; flex-direction: column; gap: 3px; padding: 8px 12px; border-radius: 8px; background: var(--accent-sky-soft); border-left: 4px solid var(--accent-sky); }
.cn-mindmap__branches { list-style: none; margin: 0; padding: 0 0 0 14px; border-left: 2px solid var(--border-1); display: grid; gap: 10px; }
.cn-mindmap__branch { display: grid; gap: 6px; }
.cn-mindmap__node--chapter { display: flex; align-items: center; justify-content: space-between; gap: 8px; padding: 6px 10px; border-radius: 8px; background: var(--surface-2); font-size: 13px; }
.cn-mindmap__leaves { list-style: none; margin: 0; padding: 0 0 0 16px; border-left: 1px dashed var(--border-1); display: grid; gap: 5px; }
.cn-mindmap__leaf { display: flex; align-items: flex-start; justify-content: space-between; gap: 8px; font-size: 12px; padding: 5px 8px; border-radius: 6px; background: var(--surface-2); }
.cn-mindmap__leaf--warn { border-left: 3px solid var(--brand-500); }
</style>
