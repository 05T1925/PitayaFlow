<script setup>
import {computed, ref, watch, onBeforeUnmount} from 'vue';
import {reportRows, reportMarkdown, reportStatus, runRows} from './mode-report.js';
import {NARRATION_ORIGINS, VISUAL_QUOTABLE_ORIGINS, isQuotableSegment, originLabel} from '../../lib/narration.js';
import Icon from '../../Icon.vue';
import {formatStamp} from '../../lib/format.js';
import {apiJson} from '../shared/apiClient.js';
import {buildDemoAgentRun, normalizeAgentRun} from './agent-loop.js';

const props = defineProps({
  token: { type: String, default: '' },
  demoMode: { type: Boolean, default: false },
  videoId: { type: String, default: '' },
  segments: { type: Array, default: () => [] },
  initialReport: { type: Object, default: null },
});

const emit = defineEmits(['seek']);

const STATUS_LABELS = {
  SUPPORTED: '核验通过',
  CONTRADICTED: '存在事实冲突',
  INSUFFICIENT: '证据尚不足',
};

const REASON_LABELS = {
  VERIFIED: '完整句规则通过',
  DEMO_UNVERIFIED: '模拟检查无法判断，请回到原文核对',
  NEGATED_BOUNDARY: '否定截断冲突',
  NEGATED_TRUNCATION: '否定截断冲突',
  NUMERIC_MISMATCH: '数字或单位冲突',
  ANTONYM_CONFLICT: '技术反义词冲突',
  CONDITIONAL_TO_FACT: '条件假设漂移为事实',
  POLARITY_REVERSAL: '极性反转冲突',
  FORBIDDEN_SOURCE_TYPE: '此来源不在核验范围内',
  PARTIAL_BOUNDARY: '残句引用边界不足',
  QUOTE_NOT_FOUND: '引用原文未命中',
  SEGMENT_NOT_FOUND: '关联片段不存在',
  EMPTY_ASSERTION: '主张内容为空',
  MODEL_CONTRADICTED: '深度复核存在矛盾',
  MODEL_INSUFFICIENT: '现有证据尚不足',
  MODEL_SUPPORTED: '语义与引文核验通过',
  MODEL_CITATION_INVALID: '模型引用无效',
};

const FALLBACK_LABELS = {
  HYBRID_DISABLED: '服务端未开启混合核验',
  NO_ELIGIBLE_CLAIMS: '没有通过完整句规则的论断',
  CLAIM_BATCH_TOO_LARGE: '待复核论断超过 20 条',
  DUPLICATE_CLAIM_ID: '论断编号重复',
  INVALID_EVIDENCE_SEGMENT: '证据段来源或编号异常',
  MODEL_INPUT_TOO_LARGE: '所选片段过长',
  MODEL_UNCONFIGURED: '辅助模型配置不完整',
  MODEL_ENDPOINT_BLOCKED: '模型地址未通过安全检查',
  MODEL_TIMEOUT: '语义核验超时',
  MODEL_INTERRUPTED: '语义核验中断',
  MODEL_NETWORK_ERROR: '辅助模型连接失败',
  MODEL_INVALID_JSON: '模型响应格式异常',
  MODEL_INVALID_VERDICT: '模型返回了无效判定',
  MODEL_MISSING_CLAIM: '模型遗漏论断',
};

const BOUNDARY_LABELS = {
  COMPLETE_SENTENCE: '完整句边界',
  NEGATED_TRUNCATION: '否定截断',
  PARTIAL_SENTENCE: '残句边界',
  PARTIAL_FRAGMENT: '残句边界',
  UNMATCHED: '未匹配原文',
};

const SOURCE_TYPE_LABELS = {
  ASR: '语音转写',
  MANUAL: '作者手写',
  SYNTHETIC_SCRIPT: '合成片段',
  INTERACTION: '观众互动',
  OCR: '画面文字',
  'ASR+OCR': '音画互证',
  MATERIAL: '背景材料',
  DANMU: '观众弹幕',
  COMMENT: '观众评论',
};

const COURSE_SOURCES = new Map([['NARRATION', 'ASR'], ['VISUAL', 'OCR']]);
const VERIFIER_MODES = {
  DETERMINISTIC_ONLY: '仅确定性规则 (L1)',
  HYBRID: '两级混合核验 (L1+L2)',
};

const MODE_META = {
  GENERAL: { label: '通用概览', code: 'GENERAL' },
  STUDY: { label: '深度学习', code: 'STUDY' },
  AUDIT: { label: '事实核查', code: 'AUDIT' },
  CREATOR: { label: '创作者诊断', code: 'CREATOR' },
};

function clonePlain(value) {
  return value ? JSON.parse(JSON.stringify(value)) : null;
}

const report = ref(clonePlain(props.initialReport));
const claimSegmentId = ref(props.segments[0]?.segment_id || '');
const claimQuote = ref('');
const claimAssertion = ref('');
const verifyBusy = ref(false);
const verifierMode = ref('DETERMINISTIC_ONLY');
const semantic = computed(() => !props.demoMode && report.value?.verifier_mode === 'HYBRID_SEMANTIC_VERIFIED');
const fallbackLabel = computed(() => {
  if (props.demoMode || report.value?.verifier_mode !== 'HYBRID_FALLBACK_DETERMINISTIC') return '';
  const reason = report.value.fallback_reason;
  if (reason?.startsWith('MODEL_HTTP_')) return '辅助模型请求失败（HTTP ' + reason.slice(11) + '）';
  return FALLBACK_LABELS[reason] || reason || '语义核验不可用';
});
const verifyError = ref('');

