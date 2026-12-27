/**
 * Primary/auxiliary model slot resolution and pre-dispatch reasoning-effort validation.
 * Aligned with DSH v0.4.0-alpha.1 auxiliary model slots and reasoning policy checks.
 */
import { readFileSync } from 'node:fs'

export const MODEL_SLOT_ERROR_CODES = Object.freeze({
  UNKNOWN_SLOT: 'UNKNOWN_MODEL_SLOT',
  UNSUPPORTED_REASONING_EFFORT: 'UNSUPPORTED_REASONING_EFFORT',
  INVALID_SLOT_OVERRIDE: 'INVALID_SLOT_OVERRIDE',
})

const VALID_TIERS = new Set(['primary', 'auxiliary'])
const VALID_EFFORTS = new Set(['off', 'low', 'medium', 'high'])

const DEFAULT_CONTRACT = Object.freeze(
  JSON.parse(readFileSync(new URL('../../packages/contracts/model-slots.json', import.meta.url), 'utf8')),
)

/** Structured model-slot resolution error compatible with error-envelope.mjs. */
export class ModelSlotError extends Error {
  /**
   * @param {string} code
   * @param {string} message
   * @param {Record<string, unknown>} [details]
   */
  constructor(code, message, details = {}) {
    super(message)
    this.name = 'ModelSlotError'
    this.code = code
    this.details = Object.freeze({ ...details })
  }
}

/** @param {unknown} value */
function nonBlankString(value) {
  return typeof value === 'string' && value.trim().length > 0 ? value.trim() : null
}

/** @param {unknown} value */
function positiveInt(value) {
  if (typeof value !== 'number' || !Number.isFinite(value) || value <= 0) return null
  return Math.floor(value)
}

/**
 * Normalize supported reasoning efforts from either a string array (`['off', 'low']`)
 * or DSH `resolveModel()` capability objects (`{ reasoning: { efforts: [{ id: 'off' }] } }`).
 *
 * @param {unknown} entry
 * @returns {string[] | null}
 */
function extractSupportedEfforts(entry) {
  if (Array.isArray(entry)) {
    return entry
      .map(item => {
        if (typeof item === 'string') return item.trim().toLowerCase()
        if (item && typeof item === 'object' && 'id' in item) {
          return typeof item.id === 'string' ? item.id.trim().toLowerCase() : null
        }
        return null
      })
      .filter(/** @returns {item is string} */ item => typeof item === 'string' && item.length > 0)
  }
  if (entry && typeof entry === 'object') {
    const rec = /** @type {Record<string, unknown>} */ (entry)
    if (Array.isArray(rec.reasoning_efforts)) return extractSupportedEfforts(rec.reasoning_efforts)
    if (Array.isArray(rec.reasoningEfforts)) return extractSupportedEfforts(rec.reasoningEfforts)
    if (rec.reasoning && typeof rec.reasoning === 'object') {
      const reasoning = /** @type {Record<string, unknown>} */ (rec.reasoning)
      if (Array.isArray(reasoning.efforts)) return extractSupportedEfforts(reasoning.efforts)
    }
  }
  return null
}

/**
 * Build a unified catalog lookup map keyed by `"provider/model"` and fallback `"model"`.
 *
 * @param {unknown} customCatalog
 * @returns {Map<string, Record<string, unknown>>}
 */
