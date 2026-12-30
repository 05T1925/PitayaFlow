import {afterEach, beforeEach, expect, test, vi} from 'vitest';
import {createApp, nextTick} from 'vue';
import App from '../../App.vue';
import ReviewPanel from '../../ReviewPanel.vue';
import VideoLearning from '../../VideoLearning.vue';
import {readPracticeDrafts, writePracticeDrafts} from '../../lib/practice-drafts.js';
import AssistantStudioView from '../assistant/AssistantStudioView.vue';
import CommunityHub from '../community/CommunityHub.vue';
import {DEMO_LONG_VIDEOS, resetSharedDemoState} from '../demo/demoData.js';
import TraceStudioView from '../trace/TraceStudioView.vue';
import {normalizeScenario, parseImportedTrace, traceToolPlan} from '../trace/trace-contract.js';
import {useCommentWatch} from '../watch/useCommentWatch.js';
import DualPaneWorkbench from '../workbench/DualPaneWorkbench.vue';

const token = 'fixture-session';
const json = (data, status = 200) => new Response(JSON.stringify(data), {status, headers: {'Content-Type': 'application/json'}});
const tick = async () => { await new Promise(resolve => setTimeout(resolve, 0)); await nextTick(); };
const get = selector => document.querySelector(selector);
const all = selector => [...document.querySelectorAll(selector)];
const button = label => all('button').find(node => node.textContent.trim() === label);
let app;
function mount(component, props = {}) {
  app?.unmount();
  document.body.innerHTML = '<div id="s28"></div>';
  app = createApp(component, props);
  app.mount('#s28');
}
async function change(selector, value) {
  const node = get(selector);
  node.value = value;
  node.dispatchEvent(new Event(node.tagName === 'SELECT' ? 'change' : 'input', {bubbles: true}));
  await nextTick();
}
beforeEach(() => {
  localStorage.clear();
  sessionStorage.clear();
  window.history.replaceState({}, '', '/');
  vi.spyOn(HTMLMediaElement.prototype, 'pause').mockImplementation(() => {});
  vi.spyOn(HTMLMediaElement.prototype, 'play').mockResolvedValue();
});
afterEach(() => {
  app?.unmount();
  app = null;
  document.body.replaceChildren();
  resetSharedDemoState();
  vi.restoreAllMocks();
  vi.unstubAllGlobals();
  window.history.replaceState({}, '', '/');
});

function traceServer(runs, compare) {
  const fetchMock = vi.fn(async url => {
    if (url.endsWith('/traces')) return json({items: runs});
    if (url.endsWith('/analytics')) return json({points: []});
    if (url.endsWith('/health')) return json({budgets: []});
    if (url.includes('/compare?')) return json(compare);
    return json(runs.find(run => url.endsWith('/' + run.attempt_id)));
  });
  vi.stubGlobal('fetch', fetchMock);
  return fetchMock;
}

test('工具计划兼容整数与明细，按归一化场景命中并保留阻断和未启动项', async () => {
  traceServer([
    {attempt_id: 'first', scenario: 'interview-review', status: 'SUCCEEDED', planned_tool_calls: 2, executed_tool_calls: 1, not_executed_tool_calls: 1},
    {attempt_id: 'other', scenario: 'video-qa', status: 'BLOCKED', executed_tool_calls: 3,
      tool_plan: {planned: ['run', 'guard', 'defer', 'skip'], executed: ['run'], not_executed: ['defer'], blocked: ['guard'], skipped: ['skip'],
        counts: {planned: 4, executed: 1, not_executed: 1, blocked: 1, skipped: 1}}},
  ]);
  mount(TraceStudioView, {token});
  await tick();
  const counts = () => all('[data-trace-tool-plan] .pf-badge').map(node => node.textContent.trim());
  expect(counts()).toEqual(['计划 2', '已执行 1', '未执行 1']);
  for (const [label, id] of [['面试复盘', 'first'], ['视频问答', 'other']]) {
    button(label).click();
    await nextTick();
    expect(all('[data-trace-run]').map(node => node.dataset.traceRun)).toEqual([id]);
    expect(get('[data-trace-run]').textContent).toContain(label);
  }
  get('[data-trace-run]').click();
  await tick();
  expect(counts()).toEqual(['计划 4', '已执行 1', '未执行 1', '已拦截 1', '已跳过 1']);
  expect(get('[data-trace-tool-plan]').textContent).toContain('guard');
  expect(['Comment-Watch', 'companion-chat', 'Video-Asr'].map(normalizeScenario)).toEqual(['COMMENT_WATCH', 'COMPANION_CHAT', 'VIDEO_ASR']);
});

