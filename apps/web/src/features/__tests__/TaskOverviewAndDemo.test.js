import {afterEach, beforeEach, describe, expect, test, vi} from 'vitest';
import {createApp, nextTick} from 'vue';
import App from '../../App.vue';
import {
  computeSseRetryDelay,
  createSseBackoffController,
  parseRetryAfterMs,
  waitForOnline,
} from '../../lib/sse-retry.js';
import {
  createTaskOverviewController,
  partitionSseSubscriptions,
} from '../tasks/useTaskOverview.js';
import {createThemeController} from '../../lib/theme.js';
import {listenStorageSync, PREF_KEY, SCHEMA_VERSION, subscribe as subscribePrefs} from '../../lib/prefs.js';
import {CHUNK_SESSION_KEY, URL_IMPORTS_SESSION_KEY} from '../workbench/UploadAndImportPanel.vue';
import {WATCH_UNDO_STORAGE_KEY} from '../watch/useCommentWatch.js';
import {DEMO_LONG_VIDEOS, DEMO_VIDEOS} from '../demo/demoData.js';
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
const demoHeroTarget = unifiedDemoFeed[6];

let app;

async function settle() {
  for (let i = 0; i < 14; i += 1) {
    await Promise.resolve();
    await nextTick();
  }
  await new Promise(resolve => setTimeout(resolve, 0));
}

beforeEach(() => {
  sessionStorage.clear();
  localStorage.clear();
  window.history.replaceState({}, '', '/');
  document.documentElement.removeAttribute('data-theme');
  Object.defineProperty(navigator, 'serviceWorker', {
    configurable: true,
    value: {
      controller: { postMessage: vi.fn() },
      register: vi.fn(async () => ({})),
      ready: Promise.resolve({}),
      addEventListener: vi.fn(),
      removeEventListener: vi.fn(),
    },
  });
});

afterEach(() => {
  app?.unmount();
  app = null;
  window.history.replaceState({}, '', '/');
  vi.restoreAllMocks();
  vi.unstubAllGlobals();
});

describe('sse-retry staggered backoff & offline pause', () => {
  test('honors Retry-After seconds and HTTP-date with 0..25% jitter', () => {
    expect(parseRetryAfterMs('5')).toBe(5000);
    const now = Date.parse('2026-12-24T12:00:00Z');
    expect(parseRetryAfterMs('Thu, 24 Dec 2026 12:00:12 GMT', now)).toBe(12_000);

    // Retry-After = 10s, jitter 25% -> [10000, 12500]
    expect(computeSseRetryDelay({ attempt: 0, retryAfter: '10', jitterRatio: 0.25, random: () => 0 })).toBe(10_000);
    expect(computeSseRetryDelay({ attempt: 0, retryAfter: '10', jitterRatio: 0.25, random: () => 1 })).toBe(12_500);

    // Exponential cap at 30s with jitter
    expect(computeSseRetryDelay({ attempt: 8, baseMs: 1000, capMs: 30_000, jitterRatio: 0.25, random: () => 0.5 })).toBe(33_750);
  });

  test('pauses retries while navigator.onLine === false and resumes on window online event', async () => {
    const onlineListeners = new Set();
    const fakeWin = {
      addEventListener: (type, fn) => { if (type === 'online') onlineListeners.add(fn); },
      removeEventListener: (type, fn) => { if (type === 'online') onlineListeners.delete(fn); },
    };
    const fakeNav = { onLine: false };

    let resolved = false;
    const waitPromise = waitForOnline({ win: fakeWin, nav: fakeNav }).then(() => { resolved = true; });
    await Promise.resolve();
    expect(resolved).toBe(false);
    expect(onlineListeners.size).toBe(1);

    // Go back online
    fakeNav.onLine = true;
    for (const fn of [...onlineListeners]) fn();
    await waitPromise;
    expect(resolved).toBe(true);

    // Full controller waits for online before sleeping
    fakeNav.onLine = false;
    const sleeps = [];
    const controller = createSseBackoffController({
      win: fakeWin,
      nav: fakeNav,
      random: () => 0,
      sleep: async ms => { sleeps.push(ms); },
    });
    const retryPromise = controller.waitBeforeRetry({ attempt: 1, retryAfter: '4' });
    await Promise.resolve();
    expect(sleeps).toHaveLength(0);
    fakeNav.onLine = true;
    for (const fn of [...onlineListeners]) fn();
    const delay = await retryPromise;
    expect(delay).toBe(4000);
    expect(sleeps).toEqual([4000]);
  });
});

