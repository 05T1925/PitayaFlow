import test from 'node:test'
import assert from 'node:assert/strict'
import { BUDGET_ERROR_CODES, BudgetExceededError, USAGE_STATUS, createModelBudget } from '../model-budget.mjs'
import {
  EVIDENCE_REFERENCE_PROJECTION,
  TOOL_FAILURE_LIMIT_CODE,
  createToolCircuit,
  projectToolResults,
  readProjectedResult,
} from '../tool-circuit.mjs'
import {
  DEPENDENCY_TYPES,
  PREFIX_CHANGE_REASONS,
  createPrefixTracker,
  planResponse,
  selectContextTurns,
} from '../context-policy.mjs'

// ---------------------------------------------------------------------------
// 1. model-budget.mjs
// ---------------------------------------------------------------------------

test('model budget reserves atomically, bills empty replies when usage is reported, and computes cost', () => {
  const budget = createModelBudget({
    maxRequests: 3,
    maxInputTokens: 2000,
    maxOutputTokens: 1000,
    maxTotalTokens: 2500,
    pricePer1kInput: 0.002,
    pricePer1kOutput: 0.006,
  })

  const r1 = budget.reserve({ inputTokens: 600, outputTokens: 200 })
  assert.equal(budget.snapshot().requests, 1)
  assert.equal(budget.snapshot().reserved_tokens, 800)

  const after1 = budget.settle(r1, { prompt_tokens: 500, completion_tokens: 100 }, { emptyReply: false })
  assert.equal(after1.input_tokens, 500)
  assert.equal(after1.output_tokens, 100)
  assert.equal(after1.reserved_tokens, 0)
  assert.equal(after1.empty_billed_replies, 0)
  assert.equal(after1.usage_status, USAGE_STATUS.REPORTED)
  assert.equal(after1.estimated_cost, 0.0016)

  // Empty reply that still carried provider usage MUST be billed and tracked.
  const r2 = budget.reserve(400)
  const after2 = budget.settle(r2, { prompt_tokens: 350, completion_tokens: 0 }, { emptyReply: true })
  assert.equal(after2.requests, 2)
  assert.equal(after2.input_tokens, 850)
  assert.equal(after2.output_tokens, 100)
  assert.equal(after2.empty_billed_replies, 1)
  assert.equal(after2.usage_status, USAGE_STATUS.REPORTED)
  assert.equal(after2.estimated_cost, 0.0023)

  // Double-settle must fail loudly instead of corrupting the ledger.
  assert.throws(() => budget.settle(r2, { prompt_tokens: 10, completion_tokens: 5 }))
})

test('model budget retains reservation when usage is omitted and marks PARTIAL / UNREPORTED', () => {
  const budget = createModelBudget({
    maxRequests: 4,
    maxTotalTokens: 1000,
  })

  const r1 = budget.reserve(450)
  const snap1 = budget.settle(r1, null)
  assert.equal(snap1.reserved_tokens, 450, 'unconfirmed reservation must not be refunded')
  assert.equal(snap1.unconfirmed_receipts, 1)
  assert.equal(snap1.usage_status, USAGE_STATUS.UNREPORTED)
  assert.equal(snap1.remaining_tokens, 550)

  const r2 = budget.reserve(300)
  const snap2 = budget.settle(r2, { input_tokens: 200, output_tokens: 50 })
  assert.equal(snap2.reserved_tokens, 450)
  assert.equal(snap2.input_tokens, 200)
  assert.equal(snap2.output_tokens, 50)
  assert.equal(snap2.unconfirmed_receipts, 1)
  assert.equal(snap2.usage_status, USAGE_STATUS.PARTIAL)
  assert.equal(snap2.remaining_tokens, 300)

  // Dynamic output token convergence honors remaining budget.
  assert.equal(budget.recommendedMaxOutputTokens(1000), 300)
  assert.equal(budget.recommendedMaxOutputTokens(120), 120)

  // Reserving more than remaining 300 fails before incrementing requests.
  assert.throws(
    () => budget.reserve(301),
    err => err instanceof BudgetExceededError && err.code === BUDGET_ERROR_CODES.TOKEN_LIMIT,
  )
  assert.equal(budget.snapshot().requests, 2)
})

