import {afterEach, beforeEach, describe, expect, test, vi} from 'vitest';
import {createApp, nextTick} from 'vue';
import TraceStudioView from '../trace/TraceStudioView.vue';
import CompanionAssistant from '../assistant/CompanionAssistant.vue';
import CommunityHub from '../community/CommunityHub.vue';
import {createWatchHistoryReporter} from '../community/watchHistoryThrottle.js';
import {DEMO_LONG_VIDEOS, DEMO_VIDEOS} from '../demo/demoData.js';

let app;
const replacedLegacyIds = new Set(DEMO_LONG_VIDEOS.map(v => v.legacy_demo_id).filter(Boolean));
const unifiedDemoFeed = [
  ...DEMO_LONG_VIDEOS,
  ...DEMO_VIDEOS.filter(v => !replacedLegacyIds.has(v.video_id) && v.video_id !== 'demo-video-blender-sintel'),
].sort((a, b) => {
  const longDiff = Number(Boolean(b.long_demo)) - Number(Boolean(a.long_demo));
  if (longDiff !== 0) return longDiff;
  const dateDiff = Date.parse(b.published_at || b.created_at || '') - Date.parse(a.published_at || a.created_at || '');
  return Number.isFinite(dateDiff) && dateDiff !== 0 ? dateDiff : String(b.video_id).localeCompare(String(a.video_id));
});
const demoPrimaryVideo = unifiedDemoFeed[1];
const demoSystemVideo = unifiedDemoFeed.find(video => video.channel_slug === 'system-design');

function jsonResponse(body, status = 200) {
  return {
    ok: status >= 200 && status < 300,
    status,
    json: async () => structuredClone(body),
    text: async () => JSON.stringify(body),
  };
}

async function settle() {
  for (let i = 0; i < 14; i += 1) {
    await Promise.resolve();
    await nextTick();
  }
  await new Promise(resolve => setTimeout(resolve, 0));
}

function mount(Component, props = {}) {
  document.body.innerHTML = '<div id="ta-root"></div>';
  app = createApp(Component, props);
  app.mount('#ta-root');
}

beforeEach(() => {
  sessionStorage.clear();
});

afterEach(() => {
  app?.unmount();
  app = null;
  vi.restoreAllMocks();
  vi.unstubAllGlobals();
});

