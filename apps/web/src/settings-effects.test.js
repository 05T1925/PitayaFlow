import {afterEach,beforeEach,describe,expect,test,vi} from 'vitest';
import {createApp,nextTick} from 'vue';
import MediaPlayer from './MediaPlayer.vue';
import DanmakuOverlay from './components/DanmakuOverlay.vue';
import VideoLearning from './VideoLearning.vue';
import {DEFAULTS,PREF_KEY,SCHEMA_VERSION,applyReduceMotion,read} from './lib/prefs.js';

const rows = Array.from({length: 6}, (_, index) => ({
  danmu_id: `d${index}`,
  playback_ms: index * 400,
  text: `合成弹幕 ${index}`,
}));
const videoId = 'aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa';
const video = {video_id: videoId, title: '合成片段', duration_ms: 8000, source_version: 1, status: 'PUBLISHED', owner_id: 1};

let app;

function seedPrefs(values) {
  localStorage.setItem(PREF_KEY, JSON.stringify({schemaVersion: SCHEMA_VERSION, ...DEFAULTS, ...values}));
}

function mount(component, props) {
  document.body.innerHTML = '<div id="root"></div>';
  app = createApp(component, props);
  app.mount('#root');
}

async function settle() {
  for (let index = 0; index < 15; index += 1) {
    await Promise.resolve();
    await nextTick();
  }
  await new Promise(resolve => setTimeout(resolve, 0));
}

const response = (body, status = 200) => ({ok: status >= 200 && status < 300, status, json: async () => structuredClone(body), text: async () => JSON.stringify(body)});

beforeEach(() => {
  localStorage.clear();
  document.documentElement.removeAttribute('data-reduce-motion');
  vi.spyOn(HTMLMediaElement.prototype, 'play').mockResolvedValue();
  vi.spyOn(HTMLMediaElement.prototype, 'pause').mockImplementation(() => {});
  vi.spyOn(HTMLMediaElement.prototype, 'load').mockImplementation(() => {});
});
afterEach(() => {
  app?.unmount();
  app = null;
  vi.restoreAllMocks();
});

describe('MediaPlayer defaults', () => {
  test('applies default volume and mute on mount', async () => {
    seedPrefs({volume: 0.35, muted: true});
    mount(MediaPlayer, {src: '/api/v1/media/x/play', kind: 'WAV', label: '回听', defaultVolume: 0.35, defaultMuted: true});
    await nextTick();
    const media = document.querySelector('audio');
    expect(media.volume).toBeCloseTo(0.35);
    expect(media.muted).toBe(true);
  });

  test('manual volume changes do not write back to prefs', async () => {
    seedPrefs({volume: 0.35});
    mount(MediaPlayer, {src: '/api/v1/media/x/play', kind: 'WAV', label: '回听', defaultVolume: 0.35});
    await nextTick();
    const media = document.querySelector('audio');
    media.volume = 0.9;
    expect(read(localStorage).volume).toBeCloseTo(0.35);
  });
});

describe('DanmakuOverlay preferences', () => {
  test('density low starts with three lanes, medium with six', async () => {
    mount(DanmakuOverlay, {items: rows, currentMs: 1200, density: 'low'});
    await nextTick();
    expect(document.querySelectorAll('.danmaku-lane')).toHaveLength(3);
    app.unmount();
    mount(DanmakuOverlay, {items: rows, currentMs: 1200, density: 'medium'});
    await nextTick();
    expect(document.querySelectorAll('.danmaku-lane')).toHaveLength(6);
  });

  test('forceReducedMotion renders the static list instead of scrolling bullets', async () => {
    mount(DanmakuOverlay, {items: rows, currentMs: 1200, density: 'medium', forceReducedMotion: true});
    await nextTick();
    expect(document.querySelectorAll('.danmaku-item')).toHaveLength(0);
    expect(document.querySelectorAll('.danmaku-static li').length).toBeGreaterThan(0);
  });

  test('applyReduceMotion drives the root attribute used by CSS', () => {
    applyReduceMotion(document, true);
    expect(document.documentElement.getAttribute('data-reduce-motion')).toBe('true');
    applyReduceMotion(document, false);
    expect(document.documentElement.hasAttribute('data-reduce-motion')).toBe(false);
  });
});

describe('VideoLearning initial danmaku state', () => {
  function mockApi() {
    vi.stubGlobal('fetch', vi.fn(async url => {
      const path = String(url);
      if (path === '/api/v1/videos') return response([video]);
      if (path === '/api/v1/videos/mine') return response([]);
      if (path.includes('/segments?sourceVersion=1')) return response([]);
      if (path.includes('/danmu?sourceVersion=1')) return response(rows.map((row, index) => ({...row, video_id: videoId, source_version: 1, sent_at: '2026-11-10T00:00:00Z', index})));
      if (path.includes('/author-feedback')) return response(null);
      throw new Error(`unexpected ${path}`);
    }));
  }

  async function openVideo() {
    mount(VideoLearning, {token: 'synthetic-session', playerReady: true});
    await settle();
    document.querySelector('.video-learning .media-list button').click();
    await settle();
  }

  test('danmakuEnabled false starts with no overlay nodes', async () => {
    seedPrefs({danmakuEnabled: false});
    mockApi();
    await openVideo();
    expect(document.querySelector('.danmaku-overlay')).toBeNull();
  });

  test('density low starts with three lanes and the local toggle does not write prefs', async () => {
    seedPrefs({danmakuEnabled: true, danmakuDensity: 'low'});
    mockApi();
    await openVideo();
    expect(document.querySelectorAll('.danmaku-lane')).toHaveLength(3);

    const toggle = document.querySelector('.danmaku-controls input[type="checkbox"]');
    toggle.checked = false;
    toggle.dispatchEvent(new Event('change', {bubbles: true}));
    await settle();
    expect(read(localStorage).danmakuEnabled).toBe(true);
    expect(read(localStorage).danmakuDensity).toBe('low');
  });
});