test('model budget enforces request limit, deadline clock, and retry headroom', () => {
  let nowMs = 10_000
  const budget = createModelBudget({
    maxRequests: 2,
    maxTotalTokens: 500,
    deadlineMs: 5000,
    now: () => nowMs,
  })

  assert.equal(budget.canRetryWithHeadroom(), true)
  const r1 = budget.reserve(100)
  budget.settle(r1, { prompt_tokens: 80, completion_tokens: 20 })
  assert.equal(budget.canRetryWithHeadroom(), true)

  const r2 = budget.reserve(100)
  budget.settle(r2, { prompt_tokens: 80, completion_tokens: 20 })
  assert.equal(budget.canRetryWithHeadroom(), false)
  assert.throws(
    () => budget.reserve(50),
    err => err instanceof BudgetExceededError && err.code === BUDGET_ERROR_CODES.REQUEST_LIMIT,
  )

  // Deadline expiry blocks before I/O.
  const timed = createModelBudget({ maxRequests: 5, maxTotalTokens: 1000, deadlineMs: 2000, now: () => nowMs })
  assert.equal(timed.canRetryWithHeadroom(1, 500), true)
  nowMs += 2000
  assert.equal(timed.canRetryWithHeadroom(), false)
  assert.throws(
    () => timed.reserve(10),
    err => err instanceof BudgetExceededError && err.code === BUDGET_ERROR_CODES.DEADLINE,
  )
  assert.equal(timed.snapshot().requests, 0)
  assert.equal(timed.snapshot().deadline_exceeded, true)
})

// ---------------------------------------------------------------------------
// 2. tool-circuit.mjs
// ---------------------------------------------------------------------------

test('tool circuit trips after maxConsecutiveFailures, refuses dispatch without executing handler, and resets on success', async () => {
  const circuit = createToolCircuit({ maxConsecutiveFailures: 3 })
  let calls = 0

  // Two failures then one success must reset consecutive counter.
  await circuit.dispatch('search_segments', () => { calls++; throw new Error('timeout') })
  await circuit.dispatch('search_segments', () => { calls++; return { isError: true, text: 'busy' } })
  assert.equal(circuit.failuresOf('search_segments'), 2)

  const ok = await circuit.dispatch('search_segments', () => { calls++; return { items: [1] } })
  assert.equal(ok.admitted, true)
  if (ok.admitted) assert.equal(ok.ok, true)
  assert.equal(circuit.failuresOf('search_segments'), 0)

  // Three consecutive failures trip the circuit.
  for (let i = 0; i < 3; i++) {
    const failed = await circuit.dispatch('search_segments', () => { calls++; throw new Error(`fail-${i}`) })
    assert.equal(failed.admitted, true)
    if (failed.admitted) {
      assert.equal(failed.handler_executed, true)
      assert.equal(failed.ok, false)
    }
  }
  assert.equal(circuit.isTripped('search_segments'), true)

  const beforeRefusal = calls
  const refused = await circuit.dispatch('search_segments', () => { calls++; return { items: [] } })
  assert.equal(refused.admitted, false)
  if (!refused.admitted) {
    assert.equal(refused.code, TOOL_FAILURE_LIMIT_CODE)
    assert.equal(refused.handler_executed, false)
  }
  assert.equal(calls, beforeRefusal, 'handler must never execute after circuit trips')

  // Independent tool remains unaffected.
  const other = await circuit.dispatch('read_outline', () => ({ ok: true }))
  assert.equal(other.admitted, true)
  if (other.admitted) assert.equal(other.ok, true)

  // Resumed circuit retains tripped state from snapshot.
  const resumed = createToolCircuit({
    maxConsecutiveFailures: 3,
    initialFailures: circuit.snapshot().failures,
  })
  const resumedRefusal = await resumed.dispatch('search_segments', () => ({ ok: true }))
  assert.equal(resumedRefusal.admitted, false)
  if (!resumedRefusal.admitted) {
    assert.equal(resumedRefusal.code, TOOL_FAILURE_LIMIT_CODE)
    assert.equal(resumedRefusal.handler_executed, false)
  }
})

test('tool circuit accumulates failures across parallel calls', async () => {
  const circuit = createToolCircuit({ maxConsecutiveFailures: 2 })
  await Promise.all([
    circuit.dispatch('fetch_ocr', async () => { throw new Error('e1') }),
    circuit.dispatch('fetch_ocr', async () => ({ is_error: true })),
  ])
  assert.equal(circuit.failuresOf('fetch_ocr'), 2)
  assert.equal(circuit.isTripped('fetch_ocr'), true)
  const blocked = await circuit.dispatch('fetch_ocr', () => ({ ok: true }))
  assert.equal(blocked.admitted, false)
  if (!blocked.admitted) {
    assert.equal(blocked.code, TOOL_FAILURE_LIMIT_CODE)
    assert.equal(blocked.handler_executed, false)
  }
})

