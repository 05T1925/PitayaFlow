import { readFileSync } from 'node:fs'

const schema = JSON.parse(readFileSync(new URL('./s2-review-protocol.json', import.meta.url), 'utf8')).review_draft
/*
 * PF-CONSISTENCY-01 A: `field_limits` is the only place a length or item cap is written down.
 * The Java validator (services/backend/ReviewDraftContract) reads the same block from the same
 * file, because two private copies of "advice must be short" disagreed: this side required a
 * non-empty string with no upper bound, the server allowed an empty one and capped it at 500.
 * A draft could therefore pass one gate and fail the other, which is what made 2 of 8 real runs
 * end in `invalid_draft_structure`. A field with no entry has no cap; there are no defaults here.
 */
const limits = schema.field_limits ?? {}
const object = value => value !== null && typeof value === 'object' && !Array.isArray(value)
const withinChars = (limit, value) => limit?.max_chars === undefined || value.length <= limit.max_chars
const withinItems = (limit, value) => {
  if (limit?.max_items !== undefined && value.length > limit.max_items) return false
  if (limit?.item_max_chars === undefined) return true
  return value.every(item => typeof item === 'string' && item.trim().length > 0 && item.length <= limit.item_max_chars)
}

/**
 * One field, one reading.
 *
 * `string` is a non-blank string, `text` is a string that may be empty ("this question has no
 * advice to give" is a product state, not a broken draft), `array` is an array, `integer` is a
 * non-negative safe integer and anything else is an object. The field's `field_limits` entry adds
 * the caps.
 *
 * @param {string} key field name as written in the contract, including any `practice_` prefix
 * @param {string} kind declared kind
 * @param {any} value the untrusted value
 * @returns {boolean}
 */
function fieldOk(key, kind, value) {
  const limit = limits[key]
  if (kind === 'string') return typeof value === 'string' && value.trim().length > 0 && withinChars(limit, value)
  if (kind === 'text') return typeof value === 'string' && withinChars(limit, value)
  if (kind === 'integer') return Number.isSafeInteger(value) && value >= 0
  if (kind === 'array') {
    if (!Array.isArray(value) || value.length > (limit?.max_items ?? Infinity)) return false
    if (key === 'covered_points') return value.every(item => typeof item === 'string'
      ? item.trim().length > 0 && item.length <= (limit?.item_max_chars ?? Infinity)
      : object(item) && typeof item.summary === 'string' && item.summary.trim().length > 0 && item.summary.length <= limits.covered_point_summary.max_chars
        && typeof item.segment_id === 'string' && item.segment_id.trim().length > 0 && item.segment_id.length <= limits.covered_point_summary.max_chars
        && typeof item.quote === 'string' && item.quote.trim().length > 0 && item.quote.length <= limits.covered_point_quote.max_chars
        && Object.keys(item).every(name => ['summary', 'segment_id', 'quote'].includes(name)))
    return withinItems(limit, value)
  }
  return object(value)
}

// The limits are keyed by the contract name, so a nested shape passes its prefix and both sides
// look up the same entry (`practice_goal`, `material_quote`).
const fields = (value, required, prefix = '') => object(value) &&
  Object.entries(required).every(([key, kind]) => fieldOk(prefix + key, kind, value[key]))

const MATERIAL_REF = { material_id: 'string', revision: 'integer', sha256: 'string', quote: 'string' }
const PRACTICE_CARD = schema.practice_card_required
// PF-MR2-05 B (D21): the comparison of a saved text practice draft with this question's gaps.
const PRACTICE_FEEDBACK = schema.practice_feedback_required
// practice_targets is structurally a bounded array. Element type and gap range are semantic
// rules: invalid entries downgrade one card (PracticeCardRules/practiceLinkProblem), not a report.

/**
 * PF-STABLE-01 A/B: structural gate only.
 *
 * A review draft is structurally sound when the top level, one question per outline group and the
 * declared question fields are present. Reference contents are deliberately not inspected here:
 * the server resolves each `segment_id` against the transcript revision and the pages this attempt
 * actually served, drops the ones that fail and counts them. A single bad quote must not void a
 * whole review, so it cannot be a structural failure.
 *
 * @param {any} draft
 * @param {number|null} expectedQuestions number of outline groups, when the source returned an outline
 * @returns {string|null} null when publishable, otherwise a named structural reason
 */
