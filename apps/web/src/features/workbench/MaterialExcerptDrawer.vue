<script setup>
import {computed, ref, watch} from 'vue';
import Icon from '../../Icon.vue';
import {apiJson} from '../shared/apiClient.js';
import {selectLocalMaterialExcerpts} from '../../lib/practice-diff.js';

const BUDGET_PRESETS = [
  { label: '1 KB', bytes: 1024 },
  { label: '2 KB', bytes: 2048 },
  { label: '4 KB', bytes: 4096 },
  { label: '8 KB', bytes: 8192 },
];

const props = defineProps({
  mediaId: { type: String, default: '' },
  questions: { type: Array, default: () => [] },
  demoMaterials: { type: Array, default: () => [] },
  token: { type: String, default: '' },
  demoMode: { type: Boolean, default: false },
  isReal: { type: Boolean, default: false },
});

const expanded = ref(false);
const selectedQuestionText = ref('');
const maxUtf8Bytes = ref(2048);
const loading = ref(false);
const errorText = ref('');
const result = ref(null);

const questionOptions = computed(() =>
  (props.questions || []).map((q, idx) => ({
    id: q.id || `q-${idx + 1}`,
    label: `Q${q.number || idx + 1} · ${q.title}`,
    query: `${q.title} ${(q.gaps || []).join(' ')}`.trim(),
  })),
);

const utilizationPct = computed(() => {
  const ratio = Number(result.value?.utf8_budget_utilization) || 0;
  return Math.min(100, Math.max(0, Math.round(ratio * 100)));
});

watch(questionOptions, opts => {
  if (!selectedQuestionText.value && opts.length) {
    selectedQuestionText.value = opts[0].query;
  }
}, { immediate: true });

watch(() => props.mediaId, () => {
  result.value = null;
  errorText.value = '';
});

async function loadExcerpts() {
  const query = selectedQuestionText.value.trim() || questionOptions.value[0]?.query || '';
  if (!query || loading.value) return;
  errorText.value = '';

  if (props.demoMode || !props.isReal || !props.token || !props.mediaId) {
    result.value = selectLocalMaterialExcerpts({
      mediaId: props.mediaId,
      materials: props.demoMaterials,
      questionText: query,
      maxUtf8Bytes: maxUtf8Bytes.value,
    });
    return;
  }

  loading.value = true;
  try {
    result.value = await apiJson(`/media/${encodeURIComponent(props.mediaId)}/review/material-excerpts`, {
      token: props.token,
      method: 'POST',
      body: {
        question_text: query,
        max_utf8_bytes: maxUtf8Bytes.value,
      },
    });
  } catch (err) {
    errorText.value = String(err?.message || err);
  } finally {
    loading.value = false;
  }
}

function toggleDrawer() {
  expanded.value = !expanded.value;
  if (expanded.value && !result.value && (selectedQuestionText.value || questionOptions.value.length)) {
    void loadExcerpts();
  }
}
</script>

