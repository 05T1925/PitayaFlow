/*
 * 纯函数 SSE 错峰退避计算器与离线暂停控制器（Web 与浏览器扩展共享）。
 * - 指数退避 + 可配置上限；
 * - 严格遵守服务端 Retry-After（秒数或 HTTP-date），在其基础上叠加 0..25% 随机抖动以错峰；
 * - 当 navigator.onLine === false 时暂停重试，等待 window `online` 事件恢复（支持 AbortSignal 取消）。
 */

export const DEFAULT_SSE_BASE_MS = 1000;
export const DEFAULT_SSE_CAP_MS = 30_000;
export const DEFAULT_SSE_JITTER_RATIO = 0.25;

/**
 * 解析 HTTP `Retry-After` 响应头，支持非负秒数或 HTTP-date；无效值返回 null。
 * @param {string|number|null|undefined} headerValue
 * @param {number} [nowMs]
 * @returns {number|null}
 */
export function parseRetryAfterMs(headerValue, nowMs = Date.now()) {
  if (headerValue === null || headerValue === undefined) return null;
  if (typeof headerValue === 'number') {
    if (!Number.isFinite(headerValue) || headerValue < 0) return null;
    return Math.round(headerValue * 1000);
  }
  const trimmed = String(headerValue).trim();
  if (!trimmed) return null;
  if (/^\d+(?:\.\d+)?$/.test(trimmed)) {
    const seconds = Number(trimmed);
    return Number.isFinite(seconds) && seconds >= 0 ? Math.round(seconds * 1000) : null;
  }
  const targetMs = Date.parse(trimmed);
  if (!Number.isFinite(targetMs)) return null;
  return Math.max(0, targetMs - nowMs);
}

/**
 * 计算单次 SSE 重连延迟（毫秒）。
 * 若提供 Retry-After，确保结果不早于 Retry-After 且叠加 [0, jitterRatio] 正向抖动；
 * 否则使用指数退避（baseMs * 2^attempt，封顶 capMs）叠加 [0, jitterRatio] 正向抖动。
 */
export function computeSseRetryDelay(options = {}) {
  const attempt = Math.max(0, Math.floor(Number(options.attempt) || 0));
  const baseMs = Math.max(100, Number(options.baseMs) || DEFAULT_SSE_BASE_MS);
  const capMs = Math.max(baseMs, Number(options.capMs) || DEFAULT_SSE_CAP_MS);
  const jitterRatio = Number.isFinite(options.jitterRatio)
    ? Math.max(0, Math.min(1, options.jitterRatio))
    : DEFAULT_SSE_JITTER_RATIO;
  const random = typeof options.random === 'function' ? options.random : Math.random;
  const nowMs = Number.isFinite(options.nowMs) ? options.nowMs : Date.now();

  const exponentialMs = Math.min(capMs, baseMs * (2 ** Math.min(attempt, 16)));
  const retryAfterMs = parseRetryAfterMs(options.retryAfter, nowMs);
  const floorMs = retryAfterMs !== null ? Math.max(retryAfterMs, exponentialMs) : exponentialMs;
  const sample = Math.max(0, Math.min(1, Number(random()) || 0));
  const jitterMs = Math.round(floorMs * jitterRatio * sample);
  return floorMs + jitterMs;
}

/** 检测当前网络是否在线；缺少 navigator 时保守视为在线。 */
export function isOnline(nav = globalThis.navigator) {
  return nav?.onLine !== false;
}

/**
 * 离线暂停等待器：若当前离线（navigator.onLine === false），挂起至 `online` 事件触发。
 * 收到 AbortSignal 中止时立即移除监听并拒绝 AbortError。
 */
export function waitForOnline({ signal, win = globalThis.window, nav = globalThis.navigator } = {}) {
  if (signal?.aborted) {
    const err = new Error('aborted');
    err.name = 'AbortError';
    return Promise.reject(err);
  }
  if (isOnline(nav) || !win?.addEventListener) return Promise.resolve();

  return new Promise((resolve, reject) => {
    const cleanup = () => {
      win.removeEventListener('online', onOnline);
      signal?.removeEventListener?.('abort', onAbort);
    };
    const onOnline = () => {
      cleanup();
      resolve();
    };
    const onAbort = () => {
      cleanup();
      const err = new Error('aborted');
      err.name = 'AbortError';
      reject(err);
    };
    win.addEventListener('online', onOnline, { once: true });
    signal?.addEventListener?.('abort', onAbort, { once: true });
  });
}

/** 可中止的延时器。 */
function abortableSleep(ms, signal, setTimer = setTimeout, clearTimer = clearTimeout) {
  if (signal?.aborted) {
    const err = new Error('aborted');
    err.name = 'AbortError';
    return Promise.reject(err);
  }
  return new Promise((resolve, reject) => {
    const onAbort = () => {
      clearTimer(timerId);
      const err = new Error('aborted');
      err.name = 'AbortError';
      reject(err);
    };
    const timerId = setTimer(() => {
      signal?.removeEventListener?.('abort', onAbort);
      resolve();
    }, ms);
    signal?.addEventListener?.('abort', onAbort, { once: true });
  });
}

/**
 * 创建带离线暂停与错峰退避的 SSE 重连控制器。
 */
export function createSseBackoffController(defaults = {}) {
  const win = defaults.win ?? globalThis.window;
  const nav = defaults.nav ?? globalThis.navigator;
  const random = defaults.random ?? Math.random;
  const sleep = defaults.sleep ?? ((ms, signal) => abortableSleep(ms, signal));

  return {
    nextDelay(attempt, retryAfter = null) {
      return computeSseRetryDelay({
        attempt,
        retryAfter,
        baseMs: defaults.baseMs,
        capMs: defaults.capMs,
        jitterRatio: defaults.jitterRatio,
        random,
      });
    },
    async waitBeforeRetry({ attempt = 0, retryAfter = null, signal } = {}) {
      if (!isOnline(nav)) {
        await waitForOnline({ signal, win, nav });
      }
      const delayMs = this.nextDelay(attempt, retryAfter);
      await sleep(delayMs, signal);
      return delayMs;
    },
  };
}