describe('TaskOverview concurrency cap (max 3 SSE) & offline pause', () => {
  test('caps live SSE at 3 tasks, prioritizes focused task, and parks overflow tasks', async () => {
    const tasks = [
      { task_id: 't1', status: 'RUNNING', operation: 'TRANSCRIBE' },
      { task_id: 't2', status: 'RUNNING', operation: 'REVIEW' },
      { task_id: 't3', status: 'QUEUED', operation: 'NARRATION' },
      { task_id: 't4', status: 'QUEUED', operation: 'LINK_IMPORT' },
      { task_id: 't5', status: 'SUCCEEDED', operation: 'TRANSCRIBE' },
    ];
    const partDefault = partitionSseSubscriptions(tasks, null, 3);
    expect(partDefault.liveIds).toEqual(['t1', 't2', 't3']);
    expect(partDefault.parkedIds).toEqual(['t4']);

    const partFocused = partitionSseSubscriptions(tasks, 't4', 3);
    expect(partFocused.liveIds).toEqual(['t4', 't1', 't2']);
    expect(partFocused.parkedIds).toEqual(['t3']);

    const fetchSnapshot = vi.fn(async () => ({
      active_count: 4,
      recommended_poll_ms: 15_000,
      max_concurrent_sse: 3,
      tasks,
    }));
    const controller = createTaskOverviewController({
      getToken: () => 'tok-1',
      isDemo: () => false,
      fetchSnapshot,
    });
    await controller.refresh({ silent: false });
    expect(controller.activeCount.value).toBe(4);
    expect(controller.liveSseIds.value).toHaveLength(3);
    expect(controller.parkedTaskIds.value).toEqual(['t4']);
    controller.stop();
  });

  test('listens to document visibilitychange and resumes refresh when tab returns visible', async () => {
    const docListeners = new Map();
    const fakeDoc = {
      visibilityState: 'visible',
      addEventListener: (name, fn) => docListeners.set(name, fn),
      removeEventListener: (name, fn) => { if (docListeners.get(name) === fn) docListeners.delete(name); },
    };
    const fetchSnapshot = vi.fn(async () => ({
      active_count: 1,
      recommended_poll_ms: 15_000,
      max_concurrent_sse: 3,
      tasks: [{ task_id: 't1', status: 'RUNNING', operation: 'REVIEW' }],
    }));
    const controller = createTaskOverviewController({
      getToken: () => 'tok-vis',
      isDemo: () => false,
      document: fakeDoc,
      fetchSnapshot,
    });
    controller.start({ immediate: true });
    await Promise.resolve();
    expect(fetchSnapshot).toHaveBeenCalledTimes(1);
    expect(docListeners.has('visibilitychange')).toBe(true);

    fakeDoc.visibilityState = 'hidden';
    docListeners.get('visibilitychange')();
    expect(fetchSnapshot).toHaveBeenCalledTimes(1);

    fakeDoc.visibilityState = 'visible';
    docListeners.get('visibilitychange')();
    await Promise.resolve();
    expect(fetchSnapshot).toHaveBeenCalledTimes(2);

    controller.stop();
    expect(docListeners.has('visibilitychange')).toBe(false);
  });
});

describe('No-login ?demo=1 interactive replay in App.vue', () => {
  test('mounts at /workbench?demo=1 without token, shows DemoBanner, 3+1 task overview, and navigates all new views', async () => {
    window.history.replaceState({}, '', '/workbench?demo=1');
    vi.stubGlobal('fetch', vi.fn(async url => {
      throw new Error(`demo mode should not require backend fetch: ${url}`);
    }));

    document.body.innerHTML = '<div id="demo-app"></div>';
    app = createApp(App);
    app.mount('#demo-app');
    await vi.waitFor(() => {
      expect(document.querySelector('[data-demo-banner]')).not.toBeNull();
      expect(document.querySelector('[data-dual-workbench]')).not.toBeNull();
    });
    expect(document.querySelector('[data-task-capsule]').textContent).toContain('4 项后台任务');
    expect(document.querySelector('[data-task-capsule]').textContent).toContain('SSE 3/3');

    // Open task popover and verify 3 live SSE + 1 parked
    document.querySelector('[data-task-capsule]').click();
    await settle();
    expect(document.querySelectorAll('[data-task-channel="sse"]')).toHaveLength(3);
    expect(document.querySelectorAll('[data-task-channel="parked"]')).toHaveLength(1);

    // Navigate to Creator Studio -> Trace Studio in demo mode
    const creatorLink = [...document.querySelectorAll('.topnav .nav-link')].find(el => el.textContent.includes('创作中心'));
    creatorLink.click();
    await vi.waitFor(() => expect(document.querySelector('[data-studio-tab="traces"]')).not.toBeNull());
    document.querySelector('[data-studio-tab="traces"]').click();
    await vi.waitFor(() => expect(document.querySelector('[data-trace-studio]')).not.toBeNull());
    expect(document.querySelectorAll('[data-trace-run]')).toHaveLength(4);
  });

  test('navigating from CommunityHub to DualPaneWorkbench carries the selected video context', async () => {
    window.history.replaceState({}, '', '/community?demo=1');
    vi.stubGlobal('fetch', vi.fn(async url => {
      throw new Error(`demo mode should not require backend fetch: ${url}`);
    }));

    document.body.innerHTML = '<div id="demo-app"></div>';
    app = createApp(App);
    app.mount('#demo-app');
    await vi.waitFor(() => {
      expect(document.querySelector(`[data-hero-pick="${demoHeroTarget.video_id}"]`)).not.toBeNull();
    });

    // Select the third carousel item and start playback
    document.querySelector(`[data-hero-pick="${demoHeroTarget.video_id}"]`).click();
    await settle();

    document.querySelector('[data-hero-study-btn]').click();
    await vi.waitFor(() => expect(document.querySelector('[data-dual-workbench]')).not.toBeNull());
    expect(document.querySelector('[data-workbench-source-title]').textContent)
      .toContain(demoHeroTarget.title);
  });
});

