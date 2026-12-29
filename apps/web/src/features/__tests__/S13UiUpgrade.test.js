// @vitest-environment jsdom
import {createApp, nextTick} from 'vue';
import {afterEach, beforeEach, describe, expect, it, vi} from 'vitest';
import {parseRoute, routePath} from '../../router.js';
import GlobalSearchBox from '../../components/GlobalSearchBox.vue';
import CommunityHub from '../community/CommunityHub.vue';
import LiveDanmuStage from '../workbench/LiveDanmuStage.vue';
import TraceDagGraph from '../trace/TraceDagGraph.vue';
import ContextDonut from '../trace/ContextDonut.vue';
import AssistantStudioView from '../assistant/AssistantStudioView.vue';
import CreatorSpaceView from '../community/CreatorSpaceView.vue';
import {DEMO_VIDEOS, resetSharedDemoState} from '../demo/demoData.js';

let activeApp = null;
const demoVideoId = DEMO_VIDEOS[0].video_id;

async function settle() {
  for (let i = 0; i < 6; i += 1) {
    await Promise.resolve();
    await nextTick();
  }
}

function mountComp(component, props = {}) {
  document.body.innerHTML = '<div id="s13-root"></div>';
  activeApp = createApp(component, props);
  activeApp.mount('#s13-root');
  return document.getElementById('s13-root');
}

