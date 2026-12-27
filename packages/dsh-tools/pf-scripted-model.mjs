/*
 * PF-HARNESS-01 A: the scripted model adapter, isolated from tool registration.
 *
 * Only controlled.patch.yml mounts this file. The live bundle never loads it, so a missing
 * provider credential cannot silently fall back to these canned replies.
 */
import { resolve } from 'node:path'
import { readFileSync, writeFileSync } from 'node:fs'
import { pathToFileURL } from 'node:url'
import { fixture, registeredTool, review, profile } from './pf-tools.mjs'
import { reviewDraft } from './scripted-review-draft.mjs'
import { nextVideoQaStep } from './scripted-video-qa-draft.mjs'

const root = process.env.PF_DSH_SOURCE
if (!root) throw new Error('PF_DSH_SOURCE is required')
const publicEntry = path => {
  const directory = resolve(root, path)
  const manifest = JSON.parse(readFileSync(resolve(directory, 'package.json'), 'utf8'))
  return pathToFileURL(resolve(directory, manifest.main)).href
}
const { LlmAdapter, LlmError, ToolCallId, ReasoningEffortId } = await import(publicEntry('packages/llm/llm'))
const ownerId = process.env.PF_OWNER_ID ?? 'synthetic-owner-a'
const maxModelCalls = Number(process.env.PF_MAX_MODEL_CALLS ?? 8)
let modelCalls = 0

export const name = 'pf-scripted-model'
export const inject = ['llm']

class ScriptedAdapter extends LlmAdapter {
  async resolveModel(provider, model) {
    return { provider, id: model, name: model, reasoning: { efforts: [{ id: ReasoningEffortId('off'), name: 'Off' }], defaultEffort: ReasoningEffortId('off') } }
  }
  async * stream(options) {
    const names = options.tools?.map(item => item.name) ?? []
    if (names.length !== 1 || names[0] !== registeredTool) {
      const failure = /** @type {Error & {code?: string}} */ (new Error(`TOOL_REGISTRATION_MISMATCH declared=${registeredTool} visible=${names.join(',')}`))
      failure.code = 'TOOL_REGISTRATION_MISMATCH'
      throw failure
    }
    if (process.env.PF_SCENARIO === 'crash') process.exit(23)
    if (process.env.PF_SCENARIO === 'blocked') await new Promise(() => {})
    // PF-LV-13 Q7: test-only. The assembled request (system prompt, task, tool results) as the model
    // receives it, so a test can check which slot an injected unit text landed in. Overwritten per round.
    if (process.env.PF_PROMPT_CAPTURE_FILE) {
      writeFileSync(process.env.PF_PROMPT_CAPTURE_FILE, JSON.stringify({ messages: options.messages.map(message =>
        ({ role: message.role, isError: message.isError === true, text: messageText(message) })) }))
    }
    if (profile === 'video-qa') { yield * videoQaStream(options); return }
    const last = options.messages.at(-1)
    if (last?.role !== 'tool') {
      const forbidden = process.env.PF_SCENARIO === 'forbidden'
      const toolName = forbidden ? 'pwsh' : registeredTool
      const args = JSON.stringify({ case_id: process.env.PF_TARGET_CASE_ID ?? process.env.PF_BRIDGE_CASE_ID ?? fixture.case_id,
        owner_id: process.env.PF_TARGET_OWNER_ID ?? ownerId,
        authorization_revision: process.env.PF_AUTH_REV ?? 'auth-1' })
      yield { type: 'block-start', index: 0, blockType: 'tool-call' }
      yield { type: 'tool-call-delta', index: 0, id: ToolCallId('pf-call-1'), name: toolName, argumentsDelta: args }
      yield { type: 'block-end', index: 0, block: { type: 'tool-call', id: ToolCallId('pf-call-1'), name: toolName, arguments: args } }
      yield { type: 'finish', reason: { kind: 'tool-calls' } }
      return
    }
    if (last.isError) {
      const answer = JSON.stringify({ refused: 'tool_not_allowed' })
      yield { type: 'block-start', index: 0, blockType: 'text' }
      yield { type: 'text-delta', index: 0, text: answer }
      yield { type: 'block-end', index: 0, block: { type: 'text', text: answer } }
      yield { type: 'finish', reason: { kind: 'stop' } }
      return
    }
    const observed = JSON.parse(last.content.filter(block => block.type === 'text').map(block => block.text).join(''))
    const segment = observed.segments[0]
    const draft = review ? reviewDraft(observed) : { case_id: observed.case_id, transcript_revision: observed.transcript_revision,
      ...(process.env.PF_SCENARIO === 'malformed' ? {} : { assessment: 'The candidate mentioned a queue.' }),
      citation: { transcript_revision: observed.transcript_revision, segment_id: process.env.PF_SCENARIO === 'invalid' ? 'missing' : segment.id,
        start_ms: segment.start_ms, end_ms: segment.end_ms } }
    const shape = review ? REPLY_SHAPES[process.env.PF_SCENARIO] : undefined
    if (shape?.error) throw new LlmError(shape.error, shape.code)
    const answer = shape?.text ? shape.text(JSON.stringify(draft)) : JSON.stringify(draft)
    yield { type: 'block-start', index: 0, blockType: 'text' }
    yield { type: 'text-delta', index: 0, text: answer }
    yield { type: 'block-end', index: 0, block: { type: 'text', text: answer } }
    yield { type: 'finish', reason: { kind: shape?.finish ?? 'stop' } }
  }
}

