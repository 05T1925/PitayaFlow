#!/usr/bin/env node
/*
 * PF-EVIDENCE-01 E / PF-MR2-03: synthetic fixtures declare limits, and saved bridge frames must
 * still satisfy the current bridge_result protocol.
 *
 * The core statements match apps/web/src/lib/synthetic-disclaimer.js (the report footer). Extra
 * fixture-specific statements are allowed. Prints the full list so the preflight output is visible.
 *
 * Usage: node scripts/check-fixtures.mjs
 */
import { existsSync, readFileSync } from 'node:fs'
import { createHash } from 'node:crypto'
import { spawnSync } from 'node:child_process'
import path from 'node:path'
import { fileURLToPath, pathToFileURL } from 'node:url'
import { validateProtocol } from '../packages/contracts/s1-agent-protocol.mjs'

const ROOT_DIR = fileURLToPath(new URL('..', import.meta.url))
const FILES = [
  '../packages/contracts/synthetic-case.json',
  '../packages/contracts/synthetic-case-b.json',
  '../packages/contracts/fixtures/semantic-interview.json',
  '../packages/contracts/fixtures/negative-interview.json',
  '../packages/contracts/fixtures/holdout-interview.json',
  '../packages/contracts/fixtures/scale-transcript.json',
]
const CORE = ['不代表真实语音识别效果', '对话为项目自编，不是真实面试', '不证明模型质量或产品可用']
const EVIDENCE_SEGMENTS = ['docs', 'handoffs', 'gov', 'pf-mr2-01-evidence', 'bridge-frames.json']
const HANDOFF_FRAMES_PATH = path.join(ROOT_DIR, ...EVIDENCE_SEGMENTS)
const RESOURCE_FRAMES_URL = new URL('../services/backend/src/test/resources/review-bridge-frames.json', import.meta.url)
const hasHandoffEvidence = existsSync(HANDOFF_FRAMES_PATH)
const BRIDGE_FRAME_FILES = process.env.PF_MR2_BRIDGE_FRAMES
  ? [process.env.PF_MR2_BRIDGE_FRAMES]
  : (hasHandoffEvidence ? [pathToFileURL(HANDOFF_FRAMES_PATH), RESOURCE_FRAMES_URL] : [RESOURCE_FRAMES_URL])
const bridgeRequired = JSON.parse(readFileSync(new URL('../packages/contracts/s1-agent-protocol.json', import.meta.url), 'utf8')).bridge_result.required

let bad = 0
for (const relative of FILES) {
  const fixture = JSON.parse(readFileSync(new URL(relative, import.meta.url), 'utf8'))
  const list = fixture.does_not_prove
  if (!Array.isArray(list) || list.length === 0 || list.some(item => typeof item !== 'string' || item.trim() === '')) {
    console.error(`FAIL: ${relative} needs a non-empty does_not_prove string array`)
    bad++
    continue
  }
  const missing = CORE.filter(item => !list.includes(item))
  if (missing.length) {
    console.error(`FAIL: ${relative} misses core statement(s): ${missing.join(' / ')}`)
    bad++
    continue
  }
  console.log(`${relative}: ${list.join(' / ')}`)
}
if (bad) process.exit(1)
console.log(`PASS: ${FILES.length} synthetic fixtures declare does_not_prove`)
for (const source of BRIDGE_FRAME_FILES) {
  const frames = JSON.parse(readFileSync(source, 'utf8'))
  if (!Array.isArray(frames) || frames.length === 0) {
    console.error(`FAIL: ${source} must contain a non-empty bridge frame array`)
    bad++
    continue
  }
  for (const [index, frame] of frames.entries()) {
    if (validateProtocol('bridge_result', frame)) continue
    const missing = Object.keys(bridgeRequired).filter(key => !frame || !Object.hasOwn(frame, key))
    console.error(`FAIL: ${source} bridge frame ${index + 1} missing required key(s): ${missing.join(', ') || 'none; required value has invalid type'}`)
    bad++
  }
  if (!bad) console.log(`PASS: ${frames.length} frozen bridge frames satisfy bridge_result protocol (${source})`)
}
if (!process.env.PF_MR2_BRIDGE_FRAMES && hasHandoffEvidence) {
  // Compare frozen private Git index blob with the test resource's working bytes when present.
  const evidence = EVIDENCE_SEGMENTS.join('/')
  const copy = 'services/backend/src/test/resources/review-bridge-frames.json'
  const indexed = spawnSync('git', ['show', `:${evidence}`], { cwd: ROOT_DIR })
  if(indexed.status!==0) {
    console.error(`FAIL: cannot read indexed frozen bridge frames: ${evidence}`)
    bad++
  } else {
    const digest=bytes=>createHash('sha256').update(bytes).digest('hex')
    const evidenceHash=digest(indexed.stdout),copyHash=digest(readFileSync(new URL(`../${copy}`,import.meta.url)))
    if(evidenceHash!==copyHash){
      console.error(`FAIL: frozen bridge frame SHA-256 mismatch: index:${evidence} ${evidenceHash} != worktree:${copy} ${copyHash}`)
      bad++
    } else console.log(`PASS: frozen bridge frame SHA-256 equal ${evidenceHash} (index:${evidence}, worktree:${copy})`)
  }
}
if (bad) process.exit(1)
