/*
 * PF-MR2-05 B (D21): the practice-feedback lines for one bound text practice draft.
 *
 * The export prints the same lines after each "用户文字练习稿" line (Java
 * PracticeCardRules.feedbackLines); both implementations render
 * packages/contracts/practice-feedback-render-cases.json, so the page and the file cannot differ.
 * The feedback is a model comparison against this question's gaps — not a score, not evidence.
 */
import {DEGRADATION_LABELS} from './review-degradations.js';

/** Report schema from which practice feedback is recorded; older reports say so instead of guessing. */
export const FEEDBACK_SCHEMA = 7;
const FEEDBACK_CODES = ['PRACTICE_FEEDBACK_WITHOUT_DRAFT', 'PRACTICE_FEEDBACK_INVALID', 'PRACTICE_FEEDBACK_MISSING'];

const join = values => (values.length ? values.join('；') : '无');
const gapTexts = (indices, gaps) => join((indices || []).map(index => {
  const at = Number.isSafeInteger(index) ? index : -1;
  return at >= 0 && at < (gaps || []).length ? String(gaps[at]) : `缺口 ${at + 1}（未记录）`;
}));

/**
 * @param {any} report the stored report_json
 * @param {string} questionId
 * @returns {string[]} empty when the report bound no practice draft for this question
 */
export function practiceFeedbackLines(report, questionId) {
  const answer = (report?.practice_input || []).find(item => item?.question_id === questionId);
  if (!answer) return [];
  if (Number(report?.report_schema || 0) < FEEDBACK_SCHEMA) return ['练习稿反馈：未记录（旧版本报告）'];
  const question = (report?.questions || []).find(item => item?.id === questionId);
  if (!question) return ['练习稿反馈：未记录（报告中没有这道题）'];
  const feedback = question.practice_feedback;
  if (feedback && typeof feedback === 'object' && !Array.isArray(feedback)) {
    const lines = [`练习稿反馈（对应练习稿修订 ${feedback.draft_revision}，模型比较，待核查；不是评分）：`,
      `补上了：${gapTexts(feedback.addressed_gaps, question.gaps)}`,
      `还缺：${gapTexts(feedback.remaining_gaps, question.gaps)}`,
      `没有依据的说法：${join((feedback.unsupported || []).map(String))}`];
    if (String(feedback.note || '').trim()) lines.push(`说明：${feedback.note}`);
    return lines;
  }
  if (question.status === 'no_answer') return ['练习稿反馈：本题没有作答，未做比较'];
  for (const note of report?.degradations || []) {
    if (note?.question_id !== questionId) continue;
    const code = (note.reasons || []).find(item => FEEDBACK_CODES.includes(item));
    if (code) return [`练习稿反馈：本次没有可用的比较（${DEGRADATION_LABELS[code]}）`];
  }
  return ['练习稿反馈：本次没有可用的比较（原因未记录）'];
}

/**
 * Page-only hint: the comparison belongs to the draft revision that was bound when the report ran.
 * @param {any} report
 * @param {string} questionId
 * @param {number} savedRevision the question's latest saved practice revision (0 when none)
 * @returns {string} empty when nothing to say
 */
export function practiceFeedbackRevisionHint(report, questionId, savedRevision) {
  const saved = Number(savedRevision) || 0;
  if (!saved || Number(report?.report_schema || 0) < FEEDBACK_SCHEMA) return '';
  const bound = (report?.practice_input || []).find(item => item?.question_id === questionId);
  if (!bound) return `这份报告生成时还没有你的练习稿；你已保存修订 ${saved}，重新生成后才会比较。`;
  const question = (report?.questions || []).find(item => item?.id === questionId);
  const compared = question?.practice_feedback?.draft_revision ?? bound.revision;
  return compared !== saved ? `反馈对应修订 ${compared}，你已保存修订 ${saved}，重新生成后更新。` : '';
}
