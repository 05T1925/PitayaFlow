/*
 * PF-MR2-08 A/B: a rejected review draft must say which of the four failure classes it is, with
 * names, enums, counts and byte sizes only.
 *
 * The frames below are produced by the production pieces in order: parseDraft → reviewValidation
 * (the worker's review gate) → AttemptHost.run's execution check → deliverBridgeResult. The Java
 * side reads the same frames from services/backend/src/test/resources/diagnostics/; this test
 * fails when that fixture drifts (PF_WRITE_FIXTURE=1 rewrites it).
 *
 * Red evidence on the pre-batch code: ../review-diagnostics.mjs does not exist, so the import fails
 * and every case is red; the bridge frame has neither finish_reason nor terminal_error_kind.
 */
import assert from 'node:assert/strict'
import test from 'node:test'
import { mkdirSync, readFileSync, writeFileSync } from 'node:fs'
import { dirname, resolve } from 'node:path'
import { AttemptHost } from '../attempt-host.mjs'
import { deliverBridgeResult } from '../bridge.mjs'
import { parseDraft } from '../draft-parse.mjs'
import { finishReasonKind, missingTopFields, parseErrorKind, reviewValidation, terminalErrorKind } from '../review-diagnostics.mjs'
import { reviewDraftProblem } from '../../../packages/contracts/s2-review-protocol.mjs'

const FIXTURE = resolve('services/backend/src/test/resources/diagnostics/draft-rejected-frames.json')
const MARKER = 'PF_SECRET_MARKER'
const base = JSON.parse(readFileSync('packages/contracts/practice-review-cases.json', 'utf8')).draft
/** Three questions, one outline group each, so count and per-question cases have room. */
function validDraft() {
  const draft = structuredClone(base)
  const third = structuredClone(draft.questions[0])
  third.id = 'q-3'
  third.question_refs = third.question_refs.map(ref => ({ ...ref, segment_id: 'seg-q3' }))
  draft.questions.push(third)
  return draft
}
const outlineGroups = validDraft().questions.map((question, index) => ({ id: `g-${index + 1}`,
  question_ids: question.question_refs.map(ref => ref.segment_id), answer_ids: [] }))
// The last tool page the worker reads its authoritative group count from.
const lastToolText = JSON.stringify({ truncated: false, outline: { revision: 1, groups: outlineGroups } })
/** Prose around the object keeps the marker outside the parsed draft (parse form `embedded`). */
const wrapped = draft => `${MARKER}_WRAP 以下是草稿：\n${JSON.stringify(draft)}\n${MARKER}_TAIL`
const mutate = change => { const draft = validDraft(); change(draft); return draft }

const policy = { version: 'review-execution-1', request_scope: 'agent/request', max_model_requests: 6,
  max_tool_calls: 12, output_limit_bytes: 2_000_000, deadline_ms: 60000 }
const spec = { task_id: 'task', run_id: 'run', attempt_id: 'attempt', execution_epoch: 1, review: true,
  bridge_url: 'http://127.0.0.1:1', policy_hash: 'hash', case_id: 'media', owner_id: '1', grant_token: 'synthetic-only' }

/** What the worker sends for one reply, built with the worker's own gate. */
function workerResult({ reply, toolCalls = 1, finish = 'completed', usage, terminalError, terminalCode }) {
  const parsed = parseDraft(reply)
  const validation = reviewValidation({ parsed, replyBytes: Buffer.byteLength(reply, 'utf8'), toolCalls, modelCalls: 2, lastToolText })
  return { type: 'result', provider: 'pf-scripted', model: 'pf-scripted', response_model: 'unrecorded',
    ...(usage ? { usage } : {}),
    request_audit: { version: policy.version, mounted: true, limit: policy.max_model_requests, admitted: 2, denied: 0, reason: 'none' },
    draft: parsed.draft ?? {}, validation, finish_reason: finish, tool_results: [], model_calls: 2, tool_calls: toolCalls,
    ...(terminalError ? { terminal_error: terminalError, terminal_error_code: terminalCode } : {}),
    output_bytes: Buffer.byteLength(reply, 'utf8'), registered_tools: ['read_review_transcript'] }
}

let readyCalls = 0
/** The host's execution check, then the production bridge decision. */
async function bridgeFrame(input) {
  const host = Object.create(AttemptHost.prototype)
  Object.assign(host, { state: 'running', stopIntent: null, spec: { executionPolicy: policy }, limits: { outputLimitBytes: policy.output_limit_bytes },
    sendCommand: () => null, waitFor: async () => workerResult(input),
    close: async () => ({ tree_stop_confirmed: true, home_removed: true }) })
  const result = await host.run()
  return deliverBridgeResult(host, result, spec, () => {}, async () => { readyCalls++; return new Response('{}', { status: 200 }) })
}

