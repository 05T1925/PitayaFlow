import {createApp, nextTick} from 'vue';
import {afterEach, beforeEach, describe, expect, it, vi} from 'vitest';
import App from '../../App.vue';
import CommunityHub from '../community/CommunityHub.vue';
import DualPaneWorkbench from '../workbench/DualPaneWorkbench.vue';
import TraceStudioView from '../trace/TraceStudioView.vue';
import AssistantStudioView from '../assistant/AssistantStudioView.vue';

let app = null;

async function settle() {
  for (let i = 0; i < 6; i++) {
    await Promise.resolve();
    await nextTick();
  }
}

beforeEach(() => {
  document.body.innerHTML = '<div id="s12-root"></div>';
  window.history.replaceState({}, '', '/?demo=1');
  sessionStorage.clear();
  localStorage.clear();
});

afterEach(() => {
  if (app) {
    app.unmount();
    app = null;
  }
  vi.unstubAllGlobals();
  document.body.innerHTML = '';
});

describe('S12 Cinema UI synthesis, visual Trace DAG & dedicated Assistant workspace', () => {
  it('renders panoramic banner, 3-zone channel bar, asymmetric hero mosaic and switches to following feed', async () => {
    app = createApp(CommunityHub, { demoMode: true, token: '', resolvedTheme: 'light' });
    app.mount('#s12-root');
    await settle();

    const root = document.getElementById('s12-root');
    await vi.waitFor(() => {
      expect(root.querySelector('[data-pano-banner]')).not.toBeNull();
      expect(root.querySelector('[data-community-hero]')).not.toBeNull();
      expect(root.querySelectorAll('[data-community-video]').length).toBeGreaterThanOrEqual(23);
    });

    // Switch to following feed scope
    root.querySelector('[data-feed-scope="following"]').click();
    await settle();
    const followedCards = root.querySelectorAll('[data-community-video]');
    expect(followedCards.length).toBeGreaterThan(0);
    expect(followedCards.length).toBeLessThan(16);
  });

  it('renders Cinema UI watch cinema layout with UP card, docked assistant card and fetches real related videos', async () => {
    const fetchMock = vi.fn(async url => {
      const path = String(url);
      if (path.includes('/community/videos/v-real-1/related')) {
        return {
          ok: true,
          status: 200,
          headers: new Headers(),
          json: async () => ({
            items: [
              { video_id: 'v-rel-2', title: '关联实战课程：Redis 集群故障演练', author_name: '林工', duration_ms: 600_000, play_count: 5200, danmu_count: 88, source_version: 1 },
            ],
          }),
        };
      }
      if (path.includes('/segments')) {
        return { ok: true, status: 200, headers: new Headers(), json: async () => [] };
      }
      if (path.includes('/danmu')) {
        return { ok: true, status: 200, headers: new Headers(), json: async () => ({ items: [] }) };
      }
      return { ok: true, status: 200, headers: new Headers(), json: async () => ({ items: [] }) };
    });
    vi.stubGlobal('fetch', fetchMock);

    const assistantPrompts = [];
    app = createApp(DualPaneWorkbench, {
      demoMode: false,
      token: 'tok-s12',
      selectedVideo: {
        video_id: 'v-real-1',
        title: '分布式一致性实战',
        author_name: '林工架构手记',
        owner_id: 201,
        source_version: 1,
        duration_ms: 900_000,
      },
      onOpenAssistant: prompt => assistantPrompts.push(prompt),
    });
    app.mount('#s12-root');
    await settle();

    const root = document.getElementById('s12-root');
    expect(root.querySelector('[data-watch-up-card]')).not.toBeNull();
    expect(root.querySelector('[data-docked-assistant]')).not.toBeNull();
    expect(root.querySelector('[data-danmu-drawer]')).not.toBeNull();
    // jsdom never decodes video. Exercise the media-ready path instead of racing the one-second fallback.
    const player = root.querySelector('video.pf-stage-video');
    expect(player).not.toBeNull();
    expect(fetchMock.mock.calls.some(([url]) => String(url).includes('/related?'))).toBe(false);
    player.dispatchEvent(new Event('loadeddata'));
    await vi.waitFor(() => {
      expect(root.querySelector('[data-related-courses]')?.textContent).toContain('关联实战课程：Redis 集群故障演练');
    });

    // Clicking docked assistant quick prompt triggers event upward
    root.querySelector('.pf-ui-docked-prompt').click();
    expect(assistantPrompts.length).toBe(1);
    expect(assistantPrompts[0]).toContain('弹幕');
  });

  it('renders Trace Studio interactive SVG DAG, Dual Donuts, Token Stack, Call Ledger and switches layout mode', async () => {
    app = createApp(TraceStudioView, { demoMode: true, token: '' });
    app.mount('#s12-root');
    await settle();

    const root = document.getElementById('s12-root');
    await vi.waitFor(() => {
      expect(root.querySelector('[data-trace-dag-graph]')).not.toBeNull();
      expect(root.querySelector('[data-context-donut]')).not.toBeNull();
      expect(root.querySelector('[data-latency-donut]')).not.toBeNull();
      expect(root.querySelector('[data-token-stack]')).not.toBeNull();
      expect(root.querySelector('[data-trace-call-ledger]')).not.toBeNull();
    });

    // Switch DAG layout from sequence to hierarchy
    root.querySelector('[data-dag-layout="hierarchy"]').click();
    await settle();
    expect(root.querySelector('[data-dag-layout="hierarchy"]').classList.contains('is-active')).toBe(true);

    // Switch to companion trace run and verify intent node renders
    root.querySelector('[data-trace-run="demo-trace-companion-03"]').click();
    await settle();
    expect(root.querySelector('[data-trace-dag-graph]').textContent).toContain('evidence_compose');
  });

  it('supports AssistantStudioView multi-session switching, danmu query, follow-up reuse and trace deep-link', async () => {
    const traceOpened = [];
    app = createApp(AssistantStudioView, {
      demoMode: true,
      token: '',
      onOpenTrace: id => traceOpened.push(id),
    });
    app.mount('#s12-root');
    await settle();

    const root = document.getElementById('s12-root');
    await vi.waitFor(() => {
      expect(root.querySelector('[data-assistant-studio]')).not.toBeNull();
      expect(root.querySelectorAll('[data-assistant-session]').length).toBe(3);
    });

    // Deep-link from assistant turn directly opens Trace Studio attempt
    root.querySelector('[data-open-trace-attempt]').click();
    expect(traceOpened).toEqual(['demo-trace-companion-03']);

    // Start new session & submit danmu query
    root.querySelector('[data-new-session]').click();
    await settle();
    await vi.waitFor(() => expect(root.querySelector('[data-assistant-welcome]')).not.toBeNull());
    expect(root.querySelector('[data-assistant-welcome]')).not.toBeNull();

    root.querySelector('[data-starter-chip="0"]').click();
    await vi.waitFor(() => {
      expect(root.querySelector('[data-assistant-thread]')?.textContent).toContain('弹幕');
    });
  });

  it('wires topbar quick popovers (favorites/history) and dedicated /assistant & /traces routes in App.vue', async () => {
    app = createApp(App);
    app.mount('#s12-root');
    await settle();

    const root = document.getElementById('s12-root');
    // Favorites popover
    root.querySelector('[data-quick-favorites]').click();
    await settle();
    expect(root.querySelector('[data-quick-favorites-popover]')).not.toBeNull();

    // History popover + clear
    root.querySelector('[data-quick-history]').click();
    await vi.waitFor(() => {
      expect(root.querySelector('[data-quick-history-popover]')).not.toBeNull();
      expect(root.querySelector('[data-clear-history-btn]')).not.toBeNull();
    });
    root.querySelector('[data-clear-history-btn]').click();
    await settle();
    expect(root.querySelector('[data-quick-history-popover]').textContent).toContain('暂无观看记录');

    // Navigate directly to dedicated /traces route
    root.querySelector('[data-quick-traces]').click();
    await vi.waitFor(() => expect(root.querySelector('[data-trace-studio]')).not.toBeNull());

    // Navigate directly to dedicated /assistant route (and hides redundant floating companion button)
    root.querySelector('[data-open-assistant-cta]').click();
    await vi.waitFor(() => expect(root.querySelector('[data-assistant-studio]')).not.toBeNull());
    expect(root.querySelector('[data-companion-root]')).toBeNull();
  });
});
