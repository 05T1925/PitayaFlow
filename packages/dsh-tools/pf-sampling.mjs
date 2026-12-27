/*
 * PF-DETERMINISM-01 A: pin the decoding temperature for the live bundle.
 *
 * Why this exists: `llm-deepseek/src/serialize.ts` only writes `temperature` into the provider
 * request when `options.temperature` is defined; when nobody sets it the provider default wins
 * (deepseek-chat ships 1.0). Three runs of the same fixture produced 7 / 20 / 20 `reviewed` with
 * zero dropped references, so the variance is sampling, not validation.
 *
 * DSH exposes the request config as a waterfall (`packages/core/agent-loop/src/agent.ts`
 * `agent/request`), so a plugin can pin the value without forking the adapter. Spreading after
 * `next()` means later listeners still run and this value wins.
 *
 * The audit file is written by this plugin, not inferred by the caller: `applied` says a request
 * was actually proposed with the pinned value, and `requests` counts them. A live attempt that
 * never reaches this waterfall is indistinguishable from "we forgot to mount it", so the worker
 * fails such an attempt as SAMPLING_NOT_APPLIED instead of trusting configuration.
 */
import { writeFileSync } from 'node:fs'

const SOURCE = 'pf-sampling'

export const name = SOURCE

export function apply(ctx) {
  const raw = process.env.PF_MODEL_TEMPERATURE
  const temperature = raw === undefined || raw.trim() === '' ? 0 : Number(raw)
  const valid = Number.isFinite(temperature) && temperature >= 0 && temperature <= 2
  const auditPath = process.env.PF_SAMPLING_FILE ?? null

  const writeAudit = patch => {
    if (!auditPath) return
    try {
      writeFileSync(auditPath, JSON.stringify({ source: SOURCE, temperature: valid ? temperature : null, ...patch }))
    } catch { /* the worker treats a missing audit as SAMPLING_NOT_APPLIED */ }
  }

  if (!valid) {
    // DSH isolates plugin apply errors, so throwing alone would leave the run looking normal to the
    // worker; the audit carries the same failure in a form the worker can read back.
    writeAudit({ apply_error: `PF_MODEL_TEMPERATURE=${JSON.stringify(String(raw))}`, applied: false, requests: 0 })
    throw new Error(`PF_SAMPLING_INVALID_TEMPERATURE: ${String(raw)}`)
  }

  let requests = 0
  writeAudit({ applied: false, requests: 0, mounted: true })
  ctx.on('agent/request', async (_payload, next) => {
    const proposed = await next()
    requests += 1
    writeAudit({ applied: true, requests, last_request_at_ms: Date.now(), proposed_temperature: proposed?.temperature ?? null })
    return { ...proposed, temperature }
  })
}