const defaultRoutePrompt = '请核查陈述中是否存在数字冲突或截断否定，给出完整句证据核验结果';
const routePrompt = ref(defaultRoutePrompt);
const routeExplicitMode = ref('');
const routeResult = ref(null);
const routeBusy = ref(false);
const routeError = ref('');
const insightView = ref('verify');
const insightMode = ref('GENERAL');
const insightReport = ref(null);
const insightBusy = ref(false);
const insightError = ref('');
const quizOpen = ref({});
const insightCopyNotice = ref('');
const defaultAgentGoal = '请根据原文总结这段内容的要点，并指出需要回听核对的地方';
const agentGoal = ref(defaultAgentGoal);
const agentMode = ref('AUTO');
const agentRun = ref(null);
const agentBusy = ref(false);
const agentError = ref('');
const analysisRuns = ref([]);
const historyError = ref('');
const historyLoading = ref(false);
const historyPage = ref(0);
const reportHistory = ref([]);
const reportHistoryError = ref('');
const revisionGoal = ref('');
const quotableSegments = computed(() => (props.segments || []).filter(isQuotableSegment));
const interactionSegments = computed(() => (props.segments || []).filter(item => String(item?.source_type || '').trim().toUpperCase() === 'INTERACTION'));
const canGenerate = computed(() => quotableSegments.value.length > 0);
const rows = computed(() => reportRows(insightReport.value));
const rounds = computed(() => runRows(agentRun.value));
const canRevise = computed(() => !props.demoMode && props.token && insightReport.value?.requester_id
  && insightReport.value?.visibility === 'PRIVATE' && insightReport.value?.status !== 'STALE'
  && !reportHistory.value.some(row => row.parent_report_id === insightReport.value?.report_id));
let generation = 0;
let reportRequest = 0;
let historyRequest = 0;
let copyTimer;
const reportPath = () => '/videos/' + encodeURIComponent(props.videoId) + '/mode-reports';


watch(() => props.initialReport, next => {
  report.value = clonePlain(next);
});
watch(quotableSegments, list => {
  if (!list?.length) claimSegmentId.value = '';
  else if (!list.some(s => s.segment_id === claimSegmentId.value)) {
    claimSegmentId.value = list[0].segment_id;
  }
}, { immediate: true });

const metrics = computed(() => {
  const r = report.value || {};
  return [
    {
      key: 'citationMatchRate',
      label: '引用命中率',
      hint: '完整句边界匹配',
      value: Number(r.citation_match_rate ?? r.citationMatchRate ?? 0),
    },
    {
      key: 'claimBindingRate',
      label: '论断绑定率',
      hint: '锚定可回听片段',
      value: Number(r.claim_binding_rate ?? r.claimBindingRate ?? 0),
    },
    {
      key: 'claimEvidenceSupportRate',
      label: semantic.value ? '核验通过率' : '规则通过率',
      hint: '仅限本次所选论断',
      value: Number(r.claim_evidence_support_rate ?? r.claimEvidenceSupportRate ?? 0),
    },
  ];
});

const verdicts = computed(() => Array.isArray(report.value?.verdicts) ? report.value.verdicts : []);

function pct(val) {
  return `${Math.round(Math.max(0, Math.min(1, Number(val) || 0)) * 100)}%`;
}

function formatSourceTypes(list) {
  return (list || []).map(item => SOURCE_TYPE_LABELS[item] || item).join(' / ');
}

function isConflictReason(verdict) {
  return verdict.status === 'CONTRADICTED' || [
    'NEGATED_BOUNDARY',
    'NEGATED_TRUNCATION',
    'NUMERIC_MISMATCH',
    'ANTONYM_CONFLICT',
    'CONDITIONAL_TO_FACT',
    'POLARITY_REVERSAL',
    'FORBIDDEN_SOURCE_TYPE',
  ].includes(verdict.reason_code);
}

function fillFromSelectedSegment() {
  const seg = quotableSegments.value.find(item => item.segment_id === claimSegmentId.value);
  if (!seg) return;
  claimQuote.value = seg.text;
  if (!claimAssertion.value) claimAssertion.value = seg.text;
}

function isAllowedVerifySource(sourceType) {
  const normalized = String(sourceType || '').trim().toUpperCase();
  return normalized === 'MATERIAL' || NARRATION_ORIGINS.has(normalized) || VISUAL_QUOTABLE_ORIGINS.has(normalized);
}

