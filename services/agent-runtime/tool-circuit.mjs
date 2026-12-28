/**
 * Unified consecutive-failure tool circuit breaker and lossless
 * evidence-reference projection with paginated readback.
 */

export const TOOL_FAILURE_LIMIT_CODE = 'TOOL_FAILURE_LIMIT'
export const PARAM_CORRECTION_EXHAUSTED_CODE = 'PARAM_CORRECTION_EXHAUSTED'
export const FAILURE_CLASSES = Object.freeze({
  PARAM_CORRECTION: 'PARAM_CORRECTION',
  EXECUTION_FAILURE: 'EXECUTION_FAILURE',
  POLICY_DENIAL: 'POLICY_DENIAL',
  CANCELLED: 'CANCELLED',
})
export const EVIDENCE_REFERENCE_PROJECTION = 'EVIDENCE_REFERENCE_V1'
export const BATCH_TERMINAL_REASONS = Object.freeze(['CIRCUIT_OPEN', 'BUDGET_EXHAUSTED', 'USER_CANCELLED'])

/** Tracks a planned tool batch and makes every unstarted item explicit on cancellation. */
export class ToolBatchTracker {
  constructor(items, options = {}) {
    if (!Array.isArray(items)) throw new TypeError('batch items must be an array')
    this.batchId = options.batchId ?? null
    this.items = items.map((item, index) => {
      const record = item && typeof item === 'object' ? item : {}
      return Object.freeze({
        batch_id: this.batchId,
        call_id: String(record.call_id ?? record.callId ?? `call-${index + 1}`),
        call_index: Number.isSafeInteger(record.call_index) ? record.call_index : index,
        tool_name: String(record.tool_name ?? record.toolName ?? record.name ?? 'tool'),
      })
    })
    this.states = this.items.map(() => null)
    this.started = new Set()
  }

  start(callIndex) {
    const index = this.items.findIndex(item => item.call_index === callIndex)
    if (index < 0) throw new RangeError('unknown call_index')
    this.started.add(index)
    this.states[index] = Object.freeze({ ...this.items[index], status: 'STARTED', handler_executed: true })
    return this.items[index]
  }

  complete(callIndex, result = {}) {
    const index = this.items.findIndex(item => item.call_index === callIndex)
    if (index < 0) throw new RangeError('unknown call_index')
    this.states[index] = Object.freeze({ ...result, ...this.items[index], status: result.status ?? 'COMPLETED', handler_executed: true })
    return this.states[index]
  }

  finalize(reason, blockedBy) {
    if (!BATCH_TERMINAL_REASONS.includes(reason)) throw new TypeError('invalid batch stop reason')
    const blocker = this.items.find((item, index) => item.call_index === blockedBy || index === blockedBy)
    const blockerId = blocker?.call_id ?? blockedBy ?? null
    for (let index = 0; index < this.items.length; index += 1) {
      if (this.states[index]?.status === 'STARTED') {
        this.states[index] = Object.freeze({ ...this.items[index], status: 'INTERRUPTED', handler_executed: true, reason })
        continue
      }
      if (this.states[index] !== null || this.started.has(index)) continue
      this.states[index] = Object.freeze({ ...this.items[index], status: 'NOT_EXECUTED', handler_executed: false, reason, blocked_by: blockerId })
    }
    return this.results()
  }

  results() {
    return this.states.map((state, index) => state ?? Object.freeze({ ...this.items[index], status: 'NOT_EXECUTED', handler_executed: false, reason: 'USER_CANCELLED', blocked_by: null }))
  }

  get plannedCount() { return this.items.length }
}

export function planToolBatch(items, options = {}) {
  return new ToolBatchTracker(items, options)
}

export function finalizeToolBatch(tracker, reason, blockedBy) {
  if (!(tracker instanceof ToolBatchTracker)) throw new TypeError('tracker must be a ToolBatchTracker')
  return tracker.finalize(reason, blockedBy)
}