test('同名工具按节点区分已执行和拦截，旧数字统计剔除拦截', () => {
  const first = {node_id: 'a', name: '检索', type: 'tool', status: 'ok'};
  const second = {...first, node_id: 'b', status: 'blocked'};
  const dag = {nodes: [first, second]};
  const plan = {planned: [first, second], executed: [first, second], blocked: [second]};
  expect(traceToolPlan({dag, tool_plan: plan})).toMatchObject({
    counts: {planned: 2, executed: 1, blocked: 1}, inactive: [{id: 'b', name: '检索'}],
  });
  expect(traceToolPlan({dag, planned_tool_calls: 2, executed_tool_calls: 2}).counts.executed).toBe(1);
});

test('演示成功对失败、成功对拦截都只描述差异', async () => {
  vi.stubGlobal('fetch', vi.fn());
  mount(TraceStudioView, {demoMode: true});
  await tick();
  get('[data-trace-view="compare"]').click();
  await nextTick();
  for (const [left, right, delta] of [['review-01', 'audit-02', '+580'], ['companion-03', 'guard-05', '-646']]) {
    await change('[aria-label="选择基准运行 A"]', 'demo-trace-' + left);
    await change('[aria-label="选择候选运行 B"]', 'demo-trace-' + right);
    button('执行对比').click();
    await tick();
    const view = get('[data-trace-compare-result]');
    expect(view.dataset.verdict).toBe('DESCRIPTIVE_ONLY');
    expect(view.textContent).toContain('描述性对照（任务结局不一致，不作性能优劣判定）');
    expect(view.textContent).toContain(delta);
    expect(view.textContent).not.toMatch(/FASTER|SLOWER/);
  }
  expect(fetch).not.toHaveBeenCalled();
});

test.each(['FAILED', 'BLOCKED', 'SUCCEEDED'])('拦截旧接口对 %s 的快慢结论，部分上报不绘制伪命中率', async status => {
  const baseline = {attempt_id: 'a', scenario: 'video-qa', status: 'SUCCEEDED', tokens: {usage_status: 'PARTIAL', input_tokens: 100}};
  const candidate = {attempt_id: 'b', scenario: 'VIDEO_QA', status, tokens: {usage_status: 'REPORTED', total_tokens: 160}};
  traceServer([baseline, candidate], {baseline, candidate, diff: {verdict: 'FASTER', total_tokens_delta: 60}});
  mount(TraceStudioView, {token});
  await tick();
  expect(document.body.textContent).toContain('部分上报 · 缓存命中未知');
  expect(get('[data-token-stack]')).toBeNull();
  expect(get('.pf-token-ledger').textContent).toContain('总计 Tokens—');
  get('[data-trace-view="compare"]').click();
  await tick();
  expect(get('[data-trace-compare-result]').dataset.verdict).toBe('DESCRIPTIVE_ONLY');
  expect(get('[data-trace-compare-result]').textContent).not.toMatch(/FASTER|SLOWER|\+60/);
});