function localVerifyFallback(segments, claims) {
  const byId = new Map((segments || []).map(item => [item.segment_id, item]));
  const nextVerdicts = claims.map((claim, idx) => {
    const seg = byId.get(claim.segment_id);
    if (!seg) {
      return { claim_id: claim.claim_id || `claim-${idx + 1}`, status: 'INSUFFICIENT', reason_code: 'SEGMENT_NOT_FOUND', boundary: 'UNMATCHED', timestamp_ms: -1, source_type: 'UNKNOWN', quote: claim.quote, assertion: claim.assertion };
    }
    const text = String(seg.text || '');
    if (!isAllowedVerifySource(seg.source_type)) {
      return { ...claim, status: 'CONTRADICTED', reason_code: 'FORBIDDEN_SOURCE_TYPE', boundary: 'UNMATCHED', timestamp_ms: seg.start_ms, source_type: seg.source_type };
    }
    const quote = String(claim.quote || '').trim();
    const pos = quote ? text.indexOf(quote) : -1;
    if (pos < 0) {
      return { claim_id: claim.claim_id || `claim-${idx + 1}`, status: 'INSUFFICIENT', reason_code: 'QUOTE_NOT_FOUND', boundary: 'UNMATCHED', timestamp_ms: seg.start_ms || 0, source_type: seg.source_type || 'ASR', quote, assertion: claim.assertion };
    }
    const prefix = text.slice(0, pos);
    if (/(没有|未|不是|不会|不依赖|从未|never|not)/i.test(prefix)) {
      return { claim_id: claim.claim_id || `claim-${idx + 1}`, status: 'CONTRADICTED', reason_code: 'NEGATED_BOUNDARY', boundary: 'NEGATED_TRUNCATION', timestamp_ms: seg.start_ms || 0, source_type: seg.source_type || 'ASR', quote, assertion: claim.assertion };
    }
    const srcNums = (text.match(/\d+/g) || []).join(',');
    const claimNums = (String(claim.assertion || '').match(/\d+/g) || []).join(',');
    if (srcNums && claimNums && srcNums !== claimNums) {
      return { claim_id: claim.claim_id || `claim-${idx + 1}`, status: 'CONTRADICTED', reason_code: 'NUMERIC_MISMATCH', boundary: 'COMPLETE_SENTENCE', timestamp_ms: seg.start_ms || 0, source_type: seg.source_type || 'ASR', quote, assertion: claim.assertion };
    }
    if (quote !== text.trim() || String(claim.assertion).trim() !== quote) {
      return { ...claim, status: 'INSUFFICIENT', reason_code: 'DEMO_UNVERIFIED', boundary: 'UNMATCHED', timestamp_ms: seg.start_ms || 0, source_type: seg.source_type };
    }
    return { claim_id: claim.claim_id || `claim-${idx + 1}`, status: 'SUPPORTED', reason_code: 'VERIFIED', boundary: 'COMPLETE_SENTENCE', timestamp_ms: seg.start_ms || 0, source_type: seg.source_type || 'ASR', quote, assertion: claim.assertion };
  });
  nextVerdicts.forEach((verdict, i) => { verdict.segment_id = claims[i].segment_id; });
  const total = Math.max(1, nextVerdicts.length);
  const supported = nextVerdicts.filter(v => v.status === 'SUPPORTED').length;
  const contradicted = nextVerdicts.filter(v => v.status === 'CONTRADICTED').length;
  const insufficient = nextVerdicts.filter(v => v.status === 'INSUFFICIENT').length;
  const matched = nextVerdicts.filter(v => v.boundary === 'COMPLETE_SENTENCE').length;
  const bound = nextVerdicts.filter(v => v.reason_code !== 'SEGMENT_NOT_FOUND').length;
  return {
    citation_match_rate: Number((matched / total).toFixed(4)),
    claim_binding_rate: Number((bound / total).toFixed(4)),
    claim_evidence_support_rate: Number((supported / total).toFixed(4)),
    supported_count: supported,
    contradicted_count: contradicted,
    insufficient_count: insufficient,
    verdicts: nextVerdicts,
  };
}

async function runVerify() {
  const scope = generation;
  verifyError.value = '';
  if (!claimAssertion.value.trim()) {
    verifyError.value = '请填写待核验的论断主张。';
    return;
  }
  const existingClaims = verdicts.value.map(v => ({
    claim_id: v.claim_id,
    segment_id: v.segment_id || quotableSegments.value[0]?.segment_id || '',
    quote: v.quote || '',
    assertion: v.assertion || '',
  })).filter(c => c.assertion);
  const newClaim = {
    claim_id: `claim-${existingClaims.length + 1}`,
    segment_id: claimSegmentId.value,
    quote: claimQuote.value.trim(),
    assertion: claimAssertion.value.trim(),
  };
  const payload = {
    mode: verifierMode.value,
    segments: props.segments.filter(s => s.segment_id === newClaim.segment_id ||
      existingClaims.some(item => item.segment_id === s.segment_id)).map(s => ({
      segment_id: s.segment_id,
      source_type: isQuotableSegment(s)
        ? (s.origin || COURSE_SOURCES.get(s.source_type) || s.source_type || 'UNKNOWN')
        : (s.source_type || 'UNKNOWN'),
      text: s.text,
      start_ms: Number(s.start_ms) || 0,
      end_ms: Number(s.end_ms) || 0,
    })),
    claims: [...existingClaims, newClaim],
  };

  verifyBusy.value = true;
  try {
    if (props.demoMode) {
      report.value = localVerifyFallback(payload.segments, payload.claims);
    } else {
      const result = await apiJson('/evidence/verify', {
        token: props.token,
        method: 'POST',
        body: payload,
      });
      if (generation !== scope) return;
      const enriched = (result.verdicts || []).map((v, i) => ({
        ...v,
        segment_id: payload.claims[i]?.segment_id || '',
        quote: payload.claims[i]?.quote || '',
        assertion: payload.claims[i]?.assertion || '',
      }));
      report.value = { ...result, verdicts: enriched };
    }
    claimQuote.value = '';
    claimAssertion.value = '';
  } catch (err) {
    if (generation === scope) verifyError.value = String(err?.message || err);
  } finally {
    if (generation === scope) verifyBusy.value = false;
  }
}

function localRouteFallback(prompt, mode) {
  const chosen = mode || (/核查|核验|矛盾|冲突|verify|audit/i.test(prompt)
    ? 'AUDIT'
    : /完播|弹幕|节奏|创作者|creator/i.test(prompt)
      ? 'CREATOR'
      : /复习|考点|闪卡|study/i.test(prompt) ? 'STUDY' : 'GENERAL');
  return {
    mode: chosen,
    matched_by: mode ? 'EXPLICIT' : 'KEYWORD_INTENT',
    matched_keywords: mode ? [mode] : ['核查', '证据'],
    confidence: mode ? 1.0 : 0.86,
    allowed_fact_sources: ['ASR', 'OCR', 'ASR+OCR', 'MATERIAL'],
    advisory_sources: chosen === 'CREATOR' ? ['DANMU', 'COMMENT'] : [],
    outline: [
      { id: 'claims', title: '待核验论断清单', focus: '逐条拆解可证伪的事实主张' },
      { id: 'grounding', title: '原文与画面证据对照', focus: '完整句边界比对语音转写、画面文字与背景材料' },
      { id: 'conflicts', title: '冲突与疑点标注', focus: '标记否定截断、数值冲突、反义与假设漂移' },
    ],
  };
}

