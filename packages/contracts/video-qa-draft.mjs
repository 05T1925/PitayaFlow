/*
 * PF-LV-13 gate 5, worker side: the structure of a video-qa draft. Only the shape is checked here; which
 * sentences survive (served set, foreign units, NO_EVIDENCE, quote/time back-fill) is decided by the
 * server in VideoQaDraft.java, which reads the same limits from video-qa-draft.json.
 *
 * Unknown keys are not an error: the server discards everything except `text` and `cites`, so a model
 * that also writes a time or a quote is ignored, not rejected.
 */
import { readFileSync } from 'node:fs'

export const VIDEO_QA_DRAFT = JSON.parse(readFileSync(new URL('./video-qa-draft.json', import.meta.url), 'utf8'))
const CITE = new RegExp(VIDEO_QA_DRAFT.cite_pattern)
const isObject = value => value !== null && typeof value === 'object' && !Array.isArray(value)

/** @returns {null | 'invalid_draft_structure'} */
export function videoQaDraftProblem(draft) {
  return videoQaFieldProblems(draft).length === 0 ? null : 'invalid_draft_structure'
}

/** Field names only (never text), capped by the caller; used for the bridge diagnostic line. */
export function videoQaFieldProblems(draft) {
  if (!isObject(draft)) return [{ field: 'draft' }]
  const problems = []
  if (!VIDEO_QA_DRAFT.statuses.includes(draft.status)) problems.push({ field: 'status' })
  if (!Array.isArray(draft.sentences)) return [...problems, { field: 'sentences' }]
  if (draft.sentences.length > VIDEO_QA_DRAFT.max_sentences) problems.push({ field: 'sentences', reason: 'too_many' })
  draft.sentences.forEach((sentence, index) => {
    if (!isObject(sentence)) { problems.push({ sentence: index + 1, field: 'sentence' }); return }
    const text = sentence.text
    if (typeof text !== 'string' || text.trim() === '' || [...text].length > VIDEO_QA_DRAFT.max_text_chars) problems.push({ sentence: index + 1, field: 'text' })
    if (!Array.isArray(sentence.cites) || sentence.cites.length > VIDEO_QA_DRAFT.max_cites ||
        sentence.cites.some(cite => typeof cite !== 'string' || !CITE.test(cite))) problems.push({ sentence: index + 1, field: 'cites' })
  })
  return problems
}