const truncatedJson = (() => {
  const text = JSON.stringify(mutate(draft => { draft.questions[0].advice = `${MARKER}_D2 被截断的建议` }))
  return text.slice(0, text.indexOf(`${MARKER}_D2`) + 40)
})()
const CASES = [
  { name: 'd1-empty-reply', reply: '', usage: { input: 1200, output: 0, total: 1200 } },
  { name: 'd2-truncated-json', reply: truncatedJson, finish: 'max-tokens' },
  { name: 'd3-prose-not-json', reply: `${MARKER}_D3 抱歉，这次没能整理出复盘草稿。` },
  { name: 'd4-missing-unassigned-refs', reply: wrapped(mutate(draft => { delete draft.unassigned_refs })) },
  { name: 'd5-empty-questions', reply: wrapped(mutate(draft => { draft.questions = [] })) },
  { name: 'd6-question-count-mismatch', reply: wrapped(mutate(draft => { draft.questions.pop() })) },
  { name: 'd7-material-background', reply: wrapped(mutate(draft => { draft.questions[0].material_background = [{ material_id: 'm-1' }] })) },
  { name: 'd8-question-fields', reply: wrapped(mutate(draft => { delete draft.questions[1].practice_card.goal; delete draft.questions[2].gaps })) },
  { name: 'evidence-not-read', reply: wrapped(validDraft()), toolCalls: 0 },
  { name: 'terminal-error', reply: '', finish: 'error', terminalError: `${MARKER}_PROVIDER upstream refused the request`, terminalCode: 'INVALID_REQUEST' },
]

test('parse errors map to a fixed enum; an unknown sentence is never forwarded', () => {
  assert.equal(parseErrorKind(parseDraft('').error), 'empty_reply')
  assert.equal(parseErrorKind(parseDraft('[{"a":1}]').error), 'array_reply')
  assert.equal(parseErrorKind(parseDraft('前言 {"a": } 后记').error), 'invalid_json')
  assert.equal(parseErrorKind(parseDraft('{"a":1, "b": "cut here').error), 'invalid_json', 'a truncated object is invalid JSON, not prose')
  assert.equal(parseErrorKind(parseDraft('I could not do the task.').error), 'no_object')
  assert.equal(parseErrorKind(parseDraft(JSON.stringify(validDraft())).error), null)
  assert.equal(parseErrorKind(`${MARKER} something the parser never said`), 'unknown')
})

test('missing_top_fields agrees with the shared structural gate, key by key', () => {
  assert.deepEqual(missingTopFields(null), ['*'])
  assert.deepEqual(missingTopFields(validDraft()), [])
  const contract = JSON.parse(readFileSync('packages/contracts/s2-review-protocol.json', 'utf8')).review_draft
  assert.deepEqual(Object.keys(contract.required), ['source_id', 'source_revision', 'outline_revision', 'questions', 'unassigned_refs'])
  // missingTopFields reads kinds only; a cap on a top-level field would need it to read limits too.
  for (const key of Object.keys(contract.required)) assert.equal(Object.hasOwn(contract.field_limits, key), false, key)
  for (const key of Object.keys(contract.required)) {
    for (const broken of [mutate(draft => { delete draft[key] }), mutate(draft => { draft[key] = key === 'source_id' ? 7 : 'wrong' })]) {
      assert.equal(reviewDraftProblem(broken, outlineGroups), 'invalid_draft_structure', key)
      assert.deepEqual(missingTopFields(broken), [key], key)
    }
  }
})

