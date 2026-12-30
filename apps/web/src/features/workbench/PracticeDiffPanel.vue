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
  showRepracticeCheck: { type: Boolean, default: false },
  referenceCards: { type: Array, default: () => [] },
});

const loading = ref(false);
const errorText = ref('');
const result = ref(null);
const checking = ref(false);
const checkError = ref('');
const checkResult = ref(null);

const CONDITION_SIGNAL_RE = /(?:当|如果|若|在.{1,10}(?:场景|情况|条件|故障|超时|分区|高峰|写入|读取)|超过|小于|低于|大于|以内|阈值|触发|配合|否则|降级|回退|权衡|写放大|陈旧窗口|失效|心跳|全量同步|fencing|ttl|quorum|min-replicas|max-lag|回源|异步|同步|\d+\s*(?:ms|s|秒|毫秒|%|倍|qps))/i;
const IGNORANCE_RE = /没用过|不太清楚|不清楚|不了解|不知道|忘记了|记不清/;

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

function evaluateDemoRepracticeCheck(revised) {
  const localDiff = computeLocalPracticeDiff({
    mediaId: props.mediaId,
    questionId: props.questionId,
    originalAnswer: props.originalAnswer,
    revisedAnswer: revised,
    gaps: props.gaps,
  });
  const addedSentences = (localDiff.sentence_diffs || [])
    .filter(item => item.change_type === 'ADDED')
    .map(item => item.text);
  const candidateSentences = addedSentences.length ? addedSentences : [revised];
  const cardCorpus = (props.referenceCards || [])
    .map(card => [card.video_title, card.snippet, card.note, ...(card.matched_terms || [])].filter(Boolean).join(' '))
    .join(' ')
    .normalize('NFKC')
    .toLowerCase();

  const checks = candidateSentences.map(sentence => {
    const norm = String(sentence || '').normalize('NFKC').toLowerCase();
    const hasCondition = CONDITION_SIGNAL_RE.test(sentence) && !IGNORANCE_RE.test(sentence);
    const hasReasonableDepth = norm.replace(/\s+/g, '').length >= 16;
    const matchedTerms = (localDiff.gap_coverage || [])
      .flatMap(g => g.matched_keywords || [])
      .filter((kw, idx, arr) => norm.includes(kw) && arr.indexOf(kw) === idx);
    const cardMatch = cardCorpus && matchedTerms.some(kw => cardCorpus.includes(kw));
    const grounded = hasCondition && (matchedTerms.length > 0 || hasReasonableDepth);
    return {
      text: sentence,
      verdict: grounded ? 'CONDITION_GROUNDED' : 'KEYWORD_ONLY_UNSUPPORTED',
      matched_terms: matchedTerms,
      card_supported: Boolean(cardMatch),
    };
  });

  const groundedCount = checks.filter(c => c.verdict === 'CONDITION_GROUNDED').length;
  const remainingConditions = [];
  for (const item of localDiff.gap_coverage || []) {
    if (item.status !== 'ADDRESSED') {
      remainingConditions.push(`缺口「${item.gap}」仍缺少完整边界说明${item.missing_keywords?.length ? `（待补：${item.missing_keywords.slice(0, 3).join('、')}）` : ''}`);
    }
  }
  if (groundedCount === 0) {
    remainingConditions.unshift('新增表述仅出现概念关键词，尚未写明适用前提、触发阈值、一致性失效窗口或权衡边界。');
  }
  const overall = groundedCount > 0 && checks.every(c => c.verdict === 'CONDITION_GROUNDED')
    ? 'CONDITION_GROUNDED'
    : 'KEYWORD_ONLY_UNSUPPORTED';

  return {
    media_id: props.mediaId,
    question_id: props.questionId,
    verdict: overall,
    scoring_enabled: false,
    disclaimer: '确定性校验 · 不打综合分',
    sentence_checks: checks,
    remaining_conditions: remainingConditions,
  };
}

function normalizeCheckPayload(raw) {
  if (!raw || typeof raw !== 'object') return null;
  const rawVerdict = String(raw.verdict || raw.overall_verdict || raw.status || '').toUpperCase();
  const sentenceRaw = Array.isArray(raw.sentence_checks)
    ? raw.sentence_checks
    : Array.isArray(raw.added_sentence_checks)
      ? raw.added_sentence_checks
      : Array.isArray(raw.checks)
        ? raw.checks
        : [];
  const sentenceChecks = sentenceRaw.map(entry => {
    const v = String(entry.verdict || entry.status || '').toUpperCase();
    return {
      text: String(entry.sentence || entry.text || ''),
      verdict: v === 'CONDITION_GROUNDED'
        ? 'CONDITION_GROUNDED'
        : v === 'UNGROUNDED_NEW_CLAIM'
          ? 'UNGROUNDED_NEW_CLAIM'
          : 'KEYWORD_ONLY_UNSUPPORTED',
      matched_terms: Array.isArray(entry.matched_terms) ? entry.matched_terms : [],
      card_supported: Boolean(entry.card_supported || entry.grounded_by_card || (Array.isArray(entry.supported_by_card_ids) && entry.supported_by_card_ids.length)),
      note: String(entry.note || ''),
    };
  });
  const summary = raw.summary || {};
  const remaining = Array.isArray(raw.remaining_conditions)
    ? raw.remaining_conditions
    : Array.isArray(summary.remaining_conditions)
      ? summary.remaining_conditions
      : Array.isArray(raw.missing_conditions)
        ? raw.missing_conditions
        : [];
  const verdict = rawVerdict === 'CONDITION_GROUNDED' || rawVerdict === 'KEYWORD_ONLY_UNSUPPORTED'
    ? rawVerdict
    : sentenceChecks.length > 0 && sentenceChecks.every(item => item.verdict === 'CONDITION_GROUNDED') && remaining.length === 0
      ? 'CONDITION_GROUNDED'
      : 'KEYWORD_ONLY_UNSUPPORTED';
  return {
    verdict,
    scoring_enabled: false,
    disclaimer: raw.disclaimer || '确定性校验 · 不打综合分',
    sentence_checks: sentenceChecks,
    remaining_conditions: remaining,
  };
}

