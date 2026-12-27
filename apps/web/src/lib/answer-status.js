const labels = {
  no_answer: '未作答',
  uncertain: '待确认',
  declined: '明确表示未接触',
  too_brief: '回答过短',
  answered: '有作答',
  reviewed: '待人工核对',
  await_confirmation: '待确认',
  insufficient_evidence: '无法评价',
  cannot_evaluate: '无法评价',
};

export function questionStatusLabel(status) {
  return Object.hasOwn(labels, status) ? labels[status] : '待确认';
}
