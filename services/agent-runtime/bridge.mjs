import { createInterface } from 'node:readline'
import { validateProtocol } from '../../packages/contracts/s1-agent-protocol.mjs'
import { AttemptHost } from './attempt-host.mjs'
import { pathToFileURL } from 'node:url'
import { validExecutionPolicy } from '../../packages/contracts/review-execution.mjs'
import { protocolBound, scenarioForMode } from '../../packages/contracts/scenario.mjs'
import { finishReasonKind, terminalErrorKind } from './review-diagnostics.mjs'

/** Production bridge decision, shared by the executable entry and boundary tests. Cleanup precedes READY. */
export async function deliverBridgeResult(host, result, spec, requireActive = () => {}, request = fetch) {
  const cleanup = await host.close()
  requireActive()
  const cleaned = cleanup.tree_stop_confirmed === true && cleanup.home_removed === true && !cleanup.close_error
  const allowed = result.delivery_usable === true && result.validation?.usable === true && cleaned &&
    !['deadline', 'cancelled'].includes(host.stopIntent)
  const reason = !cleaned ? 'cleanup_failed' : ['deadline', 'cancelled'].includes(host.stopIntent) ? host.stopIntent :
    result.quota_reason || (allowed ? 'accepted' : result.validation?.usable === false ? 'draft_rejected' : 'execution_rejected')
  /** @type {Record<string, any>} */
  const execution = spec.review ? { policy_hash: spec.policy_hash, requests_admitted: result.request_audit?.admitted,
    requests_denied: result.request_audit?.denied, output_bytes: result.output_bytes, tool_calls: result.tool_calls } : {}
  if (result.runtime_metrics) execution.runtime_metrics = result.runtime_metrics
  const frame = { task_id: spec.task_id, run_id: spec.run_id, attempt_id: spec.attempt_id,
    execution_epoch: spec.execution_epoch, provider: result.provider, model: result.model,
    response_model: result.response_model ?? 'unrecorded', ...(result.usage ? { usage: result.usage } : {}),
    delivery_usable: allowed, delivery_reason: reason,
    // PF-MR2-08 B: fixed enums only; the terminal error's message never enters the frame.
    finish_reason: finishReasonKind(result.finish_reason),
    terminal_error_kind: terminalErrorKind(result.terminal_error, result.terminal_error_code),
    execution,
    ...(result.runtime_metrics ? { runtime_metrics: result.runtime_metrics } : {}),
    // Rejected candidates never cross stdout. Keep only structural validation metadata.
    draft: allowed ? result.draft : null, validation: result.validation, registered_tools: result.registered_tools, cleanup }
  const protocolFrame = allowed ? frame : { ...frame, draft: {} }
  if (!validateProtocol('bridge_result', protocolFrame)) throw new Error('invalid bridge result frame')
  if (allowed) {
    // PF-LV-12S: the endpoint prefix comes from the scenario; the bridge main() fills it in.
    const ready = await request(`${spec.bridge_url}/internal/agent/${spec.tool_endpoint ?? 'grants'}/${encodeURIComponent(spec.attempt_id)}/ready?case_id=${encodeURIComponent(spec.case_id)}&owner_id=${encodeURIComponent(spec.owner_id)}`,
      { method: 'POST', headers: { Authorization: `Bearer ${spec.grant_token}` }, signal: AbortSignal.timeout(5000), redirect: 'error' })
    requireActive()
    if (!ready.ok) {
      const body = await ready.json().catch(() => ({})) || {}
      const known = ['ATTEMPT_UNKNOWN', 'GRANT_EXPIRED', 'ATTEMPT_ALREADY_RETURNED']
      const code = known.includes(body.code) ? body.code : ready.status === 410 ? 'GRANT_EXPIRED' : ready.status === 409 ? 'ATTEMPT_ALREADY_RETURNED' : null
      const expired = code === 'GRANT_EXPIRED' && /^GRANT_EXPIRED 已过期 \d+ 秒$/.test(body.message)
        ? body.message : code
      throw new Error(`grant ready denied: ${ready.status}${expired ? ` ${expired}` : ''}`)
    }
  }
  return frame
}

if (process.argv[1] && import.meta.url === pathToFileURL(process.argv[1]).href) await main()

