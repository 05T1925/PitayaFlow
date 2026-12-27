/*
 * PitayaFlow 浏览器扩展公开学习视频 URL 解析、防 SSRF 校验与时间戳回跳拼装器。
 * 规则与服务端 LinkImportService 保持一致：仅放行 HTTPS、默认 443 端口及受控学习视频域名白名单。
 */

export const SUPPORTED_HOSTS = Object.freeze(['ocw.aca.ntu.edu.tw', 'ocw.mit.edu']);

export const MAX_URL_LENGTH = 1024;

const TRACKING_PARAMS = new Set([
  'utm_source',
  'utm_medium',
  'utm_campaign',
  'utm_term',
  'utm_content',
  'spm_id_from',
  'vd_source',
  'from_spmid',
  'share_source',
  'share_medium',
  'si',
  'feature',
  'pp',
]);

const DECIMAL_OR_HEX_PART = /^(?:[0-9]+|0[xX][0-9a-fA-F]+)$/;
// eslint-disable-next-line no-control-regex
const WHITESPACE_OR_CNTRL = /[\s\u0000-\u001f\u007f]/;

function stripTrailingDots(host) {
  let end = host.length;
  while (end > 0 && host.charCodeAt(end - 1) === 46) {
    end -= 1;
  }
  return host.slice(0, end);
}

function isPrivateOrForbiddenHost(host) {
  if (
    host === 'localhost'
    || host.endsWith('.localhost')
    || host.endsWith('.local')
    || host.endsWith('.internal')
    || host.endsWith('.arpa')
  ) {
    return true;
  }
  if (host.startsWith('[') || host.endsWith(']') || host.includes(':')) {
    return true;
  }
  if (!host.includes('.')) {
    return true;
  }
  const labels = host.split('.');
  return labels.every(label => label.length > 0 && DECIMAL_OR_HEX_PART.test(label));
}

function normalizePath(rawPath) {
  if (!rawPath) return '/';
  let path = rawPath;
  while (path.length > 1 && path.endsWith('/')) {
    path = path.slice(0, -1);
  }
  return path;
}

function normalizeQuery(rawSearch) {
  if (!rawSearch) return '';
  const query = rawSearch.startsWith('?') ? rawSearch.slice(1) : rawSearch;
  if (!query) return '';
  const kept = [];
  for (const part of query.split('&')) {
    if (!part) continue;
    const eq = part.indexOf('=');
    const key = (eq >= 0 ? part.slice(0, eq) : part).toLowerCase();
    if (TRACKING_PARAMS.has(key)) continue;
    kept.push(part);
  }
  kept.sort((a, b) => (a < b ? -1 : a > b ? 1 : 0));
  return kept.join('&');
}

function detectProvider(host, url) {
  const mit = host === 'ocw.mit.edu';
  return {
    provider: mit ? 'mit_ocw' : 'ntu_ocw',
    providerLabel: mit ? 'MIT OCW' : '臺大開放式課程',
    videoId: url.pathname.split('/').filter(Boolean).at(-1) || null,
  };
}

/**
 * 解析并规范化公开学习视频链接；不合法或非白名单链接返回 { ok: false, code, reason }。
 * @param {string} rawUrl
 */
