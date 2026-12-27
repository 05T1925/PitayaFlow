import { readFileSync } from 'node:fs'
import { draftFieldProblems, practiceFeedbackOutcome, practiceLinkProblem, reviewDraftProblem, validReviewDraft } from './s2-review-protocol.mjs'
const shared=JSON.parse(readFileSync(new URL('./s2-review-cases.json',import.meta.url),'utf8'))
const cases=shared.cases
for(const test of cases)if(validReviewDraft(test.draft)!==test.structurally_valid)throw new Error(`S2 contract ${test.name}`)
// PF-STATUS-01 A: a rejected draft must say which field broke it, not just "invalid".
const rejected=cases.find(test=>test.name==='model_status_rejected')
const named=draftFieldProblems(rejected.draft)
if(!named.some(item=>item.field==='status'))throw new Error('S2 contract: a model-sent status must be named in draftFieldProblems')
const sound=cases.find(test=>test.name==='complete')
if(draftFieldProblems(sound.draft).length!==0)throw new Error('S2 contract: a valid draft must report no field problems')
// PF-CONSISTENCY-01 A: the three drafts that used to get two answers. Both gates run the same
// fixtures, so the report table is two independent outputs over one input, not a claim.
for(const test of cases.filter(item=>item.cross_check)) {
  const fields=draftFieldProblems(test.draft).map(item=>item.field).join(',')||'none'
  process.stdout.write(`GATE_A ${test.name} js=${validReviewDraft(test.draft)?'accept':'reject'} fields=${fields}\n`)
}
process.stdout.write(`S2 review shared structures: ${cases.length} cases passed\n`)
// PF-GROUP-01 B: the outline is ordered, so a question cannot cite another group's question ids.
// The missing-group case keeps the pre-existing count failure ahead of the ownership check.
const completeCase=cases.find(test=>test.name==='complete')
const missing=structuredClone(completeCase.draft)
missing.questions.pop()
const missingProblem=reviewDraftProblem(missing,completeCase.groups)
if(missingProblem!=='QUESTION_COUNT_MISMATCH')throw new Error(`S2 outline count case: ${missingProblem??'accepted'}`)
process.stdout.write(`GATE_OUTLINE missing_group=${missingProblem}\n`)
const swapped=structuredClone(completeCase.draft)
swapped.questions[0].question_refs=structuredClone(completeCase.draft.questions[1].question_refs)
swapped.questions[1].question_refs=structuredClone(completeCase.draft.questions[0].question_refs)
const swappedProblem=reviewDraftProblem(swapped,completeCase.groups)
if(swappedProblem!=='QUESTION_OUTLINE_MISMATCH')throw new Error(`S2 outline order case: ${swappedProblem??'accepted'}`)
process.stdout.write(`GATE_OUTLINE swapped_refs=${swappedProblem}\n`)
// PF-MR2-05 A: the structural half of the material citation cases. Content mismatches (wrong id,
// revision, hash or an ungrounded quote) are structurally valid here and dropped one by one in Java.
const materialBlock=shared.material_cases
for(const item of materialBlock.cases) {
  const draft=structuredClone(materialBlock.draft),question=draft.questions[item.question]
  Object.assign(question.material_background[0],item.patch)
  if(item.append)question.material_background.push(structuredClone(item.append))
  if(item.repeat)question.material_background=Array.from({length:item.repeat},()=>structuredClone(question.material_background[0]))
  if(item.replace!==undefined)question.material_background=structuredClone(item.replace)
  const accepted=validReviewDraft(draft,materialBlock.groups)
  if(accepted!==item.structurally_valid)throw new Error(`S2 material ${item.name}: js=${accepted?'accept':'reject'}`)
  process.stdout.write(`GATE_MATERIAL ${item.name} js=${accepted?'accept':'reject'}\n`)
}
// PF-MR2-05 B (D21): practice feedback. Structure is the JS gate; keep/reason is practiceFeedbackOutcome.
const feedbackBlock=shared.practice_feedback_cases
for(const item of feedbackBlock.cases) {
  const draft=structuredClone(feedbackBlock.draft),question=draft.questions[item.question??0]
  if(item.set_feedback!==undefined)question.practice_feedback=structuredClone(item.set_feedback)
  if(item.patch)Object.assign(question.practice_feedback,item.patch)
  if(item.remove_feedback)delete question.practice_feedback
  if(item.gaps)question.gaps=structuredClone(item.gaps)
  if(item.card_targets)question.practice_card.practice_targets=structuredClone(item.card_targets)
  if(item.answer_refs)question.answer_refs=structuredClone(item.answer_refs)
  if(item.covered_points)question.covered_points=structuredClone(item.covered_points)
  const groups=item.groups??feedbackBlock.groups
  const accepted=validReviewDraft(draft,groups)
  if(accepted!==item.structurally_valid)throw new Error(`S2 practice feedback ${item.name}: js=${accepted?'accept':'reject'}`)
  if(accepted) {
    draft.questions.forEach((entry,index)=>{
      const status=item.statuses?.[index]??'too_brief'
      const outcome=practiceFeedbackOutcome({feedback:entry.practice_feedback,gaps:entry.gaps,
        answer:feedbackBlock.answers.find(answer=>answer.question_id===entry.id)??null,status})
      const expected=item.expect[index],reason=expected.reasons.find(code=>code.startsWith('PRACTICE_FEEDBACK_'))??null
      if(outcome.keep!==expected.keep||outcome.reason!==reason) {
        throw new Error(`S2 practice feedback ${item.name}[${index}]: ${JSON.stringify(outcome)} != keep=${expected.keep} reason=${reason}`)
      }
    })
  }
  process.stdout.write(`GATE_FEEDBACK ${item.name} js=${accepted?'accept':'reject'}\n`)
}
const practice=JSON.parse(readFileSync(new URL('./practice-review-cases.json',import.meta.url),'utf8'))
for(const item of shared.practice_cases) {
  const draft=structuredClone(practice.draft),question=draft.questions[0]
  question.gaps=item.gaps
  Object.assign(question.practice_card,item.patch)
  if(!validReviewDraft(draft,2))throw new Error(`S2 practice structural gate rejected ${item.name}`)
  const original=practice.segments.filter(segment=>practice.groups[0].question_ids.includes(segment.id)).map(segment=>segment.text)
  const actual=practiceLinkProblem(question.practice_card,question.gaps,original)
  if(actual!==item.reason)throw new Error(`S2 practice ${item.name}: ${actual} != ${item.reason}`)
  process.stdout.write(`GATE_PRACTICE ${item.name} js=${actual??'accepted'}\n`)
}

// PF-S6-04 dual-track contract cases keep structured anchors and AI diagnosis shape in the
// executable contract gate. The server adds the read-only AI label during publication.
for(const item of shared.dual_track_cases ?? []) {
  const accepted=validReviewDraft(item.draft)
  if(accepted!==item.structurally_valid)throw new Error(`S2 dual-track ${item.name}: js=${accepted?'accept':'reject'}`)
  if(accepted&&item.quality_label!=='AI_SUGGESTION')throw new Error(`S2 dual-track ${item.name}: missing AI label expectation`)
  process.stdout.write(`GATE_DUAL_TRACK ${item.name} js=${accepted?'accept':'reject'} label=${item.quality_label}\n`)
}
