import {afterEach, beforeEach, expect, test, vi} from 'vitest';
import {createApp, nextTick} from 'vue';
import App from '../../App.vue';
import DualPaneWorkbench from '../workbench/DualPaneWorkbench.vue';
import {createTaskOverviewController} from '../tasks/useTaskOverview.js';
import {failureText} from '../../lib/review-stage.js';

const media = { media_id: 'm', filename: 'private-session.wav', kind: 'WAV', duration_ms: 31000 };
const course = { video_id: 'v', source_version: 3, duration_ms: 30000, resume_ms: 12000, title: 'Course' };
const saved = { task_id: 'task-1', status: 'SUCCEEDED', stale: false, source_revision: 2 };
let app;
const reply = body => ({ ok: true, status: 200, headers: new Headers(), json: async () => body });
const mount = (component, props) => {
  app = createApp(component, props);
  app.mount('#trust');
};
const settle = async () => { await nextTick(); await new Promise(resolve => setTimeout(resolve, 0)); };
const fire = (el, event) => el.dispatchEvent(new Event(event, { bubbles: true }));

beforeEach(() => {
  localStorage.clear();
  sessionStorage.clear();
  document.body.innerHTML = '<div id="trust"></div>';
  window.history.replaceState({}, '', '/workbench');
  Object.defineProperty(navigator, 'serviceWorker', { configurable: true, value: {
    controller: { postMessage: vi.fn() }, register: async () => ({}), ready: Promise.resolve({}),
    addEventListener: vi.fn(), removeEventListener: vi.fn(),
  } });
  vi.spyOn(HTMLMediaElement.prototype, 'pause').mockImplementation(() => {});
});
afterEach(() => {
  app?.unmount();
  app = null;
  vi.unstubAllGlobals();
  vi.restoreAllMocks();
  sessionStorage.clear();
});

test('signed-in demo entry isolates the bearer, private media, task responses and write actions', async () => {
  sessionStorage.setItem('pf_token', 'synthetic');
  const request = vi.fn(async url => url.endsWith('/media') ? reply([media]) : reply({ tasks: [] }));
  vi.stubGlobal('fetch', request);
  mount(App);
  await settle();
  expect(document.body.textContent).toContain(media.filename);
  request.mockClear();
  document.querySelector('.pf-ui-avatar-btn').click();
  await settle();
  document.querySelector('[data-enter-demo]').click();
  await settle();
  const workbenchNav = [...document.querySelectorAll('.topnav .nav-link')].find(el => el.textContent.includes('工作台'));
  workbenchNav.click();
  await settle();
  expect(document.body.textContent).not.toContain(media.filename);
  // The demo catalog is lazy and can finish loading after the navigation tick.
  await vi.waitFor(() => expect(document.querySelector('[data-workbench-tab="import"]')).toBeTruthy());
  document.querySelector('[data-workbench-tab="import"]').click();
  await settle();
  const input = document.querySelector('[data-import-url-input]');
  input.value = 'https://ocw.mit.edu/courses/fixture';
  fire(input, 'input');
  await nextTick();
  document.querySelector('[data-submit-url-import]').click();
  await settle();
  expect(request).not.toHaveBeenCalled();
  expect(navigator.serviceWorker.controller.postMessage).toHaveBeenLastCalledWith({ type: 'PF_TOKEN', token: '' });
  document.querySelector('.pf-demo-exit').click();
  await settle();
  expect(document.body.textContent).toContain(media.filename);
  expect(sessionStorage.getItem('pf_token')).toBe('synthetic');
});

test('deep links to live pages cannot bypass demo isolation with a stored session', async () => {
  sessionStorage.setItem('pf_token', 'synthetic');
  window.history.replaceState({}, '', '/videos?demo=1');
  vi.stubGlobal('fetch', vi.fn());
  mount(App);
  await settle();
  await vi.waitFor(() => expect(document.querySelector('[data-community-hub]')).toBeTruthy());
  expect(fetch).not.toHaveBeenCalled();
});

test.each([200, 401])('late media response %d cannot write into the next account', async status => {
  sessionStorage.setItem('pf_token', 'user-a');
  let finish;
  const delayed = new Promise(resolve => { finish = resolve; });
  vi.stubGlobal('fetch', vi.fn(async (url, options) => {
    if (url.endsWith('/login')) return reply({ token: 'user-b' });
    if (url.endsWith('/media')) {
      if (options.headers.get('authorization') === 'Bearer user-a') return delayed;
      return reply([{ ...media, media_id: 'b', filename: 'b.wav' }]);
    }
    return reply({ tasks: [] });
  }));
  mount(App);
  await settle();
  document.querySelector('.pf-ui-avatar-btn').click();
  await settle();
  [...document.querySelectorAll('.pf-ui-account-menu button')].find(btn => btn.textContent.includes('退出')).click();
  await settle();
  fire(document.querySelector('.auth-form'), 'submit');
  await settle();
  finish({ ...reply([media]), ok: status === 200, status });
  await settle();
  expect(document.body.textContent).not.toContain(media.filename);
  expect(document.body.textContent).toContain('b.wav');
  expect(sessionStorage.getItem('pf_token')).toBe('user-b');
});

