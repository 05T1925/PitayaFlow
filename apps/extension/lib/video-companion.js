const NOTES_KEY = 'pf_video_companion_notes_v1';

export function normalizePageUrl(rawUrl) {
  const url = new URL(String(rawUrl || ''));
  url.hash = '';
  url.searchParams.sort();
  return url.toString();
}

export function pickPrimaryVideoDescriptor(candidates) {
  if (!Array.isArray(candidates) || !candidates.length) return null;
  const playing = candidates.find(item => item && item.playing && item.area > 0);
  if (playing) return playing;
  const visible = candidates.filter(item => item && item.area > 0).sort((a, b) => b.area - a.area);
  return visible[0] || candidates[0];
}

/**
 * Recursively collects HTML5 <video> elements across the document, open Shadow DOM trees,
 * and accessible same-origin iframes (cross-origin iframes are safely skipped).
 */
export function collectVideosDeep(rootDoc) {
  const found = [];
  const visitedRoots = new Set();
  const queue = [rootDoc];
  while (queue.length > 0 && visitedRoots.size < 200) {
    const root = queue.shift();
    if (!root || visitedRoots.has(root)) continue;
    visitedRoots.add(root);
    let nodes = [];
    try {
      nodes = Array.from(root.querySelectorAll ? root.querySelectorAll('*') : []);
    } catch {
      continue;
    }
    for (const el of nodes) {
      if (el.tagName === 'VIDEO') {
        found.push(el);
      }
      if (el.shadowRoot && !visitedRoots.has(el.shadowRoot)) {
        queue.push(el.shadowRoot);
      }
      if (el.tagName === 'IFRAME') {
        try {
          const childDoc = el.contentDocument;
          if (childDoc && !visitedRoots.has(childDoc)) queue.push(childDoc);
        } catch {
          /* cross-origin iframe cannot be inspected without host permissions */
        }
      }
    }
  }
  return found;
}

export async function readVideoContext(tabId) {
  if (!Number.isInteger(tabId)) throw new TypeError('tabId must be an integer');
  const result = await chrome.scripting.executeScript({target: {tabId}, func: () => {
    const collect = rootDoc => {
      const found = [];
      const visited = new Set();
      const queue = [rootDoc];
      while (queue.length > 0 && visited.size < 200) {
        const root = queue.shift();
        if (!root || visited.has(root)) continue;
        visited.add(root);
        let nodes = [];
        try { nodes = Array.from(root.querySelectorAll('*')); } catch { continue; }
        for (const el of nodes) {
          if (el.tagName === 'VIDEO') found.push(el);
          if (el.shadowRoot && !visited.has(el.shadowRoot)) queue.push(el.shadowRoot);
          if (el.tagName === 'IFRAME') {
            try { if (el.contentDocument && !visited.has(el.contentDocument)) queue.push(el.contentDocument); } catch { /* cross-origin */ }
          }
        }
      }
      return found;
    };
    const videos = collect(document);
    const ranked = videos.map((video, index) => {
      const rect = video.getBoundingClientRect();
      return {
        index,
        video,
        playing: !video.paused && !video.ended && video.readyState > 1,
        area: Math.max(0, rect.width) * Math.max(0, rect.height),
      };
    });
    const chosen = ranked.find(v => v.playing && v.area > 0)
      || ranked.filter(v => v.area > 0).sort((a, b) => b.area - a.area)[0]
      || ranked[0];
    const video = chosen ? chosen.video : null;
    return {
      currentTime: video ? Number(video.currentTime || 0) : 0,
      title: document.title,
      url: location.href,
      hasVideo: Boolean(video),
    };
  }});
  return result?.[0]?.result || {currentTime: 0, title: '', url: '', hasVideo: false};
}

export async function seekVideoInTab(tabId, seconds) {
  if (!Number.isInteger(tabId) || !Number.isFinite(seconds) || seconds < 0) throw new RangeError('invalid video seek');
  const result = await chrome.scripting.executeScript({target: {tabId}, args: [seconds], func: value => {
    const collect = rootDoc => {
      const found = [];
      const visited = new Set();
      const queue = [rootDoc];
      while (queue.length > 0 && visited.size < 200) {
        const root = queue.shift();
        if (!root || visited.has(root)) continue;
        visited.add(root);
        let nodes = [];
        try { nodes = Array.from(root.querySelectorAll('*')); } catch { continue; }
        for (const el of nodes) {
          if (el.tagName === 'VIDEO') found.push(el);
          if (el.shadowRoot && !visited.has(el.shadowRoot)) queue.push(el.shadowRoot);
          if (el.tagName === 'IFRAME') {
            try { if (el.contentDocument && !visited.has(el.contentDocument)) queue.push(el.contentDocument); } catch { /* cross-origin */ }
          }
        }
      }
      return found;
    };
    const videos = collect(document);
    if (!videos.length) return false;
    const ranked = videos.map(video => {
      const rect = video.getBoundingClientRect();
      return {
        video,
        playing: !video.paused && !video.ended && video.readyState > 1,
        area: Math.max(0, rect.width) * Math.max(0, rect.height),
      };
    });
    const chosen = ranked.find(v => v.playing && v.area > 0)
      || ranked.filter(v => v.area > 0).sort((a, b) => b.area - a.area)[0]
      || ranked[0];
    if (!chosen?.video) return false;
    chosen.video.currentTime = value;
    return true;
  }});
  return result?.[0]?.result === true;
}

async function readNotes() {
  const stored = await chrome.storage.local.get(NOTES_KEY);
  return stored?.[NOTES_KEY] && typeof stored[NOTES_KEY] === 'object' ? stored[NOTES_KEY] : {};
}

export async function listNotes(pageUrl) {
  const key = normalizePageUrl(pageUrl);
  const notes = await readNotes();
  return Array.isArray(notes[key]) ? notes[key] : [];
}

export async function saveNote(pageUrl, seconds, text, courseId = '') {
  if (!Number.isFinite(seconds) || seconds < 0 || !String(text || '').trim()) throw new TypeError('note text and timestamp are required');
  const key = normalizePageUrl(pageUrl);
  const notes = await readNotes();
  const entry = {
    seconds: Math.floor(seconds),
    text: String(text).trim().slice(0, 2000),
    courseId: String(courseId || '').trim(),
    pageUrl: key,
    createdAt: new Date().toISOString(),
  };
  notes[key] = [...(Array.isArray(notes[key]) ? notes[key] : []), entry].slice(-200);
  await chrome.storage.local.set({[NOTES_KEY]: notes});
  return entry;
}

export async function deleteNote(pageUrl, createdAt) {
  const key = normalizePageUrl(pageUrl);
  const notes = await readNotes();
  const current = Array.isArray(notes[key]) ? notes[key] : [];
  const next = current.filter(item => item.createdAt !== createdAt);
  notes[key] = next;
  await chrome.storage.local.set({[NOTES_KEY]: notes});
  return next;
}

export {NOTES_KEY};