<template>
  <section class="pf-excerpt-card" data-material-excerpt-drawer aria-label="超长材料按题摘录预览">
    <button
      type="button"
      class="pf-excerpt-card__toggle"
      :aria-expanded="expanded ? 'true' : 'false'"
      data-toggle-material-excerpts
      @click="toggleDrawer"
    >
      <span class="pf-excerpt-card__title">
        <Icon name="book" :size="15" />
        <strong>超长材料按题摘录预览</strong>
        <span class="pf-badge pf-badge--neutral">UTF-8 字节预算透明截断</span>
      </span>
      <Icon :name="expanded ? 'chevron-up' : 'chevron-down'" :size="16" />
    </button>

    <div v-if="expanded" class="pf-excerpt-card__body" data-material-excerpt-body>
      <p class="muted">
        长背景文档（简历 / 项目设计文档）将按当前提问相关性与 UTF-8 字节预算精准摘录，并如实披露未纳入字节数，不静默丢弃。
      </p>

      <div class="pf-excerpt-controls">
        <label class="field">
          按题检索焦点
          <select
            v-if="questionOptions.length"
            v-model="selectedQuestionText"
            aria-label="选择要检索背景材料的题目"
            data-excerpt-question-select
          >
            <option v-for="opt in questionOptions" :key="opt.id" :value="opt.query">{{ opt.label }}</option>
          </select>
          <input
            v-else
            v-model="selectedQuestionText"
            type="text"
            placeholder="输入问题关键词检索背景材料…"
            data-excerpt-question-input
          />
        </label>

        <div class="pf-excerpt-budget-row">
          <span class="muted">UTF-8 预算上限</span>
          <div class="pf-excerpt-presets">
            <button
              v-for="preset in BUDGET_PRESETS"
              :key="preset.bytes"
              type="button"
              class="pf-chip-btn pf-chip-btn--compact pf-tabular"
              :class="{ 'is-active': maxUtf8Bytes === preset.bytes }"
              :data-excerpt-budget="preset.bytes"
              @click="maxUtf8Bytes = preset.bytes; loadExcerpts()"
            >
              {{ preset.label }}
            </button>
          </div>
          <button
            type="button"
            class="btn btn-primary btn-sm"
            :disabled="loading || !selectedQuestionText.trim()"
            data-run-material-excerpts
            @click="loadExcerpts"
          >
            <Icon name="search" :size="13" />{{ loading ? '摘录中…' : '刷新按题摘录' }}
          </button>
        </div>
      </div>

      <p v-if="errorText" class="message alert-error" role="alert">
        <Icon name="alert" :size="14" /><span>{{ errorText }}</span>
      </p>

      <div v-if="result" class="pf-excerpt-result" data-material-excerpt-result>
        <div class="pf-excerpt-meter">
          <div class="pf-excerpt-meter__head pf-tabular">
            <span>已选摘录 <strong>{{ result.total_selected_utf8_bytes }} B</strong> / 预算 {{ result.max_utf8_bytes }} B</span>
            <span>占比 {{ utilizationPct }}%</span>
          </div>
          <div class="pf-bar-track" aria-hidden="true">
            <span class="pf-bar-fill pf-bar-fill--ok" :style="{ width: `${utilizationPct}%` }"></span>
          </div>
        </div>

        <p
          v-if="result.truncated"
          class="pf-excerpt-truncation pf-tabular"
          role="note"
          data-truncated-material-bytes
        >
          <Icon name="alert" :size="14" />
          <span>
            超长材料已按 UTF-8 预算安全截断：未纳入 <strong>{{ result.truncated_material_bytes }}</strong> 字节
            （原始总计 {{ result.total_material_utf8_bytes }} 字节，可调大预算或切换题目焦点查看其余段落）。
          </span>
        </p>

        <p v-if="!result.materials?.length" class="muted">当前场次未绑定背景材料。</p>

        <div v-else class="pf-excerpt-materials">
          <article v-for="mat in result.materials" :key="mat.material_id" class="pf-excerpt-mat">
            <header class="pf-excerpt-mat__head">
              <strong>{{ mat.name }}</strong>
              <span class="pf-badge pf-badge--neutral pf-tabular">v{{ mat.material_version }}</span>
              <span class="muted pf-tabular">命中 {{ mat.excerpts?.length || 0 }} / {{ mat.total_paragraphs }} 段</span>
            </header>
            <ul v-if="mat.excerpts?.length" class="pf-excerpt-list">
              <li v-for="(ex, idx) in mat.excerpts" :key="idx" class="pf-excerpt-item" data-excerpt-item>
                <div class="pf-excerpt-item__meta pf-tabular">
                  <span v-if="ex.section_heading" class="pf-badge pf-badge--brand">{{ ex.section_heading }}</span>
                  <span class="muted">字符 [{{ ex.char_start }}..{{ ex.char_end }}] · {{ ex.utf8_bytes }} B</span>
                  <span v-for="term in (ex.matched_terms || []).slice(0, 4)" :key="term" class="pf-kw-chip is-hit">{{ term }}</span>
                </div>
                <p class="pf-excerpt-item__text">{{ ex.excerpt_text }}</p>
              </li>
            </ul>
            <p v-else class="muted">该材料在当前预算下未命中相关片段。</p>
          </article>
        </div>
      </div>
    </div>
  </section>
</template>
