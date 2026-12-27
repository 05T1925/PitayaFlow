/*
 * PF-LV-12S S1/S2/S5/S7: the scenario registry is the single source for "which tool, which mode,
 * which prompt, which policy operation". These tests pin the two production scenarios, prove that
 * a malformed registry is refused with a readable code, and prove that an unknown mode does not
 * fall back to synthetic or review.
 *
 * Red evidence on the pre-registry code: this file cannot import ./scenario.mjs (it does not
 * exist), so every case below fails before the change.
 */
import test from 'node:test'
import assert from 'node:assert/strict'
import {createHash} from 'node:crypto'
import {mkdtempSync, readFileSync, writeFileSync, mkdirSync, rmSync} from 'node:fs'
import {tmpdir} from 'node:os'
import {join, resolve} from 'node:path'
import {fileURLToPath} from 'node:url'
import {loadScenarios, scenarioForMode, modeInfo, scenarioToolNames, registryFile} from './scenario.mjs'

const contracts = fileURLToPath(new URL('.', import.meta.url))
const read = name => JSON.parse(readFileSync(join(contracts, name), 'utf8'))
const sha256 = text => createHash('sha256').update(text.replace(/\r\n/g, '\n'), 'utf8').digest('hex')

test('S1: the review protocol surface does not include the registry', () => {
  const manifest = read('protocol-version.json')
  assert.equal(Object.hasOwn(manifest.surface, 'packages/contracts/scenarios.json'), false,
    'scenarios.json must not be part of the review protocol surface')
  assert.equal(registryFile().endsWith('scenarios.json'), true)
})

test('S2: the review scenario resolves to the pinned review prompt bytes', () => {
  const manifest = read('protocol-version.json')
  const review = scenarioForMode('review')
  assert.equal(review.prompt, 'prompts/review-draft-v1.txt')
  const text = readFileSync(join(contracts, review.prompt), 'utf8')
  assert.equal(sha256(text), manifest.surface['packages/contracts/prompts/review-draft-v1.txt'],
    'the prompt the registry points at must be the byte content the protocol pins')
})

test('two production scenarios: one tool each, disjoint modes, distinct tools', () => {
  const {scenarios} = loadScenarios()
  assert.equal(scenarios.length, 3)
  assert.deepEqual(scenarios.map(item => item.id).sort(), ['interview-review', 'synthetic-general', 'video-qa'])
  for (const item of scenarios) assert.equal(typeof item.tool, 'string', `${item.id} must declare exactly one tool`)
  const modes = scenarios.flatMap(item => item.modes)
  assert.equal(new Set(modes).size, modes.length, 'two scenarios must not share a mode')
  assert.equal(new Set(scenarios.map(item => item.tool)).size, 3)
  assert.deepEqual(modes.slice().sort(), ['live', 'review', 'review-live', 'synthetic', 'video-qa', 'video-qa-live'])
  assert.deepEqual(scenarioToolNames().slice().sort(), ['read_review_transcript', 'read_synthetic_transcript', 'read_video_units'])
})

test('mode lookup returns the scenario and its endpoint; live modes are marked', () => {
  assert.deepEqual(modeInfo('review').scenario.modes, ['review', 'review-live'])
  assert.equal(modeInfo('review').live, false)
  assert.equal(modeInfo('review-live').live, true)
  assert.equal(modeInfo('synthetic').live, false)
  assert.equal(modeInfo('live').live, true)
  assert.equal(scenarioForMode('review').tool_endpoint, 'review/grants')
  assert.equal(scenarioForMode('synthetic').tool_endpoint, 'grants')
  assert.equal(scenarioForMode('review').request_guard, true)
  assert.equal(scenarioForMode('synthetic').request_guard, false)
  assert.equal(scenarioForMode('review').policy_operation, 'REVIEW')
  assert.equal(scenarioForMode('synthetic').policy_operation, 'AGENT')
})

test('S7: an unknown mode is a classified error, never a fallback', () => {
  for (const mode of ['unknown', '', 'Review', 'review-live2']) {
    assert.throws(() => scenarioForMode(mode), error => {
      const failure = /** @type {Error & {code?: string}} */ (error)
      assert.equal(failure.code, 'UNKNOWN_SCENARIO_MODE', `${JSON.stringify(mode)} must not resolve`)
      assert.match(failure.message, /UNKNOWN_SCENARIO_MODE/)
      return true
    })
  }
})