test('JSON 和 JSONL 导入显式收口终态，保留阻断边，拒绝重复序号', () => {
  const parseRows = (...rows) => parseImportedTrace(rows.map(row => JSON.stringify(row)).join('\n'));
  const meta = {kind: 'meta', attempt: 'local'};
  expect(parseRows(meta, {seq: 1, status: 'ok'}).status).toBe('INCOMPLETE');
  expect(parseRows({...meta, status: 'SUCCEEDED'}, {seq: 1, status: 'ok'}).status).toBe('SUCCEEDED');
  for (const span of [{status: 'interrupted'}, {status: 'ok', error_code: 'TOOL_RESULT_MISSING'}, {status: 'RUNNING'}, {}]) {
    expect(parseRows({...meta, status: 'SUCCEEDED'}, {seq: 1, ...span}).status).toBe('INCOMPLETE');
    expect(parseImportedTrace(JSON.stringify({attempt_id: 'local', status: 'SUCCEEDED', dag: {nodes: [span]}})).status).toBe('INCOMPLETE');
  }
  const blocked = parseRows(meta, {seq: 1, status: 'blocked'}, {seq: 2, parent_seq: 1, status: 'not_executed', blocked_by: 'span-1'});
  expect(blocked).toMatchObject({source: 'LOCAL_LOG', attempt_id: 'local', status: 'BLOCKED'});
  expect(blocked.dag.edges).toEqual([{from: 'span-1', to: 'span-2', relation: 'BLOCKED_BY'}]);
  expect(() => parseRows(meta, {seq: 1, node_id: 'a'}, {seq: 1, node_id: 'b'})).toThrow('重复的 seq');
  expect(() => parseRows(meta, {seq: '2'}, {seq: 2})).toThrow('重复的 seq');
});

test('同 ID 本地日志与在线记录独立选择、刷新和比较，移动摘要披露折叠状态', async () => {
  window.history.replaceState({}, '', '/traces');
  vi.stubGlobal('matchMedia', () => ({matches: true}));
  const mock = traceServer([{attempt_id: 'dup', scenario: 'VIDEO_QA', status: 'SUCCEEDED'}]);
  mount(TraceStudioView, {token});
  await tick();
  const summaries = all('.pf-trace-summary > summary');
  expect(summaries.map(node => node.getAttribute('aria-expanded'))).toEqual(['false', 'false']);
  for (const node of summaries) {
    node.parentElement.open = true;
    node.parentElement.dispatchEvent(new Event('toggle'));
  }
  await nextTick();
  expect(summaries.every(node => node.getAttribute('aria-expanded') === 'true')).toBe(true);
  const input = get('input[type=file]');
  const log = {attempt_id: 'dup', scenario: 'VIDEO_ASR', timeline: [{seq: 1, status: 'ok'}]};
  Object.defineProperty(input, 'files', {value: [{size: 100, text: async () => JSON.stringify(log)}]});
  input.dispatchEvent(new Event('change'));
  await tick();
  expect(all('[data-trace-run="dup"]')).toHaveLength(2);
  const local = () => get('[data-trace-source="LOCAL_LOG"]');
  expect(local().textContent).toContain('本地日志（LOCAL_LOG）');
  expect(local().textContent).toContain('INCOMPLETE');
  get('[data-trace-source="LIVE"]').click();
  await tick();
  mock.mockClear();
  local().click();
  await tick();
  get('[data-trace-refresh]').click();
  await tick();
  get('[data-trace-view="compare"]').click();
  await tick();
  expect(all('[data-trace-run="dup"]')).toHaveLength(2);
  expect(local().classList.contains('is-active')).toBe(true);
  expect(get('[aria-label="选择基准运行 A"]').options).toHaveLength(1);
  expect(mock.mock.calls.some(([path]) => /traces\/(dup|compare)/.test(path))).toBe(false);
  expect(location.pathname).toBe('/traces');
  mount(TraceStudioView, {token});
  await tick();
  expect(get('[data-trace-detail-error]').textContent).toContain('重新导入');
  expect(mock.mock.calls.some(([path]) => path.endsWith('/traces/dup'))).toBe(false);
});

