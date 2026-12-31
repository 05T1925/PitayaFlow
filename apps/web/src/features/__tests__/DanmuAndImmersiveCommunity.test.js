import {afterEach, beforeEach, describe, expect, test, vi} from 'vitest';
import {createApp, nextTick} from 'vue';
import '../demo/demoData.js';
import CommunityHub from '../community/CommunityHub.vue';
import DualPaneWorkbench from '../workbench/DualPaneWorkbench.vue';
import {createDanmuStreamController, parseSseChunk} from '../community/useDanmuStream.js';
import {DEMO_LONG_VIDEOS, DEMO_VIDEOS} from '../demo/demoData.js';
const replacedLegacyIds = new Set(DEMO_LONG_VIDEOS.map(v => v.legacy_demo_id).filter(Boolean));
const UNIFIED_DEMO_WORKS = [
  ...DEMO_LONG_VIDEOS,
  ...DEMO_VIDEOS.filter(v => !replacedLegacyIds.has(v.video_id) && v.video_id !== 'demo-video-blender-sintel'),
];
const latestDemoVideo = [...UNIFIED_DEMO_WORKS].sort((a, b) => {
  const longDiff = Number(Boolean(b.long_demo)) - Number(Boolean(a.long_demo));
  if (longDiff !== 0) return longDiff;
  const dateDiff = Date.parse(b.published_at || b.created_at || '') - Date.parse(a.published_at || a.created_at || '');
  return Number.isFinite(dateDiff) && dateDiff !== 0 ? dateDiff : String(b.video_id).localeCompare(String(a.video_id));
})[0];

let app;

async function settle() {
  for (let i = 0; i < 14; i += 1) {
    await Promise.resolve();
    await nextTick();
  }
  await new Promise(resolve => setTimeout(resolve, 0));
}

function mount(Component, props = {}) {
  document.body.innerHTML = '<div id="comm-danmu-root"></div>';
  app = createApp(Component, props);
  app.mount('#comm-danmu-root');
}

function createReadableSseStream(chunks) {
  const encoder = new TextEncoder();
  let index = 0;
  return new ReadableStream({
    pull(controller) {
      if (index < chunks.length) {
        controller.enqueue(encoder.encode(chunks[index]));
        index += 1;
      } else {
        controller.close();
      }
    },
  });
}

beforeEach(() => {
  sessionStorage.clear();
  HTMLElement.prototype.scrollTo = vi.fn();
  vi.spyOn(HTMLMediaElement.prototype, 'pause').mockImplementation(() => {});
  vi.spyOn(HTMLMediaElement.prototype, 'play').mockResolvedValue();
});

afterEach(() => {
  app?.unmount();
  app = null;
  delete HTMLElement.prototype.scrollTo;
  vi.restoreAllMocks();
  vi.unstubAllGlobals();
});

describe('Grid + Immersive Feed CommunityHub', () => {
  test('renders unified full-length + short works across 9 channels, hero spotlight, and switches to immersive feed with ArrowDown/ArrowUp', async () => {
    const fetchMock = vi.fn();
    vi.stubGlobal('fetch', fetchMock);
    const opened = vi.fn();

    mount(CommunityHub, { token: '', demoMode: true, onOpenWorkbench: opened });
    await settle();

    // Four works rotate in the main slot. All others are distinct cards.
    const cards = [...document.querySelectorAll('[data-community-video]')];
    expect(cards).toHaveLength(UNIFIED_DEMO_WORKS.length - 4);
    expect(document.querySelector('[data-community-hero]')).not.toBeNull();
    expect(document.querySelectorAll('[data-channel-slug]')).toHaveLength(9);

    // Hero primary CTA opens workbench with the unified full-length video.
    document.querySelector('[data-hero-study-btn]').click();
    expect(opened).toHaveBeenCalledWith(expect.objectContaining({
      video_id: latestDemoVideo.video_id,
    }));

    // Switch to immersive feed view
    document.querySelector('[data-view-mode="immersive"]').click();
    await settle();
    expect(document.querySelector('[data-immersive-feed]')).not.toBeNull();
    expect(document.querySelector('[data-community-grid]')).toBeNull();
    expect(document.querySelector('[data-immersive-counter]').textContent).toContain(`1 / ${UNIFIED_DEMO_WORKS.length}`);
    const firstTitle = document.querySelector('[data-immersive-title]').textContent;

    // ArrowDown steps to 2nd course
    window.dispatchEvent(new KeyboardEvent('keydown', { key: 'ArrowDown', bubbles: true, cancelable: true }));
    await settle();
    expect(document.querySelector('[data-immersive-counter]').textContent).toContain(`2 / ${UNIFIED_DEMO_WORKS.length}`);
    const secondTitle = document.querySelector('[data-immersive-title]').textContent;
    expect(secondTitle).not.toBe(firstTitle);

    // ArrowDown while typing in comment input must NOT switch course
    const commentInput = document.querySelector('[data-comment-input]');
    commentInput.dispatchEvent(new KeyboardEvent('keydown', { key: 'ArrowDown', bubbles: true, cancelable: true }));
    await settle();
    expect(document.querySelector('[data-immersive-counter]').textContent).toContain(`2 / ${UNIFIED_DEMO_WORKS.length}`);

    // ArrowUp returns to 1st course
    window.dispatchEvent(new KeyboardEvent('keydown', { key: 'ArrowUp', bubbles: true, cancelable: true }));
    await settle();
    expect(document.querySelector('[data-immersive-counter]').textContent).toContain(`1 / ${UNIFIED_DEMO_WORKS.length}`);
    expect(document.querySelector('[data-immersive-title]').textContent).toBe(firstTitle);

    // Demo mode never issues real network requests
    expect(fetchMock).not.toHaveBeenCalled();
  });
});

