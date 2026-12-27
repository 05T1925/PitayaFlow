/*
 * PF-MR2-08 A/B: what a rejected review draft says about itself, in names, enums, counts and byte
 * sizes only.
 *
 * The worker builds its review validation frame here and the bridge maps the run's finish reason and
 * terminal error to fixed enums. Nothing in this module copies reply text, a parse fragment or a
 * provider message into its output: every string it returns comes from a fixed list or from the
 * shared contract's field names.
 */
import { readFileSync } from 'node:fs'
import { draftFieldProblems, reviewDraftOutlineMismatchIndex, reviewDraftProblem } from '../../packages/contracts/s2-review-protocol.mjs'

const schema = JSON.parse(readFileSync(new URL('../../packages/contracts/s2-review-protocol.json', import.meta.url), 'utf8')).review_draft
const object = value => value !== null && typeof value === 'object' && !Array.isArray(value)

/** draft-parse.mjs error sentences → fixed enum. A sentence not listed here is `unknown`, never forwarded. */
const PARSE_ERRORS = Object.freeze({
  'empty reply': 'empty_reply',
  'reply is an array, not an object': 'array_reply',
  'balanced object is not valid JSON': 'invalid_json',
  'object is not closed': 'invalid_json',
  'no JSON object found': 'no_object',
})

/**
 * @param {unknown} error the `error` of a parseDraft result
 * @returns {'empty_reply'|'array_reply'|'invalid_json'|'no_object'|'unknown'|null} null when the reply parsed
 */
export function parseErrorKind(error) {
  if (error === null || error === undefined) return null
  return typeof error === 'string' && Object.hasOwn(PARSE_ERRORS, error) ? PARSE_ERRORS[error] : 'unknown'
}

/**
 * Same reading of a declared kind as the shared gate (s2-review-protocol.mjs). The top-level
 * required fields carry no `field_limits`, so kind alone decides; the test checks both facts key by
 * key against reviewDraftProblem, so a drift turns red instead of mislabelling a rejection.
 */
function kindOk(kind, value) {
  if (kind === 'string') return typeof value === 'string' && value.trim().length > 0
  if (kind === 'text') return typeof value === 'string'
  if (kind === 'integer') return Number.isSafeInteger(value) && value >= 0
  if (kind === 'array') return Array.isArray(value)
  return object(value)
}

/**
 * @param {unknown} draft the parsed draft, or null when the reply held no object
 * @returns {string[]} top-level required field names that are missing or of the wrong kind; `['*']` without a draft
 */
export function missingTopFields(draft) {
  if (!object(draft)) return ['*']
  return Object.entries(schema.required).filter(([key, kind]) => !kindOk(kind, draft[key])).map(([key]) => key)
}

/**
 * The worker's review gate: evidence first, then the shared structural check, then the diagnostics.
 *
 * @param {{parsed: {draft: object|null, form: string|null, error: string|null}, replyBytes: number,
 *   toolCalls: number, modelCalls: number, lastToolText: string}} input
 * @returns {object} the `validation` frame; field names and counts only
 */
export function reviewValidation({ parsed, replyBytes, toolCalls, modelCalls, lastToolText }) {
  const draft = parsed.draft
  const parseError = parseErrorKind(parsed.error)
  // PF-PROMPT-01 B: evidence comes first. No tool read means no draft review at all; the gate is
  // structural so a degraded prompt cannot talk its way past it.
  if (toolCalls === 0) {
    return { usable: false, reason: 'EVIDENCE_NOT_READ', parse_form: parsed.form, parse_error: parseError,
      reply_bytes: replyBytes, model_calls: modelCalls }
  }
  // PF-STABLE-01 C: the outline page also carries the authoritative group count.
  let evidenceIncomplete = false
  let outlineGroups = null
  try {
    const payload = JSON.parse(lastToolText)
    evidenceIncomplete = payload?.truncated === true
    if (Array.isArray(payload?.outline?.groups)) outlineGroups = payload.outline.groups
  } catch { /* not a paged payload */ }
  const problem = reviewDraftProblem(draft, outlineGroups)
  const outlineMismatch = problem === 'QUESTION_OUTLINE_MISMATCH' ? reviewDraftOutlineMismatchIndex(draft, outlineGroups) : null
  return { usable: problem === null, reason: problem ?? 'validated', question_count: Array.isArray(draft?.questions) ? draft.questions.length : 0,
    // PF-STATUS-01: field names only, capped, so a rejected draft says which field broke it.
    ...(problem === 'invalid_draft_structure' ? { invalid_fields: draftFieldProblems(draft).slice(0, 6) } : {}),
    // Keep the failure code pure; Java consumes these names for structured logs only.
    ...(outlineMismatch !== null ? { invalid_fields: [{ question: outlineMismatch + 1,
      field: 'question_refs', expected: 'outline.groups[i].question_ids' }] } : {}),
    outline_groups: Array.isArray(outlineGroups) ? outlineGroups.length : outlineGroups, evidence_incomplete: evidenceIncomplete, parse_form: parsed.form,
    // PF-JUDGE-01 A: review cost is part of the validation frame so a run can be measured even when
    // the trace object store is unavailable.
    model_calls: modelCalls, tool_calls: toolCalls,
    // PF-MR2-08 A: which of the four rejection classes this is, without any of the reply.
    parse_error: parseError, reply_bytes: replyBytes, missing_top_fields: missingTopFields(draft) }
}

/**
 * DSH ce7073d5 turn-end kinds measured with the scripted model (PF-MR2-08 report, section B):
 * a normal reply ends `completed`, a reply stopped at the output ceiling `max-tokens`, a provider
 * failure `error`. Anything else, including a value DSH could add later, is reported as `other`.
 */
const FINISH_REASONS = new Set(['completed', 'max-tokens', 'error'])

/** @param {unknown} value the worker's `finish_reason` @returns {string} */
export function finishReasonKind(value) {
  return typeof value === 'string' && FINISH_REASONS.has(value) ? value : 'other'
}

/** DSH LlmFailure codes that describe the provider or its transport, not this process. */
const PROVIDER_CODES = new Set(['RATE_LIMIT', 'SERVER', 'TRANSPORT', 'HTTP', 'AUTH', 'QUOTA', 'ACCOUNT_QUOTA', 'INVALID_REQUEST',
  'INVALID_RESPONSE', 'MALFORMED_RESPONSE', 'EMPTY_RESPONSE', 'STREAM_CLOSED', 'INVALID_CREDENTIAL', 'MISSING_CREDENTIAL',
  'MODEL_UNSUPPORTED', 'UNKNOWN_MODEL', 'UNSUPPORTED_CONTENT'])

/**
 * The terminal error as a fixed enum; the message itself is never read past "is there one".
 *
 * @param {unknown} message the worker's `terminal_error`
 * @param {unknown} code the worker's `terminal_error_code` (DSH LlmFailure.code)
 * @returns {'none'|'timeout'|'provider'|'other'}
 */
export function terminalErrorKind(message, code) {
  if (typeof message !== 'string') return 'none'
  if (code === 'TIMEOUT') return 'timeout'
  return typeof code === 'string' && PROVIDER_CODES.has(code) ? 'provider' : 'other'
}