describe('TraceStudioView', () => {
  test('renders runs, SVG context donut, TTFT vs generation split, view toggle, and 8-field span inspector', async () => {
    const runs = [
      {
        attempt_id: 'att-01',
        scenario: 'INTERVIEW_REVIEW',
        status: 'SUCCEEDED',
        ttft_ms: 400,
        total_ms: 2000,
        input_tokens: 3000,
        output_tokens: 600,
        cached_tokens: 2100,
        prefix_hit_ratio: 0.7,
        usage_status: 'REPORTED',
        error_count: 0,
      },
    ];
    const detail = {
      attempt_id: 'att-01',
      scenario: 'INTERVIEW_REVIEW',
      status: 'SUCCEEDED',
      spans_available: true,
      created_at: '2026-12-23T12:00:00Z',
      latency: { ttft_ms: 400, generation_ms: 1600, total_ms: 2000, ttft_ratio: 0.2 },
      tokens: { input_tokens: 3000, output_tokens: 600, total_tokens: 3600, cached_tokens: 2100, prefix_hit_ratio: 0.7, usage_status: 'REPORTED' },
      context_breakdown: {
        total_context_tokens: 3000,
        segments: [
          { name: 'system', tokens: 900, percent: 30 },
          { name: 'transcript', tokens: 1500, percent: 50 },
          { name: 'memory', tokens: 600, percent: 20 },
        ],
      },
      dag: {
        span_count: 2,
        model_count: 1,
        tool_count: 1,
        error_count: 0,
        nodes: [
          { node_id: 'span-1', parent_id: null, seq: 1, type: 'model', name: 'review.plan', at_ms: 0, duration_ms: 800, status: 'ok' },
          { node_id: 'span-2', parent_id: 'span-1', seq: 2, type: 'tool', name: 'pf.evidence.verify', at_ms: 800, duration_ms: 1200, status: 'ok' },
        ],
        edges: [{ from: 'span-1', to: 'span-2', relation: 'TOOL_DISPATCH' }],
      },
    };

    vi.stubGlobal('fetch', vi.fn(async url => {
      const path = String(url);
      if (path.endsWith('/api/v1/traces')) return jsonResponse({ count: 1, items: runs });
      if (path.endsWith('/api/v1/traces/health')) {
        return jsonResponse({
          budgets: [{ scope: 'INTERVIEW_REVIEW', budget_units: 100, reserved_units: 5, used_units: 20, unknown_charged_units: 0 }],
          call_ledger: { by_state: { COMMITTED: 2 }, by_usage_status: { REPORTED: 2 } },
          outbox: { pending_count: 0, retrying_count: 0, dead_lettered_count: 0, oldest_pending_age_ms: null },
        });
      }
      if (path.endsWith('/api/v1/traces/att-01')) return jsonResponse(detail);
      throw new Error(`unexpected ${path}`);
    }));

    mount(TraceStudioView, { token: 'tok-trace', demoMode: false });
    await settle();

    // SVG donut segments
    const donutSegs = document.querySelectorAll('[data-context-donut] [data-donut-segment]');
    expect(donutSegs).toHaveLength(3);
    expect(document.querySelector('[data-context-donut]').textContent).toContain('3000');

    // TTFT split & prefix cache hit
    const ttftEl = document.querySelector('[data-ttft-split]');
    expect(ttftEl.querySelector('.pf-ttft-bar__ttft').style.width).toBe('20%');
    expect(ttftEl.querySelector('.pf-ttft-bar__gen').style.width).toBe('80%');
    expect(document.querySelector('[data-prefix-hit]').textContent).toBe('70.0%');

    // Select second node & check 8-field inspector
    document.querySelector('[data-trace-node="span-2"]').click();
    await settle();
    const inspector = document.querySelector('[data-span-inspector]').textContent;
    expect(inspector).toContain('span-2');
    expect(inspector).toContain('span-1');
    expect(inspector).toContain('pf.evidence.verify');
    expect(inspector).toContain('1200 ms');

    // Switch to timeline view
    document.querySelector('[data-trace-view="timeline"]').click();
    await settle();
    expect(document.querySelector('[data-trace-timeline]')).not.toBeNull();
  });

  test('never shows a timing split or cache hit for a trace without observations', async () => {
    const tokens = { prefix_hit_ratio: 0.77, usage_status: 'UNREPORTED' };
    const run = { attempt_id: 'missing', scenario: 'VIDEO_QA', status: 'FAILED', ...tokens };
    vi.stubGlobal('fetch', vi.fn(async url => {
      const path = String(url);
      if (path.endsWith('/traces')) return jsonResponse({ items: [run] });
      if (path.endsWith('/traces/health')) return jsonResponse({ budgets: [], call_ledger: { by_state: {}, by_usage_status: {} }, outbox: {} });
      return jsonResponse({ ...run, tokens, latency: { total_ms: 1200, ttft_ms: null } });
    }));
    mount(TraceStudioView, { token: 'tok-trace' });
    await settle();
    expect(document.querySelector('[data-prefix-hit]').textContent).toBe('未上报');
    expect(document.querySelector('[data-ttft-split]')).toBeNull();
    expect(document.querySelector('.pf-token-ledger')).toBeNull();
    expect(document.querySelector('[data-trace-run]').textContent).not.toContain('命中');
  });

  test('renders model_slot, reasoning_effort, fitted_output_cap, cap_reduced badges and 2-column donut legend', async () => {
    const runs = [
      {
        attempt_id: 'att-v04',
        scenario: 'VIDEO_QA',
        status: 'SUCCEEDED',
        ttft_ms: 280,
        total_ms: 1400,
        input_tokens: 6000,
        output_tokens: 500,
        cached_tokens: 4200,
        prefix_hit_ratio: 0.7,
        usage_status: 'REPORTED',
        model_slot: 'video-qa',
        reasoning_effort: 'low',
        fitted_output_cap: 1536,
        cap_reduced: true,
        error_count: 0,
      },
    ];
    const detail = {
      attempt_id: 'att-v04',
      scenario: 'VIDEO_QA',
      status: 'SUCCEEDED',
      model_slot: 'video-qa',
      reasoning_effort: 'low',
      fitted_output_cap: 1536,
      cap_reduced: true,
      spans_available: true,
      created_at: '2026-12-24T12:00:00Z',
      latency: { ttft_ms: 280, generation_ms: 1120, total_ms: 1400, ttft_ratio: 0.2 },
      tokens: { input_tokens: 6000, output_tokens: 500, total_tokens: 6500, cached_tokens: 4200, prefix_hit_ratio: 0.7, usage_status: 'REPORTED' },
      context_breakdown: {
        total_context_tokens: 6000,
        segments: [
          { name: 'system', tokens: 1200, percent: 20 },
          { name: 'transcript', tokens: 3600, percent: 60 },
          { name: 'memory', tokens: 600, percent: 10 },
          { name: 'tool_results', tokens: 600, percent: 10 },
        ],
      },
      dag: { span_count: 1, model_count: 1, tool_count: 0, error_count: 0, nodes: [{ node_id: 'span-1', seq: 1, type: 'model', name: 'qa.answer', at_ms: 0, duration_ms: 1400, status: 'ok' }], edges: [] },
    };

    vi.stubGlobal('fetch', vi.fn(async url => {
      const path = String(url);
      if (path.endsWith('/api/v1/traces')) return jsonResponse({ count: 1, items: runs });
      if (path.endsWith('/api/v1/traces/health')) return jsonResponse({ budgets: [], call_ledger: { by_state: {}, by_usage_status: {} }, outbox: {} });
      if (path.endsWith('/api/v1/traces/att-v04')) return jsonResponse(detail);
      throw new Error(`unexpected ${path}`);
    }));

    mount(TraceStudioView, { token: 'tok-trace', demoMode: false });
    await settle();

    expect(document.querySelector('[data-model-slot]').textContent).toContain('主模型 · 证据问答');
    expect(document.querySelector('[data-reasoning-effort]').textContent).toContain('低');
    expect(document.querySelector('[data-fitted-output-cap]').textContent).toContain('1536');
    expect(document.querySelector('[data-cap-reduced]')).not.toBeNull();
    expect(document.querySelectorAll('[data-donut-legend] li')).toHaveLength(4);
    expect(document.querySelector('[role="alert"]')).toBeNull();
  });

  test('renders /traces/health summary and 6-stage waterfall with honest null labels, while demoMode fires zero network calls', async () => {
    vi.stubGlobal('fetch', vi.fn(async url => {
      const path = String(url);
      if (path.endsWith('/api/v1/traces/health')) {
        return jsonResponse({
          budgets: [{ scope: 'INTERVIEW_REVIEW', budget_units: 200, reserved_units: 15, used_units: 45, unknown_charged_units: 5 }],
          call_ledger: { by_state: { COMMITTED: 4, UNKNOWN: 1 }, by_usage_status: { REPORTED: 3, ESTIMATED: 1, UNKNOWN: 1 } },
          outbox: { pending_count: 2, retrying_count: 1, dead_lettered_count: 3, oldest_pending_age_ms: 9100 },
        });
      }
      if (path.endsWith('/api/v1/traces')) {
        return jsonResponse({ items: [{ attempt_id: 'att-stage', scenario: 'INTERVIEW_REVIEW', status: 'SUCCEEDED', total_ms: 1500, usage_status: 'REPORTED' }] });
      }
      if (path.endsWith('/api/v1/traces/att-stage')) {
        return jsonResponse({
          attempt_id: 'att-stage',
          scenario: 'INTERVIEW_REVIEW',
          status: 'SUCCEEDED',
          latency: { total_ms: 1500, ttft_ms: 200, generation_ms: 1300, ttft_ratio: 0.13 },
          tokens: { input_tokens: 100, output_tokens: 50, total_tokens: 150, cached_tokens: 0, usage_status: 'REPORTED' },
          stage_breakdown: { accept: 12, dispatch: 34, claim: null, model: 900, validate: 45, publish: null },
          dag: { span_count: 1, model_count: 1, tool_count: 0, error_count: 0, nodes: [{ node_id: 's1', seq: 1, type: 'model', name: 'model', at_ms: 0, duration_ms: 900, status: 'ok' }], edges: [] },
        });
      }
      throw new Error(`unexpected ${path}`);
    }));

    mount(TraceStudioView, { token: 'tok-stage', demoMode: false });
    await settle();

    const healthText = document.querySelector('[data-trace-health]').textContent;
    expect(healthText).toContain('15/200');
    expect(healthText).toContain('COMMITTED 4');
    expect(healthText).toContain('UNKNOWN 1');
    expect(healthText).toContain('死信 3');

    const stageRows = [...document.querySelectorAll('[data-stage-breakdown] .pf-stage-row')];
    expect(stageRows).toHaveLength(6);
    expect(stageRows[0].textContent).toContain('accept');
    expect(stageRows[0].textContent).toContain('12 ms');
    expect(stageRows[2].textContent).toContain('claim');
    expect(stageRows[2].textContent).toContain('未记录');
    expect(stageRows[5].textContent).toContain('publish');
    expect(stageRows[5].textContent).toContain('未记录');
    expect(document.querySelector('[role="alert"]')).toBeNull();

    // Unmount and verify demoMode stays strictly offline even with a token prop
    app.unmount();
    const offlineFetch = vi.fn();
    vi.stubGlobal('fetch', offlineFetch);
    mount(TraceStudioView, { token: 'accidental-token', demoMode: true });
    await settle();
    expect(offlineFetch).not.toHaveBeenCalled();
    expect(document.querySelector('[data-trace-health]').textContent).toContain('12/100');
  });

  test('refresh reloads runs and health together and keeps unavailable health honest', async () => {
    const calls = [];
    vi.stubGlobal('fetch', vi.fn(async url => {
      const path = String(url);
      calls.push(path);
      if (path.endsWith('/api/v1/traces')) return jsonResponse({items: []});
      if (path.endsWith('/api/v1/traces/health')) return jsonResponse({}, 503);
      throw new Error('unexpected ' + path);
    }));

    mount(TraceStudioView, {token: 'tok-health', demoMode: false});
    await settle();
    expect(document.querySelector('[data-trace-health]').textContent).toContain('健康摘要暂不可用');
    expect(document.querySelector('[data-trace-health]').textContent).not.toContain('0/0');
    const beforeRuns = calls.filter(path => path.endsWith('/traces')).length;
    const beforeHealth = calls.filter(path => path.endsWith('/traces/health')).length;
    document.querySelector('[data-trace-studio] button').click();
    await settle();
    expect(calls.filter(path => path.endsWith('/traces')).length).toBe(beforeRuns + 1);
    expect(calls.filter(path => path.endsWith('/traces/health')).length).toBe(beforeHealth + 1);
  });
});

