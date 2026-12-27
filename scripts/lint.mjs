#!/usr/bin/env node
// PF-STD-01 ratchet lint: check only files changed by the current work, never the whole repo.
// JS/Vue -> ESLint (eslint.config.js). Java -> Checkstyle (services/backend/checkstyle.xml).
// Changed set = merge-base(origin/main, HEAD)..HEAD + working tree + untracked files.
// CI checkouts are shallow, so HEAD~1 is the fallback base; a fully clean tree checks the
// last commit rather than silently passing.
import {spawnSync} from 'node:child_process'
import {existsSync} from 'node:fs'
import path from 'node:path'

const root = path.resolve(import.meta.dirname, '..')
const isWindows = process.platform === 'win32'
const maven = isWindows ? 'mvnw.cmd' : './mvnw'
const javaRoot = path.join(root, 'services', 'backend')

function git(args) {
  const result = spawnSync('git', args, {cwd: root, encoding: 'utf8'})
  return result.status === 0 ? result.stdout.trim() : ''
}

function lines(text) {
  return text ? text.split(/\r?\n/).filter(Boolean) : []
}

function refExists(ref) {
  return spawnSync('git', ['rev-parse', '--verify', '--quiet', ref], {cwd: root}).status === 0
}

function changedFiles() {
  const collected = new Set()
  // GitHub push events provide the previous SHA: covers every commit in a multi-commit push.
  const pushedFrom = process.env.PF_LINT_BASE
  if (pushedFrom && !/^0+$/.test(pushedFrom) && refExists(pushedFrom)) {
    for (const file of lines(git(['diff', '--name-only', `${pushedFrom}..HEAD`]))) collected.add(file)
  } else if (refExists('origin/main')) {
    const mergeBase = git(['merge-base', 'origin/main', 'HEAD'])
    if (mergeBase) for (const file of lines(git(['diff', '--name-only', `${mergeBase}..HEAD`]))) collected.add(file)
  }
  for (const file of lines(git(['diff', '--name-only', 'HEAD']))) collected.add(file)
  for (const file of lines(git(['ls-files', '--others', '--exclude-standard']))) collected.add(file)
  if (collected.size === 0 && refExists('HEAD~1')) {
    for (const file of lines(git(['diff', '--name-only', 'HEAD~1..HEAD']))) collected.add(file)
  }
  return [...collected].sort()
}

function run(command, args, options = {}) {
  const shell = isWindows && /\.(cmd|bat)$/i.test(command)
  return spawnSync(command, args, {cwd: root, stdio: 'inherit', env: process.env, shell, ...options})
}

// Deleted files stay in the diff but cannot be linted; only check paths that still exist.
const changed = changedFiles().filter(file => existsSync(path.join(root, file)))
const jsFiles = changed.filter(file => /^apps\/web\/src\/.*\.(js|vue)$/.test(file))
const javaFiles = changed.filter(file => /^services\/backend\/src\/.*\.java$/.test(file))

if (jsFiles.length === 0 && javaFiles.length === 0) {
  console.log('lint: no changed JS/Vue/Java files, skipped')
  process.exit(0)
}

let failed = false
if (jsFiles.length > 0) {
  console.log(`lint: eslint ${jsFiles.length} file(s)`)
  const result = run(process.execPath, ['node_modules/eslint/bin/eslint.js', ...jsFiles])
  if (result.status !== 0) failed = true
}

if (javaFiles.length > 0) {
  const includes = [...new Set(javaFiles.map(file => `**/${path.basename(file)}`))].join(',')
  console.log(`lint: checkstyle ${javaFiles.length} file(s)`)
  const result = run(maven, ['-q', 'checkstyle:check', `-Dcheckstyle.includes=${includes}`], {cwd: javaRoot})
  if (result.status !== 0) failed = true
}

if (failed) {
  console.error('lint: FAILED (see file:line above)')
  process.exit(1)
}
console.log(`lint: PASS (${jsFiles.length} JS/Vue, ${javaFiles.length} Java)`)
