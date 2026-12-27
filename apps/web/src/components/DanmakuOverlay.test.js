import {afterEach, expect, test, vi} from 'vitest'
import {createApp,nextTick} from 'vue'
import DanmakuOverlay from './DanmakuOverlay.vue'

const rows = Array.from({length: 8}, (_, index) => ({
  danmu_id: `d${index}`,
  playback_ms: index * 500,
  text: `合成弹幕 ${index}`,
}))

let app
function mount(props = {}) {
  document.body.innerHTML = '<div id="root"></div>'
  app = createApp(DanmakuOverlay, {items: rows, currentMs: 3000, density: 'medium', ...props})
  app.mount('#root')
}
afterEach(() => {
  app?.unmount()
  app = null
  vi.unstubAllGlobals()
})

test('renders only the visible window and reports layout stats', async () => {
  const stats = []
  mount({onStats: value => stats.push(value)})
  await nextTick()
  const items = document.querySelectorAll('.danmaku-item')
  expect(items.length).toBeGreaterThan(0)
  expect(items.length).toBeLessThanOrEqual(rows.length)
  expect(stats.at(-1).lanes).toBe(6)
  expect(stats.at(-1).placed + stats.at(-1).overflow).toBe(stats.at(-1).capped)
  expect(stats.at(-1).visible).toBeGreaterThanOrEqual(items.length)
})

test('low density caps the number of rendered bullets', async () => {
  const many = Array.from({length: 20}, (_, index) => ({danmu_id: `m${index}`, playback_ms: index, text: `密集 ${index}`}))
  mount({items: many, currentMs: 20, density: 'low'})
  await nextTick()
  expect(document.querySelectorAll('.danmaku-item').length).toBeLessThanOrEqual(5)
})

test('prefers-reduced-motion renders a static list instead of scrolling bullets', async () => {
  vi.stubGlobal('matchMedia', query => ({
    matches: String(query).includes('prefers-reduced-motion'),
    addEventListener() {},
    removeEventListener() {},
  }))
  mount()
  await nextTick()
  expect(document.querySelectorAll('.danmaku-item')).toHaveLength(0)
  expect(document.querySelectorAll('.danmaku-static li').length).toBeGreaterThan(0)
})