describe('Cross-account privacy cleanup on logout & task detach', () => {
  test('auth config exposes invite registration and register stores the returned session', async () => {
    window.history.replaceState({}, '', '/login');
    const calls = [];
    vi.stubGlobal('fetch', vi.fn(async (url, options = {}) => {
      const path = String(url);
      calls.push({path, options});
      if (path.endsWith('/api/v1/auth/config')) {
        return {ok: true, status: 200, headers: new Headers(), json: async () => ({registration_mode: 'INVITE', invite_required: true, has_admin: true})};
      }
      if (path.endsWith('/api/v1/auth/register')) {
        return {ok: true, status: 201, headers: new Headers(), json: async () => ({token: 'registered-token', user_id: 9, role: 'USER'})};
      }
      if (path.endsWith('/api/v1/media')) return {ok: true, status: 200, headers: new Headers(), json: async () => []};
      if (path.endsWith('/api/v1/tasks/active')) {
        return {ok: true, status: 200, headers: new Headers(), json: async () => ({active_count: 0, recommended_poll_ms: 30000, max_concurrent_sse: 3, tasks: []})};
      }
      throw new Error(`unexpected ${path}`);
    }));
    document.body.innerHTML = '<div id="auth-app"></div>';
    app = createApp(App);
    app.mount('#auth-app');
    await settle();
    expect(document.querySelector('.auth-mode')).not.toBeNull();
    document.querySelectorAll('.auth-mode button')[1].click();
    await settle();
    expect(document.querySelector('input[autocomplete="one-time-code"]')).not.toBeNull();
    const fields = document.querySelectorAll('.auth-form input');
    fields[0].value = 'new-user'; fields[0].dispatchEvent(new Event('input'));
    fields[1].value = 'strong-password'; fields[1].dispatchEvent(new Event('input'));
    fields[2].value = 'Invite User'; fields[2].dispatchEvent(new Event('input'));
    fields[3].value = 'invite-code'; fields[3].dispatchEvent(new Event('input'));
    document.querySelector('.auth-form').dispatchEvent(new Event('submit'));
    await settle();
    expect(sessionStorage.getItem('pf_token')).toBe('registered-token');
    const registration = calls.find(call => call.path.endsWith('/api/v1/auth/register'));
    expect(JSON.parse(registration.options.body)).toMatchObject({username: 'new-user', display_name: 'Invite User', invite_code: 'invite-code'});
  });

  test('logout() clears pf_chunk_upload_session, pf_url_imports, and pf_watch_pending_undo from sessionStorage', async () => {
    sessionStorage.setItem('pf_token', 'tok-user-a');
    sessionStorage.setItem('pf_media', 'media-a');
    sessionStorage.setItem('pf_task', 'task-a');
    sessionStorage.setItem(CHUNK_SESSION_KEY, JSON.stringify({ upload_id: 'up-a', status: 'OPEN' }));
    sessionStorage.setItem(URL_IMPORTS_SESSION_KEY, JSON.stringify([{ id: 'imp-a', title: 'private' }]));
    sessionStorage.setItem(WATCH_UNDO_STORAGE_KEY, JSON.stringify({ batch_key: 'bk-a', undo_expires_at: new Date(Date.now() + 9000).toISOString() }));

    vi.stubGlobal('fetch', vi.fn(async url => {
      const path = String(url);
      if (path.endsWith('/api/v1/media')) return { ok: true, status: 200, headers: new Headers(), json: async () => [] };
      if (path.endsWith('/api/v1/tasks/active')) {
        return {
          ok: true,
          status: 200,
          headers: new Headers(),
          json: async () => ({ active_count: 0, recommended_poll_ms: 30000, max_concurrent_sse: 3, tasks: [] }),
        };
      }
      throw new Error(`unexpected ${path}`);
    }));

    document.body.innerHTML = '<div id="logout-app"></div>';
    window.history.replaceState({}, '', '/workbench');
    app = createApp(App);
    app.mount('#logout-app');
    await settle();

    document.querySelector('.pf-ui-avatar-btn').click();
    await settle();
    const logoutBtn = [...document.querySelectorAll('.pf-ui-account-menu button')].find(btn => btn.textContent.includes('退出'));
    expect(logoutBtn).not.toBeNull();
    logoutBtn.click();
    await settle();
    const logoutCall = vi.mocked(fetch).mock.calls.find(([url]) => String(url).endsWith('/api/v1/auth/logout'));
    expect(logoutCall?.[1]).toMatchObject({method: 'POST', keepalive: true});

    expect(sessionStorage.getItem('pf_token')).toBeNull();
    expect(sessionStorage.getItem('pf_media')).toBeNull();
    expect(sessionStorage.getItem('pf_task')).toBeNull();
    expect(sessionStorage.getItem(CHUNK_SESSION_KEY)).toBeNull();
    expect(sessionStorage.getItem(URL_IMPORTS_SESSION_KEY)).toBeNull();
    expect(sessionStorage.getItem(WATCH_UNDO_STORAGE_KEY)).toBeNull();
  });

  test('TaskOverview detachTask posts /tasks/{id}/detach and marks task detached', async () => {
    const fetchMock = vi.fn(async (url, options = {}) => {
      const path = String(url);
      if (path.endsWith('/api/v1/tasks/t-asr/detach') && options.method === 'POST') {
        return {
          ok: true,
          status: 200,
          json: async () => ({ task_id: 't-asr', operation: 'VIDEO_ASR', status: 'RUNNING', detached: true }),
          text: async () => '{}',
        };
      }
      throw new Error(`unexpected ${path}`);
    });
    vi.stubGlobal('fetch', fetchMock);

    const controller = createTaskOverviewController({
      getToken: () => 'tok-detach',
      isDemo: () => false,
      fetchSnapshot: async () => ({
        active_count: 1,
        recommended_poll_ms: 15000,
        max_concurrent_sse: 3,
        tasks: [{ task_id: 't-asr', operation: 'VIDEO_ASR', status: 'RUNNING', detached: false }],
      }),
    });
    await controller.refresh({ silent: false });
    expect(controller.tasks.value[0].detached).toBe(false);

    await controller.detachTask('t-asr');
    expect(fetchMock).toHaveBeenCalledWith('/api/v1/tasks/t-asr/detach', expect.objectContaining({ method: 'POST' }));
    expect(controller.tasks.value[0].detached).toBe(true);
    controller.stop();
  });
});

