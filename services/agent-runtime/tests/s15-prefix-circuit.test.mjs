import test from 'node:test'
import assert from 'node:assert/strict'
import { createPrefixTracker } from '../context-policy.mjs'
import { createToolCircuit, TOOL_FAILURE_LIMIT_CODE } from '../tool-circuit.mjs'

test('stable prefix hash remains fixed while the dynamic tail changes', () => {
  const tracker = createPrefixTracker()
  const first = tracker.observe({
    lane: 'assistant',
    system: 'fixed system policy',
    tools: [{ name: 'read_units', parameters: { cursor: 'string' } }],
    messages: [{ role: 'user', content: 'first question' }],
  })
  const second = tracker.observe({
    lane: 'assistant',
    system: 'fixed system policy',
    tools: [{ name: 'read_units', parameters: { cursor: 'string' } }],
    messages: [{ role: 'user', content: 'second question with a different tail' }],
  })
  assert.equal(first.stable_prefix_hash, second.stable_prefix_hash)
  assert.equal(first.stable_prefix_bytes, second.stable_prefix_bytes)
  assert.notEqual(first.dynamic_tail_bytes, second.dynamic_tail_bytes)
})

test('tool schema change changes the stable prefix hash', () => {
  const tracker = createPrefixTracker()
  const first = tracker.observe({ system: 'fixed', tools: [{ name: 'read_units' }], messages: [] })
  const changed = tracker.observe({ system: 'fixed', tools: [{ name: 'read_units_v2' }], messages: [] })
  assert.notEqual(first.stable_prefix_hash, changed.stable_prefix_hash)
  assert.equal(changed.prefix_change_reason, 'TOOL_CHANGE')
})

test('restored circuit counts reject a new attempt immediately at the threshold', async () => {
  const circuit = createToolCircuit({
    maxConsecutiveFailures: 3,
    initialFailures: { failures: { read_units: 2 } },
  })
  let executed = false
  const result = await circuit.dispatch('read_units', () => {
    executed = true
    return 'should not execute'
  })
  assert.equal(result.admitted, true)
  assert.equal(executed, true)
  assert.equal(result.ok, true)

  const tripped = createToolCircuit({
    maxConsecutiveFailures: 3,
    initialFailures: { failures: { read_units: 3 } },
  })
  const blocked = await tripped.dispatch('read_units', () => 'unreachable')
  assert.equal(blocked.admitted, false)
  assert.equal(blocked.code, TOOL_FAILURE_LIMIT_CODE)
  assert.equal(blocked.consecutive_failures, 3)
  assert.equal(blocked.circuit_snapshot.failures.read_units, 3)
})
