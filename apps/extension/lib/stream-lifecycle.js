import {computeSseRetryDelay, isOnline} from './sse-client.js';

export function createStreamLifecycle(options = {}) {
  const win = options.window ?? globalThis.window;
  const doc = options.document ?? globalThis.document;
  const nav = options.navigator ?? globalThis.navigator;
  const state = {desired: Boolean(options.desired), visible: doc?.visibilityState !== 'hidden', online: isOnline(nav), phase: 'idle', cursor: 0, attempt: 0, retryAfter: null};
  let timer = null;
  let resolveReady = null;
  const ready = () => state.desired && state.visible && state.online;
  const notify = () => options.onState?.({...state});
  const clear = () => { if (timer !== null) { clearTimeout(timer); timer = null; } };
  const pause = phase => { clear(); options.onAbort?.(); state.phase = phase; notify(); };
  const resume = () => { if (!ready()) return; resolveReady?.(); resolveReady = null; state.phase = 'connecting'; notify(); options.onResume?.({...state}); };
  const onVisibility = () => { state.visible = doc?.visibilityState !== 'hidden'; if (!state.visible) pause('hidden'); else resume(); };
  const onOffline = () => { state.online = false; pause('offline'); };
  const onOnline = () => { state.online = true; resume(); };
  doc?.addEventListener?.('visibilitychange', onVisibility);
  win?.addEventListener?.('offline', onOffline);
  win?.addEventListener?.('online', onOnline);
  const api = {
    state,
    pause,
    start() {
      const wasDesired = state.desired;
      state.desired = true;
      if (wasDesired) resume();
      else if (ready()) { state.phase = 'connecting'; notify(); }
    },
    stop() { state.desired = false; pause('idle'); },
    waitUntilReady() { return ready() ? Promise.resolve() : new Promise(resolve => { resolveReady = resolve; }); },
    markFailure(retryAfter = null) { state.retryAfter = retryAfter; state.attempt += 1; clear(); if (ready()) timer = setTimeout(resume, computeSseRetryDelay({attempt: state.attempt, retryAfter})); },
    updateCursor(cursor) { state.cursor = Math.max(state.cursor, Number(cursor) || 0); },
    destroy() { api.stop(); doc?.removeEventListener?.('visibilitychange', onVisibility); win?.removeEventListener?.('offline', onOffline); win?.removeEventListener?.('online', onOnline); },
  };
  return api;
}

export const createStreamLifecycleController = createStreamLifecycle;
