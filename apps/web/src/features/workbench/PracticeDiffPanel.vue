<script setup>
import {computed, ref, watch} from 'vue';
import Icon from '../../Icon.vue';
import {apiJson} from '../shared/apiClient.js';
import {computeLocalPracticeDiff} from '../../lib/practice-diff.js';

const props = defineProps({
  mediaId: { type: String, default: '' },
  questionId: { type: String, required: true },
  originalAnswer: { type: String, default: '' },
  revisedAnswer: { type: String, default: '' },
  gaps: { type: Array, default: () => [] },
  token: { type: String, default: '' },
  demoMode: { type: Boolean, default: false },
  isReal: { type: Boolean, default: false },
});

const loading = ref(false);
const errorText = ref('');
const result = ref(null);

const originalColumn = computed(() =>
  (result.value?.sentence_diffs || []).filter(item => item.change_type !== 'ADDED'),
);
const revisedColumn = computed(() =>
  (result.value?.sentence_diffs || []).filter(item => item.change_type !== 'REMOVED'),
);

const lengthText = computed(() => {
  const lc = result.value?.length_comparison;
  if (!lc) return '';
  return `原 ${lc.original_char_count} 字 ≈ ${lc.original_estimated_speak_seconds}s → 新版 ${lc.revised_char_count} 字 ≈ ${lc.revised_estimated_speak_seconds}s`;
});

const deltaText = computed(() => {
  const lc = result.value?.length_comparison;
  if (!lc) return '';
  const charSign = lc.char_delta >= 0 ? '+' : '';
  const secSign = lc.speak_seconds_delta >= 0 ? '+' : '';
  return `${charSign}${lc.char_delta} 字 · ${secSign}${lc.speak_seconds_delta}s`;
});

function gapStatusLabel(status) {
  if (status === 'ADDRESSED') return '新版已正面覆盖';
  if (status === 'PARTIALLY_ADDRESSED') return '部分涉及，仍可补齐';
  return '仍待补充';
}

async function runDiff() {
  const revised = String(props.revisedAnswer ?? '').trim();
  if (!revised || loading.value) return;
  errorText.value = '';

  if (props.demoMode || !props.isReal || !props.token || !props.mediaId) {
    result.value = computeLocalPracticeDiff({
      mediaId: props.mediaId,
      questionId: props.questionId,
      originalAnswer: props.originalAnswer,
      revisedAnswer: revised,
      gaps: props.gaps,
    });
    return;
  }

  loading.value = true;
  try {
    result.value = await apiJson(`/media/${encodeURIComponent(props.mediaId)}/review/practice-diff`, {
      token: props.token,
      method: 'POST',
      body: {
        question_id: props.questionId,
        original_answer: props.originalAnswer,
        revised_answer: revised,
        gaps: props.gaps,
      },
    });
  } catch (err) {
    errorText.value = String(err?.message || err);
  } finally {
    loading.value = false;
  }
}

watch(() => props.questionId, () => {
  result.value = null;
  errorText.value = '';
});
</script>