test('projectToolResults keeps recent results intact, projects large older results losslessly, and supports paginated readback', () => {
  const bigChineseText = '分段证据内容：系统在高峰期稳定处理三百次每秒请求。'.repeat(40)
  const originals = [
    { result_id: 'res-old-big', tool_name: 'read_transcript', content: bigChineseText },
    { result_id: 'res-old-small', tool_name: 'read_outline', content: '短内容不压缩' },
    { result_id: 'res-recent-1', tool_name: 'read_transcript', content: '最近第一条'.repeat(200) },
    { result_id: 'res-recent-2', tool_name: 'read_transcript', content: '最近第二条'.repeat(200) },
  ]
  const snapshotBefore = JSON.stringify(originals)

  const { projected, store, compacted_count, saved_bytes } = projectToolResults(originals, {
    byteThreshold: 256,
    keepRecent: 2,
  })

  // Original array and items must remain untouched.
  assert.equal(JSON.stringify(originals), snapshotBefore)
  assert.equal(compacted_count, 1)
  assert.ok(saved_bytes > 0)

  // Older large result becomes an EVIDENCE_REFERENCE_V1 projection.
  assert.equal(projected[0].projection, EVIDENCE_REFERENCE_PROJECTION)
  assert.equal(projected[0].result_id, 'res-old-big')
  assert.equal(projected[0].original_bytes, Buffer.byteLength(bigChineseText, 'utf8'))
  assert.equal(projected[0].read_hint, 'read_result(result_id, offset, limit)')
  assert.ok(typeof projected[0].summary === 'string' && projected[0].summary.length < 240)

  // Older small result and latest 2 results stay intact.
  assert.equal(projected[1].content, '短内容不压缩')
  assert.equal(projected[2].content, originals[2].content)
  assert.equal(projected[3].content, originals[3].content)

  // Paginated readback reconstructs the exact original CJK text without splitting characters.
  let offset = 0
  let rebuilt = ''
  let pages = 0
  while (true) {
    const page = readProjectedResult(store, 'res-old-big', offset, 120)
    assert.equal(page.found, true)
    rebuilt += page.content
    pages += 1
    if (!page.has_more) {
      assert.equal(page.next_offset, null)
      break
    }
    offset = page.next_offset
  }
  assert.ok(pages > 3)
  assert.equal(rebuilt, bigChineseText)

  const missing = readProjectedResult(store, 'res-does-not-exist', 0, 100)
  assert.equal(missing.found, false)
  assert.equal(missing.code, 'RESULT_NOT_FOUND')
})

// ---------------------------------------------------------------------------
// 3. context-policy.mjs
// ---------------------------------------------------------------------------

test('planResponse parses explicit length constraints and all six dependency types', () => {
  const independent = planResponse('请用一句话总结 CAP 定理，控制在50字以内，列出3条要点')
  assert.equal(independent.dependency, DEPENDENCY_TYPES.NONE)
  assert.equal(independent.constraints.max_sentences, 1)
  assert.equal(independent.constraints.max_chars, 50)
  assert.equal(independent.constraints.max_items, 3)
  assert.equal(independent.length_mode, 'STRICT_BOUNDED')

  assert.equal(planResponse('那它的缺点是什么？').dependency, DEPENDENCY_TYPES.TOPIC)
  assert.equal(planResponse('能换个例子再讲一遍吗？').dependency, DEPENDENCY_TYPES.NEW_EXAMPLE)
  assert.equal(planResponse('你刚才说的第二点展开讲讲').dependency, DEPENDENCY_TYPES.PRIOR_ANSWER)
  assert.equal(planResponse('请逐字复述面试官的原话').dependency, DEPENDENCY_TYPES.EXACT_QUOTE)
  assert.equal(planResponse('核查一下这条论断的证据出处和时间戳').dependency, DEPENDENCY_TYPES.EVIDENCE)

  const english = planResponse('Summarize in 2 sentences within 40 words')
  assert.equal(english.constraints.max_sentences, 2)
  assert.equal(english.constraints.max_words, 40)
})

