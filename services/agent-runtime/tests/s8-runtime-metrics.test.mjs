import test from 'node:test'
import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'
import { createAttemptRuntimeSession } from '../runtime-metrics.mjs'

test('runtime-metrics emits genuine null token counts when usage is UNREPORTED', () => {
  const session = createAttemptRuntimeSession({
    mode: 'review',
    scenarioId: 'interview-review',
    provider: 'pf-scripted',
    model: 'pf-scripted',
    firstTokenTime: () => undefined,
  })
  const metrics = session.collectRuntimeMetrics({
    startedAt: 1000,
    endedAt: 1650,
    events: [
      { type: 'assistant/message', at: 1500, data: { stream: [] } },
    ],
  })
  assert.equal(metrics.usage_status, 'UNREPORTED')
  assert.equal(metrics.input_tokens, null)
  assert.equal(metrics.output_tokens, null)
  assert.equal(metrics.cached_tokens, null)
  assert.equal(metrics.prefix_hit_ratio, null)
  assert.equal(metrics.ttft_ms, null)
  assert.equal(metrics.total_ms, 650)
  assert.equal(metrics.cap_reduced, null)
})

test('attempt-host and attempt-worker forward PF_MODEL_TEMPERATURE, PF_TOOL_CIRCUIT_THRESHOLD and DSH_CONTEXT_WINDOW', () => {
  const hostSrc = readFileSync('services/agent-runtime/attempt-host.mjs', 'utf8')
  const workerSrc = readFileSync('services/agent-runtime/attempt-worker.mjs', 'utf8')

  assert.match(hostSrc, /this\.modeInfo\.live\s*&&\s*process\.env\.PF_MODEL_TEMPERATURE/)
  assert.match(hostSrc, /process\.env\.PF_TOOL_CIRCUIT_THRESHOLD/)
  assert.match(hostSrc, /process\.env\.DSH_CONTEXT_WINDOW/)
  assert.match(workerSrc, /PF_TOOL_CIRCUIT_THRESHOLD/)
  assert.match(workerSrc, /DSH_CONTEXT_WINDOW/)
  assert.match(workerSrc, /PF_MODEL_TEMPERATURE/)
})
