import {describe, expect, test} from 'vitest'
import {applyWindowPage, assignLanes, densityCap, emptyDanmakuWindow, nextWindowRequest, visibleAt, DANMAKU_TRAIL_MS} from './danmaku.js'

const item = (id, playbackMs, text = '合成弹幕') => ({danmu_id: id, playback_ms: playbackMs, text})

describe('visibleAt', () => {
  test('empty input returns an empty array', () => {
    expect(visibleAt([], 1000)).toEqual([])
    expect(visibleAt(null, 1000)).toEqual([])
  })

  test('keeps only items inside [current - trail, current + lead]', () => {
    const items = [item('a', 999), item('b', 1000), item('c', 1500), item('d', 1501)]
    expect(visibleAt(items, 1500, {trail: 500, lead: 0}).map(entry => entry.danmu_id)).toEqual(['b', 'c'])
  })

  test('sorts by playback time and then by id for the same instant', () => {
    const items = [item('c', 2000), item('a', 1000), item('b', 2000)]
    expect(visibleAt(items, 2000, {trail: 2000, lead: 0}).map(entry => entry.danmu_id)).toEqual(['a', 'b', 'c'])
  })

  test('malformed rows are ignored instead of throwing', () => {
    expect(visibleAt([null, {danmu_id: 'x'}, item('y', 10)], 10, {trail: 10, lead: 0}).map(entry => entry.danmu_id)).toEqual(['y'])
  })
})

describe('assignLanes', () => {
  test('empty input produces the requested number of empty lanes and no overflow', () => {
    const result = assignLanes([], {lanes: 3})
    expect(result.lanes).toHaveLength(3)
    expect(result.placed).toEqual([])
    expect(result.overflow).toEqual([])
  })

  test('same lane does not overlap: the next item waits for the full traversal', () => {
    const result = assignLanes([item('a', 0), item('b', 20_000)], {lanes: 1, widthPx: 640, speedPxPerMs: 0.12})
    expect(result.placed.map(entry => entry.lane)).toEqual([0, 0])
    expect(result.placed[1].playback_ms).toBeGreaterThanOrEqual(result.placed[0].playback_ms + result.placed[0].durationMs)
  })

  test('simultaneous items run on different lanes', () => {
    const result = assignLanes([item('a', 0), item('b', 0)], {lanes: 2})
    expect(result.placed.map(entry => entry.lane).sort()).toEqual([0, 1])
    expect(result.overflow).toEqual([])
  })

  test('items beyond the last lane are returned as overflow, not dropped', () => {
    const items = [item('a', 0), item('b', 0), item('c', 0)]
    const result = assignLanes(items, {lanes: 1})
    expect(result.placed).toHaveLength(1)
    expect(result.overflow).toHaveLength(2)
    expect(result.placed.length + result.overflow.length).toBe(items.length)
  })

  test('longer text occupies its lane longer', () => {
    const short = assignLanes([item('a', 0, '短')], {lanes: 1})
    const long = assignLanes([item('b', 0, '这是一条明显更长的合成弹幕文本')], {lanes: 1})
    expect(long.placed[0].durationMs).toBeGreaterThan(short.placed[0].durationMs)
  })
})

describe('densityCap', () => {
  const series = Array.from({length: 10}, (_, index) => item(`d${index}`, index * 1000))

  test('below the limit returns an ordered copy', () => {
    const result = densityCap(series.slice(0, 3), 5)
    expect(result.map(entry => entry.danmu_id)).toEqual(['d0', 'd1', 'd2'])
    expect(result).not.toBe(series)
  })

  test('over the limit thins uniformly, keeps first/last and preserves order', () => {
    const result = densityCap(series, 4)
    expect(result).toHaveLength(4)
    expect(result[0].danmu_id).toBe('d0')
    expect(result.at(-1).danmu_id).toBe('d9')
    expect(result.map(entry => entry.playback_ms)).toEqual([...result.map(entry => entry.playback_ms)].sort((a, b) => a - b))
  })

  test('limit one keeps the first item and zero keeps none', () => {
    expect(densityCap(series, 1).map(entry => entry.danmu_id)).toEqual(['d0'])
    expect(densityCap(series, 0)).toEqual([])
  })

  test('author/highlight items are kept first when the field exists', () => {
    const items = [item('a', 0), item('b', 1000), item('c', 2000), {...item('star', 3000), highlight: true}, item('e', 4000)]
    const result = densityCap(items, 2)
    expect(result.some(entry => entry.danmu_id === 'star')).toBe(true)
    expect(result).toHaveLength(2)
  })
})

// PF-S3-02: what the player fetches for a play-head position, and how a page changes the window.
describe('danmu window paging', () => {
  const page = (rows, hasMore) => ({items: rows, has_more: hasMore, next_after_ms: rows.at(-1)?.playback_ms ?? 0, next_after_id: rows.at(-1)?.danmu_id ?? 0, revision: 9})
  const rows = Array.from({length: 4}, (_, index) => ({danmu_id: index + 1, playback_ms: index * 10000, text: `合成 ${index}`}))

  test('nothing loaded: start from the trail before the play head', () => {
    expect(nextWindowRequest(emptyDanmakuWindow(), 0)).toEqual({afterMs: 0, afterId: 0, reset: true})
    expect(nextWindowRequest(emptyDanmakuWindow(), 30000)).toEqual({afterMs: 30000 - DANMAKU_TRAIL_MS, afterId: 0, reset: true})
  })

  test('near the end of a page with more: continue from the (ms, id) cursor and append', () => {
    const state = applyWindowPage(emptyDanmakuWindow(), page(rows.slice(0, 2), true), {afterMs: 0, afterId: 0, reset: true})
    expect(nextWindowRequest(state, 0, {lookahead: 5000})).toBeNull()
    const request = nextWindowRequest(state, 6000, {lookahead: 5000})
    expect(request).toEqual({afterMs: 10000, afterId: 2, reset: false})
    const next = applyWindowPage(state, page(rows.slice(1), false), request)
    expect(next.items.map(item => item.danmu_id)).toEqual([1, 2, 3, 4])
    expect(next.hasMore).toBe(false)
    expect(nextWindowRequest(next, 30000)).toBeNull()
    expect(state.items).toHaveLength(2)
  })

  test('a seek outside the loaded window resets it', () => {
    const state = applyWindowPage(emptyDanmakuWindow(), page(rows.slice(0, 2), true), {afterMs: 0, afterId: 0, reset: true})
    expect(nextWindowRequest(state, 120000)).toEqual({afterMs: 120000 - DANMAKU_TRAIL_MS, afterId: 0, reset: true})
    const later = applyWindowPage(state, page(rows.slice(3), false), {afterMs: 23500, afterId: 0, reset: true})
    expect(later.startMs).toBe(23500)
    expect(later.items.map(item => item.danmu_id)).toEqual([4])
    expect(nextWindowRequest(later, 5000)).toEqual({afterMs: 0, afterId: 0, reset: true})
  })
})
