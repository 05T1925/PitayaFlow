import {computeSseRetryDelay, isOnline} from './sse-retry.js';

function createAbortError() {
  const error = new Error('stream lifecycle paused');
  error.name = 'AbortError';
  return error;
}

/**
 * Coordinates SSE and polling work with page visibility, network state and
 * sibling tabs. The controller is deliberately framework-neutral.
 */
export function createStreamLifecycle(options = {}) {
  const win = options.window ?? globalThis.window;
  const doc = options.document ?? globalThis.document;
  const nav = options.navigator ?? globalThis.navigator;
  const channelName = options.channelName || 'pitayaflow-stream-lifecycle';
  const state = {
    desired: Boolean(options.desired),
    visible: doc?.visibilityState !== 'hidden',
    online: isOnline(nav),
    phase: 'idle',
    cursor: Math.max(0, Number(options.cursor) || 0),
    attempt: 0,
    retryAfter: null,
  };
  const listeners = new Set();
  let timer = null;
  let activeAbort = null;
  let channel = null;
  let resumeResolve = null;
  let destroyed = false;
  const sourceId = options.sourceId || Math.random().toString(36).slice(2);

  const notify = () => {
    for (const listener of listeners) listener({...state});
    options.onState?.({...state});
  };
  const clearTimer = () => {
    if (timer !== null) {
      clearTimeout(timer);
      timer = null;
    }
  };
  const ready = () => state.desired && state.visible && state.online && !destroyed;
  const abortActive = () => {
    activeAbort?.();
    activeAbort = null;
    options.onAbort?.();
  };
  const broadcast = (type) => {
    try { channel?.postMessage?.({type, source: sourceId}); } catch { /* unsupported channel */ }
  };
  const waitUntilReady = () => {
    if (ready()) return Promise.resolve();
    return new Promise(resolve => { resumeResolve = resolve; });
  };
  const wake = () => {
    const resolve = resumeResolve;
    resumeResolve = null;
    resolve?.();
  };
  const schedule = (retryAfter = state.retryAfter) => {
    clearTimer();
    if (!ready()) return;
    // A visibility or network recovery with an explicit zero Retry-After is a
    // fresh connection opportunity. Reconnect immediately before normal
    // failures resume exponential backoff and jitter.
    const delay = retryAfter === 0 && state.attempt === 0
      ? 0
      : computeSseRetryDelay({
        attempt: state.attempt,
        retryAfter,
        baseMs: options.baseMs,
        capMs: options.capMs,
        jitterRatio: options.jitterRatio ?? 0.25,
        random: options.random,
      });
    state.retryAfter = retryAfter ?? null;
    state.phase = delay > 0 ? 'waiting' : 'connecting';
    notify();
    if (delay === 0) {
      broadcast('connecting');
      options.onConnect?.({signal: {aborted: false}, state: {...state}, setAbort: fn => { activeAbort = fn; }});
      return;
    }
    timer = setTimeout(() => {
      timer = null;
      if (!ready()) return;
      broadcast('connecting');
      state.phase = 'connecting';
      notify();
      options.onConnect?.({signal: {aborted: false}, state: {...state}, setAbort: fn => { activeAbort = fn; }});
    }, delay);
  };
  const pause = (phase = 'paused') => {
    clearTimer();
    abortActive();
    state.phase = phase;
    notify();
  };
  const onVisibility = () => {
    state.visible = doc?.visibilityState !== 'hidden';
    if (!state.visible) { pause('hidden'); return; }
    if (ready()) { state.attempt = 0; wake(); schedule(0); }
  };
  const onOffline = () => { state.online = false; pause('offline'); };
  const onOnline = () => {
    state.online = true;
    if (ready()) { state.attempt = 0; wake(); schedule(0); }
  };
  const onBroadcast = event => {
    if (event?.data?.source === sourceId) return;
    if (event?.data?.type !== 'connecting' || state.phase !== 'connecting') return;
    // Keep one tab's connection and defer the other by a normal backoff window.
    // Stable IDs make simultaneous resumes converge instead of repeatedly
    // cancelling each other.
    if (String(sourceId) < String(event.data.source || '')) return;
    pause('coordinated');
    state.attempt += 1;
    schedule();
  };

  doc?.addEventListener?.('visibilitychange', onVisibility);
  win?.addEventListener?.('offline', onOffline);
  win?.addEventListener?.('online', onOnline);
  const ChannelCtor = globalThis.BroadcastChannel;
  if (typeof ChannelCtor === 'function') {
    try { channel = new ChannelCtor(channelName); channel.addEventListener('message', onBroadcast); } catch { channel = null; }
  }

  const controller = {
    state,
    subscribe(listener) { listeners.add(listener); return () => listeners.delete(listener); },
    start() {
      state.desired = true;
      if (ready()) {
        broadcast('connecting');
        state.phase = 'connecting';
        notify();
        options.onConnect?.({signal: {aborted: false}, state: {...state}, setAbort: fn => { activeAbort = fn; }});
      } else notify();
    },
    stop() { state.desired = false; clearTimer(); abortActive(); state.phase = 'idle'; wake(); notify(); },
    pause,
    schedule,
    waitUntilReady,
    updateCursor(cursor) { if (Number.isFinite(Number(cursor))) state.cursor = Math.max(state.cursor, Number(cursor)); },
    setRetryAfter(value) { state.retryAfter = value ?? null; },
    markConnected(cursor = state.cursor) { controller.updateCursor(cursor); state.phase = 'connected'; state.attempt = 0; notify(); },
    markFailure(retryAfter = null) { state.attempt += 1; state.retryAfter = retryAfter; schedule(retryAfter); },
    setAbort(fn) { activeAbort = typeof fn === 'function' ? fn : null; },
    destroy() { if (destroyed) return; destroyed = true; controller.stop(); doc?.removeEventListener?.('visibilitychange', onVisibility); win?.removeEventListener?.('offline', onOffline); win?.removeEventListener?.('online', onOnline); channel?.removeEventListener?.('message', onBroadcast); channel?.close?.(); channel = null; listeners.clear(); },
    createAbortError,
  };
  if (state.desired) controller.start();
  return controller;
}

export const createStreamLifecycleController = createStreamLifecycle;
