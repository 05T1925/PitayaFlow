import {afterEach, beforeEach, expect, test, vi} from 'vitest';
import {createApp, h, nextTick, ref} from 'vue';
import {reset as resetPrefs} from './prefs.js';
import {useUnifiedPlayer} from './useUnifiedPlayer.js';

let app;
async function settle() { for (let i = 0; i < 6; i += 1) { await Promise.resolve(); await nextTick(); } }
function mountPlayer(options = {}) {
  document.body.innerHTML = '<div id="unified-player-test"></div>';
  const media = ref(null); let api;
  app = createApp({setup() { api = useUnifiedPlayer({media, keyboard: false, ...options}); return () => h('video', {ref: media});}});
  app.mount('#unified-player-test');
  return {media, get api() { return api; }};
}
beforeEach(() => { localStorage.clear(); resetPrefs(); vi.spyOn(HTMLMediaElement.prototype, 'play').mockResolvedValue(); vi.spyOn(HTMLMediaElement.prototype, 'pause').mockImplementation(() => {}); });
afterEach(() => { app?.unmount(); app = null; vi.restoreAllMocks(); localStorage.clear(); });

test('latest seek target wins before metadata', async () => {
  const mounted = mountPlayer({durationMs: 60_000}); await settle();
  const media = mounted.media.value; let ready = 0; let position = 0;
  Object.defineProperty(media, 'readyState', {configurable: true, get: () => ready});
  Object.defineProperty(media, 'currentTime', {configurable: true, get: () => position, set: value => { if (ready >= 1) position = value; }});
  mounted.api.seek(10_000); mounted.api.seek(25_000); ready = 1; mounted.api.onMetadata({target: media});
  expect(media.currentTime).toBe(25);
});

test('playback preferences persist and keyboard ignores editable fields', async () => {
  const mounted = mountPlayer(); await settle();
  mounted.api.setVolume(0.35); mounted.api.setPlaybackRate(1.5);
  expect(JSON.parse(localStorage.getItem('pf-prefs'))).toMatchObject({volume: 0.35, playbackRate: 1.5});
  const input = document.createElement('input'); document.body.append(input);
  const event = new KeyboardEvent('keydown', {key: ' ', bubbles: true}); Object.defineProperty(event, 'target', {value: input});
  expect(mounted.api.handleKeydown(event)).toBe(false); expect(mounted.api.playing.value).toBe(false);
  expect(mounted.api.handleKeydown(new KeyboardEvent('keydown', {key: ']', bubbles: true}))).toBe(true);
  expect(mounted.api.playbackRate.value).toBe(2);
});

test('media session handlers are removed on unmount', async () => {
  const handlers = new Map(); const session = {metadata: null, setActionHandler: vi.fn((name, handler) => handlers.set(name, handler))};
  class Metadata { constructor(data) { Object.assign(this, data); } }
  mountPlayer({session, Metadata, title: '课程', artist: '作者'}); await settle();
  expect(session.setActionHandler).toHaveBeenCalled(); app.unmount();
  expect([...handlers.values()].every(handler => handler === null)).toBe(true);
});
