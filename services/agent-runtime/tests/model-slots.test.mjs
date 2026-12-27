import test from 'node:test'
import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'
import {
  MODEL_SLOT_ERROR_CODES,
  ModelSlotError,
  loadModelSlots,
  resolveModelSlot,
  slotIdForMode,
} from '../model-slots.mjs'
import {
  FITTED_CAP_REASONS,
  USAGE_STATUS,
  computeFittedOutputCap,
  createModelBudget,
  isTruncatedFinishReason,
} from '../model-budget.mjs'
import {
  EVIDENCE_REFERENCE_PROJECTION,
  finalizeContent,
  projectContent,
  readProjectedResult,
} from '../tool-circuit.mjs'
import { createAttemptRuntimeSession } from '../runtime-metrics.mjs'
import { describeError } from '../error-envelope.mjs'
import { AttemptHost } from '../attempt-host.mjs'
import { deliverBridgeResult } from '../bridge.mjs'
import { parseDraft } from '../draft-parse.mjs'
import { reviewValidation } from '../review-diagnostics.mjs'
import { validateProtocol } from '../../../packages/contracts/s1-agent-protocol.mjs'

// ---------------------------------------------------------------------------
// 1. Model slots & pre-dispatch reasoning effort validation
// ---------------------------------------------------------------------------

test('model-slots contract declares all 6 business slots with primary/auxiliary separation', () => {
  const contract = loadModelSlots()
  assert.equal(contract.version, 'model-slots-v1')

  const expected = [
    ['interview-review', 'primary', 'high'],
    ['video-qa', 'primary', 'high'],
    ['comment-watch', 'auxiliary', 'off'],
    ['timeline-report', 'auxiliary', 'low'],
    ['session-title', 'auxiliary', 'off'],
    ['compaction', 'auxiliary', 'off'],
    ['course-notes', 'auxiliary', 'off'],
    ['review-follow-up', 'auxiliary', 'off'],
  ]

  for (const [slotId, tier, effort] of expected) {
    const resolved = resolveModelSlot(slotId)
    assert.equal(resolved.slot_id, slotId)
    assert.equal(resolved.tier, tier)
    assert.equal(resolved.reasoning_effort, effort)
    assert.ok(resolved.context_window > 0)
    assert.ok(resolved.configured_max_output_tokens > 0)
    assert.equal(resolved.override_source, 'default')
  }

  assert.equal(slotIdForMode('review'), 'interview-review')
  assert.equal(slotIdForMode('review-live'), 'interview-review')
  assert.equal(slotIdForMode('video-qa'), 'video-qa')
  assert.equal(slotIdForMode('video-qa-live'), 'video-qa')
  assert.equal(slotIdForMode('comment-watch'), 'comment-watch')
  assert.equal(slotIdForMode('timeline-report'), 'timeline-report')
  assert.equal(slotIdForMode('session-title'), 'session-title')
  assert.equal(slotIdForMode('compaction'), 'compaction')
})