/**
 * @typedef {'PARAM_CORRECTION' | 'EXECUTION_FAILURE' | 'POLICY_DENIAL' | 'CANCELLED'} FailureClass
 * @typedef {{
 *   failures?: Record<string, number>,
 *   event_seq?: number,
 *   batch_id?: string | number | null,
 *   attempt_id?: string | null,
 *   tool_name?: string,
 *   param_correction_count?: number,
 * }} InitialCircuitSnapshot
 * @typedef {{
 *   event_seq?: number,
 *   batch_id?: string | number | null,
 *   attempt_id?: string | null,
 *   failure_class?: FailureClass,
 * }} DispatchMetadata
 * @typedef {{
 *   max_consecutive_failures: number,
 *   max_param_corrections: number,
 *   failures: Readonly<Record<string, number>>,
 *   tripped_tools: readonly string[],
 *   batch_id: string | number | null,
 *   attempt_id: string | null,
 *   event_seq: number,
 *   failure_class: string | null,
 *   param_correction_count: number,
 * }} CircuitSnapshot
 * @typedef {{
 *   tool_name: string,
 *   consecutive_failures: number,
 *   param_correction_count: number,
 *   failure_class: string | null,
 *   event_seq: number,
 *   tripped: boolean,
 *   exhausted?: boolean,
 * }} CircuitTransition
 */
/**
 * @template [T=unknown]
 * @typedef {{
 *   admitted: boolean,
 *   handler_executed: boolean,
 *   ok?: boolean,
 *   tool_name: string,
 *   code?: string,
 *   result?: T,
 *   error?: unknown,
 *   correction_exhausted?: boolean,
 *   retryable?: boolean,
 *   message?: string,
 *   consecutive_failures: number,
 *   param_correction_count?: number,
 *   failure_class?: string | null,
 *   tripped?: boolean,
 *   circuit_snapshot: Readonly<CircuitSnapshot>,
 * }} DispatchOutcome
 */

/**
 * Create a per-tool consecutive failure circuit breaker usable across serial,
 * parallel, and resumed calls.
 *
 * @param {{
 *   maxConsecutiveFailures?: number,
 *   initialFailures?: Record<string, number> | InitialCircuitSnapshot | null,
 *   maxParamCorrections?: number,
 *   batchId?: string | number | null,
 *   attemptId?: string | null,
 * }} [options]
 */
