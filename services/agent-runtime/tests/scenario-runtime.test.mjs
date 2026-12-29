/*
 * PF-LV-12S S2/S5/S6/S7/S8: the runtime reads the registry instead of comparing mode strings.
 *
 * - the review prompt bytes come from the registry, not from a hard-coded file name;
 * - the request guard mounts only for a scenario that declares request_guard;
 * - an unknown PF_ATTEMPT_MODE exits the bridge with a classified error and no fallback;
 * - a third scenario (fixture-echo) walks the same bridge/host/worker path with zero review-code
 *   changes; it is registered only in a temp registry inside this test and never in production;
 * - the scenario lookup adds no trace field.
 *
 * Red evidence on the pre-registry code: ./scenario.mjs does not exist, so importing it fails and
 * every case here is red. The third-scenario case is also red for a second reason: pf-tools
 * registers exactly one of two hard-coded tools, so no third tool can be declared at all.
 */
import test from 'node:test'
import assert from 'node:assert/strict'
import {readToolInventory} from '../tool-registration.mjs'
import {spawn} from 'node:child_process'
import {createHash} from 'node:crypto'
import {mkdtempSync, readFileSync, writeFileSync, rmSync} from 'node:fs'
import {tmpdir} from 'node:os'
import {join} from 'node:path'
import {fileURLToPath, pathToFileURL} from 'node:url'

const repo = fileURLToPath(new URL('../../../', import.meta.url))
const contracts = join(repo, 'packages/contracts')
const read = name => JSON.parse(readFileSync(join(contracts, name), 'utf8'))
const sha256 = text => createHash('sha256').update(text.replace(/\r\n/g, '\n'), 'utf8').digest('hex')
const shell = commands => spawn(commands[0], commands.slice(1), {cwd: repo, env: {...process.env}})

/** Imports a module fresh, so module-level env reads see this call's PF_ATTEMPT_MODE. */
async function freshImport(relative, tag) {
  return import(pathToFileURL(join(repo, relative)).href + `?case=${tag}-${Date.now()}-${Math.random()}`)
}

test('S2: pf-task serves the review prompt bytes pinned in protocol-version.json', async () => {
  const previous = process.env.PF_ATTEMPT_MODE
  process.env.PF_ATTEMPT_MODE = 'review'
  try {
    const plugin = await freshImport('packages/dsh-tools/pf-task.mjs', 'review')
    const sections = []
    plugin.apply({systemPrompt: {section: value => sections.push(value)}})
    assert.equal(sections.length, 1)
    const pinned = read('protocol-version.json').surface['packages/contracts/prompts/review-draft-v1.txt']
    assert.equal(sha256(sections[0].text), pinned)
    assert.equal(sections[0].order, 400)
  } finally {
    if (previous === undefined) delete process.env.PF_ATTEMPT_MODE
    else process.env.PF_ATTEMPT_MODE = previous
  }
})

test('S2: a non-review scenario gets its own prompt, not the review one', async () => {
  const previous = process.env.PF_ATTEMPT_MODE
  process.env.PF_ATTEMPT_MODE = 'synthetic'
  try {
    const plugin = await freshImport('packages/dsh-tools/pf-task.mjs', 'synthetic')
    const sections = []
    plugin.apply({systemPrompt: {section: value => sections.push(value)}})
    const pinned = read('protocol-version.json').surface['packages/contracts/prompts/review-draft-v1.txt']
    assert.notEqual(sha256(sections[0].text), pinned, 'a synthetic attempt must not receive the review prompt')
    const synthetic = readFileSync(join(contracts, 'prompts/synthetic-general-v1.txt'), 'utf8')
    assert.equal(sha256(sections[0].text), sha256(synthetic))
  } finally {
    if (previous === undefined) delete process.env.PF_ATTEMPT_MODE
    else process.env.PF_ATTEMPT_MODE = previous
  }
})

