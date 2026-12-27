/*
 * 主题三态（PF-THEME-01 A / PF-UI-04 A）
 *
 * 偏好本身由 lib/prefs.js 统一存储（`pf-prefs`）；本模块只负责：
 * 解析 system、把结果写成显式 `data-theme`、跟随系统外观变化。
 * 旧键 `pf-theme` 由 prefs 在首次读取时迁移并保留，便于回滚旧版本。
 *
 * 本模块不依赖 Vue：首屏内联脚本（apps/web/index.html）与控制器读取同一份偏好来源。
 */

import {LEGACY_THEME_KEY, PREF_KEY, read, subscribe, update, writePrefs} from './prefs.js';

export const THEME_KEY = LEGACY_THEME_KEY;
export const THEME_PREFERENCES = ['light', 'dark', 'system'];
export const SYSTEM_DARK_QUERY = '(prefers-color-scheme: dark)';

export const THEME_OPTIONS = [
  {value: 'light', label: '浅色', hint: '始终使用浅色界面', icon: 'sun'},
  {value: 'dark', label: '深色', hint: '始终使用深色界面', icon: 'moon'},
  {value: 'system', label: '跟随系统', hint: '随系统外观自动切换', icon: 'auto'},
];

/** 非法值、空值一律回落 system；这是本地存储的唯一入口校验。 */
export function normalizeTheme(value) {
  return value === 'light' || value === 'dark' ? value : 'system';
}

/** 把偏好解析成实际主题；只有 system 才看系统设置。 */
export function resolveTheme(preference, systemDark) {
  const normalized = normalizeTheme(preference);
  if (normalized === 'system') return systemDark ? 'dark' : 'light';
  return normalized;
}

/** 读取主题偏好；与 prefs.read().theme 相同（含旧键迁移）。 */
export function readTheme(storage) {
  return read(storage).theme;
}

/** 写入主题偏好；写失败不阻断切换（本次会话仍然生效）。 */
export function writeTheme(storage, preference) {
  return writePrefs(storage, {...read(storage), theme: normalizeTheme(preference)});
}

/** 只写解析后的显式值；同时同步 color-scheme，让原生控件跟随。 */
export function applyTheme(doc, resolved) {
  const theme = resolved === 'dark' ? 'dark' : 'light';
  const root = doc?.documentElement;
  if (!root) return theme;
  root.setAttribute('data-theme', theme);
  root.style.colorScheme = theme;
  return theme;
}

function defaultStorage() {
  try {
    return globalThis.localStorage ?? null;
  } catch {
    return null;
  }
}

/**
 * 控制器：解析系统外观、跟随 matchMedia 变化。
 * 偏好变更来自 prefs 订阅——主题不再是第二条写入路径。
 */
export function createThemeController(options = {}) {
  const doc = options.document ?? globalThis.document;
  const win = options.window === undefined ? globalThis.window : options.window;
  const storage = options.storage === undefined ? defaultStorage() : options.storage;
  const matchMedia = options.matchMedia ?? globalThis.matchMedia?.bind(globalThis);
  const query = matchMedia ? matchMedia(SYSTEM_DARK_QUERY) : null;
  const listeners = new Set();

  let preference = read(storage).theme;
  let resolved = applyTheme(doc, resolveTheme(preference, Boolean(query?.matches)));

  function applyPreference(nextPreference) {
    const normalized = normalizeTheme(nextPreference);
    const nextResolved = resolveTheme(normalized, Boolean(query?.matches));
    if (normalized === preference && nextResolved === resolved) return;
    preference = normalized;
    resolved = applyTheme(doc, nextResolved);
    notify();
  }

  const stopPrefs = subscribe(next => {
    applyPreference(next.theme);
  });

  const snapshot = () => ({preference, resolved});

  function notify() {
    const state = snapshot();
    for (const listener of listeners) listener(state);
  }

  function set(next) {
    update({theme: normalizeTheme(next)}, storage);
    return snapshot();
  }

  function onSystemChange() {
    if (preference !== 'system') return;
    const nextResolved = resolveTheme(preference, Boolean(query?.matches));
    if (nextResolved === resolved) return;
    resolved = applyTheme(doc, nextResolved);
    notify();
  }

  function onStorage(event) {
    const key = event?.key ?? null;
    if (key !== null && key !== PREF_KEY && key !== LEGACY_THEME_KEY) return;
    if (key === PREF_KEY && typeof event.newValue === 'string') {
      try {
        const parsed = JSON.parse(event.newValue);
        applyPreference(parsed?.theme);
        return;
      } catch {
        applyPreference(read(storage).theme);
        return;
      }
    }
    if (key === LEGACY_THEME_KEY && typeof event.newValue === 'string') {
      applyPreference(event.newValue);
      return;
    }
    applyPreference(read(storage).theme);
  }

  query?.addEventListener?.('change', onSystemChange);
  win?.addEventListener?.('storage', onStorage);

  return {
    get: snapshot,
    set,
    subscribe(listener) {
      listeners.add(listener);
      return () => listeners.delete(listener);
    },
    destroy() {
      listeners.clear();
      stopPrefs();
      query?.removeEventListener?.('change', onSystemChange);
      win?.removeEventListener?.('storage', onStorage);
    },
  };
}