export function createToolCircuit(options = {}) {
  const maxConsecutiveFailures = options.maxConsecutiveFailures ?? 3
  if (!Number.isInteger(maxConsecutiveFailures) || maxConsecutiveFailures < 1) {
    throw new TypeError('maxConsecutiveFailures must be a positive integer')
  }
  const maxParamCorrections = options.maxParamCorrections ?? 5
  if (!Number.isInteger(maxParamCorrections) || maxParamCorrections < 1) {
    throw new TypeError('maxParamCorrections must be a positive integer')
  }

  /** @type {Map<string, number>} */
  const consecutiveFailures = new Map()
  /** @type {Map<string, number>} */
  const paramCorrectionCounts = new Map()
  /** @type {Map<string, string>} */
  const failureClasses = new Map()
  const rawInit = options.initialFailures && typeof options.initialFailures === 'object'
    ? /** @type {Record<string, unknown>} */ (options.initialFailures)
    : null
  let eventSeq = rawInit && typeof rawInit.event_seq === 'number' && Number.isSafeInteger(rawInit.event_seq)
    ? rawInit.event_seq
    : 0
  /** @type {string | number | null} */
  let batchId = options.batchId ?? (rawInit && (typeof rawInit.batch_id === 'string' || typeof rawInit.batch_id === 'number') ? rawInit.batch_id : null)
  /** @type {string | null} */
  let attemptId = options.attemptId ?? (rawInit && typeof rawInit.attempt_id === 'string' ? rawInit.attempt_id : null)
  const initial = rawInit
    ? ('failures' in rawInit && rawInit.failures && typeof rawInit.failures === 'object'
        ? /** @type {Record<string, unknown>} */ (rawInit.failures)
        : rawInit)
    : null
  if (rawInit && typeof rawInit.tool_name === 'string' && typeof rawInit.param_correction_count === 'number'
      && Number.isInteger(rawInit.param_correction_count) && rawInit.param_correction_count >= 0) {
    paramCorrectionCounts.set(rawInit.tool_name.trim(), rawInit.param_correction_count)
  }
  if (initial && typeof initial === 'object') {
    for (const [toolName, count] of Object.entries(initial)) {
      if (typeof toolName === 'string' && toolName.trim() && typeof count === 'number' && Number.isInteger(count) && count > 0) {
        consecutiveFailures.set(toolName.trim(), count)
      }
    }
  }

  /** @param {string} toolName */
  function normalizeToolName(toolName) {
    if (typeof toolName !== 'string' || !toolName.trim()) {
      throw new TypeError('toolName must be a non-empty string')
    }
    return toolName.trim()
  }

  /** @param {string} toolName */
  function failuresOf(toolName) {
    return consecutiveFailures.get(normalizeToolName(toolName)) ?? 0
  }

  /** @param {string} toolName */
  function isTripped(toolName) {
    return failuresOf(toolName) >= maxConsecutiveFailures
  }

  function nextEventSeq(candidate) {
    if (candidate !== undefined && (!Number.isSafeInteger(candidate) || candidate <= eventSeq)) return null
    eventSeq = candidate === undefined ? eventSeq + 1 : candidate
    return eventSeq
  }

  function isStaleEvent(metadata) {
    return metadata.event_seq !== undefined &&
      (!Number.isSafeInteger(metadata.event_seq) || metadata.event_seq <= eventSeq)
  }

  function applyMetadata(metadata) {
    if (isStaleEvent(metadata)) return
    if (metadata.batch_id !== undefined) batchId = metadata.batch_id
    if (metadata.attempt_id !== undefined) attemptId = metadata.attempt_id
  }

  function classifyFailure(value, explicitClass) {
    if (Object.values(FAILURE_CLASSES).includes(explicitClass)) return explicitClass
    const code = value !== null && typeof value === 'object' && typeof value.code === 'string'
      ? value.code.toUpperCase() : ''
    if (code === 'CANCELLED' || code === 'ABORT_ERR' || code === 'CLIENT_CANCELLED') return FAILURE_CLASSES.CANCELLED
    if (code.includes('POLICY') || code.includes('SCOPE_DENIED') || code.includes('FORBIDDEN') || code.includes('UNAUTHORIZED')) return FAILURE_CLASSES.POLICY_DENIAL
    if (code.includes('PARAM') || code.includes('SCHEMA') || code.includes('VALIDATION') || code.includes('MISSING_PARAMETER') || code.includes('INVALID_ARGUMENT') || code.includes('TYPE_ERROR') || code.includes('PAYLOAD_INVALID')) return FAILURE_CLASSES.PARAM_CORRECTION
    return FAILURE_CLASSES.EXECUTION_FAILURE
  }

  /** @param {string} toolName */
  function admit(toolName) {
    const name = normalizeToolName(toolName)
    const count = consecutiveFailures.get(name) ?? 0
    if (count >= maxConsecutiveFailures) {
      return Object.freeze({
        admitted: false,
        code: TOOL_FAILURE_LIMIT_CODE,
        handler_executed: false,
        tool_name: name,
        consecutive_failures: count,
        circuit_snapshot: snapshot(),
      })
    }
    return Object.freeze({
      admitted: true,
      tool_name: name,
      consecutive_failures: count,
    })
  }

  /** @param {string} toolName */
  function recordSuccess(toolName, metadata = {}) {
    const name = normalizeToolName(toolName)
    const seq = nextEventSeq(metadata.event_seq)
    if (seq === null) return Object.freeze({ tool_name: name, consecutive_failures: failuresOf(name), param_correction_count: paramCorrectionCounts.get(name) ?? 0, failure_class: 'STALE_EVENT', tripped: isTripped(name), event_seq: eventSeq })
    consecutiveFailures.set(name, 0)
    paramCorrectionCounts.set(name, 0)
    failureClasses.delete(name)
    return Object.freeze({
      tool_name: name,
      consecutive_failures: 0,
      param_correction_count: 0,
      failure_class: null,
      event_seq: seq,
      tripped: false,
    })
  }

  /**
   * @param {string} toolName
   * @param {string} [failureClass]
   * @param {DispatchMetadata} [metadata]
   * @returns {Readonly<CircuitTransition>}
   */
  function recordFailure(toolName, failureClass = FAILURE_CLASSES.EXECUTION_FAILURE, metadata = {}) {
    const name = normalizeToolName(toolName)
    const seq = nextEventSeq(metadata.event_seq)
    if (seq === null) return Object.freeze({ tool_name: name, consecutive_failures: failuresOf(name), param_correction_count: paramCorrectionCounts.get(name) ?? 0, failure_class: 'STALE_EVENT', tripped: isTripped(name), event_seq: eventSeq })
    failureClasses.set(name, failureClass)
    if (failureClass === FAILURE_CLASSES.PARAM_CORRECTION) {
      const corrections = (paramCorrectionCounts.get(name) ?? 0) + 1
      paramCorrectionCounts.set(name, corrections)
      return Object.freeze({ tool_name: name, consecutive_failures: failuresOf(name), param_correction_count: corrections, failure_class: failureClass, tripped: false, exhausted: corrections >= maxParamCorrections, event_seq: seq })
    }
    if (failureClass === FAILURE_CLASSES.POLICY_DENIAL || failureClass === FAILURE_CLASSES.CANCELLED) {
      return Object.freeze({ tool_name: name, consecutive_failures: failuresOf(name), param_correction_count: paramCorrectionCounts.get(name) ?? 0, failure_class: failureClass, tripped: false, event_seq: seq })
    }
    const next = (consecutiveFailures.get(name) ?? 0) + 1
    consecutiveFailures.set(name, next)
    return Object.freeze({
      tool_name: name,
      consecutive_failures: next,
      param_correction_count: paramCorrectionCounts.get(name) ?? 0,
      failure_class: failureClass,
      event_seq: seq,
      tripped: next >= maxConsecutiveFailures,
    })
  }

  /** @param {unknown} value */
  function isErrorPayload(value) {
    if (value === null || typeof value !== 'object') return false
    const record = /** @type {Record<string, unknown>} */ (value)
    return record.isError === true || record.is_error === true || record.ok === false
  }

  /**
   * Guarded tool dispatch: refuses immediately without calling `handler` once
   * consecutive failures reach `maxConsecutiveFailures`; resets on success.
   *
   * @template T
   * @param {string} toolName
   * @param {() => Promise<T> | T} handler
   * @param {DispatchMetadata} [metadata]
   * @returns {Promise<Readonly<DispatchOutcome<Awaited<T>>>>}
   */
  async function dispatch(toolName, handler, metadata = {}) {
    const name = normalizeToolName(toolName)
    if (typeof handler !== 'function') {
      throw new TypeError('handler must be a function')
    }
    if (isStaleEvent(metadata)) {
      return Object.freeze({
        admitted: false,
        code: 'STALE_EVENT',
        handler_executed: false,
        tool_name: name,
        consecutive_failures: failuresOf(name),
        failure_class: 'STALE_EVENT',
        param_correction_count: paramCorrectionCounts.get(name) ?? 0,
        tripped: isTripped(name),
        circuit_snapshot: snapshot(metadata),
      })
    }
    const gate = admit(name)
    if (!gate.admitted) {
      return Object.freeze({
        admitted: false,
        code: TOOL_FAILURE_LIMIT_CODE,
        handler_executed: false,
        tool_name: name,
        consecutive_failures: gate.consecutive_failures,
        circuit_snapshot: snapshot(metadata),
      })
    }

    try {
      const result = await handler()
      if (isErrorPayload(result)) {
        const resultRecord = /** @type {Record<string, unknown>} */ (result)
        const explicitClass = typeof resultRecord.failure_class === 'string' ? resultRecord.failure_class : undefined
        const failureClass = classifyFailure(result, explicitClass)
        const state = recordFailure(name, failureClass, metadata)
        if (state.failure_class === 'STALE_EVENT') return Object.freeze({ admitted: true, handler_executed: true, ok: false, tool_name: name, result, code: 'STALE_EVENT', consecutive_failures: state.consecutive_failures, param_correction_count: state.param_correction_count, failure_class: state.failure_class, tripped: state.tripped, circuit_snapshot: snapshot(metadata) })
        if (failureClass === FAILURE_CLASSES.PARAM_CORRECTION && state.exhausted === true) {
          return Object.freeze({ admitted: true, handler_executed: true, ok: false, tool_name: name, result, code: PARAM_CORRECTION_EXHAUSTED_CODE, correction_exhausted: true, retryable: false, message: 'parameter correction limit exhausted', consecutive_failures: state.consecutive_failures, param_correction_count: state.param_correction_count, failure_class: failureClass, tripped: false, circuit_snapshot: snapshot(metadata) })
        }
        return Object.freeze({
          admitted: true,
          handler_executed: true,
          ok: false,
          tool_name: name,
          result,
          consecutive_failures: state.consecutive_failures,
          param_correction_count: state.param_correction_count,
          failure_class: state.failure_class,
          tripped: state.tripped,
          circuit_snapshot: snapshot(metadata),
        })
      }
      const state = recordSuccess(name, metadata)
      if (state.failure_class === 'STALE_EVENT') {
        return Object.freeze({
          admitted: false,
          handler_executed: true,
          ok: false,
          tool_name: name,
          code: 'STALE_EVENT',
          consecutive_failures: state.consecutive_failures,
          param_correction_count: state.param_correction_count,
          failure_class: state.failure_class,
          tripped: state.tripped,
          circuit_snapshot: snapshot(metadata),
        })
      }
      return Object.freeze({
        admitted: true,
        handler_executed: true,
        ok: true,
        tool_name: name,
        result,
        consecutive_failures: 0,
        param_correction_count: 0,
        failure_class: null,
        tripped: false,
        circuit_snapshot: snapshot(metadata),
      })
    } catch (error) {
      const failureClass = classifyFailure(error, metadata.failure_class)
      const state = recordFailure(name, failureClass, metadata)
      const code =
        error !== null && typeof error === 'object' && 'code' in error && typeof error.code === 'string'
          ? error.code
          : 'TOOL_ERROR'
      const exhausted = failureClass === FAILURE_CLASSES.PARAM_CORRECTION && state.exhausted === true
      return Object.freeze({
        admitted: true,
        handler_executed: true,
        ok: false,
        tool_name: name,
        code: exhausted ? PARAM_CORRECTION_EXHAUSTED_CODE : code,
        ...(exhausted ? { correction_exhausted: true, retryable: false, message: 'parameter correction limit exhausted' } : {}),
        error,
        consecutive_failures: state.consecutive_failures,
        param_correction_count: state.param_correction_count,
        failure_class: state.failure_class,
        tripped: state.tripped,
        circuit_snapshot: snapshot(metadata),
      })
    }
  }

  /**
   * @param {DispatchMetadata} [metadata]
   * @returns {Readonly<CircuitSnapshot>}
   */
  function snapshot(metadata = {}) {
    applyMetadata(metadata)
    /** @type {Record<string, number>} */
    const failures = {}
    /** @type {string[]} */
    const trippedTools = []
    for (const [name, count] of consecutiveFailures.entries()) {
      if (count > 0) failures[name] = count
      if (count >= maxConsecutiveFailures) trippedTools.push(name)
    }
    trippedTools.sort()
    return Object.freeze({
      max_consecutive_failures: maxConsecutiveFailures,
      max_param_corrections: maxParamCorrections,
      failures: Object.freeze(failures),
      tripped_tools: Object.freeze(trippedTools),
      batch_id: batchId,
      attempt_id: attemptId,
      event_seq: eventSeq,
      failure_class: failureClasses.values().next().value ?? null,
      param_correction_count: Math.max(0, ...paramCorrectionCounts.values()),
    })
  }

  return Object.freeze({
    admit,
    dispatch,
    execute: dispatch,
    recordSuccess,
    recordFailure,
    failuresOf,
    isTripped,
    snapshot,
  })
}

