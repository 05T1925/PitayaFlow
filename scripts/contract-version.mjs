#!/usr/bin/env node
/*
 * PF-PROVENANCE-01 A: the review protocol has a version and a pinned surface.
 *
 * The version triple (RULE/MODEL/TOOL) used to be compared against itself, so REVIEW_PROTOCOL_STALE
 * could never fire while the contract underneath it changed three times. This script makes the
 * "changed the contract, forgot the version" mistake a red light instead of a memory exercise:
 *
 *   node scripts/contract-version.mjs                      # check (default)
 *   node scripts/contract-version.mjs --accept --version X  # re-pin the surface at version X
 *
 * `--accept` refuses to run when X is the current version, and refuses when the Java RULE constant
 * does not already say X. There is deliberately no way to update the hashes without changing the
 * version: that is the failure mode this gate exists to catch.
 *
 * The honest limit, repeated in the report: a hash sees the files listed below, not the semantics
 * of QuestionReviewService. A change to the degradation rules with an untouched surface stays green.
 */
import {createHash} from 'node:crypto'
import {readFileSync, writeFileSync} from 'node:fs'
import {resolve} from 'node:path'

const root = resolve(import.meta.dirname, '..')
const MANIFEST = 'packages/contracts/protocol-version.json'
const SERVICE = 'services/backend/src/main/java/dev/pitayaflow/backend/QuestionReviewService.java'

/** Files whose content is the protocol the worker and the server must agree on. */
const SURFACE = [
  'packages/contracts/s2-review-protocol.json',
  'packages/contracts/s2-review-protocol.mjs',
  'packages/contracts/prompts/review-draft-v1.txt',
  'packages/contracts/s1-agent-protocol.json',
  'services/backend/src/main/java/dev/pitayaflow/backend/ReviewDraftContract.java',
  'services/backend/src/main/java/dev/pitayaflow/backend/AnswerStatus.java',
  // PF-MR2-06: which roles each outline position accepts; reviseOutline and normalizeRefs read it.
  'packages/contracts/outline-roles.json',
]

// CRLF is a checkout detail on Windows, not a contract change: hash the normalised text.
const digest = path => createHash('sha256')
  .update(readFileSync(resolve(root, path), 'utf8').replace(/\r\n/g, '\n'), 'utf8').digest('hex')

function fail(lines) {
  for (const line of lines) console.error(line)
  process.exit(1)
}

function javaTriple() {
  const source = readFileSync(resolve(root, SERVICE), 'utf8')
  const read = name => {
    const match = new RegExp(`${name}="([^"]+)"`).exec(source)
    if (!match) throw new Error(`QuestionReviewService.${name} constant not found`)
    return match[1]
  }
  return {rule_version: read('RULE'), model_version: read('MODEL'), tool_version: read('TOOL')}
}

const manifest = JSON.parse(readFileSync(resolve(root, MANIFEST), 'utf8'))
const triple = javaTriple()
const surface = Object.fromEntries(SURFACE.map(path => [path, digest(path)]))

if (process.argv.includes('--accept')) {
  const at = process.argv.indexOf('--version')
  const version = at > 0 ? process.argv[at + 1] : undefined
  if (!version) fail(['FAIL: --accept 需要 --version <新版本>；只更新哈希不算定版。'])
  if (!/^[a-z0-9][a-z0-9-]{2,40}$/.test(version)) fail([`FAIL: 版本名不合法：${version}（小写字母、数字、连字符，3–41 位）。`])
  if (version === manifest.version) {
    fail([`FAIL: 新版本与当前版本相同（${version}）。只更新哈希不算定版，请给出新版本名。`])
  }
  if (triple.rule_version !== version) {
    fail([`FAIL: Java 的 RULE 仍是 ${triple.rule_version}，与新版本 ${version} 不一致。先改 QuestionReviewService.RULE，再定版。`])
  }
  const next = {
    version,
    ...triple,
    accepted_at: new Date().toISOString(),
    surface,
  }
  writeFileSync(resolve(root, MANIFEST), `${JSON.stringify(next, null, 2)}\n`)
  console.log(`protocol-version: ${version} 已定版（${SURFACE.length} 个协议面文件，rule/model/tool=${triple.rule_version}/${triple.model_version}/${triple.tool_version}）`)
  process.exit(0)
}

const problems = []
const changed = SURFACE.filter(path => manifest.surface?.[path] !== surface[path])
const missing = SURFACE.filter(path => !(path in (manifest.surface ?? {})))
if (changed.length) {
  problems.push('FAIL: 协议面变了，需要定版：')
  for (const path of changed) problems.push(`  - ${path}`)
  problems.push(`  当前记录版本 ${manifest.version}（accepted ${manifest.accepted_at ?? 'unknown'}）`)
  problems.push('  改完契约后运行：node scripts/contract-version.mjs --accept --version <新版本>')
}
if (missing.length) problems.push(`FAIL: protocol-version.json 未记录这些协议面文件：${missing.join(', ')}`)
for (const key of ['rule_version', 'model_version', 'tool_version']) {
  if (triple[key] !== manifest[key]) {
    problems.push(`FAIL: Java ${key}=${triple[key]} 与 protocol-version.json 的 ${manifest[key] ?? '(缺失)'} 不一致；改常量要同时定版。`)
  }
}
if (problems.length) fail(problems)
console.log(`PASS protocol-version ${manifest.version} (${SURFACE.length} files)`)
