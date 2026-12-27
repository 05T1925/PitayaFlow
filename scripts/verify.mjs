#!/usr/bin/env node
// Single verification entry point for humans, CI and execution windows.
// Usage:
//   node scripts/verify.mjs --quick
//   node scripts/verify.mjs --full
//   node scripts/verify.mjs --only=contracts,drift,web,trace,docs,diff
// Steps: lint, contracts, fixtures, prompt, protocol, drift, web, trace, build, docs, diff, live, typecheck, python, java, integration.
import {spawnSync} from 'node:child_process'
import {existsSync,readdirSync,rmSync} from 'node:fs'
import net from 'node:net'
import path from 'node:path'

const root = path.resolve(import.meta.dirname, '..')
const isWindows = process.platform === 'win32'
const args = process.argv.slice(2)
const onlyArg = args.find(arg => arg.startsWith('--only='))
const mode = args.includes('--full') ? 'full' : args.includes('--quick') ? 'quick' : null
if (!mode && !onlyArg) {
  console.error('usage: node scripts/verify.mjs --quick | --full | --only=lint,contracts,fixtures,prompt,protocol,drift,web,trace,build,docs,diff,live,typecheck,python,java,integration')
  process.exit(2)
}

const QUICK = ['lint', 'contracts', 'fixtures', 'prompt', 'protocol', 'drift', 'web', 'trace', 'build', 'docs', 'diff', 'live', 'typecheck', 'python']
const FULL = [...QUICK, 'java', 'integration']
const ALL = new Set(FULL)
const selected = onlyArg
  ? onlyArg.slice('--only='.length).split(',').map(item => item.trim()).filter(Boolean)
  : (mode === 'full' ? FULL : QUICK)
for (const step of selected) {
  if (!ALL.has(step)) {
    console.error(`unknown step: ${step} (allowed: ${[...ALL].join(',')})`)
    process.exit(2)
  }
}

const npm = isWindows ? 'npm.cmd' : 'npm'
const maven = isWindows ? 'mvnw.cmd' : './mvnw'
const javaRoot = path.join(root, 'services', 'backend')
const python = existsSync(path.join(root, 'scripts', 'check_docs.py')) ? detectPython() : 'python'

function detectPython() {
  for (const candidate of ['python', 'python3']) {
    const probe = spawnSync(candidate, ['--version'], {stdio: 'ignore'})
    if (probe.status === 0) return candidate
  }
  return 'python'
}

function run(command, commandArgs, options = {}) {
  // node cannot spawn .cmd shims directly on Windows; route them through the shell.
  const shell = isWindows && /\.(cmd|bat)$/i.test(command)
  return spawnSync(command, commandArgs, {cwd: root, stdio: 'inherit', env: process.env, shell, ...options})
}

function skip(reason) {
  return {skipped: true, reason}
}

async function tcpReachable(url, defaultPort) {
  try {
    const parsed = new URL(url)
    const port = Number(parsed.port || defaultPort)
    return await new Promise(resolve => {
      const socket = net.createConnection({host: parsed.hostname, port})
      const done = value => { socket.destroy(); resolve(value) }
      socket.setTimeout(1500)
      socket.once('connect', () => done(true))
      socket.once('timeout', () => done(false))
      socket.once('error', () => done(false))
    })
  } catch {
    return false
  }
}

async function integrationSkipReason() {
  const db = process.env.PF_DB_URL
  const minio = process.env.PF_MINIO_ENDPOINT
  if (!db) return 'PF_DB_URL not set'
  if (!process.env.PF_DB_PASSWORD) return 'PF_DB_PASSWORD not set'
  if (!minio) return 'PF_MINIO_ENDPOINT not set'
  if (!(await tcpReachable(db.replace(/^jdbc:mysql:/, 'http:'), 3306))) return `MySQL unreachable: ${db}`
  if (!(await tcpReachable(minio, 9000))) return `MinIO unreachable: ${minio}`
  const redisHost = process.env.PF_REDIS_HOST
  const redisPort = process.env.PF_REDIS_PORT || '6379'
  const requireIntegration = (process.env.PF_VERIFY_REQUIRE || '').split(',').map(s => s.trim()).includes('integration')
  if (requireIntegration && !redisHost) return 'PF_REDIS_HOST not set (required when PF_VERIFY_REQUIRE includes integration)'
  if (redisHost && !(await tcpReachable(`http://${redisHost}:${redisPort}`, 6379))) {
    return `Redis unreachable: ${redisHost}:${redisPort}`
  }
  return null
}

