/*
 * PF-TRACE-01 A: turn a DSH run event stream into structural spans.
 *
 * Hard rule: only fields on the allow-list below ever leave this module. The input events
 * carry prompt/transcript/tool text; copying an event and deleting known-bad keys (a
 * blacklist) leaks the first body field we forgot. Every span is therefore constructed
 * field by field from primitives, never spread from the event.
 *
 * Span schema (schema 1):
 *   seq         1-based order after a stable sort by at_ms
 *   type        turn | model | tool | gate
 *   name        tool name or stage name, control characters stripped, max 80 chars
 *   at_ms       milliseconds relative to the run start
 *   duration_ms only when the end of the span is known (tool result, explicit duration)
 *   status      ok | error | interrupted | not_executed
 *   error_code  short code only, never a message body
 *   bytes       response size for model spans only
 *   reason_code controlled reason for a not_executed span
 *   blocked_by  safe blocker identifier, resolved to a span ID when available
 */
import {writeFileSync} from 'node:fs'

export const SPAN_SCHEMA = 1
export const SPAN_TYPES = Object.freeze(['turn', 'model', 'tool', 'gate'])
const EVENT_TYPES = Object.freeze({'turn/end': 'turn', 'request/header': 'model', 'tool/call': 'tool', 'tool/result': 'tool'})
const NOT_EXECUTED_REASONS = new Set(['CIRCUIT_OPEN', 'BUDGET_EXHAUSTED', 'USER_CANCELLED', 'OUT_OF_SCOPE', 'NOT_EXECUTED'])

const isObject = value => value !== null && typeof value === 'object' && !Array.isArray(value)
const finite = value => (typeof value === 'number' && Number.isFinite(value) ? value : null)

/** Structural labels only: strip control characters and cap the length. */
function label(value) {
  if (typeof value !== 'string') return null
  const clean = value.replace(/[\u0000-\u001f\u007f]+/g, ' ').trim()
  return clean ? clean.slice(0, 80) : null
}

function code(value) {
  if (typeof value === 'number' && Number.isFinite(value)) return String(value)
  const text = label(value)
  return text ? text.slice(0, 64) : null
}

function toolName(data) {
  return label(data?.name) ?? label(data?.toolName) ?? label(data?.tool_name) ?? label(data?.tool?.name)
}

function callKey(data, fallback) {
  return label(data?.id) ?? label(data?.callId) ?? label(data?.call_id) ?? label(data?.toolUseId) ?? label(data?.tool_use_id) ?? fallback
}

function safeCallId(data) {
  return [data?.id, data?.callId, data?.call_id, data?.toolUseId, data?.tool_use_id]
    .map(safeId).find(Boolean) ?? null
}

function isErrorResult(data) {
  return data?.message?.isError === true || data?.is_error === true || isObject(data?.error)
}

function errorCode(data) {
  return code(data?.error?.code) ?? code(data?.message?.errorCode) ?? code(data?.message?.error_code) ?? code(data?.errorCode)
}

function isNotExecuted(data) {
  return data?.handler_executed === false
    || (typeof data?.status === 'string' && data.status.toUpperCase() === 'NOT_EXECUTED')
}

function safeId(value) {
  return typeof value === 'string' && value.length > 0 && value.length <= 64 && !/[^A-Za-z0-9_-]/.test(value)
    ? value : null
}

function setNotExecuted(span, data) {
  const reason = [data?.reason_code, data?.reason, data?.blocked_reason, data?.code]
    .find(value => NOT_EXECUTED_REASONS.has(value)) ?? 'NOT_EXECUTED'
  const blocker = safeId(data?.blocked_by) ?? safeId(data?.blockedBy)
  span.status = 'not_executed'
  delete span.duration_ms
  span.reason_code = reason
  if (blocker) span.blocked_by = blocker
  else delete span.blocked_by
  span.error_code = blocker ? (reason + ':' + blocker).slice(0, 64) : reason
}

