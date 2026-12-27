// One attempt owns its audit file. Never retain or page a copy outside the Java grant.
const MAX_PAGE_BYTES = 262_144
export const PAGE_TOO_LARGE = 'TOOL_EVIDENCE_TOO_LARGE'

/** @param {{evidence_too_large?: boolean}} audit */
export function requireDeliverableEvidence(audit) {
  if (audit.evidence_too_large === true) {
    throw Object.assign(new Error(PAGE_TOO_LARGE), { code: PAGE_TOO_LARGE })
  }
}

/**
 * The registered tool can only continue via a server-issued cursor. A local pointer or a
 * shortened JSON body would lose the evidence, outline and pagination contract.
 * @param {string} page
 * @param {() => void} rejectAttempt
 */
export function deliverEvidencePage(page, rejectAttempt) {
  if (Buffer.byteLength(page, 'utf8') > MAX_PAGE_BYTES) {
    rejectAttempt()
    throw Object.assign(new Error(PAGE_TOO_LARGE), { code: PAGE_TOO_LARGE })
  }
  return page
}