/** @param {unknown} item */
function extractRawText(item) {
  if (typeof item === 'string') return item
  if (item !== null && typeof item === 'object') {
    const record = /** @type {Record<string, unknown>} */ (item)
    if (typeof record.content === 'string') return record.content
    if (typeof record.text === 'string') return record.text
    if (record.content !== undefined) return JSON.stringify(record.content)
    if (record.payload !== undefined) return typeof record.payload === 'string' ? record.payload : JSON.stringify(record.payload)
  }
  return JSON.stringify(item ?? '')
}

/**
 * Build a concise, bounded summary preview without mutating the source payload.
 *
 * @param {string} rawText
 * @param {number} originalBytes
 */
function summarizePayload(rawText, originalBytes) {
  const collapsed = rawText.replace(/\s+/g, ' ').trim()
  const preview = collapsed.length > 140 ? `${collapsed.slice(0, 140)}...` : collapsed
  const lines = rawText.length === 0 ? 0 : rawText.split(/\r?\n/).length
  return `${preview} [${lines} lines, ${originalBytes} bytes]`
}

/**
 * Project tool results for the model view without mutating original evidence:
 * keeps the latest `keepRecent` results intact and compacts older results larger
 * than `byteThreshold` into `EVIDENCE_REFERENCE_V1` references backed by `store`.
 *
 * @param {Array<Record<string, unknown>>} results
 * @param {{
 *   byteThreshold?: number,
 *   keepRecent?: number,
 *   store?: Map<string, { result_id: string, tool_name: string | null, original_bytes: number, raw_text: string }>,
 * }} [options]
 */
