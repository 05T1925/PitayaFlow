/*
 * PF-LV-13 Q19: which prompt text pf-task really mounts in a live attempt.
 *
 * The scripted bundle (controlled.patch.yml) never loads pf-task, so the first video-qa segment proved
 * the scenario's prompt only through the registry, not through the plugin a live run mounts. This test
 * imports the real plugin under each live mode with a fake DSH context and hashes the section text it
 * hands to the system prompt. No provider is contacted: the plugin is a pure file read plus one call.
 */
import assert from 'node:assert/strict'
import {createHash} from 'node:crypto'
import {readFileSync} from 'node:fs'
import test from 'node:test'
import {fileURLToPath} from 'node:url'

const here = new URL('./', import.meta.url)
const contracts = new URL('../contracts/', import.meta.url)
const sha256 = bytes => createHash('sha256').update(Buffer.from(bytes.toString('utf8').replace(/\r\n/g, '\n'), 'utf8')).digest('hex')
const fileSha = relative => sha256(readFileSync(fileURLToPath(new URL(relative, contracts))))

// The interview review prompt is a frozen protocol surface; the literal matches protocol-version.json (LF-normalized).
const REVIEW_PROMPT_SHA256 = '9a9b8a168b9573e0de77c82a18f1a9d9799efa5a0d4d7f2b31a5781759d2da38'

let generation = 0

/** Import a fresh copy of pf-task under `mode` and return every section it contributes. */
async function mountedSections(mode) {
  const saved = process.env.PF_ATTEMPT_MODE
  process.env.PF_ATTEMPT_MODE = mode
  try {
    generation += 1
    const plugin = await import(`./pf-task.mjs?mode=${encodeURIComponent(mode)}&g=${generation}`)
    const sections = []
    plugin.apply({systemPrompt: {section: entry => sections.push(entry)}})
    return {plugin, sections}
  } finally {
    if (saved === undefined) delete process.env.PF_ATTEMPT_MODE
    else process.env.PF_ATTEMPT_MODE = saved
  }
}

test('Q19 video-qa-live mounts exactly the video-qa prompt bytes', async () => {
  const {plugin, sections} = await mountedSections('video-qa-live')
  assert.deepEqual(plugin.inject, ['systemPrompt'])
  assert.equal(sections.length, 1)
  const [section] = sections
  assert.equal(section.name, 'pf-task')
  assert.equal(section.interpolate, false)
  assert.equal(sha256(Buffer.from(section.text, 'utf8')), fileSha('prompts/video-qa-v1.txt'))
  assert.notEqual(sha256(Buffer.from(section.text, 'utf8')), REVIEW_PROMPT_SHA256)
})

test('Q19 review-live still mounts the frozen review prompt', async () => {
  const {sections} = await mountedSections('review-live')
  assert.equal(sections.length, 1)
  assert.equal(sha256(Buffer.from(sections[0].text, 'utf8')), REVIEW_PROMPT_SHA256)
  assert.equal(fileSha('prompts/review-draft-v1.txt'), REVIEW_PROMPT_SHA256)
})

test('Q19 the live bundle is the one that loads pf-task', () => {
  // attempt-worker picks live.patch.yml for every mode ending in -live; pf-task must be inserted there,
  // otherwise the hash above is never reached by a real attempt.
  const live = readFileSync(fileURLToPath(new URL('live.patch.yml', here)), 'utf8').replace(/\r\n/g, '\n')
  assert.match(live, /^\s+- id: pf-task\n\s+name: '\.\/pf-task\.mjs'$/m)
})
