/**
 * Unified model-call budget controller with atomic pre-I/O reservation,
 * empty-reply billing, unconfirmed-usage retention, and sanitized ledgers.
 */

import { dshUsage } from './observations.mjs'

export const BUDGET_ERROR_CODES = Object.freeze({
  REQUEST_LIMIT: 'BUDGET_REQUEST_LIMIT',
  TOKEN_LIMIT: 'BUDGET_TOKEN_LIMIT',
  DEADLINE: 'BUDGET_DEADLINE',
})

export const USAGE_STATUS = Object.freeze({
  REPORTED: 'REPORTED',
  PARTIAL: 'PARTIAL',
  UNREPORTED: 'UNREPORTED',
})

export const FITTED_CAP_REASONS = Object.freeze({
  CONTEXT_WINDOW_FIT: 'CONTEXT_WINDOW_FIT',
  BUDGET_HEADROOM_FIT: 'BUDGET_HEADROOM_FIT',
})

const TRUNCATION_FINISH_REASONS = new Set(['length', 'max_tokens', 'max-tokens'])

/**
 * Determine whether a provider or DSH finish reason indicates output-cap truncation.
 *
 * @param {unknown} finishReason
 * @returns {boolean}
 */
export function isTruncatedFinishReason(finishReason) {
  return typeof finishReason === 'string' && TRUNCATION_FINISH_REASONS.has(finishReason.trim().toLowerCase())
}

/**
 * Dynamically fit a request's output token cap to both the model's context window
 * and optional remaining budget headroom (aligned with DSH compaction-fitted-output-cap).
 *
 * @param {{
 *   contextWindow: number,
 *   estimatedInputTokens?: number,
 *   reserveTokens?: number,
 *   configuredMaxOutput: number,
 *   budgetHeadroom?: number | null,
 * }} params
 */
export function computeFittedOutputCap(params) {
  if (params === null || typeof params !== 'object') {
    throw new TypeError('computeFittedOutputCap requires an options object')
  }
  const {
    contextWindow,
    estimatedInputTokens = 0,
    reserveTokens = 512,
    configuredMaxOutput,
    budgetHeadroom = null,
  } = params

  if (typeof contextWindow !== 'number' || !Number.isFinite(contextWindow) || contextWindow <= 0) {
    throw new TypeError('contextWindow must be a positive finite number')
  }
  if (typeof estimatedInputTokens !== 'number' || !Number.isFinite(estimatedInputTokens) || estimatedInputTokens < 0) {
    throw new TypeError('estimatedInputTokens must be a non-negative finite number')
  }
  if (typeof reserveTokens !== 'number' || !Number.isFinite(reserveTokens) || reserveTokens < 0) {
    throw new TypeError('reserveTokens must be a non-negative finite number')
  }
  if (typeof configuredMaxOutput !== 'number' || !Number.isFinite(configuredMaxOutput) || configuredMaxOutput <= 0) {
    throw new TypeError('configuredMaxOutput must be a positive finite number')
  }
  if (budgetHeadroom !== null && budgetHeadroom !== undefined &&
    (typeof budgetHeadroom !== 'number' || !Number.isFinite(budgetHeadroom) || budgetHeadroom < 0)) {
    throw new TypeError('budgetHeadroom must be a non-negative finite number or null')
  }

  const configured = Math.floor(configuredMaxOutput)
  const windowHeadroom = Math.max(0, Math.floor(contextWindow) - Math.ceil(estimatedInputTokens) - Math.ceil(reserveTokens))
  const effectiveBudget = budgetHeadroom === null || budgetHeadroom === undefined
    ? Infinity
    : Math.max(0, Math.floor(budgetHeadroom))

  const fittedMaxOutputTokens = Math.min(configured, windowHeadroom, effectiveBudget)
  const capReduced = fittedMaxOutputTokens < configured
  /** @type {'CONTEXT_WINDOW_FIT' | 'BUDGET_HEADROOM_FIT' | null} */
  let reason = null
  if (capReduced) {
    reason = effectiveBudget < windowHeadroom
      ? FITTED_CAP_REASONS.BUDGET_HEADROOM_FIT
      : FITTED_CAP_REASONS.CONTEXT_WINDOW_FIT
  }

  return Object.freeze({
    fitted_max_output_tokens: fittedMaxOutputTokens,
    configured_max_output: configured,
    cap_reduced: capReduced,
    reason,
  })
}

