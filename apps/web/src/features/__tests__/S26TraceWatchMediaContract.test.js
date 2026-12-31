import {afterEach, beforeEach, expect, test, vi} from 'vitest';
import {createApp, nextTick} from 'vue';
import App from '../../App.vue';
import TraceStudioView from '../trace/TraceStudioView.vue';
import CommunityHub from '../community/CommunityHub.vue';
import AudioCover from '../community/AudioCover.vue';
import {localAnalytics} from '../trace/liveDemoTraces.js';
import {parseImportedTrace} from '../trace/trace-contract.js';
import {createDemoState, DEMO_LONG_VIDEOS} from '../demo/demoData.js';

const json = (data, status = 200) => new Response(JSON.stringify(data), {status, headers: {'Content-Type': 'application/json'}});
const runs = [
  {attempt_id: 'run-a', scenario: 'VIDEO_QA', status: 'SUCCEEDED', total_ms: 500},
  {attempt_id: 'run-b', scenario: 'INTERVIEW_REVIEW', status: 'SUCCEEDED', total_ms: 400},
  {attempt_id: 'run-c', scenario: 'VIDEO_QA', status: 'SUCCEEDED', total_ms: 300},
];
function detail(run) {
  return {...run, latency: {total_ms: run.total_ms}, tokens: {total_tokens: 10},
    dag: {nodes: [{node_id: run.attempt_id + '-node', seq: 1, name: 'metadata_only', type: 'model', status: 'ok', duration_ms: run.total_ms}]}};
}
const apps = [];
function mount(component, props = {}) {
  const root = document.createElement('div');
  document.body.append(root);
  const app = createApp(component, props);
  apps.push([app, root]);
  app.mount(root);
  return root;
}
const key = (el, value) => el.dispatchEvent(new KeyboardEvent('keydown', {key: value, bubbles: true, cancelable: true}));
const text = (root, selector) => root.querySelector(selector)?.textContent;
const tick = () => new Promise(resolve => setTimeout(resolve, 0)).then(nextTick);

beforeEach(() => {
  sessionStorage.clear();
  localStorage.clear();
  window.history.replaceState({}, '', '/');
});
afterEach(() => {
  for (const [app, root] of apps.splice(0)) { app.unmount(); root.remove(); }
  vi.unstubAllGlobals();
  vi.restoreAllMocks();
  window.history.replaceState({}, '', '/');
});

test('real analytics and health disclose their source, leave empty days blank and retain only live cache on failure', async () => {
  const updatedAt = '2026-12-30T12:00:00Z';
  let phase = 'error';
  const summary = {source: 'LIVE', sample_count: 2, window_start: '2026-12-01', window_end: '2026-12-30', updated_at: updatedAt};
  vi.stubGlobal('fetch', vi.fn(async url => {
    if (url.endsWith('/traces')) return json({items: []});
    if (phase === 'error') return json({}, 503);
    if (url.endsWith('/health')) return json({...summary, budgets: [], outbox: {pending_count: 8}});
    return json({...summary, points: [
      {date: '2026-12-28', run_count: 0, p50_ms: 5, p95_ms: 9},
      {date: '2026-12-29', run_count: 2, p50_ms: 60, p95_ms: 90, success_rate: 0.5},
      {date: '2026-12-30', run_count: 0, p50_ms: null, p95_ms: null},
    ]});
  }));
  const root = mount(TraceStudioView, {token: 'test-token'});
  const trend = root.querySelector('[data-trace-analytics]');
  const health = root.querySelector('[data-trace-health]');
  await vi.waitFor(() => expect(trend.textContent).toContain('延迟趋势暂不可用'));
  expect(health.textContent).toContain('健康摘要暂不可用');
  expect(trend.textContent).not.toMatch(/LIVE|DEMO_SYNTHETIC|STALE/);
  expect(trend.querySelector('.pf-trace-analytics__day')).toBeNull();
  phase = 'live';
  trend.querySelector('button').click();
  health.querySelector('button').click();
  await vi.waitFor(() => expect(trend.textContent).toContain('LIVE'));
  expect(health.textContent).toContain('LIVE');
  expect(trend.querySelector('time').dateTime).toBe(updatedAt);
  expect(trend.textContent).toContain('2 个样本');
  const [empty, populated, last] = trend.querySelectorAll('.pf-trace-analytics__day');
  for (const day of [empty, last]) {
    expect(day.classList.contains('is-empty')).toBe(true);
    expect(day.title).toContain('当日无样本');
    expect([...day.children].map(bar => bar.style.height)).toEqual(['0%', '0%']);
  }
  expect(parseFloat(populated.lastElementChild.style.height)).toBeGreaterThan(parseFloat(populated.firstElementChild.style.height));
  const table = trend.querySelector('.pf-trace-analytics__table-details');
  expect(table.open).toBe(false);
  expect(table.querySelectorAll('tbody tr')).toHaveLength(3);
  expect(text(table, 'tbody tr:nth-child(2)')).toMatch(/2026-12-29.*2.*60 ms.*90 ms.*50.0%/);
  phase = 'error';
  root.querySelector('[data-trace-refresh]').click();
  await vi.waitFor(() => expect(trend.textContent).toContain('STALE'));
  expect(health.textContent).toContain('STALE');
  expect(health.textContent).toContain('待投递 8');
  expect(trend.querySelector('time').dateTime).toBe(updatedAt);
  expect(trend.querySelectorAll('.pf-trace-analytics__day')).toHaveLength(3);
});

