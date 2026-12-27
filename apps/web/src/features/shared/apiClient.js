/*
 * Shared API & sessionStorage helpers for Batch 4 feature modules.
 * Reuses lib/http-error.js so every feature surfaces unified Chinese error text + code.
 */
export {apiRequest,apiJson} from '../../lib/apiClient.js';

export function readSessionJson(key, fallback = null) {
  try {
    const raw = sessionStorage.getItem(key);
    if (!raw) return fallback;
    return JSON.parse(raw);
  } catch {
    return fallback;
  }
}

export function writeSessionJson(key, value) {
  try {
    sessionStorage.setItem(key, JSON.stringify(value));
    return true;
  } catch {
    return false;
  }
}

export function removeSessionKey(key) {
  try {
    sessionStorage.removeItem(key);
  } catch {
    // ignore storage errors in restricted environments
  }
}
