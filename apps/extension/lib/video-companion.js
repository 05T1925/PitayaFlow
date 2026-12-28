const NOTES_KEY = 'pf_video_companion_notes_v1';
const OFFLINE_CARD_QUEUE_KEY = 'pf_offline_learning_card_queue_v1';
const DEFAULT_QUEUE_IDENTITY = Object.freeze({serverOrigin: 'anonymous', userId: 'anonymous'});
const TRACKING_PARAMS = new Set([
  'utm_source', 'utm_medium', 'utm_campaign', 'utm_term', 'utm_content',
  'spm_id_from', 'from_spmid', 'vd_source', 'buvid', 'share_source', 'share_medium', 'fbclid', 'gclid',
]);

export function normalizePageUrl(rawUrl) {
  const url = new URL(String(rawUrl || ''));
  url.hash = '';
  for (const key of [...url.searchParams.keys()]) {
    if (TRACKING_PARAMS.has(key.toLowerCase())) {
      url.searchParams.delete(key);
    }
  }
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
      if (el.tagName === 'VIDEO' || el.tagName === 'AUDIO') {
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
  const results = await chrome.scripting.executeScript({target: {tabId, allFrames: true}, func: () => {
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
          if (el.tagName === 'VIDEO' || el.tagName === 'AUDIO') found.push(el);
          if (el.shadowRoot && !visited.has(el.shadowRoot)) queue.push(el.shadowRoot);
          if (el.tagName === 'IFRAME') {
            try { if (el.contentDocument && !visited.has(el.contentDocument)) queue.push(el.contentDocument); } catch { /* cross-origin */ }
          }
        }
      }
      return found;
    };
    const media = collect(document);
    const ranked = media.map((element, index) => {
      const rect = element.getBoundingClientRect();
      return {
        index,
        mediaKind: element.tagName === 'AUDIO' ? 'audio' : 'video',
        playing: !element.paused && !element.ended && element.readyState > 1,
        area: Math.max(0, rect.width) * Math.max(0, rect.height),
        currentTime: Number(element.currentTime || 0),
        courseVersion: element.getAttribute('data-course-version') || '',
      };
    });
    const chosen = ranked.find(v => v.playing && v.area > 0)
      || ranked.filter(v => v.area > 0).sort((a, b) => b.area - a.area)[0]
      || ranked[0];
    return {
      currentTime: Number(chosen?.currentTime || 0),
      title: document.title,
      url: location.href,
      hasVideo: Boolean(chosen && chosen.mediaKind === 'video'),
      hasMedia: Boolean(chosen),
      mediaKind: chosen?.mediaKind || '',
      courseVersion: chosen?.courseVersion || '',
      playing: Boolean(chosen?.playing),
      area: Number(chosen?.area || 0),
    };
  }});
  const candidates = (Array.isArray(results) ? results : []).map(r => ({...r?.result, frameId: r?.frameId})).filter(Boolean);
  const topFrame = candidates[0] || {currentTime: 0, title: '', url: '', hasMedia: false};
  const withMedia = candidates.filter(c => c.hasMedia);
  const best = pickPrimaryVideoDescriptor(withMedia) || topFrame;
  return {
    currentTime: Number(best.currentTime || 0),
    title: topFrame.title || best.title || '',
    url: topFrame.url || best.url || '',
    hasVideo: Boolean(best.hasVideo),
    hasMedia: Boolean(best.hasMedia || best.hasVideo),
    mediaKind: best.mediaKind || (best.hasVideo ? 'video' : ''),
    frameId: Number.isInteger(best.frameId) ? best.frameId : 0,
    courseVersion: String(best.courseVersion || ''),
  };
}