test('demo summaries are labeled synthetic, use a true P95 and start collapsed on mobile', async () => {
  const analytics = localAnalytics([{total_ms: 1500, status: 'SUCCEEDED'}]);
  const p95 = analytics.points.map(p => p.p95_ms).sort((a, b) => a - b);
  expect(analytics.p95_ms).toBe(p95[28]);
  expect(analytics.p95_ms).not.toBe(p95[26]);
  vi.stubGlobal('matchMedia', vi.fn(() => ({matches: true, addEventListener() {}, removeEventListener() {}})));
  const fetch = vi.fn();
  vi.stubGlobal('fetch', fetch);
  const root = mount(TraceStudioView, {demoMode: true});
  await vi.waitFor(() => expect(text(root, '[data-trace-health]')).toContain('DEMO_SYNTHETIC'));
  const trend = root.querySelector('[data-trace-analytics]');
  expect(trend.textContent).toContain('DEMO_SYNTHETIC');
  expect(trend.open).toBe(false);
  expect(root.querySelector('[data-trace-health]').open).toBe(false);
  expect(root.querySelectorAll('[data-trace-run]').length).toBeGreaterThan(0);
  trend.querySelector('summary').click();
  expect(trend.open).toBe(true);
  expect(fetch).not.toHaveBeenCalled();
});

test('compares both API shapes, selects a same-scenario default and invalidates changed or in-flight verdicts', async () => {
  let reply;
  let phase = 0;
  vi.stubGlobal('fetch', vi.fn(async url => {
    const path = new URL(url, location.origin).pathname;
    if (path.endsWith('/traces')) return json({items: runs});
    if (path.endsWith('/analytics')) return json({points: []});
    if (path.endsWith('/health')) return json({budgets: []});
    if (path.endsWith('/compare')) {
      phase += 1;
      if (phase === 1) return json({attempt_a: detail(runs[0]), attempt_b: detail(runs[2]), diff: {verdict: 'FASTER', total_ms_pct_change: -40}});
      if (phase === 2) return new Promise(resolve => { reply = resolve; });
      if (phase === 4) return json({baseline: runs[0], candidate: runs[2], comparability: {comparable: false}, diff: {verdict: 'FASTER'}});
      return json({baseline: runs[0], candidate: runs[1], diff: {verdict: 'SLOWER', total_ms_pct: -20}});
    }
    return json(detail(runs[0]));
  }));
  const root = mount(TraceStudioView, {token: 'test-token'});
  await vi.waitFor(() => expect(root.querySelectorAll('[data-trace-run]')).toHaveLength(3));
  root.querySelector('[data-trace-view="compare"]').click();
  await vi.waitFor(() => expect(text(root, '[data-trace-compare-result]')).toContain('FASTER'));
  expect(text(root, '[data-trace-compare-result]')).toContain('-40%');
  expect(text(root, '[data-trace-compare-table]')).toContain('300 ms');
  const select = root.querySelector('select[aria-label="选择候选运行 B"]');
  expect(select.value).toBe('run-c');
  const execute = root.querySelector('.pf-trace-compare-controls button');
  execute.click();
  expect(reply).toBeTypeOf('function');
  select.value = 'run-b';
  select.dispatchEvent(new Event('change', {bubbles: true}));
  await tick();
  expect(root.querySelector('[data-trace-compare-result]')).toBeNull();
  expect(root.textContent).toContain('对比对象已变更，点击执行对比刷新');
  reply(json({baseline: runs[0], candidate: runs[2], diff: {verdict: 'FASTER'}}));
  await tick();
  expect(root.querySelector('[data-trace-compare-result]')).toBeNull();
  execute.click();
  await vi.waitFor(() => expect(text(root, '[data-trace-compare-result]')).toContain('描述性对照'));
  expect(text(root, '[data-trace-compare-result]')).not.toMatch(/FASTER|SLOWER/);
  select.value = 'run-c';
  select.dispatchEvent(new Event('change', {bubbles: true}));
  await tick();
  execute.click();
  await vi.waitFor(() => expect(text(root, '[data-trace-compare-result]')).toContain('描述性对照'));
  expect(text(root, '[data-trace-compare-result]')).not.toMatch(/FASTER|SLOWER/);
});

