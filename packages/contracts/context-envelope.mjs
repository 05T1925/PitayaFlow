import { readFileSync } from 'node:fs'

const schema = JSON.parse(readFileSync(new URL('./context-envelope.json', import.meta.url), 'utf8'))
const SLOTS = new Map(schema.slots.map((item, index) => [item.key, { ...item, index }]))
const TOP_LEVEL = new Set(['schemaVersion', 'phase', 'policyVersion', 'parts'])
const PART_FIELDS = new Set(['slot', 'revision', 'payload'])
const REVISION = new RegExp(schema.revisionPattern)
const isObject = value => value !== null && typeof value === 'object' && !Array.isArray(value)

export const envelopeVersion = schema.schemaVersion
export const slotNames = schema.slots.map(item => item.key)

// Returns {ok:true, value} with parts normalised to the declared slot order, or
// {ok:false, error} naming the offending slot or field. Never coerces a bad slot.
export function validateContextEnvelope(input) {
  if (!isObject(input)) return fail('context envelope must be an object')
  for (const key of Object.keys(input)) if (!TOP_LEVEL.has(key)) return fail(`unknown field: ${key}`)
  if (input.schemaVersion !== schema.schemaVersion) return fail(`invalid schemaVersion: ${String(input.schemaVersion)}`)
  if (!schema.phases.includes(input.phase)) return fail(`invalid phase: ${String(input.phase)}`)
  if (typeof input.policyVersion !== 'string' || input.policyVersion.trim() === '') return fail('invalid policyVersion: must be non-empty')
  if (!Array.isArray(input.parts)) return fail('invalid parts: must be an array')

  const seen = new Map()
  for (const part of input.parts) {
    if (!isObject(part)) return fail('invalid part: must be an object')
    for (const key of Object.keys(part)) if (!PART_FIELDS.has(key)) return fail(`unknown part field: ${key}`)
    if (typeof part.slot !== 'string' || !SLOTS.has(part.slot)) return fail(`unknown slot: ${String(part.slot)}`)
    if (seen.has(part.slot)) return fail(`duplicate slot: ${part.slot}`)
    if (typeof part.revision !== 'string' || !REVISION.test(part.revision)) return fail(`invalid revision for slot ${part.slot}`)
    if (!isObject(part.payload)) return fail(`invalid payload for slot ${part.slot}: must be an object`)
    if (Object.keys(part.payload).length === 0) return fail(`empty payload for slot ${part.slot}: omit empty slots`)
    seen.set(part.slot, part)
  }
  for (const slot of schema.slots) {
    if (slot.required && !seen.has(slot.key)) return fail(`missing required slot: ${slot.key}`)
  }

  const parts = [...seen.values()]
    .sort((a, b) => SLOTS.get(a.slot).index - SLOTS.get(b.slot).index)
    .map(part => ({ slot: part.slot, trust: SLOTS.get(part.slot).trust, revision: part.revision, payload: part.payload }))
  return { ok: true, value: { schemaVersion: input.schemaVersion, phase: input.phase, policyVersion: input.policyVersion, parts } }
}

export function trustOf(slot) {
  return SLOTS.get(slot)?.trust ?? null
}

export function runContextEnvelopeCases(cases) {
  for (const item of cases) {
    const result = validateContextEnvelope(item.value)
    if (result.ok !== item.valid) throw new Error(`context-envelope case ${item.name}: expected valid=${item.valid}, got ${result.ok}${result.ok ? '' : ` (${result.error})`}`)
    if (!item.valid && item.errorIncludes && !String(result.error).includes(item.errorIncludes)) {
      throw new Error(`context-envelope case ${item.name}: error "${result.error}" does not mention "${item.errorIncludes}"`)
    }
  }
  return cases.length
}

function fail(error) {
  return { ok: false, error }
}
