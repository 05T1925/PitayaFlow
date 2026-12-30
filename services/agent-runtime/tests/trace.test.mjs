import test from 'node:test'
import assert from 'node:assert/strict'
import {existsSync, mkdtempSync, readFileSync, readdirSync, rmSync} from 'node:fs'
import {tmpdir} from 'node:os'
import {join} from 'node:path'
import {toSpans, writeTrace} from '../trace.mjs'

const START = 1_000_000

function events() {
  return [
    {type: 'turn/end', at: START + 300, data: {reason: {type: 'stop'}}},
    {type: 'request/header', at: START + 0, data: {model: 'pf-scripted'}},
    {type: 'tool/call', at: START + 10, data: {id: 'call-1', name: 'read_synthetic_transcript'}},
    {type: 'tool/result', at: START + 130, data: {id: 'call-1', message: {isError: false}}},
  ]
}

test('maps the four DSH event types into turn/model/tool spans', () => {
  const spans = toSpans(events(), {attemptId: 'a-1', startedAt: START})
  assert.deepEqual(spans.map(span => span.type), ['model', 'tool', 'turn'])
  assert.deepEqual(spans.map(span => span.seq), [1, 2, 3])
  assert.equal(spans[0].name, 'pf-scripted')
  assert.equal(spans[1].name, 'read_synthetic_transcript')
  assert.equal(spans[2].name, 'turn')
})

test('merges tool/call and tool/result into one span with a duration', () => {
  const spans = toSpans(events(), {startedAt: START})
  const tools = spans.filter(span => span.type === 'tool')
  assert.equal(tools.length, 1, 'a result closes the call instead of adding a second span')
  assert.equal(tools[0].duration_ms, 120)
  assert.equal(tools[0].status, 'ok')
  assert.equal('error_code' in tools[0], false)
})

test('propagates an error result as status/error_code without its message', () => {
  const spans = toSpans([
    {type: 'tool/call', at: START + 1, data: {id: 'x', name: 'read_review_transcript'}},
    {type: 'tool/result', at: START + 40, data: {id: 'x', message: {isError: true, content: [{type: 'text', text: 'SECRET-TOOL-BODY'}]},
      error: {code: 'TOOL_SCOPE_DENIED', message: 'SECRET-ERROR-MESSAGE'}}},
  ], {startedAt: START})
  assert.equal(spans.length, 1)
  assert.equal(spans[0].status, 'error')
  assert.equal(spans[0].error_code, 'TOOL_SCOPE_DENIED')
  const serialized = JSON.stringify(spans)
  assert.equal(serialized.includes('SECRET-TOOL-BODY'), false)
  assert.equal(serialized.includes('SECRET-ERROR-MESSAGE'), false)
})

test('a result without a matching call still produces one visible span', () => {
  const spans = toSpans([{type: 'tool/result', at: START + 5, data: {name: 'stray', message: {isError: true}}}], {startedAt: START})
  assert.equal(spans.length, 1)
  assert.equal(spans[0].type, 'tool')
  assert.equal(spans[0].name, 'stray')
  assert.equal(spans[0].status, 'error')
  assert.equal(spans[0].error_code, 'TOOL_ERROR')
})

test('not_executed spans retain a safe cause and link to the earlier blocker span', () => {
  const spans = toSpans([
    {type: 'request/header', at_ms: 0},
    {type: 'tool/call', at_ms: 1, data: {id: 'call-1', name: 'read'}},
    {type: 'tool/result', at_ms: 3, data: {id: 'call-1', error: {code: 'TOOL_FAILURE'}}},
    {type: 'tool/call', at_ms: 4, data: {id: 'call-2', name: 'read'}},
    {type: 'tool/result', at_ms: 5, data: {id: 'call-2', handler_executed: false,
      reason_code: 'CIRCUIT_OPEN', blocked_by: 'call-1'}},
    {type: 'tool/call', at_ms: 6, data: {id: 'call-3', status: 'NOT_EXECUTED', reason: 'USER_CANCELLED'}},
  ])
  assert.deepEqual(spans[2], {seq: 3, type: 'tool', name: 'read', at_ms: 4, status: 'not_executed',
    reason_code: 'CIRCUIT_OPEN', blocked_by: 'span-2', error_code: 'CIRCUIT_OPEN:call-1'})
  assert.equal(spans[3].reason_code, 'USER_CANCELLED')
})