test('resolveModelSlot supports primary/auxiliary/explicit overrides and rejects unsupported reasoning_effort pre-dispatch', () => {
  // Tier override: promote comment-watch to primary tier.
  const promoted = resolveModelSlot('comment-watch', {
    overrides: { 'comment-watch': 'primary' },
  })
  assert.equal(promoted.tier, 'primary')
  assert.equal(promoted.override_source, 'tier')
  assert.equal(promoted.reasoning_effort, 'off')

  // Tier model map override: point auxiliary to a dedicated fast model.
  const customCatalog = {
    'custom-fast/mini-lite': {
      provider: 'custom-fast',
      model: 'mini-lite',
      context_window: 32768,
      max_output_tokens: 2048,
      reasoning_efforts: ['off'],
    },
    'custom-deep/reason-pro': {
      provider: 'custom-deep',
      model: 'reason-pro',
      context_window: 131072,
      max_output_tokens: 8192,
      reasoning_efforts: ['low', 'medium', 'high'],
    },
  }
  const auxResolved = resolveModelSlot('session-title', {
    overrides: { auxiliary: { provider: 'custom-fast', model: 'mini-lite' } },
    catalog: customCatalog,
  })
  assert.equal(auxResolved.provider, 'custom-fast')
  assert.equal(auxResolved.model, 'mini-lite')
  assert.equal(auxResolved.reasoning_effort, 'off')

  // Explicit { provider, model } override.
  const explicit = resolveModelSlot('interview-review', {
    overrides: {
      'interview-review': { provider: 'custom-deep', model: 'reason-pro', reasoning_effort: 'high' },
    },
    catalog: customCatalog,
  })
  assert.equal(explicit.provider, 'custom-deep')
  assert.equal(explicit.model, 'reason-pro')
  assert.equal(explicit.reasoning_effort, 'high')
  assert.equal(explicit.override_source, 'explicit_model')

  // Pre-dispatch rejection: model only supports ['off'] but interview-review requires 'medium'.
  assert.throws(
    () => resolveModelSlot('interview-review', {
      overrides: { 'interview-review': { provider: 'custom-fast', model: 'mini-lite' } },
      catalog: customCatalog,
    }),
    err => {
      assert.ok(err instanceof ModelSlotError)
      assert.equal(err.code, MODEL_SLOT_ERROR_CODES.UNSUPPORTED_REASONING_EFFORT)
      assert.equal(describeError(err).classification, 'UNSUPPORTED_REASONING_EFFORT')
      return true
    },
  )

  // Pre-dispatch rejection: reasoner model does not support 'off' requested by compaction.
  assert.throws(
    () => resolveModelSlot('compaction', {
      overrides: { compaction: { provider: 'deepseek-official', model: 'deepseek-reasoner' } },
    }),
    err => err instanceof ModelSlotError && err.code === 'UNSUPPORTED_REASONING_EFFORT',
  )

  // Unknown slot rejected structurally.
  assert.throws(
    () => resolveModelSlot('non-existent-slot'),
    err => err instanceof ModelSlotError && err.code === MODEL_SLOT_ERROR_CODES.UNKNOWN_SLOT,
  )
})

// ---------------------------------------------------------------------------
// 2. Context-fitted output cap & truncation diagnostics
// ---------------------------------------------------------------------------

test('computeFittedOutputCap contracts cap for context window and budget headroom and records truncation', () => {
  // Ample context window -> unreduced.
  const ample = computeFittedOutputCap({
    contextWindow: 65536,
    estimatedInputTokens: 4000,
    reserveTokens: 512,
    configuredMaxOutput: 4096,
  })
  assert.deepEqual(ample, {
    fitted_max_output_tokens: 4096,
    configured_max_output: 4096,
    cap_reduced: false,
    reason: null,
  })

  // Tight context window -> reduced with CONTEXT_WINDOW_FIT.
  const windowTight = computeFittedOutputCap({
    contextWindow: 8192,
    estimatedInputTokens: 6200,
    reserveTokens: 512,
    configuredMaxOutput: 4096,
  })
  assert.deepEqual(windowTight, {
    fitted_max_output_tokens: 1480,
    configured_max_output: 4096,
    cap_reduced: true,
    reason: FITTED_CAP_REASONS.CONTEXT_WINDOW_FIT,
  })

  // Tight budget headroom inside model budget -> reduced with BUDGET_HEADROOM_FIT.
  const budget = createModelBudget({
    maxRequests: 4,
    maxTotalTokens: 3000,
    maxOutputTokens: 2000,
  })
  const r1 = budget.reserve(1000)
  budget.settle(r1, { prompt_tokens: 1800, completion_tokens: 600, cached_tokens: 900 })
  // Remaining total budget = 600 tokens, far tighter than context window headroom (50,000+).
  const budgetTight = budget.computeFittedOutputCap({
    contextWindow: 65536,
    estimatedInputTokens: 2400,
    reserveTokens: 512,
    configuredMaxOutput: 4096,
  })
  assert.equal(budgetTight.fitted_max_output_tokens, 600)
  assert.equal(budgetTight.configured_max_output, 4096)
  assert.equal(budgetTight.cap_reduced, true)
  assert.equal(budgetTight.reason, FITTED_CAP_REASONS.BUDGET_HEADROOM_FIT)

  // Truncated completion (finish_reason = 'length' or 'max_tokens') surfaces in snapshot().fitted_output_cap.
  assert.equal(isTruncatedFinishReason('length'), true)
  assert.equal(isTruncatedFinishReason('max_tokens'), true)
  assert.equal(isTruncatedFinishReason('max-tokens'), true)
  assert.equal(isTruncatedFinishReason('completed'), false)

  const r2 = budget.reserve(300)
  const snap = budget.settle(r2, { prompt_tokens: 100, completion_tokens: 200 }, { finishReason: 'max_tokens' })
  assert.equal(snap.truncated_replies, 1)
  assert.equal(snap.cached_tokens, 900)
  assert.equal(snap.fitted_output_cap.fitted_max_output_tokens, 600)
  assert.equal(snap.fitted_output_cap.cap_reduced, true)
  assert.equal(snap.fitted_output_cap.reason, 'BUDGET_HEADROOM_FIT')
  assert.equal(snap.fitted_output_cap.truncated, true)
  assert.equal(snap.fitted_output_cap.finish_reason, 'max_tokens')
})

