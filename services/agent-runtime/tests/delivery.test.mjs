import assert from 'node:assert/strict'
import test from 'node:test'
import { AttemptHost } from '../attempt-host.mjs'
import { validateProtocol } from '../../../packages/contracts/s1-agent-protocol.mjs'
import { deliverBridgeResult } from '../bridge.mjs'
import { apply as guard } from '../../../packages/dsh-tools/pf-request-guard.mjs'
import { deliverEvidencePage, PAGE_TOO_LARGE } from '../../../packages/dsh-tools/evidence-page.mjs'
import { mkdirSync, readFileSync, writeFileSync, rmSync, mkdtempSync } from 'node:fs'
import { tmpdir } from 'node:os'
import { join, resolve } from 'node:path'
import { createServer } from 'node:http'
import { spawn } from 'node:child_process'
import { verifyPolicySnapshot } from '../../../packages/contracts/policy-snapshot.mjs'
import { EventEmitter } from 'node:events'
import { randomUUID } from 'node:crypto'

// PF-MODEL-01 E: this file used to rewrite an already-committed evidence file on every run, so the
// worktree went dirty for an `elapsed_ms` drift nobody asked for. The default output is now a fresh
// temporary directory; writing a handoff evidence directory is an explicit opt-in.
const evidenceDir = process.env.PF_EVIDENCE_OUT_DIR ? resolve(process.env.PF_EVIDENCE_OUT_DIR) : null
const out = evidenceDir ?? mkdtempSync(join(tmpdir(), 'pf-delivery-'))
const scratchRoot = resolve('.local/test-scratch')
mkdirSync(scratchRoot, { recursive: true })
mkdirSync(out, { recursive: true })
const draft = JSON.parse(readFileSync('packages/contracts/practice-review-cases.json', 'utf8')).draft
const bytes = Buffer.byteLength(JSON.stringify(draft))
const policy = { version: 'review-execution-1', request_scope: 'agent/request', max_model_requests: 2,
  max_tool_calls: 12, output_limit_bytes: bytes, deadline_ms: 60000 }
const spec = { task_id: 'task', run_id: 'run', attempt_id: 'attempt', execution_epoch: 1, review: true,
  bridge_url: 'http://127.0.0.1:1', policy_hash: 'hash', case_id: 'media', owner_id: '1', grant_token: 'synthetic-only' }
const workerResult = outputBytes => ({ type: 'result', provider: 'pf-scripted', model: 'pf-scripted', response_model: 'unrecorded',
  draft, registered_tools: ['read_review_transcript'], validation: { usable: true }, output_bytes: outputBytes,
  tool_calls: 1, request_audit: { version: policy.version, mounted: true, limit: 2, admitted: 2, denied: 0, reason: 'none' } })
function hostFor(result) {
  const host = Object.create(AttemptHost.prototype)
  Object.assign(host, { state: 'running', stopIntent: null, spec: { executionPolicy: policy }, limits: { outputLimitBytes: bytes },
    sendCommand: () => null, waitFor: async () => result,
    close: async () => ({ tree_stop_confirmed: true, home_removed: true }) })
  return host
}

test('the signed REVIEW vector verifies in JS and missing execution limits do not', () => {
  const vector = JSON.parse(readFileSync('packages/contracts/policy-review-vector.json', 'utf8')).snapshot
  assert.deepEqual(verifyPolicySnapshot(vector), { ok: true })
  const old = structuredClone(vector)
  delete old.reviewExecution
  assert.equal(verifyPolicySnapshot(old).ok, false)
})

test('a frame without an execution decision must fail closed', () => {
  const frame = { task_id: 'task', run_id: 'run', attempt_id: 'attempt', execution_epoch: 1,
    provider: 'pf-scripted', model: 'pf-scripted', draft: {}, registered_tools: [],
    validation: { usable: true }, cleanup: { tree_stop_confirmed: true, home_removed: true } }
  assert.equal(validateProtocol('bridge_result', frame), false)
})

