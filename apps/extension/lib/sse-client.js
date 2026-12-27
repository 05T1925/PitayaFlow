/*
 * PitayaFlow 浏览器扩展 SSE 分块解析器与错峰重连退避客户端。
 * 退避、Retry-After 解析、0–25% 抖动与离线暂停语义与 Web 端 `apps/web/src/lib/sse-retry.js` 完全对齐。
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
 * 计算单次 SSE 重连延迟（毫秒）：
 * - 优先以 `Retry-After` 与指数退避较大值为下限；
 * - 叠加 `[0, jitterRatio]`（默认 0–25%）正向随机抖动以实现错峰重连。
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

function createAbortError() {
  const err = new Error('aborted');
  err.name = 'AbortError';
  return err;
}

/**
 * 离线暂停等待器：若 `navigator.onLine === false`，挂起直到收到 `online` 事件；
 * 收到 AbortSignal 立即清理监听并抛出 AbortError。
 */
export function waitForOnline({ signal, win = globalThis.window ?? globalThis, nav = globalThis.navigator } = {}) {
  if (signal?.aborted) {
    return Promise.reject(createAbortError());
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
      reject(createAbortError());
    };
    win.addEventListener('online', onOnline, { once: true });
    signal?.addEventListener?.('abort', onAbort, { once: true });
  });
}