export function parseVideoUrl(rawUrl) {
  if (typeof rawUrl !== 'string' || !rawUrl.trim()) {
    return { ok: false, code: 'EMPTY_URL', reason: '请输入或读取有效的视频链接' };
  }
  const trimmed = rawUrl.trim();
  if (trimmed.length > MAX_URL_LENGTH || WHITESPACE_OR_CNTRL.test(trimmed)) {
    return { ok: false, code: 'INVALID_URL', reason: '链接包含非法空白字符或超过最大长度限制' };
  }

  let parsed;
  try {
    parsed = new URL(trimmed);
  } catch {
    return { ok: false, code: 'MALFORMED_URL', reason: '链接格式不正确' };
  }

  if (parsed.protocol !== 'https:') {
    return { ok: false, code: 'INSECURE_SCHEME', reason: '仅允许导入 HTTPS 协议的公开学习视频链接' };
  }
  if (parsed.username || parsed.password) {
    return { ok: false, code: 'USERINFO_FORBIDDEN', reason: '链接不允许携带账号凭据信息' };
  }
  if (parsed.port && parsed.port !== '443') {
    return { ok: false, code: 'PORT_FORBIDDEN', reason: '仅允许标准 443 端口' };
  }

  const host = stripTrailingDots(parsed.hostname.toLowerCase());
  if (!host || isPrivateOrForbiddenHost(host)) {
    return { ok: false, code: 'SSRF_BLOCKED', reason: '禁止访问本地、内网或 IP 直连地址' };
  }

  if (!SUPPORTED_HOSTS.includes(host)) {
    return {
      ok: false,
      code: 'HOST_NOT_ALLOWED',
      reason: `当前域名 ${host} 不在支持的学习视频站点白名单中`,
    };
  }

  const path = normalizePath(parsed.pathname);
  const query = normalizeQuery(parsed.search);
  const normalizedUrl = `https://${host}${path}${query ? `?${query}` : ''}`;
  if (normalizedUrl.length > MAX_URL_LENGTH) {
    return { ok: false, code: 'URL_TOO_LONG', reason: '规范化后的链接超出长度上限' };
  }

  const meta = detectProvider(host, parsed);
  return {
    ok: true,
    host,
    matchedHost: host,
    provider: meta.provider,
    providerLabel: meta.providerLabel,
    videoId: meta.videoId,
    sourceUrl: trimmed,
    normalizedUrl,
  };
}

/**
 * 生成标准媒体时间片段，播放页是否响应由站点决定。
 * @param {string} rawUrl
 * @param {number} seconds
 * @returns {string}
 */
export function buildTimestampUrl(rawUrl, seconds) {
  const numericSeconds = Number(seconds);
  if (!Number.isFinite(numericSeconds)) {
    throw new RangeError('timestamp seconds must be a finite number');
  }
  const targetSec = Math.max(0, Math.floor(numericSeconds));
  const parsedInfo = parseVideoUrl(rawUrl);
  if (!parsedInfo.ok) {
    const err = new Error(parsedInfo.reason);
    err.code = parsedInfo.code;
    throw err;
  }

  const url = new URL(parsedInfo.normalizedUrl);
  url.hash = `t=${targetSec}`;
  return url.toString();
}

/**
 * 毫秒时间戳转回跳 URL 便捷封装。
 * @param {string} rawUrl
 * @param {number} milliseconds
 * @returns {string}
 */
export function buildTimestampUrlFromMs(rawUrl, milliseconds) {
  const ms = Number(milliseconds);
  if (!Number.isFinite(ms)) {
    throw new RangeError('timestamp milliseconds must be a finite number');
  }
  return buildTimestampUrl(rawUrl, Math.max(0, Math.floor(ms / 1000)));
}

/**
 * 将秒数格式化为可读时间码（mm:ss 或 hh:mm:ss）。
 * @param {number} totalSeconds
 * @returns {string}
 */
export function formatSeconds(totalSeconds) {
  const safe = Math.max(0, Math.floor(Number(totalSeconds) || 0));
  const hours = Math.floor(safe / 3600);
  const minutes = Math.floor((safe % 3600) / 60);
  const seconds = safe % 60;
  const mm = String(minutes).padStart(2, '0');
  const ss = String(seconds).padStart(2, '0');
  return hours > 0 ? `${hours}:${mm}:${ss}` : `${mm}:${ss}`;
}

/**
 * 校验服务端地址（仅允许本机 HTTP 开发地址或 HTTPS 生产地址，不允许内嵌凭据）。
 * @param {string} rawOrigin
 */
export function normalizeServerOrigin(rawOrigin) {
  if (typeof rawOrigin !== 'string' || !rawOrigin.trim()) {
    return { ok: false, reason: '请填写服务端地址' };
  }
  let parsed;
  try {
    parsed = new URL(rawOrigin.trim());
  } catch {
    return { ok: false, reason: '服务端地址格式无效' };
  }
  if (parsed.username || parsed.password) {
    return { ok: false, reason: '服务端地址不能包含用户名或密码' };
  }
  const host = parsed.hostname.toLowerCase();
  const isLocalHttp = parsed.protocol === 'http:' && (host === 'localhost' || host === '127.0.0.1');
  if (parsed.protocol !== 'https:' && !isLocalHttp) {
    return { ok: false, reason: '远端服务必须使用 HTTPS（本机开发允许 http://localhost 或 http://127.0.0.1）' };
  }
  return { ok: true, origin: parsed.origin };
}