describe('CompanionAssistant & Personal Memory Manager', () => {
  test('opens floating drawer with route+timestamp context and pauses/revokes host-guarded memories', async () => {
    let memories = [
      { id: 'm-1', category: 'GOAL', fact_key: 'role_goal', content: '冲刺分布式存储架构岗', version: 1, status: 'ACTIVE' },
    ];
    const fetchMock = vi.fn(async (url, options = {}) => {
      const path = String(url);
      const method = options.method || 'GET';
      if (path === '/api/v1/memory' && method === 'GET') {
        return jsonResponse({ count: memories.length, items: memories });
      }
      if (path === '/api/v1/memory/m-1/pause' && method === 'POST') {
        memories = [{ ...memories[0], status: 'PAUSED', version: 2 }];
        return jsonResponse(memories[0]);
      }
      if (path === '/api/v1/memory/m-1' && method === 'DELETE') {
        memories = [];
        return jsonResponse({ id: 'm-1', status: 'REVOKED', version: 3 });
      }
      throw new Error(`unexpected ${method} ${path}`);
    });
    vi.stubGlobal('fetch', fetchMock);

    mount(CompanionAssistant, {
      token: 'tok-mem',
      demoMode: false,
      routeName: 'workbench',
      playedMs: 125_000,
      activeTitle: '系统设计二面.wav',
    });
    await settle();

    // Closed by default
    expect(document.querySelector('[data-companion-drawer]')).toBeNull();

    // Click floating launcher
    document.querySelector('[data-companion-launcher]').click();
    await settle();
    expect(document.querySelector('[data-companion-context]').textContent).toContain('双栏联动工作台');
    expect(document.querySelector('[data-companion-context]').textContent).toContain('02:05');

    // Switch to memory tab
    document.querySelector('[data-assistant-tab="memory"]').click();
    await settle();

    expect(document.querySelector('[data-memory-guard-note]').textContent).toContain('宿主版本守卫');
    expect(document.querySelector('[data-memory-id="m-1"] [data-memory-item-status]').textContent).toContain('生效中');

    // Pause memory
    document.querySelector('[data-memory-toggle="m-1"]').click();
    await settle();
    expect(document.querySelector('[data-memory-id="m-1"] [data-memory-item-status]').textContent).toContain('已暂停');
    expect(document.querySelector('[data-memory-id="m-1"]').textContent).toContain('v2');

    // Revoke / logically forget memory
    document.querySelector('[data-memory-revoke="m-1"]').click();
    await settle();
    expect(document.querySelector('[data-memory-id="m-1"]')).toBeNull();
  });

  test('memory create form is collapsed by default and chat calls /api/v1/retrieval/hybrid when video context is present', async () => {
    const fetchMock = vi.fn(async (url, options = {}) => {
      const path = String(url);
      const method = options.method || 'GET';
      if (path === '/api/v1/retrieval/hybrid' && method === 'POST') {
        const body = JSON.parse(options.body);
        expect(body.video_id).toBe('vid-real-9');
        expect(body.include_personal_memory).toBe(true);
        return jsonResponse({
          video_id: 'vid-real-9',
          source_version: 2,
          degraded_mode: 'NONE',
          video_hits: [{ document_id: 'seg-9', start_ms: 42_000, text: 'ReadIndex 需要多数派心跳确认' }],
          guarded_memories: [{ id: 'm-9', content: '重点复习分布式一致性' }],
        });
      }
      if (path === '/api/v1/memory' && method === 'GET') {
        return jsonResponse({ count: 0, items: [] });
      }
      throw new Error(`unexpected ${method} ${path}`);
    });
    vi.stubGlobal('fetch', fetchMock);

    mount(CompanionAssistant, {
      token: 'tok-chat',
      demoMode: false,
      routeName: 'workbench',
      playedMs: 42_000,
      activeTitle: 'Raft 精讲',
      activeVideoId: 'vid-real-9',
      activeSourceVersion: 2,
    });
    await settle();

    document.querySelector('[data-companion-launcher]').click();
    await settle();

    const input = document.querySelector('[data-companion-input]');
    input.value = 'ReadIndex 怎么保证线性一致？';
    input.dispatchEvent(new Event('input', { bubbles: true }));
    await settle();
    document.querySelector('[data-companion-send]').click();
    await settle();

    expect(fetchMock).toHaveBeenCalledWith('/api/v1/retrieval/hybrid', expect.objectContaining({ method: 'POST' }));
    expect(document.querySelector('[data-companion-citations]').textContent).toContain('ReadIndex 需要多数派心跳确认');
    expect(document.querySelector('[data-companion-memories]').textContent).toContain('重点复习分布式一致性');

    // Memory tab: create form collapsed by default, opens on toggle click
    document.querySelector('[data-assistant-tab="memory"]').click();
    await settle();
    expect(document.querySelector('[data-memory-composer]')).toBeNull();
    document.querySelector('[data-toggle-memory-form]').click();
    await settle();
    expect(document.querySelector('[data-memory-composer]')).not.toBeNull();
  });

  test('C06: honestly labels LEXICAL_NGRAM_HYBRID, DENSE_VECTOR_HYBRID, and LEXICAL_ONLY retrieval modes', async () => {
    const modePayloads = [
      { retrieval_mode: 'LEXICAL_NGRAM_HYBRID', degraded_mode: 'LEXICAL_NGRAM_HYBRID' },
      { retrieval_mode: 'DENSE_VECTOR_HYBRID', degraded_mode: 'NONE' },
      { retrieval_mode: 'LEXICAL_ONLY', degraded_mode: 'LEXICAL_ONLY' },
    ];
    let callIdx = 0;
    const fetchMock = vi.fn(async (url, options = {}) => {
      if (String(url) === '/api/v1/retrieval/hybrid' && options.method === 'POST') {
        const next = modePayloads[callIdx++];
        return jsonResponse({
          video_id: 'vid-mode',
          source_version: 1,
          ...next,
          video_hits: [{ document_id: `seg-${callIdx}`, start_ms: 10_000, text: '原文片段' }],
          guarded_memories: [],
        });
      }
      throw new Error(`unexpected ${url}`);
    });
    vi.stubGlobal('fetch', fetchMock);

    mount(CompanionAssistant, {
      token: 'tok-mode',
      demoMode: false,
      routeName: 'workbench',
      playedMs: 10_000,
      activeTitle: '检索模式核验',
      activeVideoId: 'vid-mode',
      activeSourceVersion: 1,
    });
    await settle();
    document.querySelector('[data-companion-launcher]').click();
    await settle();

    async function ask(q) {
      const input = document.querySelector('[data-companion-input]');
      input.value = q;
      input.dispatchEvent(new Event('input', { bubbles: true }));
      await settle();
      document.querySelector('[data-companion-send]').click();
      await settle();
      const badges = [...document.querySelectorAll('[data-companion-messages] .pf-chat-bubble.is-assistant .pf-chat-bubble__meta .pf-badge')];
      return badges[badges.length - 1]?.textContent?.trim();
    }

    const ngramLabel = await ask('问题一：验证本地 N-gram 降级文案');
    expect(ngramLabel).toBe('本地 N-gram 降级检索');
    expect(ngramLabel).not.toContain('混合检索');

    const denseLabel = await ask('问题二：验证稠密向量混合检索文案');
    expect(denseLabel).toBe('稠密向量混合检索');

    const lexicalLabel = await ask('问题三：验证纯词法降级文案');
    expect(lexicalLabel).toBe('纯词法检索（无向量降级）');
    expect(lexicalLabel).not.toContain('混合检索');
  });
});