test('selectContextTurns prunes independent turns, compacts topic follow-ups, and pins evidence verbatim', () => {
  const history = [
    { turn_id: 1, role: 'user', topic: 'Redis 持久化', content: '讲一下 Redis RDB 和 AOF 的区别' },
    {
      turn_id: 2,
      role: 'assistant',
      content: 'RDB 是周期性快照，恢复快但可能丢最后一段数据。AOF 记录每条写命令，持久性更高但文件更大。',
      authorized_quotes: [{ segment_id: 'seg-10', text: '我们在生产环境同时开启了 AOF 和 RDB 混合持久化。' }],
    },
    { turn_id: 3, role: 'user', content: '谢谢，继续聊聊分库分表' },
    { turn_id: 4, role: 'assistant', content: '分库分表核心在于分片键选择。还需要考虑跨分片事务与全局唯一 ID。' },
  ]

  // Independent question drops all history.
  const independent = selectContextTurns(history, planResponse('什么是 TCP 三次握手？'))
  assert.equal(independent.mode, 'INDEPENDENT')
  assert.deepEqual(independent.turns, [])
  assert.equal(independent.dropped_turns, 4)

  // New-example / topic follow-up keeps compact topic and first core sentence only.
  const newExample = selectContextTurns(history, planResponse('能换个例子说明吗？'))
  assert.equal(newExample.mode, 'COMPACT_EXAMPLE')
  assert.equal(newExample.turns.length, 2)
  assert.equal(newExample.turns[0].compacted, true)
  assert.equal(newExample.turns[1].content, '分库分表核心在于分片键选择。')

  // Exact-quote / evidence check pins authorized quote turns verbatim.
  const evidenceCheck = selectContextTurns(history, planResponse('核查刚才关于混合持久化的原话证据'))
  assert.equal(evidenceCheck.mode, 'PINNED_EVIDENCE')
  assert.ok(evidenceCheck.pinned_count >= 2)
  assert.equal(evidenceCheck.turns.every(turn => turn.pinned === true && turn.compacted === false), true)
  assert.equal(evidenceCheck.turns[0].turn_id, 2)
  assert.deepEqual(evidenceCheck.turns[0].authorized_quotes, history[1].authorized_quotes)
})

test('prefix tracker measures append/change cache stability by lane and never retains raw text', () => {
  const tracker = createPrefixTracker()
  const secretSystem = 'SECRET_SYSTEM_INSTRUCTIONS_9981'
  const secretTool = 'SECRET_TOOL_SCHEMA_DESC_7742'
  const secretMsg1 = 'SECRET_USER_TRANSCRIPT_ALPHA_1122'
  const secretMsg2 = 'SECRET_ASSISTANT_DRAFT_BETA_3344'
  const secretMsg3 = 'SECRET_FOLLOWUP_GAMMA_5566'

  const tools = [{ name: 'read_segments', description: secretTool }]
  const m1 = [{ role: 'user', content: secretMsg1 }]
  const m2 = [...m1, { role: 'assistant', content: secretMsg2 }]
  const m2Edited = [{ role: 'user', content: `${secretMsg1}_MUTATED` }, { role: 'assistant', content: secretMsg2 }]

  const c1 = tracker.observe({ lane: 'review', system: secretSystem, tools, messages: m1 })
  assert.equal(c1.change_reason, PREFIX_CHANGE_REASONS.FIRST_CALL)
  assert.equal(c1.common_message_count, 0)

  const c2 = tracker.observe({ lane: 'review', system: secretSystem, tools, messages: m2 })
  assert.equal(c2.change_reason, PREFIX_CHANGE_REASONS.APPEND)
  assert.equal(c2.common_message_count, 1)
  assert.equal(c2.first_changed_segment, 'messages[1]')
  assert.ok(c2.common_content_bytes > 0)
  assert.ok(c2.prefix_hit_ratio > 0 && c2.prefix_hit_ratio < 1)

  const c3 = tracker.observe({ lane: 'review', system: secretSystem, tools, messages: m2Edited })
  assert.equal(c3.change_reason, PREFIX_CHANGE_REASONS.MESSAGE_CHANGE)
  assert.equal(c3.common_message_count, 0)
  assert.equal(c3.first_changed_segment, 'messages[0]')

  const c4 = tracker.observe({
    lane: 'review',
    system: secretSystem,
    tools: [{ name: 'read_segments', description: `${secretTool}_V2` }],
    messages: m2Edited,
  })
  assert.equal(c4.change_reason, PREFIX_CHANGE_REASONS.TOOL_CHANGE)
  assert.equal(c4.first_changed_segment, 'tools')

  const c5 = tracker.observe({
    lane: 'review',
    system: `${secretSystem}_V2`,
    tools: [{ name: 'read_segments', description: `${secretTool}_V2` }],
    messages: [{ role: 'user', content: secretMsg3 }],
  })
  assert.equal(c5.change_reason, PREFIX_CHANGE_REASONS.SYSTEM_CHANGE)
  assert.equal(c5.first_changed_segment, 'system')
  assert.equal(c5.common_content_bytes, 0)

  // Separate lane starts fresh.
  const otherLane = tracker.observe({ lane: 'video-qa', system: secretSystem, tools, messages: m1 })
  assert.equal(otherLane.change_reason, PREFIX_CHANGE_REASONS.FIRST_CALL)

  // Strict privacy invariant: zero raw text in observations or tracker snapshot.
  const serialized = JSON.stringify([c1, c2, c3, c4, c5, otherLane, tracker.snapshot()])
  for (const secret of [secretSystem, secretTool, secretMsg1, secretMsg2, secretMsg3]) {
    assert.equal(serialized.includes(secret), false, `tracker leaked raw text marker: ${secret}`)
  }
})