describe('useDanmuStream SSE consumer & lifecycle cleanup', () => {
  test('parses connected and danmu_batch SSE frames, deduplicates, and aborts cleanly on disconnect/switch', async () => {
    const parsed = parseSseChunk(
      'event: connected\ndata: {"video_id":"v-9","subscribers":7}\n\nevent: danmu_batch\ndata: {"video_id":"v-9","count":1,"items":[{"danmu_id":"d-1","playback_ms":12000,"text":"请问这里为什么用 Pre-Vote？"}]}\n\n',
    );
    expect(parsed.events).toHaveLength(2);
    expect(parsed.events[1].event).toBe('danmu_batch');

    const signals = [];
    const fetchMock = vi.fn(async (url, options = {}) => {
      signals.push({ url, signal: options.signal });
      if (String(url).includes('/v-live/danmu/stream')) {
        const stream = new ReadableStream({
          start(ctrl) {
            const enc = new TextEncoder();
            ctrl.enqueue(enc.encode('event: connected\ndata: {"video_id":"v-live","subscribers":12}\n\n'));
            ctrl.enqueue(enc.encode('event: danmu_batch\ndata: {"video_id":"v-live","count":2,"items":[{"danmu_id":"d-100","playback_ms":5000,"text":"前排打卡学习"},{"danmu_id":"d-101","playback_ms":14000,"text":"ReadIndex 丢心跳会重试吗？"}]}\n\n'));
            // Duplicate d-100 should be ignored
            ctrl.enqueue(enc.encode('event: danmu_batch\ndata: {"video_id":"v-live","count":1,"items":[{"danmu_id":"d-100","playback_ms":5000,"text":"前排打卡学习"}]}\n\n'));
          },
        });
        return { ok: true, status: 200, headers: new Headers(), body: stream };
      }
      return {
        ok: true,
        status: 200,
        headers: new Headers(),
        body: createReadableSseStream(['event: connected\ndata: {"video_id":"v-next","subscribers":3}\n\n']),
      };
    });

    const controller = createDanmuStreamController({ fetchFn: fetchMock, sleep: async () => {} });
    controller.connect({ videoId: 'v-live', sourceVersion: 2, token: 'tok-live', demoMode: false, isReal: true });

    await vi.waitFor(() => expect(controller.items.value).toHaveLength(2));
    expect(controller.subscribers.value).toBe(12);
    expect(controller.status.value).toBe('connected');
    expect(controller.items.value.map(i => i.danmu_id)).toEqual(['d-100', 'd-101']);

    // Switching video aborts the previous AbortController signal immediately
    controller.connect({ videoId: 'v-next', sourceVersion: 1, token: 'tok-live', demoMode: false, isReal: true });
    expect(signals[0].signal.aborted).toBe(true);

    controller.disconnect();
    expect(signals[1].signal.aborted).toBe(true);
  });

  test('LiveDanmuStage floats newly sent danmu in Demo mode with zero fetch and seeks on sidebar click', async () => {
    const fetchMock = vi.fn();
    vi.stubGlobal('fetch', fetchMock);

    mount(DualPaneWorkbench, {
      demoMode: true,
      token: '',
      selectedVideo: { video_id: DEMO_VIDEOS[0].video_id },
    });
    await settle();

    // Disclaimer is visible on the stage
    expect(document.querySelector('[data-danmu-disclaimer]').textContent).toContain('弹幕为观众观点，不写入原片事实');

    // Select pink color & send a new danmu
    document.querySelector('[data-danmu-color="pink"]').click();
    const input = document.querySelector('[data-danmu-input]');
    input.value = '这里快照压缩边界讲得很清楚！';
    input.dispatchEvent(new Event('input', { bubbles: true }));
    await nextTick();
    document.querySelector('[data-danmu-send]').click();
    await settle();

    // New danmu floats immediately on the cinema stage
    const bullets = [...document.querySelectorAll('[data-danmu-bullet]')].map(el => el.textContent.trim());
    expect(bullets).toContain('这里快照压缩边界讲得很清楚！');

    // Switch to right-pane Danmu tab -> shows the newly sent item + seeded items, clicking seeks playback
    document.querySelector('[data-workbench-tab="danmu"]').click();
    await settle();
    expect(document.querySelector('[data-danmu-sidebar-list]').textContent).toContain('这里快照压缩边界讲得很清楚！');

    // Click a catalog-backed danmu row and verify the precise in-clip timestamp.
    const seededDanmu = DEMO_VIDEOS[0].danmaku[1];
    document.querySelector(`[data-danmu-row="${seededDanmu.danmu_id}"]`).click();
    await settle();
    const expectedStamp = `${String(Math.floor(seededDanmu.playback_ms / 60000)).padStart(2, '0')}:${String(Math.floor(seededDanmu.playback_ms / 1000) % 60).padStart(2, '0')}`;
    expect(document.querySelector('[data-workbench-time]').textContent).toBe(expectedStamp);

    // Zero real backend requests in Demo mode
    expect(fetchMock).not.toHaveBeenCalled();
  });

  test('LiveDanmuStage posts idempotent clientEventId to /api/v1/videos/{videoId}/danmu in signed-in real mode', async () => {
    const sentBodies = [];
    const fetchMock = vi.fn(async (url, options = {}) => {
      const path = String(url);
      if (path.includes('/segments?sourceVersion=2')) {
        return { ok: true, status: 200, headers: new Headers(), json: async () => [] };
      }
      if (path.includes('/community/videos/vid-real-dm/danmu/stream')) {
        return { ok: true, status: 200, headers: new Headers(), body: null };
      }
      if (path.endsWith('/api/v1/videos/vid-real-dm/danmu') && options.method === 'POST') {
        const body = JSON.parse(options.body);
        sentBodies.push(body);
        return {
          ok: true,
          status: 201,
          headers: new Headers(),
          json: async () => ({
            danmu_id: 7001,
            video_id: 'vid-real-dm',
            source_version: body.sourceVersion,
            playback_ms: body.playbackMs,
            text: body.text,
          }),
        };
      }
      return { ok: true, status: 200, headers: new Headers(), json: async () => ({}) };
    });
    vi.stubGlobal('fetch', fetchMock);

    mount(DualPaneWorkbench, {
      demoMode: false,
      strictReal: true,
      token: 'tok-real-user',
      selectedVideo: {
        video_id: 'vid-real-dm',
        title: '真实课程弹幕测试',
        source_version: 2,
        duration_ms: 180_000,
      },
    });
    await settle();

    const input = document.querySelector('[data-danmu-input]');
    expect(document.querySelector('[data-danmu-stage]')).toBeNull();
    expect(document.querySelector('[data-danmu-disclaimer]').textContent).toContain('弹幕为观众观点');
    input.value = '测试真实幂等弹幕上屏';
    input.dispatchEvent(new Event('input', { bubbles: true }));
    await nextTick();
    document.querySelector('[data-danmu-send]').click();
    await settle();

    expect(sentBodies).toHaveLength(1);
    expect(sentBodies[0]).toMatchObject({
      sourceVersion: 2,
      text: '测试真实幂等弹幕上屏',
    });
    expect(sentBodies[0].clientEventId).toMatch(/^[0-9a-f-]{36}$/i);
    const bullet = document.querySelector('[data-danmu-bullet="7001"]');
    expect(bullet.closest('[data-danmu-stage]').classList.contains('is-paused')).toBe(true);
    expect(bullet.classList.contains('is-paused-preview')).toBe(true);
    bullet.dispatchEvent(new Event('animationend'));
    await nextTick();
    expect(document.querySelector('[data-danmu-stage]')).toBeNull();
    expect(document.querySelector('[data-danmu-disclaimer]')).not.toBeNull();
  });
});