export async function main(createHost = spec => new AttemptHost(spec)) {

// The first line is the RunSpec. Keep stdin open for a bounded Java cancellation handshake.
const lines = createInterface({ input: process.stdin, crlfDelay: Infinity })
const first = await new Promise(resolve => lines.once('line', resolve))
let spec, host, cancelled = false, releaseHold
const cancelledSignal = new Promise(resolve => { releaseHold = resolve })
lines.on('line', line => {
  try {
    if (JSON.parse(line).type !== 'cancel') return
    cancelled = true
    releaseHold()
    if (host) void host.requestCancel('cancelled')
  } catch { /* malformed control frames have no authority */ }
})
const requireActive = () => { if (cancelled) throw new Error('bridge cancelled by owner') }
try {
  spec = JSON.parse(first)
  if (!validateProtocol('run_spec', spec)) throw new Error('invalid bridge RunSpec')
  // PF-LV-12S: resolve the mode once. review-live shares the review endpoints; only the provider
  // differs. An unknown mode throws UNKNOWN_SCENARIO_MODE and stops the bridge before any host runs.
  const scenario = scenarioForMode(spec.mode ?? 'synthetic')
  spec.review = protocolBound(scenario)
  spec.tool_endpoint = scenario.tool_endpoint
  // PF-LV-13: `spec.review` keeps its name (boundary tests set it) but means "protocol-bound", which now
  // covers video-qa too; the review policy is validated exactly as before.
  if (spec.review && !validExecutionPolicy(spec.execution_policy)) throw new Error('EXECUTION_POLICY_INVALID')
  // PF-LV-13 Q7: a test may ask the scripted model to record the assembled request; absolute temp path only.
  const promptCaptureFile = typeof spec.test_prompt_capture_file === 'string' && /^([A-Za-z]:[\\/]|\/)/.test(spec.test_prompt_capture_file)
    ? spec.test_prompt_capture_file : undefined
  const policy = spec.review ? spec.execution_policy : null
  if (!/^http:\/\/127\.0\.0\.1:\d+$/.test(spec.bridge_url)) throw new Error('bridge must use configured local API')
  host = createHost({ ownerId: spec.owner_id, caseId: spec.case_id, dshSource: spec.dsh_source,
    mode: spec.mode ?? 'synthetic',
    homePath: spec.home_path, injectHomeRemovalFailure: spec.inject_cleanup_failure === true,
    deadlineMs: Math.min(spec.deadline_ms, policy?.deadline_ms ?? spec.deadline_ms),
    executionPolicy: policy, maxModelCalls: policy?.max_model_requests ?? 4,
    // PF-HARNESS-02 E: review needs room to page and re-read. The page count is only known after
    // the first response, so the exact clamp(pages + 2, 4, 12) is enforced by pf-tools; this is the
    // hard ceiling. The synthetic PoC keeps its 2-call assertion.
    maxToolCalls: policy?.max_tool_calls ?? 2,
    outputLimitBytes: policy?.output_limit_bytes ?? 4096,
    scenario: spec.scenario ?? 'success',
    traceFile: process.env.PF_TRACE_FILE, promptCaptureFile,
    bridge: { url: spec.bridge_url, token: spec.grant_token, attemptId: spec.attempt_id } })
  requireActive()
  const started = await host.start()
  requireActive()
  if (started.type !== 'started') {
    const error = /** @type {Error & {code?: string}} */ (new Error(`DSH start: ${started.type}`))
    if (typeof started.error?.classification === 'string') error.code = started.error.classification
    throw error
  }
  const result = await host.run(Math.max(1000, Math.min(spec.deadline_ms, 300_000)))
  requireActive()
  if (result.type !== 'result') {
    const failure = Object.assign(new Error(`DSH run: ${result.type}`), { code: result.error?.classification })
    throw failure
  }
  // PF-STATUS-01: a rejected draft must say which field broke the gate. Names only, so the line
  // stays inside the same no-text rule as the rest of the bridge diagnostics.
  if (result.validation?.usable === false) {
    process.stderr.write(`PF_REVIEW_REJECTED reason=${result.validation.reason ?? 'unknown'} fields=${JSON.stringify(result.validation.invalid_fields ?? [])}\n`)
  }
  if (spec.result_hold_ms !== undefined) {
    if (!Number.isSafeInteger(spec.result_hold_ms) || spec.result_hold_ms < 0 || spec.result_hold_ms > 15000) throw new Error('invalid result hold')
    let timer
    try { await Promise.race([new Promise(resolve => { timer = setTimeout(resolve, spec.result_hold_ms) }), cancelledSignal]) }
    finally { clearTimeout(timer) }
  }
  requireActive()
  const frame = await deliverBridgeResult(host, result, spec, requireActive)
  process.stdout.write(JSON.stringify(frame))
} catch (error) {
  const safeMsg = sanitizeBridgeErrorMessage(error?.message)
  if (host) {
    const cleanup = await host.close().catch(() => null)
    process.stderr.write(`PF_BRIDGE_FAILURE=${error?.name ?? 'Error'} classification=${error?.code ?? 'none'} tree_confirmed=${cleanup?.tree_stop_confirmed === true} home_removed=${cleanup?.home_removed === true} retained_home=${cleanup?.retained_home ?? 'none'} message=${safeMsg}\n`)
  } else process.stderr.write(`PF_BRIDGE_FAILURE=${error?.name ?? 'Error'} classification=${error?.code ?? 'none'} message=${safeMsg}\n`)
  process.exitCode = 1
} finally { lines.close() }
}

/** Redact URLs, bearer/API keys and control characters so bridge stderr never leaks provider details or prompts. */
export function sanitizeBridgeErrorMessage(raw) {
  const text = String(raw ?? '')
    .replace(/[\r\n\t]+/g, ' ')
    .replace(/https?:\/\/[^\s"'<>]+/gi, '[REDACTED_URL]')
    .replace(/\b(?:Bearer|Token)\s+[A-Za-z0-9._~+/=-]{6,}/gi, 'Bearer [REDACTED]')
    .replace(/\b(?:sk|pk|rk|ghp|github_pat|AKIA)[-_A-Za-z0-9]{10,}\b/g, '[REDACTED_KEY]')
    .replace(/([?&](?:api_?key|token|key|secret|password|auth)=)[^&\s]+/gi, '$1[REDACTED]')
    .trim()
  return (text || 'bridge_error').slice(0, 120)
}
