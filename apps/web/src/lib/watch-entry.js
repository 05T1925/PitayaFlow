// This module has no Vue or application dependencies. The production head loads
// it asynchronously; the app imports the same module and takes the read once.
export const WATCH_VIDEO_PATTERN = /^\/watch\/([A-Za-z0-9_-]{1,64})$/;

export function startWatchRead(page, base = '') {
  const {pathname, search} = page.location;
  const prefix = base.replace(/\/+$/, '');
  if (!pathname.startsWith(prefix + '/') || new URLSearchParams(search).has('demo')) return null;
  const match = WATCH_VIDEO_PATTERN.exec(pathname.slice(prefix.length).replace(/\/+$/, ''));
  if (!match) return null;
  // Authenticated detail must use the current session and its ordinary request path.
  try {
    if (page.sessionStorage.getItem('pf_token')) return null;
  } catch {
    return null; // A browser policy preventing storage access also disables this optimization.
  }
  const controller = new AbortController();
  const id = match[1];
  // Capture rejection until the app has mounted, including a fast network failure.
  const result = page.fetch('/api/v1/public/videos/' + id, {
    cache: 'no-store', credentials: 'omit', signal: controller.signal,
  }).then(response => ({response}), error => ({error}));
  return {id, controller, result};
}

let pending = import.meta.env.PROD && import.meta.env.VITE_STATIC_DEMO !== '1'
  ? startWatchRead(window, import.meta.env.BASE_URL) : null;

if (pending) {
  const assets = document.querySelector('script[data-watch-modules]')?.dataset.watchModules;
  for (const url of assets?.split(' ') || []) {
    if (!url) continue;
    const link = document.createElement('link');
    link.rel = 'modulepreload';
    link.crossOrigin = '';
    link.href = url;
    document.head.append(link);
  }
}

// A changed route or account cannot consume the anonymous response.
export function takeWatchRead(id) {
  const read = pending;
  pending = null;
  if (read && read.id !== id) {
    read.controller.abort();
    return null;
  }
  return read;
}