test('an expired ready grant keeps its failure code in the bridge diagnostic', async () => {
  const host = { close: async () => ({ tree_stop_confirmed: true, home_removed: true }), stopIntent: null }
  const result = { ...workerResult(bytes), delivery_usable: true }
  await assert.rejects(deliverBridgeResult(host, result, spec, () => {}, async () => new Response(JSON.stringify({code:'GRANT_EXPIRED',message:'GRANT_EXPIRED 已过期 2 秒'}), { status: 410 })),
    /grant ready denied: 410 GRANT_EXPIRED 已过期 2 秒/)
})

test('bridge forwards per-message token totals without deriving response identity from request config', async () => {
  const host = { close: async () => ({ tree_stop_confirmed: true, home_removed: true }), stopIntent: null }
  const result = { ...workerResult(bytes), usage: { input: 28, output: 8, total: 36 }, delivery_usable: true }
  const frame = await deliverBridgeResult(host, result, spec, () => {}, async () => new Response('{}', { status: 200 }))
  assert.deepEqual(frame.usage, { input: 28, output: 8, total: 36 })
  assert.equal(frame.response_model, 'unrecorded')
})

test('one legal draft crosses bridge main/host in child processes at below/exact/over limits', async () => {
  let ready = 0
  const server = createServer((_request, response) => { ready++; response.end('{}') })
  await new Promise(resolveListen => server.listen(0, '127.0.0.1', () => resolveListen(undefined)))
  const frames = []
  try {
    const address = server.address()
    if (!address || typeof address === 'string') throw new Error('missing bridge test port')
    for (const limit of [bytes + 1, bytes, bytes - 1]) {
      const before = ready
      const runSpec = { ...spec, review: undefined, mode: 'review', claim_token: 'claim', source_id: draft.source_id,
        source_revision: draft.source_revision, source_sha256: 'synthetic', speaker_revision: 1,
        rule_version: 'question-review-5', tool_version: 'read-review-transcript-3', deadline_ms: 60000,
        dsh_source: 'offline-worker-substitute', bridge_url: `http://127.0.0.1:${address.port}`,
        execution_policy: { ...policy, output_limit_bytes: limit } }
      const child = spawn(process.execPath, ['services/agent-runtime/tests/bridge-worker-fixture.mjs'], {
        env: { PATH: process.env.PATH }, stdio: ['pipe', 'pipe', 'pipe'] })
      const stdout = [], stderr = []
      child.stdout.on('data', item => stdout.push(item)); child.stderr.on('data', item => stderr.push(item))
      child.stdin.write(JSON.stringify(runSpec) + '\n')
      const timer = setTimeout(() => child.kill('SIGKILL'), 10000)
      const code = await new Promise((done, reject) => { child.once('exit', done); child.once('error', reject) })
      clearTimeout(timer); child.stdin.end()
      const diagnostic = Buffer.concat(stderr).toString()
      assert.equal(code, 0, diagnostic)
      const frame = JSON.parse(Buffer.concat(stdout).toString())
      assert.equal(frame.delivery_usable, bytes <= limit)
      assert.equal(frame.validation.usable, true)
      assert.equal(ready - before, bytes <= limit ? 1 : 0)
      assert.equal(frame.delivery_reason, bytes <= limit ? 'accepted' : 'output_limit')
      assert.equal(frame.cleanup.home_removed, true)
      frames.push(frame)
    }
  } finally { await new Promise(done => server.close(done)) }
  writeFileSync(resolve(out, 'bridge-frames.json'), JSON.stringify(frames, null, 2) + '\n')
})

test('missing audits, cleanup failure and a late cancel cannot emit READY', async () => {
  for (const fault of ['audit', 'cleanup', 'cancel']) {
    const message = workerResult(bytes)
    if (fault === 'audit') delete message.request_audit
    const host = hostFor(message)
    const result = await host.run()
    if (fault === 'cleanup') host.close = async () => ({ tree_stop_confirmed: true, home_removed: false })
    if (fault === 'cancel') host.close = async () => { host.stopIntent = 'cancelled'; return { tree_stop_confirmed: true, home_removed: true } }
    const frame = await deliverBridgeResult(host, result, spec, () => {}, async () => { throw new Error('READY must not be called') })
    assert.equal(frame.delivery_usable, false)
  }
})