function buildCatalogMap(customCatalog) {
  /** @type {Map<string, Record<string, unknown>>} */
  const map = new Map()
  const baseCatalog = DEFAULT_CONTRACT.catalog ?? {}
  for (const [key, entry] of Object.entries(baseCatalog)) {
    if (entry && typeof entry === 'object') {
      const record = /** @type {Record<string, unknown>} */ (entry)
      map.set(key, record)
      if (typeof record.provider === 'string' && typeof record.model === 'string') {
        map.set(`${record.provider}/${record.model}`, record)
      }
    }
  }
  if (Array.isArray(customCatalog)) {
    for (const item of customCatalog) {
      if (!item || typeof item !== 'object') continue
      const record = /** @type {Record<string, unknown>} */ (item)
      const provider = nonBlankString(record.provider)
      const model = nonBlankString(record.model) ?? nonBlankString(record.id)
      if (provider && model) map.set(`${provider}/${model}`, record)
      if (model) map.set(model, record)
    }
  } else if (customCatalog && typeof customCatalog === 'object') {
    for (const [key, value] of Object.entries(/** @type {Record<string, unknown>} */ (customCatalog))) {
      if (!value || typeof value !== 'object') continue
      const record = /** @type {Record<string, unknown>} */ (value)
      map.set(key, record)
      const provider = nonBlankString(record.provider)
      const model = nonBlankString(record.model) ?? nonBlankString(record.id)
      if (provider && model) map.set(`${provider}/${model}`, record)
    }
  }
  return map
}

/**
 * Map a PitayaFlow execution mode or scenario id to one of the contracted model slots.
 *
 * @param {string | null | undefined} mode
 * @param {string | null | undefined} [scenarioId]
 * @returns {string}
 */
export function slotIdForMode(mode, scenarioId = null) {
  const cleanScenario = nonBlankString(scenarioId)
  if (cleanScenario && Object.hasOwn(DEFAULT_CONTRACT.slots, cleanScenario)) {
    return cleanScenario
  }
  const cleanMode = nonBlankString(mode) ?? 'synthetic'
  if (Object.hasOwn(DEFAULT_CONTRACT.slots, cleanMode)) return cleanMode
  if (cleanMode === 'review' || cleanMode.startsWith('review-follow-up')) return cleanMode.startsWith('review-follow-up') ? 'review-follow-up' : 'interview-review'
  if (cleanMode.startsWith('review-')) return 'interview-review'
  if (cleanMode === 'video-qa' || cleanMode.startsWith('video-qa-')) return 'video-qa'
  if (cleanMode.startsWith('course-notes')) return 'course-notes'
  if (cleanMode.startsWith('comment-watch')) return 'comment-watch'
  if (cleanMode.startsWith('timeline-report')) return 'timeline-report'
  if (cleanMode.startsWith('session-title')) return 'session-title'
  if (cleanMode.startsWith('compaction')) return 'compaction'
  if (cleanMode.startsWith('companion')) return 'companion-chat'
  return 'interview-review'
}

/** Return the frozen contract definition of all slots and default tiers. */
export function loadModelSlots() {
  return DEFAULT_CONTRACT
}

/**
 * Resolve a business task slot to its concrete `{ provider, model, tier, reasoning_effort }`
 * and validate that the target model declares support for the requested reasoning effort
 * before any outbound model call occurs.
 *
 * @param {string} slotId
 * @param {{
 *   overrides?: string | Record<string, unknown> | null,
 *   catalog?: Record<string, unknown> | Array<Record<string, unknown>> | null,
 *   reasoningEffort?: string | null,
 *   reasoning_effort?: string | null,
 * }} [options]
 */
