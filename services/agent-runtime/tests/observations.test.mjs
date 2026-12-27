import assert from 'node:assert/strict'
import test from 'node:test'
import { collectRunObservations } from '../observations.mjs'

test('aggregates authoritative per-message usage without treating request model as response model', () => {
  const events = [
    { type: 'assistant/message', data: { model: 'configured-model', usage: {
      inputTokens: 7, outputTokens: 3, totalTokens: 14, cacheReadTokens: 4,
    }, stream: [{ chunk: { usage: { inputTokens: 11, outputTokens: 3, totalTokens: 14 } } }] } },
    { type: 'assistant/message', data: { message: { source: { model: 'configured-model', replayState: { response: { model: 'configured-model' } } } }, usage: {
      inputTokens: 17, outputTokens: 5, totalTokens: 22,
    } } },
  ]

  assert.deepEqual(collectRunObservations(events), {
    response_model: 'unrecorded',
    usage: { input: 28, output: 8, total: 36 },
  })
})

test('DSH input, cache reads and cache writes are disjoint and invalid totals are omitted', () => {
  const usage = { inputTokens: 100, cacheReadTokens: 900, cacheWriteTokens: 20, outputTokens: 10, totalTokens: 1030 }
  const events = [{ type: 'assistant/message', data: { usage } }]
  assert.deepEqual(collectRunObservations(events).usage, { input: 1020, output: 10, total: 1030 })
  usage.totalTokens = 110
  assert.equal(collectRunObservations(events).usage, undefined)
})

test('keeps response model unrecorded when events contain only request or replay model identifiers', () => {
  const events = [{ type: 'assistant/message', data: {
    model: 'configured-model',
    message: { source: { model: 'configured-model', replayState: { response: { model: 'configured-model' } } } },
  } }]

  assert.deepEqual(collectRunObservations(events), { response_model: 'unrecorded' })
})