function reviewServer() {
  const context = {revision: 1, writes: [], replies: []};
  const tasks = ['task-a', 'task-b'].map(task_id => ({task_id, status: 'SUCCEEDED', source_revision: 1, stale: false}));
  const report = {
    materials: [], unassigned_refs: [], summary: {preparation: [], preparation_top: [], verification: [0]},
    questions: [{id: 'q1', status: 'reviewed', question_refs: [], answer_refs: [], covered_points: [], gaps: [], reason: '核对',
      practice_card: {goal: '表达', evidence_gap: '核对', to_verify: [], next_step: '练习'}}],
  };
  vi.stubGlobal('fetch', vi.fn(async (url, options) => {
    if (url.endsWith('/outline')) return json({revision: 0, groups: []});
    if (url.endsWith('/media/m1/materials')) return json({revision: 0, materials: []});
    if (url.endsWith('/materials')) return json([]);
    if (url.endsWith('/practice')) return json([{question_id: 'q1', revision: context.revision, text: '服务端 r' + context.revision}]);
    if (url.endsWith('/follow-up')) return new Promise(resolve => context.replies.push(resolve));
    if (options.method === 'PUT') {
      context.writes.push(JSON.parse(options.body));
      if (context.writes.at(-1).expected_revision !== context.revision) return json({}, 409);
      return json({revision: ++context.revision});
    }
    const task = tasks.find(row => url.endsWith('/' + row.task_id));
    return json(task ? {...task, practice_editable: true, report} : tasks);
  }));
  return context;
}
async function chooseReport(index) {
  all('.review-history button')[index].click();
  await tick();
  get('[data-verification-question="1"]').click();
  await nextTick();
}
async function mountReview() {
  mount(ReviewPanel, {token, mediaId: 'm1', transcript: {revision: 1, current_revision: 1, segments: []}});
  await tick();
  await chooseReport(0);
}
const practiceField = 'textarea[aria-label="q1 文字练习稿"]';
test('练习稿重载校验每题基线，明确保留后才允许以新版为基线写入', async () => {
  const server = reviewServer();
  await mountReview();
  await change(practiceField, '手改 r1');
  await mountReview();
  expect(get(practiceField).value).toBe('手改 r1');
  expect(get('[data-practice-revision-conflict]')).toBeNull();
  server.revision = 2;
  await mountReview();
  expect(get(practiceField).value).toBe('服务端 r2');
  expect(get('[data-practice-revision-conflict]').textContent).toContain('手改 r1');
  expect(get('.practice-foot button').disabled).toBe(true);
  expect(readPracticeDrafts('m1').q1).toBe('手改 r1');
  button('保留本地草稿').click();
  await nextTick();
  expect(server.writes).toEqual([]);
  get('.practice-foot button').click();
  await tick();
  expect(server.writes).toEqual([{expected_revision: 2, text: '手改 r1'}]);
  writePracticeDrafts('m1', {q1: '旧格式草稿'});
  await mountReview();
  button('采用服务端新版').click();
  await nextTick();
  expect(get(practiceField).value).toBe('服务端 r3');
  expect(readPracticeDrafts('m1')).toEqual({});
});

test('提交中服务端版本前进，409 读取新修订并保留双方正文', async () => {
  const server = reviewServer();
  await mountReview();
  await change(practiceField, '本地未提交正文');
  server.revision = 2;
  get('.practice-foot button').click();
  await tick();
  expect(server.writes).toEqual([{expected_revision: 1, text: '本地未提交正文'}]);
  expect(get(practiceField).value).toBe('服务端 r2');
  expect(get('[data-practice-revision-conflict]').textContent).toContain('本地未提交正文');
  expect(get('.practice-foot button').disabled).toBe(true);
});

