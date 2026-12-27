import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'
import { validateDraft } from './validate-draft.mjs'
import { runContextEnvelopeCases } from './context-envelope.mjs'
import { runPolicySnapshotCases, hashPolicySnapshot } from './policy-snapshot.mjs'
import { registryToolNames, runToolCatalogCases } from './tool-catalog.mjs'
import { generateToolCatalog, normalizeSource, serializeToolCatalog } from './tool-catalog-snapshot.mjs'
import { runEvidenceFallbackCases } from './evidence-fallback.mjs'

const read = name => JSON.parse(readFileSync(new URL(name, import.meta.url), 'utf8'))

const fixture = JSON.parse(readFileSync(new URL('./synthetic-case.json', import.meta.url), 'utf8'))
const draft = { case_id: fixture.case_id, transcript_revision: fixture.transcript_revision,
  assessment: 'Synthetic', citation: { transcript_revision: fixture.transcript_revision, segment_id: 'seg-1', start_ms: 1000, end_ms: 4200 } }
assert.equal(validateDraft(draft, fixture).usable, true)
for (const malformed of [
  null, [], {},
  { ...draft, assessment: undefined },
  { ...draft, assessment: '   ' },
  { ...draft, assessment: 42 },
  { ...draft, case_id: [] },
  { ...draft, citation: null },
  { ...draft, citation: [] },
  { ...draft, citation: { ...draft.citation, segment_id: '' } },
  { ...draft, citation: { ...draft.citation, start_ms: '1000' } },
  { ...draft, citation: { ...draft.citation, end_ms: null } },
]) assert.equal(validateDraft(malformed, fixture).reason, 'invalid_draft_structure')
for (const changed of [
  { transcript_revision: 'old' },
  { citation: { ...draft.citation, segment_id: 'missing' } },
  { citation: { ...draft.citation, end_ms: 5000 } },
  { citation: { ...draft.citation, start_ms: 4200 } },
  { citation: { ...draft.citation, transcript_revision: 'old' } },
]) assert.equal(validateDraft({ ...draft, ...changed }, fixture).usable, false)
assert.equal(validateDraft(draft, { ...fixture, speaker_status: 'unknown' }).reason, 'speaker_pending_confirmation')

// Governance contract suites (context envelope, policy snapshot, tool catalog, evidence fallback).
const envelope = runContextEnvelopeCases(read('./context-envelope-cases.json'))
const policy = runPolicySnapshotCases(read('./policy-snapshot-cases.json'))
const toolFixture = read('./tool-catalog-cases.json')
const tool = runToolCatalogCases(toolFixture)
const evidence = runEvidenceFallbackCases(read('./evidence-fallback-cases.json'))
// PF-JUDGE-01 D: every degradation reason the UI can show has one contracted code and one label.
const degradations = read('./review-degradation-reasons.json').reasons
assert.ok(Object.keys(degradations).length > 0, 'review degradation reasons must not be empty')
const practiceCodes = new Set(['PRACTICE_REPEATS_QUESTION', 'PRACTICE_SOURCE_MISMATCH',
  'PRACTICE_TARGET_OUT_OF_RANGE', 'PRACTICE_FOLLOW_UP_NOT_DEEPER'])
const namedCodes = new Set([...practiceCodes, 'MATERIAL_NONE_CITED', 'NO_ANSWER_NO_PRACTICE',
  'INTERNAL_REFERENCE_IN_TEXT', 'FIELD_LABEL_IN_TEXT',
  // PF-MR2-05 B (D21): practice-draft comparison reasons; they degrade the feedback, not the card.
  'PRACTICE_FEEDBACK_WITHOUT_DRAFT', 'PRACTICE_FEEDBACK_INVALID', 'PRACTICE_FEEDBACK_MISSING'])
for (const code of practiceCodes) assert.ok(Object.hasOwn(degradations, code), `missing practice reason: ${code}`)
for (const [code, text] of Object.entries(degradations)) {
  assert.ok(/^[a-z][a-z_]+$/.test(code) || namedCodes.has(code), `bad degradation code: ${code}`)
  assert.ok(typeof text === 'string' && text.trim().length > 0, `empty degradation label: ${code}`)
}

// The positive tool fixture must use the names the registry declares (PF-LV-12S).
const realTools = new Set(registryToolNames())
for (const name of Object.keys(toolFixture.base.handlers)) assert.equal(realTools.has(name), true, `tool fixture uses a non-plugin tool name: ${name}`)

const total = 19 + envelope + policy + tool + evidence
// Cross-language guard: the same vector is re-hashed by Java PolicySnapshotTest.
const vector = read('./policy-snapshot-vector.json')
assert.equal(hashPolicySnapshot(vector.snapshot), vector.snapshot.contentHash, 'policy-snapshot-vector.json hash drifted')
// Build-time artifact: a stale snapshot must fail here, not at backend startup.
// Both sides are compared with LF endings: the checked-out file follows the local line-ending
// setting, the generated text does not, and that difference is not a stale snapshot.
const catalogText = normalizeSource(readFileSync(new URL('./tool-catalog-snapshot.json', import.meta.url), 'utf8'))
assert.equal(catalogText, normalizeSource(serializeToolCatalog(generateToolCatalog())), 'tool-catalog-snapshot.json is stale; run node packages/contracts/generate-tool-catalog.mjs')
process.stdout.write('contract artifacts: policy hash vector + tool catalog snapshot up to date\n')
process.stdout.write(`contract cases: 19 draft + ${envelope} envelope + ${policy} policy + ${tool} tool-catalog + ${evidence} evidence = ${total} passed\n`)
