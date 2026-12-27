/*
 * PF-PROMPT-01 A: the versioned task contract, contributed as a system-prompt section.
 *
 * The text lives in packages/contracts/prompts/review-draft-v1.txt so it can be diffed and
 * reviewed as prose; this file only wires it into DSH. The section sits right after the
 * deployment persona (order 0) and before the tool documentation, so the app identity wins over
 * the bundle's generic "software engineer assistant" prefix.
 */
import { readFileSync } from 'node:fs'
import { resolve } from 'node:path'
import { fileURLToPath } from 'node:url'
import { scenarioForMode } from '../contracts/scenario.mjs'

// PF-LV-12S: the prompt file is the scenario's, not a hard-coded review file. For interview-review
// it still resolves to prompts/review-draft-v1.txt, so the mounted bytes are unchanged.
const contracts = fileURLToPath(new URL('../contracts/', import.meta.url))
const prompt = readFileSync(resolve(contracts, scenarioForMode(process.env.PF_ATTEMPT_MODE ?? 'synthetic').prompt), 'utf8')

export const name = 'pf-task'
export const inject = ['systemPrompt']

export function apply(ctx) {
  ctx.systemPrompt.section({ name: 'pf-task', order: 400, interpolate: false, text: prompt })
}
