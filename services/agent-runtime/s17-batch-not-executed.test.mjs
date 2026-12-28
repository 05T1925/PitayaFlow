import test from 'node:test'
import assert from 'node:assert/strict'
import { createToolCircuit, planToolBatch } from './tool-circuit.mjs'
import { toSpans } from './trace.mjs'
import { deliverBridgeResult } from './bridge.mjs'

test('a circuit stop returns NOT_EXECUTED for every unstarted item in input order', () => {
  const tracker = planToolBatch([
    { call_id: 'a', call_index: 0, tool_name: 'first' },
    { call_id: 'b', call_index: 1, tool_name: 'second' },
    { call_id: 'c', call_index: 2, tool_name: 'third' },
  ], { batchId: 'batch-1' })
  tracker.start(0)
  tracker.complete(0, { status: 'ERROR', code: 'TOOL_FAILURE' })
  const results = tracker.finalize('CIRCUIT_OPEN', 0)
  assert.deepEqual(results.map(item => item.status), ['ERROR', 'NOT_EXECUTED', 'NOT_EXECUTED'])
  assert.equal(results[1].handler_executed, false)
  assert.equal(results[2].blocked_by, 'a')
  assert.equal(results.length, tracker.plannedCount)
  assert.equal(results.filter(item => item.handler_executed === true).length, 1)
})

test('a blocked result is not paired as a successful timed span', () => {
  const spans = toSpans([
    { type: 'tool/call', at: 10, data: { id: 'call-2', name: 'read' } },
    { type: 'tool/result', at: 15, data: {
      id: 'call-2', name: 'read', status: 'NOT_EXECUTED', handler_executed: false,
      blocked_by: 'call-1', reason: 'CIRCUIT_OPEN',
    } },
  ])
  assert.equal(spans[0].status, 'not_executed')
  assert.equal(spans[0].duration_ms, undefined)
  assert.equal(spans[0].error_code, 'CIRCUIT_OPEN:call-1')
})

test('executed count matches actual handler calls after a circuit stop', async () => {
  const tracker = planToolBatch([
    { call_id: 'a', call_index: 0, tool_name: 'read' },
    { call_id: 'b', call_index: 1, tool_name: 'read' },
  ])
  const circuit = createToolCircuit({ maxConsecutiveFailures: 1 })
  let handlerCalls = 0
  const first = await circuit.dispatch('read', async () => {
    handlerCalls += 1
    tracker.start(0)
    throw new Error('first failure')
  })
  tracker.complete(0, { status: 'ERROR', code: 'TOOL_FAILURE' })
  const second = await circuit.dispatch('read', async () => {
    handlerCalls += 1
    tracker.start(1)
    return 'unexpected'
  })
  assert.equal(first.handler_executed, true)
  assert.equal(second.handler_executed, false)
  const results = tracker.finalize('CIRCUIT_OPEN', 0)
  assert.equal(handlerCalls, results.filter(item => item.handler_executed === true).length)
  assert.equal(handlerCalls, 1)
  assert.equal(results[1].status, 'NOT_EXECUTED')
})

test('an unmatched tool call is interrupted instead of successful', () => {
  const spans = toSpans([{ type: 'tool/call', at: 10, data: { id: 'call-1', name: 'read' } }])
  assert.equal(spans[0].status, 'interrupted')
  assert.equal(spans[0].error_code, 'TOOL_RESULT_MISSING')
})

test('a rejected bridge frame contains no draft body', async () => {
  const host = {
    stopIntent: null,
    close: async () => ({ tree_stop_confirmed: true, home_removed: true }),
  }
  const frame = await deliverBridgeResult(host, {
    provider: 'pf-scripted', model: 'pf-scripted', delivery_usable: false,
    draft: { answer: 'SECRET-CANDIDATE' }, validation: { usable: false, reason: 'invalid_draft_structure' },
    registered_tools: [], finish_reason: 'stop',
  }, { task_id: 't', run_id: 'r', attempt_id: 'a', execution_epoch: 1, review: false }, () => {})
  assert.equal(frame.delivery_usable, false)
  assert.equal(frame.draft, null)
  assert.equal(JSON.stringify(frame).includes('SECRET-CANDIDATE'), false)
})