test.each([200, 503])('追问迟到的 %i 响应不串写另一报告的同题状态', async status => {
  const server = reviewServer();
  await mountReview();
  const answer = '[data-follow-up-coach] textarea';
  await change(answer, '第一个回答');
  button('发送练习回答').click();
  await chooseReport(1);
  expect(get(answer).value).toBe('');
  await change(answer, '第二个回答');
  button('发送练习回答').click();
  await nextTick();
  expect(server.replies).toHaveLength(2);
  server.replies[0](json({next_follow_up: '过期追问'}, status));
  await tick();
  expect(get(answer).value).toBe('第二个回答');
  expect(button('发送练习回答').disabled).toBe(true);
  expect(document.body.textContent).not.toMatch(/过期追问|第一个回答|503/);
  server.replies[1](json({next_follow_up: '有效追问'}));
  await tick();
  expect(get('[data-follow-up-coach]').textContent).toContain('有效追问');
  expect(get('.follow-up-history').textContent).not.toContain('第一个回答');
});

test.each([200, 207, 409, 503])('值守审批 %i 只更新受影响行，保留其他草稿与计数', async status => {
  const rows = ['a', 'b', 'c'].map(item_id => ({item_id, lane: 'NEEDS_REPLY', status: 'PENDING', draft_reply: '原草稿', review_revision: '1:1:1'}));
  const video = {video_id: 'course', source_version: 2};
  let reads = 0;
  vi.stubGlobal('fetch', vi.fn(async url => {
    if (url.endsWith('/portal')) return json({videos: [video]});
    if (url.endsWith('/items')) { reads++; return json({...video, items: rows}); }
    if (url.endsWith('/batch')) return json({batch_key: 'batch', affected_count: 1, affected_item_ids: ['a']}, status);
    return json(video);
  }));
  let state;
  mount({setup() {
    state = useCommentWatch({getToken: () => token, isDemo: () => false});
    return () => null;
  }});
  await state.loadPortal();
  state.draftMap.value.b = '保留手改';
  state.selectedIds.value = status === 207 ? ['a', 'c'] : ['a'];
  await state.executeBatch('APPROVE', status === 409 ? ['a'] : null);
  expect(state.draftMap.value.b).toBe('保留手改');
  expect(state.items.value[1].status).toBe('PENDING');
  expect(state.items.value[0].status).toBe(status < 400 ? 'APPROVED' : 'PENDING');
  expect(state.portal.value.total_pending).toBe(status < 400 ? 2 : 3);
  if (status === 200) expect(reads).toBe(1);
  else expect(state.errorText.value).toContain(status === 207 ? 'c' : 'a');
});

test('真实视频只将白名单讲解写入 WebVTT，打开全页助手携带当前版本和播放点', async () => {
  const allowed = ['ASR', 'PUBLISHER_ASR', 'COMMUNITY_SUB', 'AUTHOR_FILE', 'LOCAL_ASR', 'MANUAL', 'SYNTHETIC', 'SYNTHETIC_SCRIPT'];
  const rows = [...allowed, 'INTERACTION', 'DANMU', 'KEYFRAME', 'OCR_FAILED', 'OCR_EMPTY', 'UNKNOWN', 'ASR'].map((origin, index) => ({
    segment_id: index + 1, start_ms: index * 1000, end_ms: index * 1000 + 900, origin, text: '字幕行-' + index + '。',
    source_type: index === 14 ? 'INTERACTION' : 'NARRATION',
  }));
  const vtt = [];
  const NativeURL = URL;
  vi.stubGlobal('URL', class extends NativeURL {
    static createObjectURL(blob) {
      if (blob.type.startsWith('text/vtt')) vtt.push(blob);
      return 'blob:example';
    }
    static revokeObjectURL() {}
  });
  vi.stubGlobal('fetch', vi.fn(async url => json(url.includes('/segments?') ? rows : url.includes('/learning-cards') ? [] : {items: []})));
  const open = vi.fn();
  mount(DualPaneWorkbench, {strictReal: true, token, onOpenAssistant: open,
    selectedVideo: {video_id: 'lesson', title: '当前课程', duration_ms: 30000, source_version: 4, resume_ms: 4300}});
  await vi.waitFor(() => expect(vtt.length).toBeGreaterThan(0));
  const body = await new Promise(resolve => {
    const reader = new FileReader();
    reader.onload = () => resolve(reader.result);
    reader.readAsText(vtt.at(-1));
  });
  rows.forEach((row, index) => expect(body.includes(row.text)).toBe(index < allowed.length));
  get('[data-docked-open-full-assistant]').click();
  expect(open).toHaveBeenCalledWith('__FULL__', {videoId: 'lesson', title: '当前课程', sourceVersion: 4, playbackMs: 4300});
});

