import test from 'node:test'
import assert from 'node:assert/strict'
import { sanitizeBridgeErrorMessage } from '../bridge.mjs'
import { AttemptHost } from '../attempt-host.mjs'

test('sanitizeBridgeErrorMessage redacts URLs, bearer tokens, and API keys from bridge stderr', () => {
  const syntheticKey = ['sk', '1234567890abcdefghijklmnop'].join('-')
  const raw = `POST https://api.example.com/v1/chat/completions?api_key=secret123 failed: Authorization Bearer eyJhbGciOiJIUzI1NiJ9 ${syntheticKey}\nsecond line`
  const safe = sanitizeBridgeErrorMessage(raw)
  assert.ok(!safe.includes('https://api.example.com'))
  assert.ok(!safe.includes('secret123'))
  assert.ok(!safe.includes('eyJhbGciOiJIUzI1NiJ9'))
  assert.ok(!safe.includes(syntheticKey.slice(0, 12)))
  assert.ok(!safe.includes('\n'))
  assert.ok(safe.includes('[REDACTED_URL]'))
  assert.ok(safe.includes('[REDACTED]'))
  assert.ok(safe.includes('[REDACTED_KEY]'))
})

test('AttemptHost timingSummary aligns budget with 120s / 4 model calls / 12 tool calls contract', async () => {
  const host = new AttemptHost({
    dshSource: '/tmp/unused-dsh',
    ownerId: 'u1',
    caseId: 'c1',
    mode: 'review',
    maxModelCalls: 4,
    maxToolCalls: 12,
  })
  try {
    host.result = { model_calls: 4, tool_calls: 10 }
    const summary = host.timingSummary()
    assert.equal(summary.budget.total_ms, 120000)
    assert.equal(summary.budget.model_calls, 4)
    assert.equal(summary.budget.tool_calls, 12)
    assert.deepEqual(summary.over_budget, [])

    host.result = { model_calls: 5, tool_calls: 13 }
    const over = host.timingSummary()
    assert.ok(over.over_budget.includes('model_calls'))
    assert.ok(over.over_budget.includes('tool_calls'))
  } finally {
    await host.close()
  }
})
