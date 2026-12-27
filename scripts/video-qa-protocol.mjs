#!/usr/bin/env node
/*
 * PF-LV-13: keeps packages/contracts/video-qa-protocol.json honest, the way contract-version.mjs keeps the
 * review's protocol-version.json. `--check` (default) fails when a surface file changed without the
 * manifest; `--accept` rewrites the hashes after a reviewed change. The scenario registry refuses to load
 * a mismatched manifest at startup (JS and Java), so this is the tool that fixes that on purpose.
 */
import {createHash} from 'node:crypto'
import {readFileSync, writeFileSync} from 'node:fs'
import {fileURLToPath} from 'node:url'
import {join} from 'node:path'

const repo = fileURLToPath(new URL('..', import.meta.url))
const file = join(repo, 'packages/contracts/video-qa-protocol.json')
const sha256 = path => createHash('sha256').update(readFileSync(join(repo, path), 'utf8').replace(/\r\n/g, '\n'), 'utf8').digest('hex')
const manifest = JSON.parse(readFileSync(file, 'utf8'))
const drift = Object.entries(manifest.surface).filter(([path, hash]) => sha256(path) !== hash).map(([path]) => path)
if (process.argv.includes('--accept')) {
  for (const path of Object.keys(manifest.surface)) manifest.surface[path] = sha256(path)
  if (drift.length) manifest.accepted_at = new Date().toISOString()
  writeFileSync(file, `${JSON.stringify(manifest, null, 2)}\n`)
  console.log(`ACCEPTED video-qa-protocol ${manifest.version} (${Object.keys(manifest.surface).length} files, ${drift.length} changed)`)
} else if (drift.length) {
  console.error(`FAIL video-qa-protocol ${manifest.version}: changed without --accept: ${drift.join(', ')}`)
  process.exit(1)
} else console.log(`PASS video-qa-protocol ${manifest.version} (${Object.keys(manifest.surface).length} files)`)
