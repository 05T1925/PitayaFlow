// PF-UI-03 A: pure timeline/lane math for the danmaku overlay.
// No DOM, no third-party danmaku library; the caller decides how to render or thin.

const DEFAULT_LEAD_MS = 0
const DEFAULT_TRAIL_MS = 6000
const DEFAULT_LANES = 4
const DEFAULT_WIDTH_PX = 640
const DEFAULT_SPEED_PX_PER_MS = 0.12
const DEFAULT_CHAR_WIDTH_PX = 14
const DEFAULT_GAP_MS = 180

function finite(value, fallback) {
  const number = Number(value)
  return Number.isFinite(number) ? number : fallback
}

function textOf(item) {
  return String(item?.text ?? '')
}

function idOf(item) {
  return String(item?.danmu_id ?? '')
}

function byTimeThenId(left, right) {
  return finite(left?.playback_ms, 0) - finite(right?.playback_ms, 0) || idOf(left).localeCompare(idOf(right))
}

function itemsOrEmpty(items) {
  return Array.isArray(items) ? items : []
}

function hasTime(item) {
  return item && Number.isFinite(Number(item.playback_ms))
}

/** Items whose playback position falls inside [currentMs - trail, currentMs + lead]. */
export function visibleAt(items, currentMs, {lead = DEFAULT_LEAD_MS, trail = DEFAULT_TRAIL_MS} = {}) {
  const current = finite(currentMs, 0)
  const lower = current - Math.max(0, finite(trail, DEFAULT_TRAIL_MS))
  const upper = current + Math.max(0, finite(lead, DEFAULT_LEAD_MS))
  return itemsOrEmpty(items)
    .filter(item => hasTime(item) && Number(item.playback_ms) >= lower && Number(item.playback_ms) <= upper)
    .slice()
    .sort(byTimeThenId)
}

/**
 * Greedy lane assignment. A lane is free only after the previous item's full
 * traversal (container width + text width) at the configured speed. Items that
 * cannot fit are returned in `overflow`; the caller must thin/report them.
 */
export function assignLanes(items, options = {}) {
  const laneCount = Math.max(1, Math.floor(finite(options.lanes, DEFAULT_LANES)))
  const widthPx = Math.max(1, finite(options.widthPx, DEFAULT_WIDTH_PX))
  const speed = Math.max(0.001, finite(options.speedPxPerMs, DEFAULT_SPEED_PX_PER_MS))
  const charWidth = Math.max(1, finite(options.charWidthPx, DEFAULT_CHAR_WIDTH_PX))
  const gapMs = Math.max(0, finite(options.gapMs, DEFAULT_GAP_MS))

  const freeAt = Array.from({length: laneCount}, () => Number.NEGATIVE_INFINITY)
  const lanes = Array.from({length: laneCount}, () => [])
  const placed = []
  const overflow = []

  for (const item of itemsOrEmpty(items).filter(hasTime).slice().sort(byTimeThenId)) {
    const startMs = Number(item.playback_ms)
    const estimatedWidth = Math.max(1, [...textOf(item)].length) * charWidth
    const durationMs = Math.max(1000, Math.round((widthPx + estimatedWidth) / speed) + gapMs)
    const lane = freeAt.findIndex(free => free <= startMs)
    if (lane < 0) {
      overflow.push(item)
      continue
    }
    freeAt[lane] = startMs + durationMs
    const entry = {...item, lane, durationMs}
    lanes[lane].push(entry)
    placed.push(entry)
  }
  return {lanes, placed, overflow}
}

/**
 * Uniform time-based thinning. Keeps the first item, the last item and evenly
 * spaced positions; author/highlight items are kept first when such fields exist.
 * Output preserves the input order. Never mutates the input.
 */
export function densityCap(items, max) {
  const list = itemsOrEmpty(items).slice()
  const limit = Math.max(0, Math.floor(finite(max, list.length)))
  if (list.length <= limit) return list
  if (limit === 0) return []
  if (limit === 1) return [list[0]]

  const selected = new Set()
  list.forEach((item, index) => {
    if (item?.is_self === true || item?.is_author === true || item?.author_priority === true || item?.highlight === true) selected.add(index)
  })
  for (const index of [...selected]) if (selected.size > limit) selected.delete(index)

  const remaining = limit - selected.size
  if (remaining > 0) {
    const pool = list.map((_, index) => index).filter(index => !selected.has(index))
    if (remaining === 1) {
      selected.add(pool[Math.floor((pool.length - 1) / 2)])
    } else {
      for (let step = 0; step < remaining; step += 1) {
        selected.add(pool[Math.round((step * (pool.length - 1)) / (remaining - 1))])
      }
    }
  }
  return [...selected].sort((left, right) => left - right).map(index => list[index])
}

/*
 * PF-S3-02: the player reads danmu through /danmu/window pages, a (playback_ms, id) cursor and a
 * has_more flag, instead of the legacy first 500 rows. These helpers decide what to fetch for a
 * playback position and how a page changes the loaded window; the caller does the request and
 * drops responses that belong to an older video or version.
 */
export const DANMAKU_WINDOW_LIMIT = 200
/** How far before the play head the overlay shows items; the loaded window must cover it. */
export const DANMAKU_TRAIL_MS = 6500
/** Fetch the next page once the play head is this close to the end of what is loaded. */
export const DANMAKU_LOOKAHEAD_MS = 20000

export function emptyDanmakuWindow() {
  return {loaded: false, startMs: 0, items: [], hasMore: false, nextAfterMs: 0, nextAfterId: 0, revision: 0}
}

/**
 * The request that keeps `positionMs` (minus the overlay trail, plus the lookahead) covered, or
 * null when the loaded window already covers it. `reset` means the page replaces the window:
 * nothing loaded yet, a seek back before the window, or a jump past what is loaded.
 */
export function nextWindowRequest(state, positionMs, {trail = DANMAKU_TRAIL_MS, lookahead = DANMAKU_LOOKAHEAD_MS} = {}) {
  const position = Math.max(0, finite(positionMs, 0))
  const from = Math.max(0, position - Math.max(0, finite(trail, DANMAKU_TRAIL_MS)))
  if (!state?.loaded || from < state.startMs) return {afterMs: from, afterId: 0, reset: true}
  if (!state.hasMore) return null
  if (from > state.nextAfterMs) return {afterMs: from, afterId: 0, reset: true}
  if (position + Math.max(0, finite(lookahead, DANMAKU_LOOKAHEAD_MS)) >= state.nextAfterMs) {
    return {afterMs: state.nextAfterMs, afterId: state.nextAfterId, reset: false}
  }
  return null
}

/** A new window state after one page; never mutates `state`. Appended rows are deduplicated by id. */
export function applyWindowPage(state, page, request) {
  const base = request?.reset || !state?.loaded ? emptyDanmakuWindow() : state
  const seen = new Set(base.items.map(idOf))
  const added = itemsOrEmpty(page?.items).filter(item => !seen.has(idOf(item)))
  return {
    loaded: true,
    startMs: request?.reset || !state?.loaded ? Math.max(0, finite(request?.afterMs, 0)) : base.startMs,
    items: [...base.items, ...added],
    hasMore: page?.has_more === true,
    nextAfterMs: finite(page?.next_after_ms, base.nextAfterMs),
    nextAfterId: finite(page?.next_after_id, base.nextAfterId),
    revision: finite(page?.revision, base.revision),
  }
}
