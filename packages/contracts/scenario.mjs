/*
 * PF-LV-12S A: the scenario registry is the single source of truth for the agent execution chain.
 *
 * Before this file, every participant compared mode strings: `mode === 'review'`, `modes.includes(...)`,
 * a tool-name ternary in pf-tools, a file name in pf-task, a boolean in pf-request-guard, and the same
 * binary again in Java. Adding a scene meant touching all of them, and any drift between them was
 * invisible until a run failed.
 *
 * The registry declares, per scenario: its modes, exactly one tool, the tool endpoint, the tool
 * parameters, the prompt, the policy operation, whether a protocol manifest binds it, and whether the
 * request guard runs. This module only reads and validates that file; it never decides which scenario
 * is "the review one" — callers ask about the scenario they resolved.
 *
 * `PF_SCENARIOS_FILE` overrides the file path for tests (third-scenario and refusal cases). It does
 * not bypass validation: the override goes through exactly the same checks.
 */
import {createHash} from 'node:crypto'
import {existsSync, readFileSync, statSync} from 'node:fs'
import {dirname, isAbsolute, resolve} from 'node:path'
import {fileURLToPath} from 'node:url'

const CONTRACTS = dirname(fileURLToPath(import.meta.url))

/** Absolute path of the registry this process will read. */
export function registryFile() {
  const override = process.env.PF_SCENARIOS_FILE
  return override ? resolve(override) : resolve(CONTRACTS, 'scenarios.json')
}

/** A registry or mode problem with a stable code, so a caller can classify it without parsing prose. */
export class ScenarioError extends Error {
  constructor(code, detail) {
    super(`${code}: ${detail}`)
    this.name = 'ScenarioError'
    this.code = code
  }
}

const invalid = detail => new ScenarioError('SCENARIO_REGISTRY_INVALID', detail)

/**
 * PF-LV-13: what kind of draft a scenario's policy operation produces. The Java side maps the same
 * operations to execution strategies (PolicySnapshots.EXECUTIONS); an operation neither side knows is
 * refused at load, so a new scenario cannot slip past both runtimes with an unhandled draft.
 * `protocolBound` (a protocol manifest) still means "bounded execution under a signed policy"; the draft
 * profile decides which validator and run instruction apply. Today: the interview review and video-qa
 * are both protocol-bound, with different drafts.
 */
const DRAFT_PROFILES = Object.freeze({ AGENT: 'synthetic-citation', REVIEW: 'question-review', VIDEO_QA: 'video-qa' })
const nonBlank = value => typeof value === 'string' && value.trim() !== ''
const sha256 = text => createHash('sha256').update(text.replace(/\r\n/g, '\n'), 'utf8').digest('hex')

/** Manifest surface paths are repository-relative; a test root may hold the file itself. */
function surfacePath(root, key) {
  if (isAbsolute(key)) return key
  const direct = resolve(root, key)
  if (existsSync(direct)) return direct
  return resolve(root, '..', '..', key)
}

function manifestProblems(root, manifestName) {
  const path = resolve(root, manifestName)
  if (!existsSync(path) || !statSync(path).isFile()) return [`manifest ${manifestName} does not exist`]
  let manifest
  try {
    manifest = JSON.parse(readFileSync(path, 'utf8'))
  } catch (error) {
    return [`manifest ${manifestName} is not JSON: ${error?.message ?? error}`]
  }
  const surface = manifest?.surface
  if (surface === null || typeof surface !== 'object' || Array.isArray(surface) || Object.keys(surface).length === 0) {
    return [`manifest ${manifestName} has no surface map`]
  }
  const problems = []
  for (const [key, expected] of Object.entries(surface)) {
    const file = surfacePath(root, key)
    if (!existsSync(file)) { problems.push(`manifest ${manifestName} lists a missing file: ${key}`); continue }
    const actual = sha256(readFileSync(file, 'utf8'))
    if (actual !== expected) problems.push(`manifest ${manifestName} hash mismatch for ${key}`)
  }
  return problems
}

/**
 * Reads and validates the registry.
 *
 * @param {{file?: string, root?: string}} [options]
 * @returns {{version: string, scenarios: Array<object>}}
 */