async function runRepracticeCheck() {
  const revised = String(props.revisedAnswer ?? '').trim();
  if (!revised || checking.value) return;
  checkError.value = '';
  if (props.demoMode || !props.isReal || !props.token || !props.mediaId) {
    checkResult.value = evaluateDemoRepracticeCheck(revised);
    return;
  }
  checking.value = true;
  try {
    const res = await apiJson(
      `/media/${encodeURIComponent(props.mediaId)}/review/questions/${encodeURIComponent(props.questionId)}/repractice-check`,
      {
        token: props.token,
        method: 'POST',
        body: {
          revised_answer: revised,
          original_answer: props.originalAnswer,
          gaps: props.gaps,
          card_ids: (props.referenceCards || []).map(c => c.card_id).filter(Boolean),
        },
      },
    );
    checkResult.value = normalizeCheckPayload(res);
  } catch (err) {
    checkError.value = String(err?.message || err);
  } finally {
    checking.value = false;
  }
}

watch(() => props.questionId, () => {
  result.value = null;
  errorText.value = '';
  checkResult.value = null;
  checkError.value = '';
});
</script>

<template>
  <section class="pf-diff-panel" :data-practice-diff="questionId" aria-label="原回答与新版练习稿对比">
    <div class="pf-diff-panel__head">
      <span class="pf-diff-disclaimer" data-practice-diff-disclaimer>
        <Icon name="shield" :size="13" />仅作覆盖与表述变化对照，不作主观打分
      </span>
      <div class="pf-inline-actions">
        <button
          type="button"
          class="btn btn-primary btn-sm"
          :disabled="loading || !String(revisedAnswer || '').trim()"
          :data-run-practice-diff="questionId"
          @click="runDiff"
        >
          <Icon name="columns" :size="14" />{{ loading ? '对照中…' : result ? '重新对照变化' : '对照原回答与缺口覆盖' }}
        </button>
        <button
          v-if="showRepracticeCheck"
          type="button"
          class="btn btn-sm"
          :disabled="checking || !String(revisedAnswer || '').trim()"
          :data-run-repractice-check="questionId"
          @click="runRepracticeCheck"
        >
          <Icon name="shield" :size="14" />{{ checking ? '核验中…' : '核验补课依据与前提' }}
        </button>
      </div>
    </div>

    <p v-if="errorText" class="message alert-error" role="alert">
      <Icon name="alert" :size="14" /><span>{{ errorText }}</span>
    </p>
    <p v-if="checkError" class="message alert-error" role="alert">
      <Icon name="alert" :size="14" /><span>{{ checkError }}</span>
    </p>

    <section
      v-if="showRepracticeCheck && checkResult"
      class="pf-repractice-check"
      :data-repractice-check-result="questionId"
      :data-check-verdict="checkResult.verdict"
      aria-label="补课依据与前提核验结果"
    >
      <header class="pf-repractice-check__head">
        <span
          class="pf-badge"
          :class="checkResult.verdict === 'CONDITION_GROUNDED' ? 'pf-badge--ok' : 'pf-badge--warn'"
          data-repractice-verdict-badge
        >
          {{ checkResult.verdict === 'CONDITION_GROUNDED' ? '条件与依据已补齐 · CONDITION_GROUNDED' : '仅命中关键词 · 缺前提支撑 · KEYWORD_ONLY_UNSUPPORTED' }}
        </span>
        <small class="muted" data-repractice-check-disclaimer>确定性校验 · 不打综合分</small>
      </header>
      <ul v-if="checkResult.sentence_checks?.length" class="pf-plain-list pf-repractice-check__sentences">
        <li v-for="(row, idx) in checkResult.sentence_checks" :key="idx">
          <span class="pf-badge" :class="row.verdict === 'CONDITION_GROUNDED' ? 'pf-badge--ok' : 'pf-badge--warn'">
            {{ row.verdict === 'CONDITION_GROUNDED' ? '前提完整' : '缺前提' }}
          </span>
          <span>{{ row.text }}</span>
        </li>
      </ul>
      <div v-if="checkResult.remaining_conditions?.length" class="pf-repractice-check__remaining" data-remaining-conditions>
        <strong>仍缺前提条件：</strong>
        <ul class="pf-plain-list">
          <li v-for="(cond, cIdx) in checkResult.remaining_conditions" :key="cIdx">{{ cond }}</li>
        </ul>
      </div>
    </section>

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
