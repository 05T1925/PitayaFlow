import {inject, ref} from 'vue';
import {apiJson} from '../shared/apiClient.js';
import {createWatchHistoryReporter} from '../community/watchHistoryThrottle.js';
import {canSaveProgress} from '../../lib/playback-keys.js';

export {canSaveProgress};

export function useCoursePlayback() {
  const authorized = inject(canSaveProgress, () => true);
  const historyError = ref('');
  let active = null;
  // Keep writes ordered even if a pause immediately follows a slow periodic update.
  let pending = Promise.resolve();

  function flush() {
    if (active) void active.reporter.flush();
  }

  function bind(source, token) {
    flush();
    active = null;
    historyError.value = '';
    if (!source?.isReal || source.kind !== 'VIDEO' || !token) return;
    const version = source.source_version;
    const reporter = createWatchHistoryReporter({
      send(videoId, payload) {
        pending = pending.then(async () => {
          if (!authorized(token)) return;
          try {
            await apiJson(`/community/history/${encodeURIComponent(videoId)}`, {
              method: 'PUT', token, body: { ...payload, source_version: version },
            });
            if (active?.reporter === reporter) historyError.value = '';
          } catch {
            if (active?.reporter === reporter) historyError.value = '进度同步失败，继续播放时会重试。';
          }
        });
        return pending;
      },
    });
    active = { reporter, id: source.id, durationMs: source.duration_ms };
  }

  function record(positionMs, completed = false) {
    if (active) void active.reporter.report(active.id, { positionMs, durationMs: active.durationMs, completed });
  }

  return { bind, record, flush, historyError };
}
