import { createHash } from 'node:crypto'
import { readFileSync } from 'node:fs'
import { validReviewExecution } from './review-execution.mjs'

const schema = JSON.parse(readFileSync(new URL('./policy-snapshot.json', import.meta.url), 'utf8'))
const limits = schema.limits
const HEX64 = /^[0-9a-f]{64}$/

// Deterministic canonical JSON: objects sorted by key at every level, arrays keep order.
export function canonicalJson(value) {
  if (Array.isArray(value)) return `[${value.map(canonicalJson).join(',')}]`
  if (value && typeof value === 'object') {
    return `{${Object.keys(value).sort().map(key => `${JSON.stringify(key)}:${canonicalJson(value[key])}`).join(',')}}`
  }
  return JSON.stringify(value)
}

export function hashPolicySnapshot(snapshot) {
  const { contentHash, ...rest } = snapshot
  return createHash('sha256').update(canonicalJson(rest), 'utf8').digest('hex')
}

export function signPolicySnapshot(snapshot) {
  const { contentHash, ...rest } = snapshot
  return { ...rest, contentHash: hashPolicySnapshot(rest) }
}

// Verifies structure, the seven pinned versions, the self-hash and the deadline window.
export function verifyPolicySnapshot(snapshot) {
  if (!snapshot || typeof snapshot !== 'object' || Array.isArray(snapshot)) return fail('snapshot must be an object')
  for (const key of ['schemaVersion', 'semanticsVersion', 'contentHash', 'acceptedAt', 'initialDeadline', 'effectiveDeadline', 'windowReason', 'foreground', 'timeouts', 'context', 'business', 'model']) {
    if (!(key in snapshot)) return fail(`missing field: ${key}`)
  }
  if (snapshot.schemaVersion !== schema.schemaVersion) return fail(`invalid schemaVersion: ${String(snapshot.schemaVersion)}`)

  const accepted = instant(snapshot.acceptedAt)
  const initial = instant(snapshot.initialDeadline)
  const effective = instant(snapshot.effectiveDeadline)
  if (accepted === null) return fail('invalid acceptedAt')
  if (initial === null) return fail('invalid initialDeadline')
  if (effective === null) return fail('invalid effectiveDeadline')

  for (const path of schema.pinnedVersions) {
    const value = readPath(snapshot, path)
    if (typeof value !== 'string' || value.trim() === '') return fail(`missing version: ${path}`)
  }
  if (typeof snapshot.contentHash !== 'string' || !HEX64.test(snapshot.contentHash)) return fail('invalid contentHash: must be 64 lowercase hex chars')
  if (snapshot.contentHash !== hashPolicySnapshot(snapshot)) return fail('content hash mismatch: snapshot was modified without re-signing')

  if (!(initial > accepted)) return fail('initialDeadline must be after acceptedAt')
  if (initial - accepted > limits.initialDeadlineMaxMillis) return fail(`initialDeadline exceeds acceptedAt+${limits.initialDeadlineMaxMillis / 1000}s`)
  if (!(effective > accepted)) return fail('effectiveDeadline must be after acceptedAt')
  if (!schema.windowReasons.includes(snapshot.windowReason)) return fail(`invalid windowReason: ${String(snapshot.windowReason)}`)

  const window = snapshot.business.reportWindowMillis
  if (!Number.isInteger(window)) return fail('invalid business.reportWindowMillis')
  if (window < limits.reportWindowMinMillis || window > limits.reportWindowMaxMillis) return fail('business.reportWindowMillis out of range [60s, 6h]')

  if (snapshot.windowReason === 'FEEDBACK') {
    if (effective !== accepted + window) return fail('FEEDBACK effectiveDeadline must equal acceptedAt+reportWindowMillis')
  } else if (effective !== initial) {
    return fail(`${snapshot.windowReason} effectiveDeadline must equal initialDeadline`)
  }

  const f = snapshot.foreground
  if (!within(f?.maxCalls, limits.maxCalls)) return fail('foreground.maxCalls out of range')
  if (snapshot.business?.resources?.operation === 'REVIEW') {
    if (!validReviewExecution(snapshot.reviewExecution)) return fail('review execution missing or invalid')
    if (snapshot.reviewExecution.max_model_requests !== f.maxCalls || snapshot.reviewExecution.deadline_ms !== effective - accepted) return fail('review execution mismatch')
    if (typeof snapshot.model?.provider !== 'string' || !snapshot.model.provider.trim()) return fail('review provider missing')
  }
  if (!Number.isSafeInteger(f?.tokenLimit) || f.tokenLimit < 0) return fail('foreground.tokenLimit out of range')
  if (!within(f?.tokenReservation, limits.tokenReservation)) return fail('foreground.tokenReservation out of range')
  if (!within(f?.configuredTurns, limits.configuredTurns)) return fail('foreground.configuredTurns out of range')
  if (!within(f?.effectiveTurns, limits.effectiveTurns)) return fail('foreground.effectiveTurns out of range')
  if (!within(f?.consecutiveFailures, limits.consecutiveFailures)) return fail('foreground.consecutiveFailures out of range')

  const c = snapshot.context
  if (!within(c?.maxInputBytes, limits.maxInputBytes)) return fail('context.maxInputBytes out of range')
  if (!Number.isSafeInteger(c.maxHistoryBytes) || c.maxHistoryBytes < 0 || c.maxHistoryBytes > c.maxInputBytes) return fail('context.maxHistoryBytes out of range')
  if (!Number.isSafeInteger(c.recentMessages) || c.recentMessages < 0 || c.recentMessages > 1000) return fail('context.recentMessages out of range')
  if (!Number.isSafeInteger(c.recentBytes) || c.recentBytes < 0 || c.recentBytes > 4194304) return fail('context.recentBytes out of range')

  if (!snapshot.business || typeof snapshot.business.resources !== 'object' || Array.isArray(snapshot.business.resources)) return fail('invalid business.resources')
  for (const [key, value] of Object.entries(snapshot.business.resources)) {
    if (typeof value !== 'string' || value === '') return fail(`invalid business.resources.${key}`)
  }
  for (const key of ['id', 'name', 'revision', 'preparationRevision']) {
    if (typeof snapshot.model?.[key] !== 'string' || snapshot.model[key].trim() === '') return fail(`invalid model.${key}`)
  }
  return { ok: true }
}