/** Structured budget violation carrying an error code compatible with error-envelope.mjs. */
export class BudgetExceededError extends Error {
  /**
   * @param {string} code
   * @param {string} message
   * @param {Record<string, unknown>} snapshot
   */
  constructor(code, message, snapshot) {
    super(message)
    this.name = 'BudgetExceededError'
    this.code = code
    this.snapshot = snapshot
  }
}

/** @param {unknown} value */
function optionalLimit(value, name) {
  if (value === undefined || value === null) return Infinity
  if (typeof value !== 'number' || !Number.isFinite(value) || value < 0) {
    throw new TypeError(`${name} must be a non-negative finite number`)
  }
  return Math.floor(value)
}

/** @param {unknown} value */
function nonNegativeRate(value, name) {
  if (value === undefined || value === null) return 0
  if (typeof value !== 'number' || !Number.isFinite(value) || value < 0) {
    throw new TypeError(`${name} must be a non-negative finite number`)
  }
  return value
}

/** @param {unknown} value */
function finiteNonNegative(value) {
  if (typeof value !== 'number' || !Number.isFinite(value) || value < 0) return null
  return Math.floor(value)
}

/**
 * Parse estimated token reservation input.
 * Accepts either a plain non-negative number (total tokens) or an object
 * `{ inputTokens?, outputTokens?, totalTokens? }`.
 *
 * @param {number | { inputTokens?: number, outputTokens?: number, totalTokens?: number }} estimatedTokens
 */
function parseEstimate(estimatedTokens) {
  if (typeof estimatedTokens === 'number') {
    if (!Number.isFinite(estimatedTokens) || estimatedTokens < 0) {
      throw new TypeError('estimatedTokens must be a non-negative finite number')
    }
    const total = Math.ceil(estimatedTokens)
    return { input: 0, output: 0, total }
  }
  if (estimatedTokens !== null && typeof estimatedTokens === 'object') {
    const input = estimatedTokens.inputTokens === undefined ? 0 : Math.ceil(estimatedTokens.inputTokens)
    const output = estimatedTokens.outputTokens === undefined ? 0 : Math.ceil(estimatedTokens.outputTokens)
    const explicitTotal = estimatedTokens.totalTokens === undefined ? null : Math.ceil(estimatedTokens.totalTokens)
    if (!Number.isFinite(input) || input < 0 || !Number.isFinite(output) || output < 0) {
      throw new TypeError('estimatedTokens input/output must be non-negative finite numbers')
    }
    if (explicitTotal !== null && (!Number.isFinite(explicitTotal) || explicitTotal < 0)) {
      throw new TypeError('estimatedTokens.totalTokens must be a non-negative finite number')
    }
    const total = explicitTotal !== null ? Math.max(explicitTotal, input + output) : input + output
    return { input, output, total }
  }
  throw new TypeError('estimatedTokens must be a number or token breakdown object')
}

/**
 * Extract provider-reported token counts from common OpenAI/Anthropic/DSH usage payloads.
 * Returns null when the provider omitted usage or sent malformed values.
 *
 * @param {unknown} usage
 * @returns {{ input: number, output: number, total: number, cached: number } | null}
 */
function parseUsage(usage) {
  if (usage === null || typeof usage !== 'object' || Array.isArray(usage)) return null
  const record = /** @type {Record<string, unknown>} */ (usage)
  if (Object.hasOwn(record, 'inputTokens') || Object.hasOwn(record, 'outputTokens')) return dshUsage(record)
  const rawInput =
    finiteNonNegative(record.prompt_tokens) ??
    finiteNonNegative(record.input_tokens) ??
    finiteNonNegative(record.promptTokens) ??
    finiteNonNegative(record.input)
  const rawOutput =
    finiteNonNegative(record.completion_tokens) ??
    finiteNonNegative(record.output_tokens) ??
    finiteNonNegative(record.completionTokens) ??
    finiteNonNegative(record.output)
  const rawTotal =
    finiteNonNegative(record.total_tokens) ??
    finiteNonNegative(record.totalTokens) ??
    finiteNonNegative(record.total)
  const promptDetails = record.prompt_tokens_details && typeof record.prompt_tokens_details === 'object'
    ? /** @type {Record<string, unknown>} */ (record.prompt_tokens_details)
    : null
  const cached =
    finiteNonNegative(record.cached_tokens) ??
    finiteNonNegative(record.cachedTokens) ??
    finiteNonNegative(record.cacheReadTokens) ??
    finiteNonNegative(record.cache_read_input_tokens) ??
    finiteNonNegative(promptDetails?.cached_tokens) ??
    0

  if (rawInput === null && rawOutput === null && rawTotal === null) return null

  const input = rawInput ?? (rawTotal !== null && rawOutput !== null ? Math.max(0, rawTotal - rawOutput) : (rawTotal ?? 0))
  const output = rawOutput ?? (rawTotal !== null && rawInput !== null ? Math.max(0, rawTotal - rawInput) : 0)
  const total = rawTotal !== null ? Math.max(rawTotal, input + output) : input + output
  return { input, output, total, cached: Math.min(cached, input) }
}

