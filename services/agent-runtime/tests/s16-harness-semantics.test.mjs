import test from 'node:test'
import assert from 'node:assert/strict'
import {
  createToolCircuit,
  FAILURE_CLASSES,
  PARAM_CORRECTION_EXHAUSTED_CODE,
  TOOL_FAILURE_LIMIT_CODE,
} from '../tool-circuit.mjs'

test('parameter corrections never increment the execution circuit', async () => {
  const circuit = createToolCircuit({ maxConsecutiveFailures: 2, maxParamCorrections: 2 })
  const first = await circuit.dispatch('read_units', () => ({ ok: false, code: 'PARAM_SCHEMA_INVALID' }))
  const second = await circuit.dispatch('read_units', () => {
    throw Object.assign(new Error('missing required field'), { code: 'MISSING_PARAMETER' })
  })
  assert.equal(first.failure_class, FAILURE_CLASSES.PARAM_CORRECTION)
  assert.equal(first.consecutive_failures, 0)
  assert.equal(second.code, PARAM_CORRECTION_EXHAUSTED_CODE)
  assert.equal(second.consecutive_failures, 0)
  assert.equal(circuit.isTripped('read_units'), false)
})

test('execution failures trip while policy denial and cancellation stay outside the circuit', async () => {
  const circuit = createToolCircuit({ maxConsecutiveFailures: 2 })
  const denial = await circuit.dispatch('read_units', () => ({ ok: false, code: 'POLICY_SCOPE_DENIED' }))
  const cancelled = await circuit.dispatch('read_units', () => {
    throw Object.assign(new Error('client stopped'), { code: 'CANCELLED' })
  })
  assert.equal(denial.failure_class, FAILURE_CLASSES.POLICY_DENIAL)
  assert.equal(cancelled.failure_class, FAILURE_CLASSES.CANCELLED)
  assert.equal(circuit.failuresOf('read_units'), 0)
  await circuit.dispatch('read_units', () => { throw new Error('bridge timeout') })
  const tripped = await circuit.dispatch('read_units', () => { throw new Error('bridge timeout') })
  assert.equal(tripped.failure_class, FAILURE_CLASSES.EXECUTION_FAILURE)
  assert.equal(tripped.tripped, true)
  const refused = await circuit.dispatch('read_units', () => 'unreachable')
  assert.equal(refused.code, TOOL_FAILURE_LIMIT_CODE)
})

test('older event sequences cannot overwrite a newer state', async () => {
  const circuit = createToolCircuit({ maxConsecutiveFailures: 3, batchId: 'batch-1', attemptId: 'attempt-1' })
  const current = await circuit.dispatch('read_units', () => { throw new Error('first') }, { event_seq: 4 })
  assert.equal(current.circuit_snapshot.event_seq, 4)
  const stale = await circuit.dispatch('read_units', () => { throw new Error('old') }, { event_seq: 3 })
  assert.equal(stale.failure_class, 'STALE_EVENT')
  assert.equal(stale.circuit_snapshot.event_seq, 4)
  assert.equal(circuit.failuresOf('read_units'), 1)
  assert.equal(stale.circuit_snapshot.batch_id, 'batch-1')
  assert.equal(stale.circuit_snapshot.attempt_id, 'attempt-1')
})

test('snapshots carry monotonic metadata and correction state', async () => {
  const circuit = createToolCircuit({ maxConsecutiveFailures: 3, batchId: 7, attemptId: 'attempt-7' })
  const result = await circuit.dispatch('read_units', () => ({ ok: false, code: 'TYPE_ERROR' }))
  assert.equal(result.circuit_snapshot.batch_id, 7)
  assert.equal(result.circuit_snapshot.attempt_id, 'attempt-7')
  assert.equal(result.circuit_snapshot.event_seq, 1)
  assert.equal(result.circuit_snapshot.failure_class, FAILURE_CLASSES.PARAM_CORRECTION)
  assert.equal(result.circuit_snapshot.param_correction_count, 1)
})