describe('S13 前端交互质感、Trace 联动与多栏目升级', () => {
  beforeEach(() => {
    resetSharedDemoState();
    localStorage.clear();
  });

  afterEach(() => {
    activeApp?.unmount();
    activeApp = null;
  });

  it('supports /watch/:videoId deep-link route parsing and serialization', () => {
    expect(parseRoute(`/watch/${demoVideoId}`)).toEqual({
      name: 'watch',
      params: { videoId: demoVideoId },
    });
    expect(routePath({ name: 'watch', params: { videoId: demoVideoId } }))
      .toBe(`/watch/${demoVideoId}`);
  });

  it('GlobalSearchBox displays hot search rankings on empty focus and supports keyboard navigation', async () => {
    const submitted = [];
    const root = mountComp(GlobalSearchBox, {
      modelValue: '',
      demoMode: true,
      onSubmit: q => submitted.push(q),
    });
    const input = root.querySelector('[data-global-search-input]');
    input.dispatchEvent(new Event('focus'));
    await vi.waitFor(() => {
      expect(root.querySelectorAll('[data-trending-query]').length).toBeGreaterThanOrEqual(4);
    });
    expect(root.querySelector('[data-search-trending]')).not.toBeNull();

    input.dispatchEvent(new KeyboardEvent('keydown', { key: 'ArrowDown', bubbles: true }));
    await settle();
    root.querySelector('form').dispatchEvent(new Event('submit', { bubbles: true, cancelable: true }));
    await settle();
    expect(submitted.length).toBe(1);
  });

  it('keeps sound-only works in discovery without allocating a video preview', async () => {
    const opened = [];
    const root = mountComp(CommunityHub, { demoMode: true, onOpenWorkbench: item => opened.push(item) });
    await settle();
    const card = root.querySelector('[data-community-video="demo-video-model-f"]');
    const cover = card.querySelector('[data-audio-cover]').parentElement;
    vi.useFakeTimers();
    try {
      cover.dispatchEvent(new MouseEvent('mouseenter'));
      await vi.advanceTimersByTimeAsync(320);
      await settle();
      expect(card.querySelector('video')).toBeNull();
      cover.click();
      expect(opened[0]).toMatchObject({media_kind: 'MP3', video_id: 'demo-video-model-f'});
    } finally {
      vi.useRealTimers();
    }
  });

  it('CommunityHub renders 27 public works with zero overlap between hero carousel and 6 side cards, and clicking card title opens playback', async () => {
    const opened = [];
    const root = mountComp(CommunityHub, {
      demoMode: true,
      onOpenWorkbench: v => opened.push(v),
    });
    await settle();
    const heroDots = [...root.querySelectorAll('[data-hero-pick]')].map(el => el.getAttribute('data-hero-pick'));
    const sideIds = [...root.querySelectorAll('.pf-ui-hero-cards [data-community-video]')].map(el => el.getAttribute('data-community-video'));
    expect(heroDots.length).toBe(4);
    expect(sideIds.length).toBe(6);
    for (const id of sideIds) {
      expect(heroDots).not.toContain(id);
    }
    expect(root.querySelectorAll('.pf-ui-discovery-grid [data-community-video]').length).toBeGreaterThanOrEqual(17);

    root.querySelector('.pf-ui-hero-cards .pf-comm-card__title').click();
    await settle();
    expect(opened.length).toBe(1);
  });

  it('LiveDanmuStage opens upward settings popover with font size, area, speed, and keyword filters', async () => {
    const root = mountComp(LiveDanmuStage, {
      videoId: demoVideoId,
      sourceVersion: 1,
      currentMs: 1000,
      demoMode: true,
      isReal: false,
      items: [
        { danmu_id: 'd1', playback_ms: 1000, text: '剧透预警：这里是彩蛋', mode: 'scroll' },
        { danmu_id: 'd2', playback_ms: 1000, text: 'ReadIndex 真清楚', mode: 'scroll' },
      ],
    });
    await settle();
    root.querySelector('[data-danmu-settings-btn]').click();
    await settle();
    const panel = root.querySelector('[data-danmu-settings-panel]');
    expect(panel).not.toBeNull();
    expect(panel.classList.contains('pf-danmu-popover--up')).toBe(true);
    expect(root.querySelector('[data-danmu-fontsize="lg"]')).not.toBeNull();
    expect(root.querySelector('[data-danmu-area="quarter"]')).not.toBeNull();

    const kwInput = root.querySelector('[data-danmu-block-keywords]');
    kwInput.value = '剧透';
    kwInput.dispatchEvent(new Event('input', { bubbles: true }));
    await settle();
    const bullets = [...root.querySelectorAll('[data-danmu-bullet]')].map(el => el.textContent.trim());
    expect(bullets).not.toContain('剧透预警：这里是彩蛋');
    expect(bullets).toContain('ReadIndex 真清楚');
  });

  it('TraceDagGraph renders skipped/cached statuses and ContextDonut weights arcs by bytes', async () => {
    const root1 = mountComp(TraceDagGraph, {
      nodes: [
        { node_id: 'span-1', parent_id: null, seq: 1, type: 'gate', name: 'faq_fast_match', status: 'skipped', duration_ms: 0 },
        { node_id: 'span-2', parent_id: 'span-1', seq: 2, type: 'tool', name: 'query_danmu_metrics', status: 'ok', cache_state: 'hit', duration_ms: 12 },
      ],
      edges: [{ from: 'span-1', to: 'span-2', relation: 'TOOL_DISPATCH' }],
      selectedNodeId: 'span-1',
      totalMs: 12,
    });
    await settle();
    expect(root1.querySelector('[data-dag-node="span-1"]').classList.contains('is-skipped')).toBe(true);
    expect(root1.querySelector('[data-dag-node="span-2"]').classList.contains('is-cached')).toBe(true);
    expect(root1.querySelector('[data-dag-fit]')).not.toBeNull();
    activeApp.unmount();

    const root2 = mountComp(ContextDonut, {
      totalTokens: 1000,
      totalBytes: 4000,
      segments: [
        { name: 'system_prompt', tokens: 200, bytes: 3000 },
        { name: 'user_message', tokens: 800, bytes: 1000 },
      ],
    });
    await settle();
    expect(root2.textContent).toContain('75.0%');
  });

  it('AssistantStudioView closes memory panel when selecting session and shows host-safe memory suggestions', async () => {
    const root = mountComp(AssistantStudioView, { demoMode: true });
    await settle();
    root.querySelector('[data-toggle-memory-panel]').click();
    await settle();
    expect(root.querySelector('.pf-assistant-memory-wrap')).not.toBeNull();

    root.querySelector('[data-assistant-session]').click();
    await settle();
    expect(root.querySelector('.pf-assistant-memory-wrap')).toBeNull();

    const textarea = root.querySelector('[data-assistant-composer-input]');
    textarea.value = '记住我目标岗位是后端架构师';
    textarea.dispatchEvent(new Event('input', { bubbles: true }));
    await settle();
    root.querySelector('[data-assistant-composer-send]').click();
    await settle();
    expect(root.querySelector('[data-memory-suggestions]')).not.toBeNull();
  });

  it('CreatorSpaceView hides follow button on self space and renders series, favorites, and editable bio', async () => {
    const root = mountComp(CreatorSpaceView, { userId: 201, demoMode: true });
    await settle();
    expect(root.querySelector('[data-space-follow]')).toBeNull();
    expect(root.querySelector('[data-space-edit-bio]')).not.toBeNull();
    expect(root.querySelector('[data-space-tab="series"]')).not.toBeNull();
    expect(root.querySelector('[data-space-tab="favorites"]')).not.toBeNull();

    root.querySelector('[data-space-tab="series"]').click();
    await settle();
    expect(root.querySelector('[data-space-series]')).not.toBeNull();
  });
});
