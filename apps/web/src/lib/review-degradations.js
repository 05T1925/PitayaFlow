/**
 * PF-JUDGE-01 D: per-question degradation reasons, in the order the server emits them.
 *
 * The codes come from packages/contracts/review-degradation-reasons.json. A test compares this
 * map with that file, so a backend reason can never reach the page as a bare code.
 */
export const DEGRADATION_LABELS = {
  coverage_ungrounded: '覆盖点没有原话锚点，已丢弃该条',
  no_grounded_coverage: '覆盖点全部未通过原话锚定，覆盖为空',
  coverage_without_refs: '引用丢弃后，覆盖声明已撤销',
  uncertain_coverage_dropped: '角色待确认，覆盖声明已撤销',
  unknown_role_in_question: '引用了角色未定的段落，转为待确认',
  unknown_role_in_group: '题组里有说话人待确认的句段，本题无法评价',
  segment_unknown: '引用了转写里不存在的段落',
  segment_not_served: '引用了本次运行没有取到的段落',
  role_mismatch: '引用段落角色与引用位置不符',
  group_mismatch: '引用段落不属于本题组',
  duplicate_reference: '同一段被重复引用',
  reference_not_object: '引用格式不是对象',
  segment_id_missing: '引用缺少 segment_id',
  material_ref_invalid: '材料引用的 ID、修订或哈希与本次所选材料不符，已丢弃该条',
  material_quote_ungrounded: '材料引用的原文在所选材料中找不到，已丢弃该条',
  MATERIAL_NONE_CITED: '已选背景材料但本题未引用，材料未作为本题依据',
  NO_ANSWER_NO_PRACTICE: '本题没有作答，无可用证据',
  PRACTICE_REPEATS_QUESTION: '追问重复原问题，练习建议已降级',
  PRACTICE_SOURCE_MISMATCH: '练习来源不属于本题已提供的原问题，练习建议已降级',
  PRACTICE_TARGET_OUT_OF_RANGE: '练习目标未指向本题有效缺口，练习建议已降级',
  PRACTICE_FOLLOW_UP_NOT_DEEPER: '第二层追问重复前一问或原问题，练习建议已降级',
  PRACTICE_FEEDBACK_WITHOUT_DRAFT: '本题没有练习稿却给出了比较反馈，已丢弃',
  PRACTICE_FEEDBACK_INVALID: '练习稿比较反馈与练习稿修订或本题缺口对不上，已丢弃',
  PRACTICE_FEEDBACK_MISSING: '有练习稿但本次生成没有给出比较反馈',
  INTERNAL_REFERENCE_IN_TEXT: '生成文字含内部引用标识，相关练习建议已降级',
  FIELD_LABEL_IN_TEXT: '生成文字混入字段标签或替换指令，相关练习建议已降级',
  quality_diagnosis_invalid: 'AI 诊断字段结构不合法，已降级该诊断卡',
};

export function degradationLabel(code) {
  return DEGRADATION_LABELS[code] ?? `未登记原因（${code}）`;
}

/**
 * Turn a report's `degradations[]` into rows a reader can scan:
 * question label, the reasons in plain Chinese, and how many refs/points were dropped.
 *
 * @param {any} report
 * @returns {{items: Array<{questionId: string, label: string, reasons: Array<{code: string, text: string}>, droppedRefs: number, droppedPoints: number}>, summary: string}}
 */
export function degradationView(report) {
  const questions = Array.isArray(report?.questions) ? report.questions : [];
  const order = new Map(questions.map((question, index) => [question?.id, index + 1]));
  const items = (Array.isArray(report?.degradations) ? report.degradations : []).map(item => {
    const questionId = String(item?.question_id ?? '');
    const index = order.get(questionId);
    const reasons = (Array.isArray(item?.reasons) ? item.reasons : []).map(code => ({ code: String(code), text: degradationLabel(String(code)) }));
    return { questionId, label: index ? `Q${index}` : '未分配段落',
      reasons, droppedRefs: Number(item?.dropped_question_refs ?? 0) + Number(item?.dropped_answer_refs ?? 0),
      droppedPoints: Number(item?.dropped_points ?? 0) };
  });
  const parts = [];
  if (Number(report?.refs_dropped ?? 0) > 0) parts.push(`${Number(report.refs_dropped)} 条引用未通过校验`);
  if (Number(report?.points_dropped ?? 0) > 0) parts.push(`${Number(report.points_dropped)} 条覆盖点无原话锚点`);
  if (Number(report?.uncovered_segments ?? 0) > 0) parts.push(`${Number(report.uncovered_segments)} 段未归入题目`);
  if (items.length > 0) parts.push(`${items.length} 个题组有降级`);
  return { items, summary: parts.join('，') };
}
