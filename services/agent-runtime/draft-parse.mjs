/*
 * PF-PROMPT-01 C: turn a model reply into a draft object with exactly one extraction pass.
 *
 * Real providers wrap JSON in ```json fences or add a sentence before/after it. This module accepts
 * plain JSON, a fenced block, or the first balanced object embedded in prose. It never asks the
 * model to repair itself: a reply that yields no object is reported as a parse failure.
 */

/** @typedef {{draft: object | null, form: 'direct' | 'fence' | 'embedded' | null, error: string | null}} ParsedDraft */

const isObject = value => value !== null && typeof value === 'object' && !Array.isArray(value)

function tryParse(text) {
  try {
    const value = JSON.parse(text)
    return isObject(value) ? value : null
  } catch {
    return null
  }
}

/** First balanced {...} that respects strings and escapes; null when braces never balance. */
export function firstBalancedObject(text) {
  const start = text.indexOf('{')
  if (start < 0) return null
  let depth = 0
  let quoted = false
  let escaped = false
  for (let index = start; index < text.length; index++) {
    const char = text[index]
    if (quoted) {
      if (escaped) escaped = false
      else if (char === '\\') escaped = true
      else if (char === '"') quoted = false
      continue
    }
    if (char === '"') quoted = true
    else if (char === '{') depth++
    else if (char === '}') {
      depth--
      if (depth === 0) return text.slice(start, index + 1)
    }
  }
  return null
}

/** @returns {ParsedDraft} */
export function parseDraft(reply) {
  if (typeof reply !== 'string' || reply.trim().length === 0) return { draft: null, form: null, error: 'empty reply' }
  const text = reply.trim()
  // A top-level array is a list of drafts, which the contract does not accept; scanning inside it
  // would silently pick the first element and hide the shape error.
  if (text.startsWith('[')) return { draft: null, form: null, error: 'reply is an array, not an object' }

  if (text.startsWith('{')) {
    const direct = tryParse(text)
    if (direct) return { draft: direct, form: 'direct', error: null }
  }

  const fence = /```(?:json)?\s*([\s\S]*?)```/i.exec(text)
  if (fence) {
    const fenced = tryParse(fence[1].trim())
    if (fenced) return { draft: fenced, form: 'fence', error: null }
  }

  const balanced = firstBalancedObject(text)
  if (balanced) {
    const embedded = tryParse(balanced)
    if (embedded) return { draft: embedded, form: 'embedded', error: null }
    return { draft: null, form: 'embedded', error: 'balanced object is not valid JSON' }
  }

  // PF-MR2-08 A: an object that opens but never closes (a reply cut at the output ceiling) is a
  // different failure from prose with no object at all; the rejection diagnostics keep them apart.
  if (text.includes('{')) return { draft: null, form: null, error: 'object is not closed' }
  return { draft: null, form: null, error: 'no JSON object found' }
}