test('S5: the request guard mounts only for a scenario that declares request_guard', async () => {
  const guard = await freshImport('packages/dsh-tools/pf-request-guard.mjs', 'guard')
  const policy = {version: 'review-execution-1', request_scope: 'agent/request', max_model_requests: 2,
    max_tool_calls: 12, output_limit_bytes: 4096, deadline_ms: 60000}
  const dir = mkdtempSync(join(tmpdir(), 'pf-guard-'))
  const keys = ['PF_ATTEMPT_MODE', 'PF_EXECUTION_POLICY', 'PF_REQUEST_AUDIT_FILE', 'PF_REQUEST_DEADLINE_AT']
  const previous = keys.map(key => process.env[key])
  try {
    Object.assign(process.env, {PF_ATTEMPT_MODE: 'synthetic', PF_EXECUTION_POLICY: JSON.stringify(policy),
      PF_REQUEST_AUDIT_FILE: join(dir, 'audit.json'), PF_REQUEST_DEADLINE_AT: String(Date.now() + 60000)})
    let listeners = 0
    guard.apply({on: () => listeners++})
    assert.equal(listeners, 0, 'the synthetic scenario is not request-guarded')

    process.env.PF_ATTEMPT_MODE = 'review'
    const review = await freshImport('packages/dsh-tools/pf-request-guard.mjs', 'guard-review')
    review.apply({on: () => listeners++})
    assert.equal(listeners, 1, 'the review scenario is request-guarded')
  } finally {
    keys.forEach((key, index) => { if (previous[index] === undefined) delete process.env[key]; else process.env[key] = previous[index] })
    rmSync(dir, {recursive: true, force: true})
  }
})

test('S7: an unknown mode exits the bridge with UNKNOWN_SCENARIO_MODE and never runs a scenario', async () => {
  const spec = {
    task_id: 't', run_id: 'r', attempt_id: 'a', execution_epoch: 1, claim_token: 'c', owner_id: 'o',
    case_id: 'c', source_id: 's', source_revision: 1, source_sha256: 'h', speaker_revision: 1,
    rule_version: 'v', tool_version: 'v', deadline_ms: 5000, dsh_source: 'none', grant_token: 'g',
    bridge_url: 'http://127.0.0.1:1', mode: 'unknown',
  }
  const child = shell([process.execPath, 'services/agent-runtime/bridge.mjs'])
  const stderr = []
  child.stderr.on('data', chunk => stderr.push(chunk))
  child.stdout.resume()
  child.stdin.end(JSON.stringify(spec) + '\n')
  const code = await new Promise((resolve, reject) => {
    const timer = setTimeout(() => { child.kill('SIGKILL'); reject(new Error('bridge did not exit')) }, 15000)
    child.once('exit', value => { clearTimeout(timer); resolve(value) })
    child.once('error', reject)
  })
  const diagnostic = Buffer.concat(stderr).toString()
  assert.equal(code, 1, diagnostic)
  assert.match(diagnostic, /classification=UNKNOWN_SCENARIO_MODE/, diagnostic)
})