// Extension semantics: STANDARD/PREPARATION move both deadlines; FEEDBACK moves the effective
// deadline inside the report window. Always re-signs, so the previous hash becomes stale.
export function finalizePolicySnapshot(snapshot, { deadline, reason, effectiveTurns, resources }) {
  if (!schema.windowReasons.includes(reason)) throw new Error(`invalid windowReason: ${reason}`)
  const accepted = instant(snapshot.acceptedAt)
  const effective = instant(deadline)
  if (accepted === null || effective === null) throw new Error('invalid finalize deadline')
  const next = {
    ...snapshot,
    windowReason: reason,
    foreground: { ...snapshot.foreground, ...(effectiveTurns === undefined ? {} : { effectiveTurns }) },
    business: { ...snapshot.business, ...(resources === undefined ? {} : { resources }) }
  }
  if (reason === 'FEEDBACK') next.effectiveDeadline = new Date(effective).toISOString()
  else {
    next.initialDeadline = new Date(effective).toISOString()
    next.effectiveDeadline = new Date(effective).toISOString()
  }
  delete next.contentHash
  return signPolicySnapshot(next)
}

export function runPolicySnapshotCases(cases) {
  let count = 0
  for (const item of cases.cases) {
    const result = applyPolicyCase(cases.base, item)
    if (result.ok !== (item.expect === 'ok')) {
      throw new Error(`policy-snapshot case ${item.name}: expected ${item.expect}, got ${result.ok ? 'ok' : result.error}`)
    }
    if (!result.ok && item.errorIncludes && !result.error.includes(item.errorIncludes)) {
      throw new Error(`policy-snapshot case ${item.name}: error "${result.error}" does not mention "${item.errorIncludes}"`)
    }
    if (item.expect === 'ok' && item.hashChanged) {
      if (result.snapshot.contentHash === signPolicySnapshot(cases.base).contentHash) throw new Error(`policy-snapshot case ${item.name}: hash did not change`)
      const stale = verifyPolicySnapshot({ ...result.snapshot, contentHash: signPolicySnapshot(cases.base).contentHash })
      if (stale.ok) throw new Error(`policy-snapshot case ${item.name}: stale hash was accepted`)
    }
    count++
  }
  return count
}

function applyPolicyCase(base, item) {
  if (item.op === 'valid') return verifyPolicySnapshot(signPolicySnapshot(structuredClone(base)))
  if (item.op === 'finalize') {
    const next = finalizePolicySnapshot(signPolicySnapshot(structuredClone(base)), item.finalize)
    return { ...verifyPolicySnapshot(next), snapshot: next }
  }
  const draft = structuredClone(base)
  if (item.op === 'remove') removePath(draft, item.path)
  else writePath(draft, item.path, item.value)
  if (item.reSign) return verifyPolicySnapshot(signPolicySnapshot(draft))
  return verifyPolicySnapshot({ ...draft, contentHash: signPolicySnapshot(base).contentHash })
}

function instant(value) {
  if (typeof value !== 'string') return null
  const parsed = Date.parse(value)
  return Number.isFinite(parsed) ? parsed : null
}

function within(value, [min, max]) {
  return Number.isSafeInteger(value) && value >= min && value <= max
}

function readPath(target, path) {
  return path.split('.').reduce((node, key) => (node == null ? undefined : node[key]), target)
}

function writePath(target, path, value) {
  const keys = path.split('.')
  const last = keys.pop()
  const node = keys.reduce((current, key) => current[key], target)
  node[last] = value
}

function removePath(target, path) {
  const keys = path.split('.')
  const last = keys.pop()
  const node = keys.reduce((current, key) => current[key], target)
  delete node[last]
}

function fail(error) {
  return { ok: false, error }
}
