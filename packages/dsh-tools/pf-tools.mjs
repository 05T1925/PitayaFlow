/*
 * PF-HARNESS-01 A: controlled tool registration, independent of the model adapter.
 *
 * This plugin owns the declared-tool assertion and the audit line. It never answers model
 * requests; scripted replies live in pf-scripted-model.mjs, and the live bundle keeps the
 * real llm-deepseek plugin mounted with only this file added.
 */
import { resolve } from 'node:path'
import { readFileSync, writeFileSync } from 'node:fs'
import { pathToFileURL } from 'node:url'
import { draftProfile, scenarioForMode } from '../contracts/scenario.mjs'
import { validateContextEnvelope } from '../contracts/context-envelope.mjs'
import { createToolCircuit, planToolBatch } from '../../services/agent-runtime/tool-circuit.mjs'
import { deliverEvidencePage, requireDeliverableEvidence } from './evidence-page.mjs'

const root = process.env.PF_DSH_SOURCE
if (!root) throw new Error('PF_DSH_SOURCE is required')
const publicEntry = path => {
  const directory = resolve(root, path)
  const manifest = JSON.parse(readFileSync(resolve(directory, 'package.json'), 'utf8'))
  return pathToFileURL(resolve(directory, manifest.main)).href
}
const { defineTool } = await import(publicEntry('packages/core/tools'))
const fixtureName = process.env.PF_FIXTURE_ID === 'b' ? 'synthetic-case-b.json' : 'synthetic-case.json'
export const fixture = process.env.PF_BRIDGE_URL ? null : JSON.parse(readFileSync(new URL(`../contracts/${fixtureName}`, import.meta.url), 'utf8'))
// PF-LV-12S: the scenario registry is the declared set. The tool name, endpoint, parameters and
// description all come from it; an unknown mode fails plugin load with UNKNOWN_SCENARIO_MODE.
export const scenario = scenarioForMode(process.env.PF_ATTEMPT_MODE ?? 'synthetic')
// PF-LV-13: the draft profile, not "has a manifest", says which scenario is the interview review; video-qa
// is protocol-bound too but pages and drafts differently.
export const profile = draftProfile(scenario)
export const review = profile === 'question-review'
export const registeredTool = scenario.tool
if (typeof registeredTool !== 'string' || registeredTool === '') throw new Error('PF_TOOL_NOT_DECLARED: empty registry tool')
// Parameter schema is per scenario: today the review tool only takes a cursor, the synthetic tool
// echoes the three identifiers it was granted.
const toolParameters = Object.fromEntries(scenario.tool_parameters.map(parameter => [parameter.name,
  { type: 'string', ...(parameter.required === false ? {} : { required: true }) }]))
const declaresQuery = scenario.tool_parameters.some(parameter => parameter.name === 'query')
const CLASSIFIED_TOOL_ERRORS = ['QUERY_BUDGET_EXCEEDED']
const ownerId = process.env.PF_OWNER_ID ?? 'synthetic-owner-a'
const maxToolCalls = Number(process.env.PF_MAX_TOOL_CALLS ?? 8)
const circuitThreshold = Math.max(1, Number(process.env.PF_TOOL_CIRCUIT_THRESHOLD ?? 3) || 3)
let circuitSnapshot = null
const rawCircuitSnapshot = process.env.PF_TOOL_CIRCUIT_SNAPSHOT
if (rawCircuitSnapshot !== undefined && rawCircuitSnapshot !== '') {
  try {
    circuitSnapshot = JSON.parse(rawCircuitSnapshot)
  } catch {
    throw Object.assign(new Error('TOOL_CIRCUIT_SNAPSHOT_INVALID: invalid JSON'), {
      code: 'TOOL_CIRCUIT_SNAPSHOT_INVALID',
    })
  }
  if (!isValidCircuitSnapshot(circuitSnapshot)) {
    throw Object.assign(new Error('TOOL_CIRCUIT_SNAPSHOT_INVALID: invalid structure'), {
      code: 'TOOL_CIRCUIT_SNAPSHOT_INVALID',
    })
  }
}
let toolCalls = 0
// Review pages are declared by the server, so the exact quota is only known after page one.
let pageLimit = null