/**
 * @typedef {{
 *   maxRequests?: number | null,
 *   maxInputTokens?: number | null,
 *   maxOutputTokens?: number | null,
 *   maxTotalTokens?: number | null,
 *   deadlineMs?: number | null,
 *   pricePer1kInput?: number,
 *   pricePer1kOutput?: number,
 *   now?: () => number,
 * }} ModelBudgetOptions
 */

/**
 * Create a model-call budget controller for one agent attempt or orchestration run.
 *
 * `deadlineMs` accepts either a relative duration in ms from creation (values < 1e12,
 * matching PitayaFlow's policy `deadline_ms`) or an absolute epoch ms timestamp (>= 1e12).
 *
 * @param {ModelBudgetOptions} [options]
 */
export function createModelBudget(options = {}) {
  const clock = typeof options.now === 'function' ? options.now : () => Date.now()
  const maxRequests = optionalLimit(options.maxRequests, 'maxRequests')
  const maxInputTokens = optionalLimit(options.maxInputTokens, 'maxInputTokens')
  const maxOutputTokens = optionalLimit(options.maxOutputTokens, 'maxOutputTokens')
  const maxTotalTokens = optionalLimit(options.maxTotalTokens, 'maxTotalTokens')
  const pricePer1kInput = nonNegativeRate(options.pricePer1kInput, 'pricePer1kInput')
  const pricePer1kOutput = nonNegativeRate(options.pricePer1kOutput, 'pricePer1kOutput')

  const createdAt = clock()
  /** @type {number | null} */
  let deadlineAt = null
  if (options.deadlineMs !== undefined && options.deadlineMs !== null) {
    if (typeof options.deadlineMs !== 'number' || !Number.isFinite(options.deadlineMs)) {
      throw new TypeError('deadlineMs must be a finite number')
    }
    deadlineAt = options.deadlineMs >= 1_000_000_000_000
      ? Math.floor(options.deadlineMs)
      : Math.floor(createdAt + options.deadlineMs)
  }

  let requests = 0
  let inputTokens = 0
  let outputTokens = 0
  let cachedTokens = 0
  let reservedTokens = 0
  let reservedInputTokens = 0
  let reservedOutputTokens = 0
  let emptyBilledReplies = 0
  let reportedReceipts = 0
  let unconfirmedReceipts = 0
  let truncatedReplies = 0
  let nextReservationSeq = 0
  /** @type {ReturnType<typeof computeFittedOutputCap> | null} */
  let lastFittedOutputCap = null
  /** @type {string | null} */
  let lastTruncationFinishReason = null

  /** @type {Map<string, { id: string, input: number, output: number, total: number, settled: boolean }>} */
  const reservations = new Map()

  function effectiveTotalCap() {
    const combinedCap = (Number.isFinite(maxInputTokens) && Number.isFinite(maxOutputTokens))
      ? maxInputTokens + maxOutputTokens
      : Infinity
    return Math.min(maxTotalTokens, combinedCap)
  }

  function isDeadlineExceeded() {
    return deadlineAt !== null && clock() >= deadlineAt
  }

  function computeUsageStatus() {
    if (reportedReceipts > 0 && unconfirmedReceipts === 0) return USAGE_STATUS.REPORTED
    if (reportedReceipts > 0 && unconfirmedReceipts > 0) return USAGE_STATUS.PARTIAL
    return USAGE_STATUS.UNREPORTED
  }

  function snapshot() {
    const totalCommitted = inputTokens + outputTokens
    const totalCap = effectiveTotalCap()
    const remainingTotal = Number.isFinite(totalCap)
      ? Math.max(0, totalCap - (totalCommitted + reservedTokens))
      : null
    const remainingRequests = Number.isFinite(maxRequests)
      ? Math.max(0, maxRequests - requests)
      : null
    const estimatedCost = Number(
      ((inputTokens / 1000) * pricePer1kInput + (outputTokens / 1000) * pricePer1kOutput).toFixed(6),
    )

    let fittedCapDiagnostic = null
    if (lastFittedOutputCap !== null) {
      fittedCapDiagnostic = Object.freeze({
        ...lastFittedOutputCap,
        truncated: lastTruncationFinishReason !== null,
        ...(lastTruncationFinishReason !== null ? { finish_reason: lastTruncationFinishReason } : {}),
      })
    } else if (lastTruncationFinishReason !== null) {
      fittedCapDiagnostic = Object.freeze({
        fitted_max_output_tokens: recommendedMaxOutputTokens(),
        configured_max_output: null,
        cap_reduced: false,
        reason: null,
        truncated: true,
        finish_reason: lastTruncationFinishReason,
      })
    }

    return Object.freeze({
      requests,
      input_tokens: inputTokens,
      output_tokens: outputTokens,
      cached_tokens: cachedTokens,
      total_tokens: totalCommitted,
      reserved_tokens: reservedTokens,
      remaining_requests: remainingRequests,
      remaining_tokens: remainingTotal,
      empty_billed_replies: emptyBilledReplies,
      unconfirmed_receipts: unconfirmedReceipts,
      truncated_replies: truncatedReplies,
      fitted_output_cap: fittedCapDiagnostic,
      estimated_cost: estimatedCost,
      usage_status: computeUsageStatus(),
      deadline_exceeded: isDeadlineExceeded(),
    })
  }

  /**
   * Atomically reserve capacity and increment outbound request count before network I/O.
   *
   * @param {number | { inputTokens?: number, outputTokens?: number, totalTokens?: number }} [estimatedTokens=0]
   */
  function reserve(estimatedTokens = 0) {
    const estimate = parseEstimate(estimatedTokens)

    if (isDeadlineExceeded()) {
      throw new BudgetExceededError(
        BUDGET_ERROR_CODES.DEADLINE,
        'Model budget deadline exceeded before dispatch',
        snapshot(),
      )
    }

    if (requests + 1 > maxRequests) {
      throw new BudgetExceededError(
        BUDGET_ERROR_CODES.REQUEST_LIMIT,
        `Model request limit exceeded (${requests}/${maxRequests})`,
        snapshot(),
      )
    }

    const totalCap = effectiveTotalCap()
    const projectedTotal = inputTokens + outputTokens + reservedTokens + estimate.total
    const projectedInput = inputTokens + reservedInputTokens + estimate.input
    const projectedOutput = outputTokens + reservedOutputTokens + estimate.output

    if (
      projectedTotal > totalCap ||
      projectedInput > maxInputTokens ||
      projectedOutput > maxOutputTokens ||
      (Number.isFinite(maxInputTokens) && inputTokens >= maxInputTokens && estimate.total > 0) ||
      (Number.isFinite(maxOutputTokens) && outputTokens >= maxOutputTokens && estimate.output > 0)
    ) {
      throw new BudgetExceededError(
        BUDGET_ERROR_CODES.TOKEN_LIMIT,
        `Model token budget exceeded (projected=${projectedTotal}, cap=${totalCap})`,
        snapshot(),
      )
    }

    requests += 1
    reservedTokens += estimate.total
    reservedInputTokens += estimate.input
    reservedOutputTokens += estimate.output
    nextReservationSeq += 1

    const id = `res-${nextReservationSeq}`
    const entry = {
      id,
      input: estimate.input,
      output: estimate.output,
      total: estimate.total,
      settled: false,
    }
    reservations.set(id, entry)

    return Object.freeze({
      id,
      request_index: requests,
      estimated_tokens: estimate.total,
      estimated_input_tokens: estimate.input,
      estimated_output_tokens: estimate.output,
      reserved_at: clock(),
    })
  }

  /**
   * Settle a prior reservation against provider usage.
   * - If usage is reported: release reservation and record actual prompt/completion tokens.
   *   Even when `emptyReply` is true, provider-reported usage is billed and counted under
   *   `empty_billed_replies`.
   * - If usage is missing: keep the reservation locked (never refund) and increment
   *   `unconfirmed_receipts`.
   *
   * @param {{ id?: string } | null | undefined} reservation
   * @param {unknown} usage
   * @param {{ emptyReply?: boolean, empty_reply?: boolean, finishReason?: string | null, finish_reason?: string | null }} [settleOptions]
   */
  function settle(reservation, usage, settleOptions = {}) {
    const id = reservation && typeof reservation === 'object' ? reservation.id : null
    const entry = typeof id === 'string' ? reservations.get(id) : null
    if (!entry || entry.settled) {
      throw new Error('Cannot settle unknown or already-settled reservation')
    }
    entry.settled = true
    reservations.delete(entry.id)

    const emptyReply = settleOptions?.emptyReply === true || settleOptions?.empty_reply === true
    const finishReason = settleOptions?.finishReason ?? settleOptions?.finish_reason ?? null
    if (isTruncatedFinishReason(finishReason)) {
      truncatedReplies += 1
      lastTruncationFinishReason = String(finishReason).trim()
    }
    const parsed = parseUsage(usage)

    if (parsed !== null) {
      reservedTokens = Math.max(0, reservedTokens - entry.total)
      reservedInputTokens = Math.max(0, reservedInputTokens - entry.input)
      reservedOutputTokens = Math.max(0, reservedOutputTokens - entry.output)
      inputTokens += parsed.input
      outputTokens += parsed.output
      cachedTokens += parsed.cached
      reportedReceipts += 1
      if (emptyReply && (parsed.total > 0 || parsed.input > 0 || parsed.output > 0)) {
        emptyBilledReplies += 1
      }
    } else {
      // Missing usage receipt: retain reserved tokens permanently to prevent unbilled runaway.
      unconfirmedReceipts += 1
    }

    return snapshot()
  }

  /**
   * Compute and record the context-and-budget fitted output cap for the next outbound call.
   *
   * @param {{
   *   contextWindow: number,
   *   estimatedInputTokens?: number,
   *   reserveTokens?: number,
   *   configuredMaxOutput: number,
   * }} params
   */
  function fitOutputCap(params) {
    const headroom = recommendedMaxOutputTokens(params.configuredMaxOutput)
    const fitted = computeFittedOutputCap({
      ...params,
      budgetHeadroom: headroom,
    })
    lastFittedOutputCap = fitted
    return fitted
  }

  /**
   * Dynamically clamp the next call's max_output_tokens to remaining token headroom.
   *
   * @param {number} [cap]
   * @returns {number | null}
   */
  function recommendedMaxOutputTokens(cap) {
    const requestedCap = cap === undefined || cap === null ? Infinity : optionalLimit(cap, 'cap')
    const totalCap = effectiveTotalCap()
    const remainingTotal = Number.isFinite(totalCap)
      ? Math.max(0, totalCap - (inputTokens + outputTokens + reservedTokens))
      : Infinity
    const remainingOutput = Number.isFinite(maxOutputTokens)
      ? Math.max(0, maxOutputTokens - (outputTokens + reservedOutputTokens))
      : Infinity
    const converged = Math.min(requestedCap, remainingTotal, remainingOutput)
    return Number.isFinite(converged) ? Math.max(0, Math.floor(converged)) : null
  }

  /**
   * Determine whether another retry attempt has enough request, token, and time headroom.
   *
   * @param {number} [minTokens=1]
   * @param {number} [minRemainingMs=0]
   * @returns {boolean}
   */
  function canRetryWithHeadroom(minTokens = 1, minRemainingMs = 0) {
    const requiredTokens = Math.max(0, Math.ceil(minTokens))
    const requiredMs = Math.max(0, Math.ceil(minRemainingMs))
    if (deadlineAt !== null && deadlineAt - clock() <= requiredMs) return false
    if (requests >= maxRequests) return false
    const totalCap = effectiveTotalCap()
    if (Number.isFinite(totalCap)) {
      const remainingTotal = totalCap - (inputTokens + outputTokens + reservedTokens)
      if (remainingTotal < requiredTokens) return false
    }
    if (Number.isFinite(maxOutputTokens) && outputTokens + reservedOutputTokens >= maxOutputTokens) {
      return false
    }
    if (Number.isFinite(maxInputTokens) && inputTokens + reservedInputTokens >= maxInputTokens) {
      return false
    }
    return true
  }

  return Object.freeze({
    reserve,
    settle,
    recommendedMaxOutputTokens,
    computeFittedOutputCap: fitOutputCap,
    canRetryWithHeadroom,
    snapshot,
  })
}