test('scripted/live request admission counts a same-step retry before the provider substitute', async () => {
  for (const mode of ['review', 'review-live']) {
    const dir = mkdtempSync(resolve(scratchRoot, 'request-guard-'))
    const keys = ['PF_ATTEMPT_MODE', 'PF_EXECUTION_POLICY', 'PF_REQUEST_AUDIT_FILE', 'PF_REQUEST_DEADLINE_AT']
    const previous = keys.map(key => process.env[key])
    try {
      const file = resolve(dir, 'audit.json')
      Object.assign(process.env, { PF_ATTEMPT_MODE: mode, PF_EXECUTION_POLICY: JSON.stringify(policy),
        PF_REQUEST_AUDIT_FILE: file, PF_REQUEST_DEADLINE_AT: String(Date.now() + 60000) })
      let listener, providerCalls = 0
      guard({ on: (event, handler) => { assert.equal(event, 'agent/request'); listener = handler } })
      const request = () => listener({ step: 1 }, async () => { providerCalls++; return { provider: mode } })
      await request(); await request() // retry in the same step, not a new step/start event
      await assert.rejects(request(), /PF_MODEL_CALL_LIMIT/)
      assert.equal(providerCalls, 2)
      assert.deepEqual(JSON.parse(readFileSync(file, 'utf8')), { version: policy.version, mounted: true, limit: 2,
        admitted: 2, denied: 1, reason: 'model_call_limit' })
    } finally {
      keys.forEach((key, i) => { if (previous[i] === undefined) delete process.env[key]; else process.env[key] = previous[i] })
      rmSync(dir, { recursive: true, force: true })
    }
  }
})

test('review pages keep UTF-8 JSON intact up to the byte ceiling and reject larger pages', () => {
  const page = { segments: [{ id: 's1', text: '证据' }], outline: { groups: [] },
    next_cursor: 's2', truncated: true, materials: [{ text: '背'.repeat(80_000) }] }
  const material = page.materials[0]
  material.text += 'x'.repeat(262_144 - Buffer.byteLength(JSON.stringify(page)))
  const serialized = JSON.stringify(page)
  let rejected = false
  const rejectAttempt = () => { rejected = true }
  assert.deepEqual(JSON.parse(deliverEvidencePage(serialized, rejectAttempt)), page)
  assert.equal(rejected, false)
  material.text += 'a'
  assert.throws(() => deliverEvidencePage(JSON.stringify(page), rejectAttempt), { code: PAGE_TOO_LARGE })
  assert.equal(rejected, true)
})

async function runScriptedPage(mode, executionPolicy, page) {
  let reads = 0
  const server = createServer((_request, response) => {
    reads++
    response.end(JSON.stringify(page))
  })
  await new Promise(resolveListen => server.listen(0, '127.0.0.1', () => resolveListen(undefined)))
  const address = server.address()
  if (!address || typeof address === 'string') throw new Error('missing test port')
  const host = new AttemptHost({
    dshSource: process.env.PF_DSH_SOURCE, mode, ownerId: '1', caseId: 'fake',
    bridge: { url: `http://127.0.0.1:${address.port}`, token: 'synthetic', attemptId: 'fake' },
    deadlineMs: 60_000, executionPolicy,
  })
  try {
    const started = await host.start()
    assert.equal(started.type, 'started', JSON.stringify(started))
    const output = await host.run(30_000)
    assert.equal(reads, 1)
    return { output, admitted: JSON.parse(readFileSync(host.requestAuditPath, 'utf8')).admitted,
      visible: JSON.parse(readFileSync(host.auditPath, 'utf8')).visible }
  } finally {
    const released = await host.close()
    await new Promise(done => server.close(done))
    assert.equal(released.tree_stop_confirmed, true)
    assert.equal(released.home_removed, true)
  }
}