export function projectToolResults(results, options = {}) {
  const list = Array.isArray(results) ? results : []
  const byteThreshold = options.byteThreshold ?? 4096
  const keepRecent = options.keepRecent ?? 2
  if (!Number.isFinite(byteThreshold) || byteThreshold < 0) {
    throw new TypeError('byteThreshold must be a non-negative finite number')
  }
  if (!Number.isInteger(keepRecent) || keepRecent < 0) {
    throw new TypeError('keepRecent must be a non-negative integer')
  }

  const store = options.store instanceof Map ? options.store : new Map()
  const recentStart = Math.max(0, list.length - keepRecent)
  let compactedCount = 0
  let savedBytes = 0

  /** @type {Array<Record<string, unknown>>} */
  const projected = list.map((item, index) => {
    const record = item !== null && typeof item === 'object' ? /** @type {Record<string, unknown>} */ (item) : { content: item }
    const resultId = typeof record.result_id === 'string' && record.result_id.trim()
      ? record.result_id.trim()
      : typeof record.id === 'string' && record.id.trim()
        ? record.id.trim()
        : `result-${index + 1}`
    const toolName = typeof record.tool_name === 'string'
      ? record.tool_name
      : typeof record.name === 'string'
        ? record.name
        : null
    const rawText = extractRawText(record)
    const originalBytes = Buffer.byteLength(rawText, 'utf8')

    // Always index into readback store so any projected reference can be paged faithfully.
    store.set(resultId, {
      result_id: resultId,
      tool_name: toolName,
      original_bytes: originalBytes,
      raw_text: rawText,
    })

    if (index >= recentStart || originalBytes <= byteThreshold) {
      return { ...record }
    }

    const reference = {
      projection: EVIDENCE_REFERENCE_PROJECTION,
      result_id: resultId,
      ...(toolName ? { tool_name: toolName } : {}),
      original_bytes: originalBytes,
      summary: summarizePayload(rawText, originalBytes),
      read_hint: 'read_result(result_id, offset, limit)',
    }
    const projectedBytes = Buffer.byteLength(JSON.stringify(reference), 'utf8')
    compactedCount += 1
    savedBytes += Math.max(0, originalBytes - projectedBytes)
    return reference
  })

  return Object.freeze({
    projected,
    store,
    compacted_count: compactedCount,
    saved_bytes: savedBytes,
  })
}