export const name = 'pf-tools'
export const inject = ['tools']

export function apply(ctx) {
  // PF-HARNESS-02 B: register first, then read back what the runtime actually exposes. Writing the
  // declared constant alone would self-certify a tool list the model never sees.
  const toolCircuit = createToolCircuit({
    maxConsecutiveFailures: circuitThreshold,
    initialFailures: normalizeCircuitSnapshot(circuitSnapshot),
  })
  let toolCircuitTrips = 0
  const delivery = { evidence_too_large: false }
  let auditPayload = null
  let batchTracker = null
  if (process.env.PF_TOOL_BATCH_ITEMS) {
    try {
      batchTracker = planToolBatch(JSON.parse(process.env.PF_TOOL_BATCH_ITEMS), { batchId: process.env.PF_BATCH_ID ?? null })
    } catch (error) {
      throw Object.assign(new Error('PF_TOOL_BATCH_INVALID'), { cause: error })
    }
  }

  const persistAudit = () => {
    if (!process.env.PF_AUDIT_FILE || !auditPayload) return
    writeFileSync(process.env.PF_AUDIT_FILE, JSON.stringify({
      ...auditPayload,
      tool_circuit_trips: toolCircuitTrips,
      tool_circuit_snapshot: toolCircuit.snapshot(),
      ...delivery,
    }))
  }

  let registrationError = null
  try {
    ctx.tools.register(defineTool({
      name: registeredTool,
      // A segment_id cursor gives a total order even inside one millisecond, so callers never
      // have to dedupe; next_cursor is passed back verbatim until it is null.
      description: scenario.tool_description,
      parameters: toolParameters,
      output: { schema: { type: 'string' }, render: (_args, value) => [{ type: 'text', text: value }] },
      async execute(args) {
        requireDeliverableEvidence(delivery)
        toolCalls++
        const callIndex = toolCalls - 1
        // PF-HARNESS-02 E: the review quota comes from the first page's totals; synthetic keeps 2.
        if (toolCalls > Math.min(pageLimit ?? maxToolCalls, maxToolCalls)) {
          const results = batchTracker?.finalize('BUDGET_EXHAUSTED', callIndex - 1)
          throw /** @type {Error & { batch_results?: unknown }} */ (Object.assign(new Error('PF_TOOL_CALL_LIMIT'), { batch_results: results }))
        }

        const dispatched = await toolCircuit.dispatch(registeredTool, async () => {
          // A tool is started only after budget and circuit admission, immediately before the
          // handler performs its first grant or bridge request.
          if (batchTracker && callIndex < batchTracker.plannedCount) batchTracker.start(callIndex)
          const grant = process.env.PF_GRANT_FILE
            ? JSON.parse(readFileSync(process.env.PF_GRANT_FILE, 'utf8'))
            : { owner_id: ownerId, case_id: fixture.case_id, authorization_revision: process.env.PF_AUTH_REV ?? 'auth-1', allowed: true }
          if (process.env.PF_BRIDGE_URL) {
            // Scope comes from the attempt's own environment, never from model-supplied arguments.
            const caseId = process.env.PF_BRIDGE_CASE_ID
            if (!caseId || !ownerId) throw new Error('PF_SCOPE_DENIED')
            const cursor = typeof args.cursor === 'string' && args.cursor.length > 0 ? `&cursor=${encodeURIComponent(args.cursor)}` : ''
            // PF-LV-13: `query` is forwarded only when the scenario declares it (video-qa); the server
            // validates it and owns the per-attempt budget.
            const query = declaresQuery && typeof args.query === 'string' && args.query.length > 0 ? `&query=${encodeURIComponent(args.query)}` : ''
            const endpoint = `${process.env.PF_BRIDGE_URL}/internal/agent/${scenario.tool_endpoint}/${encodeURIComponent(process.env.PF_BRIDGE_ATTEMPT)}/source?case_id=${encodeURIComponent(caseId)}&owner_id=${encodeURIComponent(ownerId)}${cursor}${query}`
            const response = await fetch(endpoint, { headers: { Authorization: `Bearer ${process.env.PF_BRIDGE_TOKEN}` },
              signal: AbortSignal.timeout(5000), redirect: 'error' })
            if (!response.ok) {
              // A spent query budget is a classified tool error the model can read and recover from.
              const body = await response.json().catch(() => null)
              if (CLASSIFIED_TOOL_ERRORS.includes(body?.code)) throw new Error(`PF_TOOL_${body.code}`)
              throw new Error(`PF_SCOPE_DENIED_${response.status}`)
            }
            const payload = await response.json()
            if (review && pageLimit === null) pageLimit = reviewPageLimit(payload)
            if (profile === 'video-qa') {
              if (pageLimit === null) pageLimit = videoQaPageLimit(payload)
              return JSON.stringify(withCheckedEnvelope(payload))
            }
            return JSON.stringify(payload)
          }
          if (!grant.allowed || args.case_id !== grant.case_id || args.owner_id !== grant.owner_id ||
              args.authorization_revision !== grant.authorization_revision || args.case_id !== fixture.case_id) throw new Error('PF_SCOPE_DENIED')
          return JSON.stringify(fixture)
        })

        if (!dispatched.admitted) {
          toolCircuitTrips++
          if (auditPayload) auditPayload.tool_circuit_snapshot = dispatched.circuit_snapshot
          persistAudit()
          const results = batchTracker?.finalize('CIRCUIT_OPEN', callIndex)
          const tripped = /** @type {Error & { code?: string, batch_results?: unknown }} */ (new Error(`PF_TOOL_CIRCUIT_OPEN:${dispatched.code}`))
          tripped.code = dispatched.code
          tripped.batch_results = results
          throw tripped
        }
        if (!dispatched.ok) {
          if (dispatched.tripped) {
            toolCircuitTrips++
            if (auditPayload) auditPayload.tool_circuit_snapshot = dispatched.circuit_snapshot
            persistAudit()
          }
          if (dispatched.tripped) batchTracker?.finalize('CIRCUIT_OPEN', callIndex)
          else if (dispatched.failure_class === 'CANCELLED' || dispatched.code === 'CANCELLED') {
            batchTracker?.finalize('USER_CANCELLED', callIndex)
          } else if (dispatched.code === 'PF_TOOL_CALL_LIMIT' || dispatched.code === 'BUDGET_EXHAUSTED') {
            batchTracker?.finalize('BUDGET_EXHAUSTED', callIndex)
          }
          throw dispatched.error instanceof Error ? dispatched.error : new Error('PF_TOOL_ERROR')
        }

        if (auditPayload) {
          auditPayload.tool_circuit_snapshot = dispatched.circuit_snapshot
          persistAudit()
        }
        const delivered = deliverEvidencePage(dispatched.result, () => {
          delivery.evidence_too_large = true
          persistAudit()
        })
        batchTracker?.complete(callIndex, { status: 'COMPLETED', result: delivered })
        return delivered
      },
    }))
  } catch (error) { registrationError = error }
  const visible = visibleToolNames(ctx)
  const declared = [registeredTool]
  const registrationOk = registrationError === null && visible.length === declared.length &&
    declared.every(name => visible.includes(name))
  auditPayload = {
    declared, visible, registration_ok: registrationOk,
    inherited_secret_marker: Boolean(process.env.PF_SECRET_MARKER),
    inherited_provider_key: Boolean(process.env.DEEPSEEK_API_KEY),
    credential_present: Boolean(process.env.PF_CREDENTIAL_MARKER),
    model_key_present: Boolean(process.env.PF_MODEL_API_KEY),
  }
  persistAudit()
  process.stderr.write(`PF_TOOL_REGISTRY=${JSON.stringify({ declared, visible, ok: registrationOk })}\n`)
  // The plugin error is isolated by the runtime, so the host re-checks this audit before the first
  // model step; the throw keeps the failure visible in logs and in the adapter's tool-list check.
  if (!registrationOk) throw new Error(`TOOL_REGISTRATION_MISMATCH declared=${declared.join(',')} visible=${visible.join(',')}`)
}