function abortableSleep(ms, signal, setTimer = setTimeout, clearTimer = clearTimeout) {
  if (signal?.aborted) {
    return Promise.reject(createAbortError());
  }
  return new Promise((resolve, reject) => {
    const onAbort = () => {
      clearTimer(timerId);
      reject(createAbortError());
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
  const win = defaults.win ?? globalThis.window ?? globalThis;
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

/**
 * 流式 SSE 帧解析器，兼容任意分块切分（含多字节 UTF-8、CRLF/LF、多行 data:、注释行与 retry:）。
 * @param {(frame: { id: string|null, event: string, data: string, json: any, retryMs: number|null }) => void} onFrame
 */
export function createSseParser(onFrame) {
  const decoder = new TextDecoder('utf-8');
  let buffer = '';

  function dispatchBlock(block) {
    if (!block) return;
    const lines = block.split(/\r?\n/);
    let id = null;
    let event = 'message';
    let retryMs = null;
    const dataLines = [];

    for (const rawLine of lines) {
      if (!rawLine || rawLine.startsWith(':')) continue;
      const colonIdx = rawLine.indexOf(':');
      const field = colonIdx === -1 ? rawLine : rawLine.slice(0, colonIdx);
      let value = colonIdx === -1 ? '' : rawLine.slice(colonIdx + 1);
      if (value.startsWith(' ')) value = value.slice(1);

      if (field === 'data') {
        dataLines.push(value);
      } else if (field === 'event') {
        event = value || 'message';
      } else if (field === 'id' && !value.includes('\0')) {
        id = value;
      } else if (field === 'retry' && /^\d+$/.test(value)) {
        retryMs = Number(value);
      }
    }

    if (dataLines.length === 0 && id === null && retryMs === null) return;
    const data = dataLines.join('\n');
    let json = null;
    if (data) {
      try {
        json = JSON.parse(data);
      } catch {
        json = null;
      }
    }
    onFrame({ id, event, data, json, retryMs });
  }

  return {
    /** @param {Uint8Array|string} chunk */
    feed(chunk) {
      if (typeof chunk === 'string') {
        buffer += chunk;
      } else if (chunk instanceof Uint8Array) {
        buffer += decoder.decode(chunk, { stream: true });
      }
      const blocks = buffer.split(/\r?\n\r?\n/);
      buffer = blocks.pop() ?? '';
      for (const block of blocks) {
        dispatchBlock(block);
      }
    },
    flush() {
      buffer += decoder.decode();
      if (buffer.trim()) {
        dispatchBlock(buffer);
      }
      buffer = '';
    },
  };
}

/** 判断 HTTP 状态码是否可自愈重试（网络错误、408、429、5xx）。 */
export function isRetryableSseStatus(status) {
  if (status === undefined || status === null) return true;
  return status === 408 || status === 429 || status >= 500;
}

/**
 * 建立带断网暂停、Retry-After 错峰退避与游标续读的 SSE 客户端连接。
 *
 * @param {object} options
 * @param {(cursor: number) => string} options.buildUrl 根据当前事件游标构造 SSE URL
 * @param {() => string} [options.getToken] Bearer Token 提供器
 * @param {AbortSignal} [options.signal] 外部取消信号
 * @param {number} [options.initialCursor] 初始游标，默认 0
 * @param {typeof fetch} [options.fetchImpl] 可注入测试用 fetch
 * @param {object} [options.backoffOptions] 透传给 createSseBackoffController
 * @param {(state: string, meta?: object) => void} [options.onState] 状态变更回调
 * @param {(event: object, frame: object) => void} [options.onEvent] 收到有序业务事件时回调
 * @param {(payload: object) => void} [options.onTerminal] 收到 terminal 终态帧时回调
 * @param {(err: Error) => void} [options.onUnauthorized] 401 鉴权失败回调
 * @param {(err: Error) => void} [options.onError] 非致命或致命错误通知
 * @returns {Promise<'terminal'|'unauthorized'|'refused'|'stopped'>}
 */
export async function connectSseStream({
  buildUrl,
  getToken = () => '',
  signal,
  initialCursor = 0,
  fetchImpl = globalThis.fetch,
  backoffOptions = {},
  onState = () => {},
  onEvent = () => {},
  onTerminal = () => {},
  onUnauthorized = () => {},
  onError = () => {},
}) {
  const backoff = createSseBackoffController(backoffOptions);
  let cursor = Math.max(0, Number(initialCursor) || 0);
  let failures = 0;

  while (!signal?.aborted) {
    let retryAfter = null;
    try {
      if (!isOnline(backoffOptions.nav)) {
        onState('offline', { cursor });
        await waitForOnline({ signal, win: backoffOptions.win, nav: backoffOptions.nav });
      }
      if (signal?.aborted) return 'stopped';

      onState('connecting', { cursor, attempt: failures });
      const headers = { Accept: 'text/event-stream' };
      const token = getToken();
      if (token) headers.Authorization = `Bearer ${token}`;
      if (cursor > 0) headers['Last-Event-ID'] = String(cursor);

      const response = await fetchImpl(buildUrl(cursor), {
        method: 'GET',
        headers,
        signal,
      });

      if (signal?.aborted) return 'stopped';
      if (response.status === 401) {
        const err = new Error('登录状态已失效，请重新登录');
        err.status = 401;
        onState('unauthorized', { status: 401 });
        onUnauthorized(err);
        return 'unauthorized';
      }
      if (!response.ok || !response.body) {
        retryAfter = response.headers?.get?.('Retry-After') ?? null;
        const err = new Error(`SSE 连接失败（HTTP ${response.status}）`);
        err.status = response.status;
        err.retryAfter = retryAfter;
        throw err;
      }

      failures = 0;
      onState('open', { cursor });

      let terminalPayload = null;
      const parser = createSseParser(frame => {
        const payload = frame.json;
        if (!payload || typeof payload !== 'object') {
          if (frame.id && /^\d+$/.test(frame.id)) {
            cursor = Math.max(cursor, Number(frame.id));
          }
          return;
        }
        if (frame.event === 'terminal' || (payload.status && !payload.seq)) {
          terminalPayload = payload;
          return;
        }
        if (typeof payload.seq === 'number') {
          if (payload.seq <= cursor) return;
          cursor = payload.seq;
          onEvent(payload, frame);
        } else {
          if (frame.id && /^\d+$/.test(frame.id)) {
            cursor = Math.max(cursor, Number(frame.id));
          }
          onEvent(payload, frame);
        }
      });

      const reader = response.body.getReader();
      try {
        while (!signal?.aborted) {
          const { value, done } = await reader.read();
          if (done) break;
          if (value) parser.feed(value);
          if (terminalPayload) {
            onState('terminal', { cursor, payload: terminalPayload });
            onTerminal(terminalPayload);
            return 'terminal';
          }
        }
        parser.flush();
        if (terminalPayload) {
          onState('terminal', { cursor, payload: terminalPayload });
          onTerminal(terminalPayload);
          return 'terminal';
        }
      } finally {
        try {
          await reader.cancel();
        } catch {
          // 流已关闭或中止时忽略释放异常
        }
      }
    } catch (err) {
      if (signal?.aborted || err?.name === 'AbortError') {
        onState('stopped', { cursor });
        return 'stopped';
      }
      if (err?.status === 401) {
        onState('unauthorized', { status: 401 });
        onUnauthorized(err);
        return 'unauthorized';
      }
      retryAfter = err?.retryAfter ?? retryAfter;
      onError(err);
      if (!isRetryableSseStatus(err?.status)) {
        onState('refused', { status: err?.status, message: err?.message });
        return 'refused';
      }
    }

    if (signal?.aborted) return 'stopped';
    const attempt = failures;
    failures += 1;
    try {
      const nextDelayMs = backoff.nextDelay(attempt, retryAfter);
      onState(isOnline(backoffOptions.nav) ? 'retrying' : 'offline', {
        cursor,
        attempt,
        delayMs: nextDelayMs,
        retryAfter,
      });
      await backoff.waitBeforeRetry({ attempt, retryAfter, signal });
    } catch (err) {
      if (signal?.aborted || err?.name === 'AbortError') {
        onState('stopped', { cursor });
        return 'stopped';
      }
      throw err;
    }
  }

  onState('stopped', { cursor });
  return 'stopped';
}