test('not_executed cause fields reject arbitrary text, control characters, and oversized identifiers', () => {
  const markers = ['private body', 'private\n', 'x'.repeat(65)]
  for (const marker of markers) {
    const [span] = toSpans([{type: 'tool/result', data: {
      status: 'NOT_EXECUTED', reason: marker, blocked_by: marker,
    }}])
    assert.equal(span.reason_code, 'NOT_EXECUTED')
    assert.equal(span.error_code, 'NOT_EXECUTED')
    assert.equal('blocked_by' in span, false)
  }
  const id = 'x'.repeat(64)
  const [span] = toSpans([{type: 'gate/admission', data: {
    handler_executed: false, blocked_by: id, reason: 'OUT_OF_SCOPE',
  }}])
  assert.equal(span.status, 'not_executed')
  assert.equal(span.blocked_by, id)
  assert.equal(span.reason_code, 'OUT_OF_SCOPE')
  assert.equal(span.error_code.length, 64)
})

test('field allow-list: a body-carrying event never leaks text/content/prompt/transcript/message', () => {
  const spans = toSpans([{
    type: 'tool/result',
    at: START + 7,
    text: 'SECRET-EVENT-TEXT',
    content: 'SECRET-EVENT-CONTENT',
    prompt: 'SECRET-PROMPT',
    transcript: 'SECRET-TRANSCRIPT',
    data: {
      name: 'read_review_transcript',
      text: 'SECRET-DATA-TEXT',
      content: [{type: 'text', text: 'SECRET-DATA-CONTENT'}],
      prompt: 'SECRET-DATA-PROMPT',
      transcript: 'SECRET-DATA-TRANSCRIPT',
      message: {content: [{type: 'text', text: 'SECRET-MESSAGE-CONTENT'}]},
    },
  }], {startedAt: START})
  const serialized = JSON.stringify(spans)
  for (const marker of ['SECRET-EVENT-TEXT', 'SECRET-EVENT-CONTENT', 'SECRET-PROMPT', 'SECRET-TRANSCRIPT',
    'SECRET-DATA-TEXT', 'SECRET-DATA-CONTENT', 'SECRET-DATA-PROMPT', 'SECRET-DATA-TRANSCRIPT', 'SECRET-MESSAGE-CONTENT']) {
    assert.equal(serialized.includes(marker), false, `${marker} must not survive the allow-list`)
  }
  for (const key of ['"text"', '"content"', '"prompt"', '"transcript"', '"message"']) {
    assert.equal(serialized.includes(key), false, `${key} must not be a span field`)
  }
  assert.deepEqual(Object.keys(spans[0]).sort(), ['at_ms', 'name', 'seq', 'status', 'type'])
})

test('records model response bytes and nothing of the response body', () => {
  const spans = toSpans([{type: 'request/header', at: START, data: {model: 'pf-scripted', responseText: 'x'.repeat(321)}}], {startedAt: START})
  assert.equal(spans[0].bytes, 321)
  assert.equal(JSON.stringify(spans).includes('xxx'), false)
  // bytes belong to model spans only
  const tool = toSpans([{type: 'tool/call', at: START, data: {name: 'read', bytes: 999}}], {startedAt: START})
  assert.equal('bytes' in tool[0], false)
})

test('unknown event types are dropped instead of being copied through', () => {
  const spans = toSpans([{type: 'session/message', text: 'SECRET'}, {type: 'step/end'}, {type: 'tool/call', data: {name: 'ok'}}])
  assert.equal(spans.length, 1)
  assert.equal(spans[0].name, 'ok')
  assert.equal(JSON.stringify(spans).includes('SECRET'), false)
})