/**
 * Build step with a fallback output directory.
 *
 * A preview panel (or any other process) can hold a handle inside dist/web on Windows,
 * which makes `vite emptyOutDir` fail with EPERM. That is an environment problem, not a
 * code problem, so instead of failing the gate we:
 *   1. try to clean dist/web ourselves and report exactly which path is busy;
 *   2. build into dist/web-verify-<pid> via PF_WEB_OUT_DIR when cleaning is blocked;
 *   3. delete the fallback directory after a successful build.
 * The production `dist/web` is left untouched in the fallback case (it is a build artifact,
 * not tracked), so a stale directory never turns into a false green.
 */
function buildStep() {
  const distWeb = path.join(root, 'dist', 'web')
  const relativeDist = path.relative(root, distWeb)
  let fallback = null
  let busyReason = null
  try {
    rmSync(distWeb, {recursive: true, force: true, maxRetries: 2})
  } catch (error) {
    busyReason = error?.code || error?.message || 'unknown error'
    fallback = path.join(root, 'dist', `web-verify-${process.pid}`)
    console.log(`[verify] cannot clean ${relativeDist} (${busyReason}).`)
    console.log(`[verify] a preview/server process is probably holding it; building into ${path.relative(root, fallback)} instead.`)
    console.log('[verify] close the preview panel to build the real dist/web again.')
  }
  const env = {...process.env}
  if (fallback) env.PF_WEB_OUT_DIR = path.relative(root, fallback)
  const result = run(npm, ['run', 'web:build'], {env})
  if (fallback) {
    if (result.status === 0) {
      try { rmSync(fallback, {recursive: true, force: true}) }
      catch (error) { console.log(`[verify] fallback build dir left behind: ${path.relative(root, fallback)} (${error?.code || 'error'})`) }
    } else {
      console.log(`[verify] build failed while ${relativeDist} was busy (${busyReason}); see the path above.`)
    }
  }
  return result
}

const steps = {
  lint: () => run(process.execPath, ['scripts/lint.mjs']),
  // PF-MR2-06 B: the JS half of the shared review cases (s2-review-cases.json: drafts, material
  // citations, practice feedback, practice links) runs here too. s2-review-protocol.mjs is the gate the
  // worker imports at runtime, so its drift must fail quick verification, not only the Java tests.
  contracts: () => {
    const artifacts = run(process.execPath, ['packages/contracts/check.mjs'])
    if (artifacts.status !== 0) return artifacts
    const review = run(process.execPath, ['packages/contracts/check-s2-review.mjs'])
    if (review.status !== 0) return review
    // PF-OPS-MYSQL84 4: the LV offline probe tests (metrics, benchmarks, judge strings) run here too;
    // no new step, so quick stays 11/0/1. An empty probe directory fails instead of passing silently.
    const probeDir = path.join('scripts', 'dev', 'lv-probes')
    const probes = readdirSync(path.join(root, probeDir)).filter(name => name.endsWith('.test.mjs')).sort().map(name => path.join(probeDir, name))
    if (!probes.length) return {error: new Error(`no *.test.mjs under ${probeDir}`)}
    // PF-OPS-JOURNEY-01 J6: the journey's Chromium-argument test rides along in the same run.
    return run(process.execPath, ['--test', ...probes, path.join('scripts', 'journey-args.test.mjs')])
  },
  // PF-EVIDENCE-01 E: every synthetic fixture declares what it does not prove.
  fixtures: () => {
    const fixtureCheck = run(process.execPath, ['scripts/check-fixtures.mjs'])
    if (fixtureCheck.status !== 0) return fixtureCheck
    return run(process.execPath, ['--test', 'scripts/dev/chain-04-batch-policy.test.mjs'])
  },
  // PF-PROMPT-01 A: the task prompt's field list must match the draft contract.
  prompt: () => run(process.execPath, ['scripts/gen-task-prompt.mjs', '--check']),
  // PF-PROVENANCE-01 A: the protocol surface must match its pinned version. Same position as the
  // other generated-artifact check, because both answer "is this file still what the contract says".
  protocol: () => run(process.execPath, ['scripts/contract-version.mjs']),
  drift: () => run(process.execPath, ['scripts/check_docs_drift.mjs']),
  web: () => run(npm, ['run', 'web:test']),
  trace: () => run(npm, ['run', 'test:runtime']),
  build: buildStep,
  docs: () => run(python, ['-X', 'utf8', 'scripts/check_docs.py']),
  diff: () => run('git', ['diff', '--check']),
  // PF-PROMPT-01 E: the live review check needs a real provider credential; CI reports the skip.
  live: async () => {
    if (!process.env.PF_MODEL_API_KEY) return skip('PF_MODEL_API_KEY not set; live review needs a real provider credential')
    if (process.env.PF_LIVE !== '1') return skip('PF_LIVE is not 1; live review runs only when explicitly enabled')
    return run(process.execPath, ['scripts/dev/agent-checks/check-live-review.mjs'])
  },
  typecheck: () => run(npm, ['run', 'typecheck']),
  python: () => {
    const boundary = run(python, ['-X', 'utf8', 'evals/evidence/evaluate_claims.py', '--mode', 'boundary'])
    if (boundary.status !== 0) return boundary
    for (const directory of ['evals/evidence', 'evals/experiments']) {
      const tests = readdirSync(path.join(root, directory)).filter(name => name.startsWith('test_') && name.endsWith('.py'))
      if (!tests.length) return {error: new Error('no test_*.py under ' + directory)}
      const result = run(python, ['-X', 'utf8', '-m', 'unittest', 'discover', '-s', directory, '-p', 'test_*.py'])
      if (result.status !== 0) return result
    }
    for (const scriptTest of ['scripts/test_mr3_eval.py', 'scripts/test_public_export_preflight.py']) {
      if (existsSync(path.join(root, scriptTest))) {
        const result = run(python, ['-X', 'utf8', '-m', 'unittest', scriptTest])
        if (result.status !== 0) return result
      }
    }
    return {status: 0}
  },
  java: () => run(maven, ['-q', 'test'], {cwd: javaRoot}),
  integration: async () => {
    const reason = await integrationSkipReason()
    if (reason) return skip(reason)
    const result = run(maven, ['-q', 'test', '-Dtest=PolicySnapshotStorageTest,PublicVideoMediaTest,PublicVideoReapTest,S3VideoStorageTest,DanmuReadModelStorageTest,DanmuWriteStorageTest,S1R2StorageTest,MediaPageStorageTest,S102StorageTest,LearningCardStorageTest,LearningFlywheelStorageTest,AttemptTraceStorageTest,VideoNarrationStorageTest,JobSubjectStorageTest,VideoSearchStorageTest,VideoQaStorageTest,CommunitySourceStorageTest,QueueAdmissionStorageTest,S5ClosureStorageTest,ByokAndVectorLoopStorageTest,CourseNotesAndCardsStorageTest,DurableLedgerStorageTest,ReviewIncrementalReuseStorageTest,OutboxFaultAndFairnessStorageTest,ReviewPublishSeamTest,ReviewStageClockTest,RedisSecurityAndQuotaStorageTest,MultiUserAuthAndGatewayStorageTest', '-DfailIfNoTests=false'], {
      cwd: javaRoot,
      env: {...process.env, PF_S3_INTEGRATION: '1', PF_S1_R2_INTEGRATION: '1', PF_S5_INTEGRATION: '1', PF_MEDIA_INTEGRATION: '1', PF_TRACE_INTEGRATION: '1'}
    })
    return result
  }
}

