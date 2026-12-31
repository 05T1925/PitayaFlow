/*
 * 跨页任务快照与优先队列。分区只表示候选顺序，实际转写订阅由单场页维护。
 */
import {computed, ref} from 'vue';
import {apiJson} from '../shared/apiClient.js';
import {computeSseRetryDelay, isOnline} from '../../lib/sse-retry.js';

export const MAX_CONCURRENT_SSE = 3;
export const DEFAULT_POLL_MS = 15_000;
let demoTasksPromise;
async function demoTasks() {
  demoTasksPromise ||= import('../demo/demoManifest.js').then(module => module.DEMO_ACTIVE_TASKS);
  return structuredClone(await demoTasksPromise);
}

export function isTaskActive(task) {
  const status = String(task?.status || '').toUpperCase();
  return status === 'QUEUED' || status === 'RUNNING';
}

/**
 * 纯函数并发分区器：将活跃任务拆分为最多 `maxConcurrent` 条实时 SSE 通道与其余停放任务（走快照轮询）。
 * 当前聚焦的任务（focusedTaskId）优先占据 SSE 槽位。
 */
export function partitionSseSubscriptions(tasks, focusedTaskId = null, maxConcurrent = MAX_CONCURRENT_SSE) {
  const limit = Math.max(1, Number(maxConcurrent) || MAX_CONCURRENT_SSE);
  const active = (Array.isArray(tasks) ? tasks : []).filter(isTaskActive);
  const prioritized = [];
  if (focusedTaskId) {
    const focused = active.find(item => item.task_id === focusedTaskId);
    if (focused) prioritized.push(focused);
  }
  for (const item of active) {
    if (!prioritized.some(existing => existing.task_id === item.task_id)) {
      prioritized.push(item);
    }
  }
  const live = prioritized.slice(0, limit);
  const parked = prioritized.slice(limit);
  return {
    liveIds: live.map(item => item.task_id),
    parkedIds: parked.map(item => item.task_id),
    liveTasks: live,
    parkedTasks: parked,
  };
}