// ---------------------------------------------------------------------------
// 3. Two-stage tool output pipeline (projectContent -> finalizeContent)
// ---------------------------------------------------------------------------

test('projectContent and finalizeContent preserve verbatim store data and truncate safely', () => {
  const store = new Map()
  const raw = '完整转写片段：我们在高并发链路中采用分片队列与幂等去重保障吞吐。'.repeat(30)
  const stage1 = projectContent(raw, {
    resultId: 'tool-big-1',
    toolName: 'read_review_transcript',
    byteThreshold: 256,
    store,
  })
  assert.equal(stage1.projected, true)
  assert.equal(stage1.reference.projection, EVIDENCE_REFERENCE_PROJECTION)
  assert.equal(stage1.reference.result_id, 'tool-big-1')

  // Lossless readback from store reconstructs exact original text.
  const page = readProjectedResult(store, 'tool-big-1', 0, raw.length)
  assert.equal(page.found, true)
  assert.equal(page.content, raw)

  // Stage 2 finalizes cleanly and enforces byte ceiling safely for multi-byte CJK text.
  const finalized = finalizeContent(stage1, { maxFinalBytes: 4096 })
  assert.equal(finalized.projected, true)
  assert.equal(finalized.truncated, false)
  assert.equal(JSON.parse(finalized.text).projection, EVIDENCE_REFERENCE_PROJECTION)

  const tight = finalizeContent('中文测试内容'.repeat(40), { maxFinalBytes: 32 })
  assert.equal(tight.truncated, true)
  assert.ok(tight.final_bytes <= 32)
  assert.ok(tight.text.endsWith('…'))
})

// ---------------------------------------------------------------------------
// 4. End-to-end runtime_metrics wiring + zero regression on bridge success frame
// ---------------------------------------------------------------------------

test('an inbox receipt, turn end and replayed messages cannot supply missing TTFT, usage or cache hits', () => {
  const session = createAttemptRuntimeSession({ mode: 'video-qa', provider: 'pf-scripted', model: 'pf-scripted',
    firstTokenTime: () => undefined })
  const metrics = session.collectRuntimeMetrics({ startedAt: 10_000, endedAt: 11_000, events: [
    { type: 'agent/inbox/spliced', at: 10_001 }, { type: 'step/start', at: 10_010 },
    { type: 'assistant/message', at: 10_200, data: { stream: [] } },
    { type: 'assistant/message', at: 10_450, data: { stream: [] } },
    { type: 'turn/end', at: 10_500 },
  ] })
  assert.equal(metrics.ttft_ms, null)
  assert.equal(metrics.usage_status, 'UNREPORTED')
  assert.equal(metrics.prefix_hit_ratio, null)
  assert.equal(metrics.fitted_output_cap, null)
  assert.equal(metrics.reasoning_effort, null)
  assert.equal(metrics.cap_reduced, null)
  assert.equal(metrics.projected_tool_results, null)
  assert.equal(metrics.tool_circuit_trips, null)
})