test('S6: a third scenario walks bridge/host/worker end to end with no review-code change', {
  skip: !process.env.PF_DSH_SOURCE && 'PF_DSH_SOURCE is required for the real-DSH third-scenario run',
}, async () => {
  const {AttemptHost} = await import(pathToFileURL(join(repo, 'services/agent-runtime/attempt-host.mjs')).href)
  const fixture = read('synthetic-case.json')
  const dir = mkdtempSync(join(tmpdir(), 'pf-third-scenario-'))
  const file = join(dir, 'scenarios.json')
  const registry = read('scenarios.json')
  registry.scenarios.push({
    id: 'fixture-echo',
    modes: ['fixture-echo'],
    tool: 'read_fixture_transcript',
    tool_endpoint: 'grants',
    tool_description: 'Read the fixed fixture transcript once',
    tool_parameters: [{name: 'case_id', required: true}, {name: 'owner_id', required: true},
      {name: 'authorization_revision', required: true}],
    prompt: 'prompts/synthetic-general-v1.txt',
    policy_operation: 'AGENT',
    protocol_manifest: null,
    request_guard: false,
  })
  writeFileSync(file, JSON.stringify(registry), 'utf8')
  const previous = process.env.PF_SCENARIOS_FILE
  process.env.PF_SCENARIOS_FILE = file
  const host = new AttemptHost({dshSource: process.env.PF_DSH_SOURCE, ownerId: fixture.owner_id ?? 'synthetic-owner-a',
    caseId: fixture.case_id, fixtureId: 'a', mode: 'fixture-echo', credentialMarker: 'private-credential-echo'})
  try {
    const started = await host.start()
    assert.equal(started.type, 'started', JSON.stringify(started))
    const output = await host.run()
    assert.equal(output.type, 'result', JSON.stringify(output))
    assert.deepEqual(output.registered_tools, ['read_fixture_transcript'])
    assert.equal(output.delivery_usable, true)
    assert.equal(output.validation.usable, true)
    assert.equal(output.tool_calls, 1)
    assert.ok(Number.isSafeInteger(output.runtime_metrics.ttft_ms))
    assert.ok(output.runtime_metrics.ttft_ms >= 0 && output.runtime_metrics.ttft_ms <= output.runtime_metrics.total_ms)
    assert.equal(output.runtime_metrics.prefix_hit_ratio, null)
  } finally {
    const release = await host.close()
    assert.equal(release.tree_stop_confirmed, true)
    assert.equal(release.home_removed, true)
    if (previous === undefined) delete process.env.PF_SCENARIOS_FILE
    else process.env.PF_SCENARIOS_FILE = previous
    rmSync(dir, {recursive: true, force: true})
  }
})

test('S6: the production registry contains three scenarios and no test fixtures', () => {
  assert.equal(read('scenarios.json').scenarios.length, 3)
  assert.equal(read('scenarios.json').scenarios.some(item => item.id === 'fixture-echo'), false)
})

test('S8: the trace span keeps exactly the eight allow-listed fields', async () => {
  const {toSpans} = await import(pathToFileURL(join(repo, 'services/agent-runtime/trace.mjs')).href)
  const start = 1_000_000
  const spans = toSpans([
    {type: 'request/header', at: start, data: {model: 'pf-scripted'}},
    {type: 'tool/call', at: start + 10, data: {id: 'c1', name: 'read_fixture_transcript'}},
    {type: 'tool/result', at: start + 40, data: {id: 'c1', message: {isError: false}}},
    {type: 'turn/end', at: start + 50, data: {reason: {type: 'stop'}}},
  ], {attemptId: 'a', startedAt: start})
  const allowed = new Set(['seq', 'type', 'name', 'at_ms', 'duration_ms', 'status', 'error_code', 'bytes'])
  assert.equal(spans.length, 3)
  for (const span of spans) {
    for (const key of Object.keys(span)) assert.equal(allowed.has(key), true, `unexpected span field: ${key}`)
    assert.equal(Object.hasOwn(span, 'scenario'), false)
  }
})

test('tool inventory must match the selected scenario at startup and after the run', () => {
  const dir = mkdtempSync(join(tmpdir(), 'pf-inventory-'))
  const path = join(dir, 'inventory.json')
  const expected = 'read_video_units'
  const mismatch = {code: 'TOOL_REGISTRATION_MISMATCH'}
  try {
    assert.throws(() => readToolInventory(undefined, expected), mismatch)
    assert.throws(() => readToolInventory(path, expected), mismatch)
    const writeAudit = (declared, visible) => writeFileSync(path, JSON.stringify({declared, visible, registration_ok: true}))
    writeAudit([expected], [expected])
    assert.deepEqual(readToolInventory(path, expected).visible, [expected])
    for (const unexpected of [['shell'], ['read_review_transcript'], [expected, expected], [expected, 'shell']]) {
      writeAudit(unexpected, unexpected)
      assert.throws(() => readToolInventory(path, expected), mismatch)
      writeAudit([expected], unexpected)
      assert.throws(() => readToolInventory(path, expected), mismatch)
    }
  } finally {
    rmSync(dir, {recursive: true, force: true})
  }
})
