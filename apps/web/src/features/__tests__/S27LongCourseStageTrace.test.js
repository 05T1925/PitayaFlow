import {afterEach, beforeEach, describe, expect, it, vi} from 'vitest';
import {createApp, nextTick} from 'vue';
import VideoLearning from '../../VideoLearning.vue';
import TaskOverviewBar from '../tasks/TaskOverviewBar.vue';
import TraceStudioView from '../trace/TraceStudioView.vue';
import {
  formatWindowRange,
  ledgerStateLabel,
  narrationFailureText,
  originLabel,
  summarizeWindowStages,
  windowStageLabel,
} from '../../lib/narration.js';
import {DEMO_ACTIVE_TASKS} from '../demo/demoData.js';
import {clearLiveDemoTraces} from '../trace/liveDemoTraces.js';
import {normalizeTraceDetail, sanitizeImportedTraceDetail} from '../trace/trace-contract.js';

const VIDEO_ID = 's27-long-course-video';
const WINDOW_STAGES = [
  {window_index: 0, start_ms: 0, end_ms: 1_200_000, status: 'COMPLETED', ledger_state: 'COMMITTED', reused: true, call_id: 'call-w0'},
  {window_index: 1, start_ms: 1_200_000, end_ms: 2_400_000, status: 'COMPLETED', ledger_state: 'COMMITTED', reused: true, call_id: 'call-w1'},
  {window_index: 2, start_ms: 2_400_000, end_ms: 3_600_000, status: 'UNKNOWN', ledger_state: 'UNKNOWN', failure_code: 'PROVIDER_OUTCOME_UNKNOWN', call_id: 'call-w2'},
];

let app;

const response = (body, status = 200) => ({
  ok: status >= 200 && status < 300,
  status,
  headers: {get: () => null},
  json: async () => structuredClone(body),
  text: async () => JSON.stringify(body),
});

async function settle() {
  for (let i = 0; i < 12; i += 1) {
    await Promise.resolve();
    await nextTick();
  }
}

function mount(Component, props = {}) {
  document.body.innerHTML = '<div id="s27-root"></div>';
  app = createApp(Component, props);
  app.mount('#s27-root');
  return document.querySelector('#s27-root');
}

beforeEach(() => {
  vi.restoreAllMocks();
  vi.unstubAllGlobals();
  clearLiveDemoTraces();
  document.body.innerHTML = '';
  window.history.replaceState({}, '', '/');
});

afterEach(() => {
  app?.unmount();
  app = null;
  vi.restoreAllMocks();
  vi.unstubAllGlobals();
  document.body.innerHTML = '';
});

