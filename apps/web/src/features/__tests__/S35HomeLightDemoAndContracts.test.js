// @vitest-environment jsdom
import {afterEach, expect, test, vi} from 'vitest';
import {createApp, nextTick} from 'vue';
import demoFeedSummary from '../demo/demoFeedSummary.json';
import {buildLightDemoFeed} from '../demo/demoManifest.js';
import {getLoadedDemoModule} from '../demo/demoLoader.js';
import {createTaskOverviewController} from '../tasks/useTaskOverview.js';
import CommunityHub from '../community/CommunityHub.vue';

let app;

async function settle() {
  for (let index = 0; index < 12; index += 1) {
    await Promise.resolve();
    await nextTick();
  }
  await new Promise(resolve => setTimeout(resolve, 0));
}

function mount(component, props = {}) {
  document.body.innerHTML = '<div id="s35-root"></div>';
  app = createApp(component, props);
  app.mount('#s35-root');
  return document.querySelector('#s35-root');
}

afterEach(() => {
  app?.unmount();
  app = null;
  document.body.replaceChildren();
  vi.restoreAllMocks();
  vi.unstubAllGlobals();
  vi.unstubAllEnvs();
});

test('demo discovery renders its complete light first screen without loading the heavy module', async () => {
  const fetchMock = vi.fn();
  vi.stubGlobal('fetch', fetchMock);
  const root = mount(CommunityHub, {demoMode: true, token: ''});
  await settle();

  expect(root.querySelectorAll('[data-community-video]')).toHaveLength(34);
  expect(root.querySelectorAll('[data-hero-pick]')).toHaveLength(4);
  expect(root.querySelectorAll('[data-channel-slug]')).toHaveLength(9);
  expect(root.querySelectorAll('[data-community-hot-bar] button')).toHaveLength(6);
  expect(root.querySelectorAll('[data-community-trending] li')).toHaveLength(6);
  expect(root.querySelectorAll('.pf-history-item')).toHaveLength(3);
  expect(getLoadedDemoModule()).toBeNull();
  expect(fetchMock).not.toHaveBeenCalled();
});

test('VideoLearning prefixes narration trace links under a deployed base path', async () => {
  vi.stubEnv('BASE_URL', '/PitayaFlow/');
  vi.resetModules();
  const {default: VideoLearning} = await import('../../VideoLearning.vue');
  const job = {task_id: 's35-job', status: 'FAILED', trace_attempt_id: 's35-attempt', captions_published: false, window_stages: []};
  vi.stubGlobal('fetch', vi.fn(async url => {
    const path = String(url);
    if (path.endsWith('/api/v1/videos')) return {ok: true, status: 200, json: async () => [], text: async () => '[]'};
    if (path.endsWith('/api/v1/videos/mine')) return {ok: true, status: 200, json: async () => [{video_id: 's35-video', title: 'S35', duration_ms: 120000, source_version: 1, status: 'DRAFT', owner_id: 1}], text: async () => '[]'};
    if (path.includes('/api/v1/videos/s35-video/mine/segments')) return {ok: true, status: 200, json: async () => [], text: async () => '[]'};
    if (path.includes('/api/v1/videos/s35-video/mine/units')) return {ok: true, status: 200, json: async () => ({units: [], latest_job: job}), text: async () => JSON.stringify({units: [], latest_job: job})};
    throw new Error('unexpected ' + path);
  }));
  const root = mount(VideoLearning, {token: 's35-token', playerReady: true});
  await settle();
  root.querySelector('.video-learning .media-list button').click();
  await settle();
  expect(root.querySelector('.narration-window-trace').getAttribute('href')).toBe('/PitayaFlow/traces/s35-attempt');
});

test('light feed summary stays small and every declared cover srcset uses the real width', () => {
  const bytes = new TextEncoder().encode(JSON.stringify(demoFeedSummary)).byteLength;
  expect(bytes).toBeLessThanOrEqual(65536);
  expect(demoFeedSummary.items).toHaveLength(38);
  const forbidden = ['segments', 'comments', 'danmu', 'captions', 'cues'];
  expect(JSON.stringify(demoFeedSummary)).not.toMatch(new RegExp('"(?:' + forbidden.join('|') + ')"'));
  for (const item of demoFeedSummary.items) {
    expect(item.cover_url.startsWith('/') || item.cover_url.includes('/PitayaFlow/')).toBe(false);
    if (item.cover_url) {
      expect(item.cover_srcset).toBe(item.cover_url + ' ' + item.cover_width + 'w');
      expect(item.cover_width).toBe(item.long_demo ? 960 : (item.video_id === 'demo-video-meadow-breeze' ? 640 : 512));
      expect(item.cover_height).toBe(item.long_demo ? 540 : (item.video_id === 'demo-video-meadow-breeze' ? 360 : 288));
    } else {
      expect(item.cover_srcset).toBe('');
      expect(item.cover_width).toBeNull();
      expect(item.cover_height).toBeNull();
    }
  }
  const light = buildLightDemoFeed();
  expect(light.items).toHaveLength(38);
  expect(light.items.filter(item => item.cover_url).every(item => item.cover_url.startsWith('/demo-media'))).toBe(true);
  const long = light.items.find(item => item.long_demo && item.storyboard?.pages?.length);
  expect(long.storyboard.pages[0].src).toMatch(/^storyboard\/[^/]+\.jpg$/);
});

test('task overview demo refresh reads light manifest without loading heavy demoData module', async () => {
  const controller = createTaskOverviewController({isDemo: () => true});
  await controller.refresh();
  expect(controller.activeCount.value).toBe(4);
  expect(controller.tasks.value).toHaveLength(4);
  expect(getLoadedDemoModule()).toBeNull();
});
