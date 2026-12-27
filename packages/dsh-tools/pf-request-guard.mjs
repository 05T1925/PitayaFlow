import { readFileSync, writeFileSync } from 'node:fs'
import { requireDeliverableEvidence } from './evidence-page.mjs'
import { validExecutionPolicy } from '../contracts/review-execution.mjs'
import { modeInfo, scenarioForMode } from '../contracts/scenario.mjs'
import { resolveModelSlot, slotIdForMode } from '../../services/agent-runtime/model-slots.mjs'

export const name = 'pf-request-guard'

/** Covers DSH request preparation, including same-step retries, before adapter prepareCall/stream. */
export function apply(ctx) {
  // PF-LV-12S: the scenario declares whether the request guard applies; an unknown mode throws.
  const attemptMode = process.env.PF_ATTEMPT_MODE ?? 'synthetic'
  const scenario = scenarioForMode(attemptMode)
  if (!scenario.request_guard) return
  const live = modeInfo(attemptMode).live === true
  const slot = resolveModelSlot(slotIdForMode(attemptMode, scenario.id))
  const policy = JSON.parse(process.env.PF_EXECUTION_POLICY ?? 'null')
  const path = process.env.PF_REQUEST_AUDIT_FILE
  const inventory = process.env.PF_AUDIT_FILE
  const until = Number(process.env.PF_REQUEST_DEADLINE_AT)
  // PF-LV-13: the review policy is checked exactly as before; a video-qa policy is the other signed shape.
  if (!validExecutionPolicy(policy) || !path || !Number.isSafeInteger(until) || until <= 0) {
    throw new Error('PF_EXECUTION_POLICY_INVALID')
  }
  const audit = { version: policy.version, mounted: true, limit: policy.max_model_requests, admitted: 0, denied: 0, reason: 'none' }
  // A failed write throws before the provider is reached; worker/host also require this audit.
  const persist = () => writeFileSync(path, JSON.stringify(audit))
  persist()
  ctx.on('agent/request', async (_payload, next) => {
    // Tool failures may be recoverable to the SDK. An undeliverable evidence page is terminal.
    if (inventory) requireDeliverableEvidence(JSON.parse(readFileSync(inventory, 'utf8')))
    const reason = Date.now() >= until ? 'deadline' : audit.admitted >= audit.limit ? 'model_call_limit' : null
    if (reason) {
      audit.denied++; audit.reason = reason; persist()
      throw new Error(`PF_${reason.toUpperCase()}`)
    }
    audit.admitted++; persist()
    const proposed = await next()
    /** @type {Record<string, unknown>} */
    const overrides = {}
    // Only live DSH runs use the thinking/reasoning adapter pinned in live.patch.yml; scripted runs stay untouched.
    if (live && slot.delivery_enforced && slot.enforced_request_fields.includes('reasoningEffort') && slot.effective_reasoning_effort) {
      overrides.reasoningEffort = slot.effective_reasoning_effort
    }
    // Only VIDEO_QA has a signed token ceiling. Never raise a smaller SDK-proposed limit,
    // and never exceed the slot's contracted maxTokens ceiling when enforced.
    // Java independently checks the aggregate across requests at publication.
    if (policy.version === 'video-qa-execution-1') {
      const slotCap = slot.delivery_enforced && slot.enforced_request_fields.includes('maxTokens')
        ? slot.configured_max_output_tokens
        : policy.max_output_tokens
      const ceiling = Math.min(policy.max_output_tokens, slotCap)
      const maxTokens = Math.min(proposed.maxTokens ?? ceiling, ceiling)
      if (!Number.isSafeInteger(maxTokens) || maxTokens < 1) throw new Error('PF_EXECUTION_POLICY_INVALID')
      overrides.maxTokens = maxTokens
    }
    return Object.keys(overrides).length === 0 ? proposed : { ...proposed, ...overrides }
  })
}