test('empty or malformed input yields an empty array', () => {
  assert.deepEqual(toSpans([], {startedAt: START}), [])
  assert.deepEqual(toSpans(null), [])
  assert.deepEqual(toSpans([null, 3, 'x']), [])
})

test('out-of-order events are sorted by at_ms and seq is renumbered', () => {
  const spans = toSpans([
    {type: 'turn/end', at: START + 30},
    {type: 'request/header', at: START + 10, data: {model: 'm'}},
    {type: 'tool/call', at: START + 20, data: {name: 'read'}},
  ], {startedAt: START})
  assert.deepEqual(spans.map(span => span.at_ms), [10, 20, 30])
  assert.deepEqual(spans.map(span => span.seq), [1, 2, 3])
  assert.deepEqual(spans.map(span => span.type), ['model', 'tool', 'turn'])
})

test('events without timestamps keep their original order at 0..n-1 ms', () => {
  const spans = toSpans([{type: 'request/header', data: {model: 'm'}}, {type: 'tool/call', data: {name: 'read'}}])
  assert.deepEqual(spans.map(span => span.at_ms), [0, 1])
})

test('writeTrace writes a meta line first and one line per span', () => {
  const dir = mkdtempSync(join(tmpdir(), 'pf-trace-test-'))
  try {
    const file = join(dir, 'trace.jsonl')
    const spans = toSpans(events(), {startedAt: START})
    const result = writeTrace(file, spans, {attemptId: 'attempt-1'})
    assert.equal(result.spans, 3)
    const lines = readFileSync(file, 'utf8').trim().split('\n')
    assert.equal(lines.length, 4)
    const meta = JSON.parse(lines[0])
    assert.deepEqual(meta, {kind: 'meta', attempt: 'attempt-1', schema: 1, spans: 3})
    assert.equal(JSON.parse(lines[1]).seq, 1)
  } finally {
    rmSync(dir, {recursive: true, force: true})
  }
})

test('writeTrace writes optional allow-listed scenario into meta and drops unsafe values', () => {
  const dir = mkdtempSync(join(tmpdir(), 'pf-trace-scenario-'))
  try {
    const file = join(dir, 'trace.jsonl')
    const spans = toSpans(events(), {startedAt: START})
    writeTrace(file, spans, {attemptId: 'attempt-2', scenario: 'interview-review'})
    const meta = JSON.parse(readFileSync(file, 'utf8').trim().split('\n')[0])
    assert.deepEqual(meta, {kind: 'meta', attempt: 'attempt-2', scenario: 'interview-review', schema: 1, spans: 3})

    for (const unsafe of ['private body', 'bad\nscenario', 'x'.repeat(65), '', 123, {nested: 'secret'}]) {
      writeTrace(file, spans, {attemptId: 'attempt-3', scenario: /** @type {any} */ (unsafe)})
      const raw = readFileSync(file, 'utf8')
      const parsed = JSON.parse(raw.trim().split('\n')[0])
      assert.equal('scenario' in parsed, false)
      assert.equal(raw.includes('private body'), false)
      assert.equal(raw.includes('secret'), false)
    }
  } finally {
    rmSync(dir, {recursive: true, force: true})
  }
})

test('writeTrace with an empty path creates nothing in its isolated directory', () => {
  const dir = mkdtempSync(join(tmpdir(), 'pf-trace-empty-'))
  try {
    const file = join(dir, 'trace.jsonl')
    assert.equal(writeTrace('', [{seq: 1}]), null)
    assert.equal(writeTrace(null, [{seq: 1}]), null)
    assert.equal(writeTrace(undefined, []), null)
    assert.equal(existsSync(file), false)
    assert.deepEqual(readdirSync(dir), [])
  } finally {
    rmSync(dir, {recursive: true, force: true})
  }
})
