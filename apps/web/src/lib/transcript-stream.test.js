import {expect, test, vi} from 'vitest'
import {STREAM_RETRY_CAP_MS, followTranscriptEvents, streamRetryDelay} from './transcript-stream.js'

// PF-LV-M1 C2 (M10, rules): 401 hands over and stops, 404 stops, 503 backs off with a 15 s cap.

const stream = text => new ReadableStream({start(controller) { controller.enqueue(new TextEncoder().encode(text)); controller.close() }})
const refused = status => ({ok: false, status, text: async () => JSON.stringify({status, code: `HTTP_${status}`})})
const terminal = `data:${JSON.stringify({seq: 1, kind: 'partial_segment', payload: {id: 's1'}})}\n\ndata:{"status":"SUCCEEDED"}\n\n`

function harness(responses) {
  const opened = [], slept = [], errors = [], unauthorized = [], events = []
  let live = true
  const run = followTranscriptEvents({
    open: async cursor => { opened.push(cursor); const next = responses.shift(); if (next instanceof Error) throw next; return next },
    isCurrent: () => live,
    onEvent: event => events.push(event),
    onError: failure => errors.push(failure),
    onUnauthorized: failure => unauthorized.push(failure),
    sleep: async ms => { slept.push(ms); if (!responses.length) live = false },
    random: () => 1,
  })
  return {run, opened, slept, errors, unauthorized, events}
}

test('m10 a 401 hands the failure to the session handler and stops at once', async () => {
  const h = harness([refused(401)])
  expect(await h.run).toBe('unauthorized')
  expect(h.opened).toHaveLength(1)
  expect(h.unauthorized[0].status).toBe(401)
  expect(h.slept).toEqual([])
})

test('m10 a 404 or 403 shows readable text once and stops', async () => {
  for (const status of [404, 403, 409]) {
    const h = harness([refused(status)])
    expect(await h.run).toBe('refused')
    expect(h.opened).toHaveLength(1)
    expect(h.slept).toEqual([])
    expect(h.errors[0].message).toMatch(/[\u4e00-\u9fff]/)
    expect(h.errors[0].message).not.toContain('增量事件')
  }
})

test('m10 a 503 retries with doubling delays capped at 15 s, then reads to the terminal frame', async () => {
  const failures = Array.from({length: 7}, () => refused(503))
  const h = harness([...failures, new TypeError('network down'), {ok: true, status: 200, body: stream(terminal)}])
  expect(await h.run).toBe('terminal')
  expect(h.slept).toEqual([750, 1500, 3000, 6000, 12000, 15000, 15000, 15000])
  expect(Math.max(...h.slept)).toBeLessThanOrEqual(STREAM_RETRY_CAP_MS)
  expect(h.events.map(event => event.payload.id)).toEqual(['s1'])
  expect(h.opened).toHaveLength(9)
})

test('jitter keeps every delay between half the ceiling and the ceiling', () => {
  expect(streamRetryDelay(0, () => 0)).toBe(375)
  expect(streamRetryDelay(0, () => 1)).toBe(750)
  for (let attempt = 0; attempt < 12; attempt++) {
    const delay = streamRetryDelay(attempt)
    expect(delay).toBeGreaterThanOrEqual(Math.min(15000, 750 * 2 ** attempt) / 2)
    expect(delay).toBeLessThanOrEqual(15000)
  }
})

test('a stopped stream does not report or retry', async () => {
  let live = true
  const onError = vi.fn()
  const result = await followTranscriptEvents({
    open: async () => { live = false; const error = new Error('aborted'); error.name = 'AbortError'; throw error },
    isCurrent: () => live, onEvent: vi.fn(), onError, onUnauthorized: vi.fn(), sleep: vi.fn(),
  })
  expect(result).toBe('stopped')
  expect(onError).not.toHaveBeenCalled()
})
