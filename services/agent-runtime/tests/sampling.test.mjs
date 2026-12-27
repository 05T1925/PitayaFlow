/*
 * PF-DETERMINISM-01 A: the sampling pin must reach the request config, and the audit must say so.
 *
 * This is a shape test of the DSH waterfall contract the plugin relies on
 * (`agent/request` listeners spread over `next()`), plus the worker-side read-back rules. It does
 * not talk to a provider: the live proof is the audit inside the live-check evidence.
 */
import assert from 'node:assert/strict'
import test from 'node:test'
import { mkdirSync, mkdtempSync, readFileSync, rmSync, writeFileSync } from 'node:fs'
import { resolve } from 'node:path'
import { isSamplingRejection, readSamplingAudit, samplingProblem } from '../sampling-audit.mjs'

const plugin = await import('../../../packages/dsh-tools/pf-sampling.mjs')

// trace.test.mjs counts entries in the OS temp directory to prove that an empty path writes
// nothing, so this file keeps its scratch space inside the repo instead of racing that assertion.
const scratchRoot = resolve(import.meta.dirname, '../../../.local/test-scratch')
mkdirSync(scratchRoot, { recursive: true })
const scratch = () => mkdtempSync(resolve(scratchRoot, 'sampling-'))

/** Minimal stand-in for cordis: ordered listeners, each receiving the rest of the chain as `next`. */
function runtime() {
  const listeners = []
  return {
    ctx: { on: (event, listener) => { if (event === 'agent/request') listeners.push(listener) } },
    listeners,
    async propose(seed, extra = []) {
      const chain = [...listeners, ...extra]
      const run = index => async () => index >= chain.length ? seed : chain[index]({}, () => run(index + 1)())
      return run(0)()
    },
  }
}

function withEnv(values, fn) {
  const previous = Object.fromEntries(Object.keys(values).map(key => [key, process.env[key]]))
  for (const [key, value] of Object.entries(values)) {
    if (value === undefined) delete process.env[key]
    else process.env[key] = String(value)
  }
  try { return fn() } finally {
    for (const [key, value] of Object.entries(previous)) {
      if (value === undefined) delete process.env[key]
      else process.env[key] = value
    }
  }
}

test('the waterfall returns the pinned temperature even when the profile already set one', async () => {
  const dir = scratch()
  try {
    const file = resolve(dir, 'sampling.json')
    const { ctx, propose } = runtime()
    withEnv({ PF_MODEL_TEMPERATURE: undefined, PF_SAMPLING_FILE: file }, () => plugin.apply(ctx))
    const proposed = await propose({ provider: 'deepseek-official', model: 'deepseek-chat', temperature: 1 })
    assert.equal(proposed.temperature, 0, 'default must be 0, not the provider default')
    assert.equal(proposed.model, 'deepseek-chat', 'other config fields survive the spread')
    const audit = JSON.parse(readFileSync(file, 'utf8'))
    assert.equal(audit.source, 'pf-sampling')
    assert.equal(audit.temperature, 0)
    assert.equal(audit.applied, true)
    assert.equal(audit.requests, 1)
    assert.equal(samplingProblem(audit, true), null, 'a live attempt with one applied request is usable')
  } finally { rmSync(dir, { recursive: true, force: true }) }
})

test('an explicit PF_MODEL_TEMPERATURE is honoured and counted per request', async () => {
  const dir = scratch()
  try {
    const file = resolve(dir, 'sampling.json')
    const { ctx, propose } = runtime()
    withEnv({ PF_MODEL_TEMPERATURE: '0.2', PF_SAMPLING_FILE: file }, () => plugin.apply(ctx))
    await propose({ model: 'deepseek-chat' })
    await propose({ model: 'deepseek-chat' })
    const audit = JSON.parse(readFileSync(file, 'utf8'))
    assert.equal(audit.temperature, 0.2)
    assert.equal(audit.requests, 2, 'every model step is a separate proposal')
  } finally { rmSync(dir, { recursive: true, force: true }) }
})

test('a missing or unapplied audit fails a live run and is ignored for scripted ones', () => {
  assert.equal(samplingProblem(null, true), 'SAMPLING_NOT_APPLIED')
  assert.equal(samplingProblem({ applied: false, requests: 0, temperature: 0 }, true), 'SAMPLING_NOT_APPLIED')
  assert.equal(samplingProblem({ applied: true, requests: 0, temperature: 0 }, true), 'SAMPLING_NOT_APPLIED')
  assert.equal(samplingProblem({ apply_error: 'PF_MODEL_TEMPERATURE="abc"' }, true), 'SAMPLING_INVALID')
  assert.equal(samplingProblem(null, false), null, 'the scripted bundle has no sampling plugin')
  assert.equal(readSamplingAudit(resolve(scratchRoot, 'does-not-exist.json')), null)
})

test('an invalid temperature is recorded before the plugin refuses to mount', () => {
  const dir = scratch()
  try {
    const file = resolve(dir, 'sampling.json')
    const { ctx } = runtime()
    withEnv({ PF_MODEL_TEMPERATURE: 'hot', PF_SAMPLING_FILE: file }, () => {
      assert.throws(() => plugin.apply(ctx), /PF_SAMPLING_INVALID_TEMPERATURE/)
    })
    const audit = JSON.parse(readFileSync(file, 'utf8'))
    assert.equal(audit.temperature, null)
    assert.match(String(audit.apply_error), /PF_MODEL_TEMPERATURE/)
  } finally { rmSync(dir, { recursive: true, force: true }) }
})

test('provider rejections are classified by the field they name, not by status alone', () => {
  assert.equal(isSamplingRejection(new Error('DeepSeek Messages API error 400: temperature is not supported for this model')), true)
  assert.equal(isSamplingRejection(Object.assign(new Error('400 invalid request'), { cause: new Error('unknown parameter: temperature') })), true)
  assert.equal(isSamplingRejection(new Error('DeepSeek Messages API error 429: rate limited')), false)
  assert.equal(isSamplingRejection(new Error('temperature probe timed out')), false, 'a timeout is not a rejection')
  assert.equal(isSamplingRejection(null), false)
})

test('a scripted-suite run ignores whatever a stale sampling file says', () => {
  const dir = scratch()
  try {
    const file = resolve(dir, 'sampling.json')
    writeFileSync(file, '{"source":"pf-sampling","temperature":0,"applied":false,"requests":0}')
    const audit = readSamplingAudit(file)
    assert.equal(samplingProblem(audit, false), null, 'scripted mode must not depend on this file')
  } finally { rmSync(dir, { recursive: true, force: true }) }
})