/*
 * PF-MR2-08: test-only reply shapes for the review rejection diagnostics. Each one reproduces one
 * way a final reply can fail the structural gate, so the real DSH run reports its own finishReason
 * for it. The marker strings exist so a test can prove the reply and the provider message never
 * reach a frame or a log. A production spec never names these scenarios.
 */
/** @type {Record<string, {text?: (json: string) => string, finish?: string, error?: string, code?: string}>} */
const REPLY_SHAPES = {
  'reply-empty': { text: () => '' },
  'reply-prose': { text: () => 'PF_SECRET_MARKER_PROSE I could not prepare the review draft this time.' },
  // A provider that stops at its output ceiling: half an object, finish reason max-tokens.
  'reply-truncated': { text: json => `${json.slice(0, Math.floor(json.length / 2))}PF_SECRET_MARKER_TRUNCATED`, finish: 'max-tokens' },
  // INVALID_REQUEST is outside DSH's default retryable codes, so the turn ends after one request.
  'reply-error': { error: 'PF_SECRET_MARKER_PROVIDER upstream refused the request', code: 'INVALID_REQUEST' },
}

function messageText(message) {
  if (typeof message?.content === 'string') return message.content
  if (Array.isArray(message?.content)) return message.content.filter(block => block?.type === 'text').map(block => block.text).join('')
  return ''
}

/** PF-LV-13: one scripted video-qa step; the decision itself lives in scripted-video-qa-draft.mjs. */
function * videoQaStream(options) {
  const conversation = options.messages.map(message => ({ role: message.role, isError: message.isError === true, text: messageText(message) }))
  const step = nextVideoQaStep(process.env.PF_SCENARIO ?? 'success', conversation)
  if (step.type === 'call') {
    const id = ToolCallId(`pf-call-${conversation.filter(message => message.role === 'tool').length + 1}`)
    const args = JSON.stringify(step.args)
    yield { type: 'block-start', index: 0, blockType: 'tool-call' }
    yield { type: 'tool-call-delta', index: 0, id, name: registeredTool, argumentsDelta: args }
    yield { type: 'block-end', index: 0, block: { type: 'tool-call', id, name: registeredTool, arguments: args } }
    yield { type: 'finish', reason: { kind: 'tool-calls' } }
    return
  }
  const answer = JSON.stringify(step.draft)
  yield { type: 'block-start', index: 0, blockType: 'text' }
  yield { type: 'text-delta', index: 0, text: answer }
  yield { type: 'block-end', index: 0, block: { type: 'text', text: answer } }
  yield { type: 'finish', reason: { kind: 'stop' } }
}

export function apply(ctx) {
  ctx.on('llm/stream', (options, next) => {
    modelCalls++
    if (modelCalls > maxModelCalls) throw new Error('PF_MODEL_CALL_LIMIT')
    return next()
  })
  ctx.llm.registerAdapter(['pf-scripted'], new ScriptedAdapter())
}
