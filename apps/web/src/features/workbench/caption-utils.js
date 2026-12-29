/**
 * Caption timeline helpers shared by the playback surface and tests.
 * Captions are treated as immutable source evidence. Empty gaps stay empty.
 */

export function normalizeCaption(caption) {
  if (!caption || typeof caption !== 'object') return null;
  const startMs = Math.max(0, Math.round(Number(caption.start_ms ?? caption.startMs) || 0));
  const endMs = Math.max(startMs, Math.round(Number(caption.end_ms ?? caption.endMs) || startMs));
  const text = String(caption.text ?? '').trim();
  if (!text || endMs <= startMs) return null;
  return {
    segment_id: String(caption.segment_id ?? caption.segmentId ?? ''),
    start_ms: startMs,
    end_ms: endMs,
    text,
    original_text: String(caption.original_text ?? caption.originalText ?? '').trim(),
    source_type: String(caption.source_type || 'ASR'),
    origin: String(caption.origin || 'UNKNOWN'),
    time_precision: String(caption.time_precision || caption.timePrecision || 'UNKNOWN'),
  };
}

export function sortCaptions(captions) {
  return (Array.isArray(captions) ? captions : [])
    .map(normalizeCaption)
    .filter(Boolean)
    .sort((a, b) => a.start_ms - b.start_ms || a.end_ms - b.end_ms);
}

/** Return the segment satisfying start_ms <= currentMs < end_ms, or null in a gap. */
export function findActiveCaption(captions, currentMs) {
  const list = Array.isArray(captions) ? captions : [];
  const target = Number(currentMs);
  if (!Number.isFinite(target) || target < 0 || !list.length) return null;
  let low = 0;
  let high = list.length - 1;
  let candidate = -1;
  while (low <= high) {
    const middle = Math.floor((low + high) / 2);
    const start = Number(list[middle]?.start_ms ?? list[middle]?.startMs);
    if (start <= target) {
      candidate = middle;
      low = middle + 1;
    } else {
      high = middle - 1;
    }
  }
  if (candidate < 0) return null;
  const item = list[candidate];
  const start = Number(item.start_ms ?? item.startMs);
  const end = Number(item.end_ms ?? item.endMs);
  return start <= target && target < end ? item : null;
}

export function formatCaptionTimestamp(ms) {
  const seconds = Math.max(0, Math.floor((Number(ms) || 0) / 1000));
  const minutes = Math.floor(seconds / 60);
  return `${String(minutes).padStart(2, '0')}:${String(seconds % 60).padStart(2, '0')}`;
}

function formatWebVttTime(ms) {
  const value = Math.max(0, Math.round(Number(ms) || 0));
  const hours = Math.floor(value / 3600000);
  const minutes = Math.floor((value % 3600000) / 60000);
  const seconds = Math.floor((value % 60000) / 1000);
  const millis = value % 1000;
  return String(hours).padStart(2, '0') + ':' + String(minutes).padStart(2, '0') + ':' + String(seconds).padStart(2, '0') + '.' + String(millis).padStart(3, '0');
}

export function formatWebVtt(captions) {
  const rows = sortCaptions(captions);
  const body = rows.map((caption, index) => {
    const bilingual = [caption.text, caption.original_text].filter(Boolean).join('\n');
    return String(index + 1) + '\n' + formatWebVttTime(caption.start_ms) + ' --> ' + formatWebVttTime(caption.end_ms) + '\n' + bilingual;
  });
  return 'WEBVTT\n\n' + body.join('\n\n') + (body.length ? '\n' : '');
}

export function formatCaptionMarkdown(captions, title = '字幕引用笔记') {
  const rows = sortCaptions(captions);
  const lines = ['# ' + String(title || '字幕引用笔记').trim(), ''];
  for (const caption of rows) {
    lines.push('- **' + formatCaptionTimestamp(caption.start_ms) + '** ' + caption.text);
    if (caption.original_text) lines.push('  - ' + caption.original_text);
    lines.push('  - 来源：' + caption.source_type + ' · ' + caption.origin + ' · ' + caption.time_precision);
  }
  return lines.join('\n') + (rows.length ? '\n' : '');
}

export function buildTimestampShareUrl(baseUrl, {videoId = '', mediaId = '', startMs = 0, basePath = import.meta.env.BASE_URL} = {}) {
  const raw = String(baseUrl || '');
  const isRelative = raw.startsWith('/') && !raw.startsWith('//');
  const origin = typeof window !== 'undefined' && window.location?.origin ? window.location.origin : 'http://localhost';
  const url = new URL(raw || '/', origin);
  const prefix = String(basePath || '/').replace(/\/+$/, '');
  if (videoId) url.pathname = prefix + '/watch/' + encodeURIComponent(videoId);
  else if (mediaId) url.pathname = prefix + '/workbench/' + encodeURIComponent(mediaId);
  const targetMs = Math.max(0, Math.round(Number(startMs) || 0));
  if (targetMs > 0) url.searchParams.set('t', String(Math.floor(targetMs / 1000)));
  else url.searchParams.delete('t');
  if (isRelative) return url.pathname + url.search + url.hash;
  return url.toString();
}

export function createCaptionReference({videoId = '', mediaId = '', sourceVersion = 1, caption} = {}) {
  const normalized = normalizeCaption(caption);
  if (!normalized) return null;
  return {
    video_id: videoId || '',
    media_id: mediaId || '',
    source_version: Number(sourceVersion) || 1,
    ...normalized,
  };
}

export function formatCaptionCitation(reference) {
  if (!reference) return '';
  return `[${formatCaptionTimestamp(reference.start_ms)}] ${reference.text}`;
}

function fallbackCopy(text) {
  if (typeof document === 'undefined' || typeof document.createElement !== 'function') return false;
  const input = document.createElement('textarea');
  input.value = text;
  input.setAttribute('readonly', '');
  input.style.position = 'fixed';
  input.style.opacity = '0';
  document.body?.appendChild(input);
  input.select();
  let copied;
  try { copied = Boolean(document.execCommand?.('copy')); } catch { copied = false; }
  input.remove();
  return copied;
}

export async function copyCaptionCitation(reference, clipboard = globalThis.navigator?.clipboard) {
  const text = formatCaptionCitation(reference);
  if (!text) return false;
  try {
    if (clipboard && typeof clipboard.writeText === 'function') {
      await clipboard.writeText(text);
      return true;
    }
  } catch {
    // Fall through to the legacy DOM path for restricted clipboard permissions.
  }
  return fallbackCopy(text);
}