describe('Cross-tab storage preference & theme synchronization', () => {
  test('syncs theme and prefs across tabs via window storage event and unregisters cleanly', () => {
    const controller = createThemeController({
      document,
      window,
      storage: localStorage,
      matchMedia: () => ({ matches: false, addEventListener: vi.fn(), removeEventListener: vi.fn() }),
    });
    const seenTheme = vi.fn();
    controller.subscribe(seenTheme);

    const seenPrefs = vi.fn();
    const stopPrefs = subscribePrefs(seenPrefs);
    const stopStorage = listenStorageSync({ window, storage: localStorage });

    expect(document.documentElement.getAttribute('data-theme')).toBe('light');

    // Simulate another browser tab updating pf-prefs to dark + forceReducedMotion
    const payload = JSON.stringify({
      schemaVersion: SCHEMA_VERSION,
      theme: 'dark',
      danmakuEnabled: false,
      forceReducedMotion: true,
    });
    const storageEvent = Object.assign(new Event('storage'), {
      key: PREF_KEY,
      newValue: payload,
    });
    window.dispatchEvent(storageEvent);

    expect(document.documentElement.getAttribute('data-theme')).toBe('dark');
    expect(seenTheme).toHaveBeenLastCalledWith({ preference: 'dark', resolved: 'dark' });
    expect(seenPrefs).toHaveBeenLastCalledWith(expect.objectContaining({
      theme: 'dark',
      danmakuEnabled: false,
      forceReducedMotion: true,
    }));

    // Cleanup removes listeners so subsequent storage events are ignored
    controller.destroy();
    stopStorage();
    stopPrefs();

    const lightPayload = JSON.stringify({ schemaVersion: SCHEMA_VERSION, theme: 'light' });
    window.dispatchEvent(Object.assign(new Event('storage'), { key: PREF_KEY, newValue: lightPayload }));
    expect(document.documentElement.getAttribute('data-theme')).toBe('dark');
  });
});
