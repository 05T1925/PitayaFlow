/*
 * PF-LV-13: the scripted video-qa model, without the DSH adapter around it, so a plain node test can
 * check every step. pf-scripted-model.mjs is the only production caller and is mounted only by
 * controlled.patch.yml; the live bundle never loads it.
 *
 * Input is the conversation so far as [{role, text, isError}] (tool results only matter). Each step is
 * either another tool call or the final draft. Scenarios (PF_SCENARIO):
 *   success       read, follow next_cursor to the end, cite the top hit (or NO_EVIDENCE if none);
 *   qa-query3     three query calls (限流, 排队, 下游): the third is refused with QUERY_BUDGET_EXCEEDED,
 *                 then answer from what was served (fixture-specific words, see VideoQaDshTest);
 *   qa-tool-loop  four plain calls (one over clamp(pages + 2, 3, 8) for a one-page window), then answer;
 *   qa-model-loop never answers, so the request guard stops it at the model round limit.
 */

const QUERIES = ['限流', '排队', '下游']

/** Parsed tool payloads in order; refused calls are kept as {error} so step counting stays exact. */
function toolPayloads(messages) {
  return messages.filter(message => message?.role === 'tool').map(message => {
    if (message.isError) return { error: String(message.text ?? '') }
    try { return JSON.parse(message.text) } catch { return { error: 'unparsable tool result' } }
  })
}

function referenceUnits(payload) {
  const part = payload?.context_envelope?.parts?.find(item => item?.slot === 'reference_context')
  return { units: Array.isArray(part?.payload?.units) ? part.payload.units : [], hits: Array.isArray(part?.payload?.hits) ? part.payload.hits : [] }
}

/** The first hit any served page named, with the text the server returned for it. */
function answerFrom(payloads) {
  const texts = new Map()
  const hits = []
  for (const payload of payloads) {
    const { units, hits: pageHits } = referenceUnits(payload)
    for (const unit of units) if (typeof unit?.unit_id === 'string') texts.set(unit.unit_id, String(unit.text ?? ''))
    for (const hit of pageHits) if (!hits.includes(hit)) hits.push(hit)
  }
  const top = hits.find(id => texts.has(id))
  if (!top) return { status: 'NO_EVIDENCE', sentences: [] }
  return { status: 'ANSWERED', sentences: [{ text: [...texts.get(top)].slice(0, 120).join(''), cites: [top] }] }
}

/**
 * @param {string} scenario PF_SCENARIO
 * @param {Array<{role: string, text?: string, isError?: boolean}>} messages
 * @returns {{type: 'call', args: object} | {type: 'answer', draft: object}}
 */
export function nextVideoQaStep(scenario, messages) {
  const payloads = toolPayloads(messages)
  const calls = payloads.length
  if (scenario === 'qa-model-loop') return { type: 'call', args: {} }
  if (scenario === 'qa-query3') {
    if (calls < QUERIES.length) return { type: 'call', args: { query: QUERIES[calls] } }
    return { type: 'answer', draft: answerFrom(payloads) }
  }
  if (scenario === 'qa-tool-loop') {
    if (calls < 4) return { type: 'call', args: {} }
    return { type: 'answer', draft: answerFrom(payloads) }
  }
  if (calls === 0) return { type: 'call', args: {} }
  const last = payloads.at(-1)
  if (!last.error && typeof last.next_cursor === 'string' && last.next_cursor.length > 0) return { type: 'call', args: { cursor: last.next_cursor } }
  return { type: 'answer', draft: answerFrom(payloads) }
}