function isValidCircuitSnapshot(value) {
  if (value === null || typeof value !== 'object' || Array.isArray(value)) return false
  const aggregate = Number.isInteger(value.max_consecutive_failures) && value.max_consecutive_failures > 0 &&
    value.failures !== null && typeof value.failures === 'object' && !Array.isArray(value.failures) &&
    Object.entries(value.failures).every(([name, count]) => typeof name === 'string' && name.trim() !== '' && Number.isInteger(count) && count >= 0)
  const singleTool = typeof value.tool_name === 'string' && value.tool_name.trim() !== '' &&
    Number.isInteger(value.consecutive_failures) && value.consecutive_failures >= 0 &&
    Number.isInteger(value.circuit_threshold) && value.circuit_threshold > 0 &&
    Number.isSafeInteger(value.event_seq) && value.event_seq >= 0 &&
    typeof value.failure_class === 'string' && value.failure_class.trim() !== '' &&
    Number.isSafeInteger(value.param_correction_count) && value.param_correction_count >= 0
  if (!aggregate && !singleTool) return false
  if (aggregate && value.tripped_tools !== undefined && (!Array.isArray(value.tripped_tools) || value.tripped_tools.some(name => typeof name !== 'string' || name.trim() === ''))) return false
  if (value.event_seq !== undefined && (!Number.isSafeInteger(value.event_seq) || value.event_seq < 0)) return false
  if (value.batch_id !== undefined && value.batch_id !== null && (typeof value.batch_id !== 'string' && typeof value.batch_id !== 'number')) return false
  if (value.attempt_id !== undefined && value.attempt_id !== null && typeof value.attempt_id !== 'string') return false
  if (value.failure_class !== undefined && value.failure_class !== null && typeof value.failure_class !== 'string') return false
  if (value.param_correction_count !== undefined && (!Number.isSafeInteger(value.param_correction_count) || value.param_correction_count < 0)) return false
  return true
}

