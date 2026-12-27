import {afterEach,beforeEach,expect,test,vi} from 'vitest';
import {createApp,nextTick} from 'vue';
import App from './App.vue';

const media = [
  {media_id: '11111111-1111-4111-8111-111111111111', filename: 'alpha-interview.wav', kind: 'WAV', size_bytes: 32044, duration_ms: 125000},
  {media_id: '22222222-2222-4222-8222-222222222222', filename: 'beta-system-design.mp4', kind: 'MP4', size_bytes: 64088, duration_ms: 305000},
  {media_id: '33333333-3333-4333-8333-333333333333', filename: 'gamma-behavior.wav', kind: 'WAV', size_bytes: 16022, duration_ms: 65000},
];
let app;
const response = body => ({ok: true, status: 200, json: async () => structuredClone(body), text: async () => JSON.stringify(body)});
async function settle() { for (let i = 0; i < 16; i++) { await Promise.resolve(); await nextTick(); } await new Promise(r => setTimeout(r, 0)); }
async function waitFor(selector) { for (let i = 0; i < 60; i++) { await settle(); if (document.querySelector(selector)) return document.querySelector(selector); } throw new Error(`missing ${selector}: ${document.body.textContent.slice(0, 400)}`); }
function mount() { document.body.innerHTML = '<div id="app-root"></div>'; app = createApp(App); app.mount('#app-root'); }
function cards() { return [...document.querySelectorAll('.media-list .video-card')]; }

beforeEach(() => {
  window.history.replaceState({}, '', '/workbench');
  sessionStorage.clear();
  localStorage.clear();
  sessionStorage.setItem('pf_token', 'synthetic-test-session');
  Object.defineProperty(navigator, 'serviceWorker', {configurable: true, value: {
    controller: {postMessage: vi.fn()}, register: vi.fn(async () => ({})), ready: Promise.resolve({}),
    addEventListener: vi.fn(), removeEventListener: vi.fn(),
  }});
  vi.stubGlobal('fetch', vi.fn(async url => {
    const path = String(url);
    if (path.endsWith('/api/v1/media')) return response(media);
    throw new Error(`unexpected request ${path}`);
  }));
  vi.spyOn(HTMLMediaElement.prototype, 'pause').mockImplementation(() => {});
});
afterEach(() => { app?.unmount(); app = null; window.history.replaceState({}, '', '/'); vi.restoreAllMocks(); vi.unstubAllGlobals(); });

test('library renders a card grid and the search box narrows it by filename', async () => {
  mount();
  await waitFor('.video-card');
  expect(cards()).toHaveLength(3);
  expect(document.querySelector('.card-grid')).not.toBeNull();

  const search = document.querySelector('input[aria-label="搜索媒体文件名"]');
  search.value = 'beta';
  search.dispatchEvent(new Event('input', {bubbles: true}));
  await settle();
  expect(cards()).toHaveLength(1);
  expect(cards()[0].textContent).toContain('beta-system-design.mp4');

  search.value = 'no-such-file';
  search.dispatchEvent(new Event('input', {bubbles: true}));
  await settle();
  expect(cards()).toHaveLength(0);
  expect(document.querySelector('.empty').textContent).toContain('没有匹配的媒体');
});

test('progress tabs filter by the locally recorded review state, not by a fabricated server field', async () => {
  localStorage.setItem('pf_reviewed_media', JSON.stringify([media[1].media_id]));
  mount();
  await waitFor('.video-card');
  const tabs = [...document.querySelectorAll('.section-tab')];
  expect(tabs.map(tab => tab.textContent)).toEqual(['全部3', '未看转写2', '已看转写1']);

  tabs[2].click();
  await settle();
  expect(cards()).toHaveLength(1);
  expect(cards()[0].textContent).toContain('beta-system-design.mp4');

  tabs[1].click();
  await settle();
  expect(cards()).toHaveLength(2);
  expect(document.body.textContent).toContain('本机浏览记录');
});
