const unknown = 'unrecorded'

function tokenCount(value) {
  return Number.isSafeInteger(value) && value >= 0 ? value : null
}

// DSH TokenUsage counters are disjoint. In particular, cache hits are not part of inputTokens.
// Both reporting paths expose aggregate input, with cache reads as a subset of that aggregate.
export function dshUsage(usage) {
  const uncached = tokenCount(usage?.inputTokens)
  const output = tokenCount(usage?.outputTokens)
  const cached = tokenCount(usage?.cacheReadTokens ?? 0)
  const written = tokenCount(usage?.cacheWriteTokens ?? 0)
  if (uncached === null || output === null || cached === null || written === null) return null
  const input = uncached + cached + written
  const total = input + output
  if (!Number.isSafeInteger(total) || (usage.totalTokens !== undefined && usage.totalTokens !== total)) return null
  return { input, output, total, cached }
}

/** Keep provider observations separate from request/replay identifiers supplied by DSH. */
export function collectRunObservations(events) {
  const messages = Array.isArray(events) ? events.filter(event => event?.type === 'assistant/message') : []
  const perMessage = messages.map(event => {
    const usage = event?.data?.usage
    return tokenCount(usage?.totalTokens) === null ? null : dshUsage(usage)
  })
  // If any completed assistant response lacks provider counters, omit the aggregate rather than
  // publishing a partial total. Stream chunk usage is intentionally ignored to avoid double count.
  const usage = messages.length > 0 && perMessage.every(Boolean)
    ? perMessage.reduce((sum, item) => ({ input: sum.input + item.input,
      output: sum.output + item.output, total: sum.total + item.total }), { input: 0, output: 0, total: 0 })
    : null
  if (usage && Object.values(usage).some(value => !Number.isSafeInteger(value))) return { response_model: unknown }

  // On pinned DSH, model/source/replay fields are copied from request config; the provider's
  // response-side model is dropped by the adapter and cannot be truthfully populated here.
  return { response_model: unknown, ...(usage ? { usage } : {}) }
}
