import {applyWindowPage, DANMAKU_WINDOW_LIMIT, emptyDanmakuWindow, nextWindowRequest} from '../../lib/danmaku.js';
import {apiJson} from '../shared/apiClient.js';

export function fetchDanmuPage({videoId, sourceVersion, token}, cursor, signal) {
  const query = new URLSearchParams({
    sourceVersion: String(sourceVersion), afterMs: String(cursor.afterMs),
    afterId: String(cursor.afterId), limit: String(DANMAKU_WINDOW_LIMIT),
  });
  return apiJson('/videos/' + encodeURIComponent(videoId) + '/danmu/window?' + query, {token, signal});
}

// A page belongs to one source, one subscription and one seek. Live events are
// independently merged by stable ID while this cursor advances.
export function createDanmuHistory({read, merge, onFailure}) {
  let state = emptyDanmakuWindow();
  let pending = null;
  let retryAt = 0;
  let position = 0;

  function invalidate() {
    pending?.abort();
    pending = null;
    state = emptyDanmakuWindow();
    retryAt = 0;
  }

  async function cover(config, ms, reset = false) {
    if (!read || !config?.isReal || config.demoMode || !config.token) return;
    position = Math.max(0, Math.floor(Number(ms) || 0));
    if (reset) invalidate();
    if (pending || Date.now() < retryAt) return;
    const cursor = nextWindowRequest(state, position);
    if (!cursor) return;
    const request = new AbortController();
    pending = request;
    const anchor = position;
    try {
      const page = await read(config, cursor, request.signal);
      if (request.signal.aborted) return;
      if (!Array.isArray(page?.items)) throw new Error('弹幕历史返回格式不正确');
      const next = applyWindowPage(state, page, cursor);
      if (next.hasMore && !(next.nextAfterMs > cursor.afterMs ||
        (next.nextAfterMs === cursor.afterMs && next.nextAfterId > cursor.afterId))) {
        throw new Error('弹幕历史游标未前进');
      }
      // Items are retained only by the bounded presentation buffer.
      state = {...next, items: []};
      merge(page.items);
    } catch (error) {
      if (request.signal.aborted) return;
      retryAt = Date.now() + 5000;
      onFailure(error);
    } finally {
      if (pending === request) {
        pending = null;
        if (position !== anchor) void cover(config, position);
      }
    }
  }
  return {cover, invalidate};
}
