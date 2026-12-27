/*
 * PF-LV-M1 B6 (C2/C4): turn a failed response into Chinese text the page can show.
 *
 * Codes and texts come from packages/contracts/error-codes.json, the same file the backend reads
 * (ErrorCodes.java). The body is parsed but never shown: a code is kept only when the table knows it (or
 * it is the server's HTTP_<status> fallback), and the text is always the table's. Older bodies are
 * still understood during the D-7 transition: the narration and question endpoints send the raw reason
 * as `code`, and some tests and proxies send `{message: "<reason>"}`; a registered legacy sentence maps
 * to its code and is kept as `reason` for explainers that key on it (lib/review-stage.js).
 */
import table from '../../../../packages/contracts/error-codes.json';

const ENTRIES = new Map(table.http.map(entry => [entry.code, entry]));
const LEGACY = new Map(table.http.flatMap(entry => (entry.legacy_reasons ?? []).map(reason => [reason, entry.code])));
const TEXTS = new Set(table.http.map(entry => entry.message_zh));
const FALLBACK = /^HTTP_\d{3}$/;
// The generic entry for a status without a code; ErrorCodes.java uses the same names (HttpStatus enum).
const GENERIC = {400: 'BAD_REQUEST', 401: 'UNAUTHORIZED', 403: 'FORBIDDEN', 404: 'NOT_FOUND', 405: 'METHOD_NOT_ALLOWED',
  409: 'CONFLICT', 410: 'GONE', 413: 'PAYLOAD_TOO_LARGE', 415: 'UNSUPPORTED_MEDIA_TYPE', 429: 'TOO_MANY_REQUESTS',
  500: 'INTERNAL_SERVER_ERROR', 503: 'SERVICE_UNAVAILABLE'};
/**
 * The one controller-local answer whose own Chinese text is shown: the transcript start's ASR_UNCONFIGURED
 * (TranscriptController, kept byte-for-byte by B5) names the settings the administrator has to set.
 */
const OWN_TEXT = new Set(['ASR_UNCONFIGURED']);
const CJK = /[\u4e00-\u9fff]/;

export const NETWORK_TEXT = '网络连接失败，请检查网络后重试';

/** The registered code for a code or a registered legacy sentence; null for anything else. */
export function codeOf(value) {
  if (typeof value !== 'string') return null;
  if (ENTRIES.has(value)) return value;
  return LEGACY.get(value) ?? null;
}

/** Chinese text for a status and an optional code (registered code, legacy sentence or HTTP_<status>). */
export function errorText(status, code) {
  const known = ENTRIES.get(codeOf(code));
  if (known) return known.message_zh;
  if (!status) return NETWORK_TEXT;
  const generic = GENERIC[status] ?? (status < 500 ? 'BAD_REQUEST' : 'INTERNAL_SERVER_ERROR');
  return ENTRIES.get(generic).message_zh;
}

/** A failed request: `status` (undefined for network errors), `code` (registered or HTTP_<status>), `reason` (registered sentence or code the body named). */
export class HttpError extends Error {
  constructor(status, code = null, message = errorText(status, code), reason = null) {
    super(message);
    this.name = 'HttpError';
    this.status = status;
    this.code = code;
    this.reason = reason;
  }
}

async function readBody(response) {
  try {
    if (typeof response?.text === 'function') {
      const text = await response.text();
      return text ? JSON.parse(text) : null;
    }
    if (typeof response?.json === 'function') return await response.json();
  } catch { /* not JSON: only the status is used */ }
  return null;
}

/** Parse a failed response into {status, code, reason, text}; nothing from the body is copied into `text`. */
export async function readHttpError(response) {
  const status = response?.status;
  const body = await readBody(response);
  const named = [body?.code, body?.message].find(value => codeOf(value) !== null) ?? null;
  const code = named !== null ? codeOf(named) : (typeof body?.code === 'string' && FALLBACK.test(body.code) ? body.code : null);
  let text = code && !FALLBACK.test(code) ? errorText(status, code)
    : (typeof body?.message === 'string' && TEXTS.has(body.message) ? body.message : errorText(status, null));
  if (OWN_TEXT.has(code) && typeof body?.message === 'string' && CJK.test(body.message)) text = body.message;
  return {status, code, reason: named, text};
}

/** The HttpError for a failed response; the message ends with the code (or HTTP_<status>) for support. */
export async function httpError(response) {
  const parsed = await readHttpError(response);
  const label = parsed.code ?? (parsed.status ? `HTTP_${parsed.status}` : null);
  return new HttpError(parsed.status, parsed.code, label ? `${parsed.text}（${label}）` : parsed.text, parsed.reason);
}
