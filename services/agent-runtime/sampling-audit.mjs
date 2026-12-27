/*
 * PF-DETERMINISM-01 A: read back what the sampling plugin actually did.
 *
 * The plugin writes `PF_SAMPLING_FILE`; the worker reads it after the run. The rule is deliberately
 * one-sided: a live attempt without a positive request count fails, because "we mounted the plugin"
 * and "the request carried the value" are different claims and only the second one matters.
 */
import { readFileSync } from 'node:fs'

/** @typedef {{source?: string, temperature?: number|null, applied?: boolean, requests?: number, mounted?: boolean, apply_error?: string}} SamplingAudit */

/** @param {string|undefined} path @returns {SamplingAudit|null} */
export function readSamplingAudit(path) {
  if (!path) return null
  try { return JSON.parse(readFileSync(path, 'utf8')) } catch { return null }
}

/**
 * Why a live attempt cannot be trusted as deterministic.
 * @param {SamplingAudit|null} audit
 * @param {boolean} live
 * @returns {null | 'SAMPLING_NOT_APPLIED' | 'SAMPLING_INVALID'}
 */
export function samplingProblem(audit, live) {
  if (!live) return null
  if (!audit) return 'SAMPLING_NOT_APPLIED'
  if (typeof audit.apply_error === 'string') return 'SAMPLING_INVALID'
  if (audit.applied !== true) return 'SAMPLING_NOT_APPLIED'
  if (!Number.isSafeInteger(audit.requests) || audit.requests < 1) return 'SAMPLING_NOT_APPLIED'
  if (typeof audit.temperature !== 'number') return 'SAMPLING_NOT_APPLIED'
  return null
}

/**
 * A provider that rejects the field must fail the attempt, not be retried into a silent default.
 * DSH wraps provider HTTP failures as LlmError with the provider text in `message`, so the check
 * walks the cause chain and only matches when the text names the sampling field.
 * @param {unknown} error
 */
export function isSamplingRejection(error) {
  const seen = new Set()
  let current = error
  for (let depth = 0; depth < 4 && current && typeof current === 'object' && !seen.has(current); depth += 1) {
    seen.add(current)
    const message = String(/** @type {{message?: unknown}} */ (current).message ?? '')
    if (/temperature/i.test(message) && /unsupported|invalid|unrecogni[sz]ed|not support|extra field|unknown (?:field|parameter)/i.test(message)) return true
    current = /** @type {{cause?: unknown}} */ (current).cause
  }
  return false
}
