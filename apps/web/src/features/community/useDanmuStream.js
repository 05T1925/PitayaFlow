/*
 * 实时弹幕 SSE 订阅与 Demo 模拟流控制器：
 * - 真实态对接 GET /api/v1/community/videos/{videoId}/danmu/stream，解析 `event: connected` 与 `event: danmu_batch`；
 * - 切视频/卸载通过 AbortController 立即中止并清理定时器，零连接泄漏；
 * - 断线复用 lib/sse-retry.js 的错峰退避与离线暂停策略；
 * - Demo 模式绝不发起任何真实网络请求，提供平滑可控的体验模拟弹幕流。
 */
import {onBeforeUnmount, ref} from 'vue';
import {createSseBackoffController} from '../../lib/sse-retry.js';
import {httpError} from '../../lib/http-error.js';
import {createStreamLifecycle} from '../../lib/stream-lifecycle.js';

const QUESTION_RE = /[?？]|(?:请问|怎么|为什么|如何|是否|吗$|呢$|会不会|能不能|是不是)/;

export function isQuestionDanmu(text) {
  return QUESTION_RE.test(String(text ?? '').trim());
}

/**
 * 纯函数解析 SSE 数据块，返回已完整解码的事件数组和剩余未结束缓冲。
 * 支持多行 `data:` 拼接与自定义 `event:` 类型（如 `connected` / `danmu_batch`）。
 */
export function parseSseChunk(chunk, carry = '') {
  const combined = `${carry}${chunk}`;
  const blocks = combined.split(/\r?\n\r?\n/);
  const remainder = blocks.pop() ?? '';
  const events = [];

  for (const rawBlock of blocks) {
    if (!rawBlock.trim()) continue;
    let eventName = 'message';
    const dataLines = [];
    for (const line of rawBlock.split(/\r?\n/)) {
      if (!line || line.startsWith(':')) continue;
      if (line.startsWith('event:')) {
        eventName = line.slice(6).trim() || 'message';
      } else if (line.startsWith('data:')) {
        dataLines.push(line.slice(5).trimStart());
      }
    }
    if (!dataLines.length) continue;
    const rawData = dataLines.join('\n');
    let parsed = rawData;
    try {
      parsed = JSON.parse(rawData);
    } catch {
      // keep raw string when server emits non-JSON heartbeat
    }
    events.push({ event: eventName, data: parsed });
  }
  return { events, remainder };
}

function normalizeDanmu(raw, fallbackIdx = 0) {
  if (!raw || typeof raw !== 'object') return null;
  const text = String(raw.text ?? raw.text_content ?? '').trim();
  if (!text) return null;
  const id = String(raw.danmu_id ?? raw.id ?? `dm-${Date.now()}-${fallbackIdx}`);
  const playbackMs = Number(raw.playback_ms ?? raw.playbackMs ?? 0);
  return {
    danmu_id: id,
    video_id: raw.video_id ?? raw.videoId ?? '',
    source_version: Number(raw.source_version ?? raw.sourceVersion ?? 1),
    playback_ms: Number.isFinite(playbackMs) && playbackMs >= 0 ? Math.round(playbackMs) : 0,
    text,
    color: raw.color || 'white',
    sender_id: raw.sender_id ?? raw.senderId ?? null,
    is_self: Boolean(raw.is_self),
    is_live: Boolean(raw.is_live),
    received_at: raw.received_at || Date.now(),
  };
}

const DEMO_SIMULATED_SUFFIX = [
  { offsetMs: 3_000, text: '这段时间轴引用太好回听了，笔记效率翻倍', color: 'white' },
  { offsetMs: 7_500, text: '关键原声片段和双语字幕对齐很清晰', color: 'amber' },
  { offsetMs: 12_000, text: '划重点！结合下方关键帧条回看非常直观', color: 'pink' },
  { offsetMs: 16_000, text: '已加入本节学习要点，准备整理复盘笔记', color: 'emerald' },
];

/**
 * 独立可控的实时弹幕流控制器（既可用于 Vue 组合式 API，也可在单测中直接驱动）。
 */