/** Only the size of a model response is recorded; the response itself is discarded. */
function modelBytes(data) {
  const direct = finite(data?.response_bytes) ?? finite(data?.responseBytes) ?? finite(data?.output_bytes) ??
    finite(data?.outputBytes) ?? finite(data?.bytes)
  if (direct !== null && direct >= 0) return Math.trunc(direct)
  if (typeof data?.responseText === 'string') return Buffer.byteLength(data.responseText, 'utf8')
  if (typeof data?.response === 'string') return Buffer.byteLength(data.response, 'utf8')
  return null
}

function rawTimestamp(event) {
  const value = finite(event?.at) ?? finite(event?.ts) ?? finite(event?.timestamp) ??
    finite(event?.at_ms) ?? finite(event?.data?.at) ?? finite(event?.data?.timestamp)
  if (value === null) return null
  // Epoch milliseconds (~1.7e12 today) and epoch seconds (~1.7e9) both appear in the wild;
  // anything smaller is already relative to the run.
  if (value >= 100_000_000_000) return value
  if (value >= 1_000_000_000) return value * 1000
  return value
}

function relativeTime(raw, startedAt) {
  if (raw === null) return null
  if (Number.isFinite(startedAt)) {
    const delta = raw - startedAt
    if (delta >= -1000 && delta < 86_400_000) return Math.max(0, Math.round(delta))
  }
  return Math.max(0, Math.round(raw))
}

/**
 * @param {Array<object>} events DSH `run.events`
 * @param {{attemptId?: string|null, startedAt?: number}} options
 * @returns {Array<object>} spans containing only allow-listed fields
 */