function localModeReport(mode) {
  const source = quotableSegments.value.slice(0, 6);
  const base = source.map((segment, index) => ({
    id: segment.segment_id || 'claim-' + (index + 1),
    title: '时间点 ' + formatStamp(segment.start_ms || 0) + ' 的核心内容',
    text: segment.text || '暂无原文',
    timestamp_ms: Number(segment.start_ms) || 0,
  }));
  if (mode === 'STUDY') {
    return { mode, title: '学习路径报告', summary: '把原文拆成可回听、可自测的学习单元。', sections: base.map((item, index) => ({ ...item, question: '你能用自己的话解释第 ' + (index + 1) + ' 个要点吗？', answer: item.text })) };
  }
  if (mode === 'AUDIT') {
    return { mode, title: '事实核查报告', summary: '逐条列出需要回到原文核对的事实与边界。', conflicts: verdicts.value.filter(isConflictReason).map(item => ({ ...item, timestamp_ms: item.timestamp_ms })) };
  }
  if (mode === 'CREATOR') {
    return { mode, title: '创作者诊断报告', summary: '根据讲解结构整理可供创作者复用的高能表达。', highlights: base.slice(0, 3).map(item => ({ ...item, hook: item.title + '：' + item.text.slice(0, 36), title_option: '把' + item.title + '讲清楚' })) };
  }
  return { mode: 'GENERAL', title: '通用概览报告', summary: '按时间顺序概览本次音画内容和可操作的回看入口。', sections: base };
}

function showReport(result) {
  if (!result || !MODE_META[result.mode] || (!result.sections && !result.highlights && !result.conflicts)) {
    throw new Error('报告结构不完整，请稍后重新打开。');
  }
  insightMode.value = result.mode;
  insightReport.value = result;
  insightView.value = 'report';
  quizOpen.value = {};
  insightCopyNotice.value = revisionGoal.value = '';
}

async function loadModeReport(mode = insightMode.value, action = 'generate', id = null) {
  if (action === 'generate' && !canGenerate.value) return;
  const request = ++reportRequest;
  insightMode.value = mode;
  insightBusy.value = true;
  insightError.value = '';
  if (action !== 'revise') insightReport.value = null;
  try {
    if (props.demoMode) {
      showReport(localModeReport(mode));
      return;
    }
    if (!props.token || !props.videoId) throw new Error('请登录并打开已发布作品。');
    const path = reportPath() + (id ? '/' + encodeURIComponent(id) : '') + (action === 'revise' ? '/revise' : '');
    const options = {token: props.token};
    if (action !== 'open') {
      options.method = 'POST';
      options.body = action === 'revise' ? {feedback: revisionGoal.value.trim()} : {mode};
    }
    const result = await apiJson(path, options);
    if (request !== reportRequest) return;
    showReport(result);
    if (action !== 'open') void loadReportHistory();
  } catch (error) {
    if (request === reportRequest) insightError.value = String(error?.message || error);
  } finally {
    if (request === reportRequest) insightBusy.value = false;
  }
}

function toggleQuiz(id) {
  quizOpen.value = { ...quizOpen.value, [id]: !quizOpen.value[id] };
}

async function copyInsightMarkdown() {
  const request = reportRequest;
  try {
    if (!navigator.clipboard?.writeText) throw new Error('clipboard unavailable');
    await navigator.clipboard.writeText(reportMarkdown(insightReport.value, rows.value));
    if (request !== reportRequest) return;
    insightCopyNotice.value = '已复制 Markdown';
    clearTimeout(copyTimer);
    copyTimer = setTimeout(() => { insightCopyNotice.value = ''; }, 1600);
  } catch {
    if (request === reportRequest) insightCopyNotice.value = '复制失败，请手动选择文本';
  }
}

async function runRoute() {
  const scope = generation;
  routeError.value = '';
  routeBusy.value = true;
  try {
    if (props.demoMode) {
      routeResult.value = localRouteFallback(routePrompt.value, routeExplicitMode.value);
    } else {
      const result = await apiJson('/evidence/route', {
        token: props.token,
        method: 'POST',
        body: {
          prompt: routePrompt.value,
          mode: routeExplicitMode.value || null,
        },
      });
      if (generation === scope) routeResult.value = result;
    }
  } catch (err) {
    if (generation === scope) routeError.value = String(err?.message || err);
  } finally {
    if (generation === scope) routeBusy.value = false;
  }
}

async function loadReportHistory() {
  const request = ++historyRequest;
  reportHistoryError.value = '';
  try {
    const result = await apiJson(reportPath(), {token: props.token});
    if (!Array.isArray(result)) throw new Error('报告历史格式无效');
    if (request === historyRequest) {
      reportHistory.value = result;
      const current = result.find(row => row.report_id === insightReport.value?.report_id);
      if (current?.status === 'STALE') insightReport.value = current;
    }
  } catch (error) {
    if (request === historyRequest) reportHistoryError.value = String(error.message || error);
  }
}

async function loadAnalysisRuns(page = 0) {
  if (!props.videoId || props.demoMode || !props.token) return;
  const scope = generation;
  historyLoading.value = true;
  historyError.value = '';
  try {
    const path = '/public/videos/' + encodeURIComponent(props.videoId) + '/analysis/runs';
    const result = await apiJson(path + (page ? '?page=' + page + '&pageSize=20' : ''), {token: props.token});
    if (scope !== generation) return;
    const runs = Array.isArray(result) ? result : result?.items ?? result?.runs;
    if (!Array.isArray(runs)) throw new Error('分析记录格式无效');
    analysisRuns.value = runs;
    historyPage.value = page;
  } catch (error) {
    if (scope === generation) historyError.value = String(error.message || error);
  } finally {
    if (scope === generation) historyLoading.value = false;
  }
}

function openRun(run) {
  agentRun.value = normalizeAgentRun(run);
  if (run.report_id) {
    insightView.value = 'report';
    void loadModeReport(run.resolved_mode, 'open', run.report_id);
  }
}