export function reviewDraftProblem(draft, expectedQuestions = null) {
  if (!fields(draft, schema.required)) return 'invalid_draft_structure'
  if (draft.questions.length === 0) return 'EMPTY_QUESTIONS'
  const outlineGroups = Array.isArray(expectedQuestions) ? expectedQuestions : null
  const expectedCount = outlineGroups?.length ?? expectedQuestions
  if (Number.isSafeInteger(expectedCount) && draft.questions.length !== expectedCount) return 'QUESTION_COUNT_MISMATCH'
  if (outlineGroups && reviewDraftOutlineMismatchIndex(draft, outlineGroups) !== null) return 'QUESTION_OUTLINE_MISMATCH'
  return draftFieldProblems(draft).length === 0 ? null : 'invalid_draft_structure'
}

/** Return the zero-based question index whose citations cross the corresponding outline group. */
export function reviewDraftOutlineMismatchIndex(draft, outlineGroups) {
  if (!Array.isArray(outlineGroups) || !Array.isArray(draft?.questions)) return null
  const mismatch = draft.questions.findIndex((question, index) => {
    const questionIds = outlineGroups[index]?.question_ids
    if (!Array.isArray(questionIds) || !Array.isArray(question?.question_refs)) return false
    const allowed = new Set(questionIds)
    return question.question_refs.some(ref => typeof ref?.segment_id !== 'string' || !allowed.has(ref.segment_id))
  })
  return mismatch < 0 ? null : mismatch
}

/**
 * PF-STATUS-01: name the fields that broke the structural gate.
 *
 * The gate used to answer with one opaque string, which is enough for a pass/fail decision but not
 * for telling a reader whether the model forgot a field or sent a status we no longer accept. This
 * returns field names only (never text), capped by the caller.
 *
 * @param {any} draft
 * @returns {Array<{question: number|null, field: string, expected: string}>}
 */
export function draftFieldProblems(draft) {
  const problems = []
  for (const [index, question] of (Array.isArray(draft?.questions) ? draft.questions : []).entries()) {
    for (const [key, kind] of Object.entries(schema.question_required)) {
      if (!fieldOk(key, kind, question?.[key])) problems.push({ question: index + 1, field: key, expected: kind })
    }
    // PF-STATUS-01 A: status is derived from the transcript by the server. A draft that carries
    // one is trying to answer a question we no longer ask, so it fails instead of being ignored.
    if (question?.status !== undefined) problems.push({ question: index + 1, field: 'status', expected: 'absent' })
    if (question?.material_background !== undefined) {
      if (!fieldOk('material_background', 'array', question.material_background) ||
          !question.material_background.every(ref => fields(ref, MATERIAL_REF, 'material_') &&
            Object.keys(ref).every(key => Object.hasOwn(MATERIAL_REF, key)))) {
        problems.push({ question: index + 1, field: 'material_background[]', expected: 'material_id/revision/sha256/quote' })
      }
    }
    if (question?.practice_card !== undefined) {
      if (!fields(question.practice_card, PRACTICE_CARD, 'practice_') ||
          !Object.keys(question.practice_card).every(key => Object.hasOwn(PRACTICE_CARD, key))) {
        problems.push({ question: index + 1, field: 'practice_card', expected: 'complete' })
      }
      if (!Object.hasOwn(schema.practice_kinds, question.practice_card?.practice_kind)) {
        problems.push({ question: index + 1, field: 'practice_kind', expected: Object.keys(schema.practice_kinds).join('|') })
      }
    }
    if (question?.revised_answer !== undefined && !fieldOk('revised_answer', 'text', question.revised_answer)) {
      problems.push({ question: index + 1, field: 'revised_answer', expected: 'text' })
    }
    // Structure only; whether the draft revision and gap indices fit is practiceFeedbackOutcome's job.
    if (question?.practice_feedback !== undefined && (!fields(question.practice_feedback, PRACTICE_FEEDBACK, 'practice_feedback_') ||
        !Object.keys(question.practice_feedback).every(key => Object.hasOwn(PRACTICE_FEEDBACK, key)))) {
      problems.push({ question: index + 1, field: 'practice_feedback', expected: Object.keys(PRACTICE_FEEDBACK).join('/') })
    }
    if (question?.quality_diagnosis !== undefined) {
      const diagnosis = question.quality_diagnosis
      const flags = ['ON_TOPIC', 'PARTIALLY_OFF_TOPIC', 'OFF_TOPIC', 'UNCERTAIN']
      const tiers = ['SOLID', 'NEEDS_DEPTH', 'HIGH_RISK', 'INSUFFICIENT_EVIDENCE']
      const valid = object(diagnosis)
        && typeof diagnosis.question_intent === 'string' && diagnosis.question_intent.trim().length > 0 && diagnosis.question_intent.length <= limits.quality_question_intent.max_chars
        && flags.includes(diagnosis.relevance_flag)
        && Array.isArray(diagnosis.technical_risks) && withinItems(limits.quality_technical_risks, diagnosis.technical_risks)
        && Array.isArray(diagnosis.star_gaps) && withinItems(limits.quality_star_gaps, diagnosis.star_gaps)
        && tiers.includes(diagnosis.diagnostic_tier)
        && Object.keys(diagnosis).every(name => ['question_intent', 'relevance_flag', 'technical_risks', 'star_gaps', 'diagnostic_tier'].includes(name))
      if (!valid) problems.push({ question: index + 1, field: 'quality_diagnosis', expected: 'valid object' })
    }
  }
  return problems
}

