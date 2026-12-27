// PF-LV-M1 M16 (JS half): structure rules of error-codes.json, the same rules ErrorCodes.java enforces at
// startup. The web test reads the file once through this function; the Java test reads it once through
// ErrorCodes. Returns a list of problems; an empty list means the table is usable.

export const ERROR_CODES_VERSION = 'error-codes-1'
export const CODE_PATTERN = /^[A-Z][A-Z0-9_]{1,39}$/
const FALLBACK = /^HTTP_[0-9]+$/
const CJK = /[\u4e00-\u9fff]/
const TOP_LEVEL = new Set(['version', 'http', 'job'])
const ENTRY_FIELDS = new Set(['code', 'status', 'message_zh', 'legacy_reasons'])

/** @param {any} doc parsed error-codes.json @returns {string[]} */
export function validateErrorCodes(doc) {
  const problems = []
  if (!doc || typeof doc !== 'object' || Array.isArray(doc)) return ['top level must be an object']
  for (const name of Object.keys(doc)) if (!TOP_LEVEL.has(name)) problems.push(`unknown top-level field ${name}`)
  if (doc.version !== ERROR_CODES_VERSION) problems.push(`version must be ${ERROR_CODES_VERSION}`)
  if (!Array.isArray(doc.job)) problems.push('job must be an array')
  if (!Array.isArray(doc.http) || doc.http.length === 0) {
    problems.push('http must be a non-empty array')
    return problems
  }
  const codes = new Set()
  const legacyOwners = new Map()
  doc.http.forEach((entry, index) => {
    const code = typeof entry?.code === 'string' ? entry.code : ''
    const label = code || `http[${index}]`
    if (!entry || typeof entry !== 'object' || Array.isArray(entry)) { problems.push(`${label} must be an object`); return }
    for (const name of Object.keys(entry)) if (!ENTRY_FIELDS.has(name)) problems.push(`${label} has unknown field ${name}`)
    if (!CODE_PATTERN.test(code)) problems.push(`${label} code must match ${CODE_PATTERN.source}`)
    else if (FALLBACK.test(code)) problems.push(`${label} is a fallback code and must not be registered`)
    else if (codes.has(code)) problems.push(`duplicate code ${code}`)
    if (!Number.isInteger(entry.status) || entry.status < 400 || entry.status > 599) problems.push(`${label} status must be an integer 400-599`)
    const message = typeof entry.message_zh === 'string' ? entry.message_zh : ''
    if (!message.trim() || !CJK.test(message)) problems.push(`${label} message_zh must be non-empty Chinese`)
    if (code && message.includes(code)) problems.push(`${label} message_zh repeats its code`)
    if ('legacy_reasons' in entry) {
      if (!Array.isArray(entry.legacy_reasons)) problems.push(`${label} legacy_reasons must be an array`)
      else for (const reason of entry.legacy_reasons) {
        if (typeof reason !== 'string' || !reason.trim()) { problems.push(`${label} has a blank legacy reason`); continue }
        if (legacyOwners.has(reason)) problems.push(`legacy reason "${reason}" appears under both ${legacyOwners.get(reason)} and ${label}`)
        else legacyOwners.set(reason, label)
        if (message.includes(reason)) problems.push(`${label} message_zh repeats its legacy reason`)
      }
    }
    codes.add(code)
  })
  for (const reason of legacyOwners.keys()) if (codes.has(reason)) problems.push(`legacy reason "${reason}" is also a code`)
  for (const anchor of ['BAD_REQUEST', 'INTERNAL_SERVER_ERROR']) if (!codes.has(anchor)) problems.push(`fallback anchor ${anchor} is missing`)
  return problems
}