/** Writes a tampered registry next to the real contracts root; files resolve against `root`. */
function tampered(mutate, {root = contracts} = {}) {
  const file = join(mkdtempSync(join(tmpdir(), 'pf-scenarios-')), 'scenarios.json')
  const registry = read('scenarios.json')
  mutate(registry.scenarios)
  writeFileSync(file, JSON.stringify(registry), 'utf8')
  return {file, root, cleanup: () => rmSync(join(file, '..'), {recursive: true, force: true})}
}

function refuses(options, pattern) {
  return assert.throws(() => loadScenarios(options), error => {
    const failure = /** @type {Error & {code?: string}} */ (error)
    assert.equal(failure.code, 'SCENARIO_REGISTRY_INVALID', failure.message)
    assert.match(failure.message, pattern)
    return true
  })
}

test('S5a: a scenario with two tools is refused', () => {
  const bad = tampered(scenarios => { scenarios[0].tool = ['read_a', 'read_b'] })
  try { refuses(bad, /synthetic-general.*1 tool|synthetic-general.*tools/) } finally { bad.cleanup() }
})

test('S5b: two scenarios claiming one mode are refused', () => {
  const bad = tampered(scenarios => { scenarios[1].modes = ['synthetic', 'review'] })
  try { refuses(bad, /mode.*synthetic|synthetic.*mode/) } finally { bad.cleanup() }
})

test('S5c: a missing prompt file is refused', () => {
  const bad = tampered(scenarios => { scenarios[1].prompt = 'prompts/does-not-exist.txt' })
  try { refuses(bad, /prompt/) } finally { bad.cleanup() }
})

test('S5d: a manifest whose hashes do not match the files is refused', () => {
  const dir = mkdtempSync(join(tmpdir(), 'pf-scenarios-manifest-'))
  try {
    writeFileSync(join(dir, 'prompt.txt'), 'placeholder\n', 'utf8')
    const registry = read('scenarios.json')
    for (const item of registry.scenarios) item.prompt = 'prompt.txt'
    registry.scenarios[1].protocol_manifest = 'evil-manifest.json'
    writeFileSync(join(dir, 'scenarios.json'), JSON.stringify(registry), 'utf8')
    writeFileSync(join(dir, 'evil-manifest.json'), JSON.stringify({version: 'x', rule_version: 'x',
      surface: {'prompt.txt': '0'.repeat(64)}}), 'utf8')
    refuses({root: dir, file: join(dir, 'scenarios.json')}, /manifest|surface|hash/i)
  } finally { rmSync(dir, {recursive: true, force: true}) }
})

test('S5e: a scenario without a policy operation is refused', () => {
  const bad = tampered(scenarios => { delete scenarios[0].policy_operation })
  try { refuses(bad, /synthetic-general.*policy_operation|policy_operation.*synthetic-general/) } finally { bad.cleanup() }
})

test('unknown fields are ignored but the registry version is required', () => {
  const bad = tampered(scenarios => { scenarios[0].future_field = true })
  try {
    const {scenarios} = loadScenarios(bad)
    assert.equal(scenarios.length, 3, 'an additive field must not break the loader')
    assert.equal(scenarios[0].tool, 'read_synthetic_transcript')
  } finally { bad.cleanup() }
  const noVersion = tampered(() => {})
  try {
    const parsed = JSON.parse(readFileSync(noVersion.file, 'utf8'))
    delete parsed.version
    writeFileSync(noVersion.file, JSON.stringify(parsed), 'utf8')
    refuses(noVersion, /version/)
  } finally { noVersion.cleanup() }
})

test('a registry file override is honoured for tests only', () => {
  const dir = mkdtempSync(join(tmpdir(), 'pf-scenarios-override-'))
  const previous = process.env.PF_SCENARIOS_FILE
  try {
    const file = join(dir, 'scenarios.json')
    writeFileSync(file, JSON.stringify(read('scenarios.json')), 'utf8')
    process.env.PF_SCENARIOS_FILE = file
    assert.equal(loadScenarios().scenarios.length, 3)
    assert.equal(resolve(registryFile()), resolve(file))
  } finally {
    if (previous === undefined) delete process.env.PF_SCENARIOS_FILE
    else process.env.PF_SCENARIOS_FILE = previous
    rmSync(dir, {recursive: true, force: true})
  }
})

// Keep mkdirSync imported for the temp layouts above without requiring every branch to use it.
void mkdirSync