test('课程仅有互动和不可引用片段时，逐字稿与播放轨均为空', async () => {
  const rows = [
    {source_type: 'INTERACTION', origin: 'ASR', text: '互动讨论'},
    {source_type: 'NARRATION', origin: 'DANMU', text: '观众弹幕'},
    {source_type: 'VISUAL', origin: 'KEYFRAME', text: '场景注记'},
  ];
  vi.stubGlobal('fetch', vi.fn(async url => json(url.includes('/segments?') ? rows : url.includes('/learning-cards') ? [] : {items: []})));
  mount(DualPaneWorkbench, {strictReal: true, token, selectedVideo: {video_id: 'silent', duration_ms: 30000, source_version: 4}});
  await tick();
  expect(get('[data-transcript-panel] .pf-transcript-pager').textContent).toContain('0 条');
  expect(get('video track')).toBeNull();
});

test('从播放页进入全页助手，保留当前课程与时刻并跳过旧会话', async () => {
  vi.stubGlobal('fetch', vi.fn());
  window.history.replaceState({}, '', '/watch/lc-mysql84-booking?demo=1&t=35');
  mount(App);
  await vi.waitFor(() => expect(get('[data-docked-open-full-assistant]')).toBeTruthy());
  get('[data-docked-open-full-assistant]').click();
  await vi.waitFor(() => expect(get('[data-assistant-context-select]')?.value).toBe('lc-mysql84-booking'));
  await tick();
  expect(get('[data-assistant-position]').textContent).toContain('00:35');
  expect(get('[data-assistant-thread]')).toBeNull();
});

test('待复习卡片在未选中视频时回源，按已核实版本和片段交给外层', async () => {
  const card = {card_id: 'c1', video_id: 'lesson', segment_id: 7, source_status: 'AVAILABLE', source_version: 4, start_ms: 4321, end_ms: 8900};
  vi.stubGlobal('fetch', vi.fn(async url => {
    if (url.endsWith('/source')) return json({source_status: 'AVAILABLE', start_ms: 4321, source_version: 4});
    return json(url.includes('/learning-cards') ? [card] : []);
  }));
  const open = vi.fn();
  mount(VideoLearning, {token, playerReady: true, initialDueOnly: true, onOpenCourse: open});
  await tick();
  button('回到来源').click();
  await tick();
  expect(open).toHaveBeenCalledWith({videoId: 'lesson', startMs: 4321, segmentId: 7}, 4);
});

test('沉浸封面错误时提供可点击的原图重试', async () => {
  mount(CommunityHub, {demoMode: true});
  await vi.waitFor(() => expect(get('[data-view-mode="immersive"]')).toBeTruthy());
  get('[data-view-mode="immersive"]').click();
  await vi.waitFor(() => expect(get('.pf-immersive-stage__img')).toBeTruthy());
  const poster = get('.pf-immersive-stage__img').src;
  get('.pf-immersive-stage__img').dispatchEvent(new Event('error'));
  await nextTick();
  expect(get('.pf-immersive-stage__img')).toBeNull();
  button('重新加载封面').click();
  await nextTick();
  expect(get('.pf-immersive-stage__img').src).toBe(poster);
});

async function submitComparison(topic) {
  await change('[data-compare-topic]', topic);
  get('[data-compare-submit]').click();
  await tick();
}