/**
 * Paginated readback for a projected tool result from the durable store.
 * Uses character offsets so multi-byte UTF-8/CJK characters are never split.
 *
 * @param {Map<string, unknown> | Record<string, unknown> | Array<Record<string, unknown>>} store
 * @param {string} resultId
 * @param {number} [offset=0]
 * @param {number} [limit=1024]
 */
export function readProjectedResult(store, resultId, offset = 0, limit = 1024) {
  if (typeof resultId !== 'string' || !resultId.trim()) {
    throw new TypeError('resultId must be a non-empty string')
  }
  if (!Number.isInteger(offset) || offset < 0) {
    throw new TypeError('offset must be a non-negative integer')
  }
  if (!Number.isInteger(limit) || limit <= 0) {
    throw new TypeError('limit must be a positive integer')
  }

  const key = resultId.trim()
  /** @type {unknown} */
  let foundEntry
  if (store instanceof Map) {
    foundEntry = store.get(key)
  } else if (Array.isArray(store)) {
    foundEntry = store.find(item => item && typeof item === 'object' && (item.result_id === key || item.id === key))
  } else if (store !== null && typeof store === 'object') {
    foundEntry = Object.hasOwn(store, key) ? store[key] : undefined
  }

  if (foundEntry === undefined) {
    return Object.freeze({
      found: false,
      code: 'RESULT_NOT_FOUND',
      result_id: key,
    })
  }

  const rawText = typeof foundEntry === 'string'
    ? foundEntry
    : foundEntry !== null && typeof foundEntry === 'object' && 'raw_text' in foundEntry && typeof foundEntry.raw_text === 'string'
      ? foundEntry.raw_text
      : extractRawText(foundEntry)

  const totalChars = rawText.length
  const totalBytes = Buffer.byteLength(rawText, 'utf8')
  const safeOffset = Math.min(offset, totalChars)
  const boundedLimit = Math.min(limit, 65_536)
  const content = rawText.slice(safeOffset, safeOffset + boundedLimit)
  const nextPos = safeOffset + content.length
  const hasMore = nextPos < totalChars

  return Object.freeze({
    found: true,
    result_id: key,
    offset: safeOffset,
    limit: boundedLimit,
    total_chars: totalChars,
    total_bytes: totalBytes,
    content,
    has_more: hasMore,
    next_offset: hasMore ? nextPos : null,
  })
}

