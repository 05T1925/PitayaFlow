import {PRACTICE_DRAFTS_KEY} from './storage-keys.js';

function readAllDraftBuckets() {
  try {
    const raw = sessionStorage.getItem(PRACTICE_DRAFTS_KEY);
    if (!raw) return {};
    const parsed = JSON.parse(raw);
    if (!parsed || typeof parsed !== 'object' || Array.isArray(parsed)) return {};
    return parsed;
  } catch {
    return {};
  }
}

/**
 * Single canonical schema for practice drafts across Workbench & ReviewPanel:
 * `{ [scopeId]: { [questionId]: draftText } }`.
 * Legacy flat string entries are safely ignored to prevent cross-session clobbering.
 */
export function readPracticeDrafts(scopeId) {
  if (!scopeId) return {};
  const all = readAllDraftBuckets();
  const bucket = all[scopeId];
  if (!bucket || typeof bucket !== 'object' || Array.isArray(bucket)) return {};
  const clean = {};
  for (const [k, v] of Object.entries(bucket)) {
    if (typeof v === 'string') clean[k] = v;
  }
  return clean;
}

export function writePracticeDrafts(scopeId, drafts) {
  if (!scopeId || !drafts || typeof drafts !== 'object') return;
  try {
    const all = readAllDraftBuckets();
    const clean = {};
    for (const [k, v] of Object.entries(drafts)) {
      if (typeof v === 'string') clean[k] = v;
    }
    all[scopeId] = clean;
    sessionStorage.setItem(PRACTICE_DRAFTS_KEY, JSON.stringify(all));
  } catch {
    /* ignore storage quota / private mode failures */
  }
}