export function createTaskOverviewController(options = {}) {
  const getToken = options.getToken ?? (() => '');
  const isDemo = options.isDemo ?? (() => false);
  const win = options.window ?? globalThis.window;
  const doc = options.document ?? globalThis.document;
  const nav = options.navigator ?? globalThis.navigator;
  const fetchSnapshot = options.fetchSnapshot ?? (async token => apiJson('/tasks/active', { token }));

  const tasks = ref([]);
  const activeCount = ref(0);
  const recommendedPollMs = ref(DEFAULT_POLL_MS);
  const maxConcurrentSse = ref(MAX_CONCURRENT_SSE);
  const focusedTaskId = ref(null);
  const loading = ref(false);
  const offline = ref(!isOnline(nav));
  const lastUpdatedAt = ref(null);
  const lastError = ref('');

  let pollTimer = null;
  let started = false;
  let generation = 0;
  let requestId = 0;
  let failureCount = 0;

  const partition = computed(() =>
    partitionSseSubscriptions(tasks.value, focusedTaskId.value, maxConcurrentSse.value),
  );
  const liveSseIds = computed(() => partition.value.liveIds);
  const parkedTaskIds = computed(() => partition.value.parkedIds);

  function applySnapshot(data) {
    const list = Array.isArray(data?.tasks) ? data.tasks : [];
    tasks.value = list;
    activeCount.value = Number.isFinite(data?.active_count)
      ? data.active_count
      : list.filter(isTaskActive).length;
    recommendedPollMs.value = Number.isFinite(data?.recommended_poll_ms) && data.recommended_poll_ms >= 3000
      ? data.recommended_poll_ms
      : DEFAULT_POLL_MS;
    maxConcurrentSse.value = Number.isFinite(data?.max_concurrent_sse) && data.max_concurrent_sse >= 1
      ? data.max_concurrent_sse
      : MAX_CONCURRENT_SSE;
    lastUpdatedAt.value = new Date().toISOString();
    lastError.value = '';
    failureCount = 0;
  }

  function clearTimer() {
    if (pollTimer !== null) {
      clearTimeout(pollTimer);
      pollTimer = null;
    }
  }

  function scheduleNext(customDelayMs = null) {
    clearTimer();
    if (!started || offline.value || doc?.visibilityState === 'hidden') return;
    const delayMs = customDelayMs ?? (doc?.visibilityState === 'hidden'
      ? Math.max((recommendedPollMs.value ?? DEFAULT_POLL_MS) * 2, 30_000)
      : recommendedPollMs.value ?? DEFAULT_POLL_MS);
    pollTimer = setTimeout(() => {
      void refresh({ silent: true });
    }, delayMs);
  }

  function reset() {
    generation++;
    requestId++;
    clearTimer();
    tasks.value = [];
    focusedTaskId.value = null;
    activeCount.value = 0;
    lastError.value = '';
    lastUpdatedAt.value = null;
    failureCount = 0;
    loading.value = false;
  }

  async function refresh({ silent = true } = {}) {
    const id = ++requestId;
    clearTimer();
    loading.value = false;
    if (isDemo()) {
      applySnapshot(await demoTasks());
      return true;
    }
    const token = getToken();
    if (!token) {
      tasks.value = [];
      activeCount.value = 0;
      clearTimer();
      return false;
    }
    if (!isOnline(nav)) {
      offline.value = true;
      clearTimer();
      return false;
    }
    loading.value = true;
    try {
      const data = await fetchSnapshot(token);
      if (id !== requestId || token !== getToken() || isDemo()) return false;
      applySnapshot(data);
      if (started) scheduleNext();
      return true;
    } catch (err) {
      if (id !== requestId || token !== getToken() || isDemo()) return false;
      failureCount += 1;
      if (!silent) {
        lastError.value = String(err?.message || err);
      }
      if (started && !offline.value) {
        const backoff = computeSseRetryDelay({
          attempt: Math.min(failureCount, 4),
          baseMs: recommendedPollMs.value || DEFAULT_POLL_MS,
          capMs: 60_000,
        });
        scheduleNext(backoff);
      }
      return false;
    } finally {
      if (id === requestId) loading.value = false;
    }
  }

  function focusTask(taskId) {
    focusedTaskId.value = taskId || null;
  }

  async function detachTask(taskId) {
    const scope = generation;
    if (!taskId) return null;
    if (isDemo()) {
      tasks.value = tasks.value.map(item =>
        item.task_id === taskId ? { ...item, detached: true, detached_at: new Date().toISOString() } : item,
      );
      return tasks.value.find(item => item.task_id === taskId) || null;
    }
    const token = getToken();
    if (!token) return null;
    try {
      const updated = await apiJson(`/tasks/${encodeURIComponent(taskId)}/detach`, {
        token,
        method: 'POST',
      });
      if (scope !== generation) return null;
      tasks.value = tasks.value.map(item => (item.task_id === taskId ? { ...item, ...updated, detached: true } : item));
      return updated;
    } catch (err) {
      if (scope !== generation) return null;
      lastError.value = String(err?.message || err);
      return null;
    }
  }

  function onOffline() {
    offline.value = true;
    clearTimer();
  }

  function onOnline() {
    offline.value = false;
    if (started) void refresh({ silent: true });
  }

  function onVisibilityChange() {
    if (doc?.visibilityState === 'hidden') {
      clearTimer();
      return;
    }
    if (started) void refresh({ silent: true });
  }

  function start({ immediate = false } = {}) {
    if (started) return;
    started = true;
    win?.addEventListener?.('offline', onOffline);
    win?.addEventListener?.('online', onOnline);
    doc?.addEventListener?.('visibilitychange', onVisibilityChange);
    if (immediate) {
      void refresh({ silent: true });
    } else if (isDemo()) {
      void demoTasks().then(applySnapshot);
    }
  }

  function stop() {
    started = false;
    reset();
    win?.removeEventListener?.('offline', onOffline);
    win?.removeEventListener?.('online', onOnline);
    doc?.removeEventListener?.('visibilitychange', onVisibilityChange);
  }

  return {
    tasks,
    activeCount,
    recommendedPollMs,
    maxConcurrentSse,
    focusedTaskId,
    liveSseIds,
    parkedTaskIds,
    loading,
    offline,
    lastUpdatedAt,
    lastError,
    reset,
    refresh,
    focusTask,
    detachTask,
    start,
    stop,
    applySnapshot,
  };
}