const requiresDsh = { skip: !process.env.PF_DSH_SOURCE && 'requires the pinned scripted DSH' }
test('a 90k CJK material fails closed through the pinned DSH and never reaches a second model request', requiresDsh, async () => {
  const { output, admitted, visible } = await runScriptedPage('review', policy, {
    segments: [{ id: 's1', text: 'test' }], outline: { groups: [] },
    materials: [{ text: '文'.repeat(90_000) }], next_cursor: 's2', truncated: true })
  assert.equal(output.type, 'run_error')
  assert.equal(output.error.classification, PAGE_TOO_LARGE)
  assert.equal(admitted, 1)
  assert.deepEqual(visible, ['read_review_transcript'])
})

const policyQa = { ...policy, version: 'video-qa-execution-1', max_model_requests: 3,
  max_query_calls: 2, max_output_tokens: 1200 }
test('pinned DSH records actual QA request cap and stream time without synthetic cache hits', requiresDsh, async () => {
  const context = JSON.parse(readFileSync('packages/contracts/context-envelope-cases.json', 'utf8'))[0].value
  const { output, admitted, visible } = await runScriptedPage('video-qa', policyQa,
    { context_envelope: context, tool_call_limit: 3 })
  assert.equal(output.delivery_usable, true)
  assert.equal(admitted, 2)
  assert.deepEqual(visible, ['read_video_units'])
  const metrics = output.runtime_metrics
  assert.equal(metrics.fitted_output_cap, policyQa.max_output_tokens)
  assert.equal(metrics.reasoning_effort, 'off')
  assert.ok(Number.isSafeInteger(metrics.ttft_ms) && metrics.ttft_ms >= 0 && metrics.ttft_ms <= metrics.total_ms)
  assert.equal(metrics.prefix_hit_ratio, null)
  assert.equal(metrics.usage_status, 'UNREPORTED')
})

test('a signed video QA token cap bounds each proposed request and preserves a smaller limit', async () => {
  const keys = ['PF_ATTEMPT_MODE', 'PF_EXECUTION_POLICY', 'PF_REQUEST_AUDIT_FILE', 'PF_REQUEST_DEADLINE_AT']
  const previous = keys.map(key => process.env[key])
  try {
    Object.assign(process.env, { PF_ATTEMPT_MODE: 'video-qa', PF_EXECUTION_POLICY: JSON.stringify(policyQa),
      PF_REQUEST_AUDIT_FILE: resolve(out, 'video-qa.json'), PF_REQUEST_DEADLINE_AT: String(Date.now() + 60000) })
    /** @type {{request?: (payload: object, next: () => Promise<object>) => Promise<object>}} */
    const hook = {}
    guard({ on: (_, fn) => { hook.request = fn } })
    assert.ok(hook.request)
    const cases = [{ proposed: {}, expected: 1200 }, { proposed: { maxTokens: 8000 }, expected: 1200 },
      { proposed: { maxTokens: 600 }, expected: 600 }]
    for (const { proposed, expected } of cases) {
      const config = await hook.request({}, async () => Object.freeze({ model: 'test', ...proposed }))
      assert.deepEqual(config, { model: 'test', maxTokens: expected })
    }
  } finally {
    keys.forEach((key, i) => { if (previous[i] === undefined) delete process.env[key]; else process.env[key] = previous[i] })
  }
})