test('standard JSON import and raw span/export strip original and nested unknown data', async () => {
  window.history.replaceState({}, '', '/creator?tab=traces&demo=1');
  const span = {node_id: 'node-2', parent_id: 'call-1', status: 'NOT_EXECUTED', name: 'tool_gate', error_code: 'CIRCUIT_OPEN:call-1', response: 'SECRET', compaction: {trigger: 'threshold', input_bytes: 1024, output_bytes: 512, saved_bytes: 512, source_messages: 2, messages: ['SECRET']}};
  const payload = {attempt_id: 'local-run', prompt: 'SECRET', transcript: 'SECRET', latency: {total_ms: 9, content: 'SECRET'},
    call_ledger: [{call_id: 'call-1', api_key: 'SECRET'}], dag: {nodes: [{node_id: 'call-1', status: 'ok'}, span], authorization: 'SECRET'}};
  const root = mount(TraceStudioView, {demoMode: true});
  const input = root.querySelector('input[type=file]');
  const tooLarge = vi.fn();
  Object.defineProperty(input, 'files', {configurable: true, value: [{size: 2 * 1024 * 1024 + 1, text: tooLarge}]});
  input.dispatchEvent(new Event('change'));
  await vi.waitFor(() => expect(root.textContent).toContain('不得超过 2 MiB'));
  expect(tooLarge).not.toHaveBeenCalled();
  Object.defineProperty(input, 'files', {configurable: true, value: [{size: 900, text: async () => JSON.stringify({detail: payload})}]});
  input.dispatchEvent(new Event('change'));
  await vi.waitFor(() => expect(root.textContent).toContain('已离线载入日志'));
  expect(location.search).toBe('?tab=traces&demo=1&attempt=local-run');
  root.querySelector('[data-trace-subview=raw]').click();
  await nextTick();
  root.querySelector('[data-trace-node="node-2"]').click();
  await nextTick();
  expect(text(root, '[data-span-inspector]')).toContain('CIRCUIT_OPEN');
  expect(text(root, '[data-blocked-by-link]')).toContain('call-1');
  [...root.querySelectorAll('[data-span-inspector] button')].find(button => button.textContent.includes('查看脱敏 Span JSON')).click();
  await nextTick();
  const safe = JSON.parse(text(root, '.pf-span-raw-json'));
  expect(safe).toMatchObject({node_id: 'node-2', reason_code: 'CIRCUIT_OPEN', blocked_by: 'call-1'});
  expect(JSON.stringify(safe)).not.toMatch(/SECRET|"response"|"messages"/);
  const makeUrl = vi.fn(() => 'blob:trace');
  const NativeURL = URL;
  vi.stubGlobal('URL', class extends NativeURL { static createObjectURL = makeUrl; static revokeObjectURL() {} });
  vi.spyOn(window.HTMLAnchorElement.prototype, 'click').mockImplementation(() => {});
  root.querySelector('[data-trace-export-btn]').click();
  const blob = makeUrl.mock.calls[0][0];
  const exported = await new Promise(resolve => {
    const reader = new FileReader();
    reader.onload = () => resolve(reader.result);
    reader.readAsText(blob);
  });
  expect(JSON.parse(exported).latency).toEqual({total_ms: 9});
  expect(exported).not.toMatch(/SECRET|"prompt"|"transcript"|"response"|"authorization"|"api_key"/);
});

