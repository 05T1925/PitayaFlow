/** Latest seek owns the playhead until metadata and seeked confirm its target. */
export function createSeekState() {
  let target = null;
  return {
    reset() { target = null; },
    get pending() { return target; },
    request(media, ms, durationMs) {
      target = Math.max(0, Math.min(durationMs || Infinity, Math.round(Number(ms) || 0)));
      const requested = target;
      this.apply(media);
      return requested;
    },
    apply(media) {
      if (!media || target === null) return;
      if (media.readyState >= 1 && !media.seeking && Math.abs(media.currentTime * 1000 - target) <= 1) { target = null; return; }
      try { media.currentTime = target / 1000; } catch { /* Preserve pending until metadata/retry. */ }
    },
    accept(media, settled = false) {
      const ms = Math.round((media?.currentTime || 0) * 1000);
      if (target !== null) {
        if (Math.abs(ms - target) > 500) return null;
        if (!settled) return target;
        target = null;
      }
      return ms;
    },
  };
}
export function densityBuckets(items, durationMs, buckets = 60) {
  const counts = Array(buckets).fill(0);
  if (!(durationMs > 0)) return counts;
  for (const item of items) {
    const ms = Number(item.playback_ms ?? item.t_ms);
    if (!Number.isFinite(ms) || ms < 0 || ms > durationMs) continue;
    counts[Math.min(buckets - 1, Math.floor(ms / durationMs * buckets))]++;
  }
  return counts;
}
export function storyboardFrame(board, ms) {
  if (!(board?.interval_s > 0) || !board.pages?.length) return null;
  const seconds = Math.max(0, ms / 1000);
  let page = null;
  for (const candidate of board.pages) if (seconds >= candidate.start_s) page = candidate;
  if (!page || !(page.frames > 0) || seconds >= page.start_s + page.frames * board.interval_s) return null;
  const frame = Math.min(page.frames - 1, Math.floor((seconds - page.start_s) / board.interval_s));
  const width = Number(board.tile?.width ?? board.tile?.[0]) || 160;
  const height = Number(board.tile?.height ?? board.tile?.[1]) || 90;
  const columns = board.columns || 1;
  return {src: page.src, frame, width, height, x: -(frame % columns) * width || 0, y: -Math.floor(frame / columns) * height || 0};
}