export async function seekVideoInTab(tabId, seconds, target = {}) {
  if (!Number.isInteger(tabId) || !Number.isFinite(seconds) || seconds < 0) throw new RangeError('invalid video seek');
  const frameId = Number.isInteger(target?.frameId) ? target.frameId : null;
  const scriptTarget = frameId === null ? {tabId, allFrames: true} : {tabId, frameIds: [frameId]};
  const results = await chrome.scripting.executeScript({target: scriptTarget, args: [seconds, target?.mediaKind || ''], func: (value, wantedKind) => {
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
          if (el.tagName === 'VIDEO' || el.tagName === 'AUDIO') found.push(el);
          if (el.shadowRoot && !visited.has(el.shadowRoot)) queue.push(el.shadowRoot);
          if (el.tagName === 'IFRAME') {
            try { if (el.contentDocument && !visited.has(el.contentDocument)) queue.push(el.contentDocument); } catch { /* cross-origin */ }
          }
        }
      }
      return found;
    };
    const media = collect(document).filter(element => !wantedKind || (element.tagName === 'AUDIO' ? 'audio' : 'video') === wantedKind);
    if (!media.length) return false;
    const ranked = media.map(video => {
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
  return Array.isArray(results) && results.some(item => item?.result === true);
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

export async function saveNote(pageUrl, seconds, text, courseId = '', mediaMeta = {}) {
  if (!Number.isFinite(seconds) || seconds < 0 || !String(text || '').trim()) throw new TypeError('note text and timestamp are required');
  const key = normalizePageUrl(pageUrl);
  const notes = await readNotes();
  const entry = {
    seconds: Math.floor(seconds),
    text: String(text).trim().slice(0, 2000),
    courseId: String(courseId || '').trim(),
    frameId: Number.isInteger(mediaMeta?.frameId) ? mediaMeta.frameId : 0,
    mediaKind: String(mediaMeta?.mediaKind || ''),
    courseVersion: String(mediaMeta?.courseVersion || ''),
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

function queueIdentity(identity = {}) {
  const serverOrigin = String(identity.serverOrigin || identity.origin || DEFAULT_QUEUE_IDENTITY.serverOrigin).replace(/\/$/, '');
  const userId = String(identity.userId || identity.user_id || DEFAULT_QUEUE_IDENTITY.userId);
  return {serverOrigin, userId};
}

export function offlineCardQueueKey(identity = {}) {
  const {serverOrigin, userId} = queueIdentity(identity);
  return OFFLINE_CARD_QUEUE_KEY + ':' + encodeURIComponent(serverOrigin) + ':' + encodeURIComponent(userId);
}

function clientCardId(payload) {
  if (payload?.client_card_id) return String(payload.client_card_id);
  if (globalThis.crypto?.randomUUID) return globalThis.crypto.randomUUID();
  return 'card-' + Date.now().toString(36) + '-' + Math.random().toString(36).slice(2, 10);
}

export async function enqueueOfflineCard(payload, identity = {}) {
  const owner = queueIdentity(identity);
  const key = offlineCardQueueKey(owner);
  const stored = await chrome.storage.local.get(key);
  const current = Array.isArray(stored?.[key]) ? stored[key] : [];
  const normalizedPayload = {
    ...payload,
    client_card_id: clientCardId(payload),
    server_origin: owner.serverOrigin,
    user_id: owner.userId,
  };
  const next = [...current, { payload: normalizedPayload, queuedAt: new Date().toISOString(), ...owner }].slice(-50);
  await chrome.storage.local.set({[key]: next});
  return next.length;
}

export async function flushOfflineCards(submitFn, identity = {}) {
  const owner = queueIdentity(identity);
  const key = offlineCardQueueKey(owner);
  const stored = await chrome.storage.local.get(key);
  const current = Array.isArray(stored?.[key]) ? stored[key] : [];
  if (!current.length) return { flushed: 0, remaining: 0 };
  const remaining = [];
  let flushed = 0;
  for (const item of current) {
    const payloadOwner = queueIdentity({serverOrigin: item?.serverOrigin || item?.payload?.server_origin, userId: item?.userId || item?.payload?.user_id});
    if (payloadOwner.serverOrigin !== owner.serverOrigin || payloadOwner.userId !== owner.userId) {
      remaining.push(item);
      continue;
    }
    try {
      await submitFn(item.payload);
      flushed += 1;
    } catch {
      remaining.push(item);
    }
  }
  await chrome.storage.local.set({[key]: remaining});
  return { flushed, remaining: remaining.length };
}

export {NOTES_KEY, OFFLINE_CARD_QUEUE_KEY};