test('C05: model-slots aligns live.patch.yml delivery, separates enforced vs declared fields, and worker drops stale batch prompt', () => {
  const contract = loadModelSlots()
  const livePatch = readFileSync('packages/dsh-tools/live.patch.yml', 'utf8')
  const liveEffortMatch = /^\s*reasoningEffort:\s*(\w+)\s*$/m.exec(livePatch)
  assert.ok(liveEffortMatch, 'live.patch.yml must declare reasoningEffort explicitly')
  const liveEffort = liveEffortMatch[1]

  const policySnapshot = JSON.parse(readFileSync('packages/contracts/policy-snapshot.json', 'utf8'))
  const reviewSlot = resolveModelSlot('interview-review')
  const qaSlot = resolveModelSlot('video-qa')
  const watchSlot = resolveModelSlot('comment-watch')
  const compactionSlot = resolveModelSlot('compaction')

  // Live DSH slots match live.patch.yml effective reasoning effort and declare enforcement honestly.
  assert.equal(reviewSlot.delivery_enforced, true)
  assert.equal(reviewSlot.effective_reasoning_effort, liveEffort)
  assert.equal(reviewSlot.reasoning_effort, liveEffort)
  assert.deepEqual(reviewSlot.enforced_request_fields, ['reasoningEffort'])
  assert.ok(reviewSlot.declared_only_fields.includes('configured_max_output_tokens'))

  assert.equal(qaSlot.delivery_enforced, true)
  assert.equal(qaSlot.effective_reasoning_effort, liveEffort)
  assert.equal(qaSlot.reasoning_effort, liveEffort)
  assert.equal(qaSlot.configured_max_output_tokens, policySnapshot.videoQaExecution.max_output_tokens)
  assert.deepEqual(qaSlot.enforced_request_fields, ['reasoningEffort', 'maxTokens'])

  // comment-watch enforces max_tokens via CommentWatchDraftGateway; unwired auxiliary slots are declared-only.
  assert.equal(watchSlot.delivery_enforced, true)
  assert.equal(watchSlot.effective_reasoning_effort, null)
  assert.deepEqual(watchSlot.enforced_request_fields, ['max_tokens'])

  assert.equal(compactionSlot.delivery_enforced, false)
  assert.equal(compactionSlot.effective_reasoning_effort, null)
  assert.deepEqual(compactionSlot.enforced_request_fields, [])
  assert.ok(contract.slots['timeline-report'].delivery_enforced === false)
  assert.ok(contract.slots['session-title'].delivery_enforced === false)

  // Runtime metrics must reflect observed audit/request cap contractions instead of hardcoded false/0.
  const qaSession = createAttemptRuntimeSession({
    mode: 'video-qa',
    scenarioId: 'video-qa',
    provider: 'pf-scripted',
    model: 'pf-scripted',
    firstTokenTime: () => undefined,
  })
  const reducedMetrics = qaSession.collectRuntimeMetrics({
    startedAt: 1000,
    endedAt: 2000,
    events: [
      { type: 'request/header', at: 1010, data: { header: { config: { maxTokens: 600, reasoningEffort: 'off' } } } },
    ],
    audit: { tool_circuit_trips: 2, projected_tool_results: 3 },
  })
  assert.equal(reducedMetrics.fitted_output_cap, 600)
  assert.equal(reducedMetrics.cap_reduced, true)
  assert.equal(reducedMetrics.tool_circuit_trips, 2)
  assert.equal(reducedMetrics.projected_tool_results, 3)

  const unreducedMetrics = qaSession.collectRuntimeMetrics({
    startedAt: 1000,
    endedAt: 2000,
    events: [
      { type: 'request/header', at: 1010, data: { header: { config: { maxTokens: 1200, reasoningEffort: 'off' } } } },
    ],
    audit: { tool_circuit_trips: 0 },
  })
  assert.equal(unreducedMetrics.cap_reduced, false)
  assert.equal(unreducedMetrics.projected_tool_results, null)

  // Stale 4-group batching prompt must be removed from attempt-worker.mjs.
  const workerSource = readFileSync('services/agent-runtime/attempt-worker.mjs', 'utf8')
  assert.equal(workerSource.includes('one batch of at most 4 outline groups'), false)
  assert.equal(workerSource.includes('After all batches'), false)
  assert.match(workerSource, /complete question review draft.*one JSON object/i)
})

