/**
 * Unified consecutive-failure tool circuit breaker and lossless
 * evidence-reference projection with paginated readback.
 */

export const TOOL_FAILURE_LIMIT_CODE = 'TOOL_FAILURE_LIMIT'
export const EVIDENCE_REFERENCE_PROJECTION = 'EVIDENCE_REFERENCE_V1'

/**
 * Create a per-tool consecutive failure circuit breaker usable across serial,
 * parallel, and resumed calls.
 *
 * @param {{
 *   maxConsecutiveFailures?: number,
 *   initialFailures?: Record<string, number> | { failures?: Record<string, number> },
 * }} [options]
 */
export function createToolCircuit(options = {}) {
  const maxConsecutiveFailures = options.maxConsecutiveFailures ?? 3
  if (!Number.isInteger(maxConsecutiveFailures) || maxConsecutiveFailures < 1) {
    throw new TypeError('maxConsecutiveFailures must be a positive integer')
  }

  /** @type {Map<string, number>} */
  const consecutiveFailures = new Map()
  const initial = options.initialFailures && typeof options.initialFailures === 'object'
    ? ('failures' in options.initialFailures ? options.initialFailures.failures : options.initialFailures)
    : null
  if (initial && typeof initial === 'object') {
    for (const [toolName, count] of Object.entries(initial)) {
      if (typeof toolName === 'string' && toolName.trim() && Number.isInteger(count) && count > 0) {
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
  function recordSuccess(toolName) {
    const name = normalizeToolName(toolName)
    consecutiveFailures.set(name, 0)
    return Object.freeze({
      tool_name: name,
      consecutive_failures: 0,
      tripped: false,
    })
  }

  /** @param {string} toolName */
  function recordFailure(toolName) {
    const name = normalizeToolName(toolName)
    const next = (consecutiveFailures.get(name) ?? 0) + 1
    consecutiveFailures.set(name, next)
    return Object.freeze({
      tool_name: name,
      consecutive_failures: next,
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
   * @returns {Promise<Readonly<
   *   | { admitted: false, code: string, handler_executed: false, tool_name: string, consecutive_failures: number, circuit_snapshot: ReturnType<() => object> }
   *   | { admitted: true, handler_executed: true, ok: boolean, tool_name: string, result?: Awaited<T>, code?: string, error?: unknown, consecutive_failures: number, tripped: boolean, circuit_snapshot: ReturnType<() => object> }
   * >>}
   */
  async function dispatch(toolName, handler) {
    const name = normalizeToolName(toolName)
    if (typeof handler !== 'function') {
      throw new TypeError('handler must be a function')
    }
    const gate = admit(name)
    if (!gate.admitted) {
      return Object.freeze({
        admitted: false,
        code: TOOL_FAILURE_LIMIT_CODE,
        handler_executed: false,
        tool_name: name,
        consecutive_failures: gate.consecutive_failures,
        circuit_snapshot: snapshot(),
      })
    }

    try {
      const result = await handler()
      if (isErrorPayload(result)) {
        const state = recordFailure(name)
        return Object.freeze({
          admitted: true,
          handler_executed: true,
          ok: false,
          tool_name: name,
          result,
          consecutive_failures: state.consecutive_failures,
          tripped: state.tripped,
          circuit_snapshot: snapshot(),
        })
      }
      recordSuccess(name)
      return Object.freeze({
        admitted: true,
        handler_executed: true,
        ok: true,
        tool_name: name,
        result,
        consecutive_failures: 0,
        tripped: false,
        circuit_snapshot: snapshot(),
      })
    } catch (error) {
      const state = recordFailure(name)
      const code =
        error !== null && typeof error === 'object' && 'code' in error && typeof error.code === 'string'
          ? error.code
          : 'TOOL_ERROR'
      return Object.freeze({
        admitted: true,
        handler_executed: true,
        ok: false,
        tool_name: name,
        code,
        error,
        consecutive_failures: state.consecutive_failures,
        tripped: state.tripped,
        circuit_snapshot: snapshot(),
      })
    }
  }

  function snapshot() {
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
      failures: Object.freeze(failures),
      tripped_tools: Object.freeze(trippedTools),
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
