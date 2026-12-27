const NOTES_KEY = 'pf_video_companion_notes_v1';

export function normalizePageUrl(rawUrl) {
  const url = new URL(String(rawUrl || ''));
  url.hash = '';
  url.searchParams.sort();
  return url.toString();
}

export async function readVideoContext(tabId) {
  if (!Number.isInteger(tabId)) throw new TypeError('tabId must be an integer');
  const result = await chrome.scripting.executeScript({target: {tabId}, func: () => {
    const video = document.querySelector('video');
    return {currentTime: video ? Number(video.currentTime || 0) : 0, title: document.title, url: location.href, hasVideo: Boolean(video)};
  }});
  return result?.[0]?.result || {currentTime: 0, title: '', url: '', hasVideo: false};
}

export async function seekVideoInTab(tabId, seconds) {
  if (!Number.isInteger(tabId) || !Number.isFinite(seconds) || seconds < 0) throw new RangeError('invalid video seek');
  const result = await chrome.scripting.executeScript({target: {tabId}, args: [seconds], func: value => {
    const video = document.querySelector('video');
    if (!video) return false;
    video.currentTime = value;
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
  const entry = {seconds: Math.floor(seconds), text: String(text).trim().slice(0, 2000), courseId: String(courseId || '').trim(), createdAt: new Date().toISOString()};
  notes[key] = [...(Array.isArray(notes[key]) ? notes[key] : []), entry].slice(-200);
  await chrome.storage.local.set({[NOTES_KEY]: notes});
  return entry;
}

export {NOTES_KEY};