test('attempt runtime session collects sanitized runtime_metrics and bridge forwards it without altering existing fields', async () => {
  const SECRET = 'PF_SECRET_TRANSCRIPT_MARKER_8842'
  const session = createAttemptRuntimeSession({
    mode: 'review',
    scenarioId: 'interview-review',
    provider: 'pf-scripted',
    model: 'pf-scripted',
    firstTokenTime: stream => stream.length ? 10_420 : undefined,
  })

  const baseDraft = JSON.parse(readFileSync('packages/contracts/practice-review-cases.json', 'utf8')).draft
  const replyText = JSON.stringify(baseDraft)
  const toolText = JSON.stringify({
    truncated: false,
    outline: {
      revision: 1,
      groups: baseDraft.questions.map((q, i) => ({
        id: `g-${i + 1}`,
        question_ids: q.question_refs.map(ref => ref.segment_id),
        answer_ids: [],
      })),
    },
    segments: [{ id: 'seg-1', text: SECRET }],
  })

  const events = [
    { type: 'agent/inbox/spliced', at: 10_001 },
    { type: 'request/header', at: 10_002, data: { header: { config: { model: 'pf-scripted', reasoningEffort: 'off', maxTokens: 3072 } } } },
    { type: 'step/start', at: 10_010 },
    { type: 'tool/call', at: 10_100, data: { id: 'c1', name: 'read_review_transcript' } },
    { type: 'tool/result', at: 10_300, data: { id: 'c1', name: 'read_review_transcript', message: { isError: false, content: [{ type: 'text', text: toolText }] } } },
    {
      type: 'assistant/message',
      at: 10_420,
      data: {
        stream: [{ type: 'text-chunks', time0: 10_420, dt: [], texts: [SECRET] }],
        usage: { inputTokens: 100, outputTokens: 200, totalTokens: 1400, cacheReadTokens: 900, cacheWriteTokens: 200 },
        message: { content: [{ type: 'text', text: `${SECRET} intermediate` }] },
      },
    },
    { type: 'step/start', at: 10_900 },
    {
      type: 'assistant/message',
      at: 11_850,
      data: {
        usage: { inputTokens: 900, outputTokens: 480, totalTokens: 1680, cacheReadTokens: 300 },
        message: { content: [{ type: 'text', text: replyText }] },
      },
    },
    { type: 'turn/end', at: 11_850, data: { reason: { type: 'completed' } } },
  ]

  const runtimeMetrics = session.collectRuntimeMetrics({
    events,
    taskPromptBytes: 600,
    audit: { tool_circuit_trips: 0, projected_tool_results: 0 },
    startedAt: 10_000,
    endedAt: 11_850,
  })

  assert.equal(runtimeMetrics.model_slot, 'interview-review')
  assert.equal(runtimeMetrics.slot_tier, 'primary')
  assert.equal(runtimeMetrics.reasoning_effort, 'off')
  assert.equal(runtimeMetrics.ttft_ms, 420)
  assert.equal(runtimeMetrics.total_ms, 1850)
  assert.equal(runtimeMetrics.input_tokens, 2400)
  assert.equal(runtimeMetrics.output_tokens, 680)
  assert.equal(runtimeMetrics.cached_tokens, 1200)
  assert.equal(runtimeMetrics.prefix_hit_ratio, 0.5)
  assert.equal(runtimeMetrics.usage_status, USAGE_STATUS.REPORTED)
  assert.equal(runtimeMetrics.fitted_output_cap, 3072)
  // interview-review does not enforce maxTokens on the wire, so a single request cap has no verified contraction.
  assert.equal(runtimeMetrics.cap_reduced, null)
  assert.equal(runtimeMetrics.tool_circuit_trips, 0)
  assert.equal(runtimeMetrics.projected_tool_results, 0)
  assert.equal(runtimeMetrics.context_breakdown.task, 150)
  assert.equal(runtimeMetrics.context_breakdown.tool_results, Math.ceil(Buffer.byteLength(toolText) / 4))
  // Strict privacy invariant: zero raw text leaked into runtime_metrics.
  assert.equal(JSON.stringify(runtimeMetrics).includes(SECRET), false)

  // Verify bridge forwards runtime_metrics losslessly while preserving every pre-batch field.
  const policy = {
    version: 'review-execution-1',
    request_scope: 'agent/request',
    max_model_requests: 6,
    max_tool_calls: 12,
    output_limit_bytes: 2_000_000,
    deadline_ms: 60000,
  }
  const spec = {
    task_id: 'task-w2',
    run_id: 'run-w2',
    attempt_id: 'att-w2',
    execution_epoch: 1,
    review: true,
    bridge_url: 'http://127.0.0.1:1',
    policy_hash: 'hash-w2',
    case_id: 'media-w2',
    owner_id: '7',
    grant_token: 'synthetic-only',
  }
  const parsed = parseDraft(replyText)
  const validation = reviewValidation({
    parsed,
    replyBytes: Buffer.byteLength(replyText, 'utf8'),
    toolCalls: 1,
    modelCalls: 2,
    lastToolText: toolText,
  })
  const workerFrame = {
    type: 'result',
    provider: 'pf-scripted',
    model: 'pf-scripted',
    response_model: 'unrecorded',
    usage: { input: 2400, output: 680, total: 3080 },
    request_audit: { version: policy.version, mounted: true, limit: 6, admitted: 2, denied: 0, reason: 'none' },
    runtime_metrics: runtimeMetrics,
    draft: parsed.draft,
    validation,
    finish_reason: 'completed',
    tool_results: [],
    model_calls: 2,
    tool_calls: 1,
    output_bytes: Buffer.byteLength(replyText, 'utf8'),
    registered_tools: ['read_review_transcript'],
  }

  const host = Object.create(AttemptHost.prototype)
  Object.assign(host, {
    state: 'running',
    stopIntent: null,
    spec: { executionPolicy: policy },
    limits: { outputLimitBytes: policy.output_limit_bytes },
    sendCommand: () => null,
    waitFor: async () => workerFrame,
    close: async () => ({ tree_stop_confirmed: true, home_removed: true }),
  })
  const result = await host.run()
  const frame = await deliverBridgeResult(host, result, spec, () => {}, async () => new Response('{}', { status: 200 }))

  assert.equal(validateProtocol('bridge_result', frame), true)
  assert.equal(frame.delivery_usable, true)
  assert.equal(frame.delivery_reason, 'accepted')
  assert.deepEqual(frame.runtime_metrics, runtimeMetrics)
  assert.deepEqual(frame.execution.runtime_metrics, runtimeMetrics)
  assert.equal(frame.execution.policy_hash, 'hash-w2')
  assert.equal(frame.execution.requests_admitted, 2)
  assert.equal(frame.execution.requests_denied, 0)
  assert.equal(frame.execution.tool_calls, 1)
  assert.deepEqual(frame.draft, baseDraft)
  assert.equal(frame.validation.usable, true)
  assert.equal(frame.finish_reason, 'completed')
  assert.equal(frame.terminal_error_kind, 'none')
})
