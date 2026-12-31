import {afterEach, expect, test, vi} from 'vitest';
import {createApp, nextTick} from 'vue';
import {readFileSync} from 'node:fs';
import {cwd} from 'node:process';
import {appHref} from '../../router.js';
import {createDanmuStreamController} from '../community/useDanmuStream.js';
import TraceStudioView from '../trace/TraceStudioView.vue';

let app;

const tick = async () => {
  await Promise.resolve();
  await nextTick();
  await new Promise(resolve => setTimeout(resolve, 0));
};

function mount(component, props = {}) {
  document.body.innerHTML = '<div id="s34-root"></div>';
  app = createApp(component, props);
  app.mount('#s34-root');
}

afterEach(() => {
  app?.unmount();
  app = null;
  document.body.replaceChildren();
  vi.useRealTimers();
  vi.restoreAllMocks();
  vi.unstubAllGlobals();
  window.history.replaceState({}, '', '/');
});

test('appHref keeps local selectors stable and prefixes every Pages route', () => {
  const routes = ['/', '/workbench', '/videos', '/creator', '/assistant', '/traces', '/watch/lc-otel-zero-code'];
  for (const path of routes) {
    expect(appHref(path, {basePrefix: ''})).toBe(path);
    expect(appHref(path, {basePrefix: '/PitayaFlow'})).toBe('/PitayaFlow' + path);
  }
  expect(appHref({name: 'watch', params: {videoId: 'lc-1'}}, {basePrefix: '/PitayaFlow'})).toBe('/PitayaFlow/watch/lc-1');
  expect(appHref('/workbench', {basePrefix: '/PitayaFlow', query: {tab: 'traces'}, demo: true}))
    .toBe('/PitayaFlow/workbench?tab=traces&demo=1');
  expect(appHref('/workbench?tab=traces', {basePrefix: '', demo: false})).toBe('/workbench?tab=traces');

  const source = readFileSync(cwd() + '/apps/web/src/App.vue', 'utf8');
  expect(source).not.toMatch(/<a\b[^>]+\bhref=["']\//);
});

test('video_withdrawn stops the stream and prevents all later reconnects', async () => {
  vi.useFakeTimers();
  const encoder = new TextEncoder();
  const fetchMock = vi.fn(async (_url, options) => ({
    ok: true,
    status: 200,
    headers: new Headers(),
    body: new ReadableStream({
      start(stream) {
        stream.enqueue(encoder.encode('event: connected\ndata: {"subscribers":2}\n\n'));
        stream.enqueue(encoder.encode('event: video_withdrawn\ndata: {"reason":"VIDEO_WITHDRAWN"}\n\n'));
        stream.close();
      },
    }),
    signal: options.signal,
  }));
  const controller = createDanmuStreamController({fetchFn: fetchMock, baseMs: 10, capMs: 20, random: () => 0});
  controller.connect({videoId: 'withdrawn-video', isReal: true});

  await vi.waitFor(() => expect(controller.withdrawn.value).toBe(true));
  expect(controller.status.value).toBe('WITHDRAWN');
  expect(controller.lastError.value).toContain('该视频已撤回');
  expect(fetchMock).toHaveBeenCalledTimes(1);
  expect(fetchMock.mock.calls[0][1].signal.aborted).toBe(true);
  await vi.advanceTimersByTimeAsync(1000);
  expect(fetchMock).toHaveBeenCalledTimes(1);

  controller.connect({videoId: 'new-video', isReal: false, demoMode: true});
  expect(controller.withdrawn.value).toBe(false);
  controller.disconnect();
});

test('version_changed with VIDEO_WITHDRAWN uses the same terminal stream state', async () => {
  const encoder = new TextEncoder();
  const fetchMock = vi.fn(async () => ({
    ok: true,
    status: 200,
    headers: new Headers(),
    body: new ReadableStream({
      start(stream) {
        stream.enqueue(encoder.encode('event: version_changed\ndata: {"reason":"VIDEO_WITHDRAWN"}\n\n'));
        stream.close();
      },
    }),
  }));
  const controller = createDanmuStreamController({fetchFn: fetchMock, sleep: async () => {}});
  controller.connect({videoId: 'withdrawn-version', isReal: true});
  await vi.waitFor(() => expect(controller.withdrawn.value).toBe(true));
  expect(fetchMock).toHaveBeenCalledTimes(1);
  controller.disconnect();
});

test('Trace Studio distinguishes local polling counts and renders lifecycle envelope badges', async () => {
  const detail = {
    attempt_id: 's34-local',
    scenario: 'VIDEO_QA',
    status: 'SUCCEEDED',
    latency: {total_ms: 120},
    tokens: {usage_status: 'PARTIAL'},
    lifecycle_envelope: {
      prepared: {delivery_path: 'LOCAL_CONSUMED'},
      evidence_completion: {status: 'VERIFIED', publish_eligible: true},
      usage: {status: 'PARTIAL', response_model_recorded: false},
    },
    dag: {
      span_count: 1,
      model_count: 1,
      tool_count: 0,
      error_count: 0,
      nodes: [{node_id: 's34-node', seq: 1, type: 'model', name: 'qa.answer', at_ms: 0, duration_ms: 120, status: 'ok'}],
      edges: [],
    },
  };
  vi.stubGlobal('fetch', vi.fn(async url => {
    const path = String(url);
    if (path.endsWith('/api/v1/traces')) return new Response(JSON.stringify({items: [{attempt_id: 's34-local', scenario: 'VIDEO_QA', status: 'SUCCEEDED', total_ms: 120}]}));
    if (path.endsWith('/api/v1/traces/health')) return new Response(JSON.stringify({
      budgets: [],
      call_ledger: {by_state: {}, by_usage_status: {}},
      outbox: {delivery_mode: 'LOCAL_POLLING', local_consumed_count: 12, local_queued_count: 3, pending_count: 0, retrying_count: 8, dead_lettered_count: 1},
    }));
    if (path.endsWith('/api/v1/traces/analytics')) return new Response(JSON.stringify({points: []}));
    if (path.endsWith('/api/v1/traces/s34-local')) return new Response(JSON.stringify(detail));
    throw new Error('unexpected ' + path);
  }));
  mount(TraceStudioView, {token: 's34-token'});
  await tick();
  await vi.waitFor(() => expect(document.querySelector('[data-trace-lifecycle-envelope]')).not.toBeNull());

  const health = document.querySelector('[data-trace-health]').textContent;
  expect(health).toContain('本地轮询 · 已消费 12 · 待拉起 3 · 死信 1');
  expect(health).not.toContain('待投递 3');
  const envelope = document.querySelector('[data-trace-lifecycle-envelope]').textContent;
  expect(envelope).toContain('投递路径 · LOCAL_CONSUMED');
  expect(envelope).toContain('证据完成度 · VERIFIED');
  expect(envelope).toContain('发布资格 · 可发布 (ELIGIBLE)');
  expect(envelope).toContain('用量 · PARTIAL');
  expect(envelope).toContain('响应模型未上报');
});

test('Trace Studio prioritizes nested lifecycle fields and labels recovery or broker delivery', async () => {
  for (const deliveryPath of ['RECOVERY_CONSUMED', 'BROKER_PENDING']) {
    const attemptId = 's34-' + deliveryPath.toLowerCase();
    const detail = {
      attempt_id: attemptId,
      scenario: 'VIDEO_QA',
      status: 'SUCCEEDED',
      latency: {total_ms: 120},
      lifecycle_envelope: {
        prepared: {delivery_path: deliveryPath, model_slot: 'PRIMARY', job_id: attemptId, policy_bound: true},
        delivery_path: 'BROKER_ACK',
        execution: {status: 'SUCCEEDED', total_ms: 120, ttft_ms: 20, unit_count: 1, completed_units: 1, failed_units: 0, unknown_units: 0},
        evidence_completion: {status: 'NESTED_VERIFIED', publish_eligible: false, blocked_reason: 'nested'},
        evidence_status: 'FLAT_VERIFIED',
        publish_eligible: true,
        usage: {status: 'NESTED_PARTIAL', response_model_recorded: false, ledger_unknown_calls: 0},
        usage_status: 'FLAT_REPORTED',
        response_model_recorded: true,
      },
      dag: {
        span_count: 1,
        model_count: 1,
        tool_count: 0,
        error_count: 0,
        nodes: [{node_id: attemptId + '-node', seq: 1, type: 'model', name: 'qa.answer', at_ms: 0, duration_ms: 120, status: 'ok'}],
        edges: [],
      },
    };
    vi.stubGlobal('fetch', vi.fn(async url => {
      const path = String(url);
      if (path.endsWith('/api/v1/traces')) return new Response(JSON.stringify({items: [{attempt_id: attemptId, scenario: 'VIDEO_QA', status: 'SUCCEEDED', total_ms: 120}]}));
      if (path.endsWith('/api/v1/traces/health')) return new Response(JSON.stringify({
        budgets: [],
        call_ledger: {by_state: {}, by_usage_status: {}},
        outbox: {delivery_mode: 'ROCKETMQ_OUTBOX', pending_count: 2, retrying_count: 1, dead_lettered_count: 0, broker_acked_count: 3, recovery_consumed_count: 4},
      }));
      if (path.endsWith('/api/v1/traces/analytics')) return new Response(JSON.stringify({points: []}));
      if (path.endsWith('/api/v1/traces/' + attemptId)) return new Response(JSON.stringify(detail));
      throw new Error('unexpected ' + path);
    }));
    mount(TraceStudioView, {token: 's34-token'});
    await vi.waitFor(() => expect(document.querySelector('[data-trace-lifecycle-envelope]')).not.toBeNull());

    const envelope = document.querySelector('[data-trace-lifecycle-envelope]').textContent;
    expect(envelope).toContain('投递路径 · ' + deliveryPath);
    expect(envelope).toContain(deliveryPath === 'RECOVERY_CONSUMED' ? '恢复调度消费' : '队列待投递');
    expect(envelope).toContain('证据完成度 · NESTED_VERIFIED');
    expect(envelope).toContain('发布资格 · 已阻断 (BLOCKED)');
    expect(envelope).toContain('用量 · NESTED_PARTIAL');
    expect(envelope).toContain('响应模型未上报');
    expect(document.querySelector('[data-trace-health]').textContent).toContain('恢复兜底消费 4');
    app?.unmount();
    app = null;
    document.body.replaceChildren();
  }
});