/**
 * Stage 1 of the two-stage tool output pipeline (aligned with DSH tool execution pipeline):
 * index raw tool output into the lossless readback store and project oversized payloads into
 * an `EVIDENCE_REFERENCE_V1` pointer without mutating the source text.
 *
 * @param {string | Record<string, unknown>} payload
 * @param {{
 *   resultId?: string,
 *   toolName?: string | null,
 *   byteThreshold?: number,
 *   store?: Map<string, { result_id: string, tool_name: string | null, original_bytes: number, raw_text: string }>,
 * }} [options]
 */
export function projectContent(payload, options = {}) {
  const byteThreshold = options.byteThreshold ?? 4096
  if (!Number.isFinite(byteThreshold) || byteThreshold < 0) {
    throw new TypeError('byteThreshold must be a non-negative finite number')
  }
  const store = options.store instanceof Map ? options.store : new Map()
  const rawText = extractRawText(payload)
  const originalBytes = Buffer.byteLength(rawText, 'utf8')
  const resultId = typeof options.resultId === 'string' && options.resultId.trim()
    ? options.resultId.trim()
    : `tool-result-${store.size + 1}`
  const toolName = typeof options.toolName === 'string' && options.toolName.trim()
    ? options.toolName.trim()
    : null

  store.set(resultId, {
    result_id: resultId,
    tool_name: toolName,
    original_bytes: originalBytes,
    raw_text: rawText,
  })

  if (originalBytes <= byteThreshold) {
    return Object.freeze({
      result_id: resultId,
      tool_name: toolName,
      projected: false,
      original_bytes: originalBytes,
      projected_bytes: originalBytes,
      content: rawText,
      reference: null,
      store,
    })
  }

  const reference = Object.freeze({
    projection: EVIDENCE_REFERENCE_PROJECTION,
    result_id: resultId,
    ...(toolName ? { tool_name: toolName } : {}),
    original_bytes: originalBytes,
    summary: summarizePayload(rawText, originalBytes),
    read_hint: 'read_result(result_id, offset, limit)',
  })
  const serialized = JSON.stringify(reference)
  return Object.freeze({
    result_id: resultId,
    tool_name: toolName,
    projected: true,
    original_bytes: originalBytes,
    projected_bytes: Buffer.byteLength(serialized, 'utf8'),
    content: serialized,
    reference,
    store,
  })
}

