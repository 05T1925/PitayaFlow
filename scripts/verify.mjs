#!/usr/bin/env node
// Single verification entry point for humans, CI and execution windows.
// Usage:
//   node scripts/verify.mjs --quick
//   node scripts/verify.mjs --full
//   node scripts/verify.mjs --only=contracts,drift,web,trace,docs,diff
// Steps: lint, contracts, fixtures, prompt, protocol, drift, web, trace, build, docs, diff, live, typecheck, python, java, integration.
import {spawnSync} from 'node:child_process'
import {existsSync,readFileSync,readdirSync,rmSync} from 'node:fs'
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
const python = detectPython()

function detectPython() {
  const candidates = isWindows ? ['python', 'python3'] : ['python3', 'python']
  for (const candidate of candidates) {
    const probe = spawnSync(candidate, ['--version'], {stdio: 'ignore'})
    if (probe.status === 0) return candidate
  }
  return isWindows ? 'python' : 'python3'
}

function publicDriftCheck() {
  const pkg = JSON.parse(readFileSync(path.join(root, 'package.json'), 'utf8'))
  const scriptNames = new Set(Object.keys(pkg.scripts || {}))
  const failures = []
  for (const file of ['README.md', 'CONTRIBUTING.md', 'docs/runtime-readiness.md']) {
    const full = path.join(root, file)
    if (!existsSync(full)) continue
    const text = readFileSync(full, 'utf8')
    for (const match of text.matchAll(/npm run ([A-Za-z0-9:_-]+)/g)) {
      if (!scriptNames.has(match[1])) failures.push(`${file}: unknown npm script "${match[1]}"`)
    }
  }
  const verifyYml = path.join(root, '.github', 'workflows', 'verify.yml')
  const composeYml = path.join(root, 'deploy', 's1-01', 'compose.yml')
  if (existsSync(verifyYml) && existsSync(composeYml)) {
    const m1 = readFileSync(verifyYml, 'utf8').match(/image:\s*(mysql:\S+)/)?.[1]
    const m2 = readFileSync(composeYml, 'utf8').match(/\$\{PF_MYSQL_IMAGE:-(mysql:[^}\s]+)\}/)?.[1]
    if (!m1 || !m2 || m1 !== m2) failures.push(`MySQL image pin mismatch: verify.yml=${m1} vs compose.yml=${m2}`)
  }
  if (failures.length) {
    for (const line of failures) console.error(`FAIL: ${line}`)
    return {status: 1}
  }
  console.log('PASS: public drift check (npm scripts + MySQL pin)')
  return {status: 0}
}