describe('S27 长课窗口阶段追踪', () => {
  it('提供来源标签、账本标签、时间范围和窗口摘要纯函数', () => {
    expect(originLabel({origin: 'PUBLISHER_ASR'})).toBe('出版方字幕');
    expect(originLabel({origin: 'COMMUNITY_SUB'})).toBe('社区字幕');
    expect(originLabel({origin: 'AUTHOR_FILE'})).toBe('作者导入字幕');
    expect(originLabel({origin: 'LOCAL_ASR'})).toBe('本地识别字幕');
    expect(originLabel({origin: 'UNKNOWN'})).toBe('来源未知');
    expect(narrationFailureText('PROVIDER_OUTCOME_UNKNOWN')).toContain('结果不可确认');
    expect(narrationFailureText('CLAIM_LOST_BEFORE_COMMIT')).toContain('新 Worker 接管');
    expect(windowStageLabel('COMPLETED')).toBe('已提交');
    expect(ledgerStateLabel('UNKNOWN')).toBe('外部结果未知');
    expect(formatWindowRange(0, 1_200_000)).toBe('00:00–20:00');
    expect(formatWindowRange(2_400_000, 3_600_000)).toBe('40:00–60:00');
    expect(summarizeWindowStages({window_stages: WINDOW_STAGES, captions_published: false}))
      .toBe('已提交 2/3 窗口 · 窗口 3 结果未知 · 字幕未发布');
    expect(summarizeWindowStages({window_progress: {completed: 2, total: 3}, captions_published: false}))
      .toBe('已提交 2/3 窗口 · 字幕未发布');
  });

  it('仅保留窗口契约字段并兼容旧索引键，不透传原文', () => {
    const raw = {
      attempt_id: 'trace-s27-safe',
      scenario: 'VIDEO_ASR',
      window_stages: [{
        index: 2, start_ms: 2_400_000, end_ms: 3_600_000, status: 'unknown',
        call_id: 'call-safe-2', failure_code: 'PROVIDER_OUTCOME_UNKNOWN',
        transcript: '不应进入界面', nested: {text: '不应进入界面'},
      }, {index: 'bad', status: 'UNKNOWN', text: 'drop this'}],
      captions_published: false,
      call_ledger_summary: {total_calls: 3, committed_calls: 2, unknown_calls: 1, usage_status: 'estimated', raw_text: 'drop'},
      secret_text: 'drop this',
    };
    const safe = sanitizeImportedTraceDetail(raw);
    expect(safe.window_stages).toEqual([{
      window_index: 2, start_ms: 2_400_000, end_ms: 3_600_000, status: 'UNKNOWN',
      call_id: 'call-safe-2', failure_code: 'PROVIDER_OUTCOME_UNKNOWN',
    }]);
    expect(safe.call_ledger_summary).toMatchObject({total_calls: 3, committed_calls: 2, unknown_calls: 1, usage_status: 'ESTIMATED'});
    expect(JSON.stringify(safe)).not.toContain('不应进入界面');
    expect(normalizeTraceDetail({...raw, window_stages: {text: 'drop'}}).window_stages).toBeUndefined();
  });

  it('在转写面板展示三窗口、复用状态、未知账本、发布阻断和 Trace 深链', async () => {
    const job = {
      task_id: 's27-job',
      status: 'FAILED',
      trace_attempt_id: 'demo-trace-longasr-09',
      captions_published: false,
      window_stages: WINDOW_STAGES,
    };
    vi.stubGlobal('fetch', vi.fn(async url => {
      const path = String(url);
      if (path.endsWith('/api/v1/videos')) return response([]);
      if (path.endsWith('/api/v1/videos/mine')) return response([{video_id: VIDEO_ID, title: '长课', duration_ms: 3_600_000, source_version: 1, status: 'DRAFT', owner_id: 1}]);
      if (path.includes(`/api/v1/videos/${VIDEO_ID}/mine/segments`)) return response([]);
      if (path.includes(`/api/v1/videos/${VIDEO_ID}/mine/units`)) return response({units: [], latest_job: job});
      throw new Error(`unexpected ${path}`);
    }));

    const root = mount(VideoLearning, {token: 's27-token', playerReady: true});
    await settle();
    root.querySelector('.video-learning .media-list button').click();
    await settle();

    const windows = root.querySelector('[data-narration-windows]');
    expect(windows).not.toBeNull();
    expect(windows.querySelectorAll('.narration-window-stage')).toHaveLength(3);
    expect(windows.textContent).toContain('窗口 1 · 00:00–20:00');
    expect(windows.textContent).toContain('已复用');
    expect(windows.textContent).toContain('外部结果未知，未记为零成本');
    expect(windows.textContent).toContain('PROVIDER_OUTCOME_UNKNOWN');
    expect(root.querySelector('[data-narration-publish-state]').textContent).toContain('字幕尚未发布，暂不进入问答证据库');
    expect(root.querySelector('[data-narration-windows] a').getAttribute('href')).toBe('/traces/demo-trace-longasr-09');
  });

  it('重新打开终态长课任务时读取完整窗口详情', async () => {
    const detailJob = {
      task_id: 's27-terminal-job',
      status: 'FAILED',
      trace_attempt_id: 'terminal-trace-27',
      captions_published: false,
      window_stages: WINDOW_STAGES,
    };
    const calls = [];
    vi.stubGlobal('fetch', vi.fn(async url => {
      const path = String(url);
      calls.push(path);
      if (path.endsWith('/api/v1/videos')) return response([]);
      if (path.endsWith('/api/v1/videos/mine')) return response([{video_id: VIDEO_ID, title: '终态长课', duration_ms: 3_600_000, source_version: 1, status: 'DRAFT', owner_id: 1}]);
      if (path.includes('/api/v1/videos/' + VIDEO_ID + '/mine/segments')) return response([]);
      if (path.includes('/api/v1/videos/' + VIDEO_ID + '/mine/units')) return response({units: [], latest_job: {task_id: detailJob.task_id, status: detailJob.status}});
      if (path.endsWith('/api/v1/jobs/' + detailJob.task_id)) return response(detailJob);
      throw new Error('unexpected ' + path);
    }));
    const root = mount(VideoLearning, {token: 's27-token', playerReady: true});
    await settle();
    root.querySelector('.video-learning .media-list button').click();
    await vi.waitFor(() => expect(root.querySelector('[data-narration-windows]')).not.toBeNull());
    expect(calls.some(path => path.endsWith('/api/v1/jobs/' + detailJob.task_id))).toBe(true);
    expect(root.querySelector('[data-narration-publish-state]').textContent).toContain('字幕尚未发布');
  });

  it('全部窗口发布后显示可引用字幕状态', async () => {
    const publishedJob = {
      task_id: 's27-published-job',
      status: 'SUCCEEDED',
      trace_attempt_id: 'published-trace-27',
      captions_published: true,
      window_stages: WINDOW_STAGES.map(stage => Object.assign({}, stage, {status: 'COMPLETED', ledger_state: 'COMMITTED', reused: false})),
    };
    vi.stubGlobal('fetch', vi.fn(async url => {
      const path = String(url);
      if (path.endsWith('/api/v1/videos')) return response([]);
      if (path.endsWith('/api/v1/videos/mine')) return response([{video_id: VIDEO_ID, title: '已发布长课', duration_ms: 3_600_000, source_version: 1, status: 'DRAFT', owner_id: 1}]);
      if (path.includes('/api/v1/videos/' + VIDEO_ID + '/mine/segments')) return response([]);
      if (path.includes('/api/v1/videos/' + VIDEO_ID + '/mine/units')) return response({units: [], latest_job: publishedJob});
      throw new Error('unexpected ' + path);
    }));
    const root = mount(VideoLearning, {token: 's27-token', playerReady: true});
    await settle();
    root.querySelector('.video-learning .media-list button').click();
    await vi.waitFor(() => expect(root.querySelector('[data-narration-publish-state]')).not.toBeNull());
    expect(root.querySelector('[data-narration-publish-state]').textContent).toContain('全部窗口已校验并发布为可引用字幕');
  });

  it('在任务总览显示 VIDEO_ASR 窗口摘要并保留对话框无障碍契约', async () => {
    const task = structuredClone(DEMO_ACTIVE_TASKS.tasks.find(item => item.task_id === 'task-demo-vid-3'));
    const root = mount(TaskOverviewBar, {tasks: [task], activeCount: 1});
    root.querySelector('[data-task-capsule]').click();
    await settle();
    expect(root.querySelector('[data-task-window-summary]').textContent).toContain('已提交 2/3 窗口');
    expect(root.querySelector('[data-task-window-summary]').textContent).toContain('窗口 3 结果未知');
    const panel = root.querySelector('[data-task-panel]');
    expect(panel.getAttribute('role')).toBe('dialog');
    expect(panel.getAttribute('aria-modal')).toBe('true');
    expect(panel.getAttribute('tabindex')).toBe('-1');
  });

  it('选中长课演示 Trace 后展示窗口账本、未知状态、发布阻断和未发布标识', async () => {
    const root = mount(TraceStudioView, {demoMode: true, initialAttemptId: 'demo-trace-longasr-09'});
    await vi.waitFor(() => expect(root.querySelector('[data-trace-window-stages]')).not.toBeNull());
    const card = root.querySelector('[data-trace-window-stages]');
    expect(root.querySelector('[data-trace-filter-video-asr]')).not.toBeNull();
    expect(card.querySelectorAll('.pf-trace-window-stage')).toHaveLength(3);
    expect(card.textContent).toContain('未发布 · 不进入问答证据库');
    expect(card.textContent).toContain('外部结果未知 1');
    expect(card.textContent).toContain('未记为零成本');
    expect(card.textContent).toContain('publish_captions ← span-3');
    expect(card.textContent).toContain('PROVIDER_OUTCOME_UNKNOWN');
    expect(root.textContent).toContain('长课分段转写');
  });

  it('筛选长课演示后刷新仍保留第九条记录', async () => {
    const root = mount(TraceStudioView, {demoMode: true});
    await vi.waitFor(() => expect(root.querySelectorAll('[data-trace-run]')).toHaveLength(8));
    root.querySelector('[data-trace-filter-video-asr]').click();
    await settle();
    expect(root.querySelectorAll('[data-trace-run]')).toHaveLength(1);
    root.querySelector('[data-trace-refresh]').click();
    await vi.waitFor(() => expect(root.querySelector('[data-trace-run="demo-trace-longasr-09"]')).not.toBeNull());
  });

  it('长课任务弹窗保留 Escape 和 Tab 焦点循环', async () => {
    const task = structuredClone(DEMO_ACTIVE_TASKS.tasks.find(item => item.task_id === 'task-demo-vid-3'));
    const root = mount(TaskOverviewBar, {tasks: [task], activeCount: 1});
    const trigger = root.querySelector('[data-task-capsule]');
    trigger.focus();
    trigger.click();
    await settle();
    const panel = root.querySelector('[data-task-panel]');
    const focusable = panel.querySelectorAll('button:not([disabled])');
    expect(document.activeElement).toBe(focusable[0]);
    focusable[focusable.length - 1].dispatchEvent(new KeyboardEvent('keydown', {key: 'Tab', bubbles: true, cancelable: true}));
    expect(document.activeElement).toBe(focusable[0]);
    document.dispatchEvent(new KeyboardEvent('keydown', {key: 'Escape', bubbles: true, cancelable: true}));
    await settle();
    expect(root.querySelector('[data-task-panel]')).toBeNull();
    expect(document.activeElement).toBe(trigger);
  });
});