/**
 * Stage 2 of the two-stage tool output pipeline: normalize projected content for model delivery
 * with a hard UTF-8 byte ceiling (UTF-16/CJK safe) and sanitized metadata.
 *
 * @param {ReturnType<typeof projectContent> | string} projectedOutput
 * @param {{ maxFinalBytes?: number }} [options]
 */
export function finalizeContent(projectedOutput, options = {}) {
  const maxFinalBytes = options.maxFinalBytes ?? 131_072
  if (!Number.isFinite(maxFinalBytes) || maxFinalBytes <= 0) {
    throw new TypeError('maxFinalBytes must be a positive finite number')
  }
  const isProjectedObject = projectedOutput !== null && typeof projectedOutput === 'object'
  const sourceText = isProjectedObject
    ? String(projectedOutput.content ?? '')
    : String(projectedOutput ?? '')
  const originalBytes = isProjectedObject && typeof projectedOutput.original_bytes === 'number'
    ? projectedOutput.original_bytes
    : Buffer.byteLength(sourceText, 'utf8')
  const projected = isProjectedObject ? projectedOutput.projected === true : false

  const currentBytes = Buffer.byteLength(sourceText, 'utf8')
  if (currentBytes <= maxFinalBytes) {
    return Object.freeze({
      text: sourceText,
      projected,
      truncated: false,
      original_bytes: originalBytes,
      final_bytes: currentBytes,
    })
  }

  // CJK/surrogate-safe truncation within maxFinalBytes.
  const chars = Array.from(sourceText)
  let acc = ''
  let usedBytes = 0
  const ellipsis = '…'
  const ellipsisBytes = Buffer.byteLength(ellipsis, 'utf8')
  const targetBytes = Math.max(0, Math.floor(maxFinalBytes) - ellipsisBytes)
  for (const ch of chars) {
    const chBytes = Buffer.byteLength(ch, 'utf8')
    if (usedBytes + chBytes > targetBytes) break
    acc += ch
    usedBytes += chBytes
  }
  const finalText = acc + ellipsis
  return Object.freeze({
    text: finalText,
    projected,
    truncated: true,
    original_bytes: originalBytes,
    final_bytes: Buffer.byteLength(finalText, 'utf8'),
  })
}