async function runAgentLoop() {
  const goal = agentGoal.value.trim();
  if (!goal || agentBusy.value || !canGenerate.value) return;
  const scope = generation;
  agentBusy.value = true;
  agentError.value = '';
  try {
    if (props.demoMode) {
      agentRun.value = buildDemoAgentRun({goal, mode: agentMode.value, segments: quotableSegments.value});
      return;
    }
    if (!props.token || !props.videoId) throw new Error('请登录并打开已发布作品。');
    const result = await apiJson(`/public/videos/${encodeURIComponent(props.videoId)}/analysis`, {
      token: props.token,
      method: 'POST',
      body: {goal, mode: agentMode.value},
    });
    if (scope !== generation) return;
    agentRun.value = normalizeAgentRun(result, {mode: agentMode.value});
    if (result.final_report) {
      reportRequest++;
      insightBusy.value = false;
      showReport(result.final_report);
      void loadReportHistory();
    }
    await loadAnalysisRuns();
  } catch (error) {
    if (scope === generation) agentError.value = String(error?.message || error);
  } finally {
    if (scope === generation) agentBusy.value = false;
  }
}

function seekAgentEvidence(item) {
  const ms = Number(item?.timestamp_ms ?? item?.start_ms ?? item?.at_ms);
  if (Number.isFinite(ms) && ms >= 0) emit('seek', ms);
}

function resetScope() {
  generation++;
  historyRequest++;
  reportRequest++;
  clearTimeout(copyTimer);
  insightBusy.value = agentBusy.value = historyLoading.value = verifyBusy.value = false;
  analysisRuns.value = reportHistory.value = [];
  historyPage.value = 0;
  historyError.value = reportHistoryError.value = agentError.value = insightError.value = verifyError.value = '';
  revisionGoal.value = claimQuote.value = claimAssertion.value = '';
  agentRun.value = insightReport.value = routeResult.value = null;
  routeError.value = routeExplicitMode.value = '';
  routeBusy.value = false;
  agentGoal.value = defaultAgentGoal;
  routePrompt.value = defaultRoutePrompt;
  agentMode.value = 'AUTO';
  verifierMode.value = 'DETERMINISTIC_ONLY';
  report.value = null;
  insightView.value = 'verify';
}
watch(() => [props.videoId, props.token, props.demoMode], (_, previous) => {
  resetScope();
  if (!previous || props.demoMode) report.value = clonePlain(props.initialReport);
  if (props.videoId && props.token && !props.demoMode) {
    void loadAnalysisRuns();
    void loadReportHistory();
  }
}, {immediate: true});
onBeforeUnmount(resetScope);
</script>