/** Boolean wrapper kept for the shared contract check. */
export function validReviewDraft(draft, expectedQuestions = null) {
  return reviewDraftProblem(draft, expectedQuestions) === null
}

// The structural gate accepts an array even when one target is unusable: Java then downgrades only
// that question's practice card. These shared cases keep the JS interpretation aligned with it.
export function practiceLinkProblem(card, gaps, questionTexts) {
  if (card.practice_targets.some(index => !Number.isSafeInteger(index) || index < 0 || index >= gaps.length))
    return 'PRACTICE_TARGET_OUT_OF_RANGE'
  const normalize = text => [...String(text).normalize('NFKC')].filter(char => /[\p{L}\p{N}]/u.test(char)).join('').toLowerCase()
  const eligible = (raw, value) => [...value].length >= 12 &&
    !/^[\p{Script=Latin}\p{N}]+$/u.test(String(raw).normalize('NFKC').replace(/[\p{P}\p{S}]/gu, '').trim())
  const deeper = normalize(card.follow_up_deeper)
  if (deeper === normalize(card.follow_up)) return 'PRACTICE_FOLLOW_UP_NOT_DEEPER'
  if (questionTexts.some(text => {
    const original = normalize(text)
    return original && deeper && (original === deeper ||
      (eligible(text, original) && eligible(card.follow_up_deeper, deeper) &&
        (original.includes(deeper) || deeper.includes(original))))
  })) return 'PRACTICE_FOLLOW_UP_NOT_DEEPER'
  return null
}

export const PRACTICE_FEEDBACK_REASONS = Object.freeze({
  WITHOUT_DRAFT: 'PRACTICE_FEEDBACK_WITHOUT_DRAFT',
  INVALID: 'PRACTICE_FEEDBACK_INVALID',
  MISSING: 'PRACTICE_FEEDBACK_MISSING',
})

/**
 * PF-MR2-05 B (D21): what the server does with one question's practice_feedback.
 *
 * The structural gate has already accepted the field's shape. This decides, for one question,
 * whether the feedback is kept and which reason degrades the question otherwise. Java
 * (PracticeCardRules.feedbackOutcome) reads the same shared cases.
 *
 * @param {{feedback?: any, gaps: any[], answer?: {revision:number}|null, status?: string}} input
 * @returns {{keep: boolean, reason: string|null}}
 */
export function practiceFeedbackOutcome({ feedback, gaps, answer, status }) {
  // A question without an answer has nothing to compare; the practice card is cleared too.
  if (status === 'no_answer') return { keep: false, reason: null }
  if (!answer) return feedback === undefined ? { keep: false, reason: null } : { keep: false, reason: PRACTICE_FEEDBACK_REASONS.WITHOUT_DRAFT }
  if (feedback === undefined) return { keep: false, reason: PRACTICE_FEEDBACK_REASONS.MISSING }
  const invalid = { keep: false, reason: PRACTICE_FEEDBACK_REASONS.INVALID }
  if (feedback.draft_revision !== answer.revision) return invalid
  const total = Array.isArray(gaps) ? gaps.length : 0
  const seen = new Set()
  for (const index of [...feedback.addressed_gaps, ...feedback.remaining_gaps]) {
    // Every gap is classified exactly once: out of range, repeated or shared indices are invalid.
    if (!Number.isSafeInteger(index) || index < 0 || index >= total || seen.has(index)) return invalid
    seen.add(index)
  }
  return seen.size === total ? { keep: true, reason: null } : invalid
}