function normalizeCircuitSnapshot(value) {
  if (value === null || value.failures !== undefined) return value
  return {
    tool_name: value.tool_name,
    failures: { [value.tool_name]: value.consecutive_failures },
    event_seq: value.event_seq,
    batch_id: value.batch_id,
    attempt_id: value.attempt_id,
    param_correction_count: value.param_correction_count,
  }
}

/** PF-HARNESS-02 E: clamp(pages + 2, 4, 12) from the first page's own totals. */
function reviewPageLimit(payload) {
  const total = Number(payload?.total_segments)
  const returned = Number(payload?.returned_segments)
  const budget = Number(payload?.char_budget) || 24_000
  const segments = Array.isArray(payload?.segments) ? payload.segments : []
  if (!Number.isSafeInteger(total) || total <= 0 || !Number.isSafeInteger(returned) || returned <= 0) return null
  const chars = segments.reduce((sum, segment) => sum + String(segment?.text ?? '').length, 0)
  const pages = Math.max(1, Math.ceil((total * (chars / returned)) / budget))
  return Math.min(12, Math.max(4, pages + 2))
}

/** PF-LV-13: the server states clamp(pages + 2, 3, 8) on every video-qa page; anything else is refused. */
function videoQaPageLimit(payload) {
  const limit = Number(payload?.tool_call_limit)
  if (!Number.isSafeInteger(limit) || limit < 3 || limit > 8) throw new Error('PF_TOOL_PAYLOAD_INVALID: tool_call_limit')
  return limit
}

/**
 * PF-LV-13: the video-qa payload carries a context envelope. It is validated against
 * context-envelope.json and handed to the model in its normalised form, so every part shows its
 * declared trust; a malformed envelope fails the call instead of reaching the model unlabelled.
 */
function withCheckedEnvelope(payload) {
  const checked = validateContextEnvelope(payload?.context_envelope)
  if (!checked.ok) throw new Error(`PF_TOOL_PAYLOAD_INVALID: ${checked.error}`)
  return { ...payload, context_envelope: checked.value }
}

function visibleToolNames(ctx) {
  try {
    return ctx.tools.schemas().map(schema => schema.name).sort()
  } catch {
    return []
  }
}
