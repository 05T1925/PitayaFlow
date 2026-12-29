/** Optional browser integration; handlers are released when the source changes. */
export function installMediaSession({media, title, artist, chapters = [], seek, session = globalThis.navigator?.mediaSession, Metadata = globalThis.MediaMetadata}) {
  if (!media || !session || !Metadata) return () => {};
  try { session.metadata = new Metadata({title, artist}); } catch { return () => {}; }
  const adjacent = direction => {
    const ms = media.currentTime * 1000;
    const sorted = chapters.map(c => c.start_ms).sort((a,b) => a-b);
    const target = direction > 0 ? sorted.find(t => t > ms + 500) : sorted.filter(t => t < ms - 500).at(-1);
    if (target !== undefined) seek(target);
  };
  const handlers = {
    play: () => { media.play()?.catch?.(() => {}); }, pause: () => media.pause(),
    seekto: details => seek(details.seekTime * 1000),
    seekbackward: details => seek(Math.max(0, media.currentTime * 1000 - (details.seekOffset || 10) * 1000)),
    seekforward: details => seek(media.currentTime * 1000 + (details.seekOffset || 10) * 1000),
    previoustrack: () => adjacent(-1), nexttrack: () => adjacent(1),
  };
  const installed = [];
  for (const [action, handler] of Object.entries(handlers)) {
    try { session.setActionHandler(action, handler); installed.push(action); } catch { /* An action may be unsupported. */ }
  }
  return () => { for (const action of installed) session.setActionHandler(action, null); session.metadata = null; };
}
