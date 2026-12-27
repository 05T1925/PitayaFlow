// Narrow evidence fallback contract:
// render only complete, in-scope, whitelisted metric evidence; never raw tool JSON,
// never unverified numbers, and always mark synthetic data.
export const ALLOWED_METRICS = ['bullet_count']
export const MARKERS = ['VERIFIED', 'SYNTHETIC', 'UNVERIFIED']
const TIMEZONE = 'Asia/Shanghai'
const MAX_ITEMS = 10

export function checkEvidenceItem(item, scope) {
  if (!item || typeof item !== 'object' || Array.isArray(item)) return fail('invalid_evidence_item')
  if (item.raw !== undefined || item.data?.raw !== undefined) return fail('raw_tool_json_forbidden')
  if (item.runId !== scope.runId || item.ownerId !== scope.ownerId) return fail('out_of_scope')
  const videoIds = scope.videoIds instanceof Set ? scope.videoIds : new Set(scope.videoIds ?? [])
  if (!videoIds.has(item.data?.videoId)) return fail('out_of_scope')
  if (!MARKERS.includes(item.marker)) return fail('marker_required')
  if (item.data?.demo === true && item.marker !== 'SYNTHETIC') return fail('synthetic_marker_required')
  if (item.marker === 'UNVERIFIED') return fail('unverified_value_forbidden')
  if (item.data?.complete !== true) return fail('incomplete_evidence')
  if (!ALLOWED_METRICS.includes(item.data?.metric)) return fail('metric_not_whitelisted')
  if (!Number.isSafeInteger(item.data?.value) || item.data.value < 0) return fail('value_not_verified_integer')
  if (typeof item.data?.date !== 'string' || !/^\d{4}-\d{2}-\d{2}$/.test(item.data.date)) return fail('invalid_date')
  if (item.data?.timezone !== TIMEZONE) return fail('timezone_mismatch')
  return { ok: true }
}

export function renderEvidenceFallback(items, scope) {
  if (!Array.isArray(items) || items.length === 0) return fail('no_usable_evidence')
  for (const item of items) {
    const checked = checkEvidenceItem(item, scope)
    if (!checked.ok) return { ok: false, reason: `${item?.id ?? 'unknown'}: ${checked.reason}` }
  }
  const sorted = [...items].sort((a, b) => a.data.date.localeCompare(b.data.date) || a.data.videoId.localeCompare(b.data.videoId)).slice(0, MAX_ITEMS)
  const synthetic = sorted.some(item => item.marker === 'SYNTHETIC')
  const lines = sorted.map(item => `${item.data.date} ${item.data.videoId} ${item.data.value} 条弹幕。`)
  const text = (synthetic ? '【模拟数据】\n' : '') + lines.join('\n')
  return { ok: true, text, markers: synthetic ? ['SYNTHETIC'] : ['VERIFIED'], ids: sorted.map(item => item.id) }
}

export function runEvidenceFallbackCases(fixture) {
  let count = 0
  for (const item of fixture.cases) {
    const items = buildItems(fixture, item)
    const result = renderEvidenceFallback(items, fixture.scope)
    if (result.ok !== (item.expect === 'ok')) throw new Error(`evidence-fallback case ${item.name}: expected ${item.expect}, got ${result.ok ? 'ok' : result.reason}`)
    if (!result.ok && item.reasonIncludes && !result.reason.includes(item.reasonIncludes)) {
      throw new Error(`evidence-fallback case ${item.name}: reason "${result.reason}" does not mention "${item.reasonIncludes}"`)
    }
    count++
  }
  return count
}

function buildItems(fixture, item) {
  const items = structuredClone(fixture.items)
  if (item.op === 'empty') return []
  if (item.op === 'append') return [...items, structuredClone(item.item)]
  if (item.op === 'patch') {
    const target = { ...items[item.index], ...structuredClone(item.patch) }
    target.data = { ...items[item.index].data, ...(item.patch?.data ?? {}) }
    items[item.index] = target
  }
  return items
}

function fail(reason) {
  return { ok: false, reason }
}
