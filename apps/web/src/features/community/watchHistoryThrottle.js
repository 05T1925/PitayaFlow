/*
 * 学习观看进度 15 秒节流上报器（对接 PUT /api/v1/community/history/{videoId}）。
 * 常规播放每 intervalMs（默认 15000ms）最多发送一次；视频播完（completed=true）或切换时立即 flush。
 */

export const WATCH_HISTORY_THROTTLE_MS = 15_000;

export function createWatchHistoryReporter({
  send,
  intervalMs = WATCH_HISTORY_THROTTLE_MS,
  now = () => Date.now(),
} = {}) {
  let lastSentAt = -Infinity;
  let lastVideoId = null;
  let pending = null;

  async function report(videoId, { positionMs, durationMs, completed = false } = {}) {
    if (!videoId || typeof send !== 'function') return { sent: false };
    const safePos = Math.max(0, Math.round(Number(positionMs) || 0));
    const safeDur = Math.max(0, Math.round(Number(durationMs) || 0));
    const payload = {
      videoId,
      position_ms: safeDur > 0 ? Math.min(safePos, safeDur) : safePos,
      duration_ms: safeDur,
      completed: Boolean(completed),
    };
    const timestamp = now();
    const videoChanged = lastVideoId !== null && lastVideoId !== videoId;
    const due = payload.completed || videoChanged || (timestamp - lastSentAt) >= intervalMs;

    if (!due) {
      pending = payload;
      return { sent: false, throttled: true };
    }

    pending = null;
    lastSentAt = timestamp;
    lastVideoId = videoId;
    const result = await send(videoId, {
      position_ms: payload.position_ms,
      duration_ms: payload.duration_ms,
      completed: payload.completed,
    });
    return { sent: true, result };
  }

  async function flush() {
    if (!pending || typeof send !== 'function') return { sent: false };
    const next = pending;
    pending = null;
    lastSentAt = now();
    lastVideoId = next.videoId;
    const result = await send(next.videoId, {
      position_ms: next.position_ms,
      duration_ms: next.duration_ms,
      completed: next.completed,
    });
    return { sent: true, result };
  }

  function reset() {
    pending = null;
    lastSentAt = -Infinity;
    lastVideoId = null;
  }

  return { report, flush, reset };
}