test('C05: pf-request-guard injects live slot reasoningEffort and enforces video-qa slot maxTokens cap', async () => {
  const keys = ['PF_ATTEMPT_MODE', 'PF_EXECUTION_POLICY', 'PF_REQUEST_AUDIT_FILE', 'PF_REQUEST_DEADLINE_AT']
  const previous = keys.map(key => process.env[key])
  try {
    // 1. video-qa-live injects reasoningEffort='high' (aligned with live.patch.yml/model-slots.json) and bounds maxTokens by both policy and slot ceiling (1200).
    const looseQaPolicy = { ...policyQa, max_output_tokens: 2048 }
    Object.assign(process.env, { PF_ATTEMPT_MODE: 'video-qa-live', PF_EXECUTION_POLICY: JSON.stringify(looseQaPolicy),
      PF_REQUEST_AUDIT_FILE: resolve(out, 'video-qa-live-c05.json'), PF_REQUEST_DEADLINE_AT: String(Date.now() + 60000) })
    /** @type {{request?: (payload: object, next: () => Promise<object>) => Promise<object>}} */
    const qaLiveHook = {}
    guard({ on: (_, fn) => { qaLiveHook.request = fn } })
    assert.ok(qaLiveHook.request)
    const qaLiveConfig = await qaLiveHook.request({}, async () => Object.freeze({ model: 'deepseek-flash', maxTokens: 4096 }))
    assert.deepEqual(qaLiveConfig, { model: 'deepseek-flash', reasoningEffort: 'high', maxTokens: 1200 })

    // 2. review-live injects reasoningEffort='high' without fabricating a maxTokens cap.
    Object.assign(process.env, { PF_ATTEMPT_MODE: 'review-live', PF_EXECUTION_POLICY: JSON.stringify(policy),
      PF_REQUEST_AUDIT_FILE: resolve(out, 'review-live-c05.json'), PF_REQUEST_DEADLINE_AT: String(Date.now() + 60000) })
    /** @type {{request?: (payload: object, next: () => Promise<object>) => Promise<object>}} */
    const reviewLiveHook = {}
    guard({ on: (_, fn) => { reviewLiveHook.request = fn } })
    assert.ok(reviewLiveHook.request)
    const reviewLiveConfig = await reviewLiveHook.request({}, async () => Object.freeze({ model: 'deepseek-flash' }))
    assert.deepEqual(reviewLiveConfig, { model: 'deepseek-flash', reasoningEffort: 'high' })
  } finally {
    keys.forEach((key, i) => { if (previous[i] === undefined) delete process.env[key]; else process.env[key] = previous[i] })
  }
})

test('review host passes an integer request deadline to the guard', async () => {
  // PF-LV-12S: type-only annotations; the runtime behaviour and every assertion stay identical.
  /** @type {Record<string, string>} */
  let childEnv = {}
  const child = /** @type {EventEmitter & {pid: number, stdout: {resume: () => void}, stderr: {resume: () => void}, send: (command: unknown, callback?: () => void) => void}} */ (new EventEmitter())
  child.pid = 1
  child.stdout = child.stderr = { resume() {} }
  child.send = (_command, callback) => { callback?.(); queueMicrotask(() => child.emit('message', { type: 'started' })) }
  const homePath = resolve(scratchRoot, `request-deadline-${randomUUID()}`)
  const host = new AttemptHost({ ownerId: '1', caseId: 'case', dshSource: 'test', homePath,
    mode: 'review', deadlineMs: policy.deadline_ms, executionPolicy: policy },
  { forkWorker: (_path, _args, options) => { childEnv = options.env; return child } })
  try {
    assert.equal((await host.start()).type, 'started')
    assert.equal(Number.isSafeInteger(Number(childEnv.PF_REQUEST_DEADLINE_AT)), true)
  } finally {
    clearTimeout(host.timer)
    rmSync(homePath, { recursive: true, force: true })
  }
})

test('the host rejection cannot be replaced by a valid draft', async () => {
  const host = Object.create(AttemptHost.prototype)
  Object.assign(host, { state: 'running', stopIntent: null, limits: { outputLimitBytes: 100 },
    sendCommand: () => null, waitFor: async () => ({ type: 'result', output_bytes: 101, validation: { usable: true } }) })
  const result = await host.run()
  assert.equal(result.quota_reason, 'output_limit')
  assert.equal(result.delivery_usable, false)
  console.log('host: output_limit / delivery_usable=false / validation.usable=true')
})
