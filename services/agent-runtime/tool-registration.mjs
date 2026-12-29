import {readFileSync} from 'node:fs'

/** Verify the actual inventory against the scenario registry, independently of the plugin's
 * declaration and self-check. Re-read after the run to catch changes before delivery. */
export function readToolInventory(auditPath, expectedTool) {
  let audit
  try {
    if (!auditPath) throw new Error('missing inventory path')
    audit = JSON.parse(readFileSync(auditPath, 'utf8'))
  } catch (cause) {
    throw Object.assign(new Error('tool inventory unavailable', {cause}), {code: 'TOOL_REGISTRATION_MISMATCH'})
  }
  const exact = names => Array.isArray(names) && names.length === 1 && names[0] === expectedTool
  if (!expectedTool || audit?.registration_ok !== true || !exact(audit.declared) || !exact(audit.visible)) {
    throw Object.assign(new Error('unexpected tool inventory'), {code: 'TOOL_REGISTRATION_MISMATCH'})
  }
  return audit
}