test('import rejects oversized lists, duplicate IDs and parent cycles; missing JSONL parents stay at root', () => {
  expect(() => parseImportedTrace(JSON.stringify({attempt_id: 'big', dag: {nodes: Array.from({length: 2001}, (_, i) => ({seq: i + 1}))}}))).toThrow('2000');
  expect(() => parseImportedTrace('{"seq":1,"span_id":"duplicate"}\n{"seq":2,"node_id":"duplicate"}')).toThrow('重复');
  expect(() => parseImportedTrace('{"seq":1,"parent_seq":2}\n{"seq":2,"parent_seq":1}')).toThrow('父子环');
  const standard = {attempt_id: 'cycle', dag: {nodes: [{node_id: 'A', parent_id: 'B'}, {node_id: 'B', parent_id: 'A'}]}};
  expect(() => parseImportedTrace(JSON.stringify(standard))).toThrow('父子环');
  expect(() => parseImportedTrace('{"seq":1}\n'.repeat(2501))).toThrow('2500');
  expect(() => parseImportedTrace('{"seq":1}\n{"name":"' + 'a'.repeat(16385) + '"}')).toThrow('16384');
  const clean = parseImportedTrace('{"seq":1}\n{"seq":2}\n{"seq":3,"parent_seq":1}');
  expect(parseImportedTrace('{"kind":"span","seq":1}').timeline[0].parent_id).toBeNull();
  expect(clean.timeline.map(span => span.parent_id)).toEqual([null, null, 'span-1']);
  expect(clean.dag.edges).toEqual([{from: 'span-1', to: 'span-3', relation: 'SEQUENCE'}]);
});

test('deep links select a run, reject late results, clear failed detail and support tab keys', async () => {
  window.history.replaceState({}, '', '/traces?attempt=run-a');
  let complete;
  let failB = true;
  vi.stubGlobal('fetch', vi.fn(async url => {
    if (url.endsWith('/traces')) return json({items: runs});
    if (url.endsWith('/analytics')) return json({points: []});
    if (url.endsWith('/health')) return json({budgets: []});
    if (url.endsWith('/run-b')) return failB ? json({}, 503) : json(detail(runs[1]));
    if (url.endsWith('/run-c')) return new Promise(resolve => { complete = resolve; });
    return json(detail(runs[0]));
  }));
  const root = mount(TraceStudioView, {token: 'test-token'});
  await vi.waitFor(() => expect(location.pathname).toBe('/traces/run-a'));
  expect(location.search).toBe('');
  await vi.waitFor(() => expect(root.querySelector('[data-span-inspector]')).not.toBeNull());
  const tabs = [...root.querySelectorAll('[role=tab]')];
  tabs[0].focus();
  key(tabs[0], 'ArrowRight');
  await nextTick();
  expect(document.activeElement).toBe(tabs[1]);
  expect(tabs[1].getAttribute('aria-selected')).toBe('true');
  const panel = document.getElementById(tabs[1].getAttribute('aria-controls'));
  expect(panel.getAttribute('aria-labelledby')).toBe(tabs[1].id);
  expect(panel.querySelector('[data-trace-tree]')).not.toBeNull();
  key(tabs[1], 'Home');
  await nextTick();
  expect(document.activeElement).toBe(tabs[0]);
  key(tabs[0], 'End');
  await nextTick();
  expect(document.activeElement).toBe(tabs[3]);
  key(tabs[3], 'ArrowLeft');
  await nextTick();
  expect(document.activeElement).toBe(tabs[2]);
  root.querySelector('[data-trace-run="run-c"]').click();
  await nextTick();
  expect(root.querySelector('[data-span-inspector]')).toBeNull();
  root.querySelector('[data-trace-run="run-b"]').click();
  await vi.waitFor(() => expect(text(root, '[data-trace-detail-error]')).toContain('重新加载'));
  expect(location.pathname).toBe('/traces/run-b');
  complete(json(detail(runs[2])));
  await tick();
  expect(root.querySelector('[data-span-inspector]')).toBeNull();
  failB = false;
  root.querySelector('[data-trace-detail-error] button').click();
  await vi.waitFor(() => expect(text(root, '[data-span-inspector]')).toContain('run-b-node'));
});

const publicVideo = {video_id: 'public-talk', source_version: 2, title: '公开课程', duration_ms: 9000, status: 'PUBLISHED', cover_url: '/cover.jpg', owner_id: 41};

