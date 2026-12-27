import test from 'node:test'
import assert from 'node:assert/strict'
import { parseDraft, firstBalancedObject } from '../draft-parse.mjs'

const draft = { source_id: 's', source_revision: 1, outline_revision: 0, questions: [], unassigned_refs: [] }

test('plain JSON is used as-is', () => {
  const parsed = parseDraft(JSON.stringify(draft))
  assert.equal(parsed.form, 'direct')
  assert.deepEqual(parsed.draft, draft)
})

test('json fence is unwrapped', () => {
  const parsed = parseDraft(`\`\`\`json\n${JSON.stringify(draft)}\n\`\`\``)
  assert.equal(parsed.form, 'fence')
  assert.deepEqual(parsed.draft, draft)
})

test('prose before and after the object is dropped', () => {
  const parsed = parseDraft(`Here is the review draft:\n${JSON.stringify(draft)}\nLet me know if you need changes.`)
  assert.equal(parsed.form, 'embedded')
  assert.deepEqual(parsed.draft, draft)
})

test('braces inside strings do not end the object early', () => {
  const tricky = { ...draft, note: 'a } brace and a { brace with \\" quote' }
  const parsed = parseDraft(`prefix ${JSON.stringify(tricky)} suffix`)
  assert.deepEqual(parsed.draft, tricky)
})

test('garbage is a parse failure, not an exception', () => {
  const parsed = parseDraft('I could not do the task.')
  assert.equal(parsed.draft, null)
  assert.equal(parsed.form, null)
  assert.match(parsed.error, /no JSON object/)
})

test('unbalanced braces are rejected', () => {
  assert.equal(firstBalancedObject('{"a":1'), null)
  assert.equal(parseDraft('{"a":1').draft, null)
})

test('an array is not a draft', () => {
  assert.equal(parseDraft('[{"a":1}]').draft, null)
})