test('D1–D8: each failure class reads differently in the validation frame', async () => {
  const before = readyCalls
  const frames = Object.fromEntries(await Promise.all(CASES.map(async item => [item.name, await bridgeFrame(item)])))
  assert.equal(readyCalls - before, 0, 'a rejected draft never reaches READY')
  const v = name => frames[name].validation
  assert.deepEqual([v('d1-empty-reply').parse_error, v('d1-empty-reply').reply_bytes, v('d1-empty-reply').missing_top_fields], ['empty_reply', 0, ['*']])
  assert.equal(v('d2-truncated-json').parse_error, 'invalid_json')
  assert.equal(frames['d2-truncated-json'].finish_reason, 'max-tokens')
  assert.equal(v('d3-prose-not-json').parse_error, 'no_object')
  assert.deepEqual([v('d4-missing-unassigned-refs').parse_error, v('d4-missing-unassigned-refs').missing_top_fields], [null, ['unassigned_refs']])
  assert.equal(v('d5-empty-questions').reason, 'EMPTY_QUESTIONS')
  assert.equal(v('d6-question-count-mismatch').reason, 'QUESTION_COUNT_MISMATCH')
  assert.deepEqual(v('d7-material-background').invalid_fields.map(item => `q${item.question}:${item.field}`), ['q1:material_background[]'])
  assert.deepEqual(v('d8-question-fields').invalid_fields.map(item => `q${item.question}:${item.field}`), ['q2:practice_card', 'q3:gaps'])
  for (const name of CASES.map(item => item.name).filter(name => name.startsWith('d'))) {
    assert.equal(frames[name].delivery_reason, 'draft_rejected', name)
    assert.equal(frames[name].terminal_error_kind, 'none', name)
    assert.equal(frames[name].validation.reply_bytes, frames[name].execution.output_bytes, name)
  }
  // C4: usage travels on the rejection path when the worker had it; it is never filled with zeros.
  assert.deepEqual(frames['d1-empty-reply'].usage, { input: 1200, output: 0, total: 1200 })
  assert.equal(Object.hasOwn(frames['d3-prose-not-json'], 'usage'), false)
  // With a signed policy and zero tool calls the host stops at its own audit before the draft gate.
  assert.equal(frames['evidence-not-read'].delivery_reason, 'execution_audit_missing')
  assert.deepEqual(Object.keys(v('evidence-not-read')), ['usable', 'reason', 'parse_form', 'parse_error', 'reply_bytes', 'model_calls'])
  assert.deepEqual([frames['terminal-error'].delivery_reason, frames['terminal-error'].finish_reason, frames['terminal-error'].terminal_error_kind],
    ['execution_failed', 'error', 'provider'])

  // D9: no reply text, no parse fragment and no provider message in any frame field built from them.
  for (const [name, frame] of Object.entries(frames)) {
    const { draft, ...rest } = frame
    assert.equal(JSON.stringify(rest).includes(MARKER), false, name)
    assert.equal(JSON.stringify(draft).includes(MARKER), false, name)
  }
  const fixture = { generated_by: 'services/agent-runtime/tests/review-diagnostics.test.mjs', cases: CASES.map(item => ({ name: item.name, frame: frames[item.name] })) }
  if (process.env.PF_WRITE_FIXTURE === '1') {
    mkdirSync(dirname(FIXTURE), { recursive: true })
    writeFileSync(FIXTURE, `${JSON.stringify(fixture, null, 2)}\n`)
  }
  assert.deepEqual(JSON.parse(readFileSync(FIXTURE, 'utf8')), fixture, 'Java fixture drifted; rerun with PF_WRITE_FIXTURE=1')
})

test('B: finish reasons outside the measured set and terminal errors become fixed enums', () => {
  for (const value of ['completed', 'max-tokens', 'error']) assert.equal(finishReasonKind(value), value)
  for (const value of ['aborted', 'blocked', 'stop', 'length', null, undefined, `${MARKER} free text`]) assert.equal(finishReasonKind(value), 'other')
  assert.equal(terminalErrorKind(undefined, undefined), 'none')
  assert.equal(terminalErrorKind(`${MARKER} took too long`, 'TIMEOUT'), 'timeout')
  for (const code of ['RATE_LIMIT', 'SERVER', 'TRANSPORT', 'INVALID_REQUEST', 'AUTH', 'QUOTA']) assert.equal(terminalErrorKind('x', code), 'provider', code)
  for (const code of ['UNKNOWN', undefined, `${MARKER}`]) assert.equal(terminalErrorKind('x', code), 'other')
})

test('the success frame keeps every pre-batch field and value; only the new names are added', async () => {
  const readyBefore = readyCalls
  const frame = await bridgeFrame({ reply: JSON.stringify(validDraft()) })
  assert.equal(frame.delivery_reason, 'accepted')
  assert.equal(readyCalls - readyBefore, 1)
  assert.deepEqual(frame.draft, validDraft())
  const { parse_error: parseError, reply_bytes: replyBytes, missing_top_fields: missing, ...before } = frame.validation
  assert.deepEqual(before, { usable: true, reason: 'validated', question_count: 3, outline_groups: 3, evidence_incomplete: false,
    parse_form: 'direct', model_calls: 2, tool_calls: 1 })
  assert.deepEqual([parseError, replyBytes, missing], [null, frame.execution.output_bytes, []])
  assert.deepEqual([frame.finish_reason, frame.terminal_error_kind], ['completed', 'none'])
})