test.each([200, 404])('anonymous watch refresh uses public detail and handles retry and status %s', async status => {
  window.history.replaceState({}, '', '/watch/public-talk?t=3');
  vi.spyOn(window.HTMLMediaElement.prototype, 'pause').mockImplementation(() => {});
  let attempts = 0;
  const fetch = vi.fn(async url => {
    if (url === '/api/v1/public/videos/public-talk') return ++attempts === 1 && status === 200 ? json({}, 503) : json(publicVideo, status);
    if (url.includes('/segments')) return json([{id: 'segment-1', start_ms: 0, end_ms: 6000, text: '公开字幕'}]);
    if (url.includes('/danmu/stream')) return new Response(null, {status: 200});
    return json({items: []});
  });
  vi.stubGlobal('fetch', fetch);
  const root = mount(App);
  if (status === 404) {
    await vi.waitFor(() => expect(text(root, '[data-watch-status]')).toContain('找不到这条视频，或作品已停止公开'));
    expect(root.querySelector('[data-watch-status] button').textContent).toBe('回到发现');
  } else {
    await vi.waitFor(() => expect(text(root, '[data-watch-status]')).toContain('视频加载失败'));
    root.querySelector('[data-watch-status] button').click();
    // Like AppWatchStartup, allow Vitest to transform the lazy player on a cold worker.
    await vi.waitFor(() => expect(root.querySelector('video')?.getAttribute('src')).toContain('/api/v1/videos/public-talk/play?sourceVersion=2'), {timeout: 4000});
    expect(root.querySelector('[data-workbench-play]').disabled).toBe(false);
    await vi.waitFor(() => expect(root.textContent).toContain('公开字幕'));
    expect(fetch.mock.calls.some(([url]) => url.includes('/danmu/stream'))).toBe(true);
    root.querySelector('[data-watch-follow-btn]').click();
    await nextTick();
    expect(text(root, '[data-watch-auth-prompt]')).toContain('请先登录');
  }
  expect(fetch.mock.calls.find(([url]) => url === '/api/v1/public/videos/public-talk')[1].headers.has('Authorization')).toBe(false);
  expect(fetch.mock.calls.some(([url]) => url.startsWith('/api/v1/media/'))).toBe(false);
});

test('anonymous cover and title support Enter/Space, hover progress and an observable retry', async () => {
  const entries = Array.from({length: 11}, (_, i) => ({...publicVideo, video_id: 'public-' + i, title: '公开课程 ' + i}));
  vi.stubGlobal('fetch', vi.fn(async url => json({items: url.includes('/feed') ? entries : []})));
  const open = vi.fn();
  const root = mount(CommunityHub, {onOpenWorkbench: open});
  await vi.waitFor(() => expect(root.querySelectorAll('.pf-comm-cover-frame [role=button]').length).toBeGreaterThan(1));
  const hero = root.querySelector('.pf-ui-hero-carousel__media');
  const title = root.querySelector('.pf-ui-hero-carousel__title');
  const side = root.querySelector('.pf-ui-hero-cards [role=button]');
  const discovery = root.querySelector('.pf-ui-discovery-grid [role=button]');
  for (const target of [hero, title, side, discovery]) {
    expect(target.tabIndex).toBe(0);
    expect(target.getAttribute('aria-label')).toContain('播放');
    key(target, 'Enter');
    key(target, ' ');
  }
  expect(open).toHaveBeenCalledTimes(8);
  vi.spyOn(hero, 'getBoundingClientRect').mockReturnValue({left: 0, width: 100});
  hero.dispatchEvent(new MouseEvent('mousemove', {clientX: 50}));
  await nextTick();
  expect(text(hero, '.pf-comm-card__preview-tip')).toContain('拖动预览进度');
  hero.querySelector('img').dispatchEvent(new Event('error'));
  await nextTick();
  expect(hero.textContent).toContain('封面加载失败');
  hero.parentElement.querySelector('.pf-comm-cover-retry').click();
  await nextTick();
  expect(hero.querySelector('img').getAttribute('src')).toBe('/cover.jpg');
  expect(open).toHaveBeenCalledTimes(8);
});

test('audio waveform seed is deterministic and long videos share only authored content', () => {
  const paths = seed => [...mount(AudioCover, {seed}).querySelectorAll('path')].map(path => path.getAttribute('d'));
  expect(paths('audio-a')).toEqual(paths('audio-a'));
  expect(paths('audio-a')).not.toEqual(paths('audio-b'));
  const a = createDemoState();
  const b = createDemoState();
  const extra = a.longVideos.filter(video => /lc-(?:otel-zero-code|vllm-tool-use|java-jfr-ebpf|f1-postmortem)$/.test(video.video_id));
  expect(extra).toHaveLength(4);
  for (const video of extra) expect(video.cover_url).toContain('/storyboard/' + video.video_id + '-poster.jpg');
  expect(a.longVideos[0].captions).toBe(DEMO_LONG_VIDEOS[0].captions);
  expect(a.longVideos[0].comments).not.toBe(b.longVideos[0].comments);
  expect(a.longVideos[0].danmaku).not.toBe(b.longVideos[0].danmaku);
});