export function resolveModelSlot(slotId, options = {}) {
  const cleanSlotId = nonBlankString(slotId)
  if (!cleanSlotId || !Object.hasOwn(DEFAULT_CONTRACT.slots, cleanSlotId)) {
    throw new ModelSlotError(
      MODEL_SLOT_ERROR_CODES.UNKNOWN_SLOT,
      `Unknown model slot: ${String(slotId)}`,
      { slot_id: cleanSlotId ?? String(slotId ?? '') },
    )
  }

  const slotDef = DEFAULT_CONTRACT.slots[cleanSlotId]
  const catalogMap = buildCatalogMap(options?.catalog)
  const rawOverrides = options?.overrides ?? null

  /** @type {unknown} */
  let slotOverride = null
  /** @type {Record<string, unknown>} */
  const tierOverrides = {}

  if (typeof rawOverrides === 'string') {
    slotOverride = rawOverrides
  } else if (rawOverrides !== null && typeof rawOverrides === 'object' && !Array.isArray(rawOverrides)) {
    const map = /** @type {Record<string, unknown>} */ (rawOverrides)
    if (map.primary && typeof map.primary === 'object' && !Array.isArray(map.primary)) {
      tierOverrides.primary = map.primary
    }
    if (map.auxiliary && typeof map.auxiliary === 'object' && !Array.isArray(map.auxiliary)) {
      tierOverrides.auxiliary = map.auxiliary
    }
    if (Object.hasOwn(map, cleanSlotId)) {
      slotOverride = map[cleanSlotId]
    } else if (nonBlankString(map.provider) || nonBlankString(map.model)) {
      slotOverride = map
    }
  } else if (rawOverrides !== null) {
    throw new ModelSlotError(
      MODEL_SLOT_ERROR_CODES.INVALID_SLOT_OVERRIDE,
      `Invalid model slot override type for ${cleanSlotId}`,
      { slot_id: cleanSlotId },
    )
  }

  let resolvedTier = slotDef.tier
  let overrideSource = 'default'
  /** @type {string | null} */
  let explicitProvider = null
  /** @type {string | null} */
  let explicitModel = null
  /** @type {string | null} */
  let overrideEffort = null
  /** @type {string[] | null} */
  let overrideSupportedEfforts = null
  /** @type {number | null} */
  let overrideContextWindow = null
  /** @type {number | null} */
  let overrideMaxOutput = null

  if (typeof slotOverride === 'string') {
    const normalizedTier = slotOverride.trim().toLowerCase()
    if (!VALID_TIERS.has(normalizedTier)) {
      throw new ModelSlotError(
        MODEL_SLOT_ERROR_CODES.INVALID_SLOT_OVERRIDE,
        `Slot override tier must be primary or auxiliary (got ${slotOverride})`,
        { slot_id: cleanSlotId, tier: slotOverride },
      )
    }
    resolvedTier = normalizedTier
    overrideSource = 'tier'
  } else if (slotOverride !== null && typeof slotOverride === 'object' && !Array.isArray(slotOverride)) {
    const rec = /** @type {Record<string, unknown>} */ (slotOverride)
    if (rec.tier !== undefined) {
      const normalizedTier = nonBlankString(rec.tier)?.toLowerCase() ?? ''
      if (!VALID_TIERS.has(normalizedTier)) {
        throw new ModelSlotError(
          MODEL_SLOT_ERROR_CODES.INVALID_SLOT_OVERRIDE,
          `Slot override tier must be primary or auxiliary (got ${String(rec.tier)})`,
          { slot_id: cleanSlotId },
        )
      }
      resolvedTier = normalizedTier
      overrideSource = 'tier'
    }
    explicitProvider = nonBlankString(rec.provider)
    explicitModel = nonBlankString(rec.model)
    if ((explicitProvider && !explicitModel) || (!explicitProvider && explicitModel)) {
      throw new ModelSlotError(
        MODEL_SLOT_ERROR_CODES.INVALID_SLOT_OVERRIDE,
        `Explicit model override for ${cleanSlotId} requires both provider and model`,
        { slot_id: cleanSlotId },
      )
    }
    if (explicitProvider && explicitModel) {
      overrideSource = 'explicit_model'
    }
    overrideEffort = nonBlankString(rec.reasoning_effort) ?? nonBlankString(rec.reasoningEffort)
    overrideSupportedEfforts = extractSupportedEfforts(rec)
    overrideContextWindow = positiveInt(rec.context_window) ?? positiveInt(rec.contextWindow)
    overrideMaxOutput = positiveInt(rec.configured_max_output_tokens) ?? positiveInt(rec.max_output_tokens) ?? positiveInt(rec.maxOutputTokens)
  } else if (slotOverride !== null) {
    throw new ModelSlotError(
      MODEL_SLOT_ERROR_CODES.INVALID_SLOT_OVERRIDE,
      `Invalid override value for slot ${cleanSlotId}`,
      { slot_id: cleanSlotId },
    )
  }

  const tierDef = DEFAULT_CONTRACT.tiers[resolvedTier]
  const tierCustom = /** @type {Record<string, unknown> | undefined} */ (tierOverrides[resolvedTier])
  const tierProvider = nonBlankString(tierCustom?.provider) ?? tierDef.provider
  const tierModel = nonBlankString(tierCustom?.model) ?? tierDef.model

  const provider = explicitProvider ?? tierProvider
  const model = explicitModel ?? tierModel
  const catalogKey = `${provider}/${model}`
  const catalogEntry = catalogMap.get(catalogKey) ?? catalogMap.get(model) ?? null

  const requestedEffortRaw =
    overrideEffort ??
    nonBlankString(options?.reasoningEffort) ??
    nonBlankString(options?.reasoning_effort) ??
    slotDef.reasoning_effort
  const reasoningEffort = requestedEffortRaw.toLowerCase()

  const supportedEfforts =
    overrideSupportedEfforts ??
    extractSupportedEfforts(catalogEntry) ??
    extractSupportedEfforts(tierCustom) ??
    extractSupportedEfforts(tierDef) ??
    []

  if (!VALID_EFFORTS.has(reasoningEffort) || !supportedEfforts.includes(reasoningEffort)) {
    throw new ModelSlotError(
      MODEL_SLOT_ERROR_CODES.UNSUPPORTED_REASONING_EFFORT,
      `Model ${catalogKey} does not support reasoning_effort="${reasoningEffort}" for slot "${cleanSlotId}" (supported: [${supportedEfforts.join(', ')}])`,
      {
        slot_id: cleanSlotId,
        tier: resolvedTier,
        provider,
        model,
        requested_effort: reasoningEffort,
        supported_efforts: [...supportedEfforts],
      },
    )
  }

  const contextWindow =
    overrideContextWindow ??
    positiveInt(catalogEntry?.context_window) ??
    positiveInt(tierCustom?.context_window) ??
    slotDef.context_window ??
    tierDef.context_window

  const modelMaxOutput =
    positiveInt(catalogEntry?.max_output_tokens) ??
    positiveInt(tierCustom?.max_output_tokens) ??
    tierDef.default_max_output_tokens

  const configuredMaxOutput = Math.min(
    overrideMaxOutput ?? slotDef.configured_max_output_tokens ?? tierDef.default_max_output_tokens,
    modelMaxOutput,
  )

  const deliveryEnforced = slotDef.delivery_enforced === true
  const rawEffectiveEffort = nonBlankString(slotDef.effective_reasoning_effort)?.toLowerCase() ?? null
  const effectiveReasoningEffort = rawEffectiveEffort && VALID_EFFORTS.has(rawEffectiveEffort)
    ? rawEffectiveEffort
    : null
  const enforcedRequestFields = Array.isArray(slotDef.enforced_request_fields)
    ? Object.freeze(slotDef.enforced_request_fields.filter(item => typeof item === 'string'))
    : Object.freeze([])
  const declaredOnlyFields = Array.isArray(slotDef.declared_only_fields)
    ? Object.freeze(slotDef.declared_only_fields.filter(item => typeof item === 'string'))
    : Object.freeze([])

  return Object.freeze({
    slot_id: cleanSlotId,
    tier: resolvedTier,
    provider,
    model,
    reasoning_effort: reasoningEffort,
    effective_reasoning_effort: effectiveReasoningEffort,
    delivery_enforced: deliveryEnforced,
    enforced_request_fields: enforcedRequestFields,
    declared_only_fields: declaredOnlyFields,
    supported_reasoning_efforts: Object.freeze([...supportedEfforts]),
    context_window: contextWindow,
    configured_max_output_tokens: configuredMaxOutput,
    override_source: overrideSource,
  })
}
