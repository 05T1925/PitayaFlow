// Tool catalog invariants: discovery, Skill schema
// disclosure and execution admission share one source of truth. No prompt-only gating.
const EXPOSURES = new Set(['GENERAL', 'SKILL'])

export function validateCatalog({ handlers, catalog, skills }) {
  if (!plain(handlers) || !plain(catalog) || !plain(skills)) return fail('handlers, catalog and skills must be objects')
  const handlerNames = Object.keys(handlers)
  const catalogNames = Object.keys(catalog)
  const missing = handlerNames.filter(name => !catalogNames.includes(name))
  const extra = catalogNames.filter(name => !handlerNames.includes(name))
  if (missing.length || extra.length) return fail(`handlers/catalog mismatch: missing=[${missing.join(',')}] extra=[${extra.join(',')}]`)

  const declared = new Set()
  for (const [skillName, skill] of Object.entries(skills)) {
    if (!plain(skill) || !Array.isArray(skill.tools)) return fail(`invalid skill: ${skillName}`)
    for (const tool of skill.tools) {
      if (!catalog[tool]) return fail(`skill ${skillName} references unknown tool: ${tool}`)
      declared.add(tool)
    }
  }

  for (const name of handlerNames) {
    const exposure = handlers[name]?.exposure
    if (!EXPOSURES.has(exposure)) return fail(`invalid exposure for tool ${name}: ${String(exposure)}`)
    if (exposure === 'SKILL' && !declared.has(name)) return fail(`business tool not declared by any skill: ${name}`)
  }

  for (const name of catalogNames) {
    if (catalog[name]?.name !== name) return fail(`handler cannot rename tool descriptor: ${name} -> ${String(catalog[name]?.name)}`)
    if (handlers[name]?.descriptor?.name !== undefined && handlers[name].descriptor.name !== name) {
      return fail(`handler cannot rename tool descriptor: ${name} -> ${String(handlers[name].descriptor.name)}`)
    }
    if (!plain(catalog[name]) || typeof catalog[name].version !== 'string' || catalog[name].version === '') {
      return fail(`catalog descriptor ${name} must declare a version`)
    }
  }
  return { ok: true }
}

// A tool may execute only when it is in this run's registered snapshot AND either GENERAL
// or declared by an active Skill. Unknown tools never pass.
export function admitTool({ name, snapshotTools, activeSkills, handlers, skills }) {
  if (!plain(handlers) || !handlers[name]) return fail(`tool not registered: ${String(name)}`)
  if (!(snapshotTools instanceof Set) || !snapshotTools.has(name)) return fail(`tool not in run snapshot: ${name}`)
  if (handlers[name].exposure === 'GENERAL') return { ok: true, tool: name }
  const active = new Set()
  for (const skillName of activeSkills ?? []) {
    for (const tool of skills?.[skillName]?.tools ?? []) active.add(tool)
  }
  if (!active.has(name)) return fail(`skill not active for tool: ${name}`)
  return { ok: true, tool: name }
}

export function discoverTools({ snapshotTools, activeSkills, handlers, skills }) {
  const names = [...(snapshotTools ?? [])].filter(name => admitTool({ name, snapshotTools, activeSkills, handlers, skills }).ok)
  return names.sort()
}

// PF-LV-12S: tool names come from the scenario registry. The old regex read the two names out of
// pf-tools.mjs source, which made "add a scenario" a source-editing exercise; the registry is now
// the declared set and pf-tools registers whatever its scenario names.
export { scenarioToolNames as registryToolNames } from './scenario.mjs'

export function runToolCatalogCases(fixture) {
  let count = 0
  for (const item of fixture.cases) {
    const input = structuredClone(fixture.base)
    const result = applyCase(input, item)
    if (result.ok !== (item.expect === 'ok')) throw new Error(`tool-catalog case ${item.name}: expected ${item.expect}, got ${result.ok ? 'ok' : result.error}`)
    if (!result.ok && item.errorIncludes && !result.error.includes(item.errorIncludes)) {
      throw new Error(`tool-catalog case ${item.name}: error "${result.error}" does not mention "${item.errorIncludes}"`)
    }
    count++
  }
  return count
}

function applyCase(input, item) {
  switch (item.op) {
    case 'validate':
      return validateCatalog(input)
    case 'dropHandler':
      delete input.handlers[item.name]
      return validateCatalog(input)
    case 'addHandler':
      input.handlers[item.name] = { exposure: 'GENERAL', descriptor: { name: item.name } }
      return validateCatalog(input)
    case 'skillUnknown':
      input.skills[item.skill] = { tools: [item.tool] }
      return validateCatalog(input)
    case 'undeclare':
      delete input.skills[item.skill]
      return validateCatalog(input)
    case 'renameDescriptor':
      input.catalog[item.name].name = item.renamed
      return validateCatalog(input)
    case 'admit':
      return admitTool({
        name: item.tool,
        snapshotTools: new Set(item.snapshotTools),
        activeSkills: new Set(item.activeSkills),
        handlers: input.handlers,
        skills: input.skills
      })
    default:
      throw new Error(`unknown tool-catalog op: ${item.op}`)
  }
}

function plain(value) {
  return value !== null && typeof value === 'object' && !Array.isArray(value)
}

function fail(error) {
  return { ok: false, error }
}