<template>
  <section class="pf-diff-panel" :data-practice-diff="questionId" aria-label="原回答与新版练习稿对比">
    <div class="pf-diff-panel__head">
      <span class="pf-diff-disclaimer" data-practice-diff-disclaimer>
        <Icon name="shield" :size="13" />仅作覆盖与表述变化对照，不作主观打分
      </span>
      <button
        type="button"
        class="btn btn-primary btn-sm"
        :disabled="loading || !String(revisedAnswer || '').trim()"
        :data-run-practice-diff="questionId"
        @click="runDiff"
      >
        <Icon name="columns" :size="14" />{{ loading ? '对照中…' : result ? '重新对照变化' : '对照原回答与缺口覆盖' }}
      </button>
    </div>

    <p v-if="errorText" class="message alert-error" role="alert">
      <Icon name="alert" :size="14" /><span>{{ errorText }}</span>
    </p>

    <div v-if="result" class="pf-diff-body" data-practice-diff-result>
      <!-- 字数与预计口述耗时变化 -->
      <div class="pf-diff-length pf-tabular" data-practice-diff-length>
        <div class="pf-diff-length__main">
          <Icon name="clock" :size="14" />
          <strong>{{ lengthText }}</strong>
        </div>
        <div class="pf-diff-length__meta">
          <span class="pf-badge pf-badge--neutral">{{ deltaText }}</span>
          <small class="muted">按 {{ result.length_comparison?.chars_per_minute_basis || 240 }} 字/分钟估算</small>
        </div>
      </div>

      <!-- 原回答 vs 新版回答双栏 Diff -->
      <div class="pf-diff-columns" data-practice-diff-columns>
        <div class="pf-diff-col">
          <header class="pf-diff-col__head">
            <span>原录音回答</span>
            <small class="pf-tabular">删改 {{ result.summary?.removed_sentence_count || 0 }} 句</small>
          </header>
          <ul v-if="originalColumn.length" class="pf-diff-lines">
            <li
              v-for="(line, idx) in originalColumn"
              :key="`orig-${idx}`"
              class="pf-diff-line"
              :class="line.change_type === 'REMOVED' ? 'is-removed' : 'is-unchanged'"
              :data-diff-change="line.change_type"
            >
              <span class="pf-diff-marker" aria-hidden="true">{{ line.change_type === 'REMOVED' ? '−' : '·' }}</span>
              <del v-if="line.change_type === 'REMOVED'">{{ line.text }}</del>
              <span v-else>{{ line.text }}</span>
            </li>
          </ul>
          <p v-else class="muted">原录音该题无有效回答句段</p>
        </div>

        <div class="pf-diff-col">
          <header class="pf-diff-col__head">
            <span>新版练习稿</span>
            <small class="pf-tabular">新增 {{ result.summary?.added_sentence_count || 0 }} 句</small>
          </header>
          <ul v-if="revisedColumn.length" class="pf-diff-lines">
            <li
              v-for="(line, idx) in revisedColumn"
              :key="`rev-${idx}`"
              class="pf-diff-line"
              :class="line.change_type === 'ADDED' ? 'is-added' : 'is-unchanged'"
              :data-diff-change="line.change_type"
            >
              <span class="pf-diff-marker" aria-hidden="true">{{ line.change_type === 'ADDED' ? '+' : '·' }}</span>
              <span>{{ line.text }}</span>
            </li>
          </ul>
          <p v-else class="muted">尚未输入新版练习稿</p>
        </div>
      </div>

      <!-- 本题缺口覆盖清单 -->
      <div v-if="result.gap_coverage?.length" class="pf-diff-gaps" data-practice-diff-gaps>
        <header class="pf-diff-gaps__head">
          <strong>本题缺口覆盖清单</strong>
          <span class="pf-tabular muted">
            已正面覆盖 {{ result.summary?.addressed_gap_count || 0 }} / {{ result.gap_coverage.length }} 项
          </span>
        </header>
        <ul class="pf-diff-gap-list">
          <li
            v-for="(item, idx) in result.gap_coverage"
            :key="idx"
            class="pf-diff-gap-item"
            :class="`is-${String(item.status || '').toLowerCase()}`"
            :data-gap-status="item.status"
          >
            <div class="pf-diff-gap-item__top">
              <span
                class="pf-badge"
                :class="item.status === 'ADDRESSED' ? 'pf-badge--ok' : 'pf-badge--warn'"
              >
                <Icon :name="item.status === 'ADDRESSED' ? 'check' : 'alert'" :size="11" />
                {{ gapStatusLabel(item.status) }}
              </span>
              <span v-if="!item.addressed_in_original && item.addressed_in_revised" class="pf-badge pf-badge--brand">
                本次新增补齐
              </span>
            </div>
            <p class="pf-diff-gap-item__text">{{ item.gap }}</p>
            <div v-if="item.matched_keywords?.length || item.missing_keywords?.length" class="pf-diff-keywords">
              <span v-for="kw in (item.matched_keywords || []).slice(0, 6)" :key="`m-${kw}`" class="pf-kw-chip is-hit">
                ✓ {{ kw }}
              </span>
              <span v-for="kw in (item.missing_keywords || []).slice(0, 4)" :key="`x-${kw}`" class="pf-kw-chip is-miss">
                待补 {{ kw }}
              </span>
            </div>
          </li>
        </ul>
      </div>
    </div>
  </section>
</template>
