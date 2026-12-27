/** Attempt-local measurements from the pinned DSH. Neither text nor stream records leave this module. */
import { resolveModelSlot, slotIdForMode } from './model-slots.mjs'
import { dshUsage } from './observations.mjs'
import { USAGE_STATUS, computeFittedOutputCap } from './model-budget.mjs'
import { planResponse } from './context-policy.mjs'

/** @param {unknown} value */
function record(value) {
  return value && typeof value === 'object' ? /** @type {Record<string, unknown>} */ (value) : {}
}

/** @param {unknown} content */
function textBytes(content) {
  if (typeof content === 'string') return Buffer.byteLength(content)
  if (!Array.isArray(content)) return 0
  return content.reduce((sum, block) => sum + (typeof block?.text === 'string' ? Buffer.byteLength(block.text) : 0), 0)
}

/**
 * Resolve the local slot before dispatch. Only DSH's request header can describe
 * the actual request. A slot's desired effort or budget is not an observation.
 * @param {{
 *   mode: string, scenarioId?: string | null, provider: string, model: string,
 *   firstTokenTime: (stream: unknown[]) => number | undefined,
 * }} options
 */
export function createAttemptRuntimeSession(options) {
  const slot = resolveModelSlot(slotIdForMode(options.mode, options.scenarioId), {
    overrides: { provider: options.provider, model: options.model },
  })

  /**
   * No admission or reservation here. Replaying a deadline or token limit after completion
   * could turn an accepted run into a failed attempt just because its diagnostics ran late.
   * @param {{
   *   events: Array<Record<string, unknown>>, startedAt: number, endedAt: number,
   *   taskPromptBytes?: number, taskText?: string, audit?: Record<string, unknown>,
 *   prefixTracker?: { observe: (input?: Record<string, unknown>) => Record<string, unknown> } | null,
   * }} input
   */
  function collectRuntimeMetrics(input) {
    const { startedAt, endedAt, events } = input
    const totalMs = Math.max(0, endedAt - startedAt)
    let ttftMs = null
    let inputTokens = 0
    let outputTokens = 0
    let cachedTokens = 0
    let reported = 0
    let missing = 0
    let evidenceBytes = 0
    let historyBytes = 0
    let toolBytes = 0
    let reasoningEffort = null
    let outputCap = null
    /** @type {Record<string, unknown> | null} */
    let prefixObservation = null
    /** @type {number[]} */
    const observedCaps = []
    for (const event of events) {
      const data = record(event.data)
      if (event.type === 'request/header') {
        const header = record(data.header)
        const config = record(header.config)
        const effort = config.reasoningEffort
        reasoningEffort = typeof effort === 'string' && ['off', 'low', 'medium', 'high'].includes(effort) ? effort : null
        const limit = config.maxTokens
        outputCap = typeof limit === 'number' && Number.isSafeInteger(limit) && limit > 0 ? limit : null
        if (outputCap !== null) observedCaps.push(outputCap)
        toolBytes = Array.isArray(header.tools) ? Buffer.byteLength(JSON.stringify(header.tools)) : 0
        if (input.prefixTracker && typeof input.prefixTracker.observe === 'function') {
          prefixObservation = input.prefixTracker.observe({
            lane: typeof header.lane === 'string' ? header.lane : 'default',
            system: header.system ?? header.system_prompt ?? '',
            tools: header.tools ?? [],
            messages: Array.isArray(header.messages) ? header.messages : [],
          })
        }
      }
      if (event.type === 'tool/result') evidenceBytes += textBytes(record(data.message).content)
      if (event.type !== 'assistant/message' && event.type !== 'assistant/attempt') continue
      // The first session.event is the inbox receipt. The compact stream contains actual
      // token times, including reasoning and tool-call arguments, in the same Date.now() clock.
      if (ttftMs === null && Array.isArray(data.stream)) {
        const at = options.firstTokenTime(data.stream)
        if (typeof at === 'number' && Number.isSafeInteger(at) && at >= startedAt && at <= endedAt) {
          ttftMs = at - startedAt
        }
      }
      if (event.type === 'assistant/attempt') {
        missing++
        continue
      }
      historyBytes += textBytes(record(data.message).content)
      const usage = dshUsage(data.usage)
      if (!usage) {
        missing++
        continue
      }
      inputTokens += usage.input
      outputTokens += usage.output
      cachedTokens += usage.cached
      reported++
    }
    const status = reported === 0 ? USAGE_STATUS.UNREPORTED
      : missing > 0 ? USAGE_STATUS.PARTIAL : USAGE_STATUS.REPORTED
    const hitRatio = status === USAGE_STATUS.REPORTED && inputTokens > 0
      ? Number((cachedTokens / inputTokens).toFixed(4)) : null
    // Approximate the visible components only (UTF-8 bytes / 4). Never add these to billed usage.
    const contextEstimate = {
      task: Math.ceil((input.taskPromptBytes ?? 0) / 4),
      tool_results: Math.ceil(evidenceBytes / 4),
      tools: Math.ceil(toolBytes / 4),
      assistant: Math.ceil(historyBytes / 4),
    }
    const audit = record(input.audit)
    const rawTrips = audit.tool_circuit_trips
    const toolCircuitTrips = typeof rawTrips === 'number' && Number.isSafeInteger(rawTrips) && rawTrips >= 0
      ? rawTrips : null
    const rawProjected = audit.projected_tool_results
    const projectedToolResults = typeof rawProjected === 'number' && Number.isSafeInteger(rawProjected) && rawProjected >= 0
      ? rawProjected : null
    // Never fabricate cap_reduced=false when no cap baseline or contraction signal was observed.
    /** @type {boolean | null} */
    let capReduced = null
    if (typeof audit.cap_reduced === 'boolean') {
      capReduced = audit.cap_reduced
    } else if (outputCap !== null) {
      const configuredBaseline = audit.configured_output_cap
      if (typeof configuredBaseline === 'number' && Number.isSafeInteger(configuredBaseline) && configuredBaseline > 0) {
        capReduced = outputCap < configuredBaseline
      } else if (slot.delivery_enforced && slot.enforced_request_fields.includes('maxTokens')) {
        capReduced = outputCap < slot.configured_max_output_tokens
      } else if (observedCaps.length >= 2) {
        capReduced = outputCap < Math.max(...observedCaps)
      }
    }
    const unreported = status === USAGE_STATUS.UNREPORTED
    const estimatedInputTokens = contextEstimate.task + contextEstimate.tool_results + contextEstimate.tools + contextEstimate.assistant
    const budgetCapPlan = computeFittedOutputCap({
      contextWindow: slot.context_window,
      estimatedInputTokens,
      configuredMaxOutput: slot.configured_max_output_tokens,
    })
    const responsePlan = typeof input.taskText === 'string' && input.taskText.length > 0
      ? planResponse(input.taskText)
      : null
    return Object.freeze({
      model_slot: slot.slot_id,
      slot_tier: slot.tier,
      reasoning_effort: reasoningEffort,
      ttft_ms: ttftMs,
      total_ms: totalMs,
      input_tokens: unreported ? null : inputTokens,
      output_tokens: unreported ? null : outputTokens,
      cached_tokens: unreported ? null : cachedTokens,
      prefix_hit_ratio: hitRatio,
      usage_status: status,
      fitted_output_cap: outputCap,
      planned_output_cap: budgetCapPlan.fitted_max_output_tokens,
      cap_reduced: capReduced,
      response_length_mode: responsePlan ? responsePlan.length_mode : null,
      response_dependency: responsePlan ? responsePlan.dependency : null,
      tool_circuit_trips: toolCircuitTrips,
      projected_tool_results: projectedToolResults,
      context_breakdown: contextEstimate,
      stable_prefix_hash: typeof prefixObservation?.stable_prefix_hash === 'string'
        ? prefixObservation.stable_prefix_hash : null,
      stable_prefix_bytes: Number.isSafeInteger(prefixObservation?.stable_prefix_bytes)
        ? prefixObservation.stable_prefix_bytes : null,
      dynamic_tail_bytes: Number.isSafeInteger(prefixObservation?.dynamic_tail_bytes)
        ? prefixObservation.dynamic_tail_bytes : null,
      prefix_change_reason: typeof prefixObservation?.prefix_change_reason === 'string'
        ? prefixObservation.prefix_change_reason : null,
    })
  }
  return Object.freeze({ slot, collectRuntimeMetrics })
}
