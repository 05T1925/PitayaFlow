/*
 * PF-LV-M1 C2: follow a transcript job's event stream (GET …/events?after=<cursor>) until a terminal frame,
 * a refusal that will not heal, or the caller moves on.
 *
 * Retrying uses the same rule as the question panel (lib/video-qa.js selfHealing): a network error, 408,
 * 429 or 5xx reconnects with backoff — 750 ms doubling, capped at 15 s, with jitter — instead of the old
 * fixed 750 ms loop. 401 hands the failure to the session handler and stops; 403, 404 and any other 4xx
 * report readable text once and stop.
 */
import {httpError} from './http-error.js';
import {pollDelay, selfHealing} from './video-qa.js';
import {createStreamLifecycle} from './stream-lifecycle.js';

export const STREAM_RETRY_MS = 750;
export const STREAM_RETRY_CAP_MS = 15000;

/** Delay before reconnect number `attempt` (0-based): half the backoff ceiling plus up to the other half at random. */
export function streamRetryDelay(attempt, random = Math.random) {
  const ceiling = Math.min(STREAM_RETRY_CAP_MS, pollDelay(attempt, STREAM_RETRY_MS));
  return Math.round(ceiling / 2 + random() * (ceiling / 2));
}

const wait = ms => new Promise(resolve => setTimeout(resolve, ms));

/**
 * @param {object} options
 * @param {(cursor:number)=>Promise<Response>} options.open fetch of the events URL after `cursor`
 * @param {()=>boolean} options.isCurrent false once the caller stopped, switched media or logged out
 * @param {(event:object)=>void} options.onEvent each new sequenced event, in order, at most once
 * @param {(failure:Error)=>void} options.onError a failure to show (retried or final)
 * @param {(failure:Error)=>void} options.onUnauthorized a 401: the session is gone
 * @returns {Promise<'terminal'|'refused'|'unauthorized'|'stopped'>}
 */
export async function followTranscriptEvents({open, isCurrent, onEvent, onError, onUnauthorized, sleep = wait, random = Math.random, lifecycle: suppliedLifecycle = null}) {
  let cursor = 0, failures = 0;
  const lifecycle = suppliedLifecycle || createStreamLifecycle({
    channelName: 'pitayaflow-transcript-stream',
    random,
    onState: () => {},
  });
  if (!suppliedLifecycle) lifecycle.start();
  while (isCurrent()) {
    await lifecycle.waitUntilReady();
    if (!isCurrent()) break;
    try {
      const response = await open(cursor);
      if (!isCurrent()) return 'stopped';
      if (!response?.ok || !response.body) throw response?.ok ? new Error('增量事件没有内容') : await httpError(response);
      failures = 0;
      const reader = response.body.getReader(), decoder = new TextDecoder();
      lifecycle.setAbort(() => { reader.cancel?.().catch(() => {}); });
      let buffer = '';
      while (isCurrent() && lifecycle.state.visible && lifecycle.state.online) {
        const {value, done} = await reader.read();
        if (done) break;
        buffer += decoder.decode(value, {stream: true});
        const frames = buffer.split(/\r?\n\r?\n/);
        buffer = frames.pop();
        for (const frame of frames) {
          const line = frame.split(/\r?\n/).find(item => item.startsWith('data:'));
          if (!line) continue;
          let event;
          try { event = JSON.parse(line.slice(5).trim()); } catch { continue; }
          if (event.seq) {
            if (event.seq <= cursor) continue;
            cursor = event.seq;
            onEvent(event);
          } else if (event.status) return 'terminal';
        }
      }
      lifecycle.setAbort(null);
    } catch (failure) {
      if (!isCurrent() || failure?.name === 'AbortError') return 'stopped';
      if (failure?.status === 401) { onUnauthorized(failure); return 'unauthorized'; }
      onError(failure);
      if (!selfHealing(failure?.status)) return 'refused';
    }
    if (!isCurrent()) return 'stopped';
    if (!lifecycle.state.visible || !lifecycle.state.online) continue;
    lifecycle.updateCursor(cursor);
    const retryMs = streamRetryDelay(failures++, random);
    await sleep(retryMs);
  }
  if (!suppliedLifecycle) lifecycle.destroy();
  return 'stopped';
}
