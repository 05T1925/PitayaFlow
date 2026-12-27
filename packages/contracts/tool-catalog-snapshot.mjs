// Build-time tool catalog snapshot. Names come from the real registrations in
// pf-tools.mjs; exposure and Skill declarations come from tool-declarations.json.
// The generated JSON is what the backend startup guard reads, so a drift between
// declarations and registrations fails `npm run check`, not production startup.
import {createHash} from 'node:crypto'
import {readFileSync} from 'node:fs'
import {registryToolNames, validateCatalog} from './tool-catalog.mjs'

const PLUGIN = new URL('../dsh-tools/pf-tools.mjs', import.meta.url)
const DECLARATIONS = new URL('../dsh-tools/tool-declarations.json', import.meta.url)
// PF-LV-12S: the declared tool set is the scenario registry, not a regex over the plugin source.
const REGISTRY = new URL('./scenarios.json', import.meta.url)

/**
 * Read source text with LF endings, so a hash describes the file's content rather than the
 * checkout's line-ending setting.
 *
 * Without this, a fresh Windows clone (CRLF) computes a different `pluginSha256` than the Linux CI
 * that generated the snapshot, and `check.mjs` fails on a tree where nothing changed — the same
 * false red `scripts/contract-version.mjs` already avoids for the protocol surface.
 */
export function normalizeSource(text) {
  return text.replace(/\r\n/g, '\n')
}

export function generateToolCatalog() {
  const pluginSource = normalizeSource(readFileSync(PLUGIN, 'utf8'))
  const declarationsSource = normalizeSource(readFileSync(DECLARATIONS, 'utf8'))
  const registrySource = normalizeSource(readFileSync(REGISTRY, 'utf8'))
  const declarations = JSON.parse(declarationsSource)
  const registered = registryToolNames()
  const declared = Object.keys(declarations.tools ?? {})
  const missing = registered.filter(name => !declared.includes(name))
  const phantom = declared.filter(name => !registered.includes(name))
  if (missing.length || phantom.length) throw new Error(`tool declarations drift: missing=[${missing}] phantom=[${phantom}]`)

  const handlers = {}
  const catalog = {}
  for (const name of registered) {
    handlers[name] = {exposure: declarations.tools[name]?.exposure, descriptor: {name}}
    catalog[name] = {name, version: '1.0.0'}
  }
  const valid = validateCatalog({handlers, catalog, skills: declarations.skills ?? {}})
  if (!valid.ok) throw new Error(`tool catalog invalid: ${valid.error}`)

  const declaredBy = name => Object.entries(declarations.skills ?? {})
    .filter(([, skill]) => skill.tools?.includes(name)).map(([skill]) => skill).sort()
  return {
    version: 'tool-catalog-v1',
    generatedFrom: {
      registry: 'packages/contracts/scenarios.json',
      registrySha256: createHash('sha256').update(registrySource).digest('hex'),
      plugin: 'packages/dsh-tools/pf-tools.mjs',
      pluginSha256: createHash('sha256').update(pluginSource).digest('hex'),
      declarations: 'packages/dsh-tools/tool-declarations.json',
      declarationsSha256: createHash('sha256').update(declarationsSource).digest('hex')
    },
    skills: declarations.skills ?? {},
    tools: registered.sort().map(name => ({name, exposure: declarations.tools[name].exposure, declaredBy: declaredBy(name)}))
  }
}

export function serializeToolCatalog(catalog) {
  return `${JSON.stringify(catalog, null, 2)}\n`
}