function publicDocsLinkCheck() {
  const mdFiles = ['README.md', 'CONTRIBUTING.md', 'apps/web/README.md']
  const docsDir = path.join(root, 'docs')
  if (existsSync(docsDir)) {
    for (const entry of readdirSync(docsDir)) {
      if (entry.endsWith('.md')) mdFiles.push(path.join('docs', entry))
    }
  }
  const broken = []
  let checked = 0
  for (const rel of mdFiles) {
    const full = path.join(root, rel)
    if (!existsSync(full)) continue
    const text = readFileSync(full, 'utf8')
    for (const match of text.matchAll(/\[[^\]]*\]\(([^)#\s]+)(?:#[^)]*)?\)/g)) {
      const target = match[1]
      if (/^(?:https?:|mailto:|#)/i.test(target)) continue
      checked += 1
      const resolved = path.resolve(path.dirname(full), target)
      if (!existsSync(resolved)) broken.push(`${rel} -> ${target}`)
    }
  }
  if (broken.length) {
    for (const line of broken) console.error(`FAIL broken link: ${line}`)
    return {status: 1}
  }
  console.log(`PASS: public docs link check (${mdFiles.filter(f => existsSync(path.join(root, f))).length} files, ${checked} local links)`)
  return {status: 0}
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
    // PF-OPS-MYSQL84 4: run private offline probe tests when scripts/dev/lv-probes exists;
    // in exported public trees, run the exported journey-args contract test cleanly.
    const probeDir = path.join('scripts', 'dev', 'lv-probes')
    const probeFull = path.join(root, probeDir)
    const testTargets = []
    if (existsSync(probeFull)) {
      const probes = readdirSync(probeFull).filter(name => name.endsWith('.test.mjs')).sort().map(name => path.join(probeDir, name))
      if (!probes.length) return {error: new Error(`no *.test.mjs under ${probeDir}`)}
      testTargets.push(...probes)
    }
    testTargets.push(path.join('scripts', 'journey-args.test.mjs'))
    return run(process.execPath, ['--test', ...testTargets])
  },
  // PF-EVIDENCE-01 E: every synthetic fixture declares what it does not prove.
  fixtures: () => {
    const fixtureCheck = run(process.execPath, ['scripts/check-fixtures.mjs'])
    if (fixtureCheck.status !== 0) return fixtureCheck
    const batchPolicyTest = path.join('scripts', 'dev', 'chain-04-batch-policy.test.mjs')
    if (existsSync(path.join(root, batchPolicyTest))) {
      return run(process.execPath, ['--test', batchPolicyTest])
    }
    return {status: 0}
  },
  // PF-PROMPT-01 A: the task prompt's field list must match the draft contract.
  prompt: () => run(process.execPath, ['scripts/gen-task-prompt.mjs', '--check']),
  // PF-PROVENANCE-01 A: the protocol surface must match its pinned version. Same position as the
  // other generated-artifact check, because both answer "is this file still what the contract says".
  protocol: () => run(process.execPath, ['scripts/contract-version.mjs']),
  drift: () => existsSync(path.join(root, 'scripts', 'check_docs_drift.mjs'))
    ? run(process.execPath, ['scripts/check_docs_drift.mjs'])
    : publicDriftCheck(),
  web: () => run(npm, ['run', 'web:test']),
  trace: () => run(npm, ['run', 'test:runtime']),
  build: buildStep,
  docs: () => existsSync(path.join(root, 'scripts', 'check_docs.py'))
    ? run(python, ['-X', 'utf8', 'scripts/check_docs.py'])
    : publicDocsLinkCheck(),
  diff: () => run('git', ['diff', '--check']),
  // PF-PROMPT-01 E: the live review check needs a real provider credential; CI reports the skip.
  live: async () => {
    if (!process.env.PF_MODEL_API_KEY) return skip('PF_MODEL_API_KEY not set; live review needs a real provider credential')
    if (process.env.PF_LIVE !== '1') return skip('PF_LIVE is not 1; live review runs only when explicitly enabled')
    const liveScript = path.join('scripts', 'dev', 'agent-checks', 'check-live-review.mjs')
    if (!existsSync(path.join(root, liveScript))) return skip('private live-review script not present in public export')
    return run(process.execPath, [liveScript])
  },
  typecheck: () => run(npm, ['run', 'typecheck']),
  python: () => {
    const boundary = run(python, ['-X', 'utf8', 'evals/evidence/evaluate_claims.py', '--mode', 'boundary'])
    if (boundary.status !== 0) return boundary
    const semantic = run(python, ['-X', 'utf8', 'evals/evidence/evaluate_claims.py', '--mode', 'semantic', '--min-accuracy', '0.90'])
    if (semantic.status !== 0) return semantic
    const semanticV2Path = path.join(root, 'evals', 'evidence', 'semantic-holdout-v2.tsv')
    if (existsSync(semanticV2Path)) {
      const semanticV2 = run(python, ['-X', 'utf8', 'evals/evidence/evaluate_claims.py', '--mode', 'semantic', '--input', 'evals/evidence/semantic-holdout-v2.tsv', '--min-accuracy', '0.92'])
      if (semanticV2.status !== 0) return semanticV2
    }
    const assistantEvalPath = path.join(root, 'evals', 'assistant', 'evaluate_assistant.py')
    if (existsSync(assistantEvalPath)) {
      const assistantEval = run(python, ['-X', 'utf8', 'evals/assistant/evaluate_assistant.py', '--min-accuracy', '0.95'])
      if (assistantEval.status !== 0) return assistantEval
      const assistant100Path = path.join(root, 'evals', 'assistant', 'cases-100.json')
      if (existsSync(assistant100Path)) {
        const assistant100 = run(python, ['-X', 'utf8', 'evals/assistant/evaluate_assistant.py', '--input', 'evals/assistant/cases-100.json', '--min-accuracy', '0.98'])
        if (assistant100.status !== 0) return assistant100
      }
      const assistant120Path = path.join(root, 'evals', 'assistant', 'cases-120.json')
      if (existsSync(assistant120Path)) {
        const assistant120 = run(python, ['-X', 'utf8', 'evals/assistant/evaluate_assistant.py', '--input', 'evals/assistant/cases-120.json', '--min-accuracy', '0.98'])
        if (assistant120.status !== 0) return assistant120
      }
      const assistant140Path = path.join(root, 'evals', 'assistant', 'cases-140.json')
      if (existsSync(assistant140Path)) {
        const assistant140 = run(python, ['-X', 'utf8', 'evals/assistant/evaluate_assistant.py', '--input', 'evals/assistant/cases-140.json', '--min-accuracy', '0.98'])
        if (assistant140.status !== 0) return assistant140
      }
      const assistant160Path = path.join(root, 'evals', 'assistant', 'cases-160.json')
      if (existsSync(assistant160Path)) {
        const assistant160 = run(python, ['-X', 'utf8', 'evals/assistant/evaluate_assistant.py', '--input', 'evals/assistant/cases-160.json', '--min-accuracy', '0.98'])
        if (assistant160.status !== 0) return assistant160
      }
    }
    for (const directory of ['evals/evidence', 'evals/experiments', 'evals/retrieval', 'evals/assistant', 'evals/watch', 'evals/interview', 'evals/notes']) {
      if (!existsSync(path.join(root, directory))) continue
      const tests = readdirSync(path.join(root, directory)).filter(name => name.startsWith('test_') && name.endsWith('.py'))
      if (!tests.length) return {error: new Error('no test_*.py under ' + directory)}
      const result = run(python, ['-X', 'utf8', '-m', 'unittest', 'discover', '-s', directory, '-p', 'test_*.py'])
      if (result.status !== 0) return result
    }
    for (const scriptTest of ['scripts/test_mr3_eval.py', 'scripts/test_public_export_preflight.py', 'scripts/test_seed_media_corpus.py']) {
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
    const result = run(maven, ['-q', 'test', '-Dtest=PolicySnapshotStorageTest,PublicVideoMediaTest,PublicVideoReapTest,S3VideoStorageTest,DanmuReadModelStorageTest,DanmuWriteStorageTest,S1R2StorageTest,MediaPageStorageTest,S102StorageTest,LearningCardStorageTest,LearningFlywheelStorageTest,AttemptTraceStorageTest,VideoNarrationStorageTest,JobSubjectStorageTest,VideoSearchStorageTest,VideoQaStorageTest,CommunitySourceStorageTest,QueueAdmissionStorageTest,S5ClosureStorageTest,ByokAndVectorLoopStorageTest,CourseNotesAndCardsStorageTest,DurableLedgerStorageTest,ReviewIncrementalReuseStorageTest,OutboxFaultAndFairnessStorageTest,ReviewPublishSeamTest,ReviewStageClockTest,RedisSecurityAndQuotaStorageTest,MultiUserAuthAndGatewayStorageTest,S9RealStackStorageTest,S10RealStackStorageTest,S11RealStackStorageTest,S12RealStackStorageTest,S13RealStackStorageTest,S14RealStackStorageTest,S15RealStackStorageTest,S16RealStackStorageTest,S17RealStackStorageTest,S18RealStackStorageTest,S19PublishingStorageTest,S19PlaybackStorageTest,S20LongCourseStorageTest,S21LongCaptionRealStackTest,S22RealStackJourneyTest,S27EvidenceOriginMatrixStorageTest,S28ResilienceAndTraceStorageTest,S28LearningInteractionStorageTest,S29UserLoopsStorageTest,S29IndexAndNotesStorageTest,S30ReauditClosureStorageTest,S34LifecycleAndDeliveryStorageTest,S35HardeningAndMediaStorageTest', '-DfailIfNoTests=false'], {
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