<template>
  <section class="pf-evidence" aria-label="完整句证据核验面板" data-evidence-panel>
    <section v-if="videoId" class="pf-agent-loop" data-agent-loop>
      <header class="pf-subcard__head">
        <div><h3>作品证据分析</h3><p class="muted">按目标查找原文，逐轮核对证据与未覆盖时段。</p></div>
        <span class="pf-badge pf-badge--warn">{{ demoMode ? '本地模拟' : '规则分析' }}</span>
      </header>
      <p v-if="!canGenerate" class="muted">暂无可核验的文字依据，仍可观看与互动。</p>
      <details v-if="token && !demoMode" class="analysis-history">
        <summary>我的分析记录</summary>
        <button type="button" class="btn btn-ghost btn-sm" :disabled="historyLoading" @click="loadAnalysisRuns(); loadReportHistory()">刷新记录</button>
        <p v-if="historyLoading" role="status">正在读取分析记录…</p>
        <p v-else-if="historyError" role="alert" class="err-text">读取失败 · {{ historyError }}</p>
        <p v-else-if="!analysisRuns.length">本页暂无分析记录。</p>
        <button v-for="run in analysisRuns" :key="run.run_id" class="pf-agent-section" type="button" data-history-run @click="openRun(run)">
          {{ run.goal }} · {{ reportStatus(run.status) }} · 证据修订 {{ run.evidence_revision }}
        </button>
        <div class="pf-inline-actions">
          <button v-if="historyPage" type="button" class="btn btn-ghost btn-sm" :disabled="historyLoading" @click="loadAnalysisRuns(historyPage - 1)">上一页</button>
          <button v-if="analysisRuns.length === 20" type="button" class="btn btn-ghost btn-sm" :disabled="historyLoading" @click="loadAnalysisRuns(historyPage + 1)">下一页</button>
        </div>
      </details>
      <div class="pf-form-grid">
        <label class="field pf-form-grid__full">分析目标
          <input v-model="agentGoal" data-agent-goal placeholder="输入自由分析目标" />
        </label>
        <label class="field">分析模式
          <select v-model="agentMode" data-agent-mode>
            <option value="AUTO">自动路由 AUTO</option><option value="GENERAL">通用</option><option value="STUDY">学习</option><option value="AUDIT">审校</option><option value="CREATOR">创作</option>
          </select>
        </label>
        <div class="pf-inline-actions pf-align-end">
          <button type="button" class="btn btn-primary btn-sm" :disabled="agentBusy || !canGenerate || !agentGoal.trim()" data-run-agent-loop @click="runAgentLoop">{{ agentBusy ? '分析中…' : '开始分析' }}</button>
        </div>
      </div>
      <div class="pf-inline-actions pf-agent-examples" aria-label="快捷示例目标">
        <button v-for="example in ['总结关键技术点', '核查数字冲突和缺失时间窗', '生成学习自测题', '整理创作分镜']" :key="example" type="button" class="pf-chip-btn pf-chip-btn--compact" @click="agentGoal = example">{{ example }}</button>
      </div>
      <p v-if="agentError" class="err-text" role="alert">{{ agentError }}</p>
      <template v-if="agentRun">
        <div class="pf-agent-route" data-agent-route>
          <span class="pf-badge pf-badge--brand">{{ agentRun.requested_mode }} → {{ agentRun.resolved_mode }}</span>
          <span class="muted">{{ agentRun.route_reason }}</span>
          <span>{{ reportStatus(agentRun.status) }}</span>
          <span class="pf-badge pf-badge--neutral">{{ agentRun.verified_claim_count }}/{{ agentRun.total_claim_count }} 条已核验</span>
        </div>
        <div class="pf-agent-rounds">
          <article v-for="(round, index) in rounds" :key="`${round.role}-${round.round}-${index}`" class="pf-agent-round" :data-agent-role="round.role">
            <div class="pf-agent-round__head"><strong>{{ round.title || round.role }}</strong><span class="pf-badge pf-badge--neutral">第 {{ round.round + 1 }} 轮</span>
              <small v-if="round.duration_ms != null">{{ round.duration_ms }} ms</small>
              <small v-if="round.new_evidence_count != null">新增 {{ round.new_evidence_count }} 条证据</small></div>
            <ul v-if="round.subtasks?.length" class="pf-plain-list"><li v-for="item in round.subtasks" :key="item">{{ item }}</li></ul>
            <div v-if="round.missing_windows?.length" class="pf-inline-actions"><button v-for="window in round.missing_windows" :key="window.start_ms" type="button" class="pf-time-pill pf-tabular" :disabled="agentRun.status === 'STALE'" @click="seekAgentEvidence(window)">缺失 {{ formatStamp(window.start_ms) }}–{{ formatStamp(window.end_ms) }}</button></div>
            <div v-if="round.sections?.length" class="pf-agent-sections"><button v-for="section in round.sections" :key="section.id || section.segment_id || section.title" type="button" class="pf-agent-section" :disabled="agentRun.status === 'STALE' || (section.timestamp_ms ?? section.start_ms) == null" @click="seekAgentEvidence(section)"><span>{{ section.title || section.text }}</span><time v-if="(section.timestamp_ms ?? section.start_ms) != null">{{ formatStamp(section.timestamp_ms ?? section.start_ms) }}</time><small>{{ originLabel({origin: section.source_type || section.citations?.[0]?.source_type}) }}</small></button></div>
            <p v-if="round.status" class="muted">核验状态：{{ round.status === 'PASS' ? '闭环通过' : round.status }}</p>
          </article>
        </div>
        <article v-if="agentRun.final_report" class="pf-agent-final"><strong>{{ agentRun.final_report.title || '最终报告' }}</strong><p>{{ agentRun.final_report.summary }}</p></article>
      </template>
    </section>
    <div class="pf-view-switch pf-inline-actions" role="tablist" aria-label="证据工作视图" data-evidence-subtabs>
      <button v-if="videoId" type="button" class="pf-view-switch__btn" :class="{ 'is-active': insightView === 'report' }" :aria-selected="insightView === 'report'" role="tab" @click="insightView = 'report'">四模式洞察报告</button>
      <button type="button" class="pf-view-switch__btn" :class="{ 'is-active': insightView === 'verify' }" :aria-selected="insightView === 'verify'" role="tab" @click="insightView = 'verify'">逐条论断核验</button>
    </div>
    <section v-if="insightView === 'report'" class="pf-subcard pf-mode-report" data-mode-report>
      <header class="pf-subcard__head">
        <div><h3>{{ insightReport?.title || '四模式洞察报告' }}</h3><p class="muted">{{ insightReport?.summary || '选择一个模式，按音画证据生成结构化建议。' }}</p></div>
        <div class="pf-inline-actions">
          <span class="pf-badge pf-badge--warn">{{ demoMode ? '本地模拟' : '基于原文的规则整理，未调用模型' }}</span>
          <button v-if="insightReport" type="button" class="btn btn-ghost btn-sm" @click="copyInsightMarkdown">{{ insightCopyNotice || '复制 Markdown' }}</button>
        </div>
      </header>
      <details v-if="token && !demoMode">
        <summary>我的历史报告</summary>
        <button type="button" class="btn btn-ghost btn-sm" @click="loadReportHistory">刷新报告</button>
        <p v-if="reportHistoryError" role="alert" class="err-text">报告历史读取失败 · {{ reportHistoryError }}</p>
        <p v-else-if="!reportHistory.length" class="muted">暂无历史报告。</p>
        <button v-for="saved in reportHistory" :key="saved.report_id" class="pf-agent-section" type="button"
          data-history-report @click="loadModeReport(saved.mode, 'open', saved.report_id)">
          {{ MODE_META[saved.mode]?.label }} · 第 {{ saved.revision_no || 1 }} 版 · {{ reportStatus(saved.status) }} · {{ saved.feedback || saved.summary }}
        </button>
      </details>
      <div class="pf-view-switch pf-inline-actions" role="group" aria-label="洞察报告模式">
        <button v-for="mode in ['GENERAL', 'STUDY', 'AUDIT', 'CREATOR']" :key="mode" type="button"
          class="pf-view-switch__btn" :data-generate-mode="mode" :disabled="insightBusy || !canGenerate"
          :class="{ 'is-active': insightReport && insightMode === mode }" @click="loadModeReport(mode)">{{ MODE_META[mode].label }}</button>
      </div>
      <p v-if="insightBusy" class="muted" role="status">正在载入 {{ MODE_META[insightMode]?.label }}…</p>
      <p v-if="insightError" class="err-text" role="alert">报告不可用 · {{ insightError }}</p>
      <template v-if="insightReport">
        <p v-if="!demoMode" role="status">{{ reportStatus(insightReport.status) }} · 第 {{ insightReport.revision_no || 1 }} 版 · 作品 v{{ insightReport.source_version }} · 证据修订 {{ insightReport.evidence_revision ?? '待确认' }}</p>
        <p v-if="insightReport.verification?.total_claim_count != null" class="muted">
          原文引用核验 {{ insightReport.verification.verified_claim_count }} / {{ insightReport.verification.total_claim_count }} 条。
          规则核对引用及边界，具体结论仍需回看原片。
        </p>
        <p v-if="insightReport.feedback">本版关注点 · {{ insightReport.feedback }}</p>
        <p v-if="!rows.length" class="muted">本次没有可展示的栏目，请回到原片核对。</p>
        <div class="pf-mode-report__list">
          <article v-for="item in rows" :key="item.id" class="pf-mode-report__card">
            <strong>{{ item.label }}</strong>
            <p>{{ item.text }}</p>
            <button v-if="item.answer" type="button" class="pf-link-btn" :aria-expanded="!!quizOpen[item.id]" @click="toggleQuiz(item.id)">{{ quizOpen[item.id] ? '收起答案' : '展开自测答案' }}</button>
            <p v-if="item.answer && quizOpen[item.id]" class="muted">参考答案 · {{ item.answer }}</p>
            <button v-if="item.at != null" type="button" class="pf-time-pill pf-tabular" :disabled="insightReport.status === 'STALE'" @click="emit('seek', item.at)">
              {{ formatStamp(item.at) }}<template v-if="item.end != null">–{{ formatStamp(item.end) }}</template> {{ item.source }}
            </button>
            <small v-else class="muted">无可核对时间点</small>
          </article>
        </div>
        <form v-if="canRevise" class="pf-form-grid" @submit.prevent="loadModeReport(insightMode, 'revise', insightReport.report_id)">
          <label class="field pf-form-grid__full">修订关注点
            <input v-model="revisionGoal" data-revision-goal maxlength="120" placeholder="例如，更关注重试条件">
          </label>
          <small>仅据此重新排列原文证据，保留旧版。反馈不作证据。</small>
          <button type="submit" class="btn btn-primary btn-sm" :disabled="insightBusy || !revisionGoal.trim()">生成修订版</button>
        </form>
      </template>
    </section>
    <div v-else>
    <p class="muted pf-evidence-notice">{{ demoMode ? '示例数据与本地模拟，仅供体验。' : '选择讲解或录音片段，检查手填引用与主张。' }}规则能提示断句、数字和否定冲突，无法证明语义正确。请回听确认。</p>
    <div v-if="report" class="pf-gauge-grid">
      <article v-for="item in metrics" :key="item.key" class="pf-gauge-card" :data-metric="item.key">
        <div class="pf-gauge-card__head">
          <span class="pf-gauge-card__label">{{ item.label }}</span>
          <small class="pf-gauge-card__hint">{{ item.hint }}</small>
        </div>
        <strong class="pf-gauge-card__val pf-tabular">{{ pct(item.value) }}</strong>
        <div class="pf-bar-track" aria-hidden="true">
          <span class="pf-bar-fill" :style="{ width: pct(item.value) }"></span>
        </div>
      </article>
    </div>

    <div v-if="report" class="pf-evidence-summary pf-tabular" role="status">
      <span v-if="demoMode" class="pf-badge pf-badge--neutral">本地模拟</span>
      <template v-else-if="fallbackLabel">
        <span class="pf-badge pf-badge--warn">混合核验已回退至确定性规则</span>
        <span class="muted">{{ fallbackLabel }}</span>
      </template>
      <template v-else-if="semantic">
        <span class="pf-badge pf-badge--accent">L1+L2 语义核验已生效</span>
        <span class="muted">复核 {{ report.l2_evaluated_count ?? 0 }} 条，改判 {{ report.l2_overridden_count ?? 0 }} 条</span>
      </template>
      <span v-else class="pf-badge pf-badge--neutral">仅确定性规则</span>
      <span class="pf-badge pf-badge--ok">核验通过 {{ report.supported_count ?? 0 }}</span>
      <span class="pf-badge" :class="(report.contradicted_count ?? 0) > 0 ? 'pf-badge--conflict' : 'pf-badge--neutral'">存在事实冲突 {{ report.contradicted_count ?? 0 }}</span>
      <span class="pf-badge pf-badge--warn">证据尚不足 {{ report.insufficient_count ?? 0 }}</span>
      <span class="muted">这里只检查所选片段，弹幕、评论不作事实依据。</span>
    </div>

    <div v-if="verdicts.length" class="pf-verdict-list">
      <article
        v-for="(verdict, idx) in verdicts"
        :key="verdict.claim_id"
        class="pf-verdict-card"
        :class="`is-${String(verdict.status || '').toLowerCase()}`"
        :data-verdict-id="verdict.claim_id"
      >
        <div class="pf-verdict-card__top">
          <span class="pf-verdict-seq pf-tabular">#{{ idx + 1 }}</span>
          <span class="pf-badge pf-badge--neutral">{{ demoMode ? '本地模拟' : verdict.verifier_stage === 'L2' ? 'L2 语义' : 'L1 规则' }}</span>
          <span
            class="pf-badge"
            :class="verdict.status === 'SUPPORTED' ? 'pf-badge--ok' : (verdict.status === 'CONTRADICTED' ? 'pf-badge--conflict' : 'pf-badge--warn')"
          >
            {{ STATUS_LABELS[verdict.status] || verdict.status }}
          </span>
          <span
            class="pf-badge"
            :class="isConflictReason(verdict) ? 'pf-badge--conflict' : 'pf-badge--accent'"
            :data-reason-code="verdict.reason_code"
          >
            {{ REASON_LABELS[verdict.reason_code] || verdict.reason_code }}
          </span>
          <span class="pf-badge pf-badge--neutral">
            {{ SOURCE_TYPE_LABELS[verdict.source_type] || '未知来源' }} · {{ BOUNDARY_LABELS[verdict.boundary] || '边界未知' }}
          </span>
          <button
            v-if="Number.isFinite(verdict.timestamp_ms) && verdict.timestamp_ms >= 0"
            type="button"
            class="pf-time-pill pf-tabular"
            @click="emit('seek', verdict.timestamp_ms)"
          >
            <Icon name="play" :size="11" />{{ formatStamp(verdict.timestamp_ms) }}
          </button>
        </div>
        <p v-if="verdict.assertion" class="pf-verdict-card__assertion"><strong>论断：</strong>{{ verdict.assertion }}</p>
        <p v-if="semantic && verdict.l2_rationale" class="pf-verdict-card__assertion">{{ verdict.l2_rationale }}</p>
        <blockquote v-if="verdict.quote" class="pf-verdict-card__quote">「{{ verdict.quote }}」</blockquote>
      </article>
    </div>

    <div class="pf-subcard">
      <div class="pf-subcard__head">
        <h4><Icon name="shield" :size="15" />核验单条论断</h4>
        <button type="button" class="btn btn-ghost btn-sm" @click="fillFromSelectedSegment">填入所选片段原文</button>
      </div>
      <div class="pf-form-grid">
        <label class="field">
          关联原文片段
          <select v-model="claimSegmentId">
            <option v-for="seg in quotableSegments" :key="seg.segment_id" :value="seg.segment_id">
              [{{ formatStamp(seg.start_ms || 0) }}] {{ String(seg.text || '').slice(0, 38) }}
            </option>
          </select>
        </label>
        <p v-if="interactionSegments.length" class="muted pf-form-grid__full" data-interaction-excluded-notice>
          已将 {{ interactionSegments.length }} 条互动片段（INTERACTION）与可引用原文分离，互动内容不参与事实核验。
        </p>
        <label class="field">
          引用原文（检验完整句边界与否定截断）
          <input v-model="claimQuote" placeholder="粘贴需要校验的完整句或子句" />
        </label>
        <label class="field pf-form-grid__full">
          待核验论断主张
          <textarea v-model="claimAssertion" rows="2" placeholder="例如：系统在峰值 12000 QPS 下 P99 稳定在 18 ms 以内"></textarea>
        </label>
      </div>
      <div class="pf-view-switch pf-inline-actions" role="group" aria-label="核验模式">
        <button v-for="(label, mode) in VERIFIER_MODES"
          :key="mode" type="button" class="pf-view-switch__btn" :class="{ 'is-active': verifierMode === mode }"
          :value="mode" :aria-pressed="verifierMode === mode" :disabled="verifyBusy" @click="verifierMode = mode">
          {{ label }}
        </button>
      </div>
      <p v-if="!demoMode && verifierMode === 'HYBRID'" class="muted">服务端开启时，通过规则的论断和对应原文将发送至辅助模型复核。</p>
      <p v-if="verifyError" class="err-text" role="alert">{{ verifyError }}</p>
      <div class="pf-inline-actions">
        <button type="button" class="btn btn-primary btn-sm" :disabled="verifyBusy || !canGenerate" data-run-verify @click="runVerify">
          <Icon name="check" :size="15" />执行完整句核验
        </button>
      </div>
    </div>

    <div class="pf-subcard">
      <div class="pf-subcard__head">
        <h4><Icon name="compass" :size="15" />智能分析视角路由</h4>
      </div>
      <div class="pf-form-grid">
        <label class="field pf-form-grid__full">
          分析需求或关注重点
          <input v-model="routePrompt" placeholder="例如：帮我核查这段面试回答的数字与逻辑冲突" />
        </label>
        <label class="field">
          手动指定分析视角（可选）
          <select v-model="routeExplicitMode">
            <option value="">自动识别意图</option>
            <option value="GENERAL">通用概览</option>
            <option value="STUDY">深度学习</option>
            <option value="AUDIT">事实核查</option>
            <option value="CREATOR">创作者诊断</option>
          </select>
        </label>
        <div class="pf-inline-actions pf-align-end">
          <button type="button" class="btn btn-sm" :disabled="routeBusy" data-run-route @click="runRoute">
            <Icon name="sparkle" :size="15" />智能匹配视角
          </button>
        </div>
      </div>
      <p v-if="routeError" class="err-text" role="alert">{{ routeError }}</p>
      <div v-if="routeResult" class="pf-route-result" data-route-result>
        <div class="pf-route-result__meta">
          <span class="pf-badge pf-badge--brand">
            {{ MODE_META[routeResult.mode]?.label || routeResult.mode }}<span v-if="MODE_META[routeResult.mode]" class="sr-only"> ({{ MODE_META[routeResult.mode].code }})</span>
          </span>
          <span class="pf-badge pf-badge--neutral pf-tabular">置信度 {{ pct(routeResult.confidence) }}</span>
          <span class="pf-badge pf-badge--ok">事实源：{{ formatSourceTypes(routeResult.allowed_fact_sources) }}</span>
          <span v-if="routeResult.advisory_sources?.length" class="pf-badge pf-badge--warn">参考反馈源：{{ formatSourceTypes(routeResult.advisory_sources) }}</span>
        </div>
        <ol class="pf-route-outline">
          <li v-for="sec in routeResult.outline || []" :key="sec.id">
            <strong>{{ sec.title }}</strong> — <span>{{ sec.focus }}</span>
          </li>
        </ol>
      </div>
    </div>

    <details class="pf-tech-details">
      <summary><Icon name="info" :size="14" />查看技术详情</summary>
      <div class="pf-tech-details__body">
        <p class="muted">核验接口：<code>POST /api/v1/evidence/verify</code> · 路由接口：<code>POST /api/v1/evidence/route</code></p>
        <p class="muted">指标字段映射：引用命中率（<code>citationMatchRate</code>）、论断绑定率（<code>claimBindingRate</code>）、证据支持率（<code>claimEvidenceSupportRate</code>）。</p>
      </div>
    </details>
    </div>
  </section>
</template>
