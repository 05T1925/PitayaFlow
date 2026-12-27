import test from 'node:test'
import assert from 'node:assert/strict'
import { reviewDraft } from './scripted-review-draft.mjs'

// PF-MR2-07 B: the scripted model's revised answer only joins "me" segments. A 待确认 segment stays in
// answer_refs (the user put it in this group), but its words never become the user's experience.
const segment = (id, role, text, at) => ({ id, role, text, start_ms: at, end_ms: at + 900 })
const observed = {
  source_id: 'source-a', source_revision: 2, outline_revision: 1, materials: [], practice_answers: [],
  segments: [
    segment('i1', 'INTERVIEWER', '合成提问一：讲讲你负责的链路', 0),
    segment('m1', 'ME', '合成回答：我负责下单链路的幂等', 1000),
    segment('u1', 'UNKNOWN', '合成待确认：其实是同事做的压测', 2000),
    segment('i2', 'INTERVIEWER', '合成提问二：怎么验证的', 3000),
    segment('u2', 'UNKNOWN', '合成待确认：看监控大盘就行了', 4000),
  ],
  outline: { groups: [
    { id: 'q-1', question_ids: ['i1'], answer_ids: ['m1', 'u1'] },
    { id: 'q-2', question_ids: ['i2'], answer_ids: ['u2'] },
  ] },
}

test('the revised answer joins only "me" segments; 待确认 segments stay cited', () => {
  const draft = reviewDraft(structuredClone(observed))
  const [first, second] = draft.questions
  assert.deepEqual(first.answer_refs.map(ref => ref.segment_id), ['m1', 'u1'])
  assert.equal(first.revised_answer, '合成回答：我负责下单链路的幂等')
  assert.ok(!first.revised_answer.includes('同事做的压测'))
  assert.deepEqual(second.answer_refs.map(ref => ref.segment_id), ['u2'])
  assert.equal(second.revised_answer, '', 'an answer slot holding only 待确认 gives no revised answer')
  for (const question of draft.questions) {
    assert.ok(!JSON.stringify(question.practice_card).includes('合成待确认'), `${question.id} practice card`)
  }
})

test('a saved practice draft still wins over the joined answer', () => {
  const input = structuredClone(observed)
  input.practice_answers = [{ question_id: 'q-2', revision: 1, sha256: 'c'.repeat(64), text: '合成练习稿：我会看错误率和延迟' }]
  const draft = reviewDraft(input)
  assert.equal(draft.questions[1].revised_answer, '合成练习稿：我会看错误率和延迟')
})