describe('watchHistoryThrottle helper', () => {
  test('throttles updates within 15s and flushes immediately on completion', async () => {
    let clock = 10_000;
    const sent = [];
    const reporter = createWatchHistoryReporter({
      intervalMs: 15_000,
      now: () => clock,
      send: async (videoId, payload) => {
        sent.push({ videoId, ...payload });
        return payload;
      },
    });

    const first = await reporter.report('v-1', { positionMs: 5_000, durationMs: 60_000 });
    expect(first.sent).toBe(true);
    expect(sent).toHaveLength(1);

    clock += 5_000;
    const second = await reporter.report('v-1', { positionMs: 10_000, durationMs: 60_000 });
    expect(second.sent).toBe(false);
    expect(second.throttled).toBe(true);
    expect(sent).toHaveLength(1);

    clock += 2_000;
    const done = await reporter.report('v-1', { positionMs: 60_000, durationMs: 60_000, completed: true });
    expect(done.sent).toBe(true);
    expect(sent).toHaveLength(2);
    expect(sent[1].completed).toBe(true);
  });
});

describe('CommunityHub', () => {
  test('filters by channel, matches card comment_count with thread total, toggles LIKE, and posts a nested comment in demo mode', async () => {
    mount(CommunityHub, { token: '', demoMode: true });
    await settle();

    expect(document.querySelectorAll('[data-community-video]')).toHaveLength(unifiedDemoFeed.length - 4);
    // The page initially presents the latest unified full-length video, independently of catalog order.
    const featured = unifiedDemoFeed[0];
    expect(document.querySelector(`[data-card-comment-count="${demoPrimaryVideo.video_id}"]`).textContent).toContain(String(demoPrimaryVideo.comment_count));
    expect(document.querySelector('[data-comment-total]').textContent).toBe(String(featured.comment_count));

    // Filter to system-design channel
    document.querySelector('[data-channel-slug="system-design"]').click();
    await settle();
    expect(document.querySelectorAll('[data-community-video]')).toHaveLength(
      unifiedDemoFeed.filter(v => v.channel_slug === 'system-design').length,
    );

    // Toggle LIKE reaction
    const likeBtn = document.querySelector(`[data-like-btn="${demoSystemVideo.video_id}"]`);
    const beforeText = likeBtn.textContent;
    likeBtn.click();
    await settle();
    expect(likeBtn.textContent).not.toBe(beforeText);

    // Post a new comment
    const commentBox = document.querySelector('[data-comment-input]');
    commentBox.value = 'Pre-Vote 阶段不递增 term 这个细节讲得很透彻！';
    commentBox.dispatchEvent(new Event('input', { bubbles: true }));
    await settle();
    document.querySelector('[data-comment-submit]').click();
    await settle();
    expect(document.querySelector('[data-comment-thread]').textContent).toContain('Pre-Vote 阶段不递增 term');
    expect(document.querySelector('[data-comment-total]').textContent).toBe(String(demoSystemVideo.comment_count + 1));
    expect(document.querySelector(`[data-card-comment-count="${demoSystemVideo.video_id}"]`).textContent).toContain(String(demoSystemVideo.comment_count + 1));
  });

  test('renders viewer_liked/favorited/following persistence and can_delete buttons on both top-level comments and nested replies', async () => {
    const deleteCalls = [];
    vi.stubGlobal('fetch', vi.fn(async (url, options = {}) => {
      const path = String(url);
      const method = options.method || 'GET';
      if (path.endsWith('/community/channels')) return jsonResponse({ items: [{ slug: 'system-design', name: '系统设计' }] });
      if (path.endsWith('/community/history')) return jsonResponse({ items: [] });
      if (path.includes('/community/feed')) {
        return jsonResponse({
          has_more: false,
          items: [
            {
              video_id: 'v-real-1',
              owner_id: 77,
              author_name: '架构师老张',
              title: '分布式事务真实落地',
              duration_ms: 480_000,
              source_version: 1,
              channel_slug: 'system-design',
              channel_name: '系统设计',
              play_count: 100,
              danmu_count: 5,
              like_count: 10,
              favorite_count: 4,
              comment_count: 2,
              viewer_liked: true,
              viewer_favorited: true,
              viewer_following: true,
              cover_url: null,
            },
          ],
        });
      }
      if (path.endsWith('/community/videos/v-real-1/comments')) {
        return jsonResponse({
          total_active: 2,
          items: [
            {
              comment_id: 'c-root-1',
              author_id: 88,
              author_name: '我自己',
              body: '顶层评论',
              can_delete: true,
              replies: [
                {
                  comment_id: 'c-reply-1',
                  author_id: 88,
                  author_name: '我自己',
                  reply_to_username: '架构师老张',
                  body: '楼中楼子回复',
                  can_delete: true,
                },
              ],
            },
          ],
        });
      }
      if (path.endsWith('/community/comments/c-reply-1') && method === 'DELETE') {
        deleteCalls.push(path);
        return jsonResponse({ comment_id: 'c-reply-1', status: 'DELETED' });
      }
      throw new Error(`unexpected ${method} ${path}`);
    }));

    mount(CommunityHub, { token: 'tok-comm', demoMode: false });
    await settle();

    expect(document.querySelector('[data-like-btn="v-real-1"]').classList.contains('is-active')).toBe(true);
    expect(document.querySelector('[data-fav-btn="v-real-1"]').classList.contains('is-active')).toBe(true);
    expect(document.querySelector('[data-follow-btn="77"]').textContent).toContain('已关注');

    // Both top-level and nested reply render delete buttons when can_delete is true
    expect(document.querySelector('[data-delete-comment="c-root-1"]')).not.toBeNull();
    const replyDeleteBtn = document.querySelector('[data-delete-comment="c-reply-1"]');
    expect(replyDeleteBtn).not.toBeNull();
    replyDeleteBtn.click();
    await settle();
    expect(deleteCalls).toHaveLength(1);
  });

  test('C06: demoMode stays strictly offline even if a non-empty token prop is passed', async () => {
    const fetchMock = vi.fn();
    vi.stubGlobal('fetch', fetchMock);

    mount(CommunityHub, { token: 'accidental-token', demoMode: true });
    await settle();

    expect(document.querySelectorAll('[data-community-video]')).toHaveLength(unifiedDemoFeed.length - 4);
    document.querySelector(`[data-like-btn="${demoPrimaryVideo.video_id}"]`).click();
    document.querySelector(`[data-fav-btn="${demoPrimaryVideo.video_id}"]`).click();
    document.querySelector('[data-follow-btn]').click();
    await settle();

    const commentBox = document.querySelector('[data-comment-input]');
    commentBox.value = '体验模式传入 token 也绝不发真实请求';
    commentBox.dispatchEvent(new Event('input', { bubbles: true }));
    await settle();
    document.querySelector('[data-comment-submit]').click();
    await settle();

    expect(fetchMock).not.toHaveBeenCalled();
  });

  test('C06: anonymous non-demo viewer gets friendly Chinese login guidance instead of 401 on study or interactions', async () => {
    const opened = vi.fn();
    const writeCalls = [];
    vi.stubGlobal('fetch', vi.fn(async (url, options = {}) => {
      const path = String(url);
      const method = options.method || 'GET';
      if (method !== 'GET') writeCalls.push(`${method} ${path}`);
      if (path.endsWith('/community/channels')) return jsonResponse({ items: [{ slug: 'backend-arch', name: '后端架构' }] });
      if (path.includes('/community/feed')) {
        return jsonResponse({
          has_more: false,
          items: [
            {
              video_id: 'v-anon-1',
              owner_id: 77,
              author_name: '架构师老张',
              title: '匿名浏览公开课',
              duration_ms: 300_000,
              source_version: 1,
              channel_slug: 'backend-arch',
              channel_name: '后端架构',
              play_count: 10,
              danmu_count: 2,
              like_count: 3,
              favorite_count: 1,
              comment_count: 1,
              cover_url: null,
            },
          ],
        });
      }
      if (path.endsWith('/community/videos/v-anon-1/comments')) {
        return jsonResponse({
          total_active: 1,
          source_version: 1,
          items: [{ comment_id: 'c-1', author_id: 88, author_name: '学员甲', body: '讲得很好', can_delete: false, replies: [] }],
        });
      }
      throw new Error(`unexpected ${method} ${path}`);
    }));

    mount(CommunityHub, { token: '', demoMode: false, onOpenWorkbench: opened });
    await settle();

    // Clicking study CTA shows login guidance and does not emit open-workbench into 401 player.
    document.querySelector('[data-study-video="v-anon-1"]').click();
    await settle();
    expect(opened).not.toHaveBeenCalled();
    expect(document.querySelector('[data-community-login-hint]')?.textContent).toContain('登录');

    // Clicking like, favorite, follow shows guidance and fires zero write requests.
    document.querySelector('[data-like-btn="v-anon-1"]').click();
    document.querySelector('[data-fav-btn="v-anon-1"]').click();
    document.querySelector('[data-follow-btn="77"]').click();
    await settle();
    expect(writeCalls).toHaveLength(0);
    expect(document.querySelector('[data-community-login-hint]')?.textContent).toContain('登录');
    expect(document.querySelector('[data-comment-login-hint]')?.textContent).toContain('登录');
  });
});