export function loadScenarios(options = {}) {
  const file = options.file ?? registryFile()
  const root = options.root ?? CONTRACTS
  let raw
  try {
    raw = JSON.parse(readFileSync(file, 'utf8'))
  } catch (error) {
    throw invalid(`cannot read ${file}: ${error?.message ?? error}`)
  }
  if (!nonBlank(raw?.version)) throw invalid('registry.version is required')
  if (!Array.isArray(raw?.scenarios) || raw.scenarios.length === 0) throw invalid('registry.scenarios must be a non-empty array')

  const ids = new Set()
  const modes = new Map()
  const problems = []
  const scenarios = raw.scenarios.map((entry, index) => {
    const label = nonBlank(entry?.id) ? entry.id : `scenarios[${index}]`
    if (!nonBlank(entry?.id)) problems.push('every scenario needs a non-blank id')
    else if (ids.has(entry.id)) problems.push(`duplicate scenario id: ${entry.id}`)
    ids.add(entry?.id)

    if (!Array.isArray(entry?.modes) || entry.modes.length === 0 || entry.modes.some(mode => !nonBlank(mode))) {
      problems.push(`${label} must declare at least one non-blank mode`)
    } else {
      for (const mode of entry.modes) {
        if (modes.has(mode)) problems.push(`mode ${mode} is declared by both ${modes.get(mode)} and ${label}`)
        else modes.set(mode, label)
      }
    }

    // "Exactly one tool" is the rule the catalog, the plugin and the Java assertions all depend on.
    if (!nonBlank(entry?.tool)) problems.push(`${label} must declare exactly 1 tool (got ${Array.isArray(entry?.tool) ? entry.tool.length : typeof entry?.tool})`)
    if (!nonBlank(entry?.tool_endpoint) || entry.tool_endpoint.startsWith('/')) problems.push(`${label} needs a relative tool_endpoint`)
    if (!nonBlank(entry?.policy_operation)) problems.push(`${label} needs policy_operation`)
    else if (!Object.hasOwn(DRAFT_PROFILES, entry.policy_operation)) problems.push(`${label} policy_operation ${entry.policy_operation} has no draft profile`)
    if (typeof entry?.request_guard !== 'boolean') problems.push(`${label} needs a boolean request_guard`)
    if (!nonBlank(entry?.tool_description)) problems.push(`${label} needs tool_description`)

    const parameters = entry?.tool_parameters
    if (!Array.isArray(parameters)) problems.push(`${label} needs a tool_parameters array`)
    else for (const parameter of parameters) {
      if (!nonBlank(parameter?.name)) problems.push(`${label} has a tool parameter without a name`)
      if (parameter?.required !== undefined && typeof parameter.required !== 'boolean') problems.push(`${label} parameter ${parameter?.name} has a non-boolean required`)
    }

    if (!nonBlank(entry?.prompt)) problems.push(`${label} needs a prompt file`)
    else {
      const prompt = resolve(root, entry.prompt)
      if (!existsSync(prompt) || !statSync(prompt).isFile()) problems.push(`${label} prompt file does not exist: ${entry.prompt}`)
    }

    const manifest = entry?.protocol_manifest ?? null
    if (manifest !== null && !nonBlank(manifest)) problems.push(`${label} protocol_manifest must be null or a file name`)
    else if (manifest !== null) problems.push(...manifestProblems(root, manifest).map(problem => `${label}: ${problem}`))

    return {
      id: entry?.id, modes: entry?.modes, tool: entry?.tool, tool_endpoint: entry?.tool_endpoint,
      tool_description: entry?.tool_description, tool_parameters: parameters ?? [],
      prompt: entry?.prompt, policy_operation: entry?.policy_operation,
      protocol_manifest: manifest, request_guard: entry?.request_guard,
    }
  })
  if (problems.length) throw invalid(problems.join('; '))
  return {version: raw.version, scenarios}
}

/**
 * Mode names are the registry's own vocabulary: a mode ending in `live` uses the real provider.
 * This is the only place the naming rule is applied.
 */
export function isLiveMode(mode) {
  return typeof mode === 'string' && (mode === 'live' || mode.endsWith('-live'))
}

/** The one scenario that declares `mode`. Unknown modes throw; there is no default scenario. */
export function scenarioForMode(mode, options = {}) {
  if (!nonBlank(mode)) throw new ScenarioError('UNKNOWN_SCENARIO_MODE', `empty mode`)
  const {scenarios} = loadScenarios(options)
  const scenario = scenarios.find(item => item.modes.includes(mode))
  if (!scenario) throw new ScenarioError('UNKNOWN_SCENARIO_MODE', `no scenario declares mode ${mode}`)
  return scenario
}

/** Scenario plus the two facts the runtimes need about the mode itself. */
export function modeInfo(mode, options = {}) {
  return {mode, scenario: scenarioForMode(mode, options), live: isLiveMode(mode)}
}

/** Tool names declared by the registry (one per scenario), in file order. */
export function scenarioToolNames(options = {}) {
  return loadScenarios(options).scenarios.map(item => item.tool)
}

/**
 * A scenario that carries a protocol manifest produces a protocol-bound draft under a signed execution
 * policy (the review and, since PF-LV-13, video-qa). Callers use this instead of comparing the mode string.
 */
export function protocolBound(scenario) {
  return Boolean(scenario?.protocol_manifest)
}

/** PF-LV-13: 'synthetic-citation' | 'question-review' | 'video-qa', from the scenario's policy operation. */
export function draftProfile(scenario) {
  return scenario && Object.hasOwn(DRAFT_PROFILES, scenario.policy_operation) ? DRAFT_PROFILES[scenario.policy_operation] : null
}