test('late task snapshots do not override demo or a subsequent account', async () => {
  let finish;
  let demo = false;
  const controller = createTaskOverviewController({
    getToken: () => 'token', isDemo: () => demo, fetchSnapshot: () => new Promise(resolve => { finish = resolve; }),
  });
  const request = controller.refresh();
  controller.reset();
  demo = true;
  await controller.refresh();
  finish({ tasks: [{ task_id: 'old' }] });
  expect(await request).toBe(false);
  expect(controller.tasks.value.some(t => t.task_id === 'old')).toBe(false);
  expect(controller.activeCount.value).toBe(4);
  controller.stop();
});

function mountReport(list, detail, onOpenSession) {
  const request = vi.fn(async url => {
    if (url.endsWith('/transcript')) return reply({ revision: 2, segments: [] });
    if (url.endsWith('/review')) return reply([list]);
    return reply({ ...detail, report: { questions: [
      { id: 'q', status: 'uncertain', question_refs: [{ text: 'synthetic prompt', start_ms: 50 }], practice_suggestion: { available: true, card: { follow_up: 'synthetic follow-up' } } },
      { id: 'other', status: 'answered', question_refs: [], gaps: [] },
    ] } });
  });
  vi.stubGlobal('fetch', request);
  mount(DualPaneWorkbench, { token: 't', strictReal: true, mediaList: [media], onOpenSession });
  return request;
}

test.each([
  ['stale list', { ...saved, stale: true }, saved, 2],
  ['revision mismatch', { ...saved, source_revision: 1 }, saved, 2],
  ['practice changed while reading', saved, { ...saved, stale: true }, 3],
  ['missing freshness', saved, { ...saved, stale: undefined }, 3],
])('%s cannot put old advice next to the transcript', async (_, list, detail, count) => {
  const request = mountReport(list, detail);
  await settle();
  expect(request).toHaveBeenCalledTimes(count);
  expect(document.body.textContent).toContain('旧版报告已收起');
  expect(document.querySelector('[data-report-question]')).toBeNull();
});

test('review labels, filtering and practice handoff retain the exact question and report', async () => {
  const open = vi.fn();
  mountReport(saved, saved, open);
  await settle();
  expect(document.querySelector('[data-report-question="q"] .status-badge').textContent).toBe('待确认');
  expect(document.body.textContent).toContain('synthetic follow-up');
  document.querySelector('.pf-review-filters button:last-child').click();
  await nextTick();
  expect(document.querySelector('[data-report-question="other"]')).toBeNull();
  document.querySelector('[data-open-question]').click();
  expect(open).toHaveBeenCalledWith(media, { mediaId: 'm', taskId: 'task-1', questionId: 'q' });
  expect(failureText('TOOL_EVIDENCE_TOO_LARGE')).toContain('单页证据');
});

test('versioned course resumes, supports cited QA, finds late segments and flushes actual playback only', async () => {
  const writes = [];
  vi.stubGlobal('fetch', vi.fn(async (url, options) => {
    if (url.includes('/segments?sourceVersion=3')) return reply(Array.from({ length: 40 }, (_, i) => ({
      id: 's' + i, start_ms: 500 * i, end_ms: 500 * i + 499, text: 'line ' + i,
    })));
    if (url.endsWith('/qa')) return reply({ job_id: 'job', thread_id: 'thread', turn_id: 'turn' });
    if (url.endsWith('/threads/thread')) return reply({ thread_id: 'thread', turns: [{
      status: 'ANSWERED', turn_id: 'turn', question: 'why?', answer: { sentences: [
        { text: 'answer', citations: [{ unit_id: 'unit', start_ms: 4000, end_ms: 5000, text: 'line 8' }] },
      ] },
    }] });
    if (url.endsWith('/history/v') && options.method === 'PUT') writes.push(JSON.parse(options.body));
    return reply({});
  }));
  mount(DualPaneWorkbench, { token: 't', strictReal: true, selectedVideo: course });
  await settle();
  const video = document.querySelector('video');
  expect(video.getAttribute('src')).toBe('/api/v1/videos/v/play?sourceVersion=3');
  fire(video, 'loadedmetadata');
  expect(video.currentTime).toBe(12);
  const search = document.querySelector('.pf-study input[type=search]');
  search.value = 'line 39';
  fire(search, 'input');
  await nextTick();
  document.querySelector('.pf-study-row').click();
  expect(video.currentTime).toBe(19.5);
  const ask = document.querySelector('.vd-ask input');
  ask.value = 'why?';
  fire(ask, 'input');
  await nextTick();
  document.querySelector('.vd-qa .btn-primary').click();
  await settle();
  document.querySelector('.vd-qa .vd-time').click();
  expect(video.currentTime).toBe(4);
  fire(video, 'seeked'); // Native playback acknowledges the latest seek before advancing.
  expect(writes).toEqual([]);
  fire(video, 'play');
  for (const seconds of [5, 6, 7]) {
    video.currentTime = seconds;
    fire(video, 'timeupdate');
  }
  fire(video, 'pause');
  await settle();
  expect(writes.map(row => row.position_ms)).toEqual([5000, 7000]);
  fire(video, 'ended');
  await settle();
  expect(writes.at(-1)).toEqual({ position_ms: 30000, duration_ms: 30000, completed: true, source_version: 3 });
});
