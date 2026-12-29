import {apiJson} from './apiClient.js';

export const CHUNK_SIZE_BYTES = 5 * 1024 * 1024;
export const DEFAULT_UPLOAD_LIMITS = {
  direct_bytes: 32 * 1024 ** 2, chunked_bytes: 160 * 1024 ** 2, duration_ms: 7_200_000,
  private_formats: ['WAV', 'MP4', 'MP3', 'WEBM', 'FLAC', 'OGG'], public_formats: ['MP4'],
  course_asr_ms: 7_200_000, private_asr_ms: 2_400_000,
};

export async function uploadLimits(token, signal) {
  const limits = await apiJson('/uploads/capabilities', {token, signal});
  for (const key of ['direct_bytes', 'chunked_bytes', 'duration_ms', 'course_asr_ms', 'private_asr_ms']) {
    if (!Number.isSafeInteger(limits?.[key]) || limits[key] < 1) throw new Error('无法确认上传限制。');
  }
  if (!Array.isArray(limits.private_formats) || !Array.isArray(limits.public_formats)) throw new Error('无法确认文件格式。');
  return limits;
}

export async function fileManifest(file, signal) {
  if (!globalThis.crypto?.subtle) throw new Error('需要 HTTPS 或 localhost 才能安全校验文件。');
  const digests = new Uint8Array(Math.ceil(file.size / CHUNK_SIZE_BYTES) * 32);
  for (let offset = 0, i = 0; offset < file.size; offset += CHUNK_SIZE_BYTES, i++) {
    signal.throwIfAborted();
    const part = await file.slice(offset, offset + CHUNK_SIZE_BYTES).arrayBuffer();
    digests.set(new Uint8Array(await crypto.subtle.digest('SHA-256', part)), i * 32);
  }
  const manifest = new Uint8Array(await crypto.subtle.digest('SHA-256', digests));
  return Array.from(manifest, n => n.toString(16).padStart(2, '0')).join('');
}

// Both destinations use acknowledged part numbers and the session's original file manifest.
export async function transferChunks({token, signal, file, session, onProgress, cancelled}) {
  const received = new Set(session.received_chunks || []);
  const size = session.chunk_size || CHUNK_SIZE_BYTES;
  let latest = session;
  for (let index = 0; index < session.total_chunks; index++) {
    if (received.has(index)) continue;
    const body = await file.slice(index * size, Math.min(file.size, (index + 1) * size)).arrayBuffer();
    signal.throwIfAborted();
    if (cancelled()) break;
    latest = await apiJson('/uploads/sessions/' + encodeURIComponent(session.upload_id) + '/chunks/' + index, {
      token, signal, method: 'PUT', headers: {'Content-Type': 'application/octet-stream'}, body,
    });
    signal.throwIfAborted();
    onProgress(latest);
    if (cancelled()) break;
  }
  return latest;
}