// PF-OPS-JOURNEY-01 J5: steps named in PF_VERIFY_REQUIRE (comma-separated) must actually run; a SKIP
// counts as FAIL, so CI cannot turn an unreachable MySQL/MinIO into a green run. Unset = unchanged.
const required = new Set((process.env.PF_VERIFY_REQUIRE || '').split(',').map(item => item.trim()).filter(Boolean))
for (const step of required) {
  if (!ALL.has(step)) {
    console.error(`unknown step in PF_VERIFY_REQUIRE: ${step} (allowed: ${[...ALL].join(',')})`)
    process.exit(2)
  }
}

const results = []
for (const name of selected) {
  const started = Date.now()
  let outcome
  try {
    outcome = await steps[name]()
  } catch (error) {
    outcome = {error}
  }
  const ms = Date.now() - started
  if (outcome?.skipped && required.has(name)) {
    results.push({name, failed: true})
    console.log(`FAIL ${name} (${ms}ms) - required by PF_VERIFY_REQUIRE but skipped: ${outcome.reason}`)
  } else if (outcome?.skipped) {
    results.push({name, skipped: true})
    console.log(`SKIP ${name} (${ms}ms) - ${outcome.reason}`)
  } else if (outcome?.error || outcome?.status !== 0) {
    results.push({name, failed: true})
    const detail = outcome?.error?.message ? ` - ${outcome.error.message}` : ''
    console.log(`FAIL ${name} (${ms}ms)${detail}`)
  } else {
    results.push({name, passed: true})
    console.log(`PASS ${name} (${ms}ms)`)
  }
}

const passed = results.filter(item => item.passed).length
const failed = results.filter(item => item.failed).length
const skipped = results.filter(item => item.skipped).length
console.log(`summary: ${passed} passed, ${failed} failed, ${skipped} skipped (mode=${onlyArg ? `only:${selected.join(',')}` : mode})`)
process.exit(failed ? 1 : 0)