export function createDanmuStreamController(options = {}) {
  const fetchFn = (...args) => (options.fetchFn || globalThis.fetch)(...args);
  const backoff = options.backoff || createSseBackoffController({
    baseMs: options.baseMs ?? 1200,
    capMs: options.capMs ?? 20_000,
    jitterRatio: options.jitterRatio ?? 0.25,
    random: options.random,
    sleep: options.sleep,
  });
  const demoIntervalMs = Number(options.demoIntervalMs ?? 5500);

  const items = ref([]);
  const liveQueue = ref([]);
  const status = ref('idle'); // 'idle' | 'connecting' | 'connected' | 'reconnecting' | 'demo' | 'error'
  const subscribers = ref(0);
  const lastError = ref('');

  let activeController = null;
  let activeGeneration = 0;
  let demoTimer = null;
  let demoCursor = 0;
  let demoFinished = false;
  let seenIds = new Set();
  let activeConfig = null;
  const lifecycle = createStreamLifecycle({
    channelName: 'pitayaflow-danmu-stream',
    onAbort: () => {
      stopDemoTimer();
      activeController?.abort?.();
      activeController = null;
    },
    onState: next => {
      if (next.phase === 'hidden' || next.phase === 'offline' || next.phase === 'coordinated') status.value = 'paused';
    },
    onConnect: () => {
      if (!activeConfig || lifecycle.state.phase !== 'connecting') return;
      startActiveConnection();
    },
  });

  function stopDemoTimer() {
    if (demoTimer !== null) {
      clearInterval(demoTimer);
      demoTimer = null;
    }
  }

  function disconnect() {
    activeGeneration += 1;
    activeConfig = null;
    demoCursor = 0;
    demoFinished = false;
    lifecycle.stop();
    stopDemoTimer();
    if (activeController) {
      activeController.abort();
      activeController = null;
    }
    status.value = 'idle';
    subscribers.value = 0;
  }

  function appendItems(rawList, { live = false } = {}) {
    const freshlyAdded = [];
    for (let i = 0; i < (rawList || []).length; i += 1) {
      const normalized = normalizeDanmu(rawList[i], i);
      if (!normalized || seenIds.has(normalized.danmu_id)) continue;
      seenIds.add(normalized.danmu_id);
      const entry = live ? { ...normalized, is_live: true, received_at: Date.now() } : normalized;
      freshlyAdded.push(entry);
    }
    if (!freshlyAdded.length) return [];
    const merged = [...items.value, ...freshlyAdded]
      .sort((a, b) => (a.playback_ms - b.playback_ms) || String(a.danmu_id).localeCompare(String(b.danmu_id)));
    items.value = merged.slice(-400);
    if (live) {
      liveQueue.value = [...liveQueue.value, ...freshlyAdded].slice(-32);
    }
    return freshlyAdded;
  }

  function injectLocal(raw) {
    return appendItems([{ ...raw, is_self: true, is_live: true }], { live: true });
  }

  function handleSseEvent(evt, videoId) {
    if (evt.event === 'connected' && evt.data && typeof evt.data === 'object') {
      status.value = 'connected';
      subscribers.value = Math.max(1, Number(evt.data.subscribers) || 1);
      lastError.value = '';
      return;
    }
    if (evt.event === 'presence' && evt.data && typeof evt.data === 'object') {
      subscribers.value = Math.max(1, Number(evt.data.subscribers) || 1);
      return;
    }
    if (evt.event === 'danmu_batch' && evt.data && typeof evt.data === 'object') {
      const batchItems = Array.isArray(evt.data.items) ? evt.data.items : [];
      const tagged = batchItems.map(item => ({
        ...item,
        video_id: item.video_id || evt.data.video_id || videoId,
      }));
      appendItems(tagged, { live: true });
    }
  }

  async function runRealStream({ videoId, token, generation, controller }) {
    let attempt = 0;
    const isCurrent = () => generation === activeGeneration && !controller.signal.aborted;

    while (isCurrent()) {
      status.value = attempt === 0 ? 'connecting' : 'reconnecting';
      let retryAfter = null;
      try {
        const headers = { Accept: 'text/event-stream' };
        if (token) headers.Authorization = `Bearer ${token}`;
        const response = await fetchFn(`/api/v1/community/videos/${encodeURIComponent(videoId)}/danmu/stream`, {
          method: 'GET',
          headers,
          signal: controller.signal,
          cache: 'no-store',
        });
        if (!isCurrent()) return;
        if (!response?.ok) {
          retryAfter = response?.headers?.get?.('Retry-After') ?? null;
          const failure = await httpError(response);
          if ([401, 403, 404].includes(failure.status)) {
            status.value = 'error';
            lastError.value = String(failure.message || failure);
            return;
          }
          throw failure;
        }
        // Minimal test mocks without a streaming body exit cleanly instead of busy-looping.
        if (!response.body || typeof response.body.getReader !== 'function') {
          status.value = 'idle';
          return;
        }
        status.value = 'connected';
        attempt = 0;
        lastError.value = '';
        const reader = response.body.getReader();
        const decoder = new TextDecoder();
        let carry = '';
        try {
          while (isCurrent()) {
            const { value, done } = await reader.read();
            if (done) break;
            const text = typeof value === 'string' ? value : decoder.decode(value, { stream: true });
            const parsed = parseSseChunk(text, carry);
            carry = parsed.remainder;
            for (const evt of parsed.events) {
              if (!isCurrent()) break;
              handleSseEvent(evt, videoId);
            }
          }
        } finally {
          reader.cancel?.().catch(() => {});
        }
      } catch (err) {
        if (!isCurrent() || err?.name === 'AbortError') return;
        lastError.value = String(err?.message || err);
        if ([401, 403, 404].includes(err?.status)) {
          status.value = 'error';
          return;
        }
      }
      if (!isCurrent()) return;
      status.value = 'reconnecting';
      try {
        await backoff.waitBeforeRetry({ attempt: attempt++, retryAfter, signal: controller.signal });
      } catch {
        return;
      }
    }
  }

  function startDemoTimer(config) {
    status.value = 'demo';
    subscribers.value = 18;
    const generation = activeGeneration;
    // When catalog-driven authentic seed items already exist for this video, keep them pure
    // without injecting generic cross-video template danmaku or out-of-range timestamps.
    if (config.hasSeedItems || demoIntervalMs <= 0 || demoFinished) return;
    demoTimer = setInterval(() => {
      if (generation !== activeGeneration) { stopDemoTimer(); return; }
      if (!lifecycle.state.visible || !lifecycle.state.online) return;
      const tpl = DEMO_SIMULATED_SUFFIX[demoCursor % DEMO_SIMULATED_SUFFIX.length];
      demoCursor += 1;
      const nowMs = Math.max(0, Math.round(Number(config.getPlaybackMs()) || 0));
      appendItems([{
        danmu_id: `dm-demo-live-${config.videoId}-${demoCursor}`,
        video_id: config.videoId,
        source_version: config.sourceVersion,
        playback_ms: nowMs > 0 ? nowMs : tpl.offsetMs,
        text: tpl.text,
        color: tpl.color,
      }], {live: true});
      if (demoCursor >= DEMO_SIMULATED_SUFFIX.length) {
        demoFinished = true;
        stopDemoTimer();
      }
    }, demoIntervalMs);
  }

  function startActiveConnection() {
    if (!activeConfig || activeController || !lifecycle.state.visible || !lifecycle.state.online) return;
    if (activeConfig.demoMode || !activeConfig.isReal) {
      startDemoTimer(activeConfig);
      return;
    }
    const controller = new AbortController();
    activeController = controller;
    lifecycle.setAbort(() => controller.abort());
    void runRealStream({videoId: activeConfig.videoId, token: activeConfig.token, generation: activeGeneration, controller});
  }

  function connect({ videoId, sourceVersion = 1, token = '', demoMode = false, isReal = true, seedItems = [], getPlaybackMs = () => 0 } = {}) {
    disconnect();
    seenIds = new Set();
    items.value = [];
    liveQueue.value = [];
    lastError.value = '';
    if (!videoId) return;
    const hasSeedItems = Array.isArray(seedItems) && seedItems.length > 0;
    activeConfig = {videoId, sourceVersion, token, demoMode, isReal, getPlaybackMs, hasSeedItems};

    if (hasSeedItems) {
      appendItems(seedItems, { live: false });
    }

    if (demoMode || !isReal) {
      lifecycle.start();
      return;
    }
    lifecycle.start();
  }

  return {
    items,
    liveQueue,
    status,
    subscribers,
    lastError,
    connect,
    disconnect,
    appendItems,
    injectLocal,
    lifecycle,
  };
}

export function useDanmuStream(options = {}) {
  const controller = createDanmuStreamController(options);
  onBeforeUnmount(() => controller.disconnect());
  return controller;
}