test('演示双课引用均来自长片同源字幕，单侧缺口明确，零网络且可按时间码回跳', async () => {
  vi.stubGlobal('fetch', vi.fn());
  const open = vi.fn();
  mount(AssistantStudioView, {demoMode: true, onOpenVideo: open});
  await vi.waitFor(() => expect(all('[data-compare-left] option').length).toBeGreaterThan(1));
  await change('[data-compare-left]', 'lc-mysql84-booking');
  await change('[data-compare-right]', 'lc-zgc-onramp');
  await submitComparison('database');
  expect(get('[data-comparison-status]').dataset.comparisonStatus).toBe('BOTH_GROUNDED');
  for (const [side, id] of [['left', 'lc-mysql84-booking'], ['right', 'lc-zgc-onramp']]) {
    const video = DEMO_LONG_VIDEOS.find(item => item.video_id === id);
    const quotes = all('[data-compare-side="' + side + '"] blockquote');
    expect(quotes.length).toBeGreaterThan(0);
    expect(quotes.length).toBeLessThanOrEqual(3);
    for (const quote of quotes) {
      const jump = quote.querySelector('button');
      const cue = video.captions.find(item => item.text === quote.querySelector('p').textContent && item.start_ms === Number(jump.dataset.compareSeek));
      expect(quote.querySelector('[data-origin]').dataset.origin).toBe(cue.origin);
      jump.click();
      expect(open).toHaveBeenLastCalledWith({videoId: id, startMs: cue.start_ms, sourceVersion: 1, segmentId: cue.segment_id});
    }
  }
  await submitComparison('MySQL');
  expect(get('[data-comparison-status]').dataset.comparisonStatus).toBe('RIGHT_EVIDENCE_GAP');
  expect(get('[data-evidence-gap]').textContent).toContain('右侧课程未检出相关原文，暂不强作对比结论');
  expect(get('[data-compare-side="right"] blockquote')).toBeNull();
  expect(fetch).not.toHaveBeenCalled();
});

test('真实对照提交课程和问题，呈现条件差异，换题丢弃迟到结果；聊天沿用播放版本', async () => {
  let finish;
  const requests = [];
  const videos = [{video_id: 'a', title: '甲', source_version: 3}, {video_id: 'b', title: '乙', source_version: 1}];
  const [left, right] = videos.map(video => ({...video, evidence_gap: false,
    citations: [{segment_id: 7, origin: 'PUBLISHER_ASR', start_ms: 7500, quote: '直接引文' + video.title}]}));
  const result = {left, right, comparison_status: 'BOTH_GROUNDED', has_condition_difference: true, condition_contrast: {left: ['集群'], right: ['单机']}};
  vi.stubGlobal('fetch', vi.fn(async (url, opts) => {
    if (url.endsWith('/sessions')) return json({items: [{session_id: 'old', source_available: true, media_id: 'old-media', updated_at: '2026-12-29T00:00:00Z'}]});
    if (url.includes('/feed?')) return json({items: videos});
    requests.push({url, method: opts.method, body: JSON.parse(opts.body)});
    if (url.endsWith('/chat/stream')) return new Response('event: done\ndata: {"session_id":"new","reply":"已回答"}\n\n');
    if (requests.length === 2) return new Promise(resolve => { finish = resolve; });
    return json(result);
  }));
  mount(AssistantStudioView, {token, initialVideoId: 'a', initialVideoTitle: '甲', initialSourceVersion: 3, initialPlaybackMs: 9050});
  await tick();
  await submitComparison('Redis 故障切换');
  expect(requests[0]).toEqual({url: '/api/v1/companion/compare-courses', method: 'POST',
    body: {left_video_id: 'a', right_video_id: 'b', topic: 'Redis 故障切换'}});
  const panel = get('[data-course-compare-panel]');
  expect(panel.textContent).toMatch(/适用条件有差异.*集群.*单机/s);
  expect(panel.textContent).toContain('出版方字幕');
  await submitComparison('下一题');
  await change('[data-compare-topic]', '新问题');
  finish(json(result));
  await tick();
  expect(get('[data-comparison-status]')).toBeNull();
  await change('[data-assistant-composer-input]', '讲解当前片段');
  get('[data-assistant-composer-send]').click();
  await tick();
  expect(requests.at(-1).body).toMatchObject({video_id: 'a', source_version: 3, played_ms: 9050, media_id: null, session_id: null});
});