export function toSpans(events, options = {}) {
  const list = Array.isArray(events) ? events : []
  const startedAt = finite(options.startedAt)
  /** @type {Array<{order:number, at:number|null, span:object, callId?:string|null}>} */
  const entries = []
  /** @type {Map<string, Array<{entry:object, at:number|null}>>} */
  const pending = new Map()

  list.forEach((event, order) => {
    if (!isObject(event)) return
    const type = EVENT_TYPES[event.type] ?? (typeof event.type === 'string' && event.type.startsWith('gate/') ? 'gate' : null)
    if (!type) return
    const data = isObject(event.data) ? event.data : {}
    const at = relativeTime(rawTimestamp(event), startedAt)
    const name = type === 'tool' ? (toolName(data) ?? 'tool')
      : type === 'model' ? (label(data.model) ?? label(data.model_name) ?? label(data.modelName) ?? 'model')
        : type === 'gate' ? (label(event.type.slice('gate/'.length)) ?? 'gate') : 'turn'

    if (event.type === 'tool/result') {
      const key = callKey(data, name)
      const queueKey = pending.has(key) ? key : (pending.has(name) ? name : null)
      const match = queueKey ? pending.get(queueKey).shift() : null
      if (queueKey && pending.get(queueKey).length === 0) pending.delete(queueKey)
      if (match) {
        const duration = at !== null && match.at !== null ? Math.max(0, at - match.at) : null
        const notExecuted = isNotExecuted(data)
        if (notExecuted) {
          setNotExecuted(match.entry.span, data)
        } else if (duration !== null && match.entry.span.status !== 'not_executed') {
          match.entry.span.duration_ms = Math.round(duration)
        }
        if (match.entry.span.status !== 'not_executed' && isErrorResult(data)) {
          match.entry.span.status = 'error'
          const detail = errorCode(data)
          if (detail) match.entry.span.error_code = detail
          else match.entry.span.error_code = 'TOOL_ERROR'
        }
        // The result only closes the call; it never emits a second span (and never its text).
        return
      }
      // A result without a known call still gets one span, so failures are not invisible.
      const notExecuted = isNotExecuted(data)
      const span = {seq: 0, type, name, at_ms: at ?? order, status: notExecuted ? 'not_executed' : isErrorResult(data) ? 'error' : 'ok'}
      if (notExecuted) setNotExecuted(span, data)
      if (!notExecuted && isErrorResult(data)) span.error_code = errorCode(data) ?? 'TOOL_ERROR'
      entries.push({order, at, span, callId: safeCallId(data)})
      return
    }

    if (type === 'tool') {
      const notExecuted = isNotExecuted(data)
      const span = {seq: 0, type, name, at_ms: at ?? order, status: notExecuted ? 'not_executed' : 'ok'}
      if (notExecuted) setNotExecuted(span, data)
      entries.push({order, at, span, callId: safeCallId(data)})
      const key = callKey(data, name)
      const bucket = pending.get(key) ?? []
      bucket.push({entry: entries.at(-1), at})
      pending.set(key, bucket)
      return
    }

    if (type === 'model') {
      const span = {seq: 0, type, name, at_ms: at ?? order, status: isObject(data.error) ? 'error' : 'ok'}
      const size = modelBytes(data)
      if (size !== null) span.bytes = size
      if (isObject(data.error)) span.error_code = errorCode(data) ?? 'MODEL_ERROR'
      const duration = finite(data.duration_ms) ?? finite(data.durationMs)
      if (duration !== null && duration >= 0) span.duration_ms = Math.round(duration)
      if (isNotExecuted(data)) setNotExecuted(span, data)
      entries.push({order, at, span})
      return
    }

    // turn/end and gate/*: structural markers only.
    const failure = type === 'turn' ? data.reason?.error : data.error
    const span = {seq: 0, type, name, at_ms: at ?? order, status: isObject(failure) ? 'error' : 'ok'}
    if (isObject(failure)) {
      const detail = code(failure.code) ?? code(failure.error_code)
      if (detail) span.error_code = detail
    }
    if (isNotExecuted(data)) setNotExecuted(span, data)
    entries.push({order, at, span})
  })

  // A started call without a matching result is an interrupted span, never a successful one.
  for (const queue of pending.values()) {
    for (const match of queue) {
      if (match.entry.span.status === 'ok') {
        match.entry.span.status = 'interrupted'
        match.entry.span.error_code = 'TOOL_RESULT_MISSING'
      }
    }
  }

  // Events without timestamps fall back to their original position so the ordering is stable
  // and the UI never has to guess. `Array.prototype.sort` is stable per spec (ES2019).
  const timed = entries.some(entry => entry.at !== null)
  if (timed) {
    let last = 0
    for (const entry of entries) {
      if (entry.at === null) entry.at = last
      last = Math.max(last, entry.at)
    }
  } else {
    for (const entry of entries) entry.at = entry.order
  }
  entries.sort((left, right) => (left.at - right.at) || (left.order - right.order))
  const precedingCalls = new Map()
  return entries.map((entry, index) => {
    const span = entry.span
    span.at_ms = Math.round(entry.at)
    span.seq = index + 1
    const blockerSeq = precedingCalls.get(span.blocked_by)
    if (blockerSeq) span.blocked_by = 'span-' + blockerSeq
    if (entry.callId && span.status !== 'not_executed') {
      precedingCalls.set(entry.callId, precedingCalls.has(entry.callId) ? null : span.seq)
    }
    return span
  })
}

/**
 * Write JSONL with a meta line first. A falsy path keeps the previous no-op behaviour.
 * @param {string|null|undefined} file
 * @param {Array<object>} spans
 * @param {{attemptId?: string|null, scenario?: string|null}} meta
 * @returns {{file:string, spans:number, bytes:number}|null}
 */
export function writeTrace(file, spans, meta = {}) {
  if (!file) return null
  const list = Array.isArray(spans) ? spans : []
  const scenario = safeId(meta?.scenario)
  const header = {
    kind: 'meta',
    attempt: meta?.attemptId ?? null,
    ...(scenario ? {scenario} : {}),
    schema: SPAN_SCHEMA,
    spans: list.length,
  }
  const text = [JSON.stringify(header), ...list.map(span => JSON.stringify(span))].join('\n') + '\n'
  writeFileSync(file, text, 'utf8')
  return {file, spans: list.length, bytes: Buffer.byteLength(text, 'utf8')}
}
