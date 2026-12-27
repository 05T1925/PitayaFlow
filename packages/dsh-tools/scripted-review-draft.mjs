/*
 * PF-MR2-07: the scripted review draft, without the DSH adapter around it, so a plain node test can
 * check what it writes. pf-scripted-model.mjs is the only production caller; it is mounted only by
 * controlled.patch.yml, never by the live bundle.
 */

/**
 * @param {any} observed the read_review_transcript tool result the scripted model was served
 * @returns {any} a review draft in the shape packages/contracts/s2-review-protocol.json describes
 */
export function reviewDraft(observed) {
  const followUps={
    variant:'如果依赖暂时不可用，方案需要如何调整？',
    counterfactual:'假设请求无法重试，你会如何改变处理顺序？',
    failure:'出现超时但处理结果未知时，应如何排查？',
    evidence:'你会用哪些可核对的日志或观测验证关键结论？',
    compression:'请用三句话概括机制、约束与验证方法。',
  }
  const deeperFollowUps={
    variant:'如果替代方案也失败，哪条观测能判断该回退？',
    counterfactual:'在不能重试的限制下，如何核查是否出现重复副作用？',
    failure:'日志不完整时，你会先用哪条可复核证据缩小范围？',
    evidence:'若观测互相矛盾，先检查哪一个采集环节？',
    compression:'如果只能保留一条证据，哪条最能支持你的结论？',
  }
  const ref = segment => ({ segment_id: segment.id, start_ms: segment.start_ms, end_ms: segment.end_ms, text: segment.text })
  const segments = observed.segments
  const groupFor = new Map()
  if (observed.outline?.groups) for (const group of observed.outline.groups) {
    for (const id of group.question_ids) groupFor.set(id, { id: group.id, kind: 'question' })
    for (const id of group.answer_ids) groupFor.set(id, { id: group.id, kind: 'answer' })
  }
  const groups = [], unassigned = []
  if (observed.outline?.groups) {
    for (const group of observed.outline.groups) {
      const questions = segments.filter(s => group.question_ids.includes(s.id))
      const answers = segments.filter(s => group.answer_ids.includes(s.id))
      groups.push({ id: group.id, parentId: group.parent_id ?? null, questions, answers })
    }
    for (const s of segments) if (!groupFor.has(s.id)) unassigned.push(s)
  } else {
    let active
    for (const s of segments) {
      if (s.role === 'INTERVIEWER') {
        if (!active || active.answers.length) { active = { id: `q-${groups.length + 1}`, questions: [], answers: [] }; groups.push(active) }
        active.questions.push(s)
      } else if (s.role === 'ME' && active) active.answers.push(s)
      else unassigned.push(s)
    }
  }
  const hasUnknown = segments.some(s => s.role === 'UNKNOWN')
  const questions = groups.map((group, index) => {
    const practiceKind=Object.keys(followUps)[index%Object.keys(followUps).length]
    const ambiguous = hasUnknown || group.questions.some(s => s.role !== 'INTERVIEWER') || group.answers.some(s => s.role !== 'ME') ||
      group.questions.some(q => group.answers.some(a => a.start_ms < q.end_ms))
    // PF-JOURNEY-01: PF-STATUS-01 removed `status` from the draft contract and the server derives
    // the five states from the transcript, but this scripted model kept sending one, so every
    // scripted review failed with `invalid_draft_structure fields=q1:status`. Coverage no longer
    // depends on a status either: it is the answer segments the model can quote.
    const hasAnswers = group.answers.length > 0
    const background = (observed.materials ?? []).map(material => ({ material_id: material.material_id, revision: material.revision,
      sha256: material.sha256, quote: material.text.slice(0, 160) }))
    const saved = (observed.practice_answers ?? []).find(item => item.question_id === group.id)
    const gaps = hasAnswers ? ['关键结果需要回听原话核对','处理约束的证据尚未核查'] : ['录音中缺少可确认回答','准备补充可核查依据']
    // PF-MR2-05 B (D21): a deterministic, contract-legal comparison for offline and journey tests.
    // It says nothing about the draft's content; a live model does the real comparison.
    const feedback = saved ? { practice_feedback: { draft_revision: saved.revision, addressed_gaps: [0],
      remaining_gaps: gaps.slice(1).map((_, offset) => offset + 1), unsupported: [],
      note: '脚本模型的确定性比较，不代表练习稿内容的真实评价' } } : {}
    return { id: group.id, parent_id: group.parentId ?? (index > 0 && !groups[index - 1].answers.length ? groups[index - 1].id : null),
      question_refs: group.questions.map(ref), answer_refs: group.answers.map(ref),
      covered_points: hasAnswers ? group.answers.map(s => ({
        summary: `原回答提及：${s.text.slice(0, 80)}`, segment_id: s.id, quote: s.text.slice(0, 240),
      })) : [],
      gaps,
      advice: '核对原回答与题目边界后，再整理有证据支持的表达。',
      reason: ambiguous ? '角色或重叠边界待确认' : hasAnswers ? '技术知识未核查；背景材料仅作评价背景' : '录音中缺少可确认的回答',
      quality_diagnosis: { question_intent: '核对候选人对本题机制、约束和验证方法的理解', relevance_flag: 'ON_TOPIC',
        technical_risks: hasAnswers ? ['技术断言需要额外证据核查'] : [],
        star_gaps: hasAnswers ? ['结果或取舍依据仍需展开'] : [], diagnostic_tier: hasAnswers ? 'NEEDS_DEPTH' : 'INSUFFICIENT_EVIDENCE' },
      material_background: background,
      practice_card: { goal: '练习依据原回答清楚表达', evidence_gap: hasAnswers ? '背景和技术断言仍待核查' : '录音证据或角色不足',
        practice_kind:practiceKind,not_repeat_of:group.questions[0]?.id||'',
        next_step: '核查材料与技术事实，再写文字练习稿', to_verify: ['材料和知识断言待核查'],
        practice_targets:[0,1],follow_up: followUps[practiceKind],follow_up_deeper:deeperFollowUps[practiceKind],
        reference_answer: '参考表达需以原话和已核查事实为准，不可把背景材料当作已说经历。' },
      // PF-MR2-07 B: a 待确认 (UNKNOWN) answer segment may not be the user's words, so it never becomes
      // the user's experience in the revised answer; only "me" segments are joined.
      revised_answer: saved?.text ?? group.answers.filter(item => item.role === 'ME').map(item => item.text).join(' ').slice(0, 1800), ...feedback }
  })
  if (process.env.PF_SCENARIO === 'invalid' && questions.length) {
    const first = questions.find(item => item.answer_refs.length) ?? questions[0]
    first.answer_refs.push({ segment_id: 'forged', start_ms: 0, end_ms: 1, text: 'forged' })
  }
  if (process.env.PF_SCENARIO === 'forged-spoken' && questions.length) {
    questions[0].answer_refs.push({ segment_id: 'material-as-spoken', start_ms: 0, end_ms: 1,
      text: observed.materials?.[0]?.text ?? 'forged' })
  }
  if (process.env.PF_SCENARIO === 'malformed') return { source_id: observed.source_id, source_revision: observed.source_revision }
  return { source_id: observed.source_id, source_revision: observed.source_revision, outline_revision: observed.outline_revision,
    questions, unassigned_refs: unassigned.map(ref) }
}
