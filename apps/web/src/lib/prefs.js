/*
 * 统一偏好存储（PF-UI-04 A）
 *
 * 所有本机偏好收敛到单个带版本的对象：`localStorage['pf-prefs']`。
 * 旧主题键 `pf-theme` 只作为迁移来源保留（不删除，便于回滚旧版本）。
 *
 * 约束：
 * - `read()` 永远返回完整对象；未知键丢弃、类型不符逐项回落默认，不抛错；
 * - `update()` 只接受已知键的合法值，整体写回并通知订阅者；
 * - 写失败（隐私模式/配额）只 warn 一次，调用方仍拿到新值；
 * - `reset()` 只清本应用前缀（`pf-` / `pf_`），不清其他站点或前缀。
 */

export const PREF_KEY = 'pf-prefs';
export const SCHEMA_VERSION = 1;
export const LEGACY_THEME_KEY = 'pf-theme';

export const DEFAULTS = Object.freeze({
  theme: 'system',
  danmakuEnabled: true,
  danmakuDensity: 'medium',
  danmakuOpacity: 90,
  danmakuFontSize: 'md',
  danmakuSpeed: 1,
  danmakuArea: 'half',
  danmakuSyncRate: true,
  danmakuBlockTop: false,
  danmakuBlockBottom: false,
  danmakuBlockScroll: false,
  danmakuBlockKeywords: '',
  volume: 0.8,
  muted: false,
  playbackRate: 1,
  lightsOut: false,
  forceReducedMotion: false,
});

const VALIDATORS = {
  theme: value => value === 'light' || value === 'dark' || value === 'system',
  danmakuEnabled: value => typeof value === 'boolean',
  danmakuDensity: value => value === 'low' || value === 'medium' || value === 'high',
  danmakuOpacity: value => typeof value === 'number' && Number.isFinite(value) && value >= 30 && value <= 100,
  danmakuFontSize: value => value === 'sm' || value === 'md' || value === 'lg',
  danmakuSpeed: value => typeof value === 'number' && Number.isFinite(value) && value >= 0.6 && value <= 1.6,
  danmakuArea: value => value === 'quarter' || value === 'half' || value === 'three_quarters' || value === 'full',
  danmakuSyncRate: value => typeof value === 'boolean',
  danmakuBlockTop: value => typeof value === 'boolean',
  danmakuBlockBottom: value => typeof value === 'boolean',
  danmakuBlockScroll: value => typeof value === 'boolean',
  danmakuBlockKeywords: value => typeof value === 'string' && value.length <= 240,
  volume: value => typeof value === 'number' && Number.isFinite(value) && value >= 0 && value <= 1,
  muted: value => typeof value === 'boolean',
  playbackRate: value => typeof value === 'number' && Number.isFinite(value) && value >= 0.5 && value <= 2.5,
  lightsOut: value => typeof value === 'boolean',
  forceReducedMotion: value => typeof value === 'boolean',
};

const listeners = new Set();
const warnedStorages = new WeakSet();
let warnedWithoutStorage = false;

function defaultStorage() {
  try {
    return globalThis.localStorage ?? null;
  } catch {
    return null;
  }
}

function isPlainObject(value) {
  return Boolean(value) && typeof value === 'object' && !Array.isArray(value);
}

function isValid(key, value) {
  return VALIDATORS[key] ? VALIDATORS[key](value) : false;
}

function warnOnce(storage, message) {
  if (storage && typeof storage === 'object') {
    if (warnedStorages.has(storage)) return;
    warnedStorages.add(storage);
  } else {
    if (warnedWithoutStorage) return;
    warnedWithoutStorage = true;
  }
  console.warn(`pf-prefs: ${message}`);
}

/** 只保留已知键；非法或缺省项回默认。 */
function sanitize(raw) {
  const result = {...DEFAULTS};
  if (!isPlainObject(raw)) return result;
  for (const key of Object.keys(DEFAULTS)) {
    if (!Object.prototype.hasOwnProperty.call(raw, key)) continue;
    if (isValid(key, raw[key])) result[key] = raw[key];
  }
  return result;
}

function readJson(storage) {
  try {
    const raw = storage?.getItem(PREF_KEY);
    if (!raw) return null;
    return JSON.parse(raw);
  } catch {
    return null;
  }
}

function readLegacyTheme(storage) {
  try {
    const legacy = storage?.getItem(LEGACY_THEME_KEY);
    return VALIDATORS.theme(legacy) ? legacy : null;
  } catch {
    return null;
  }
}

/** 底层写入；返回是否成功。失败只 warn 一次，不影响调用方继续使用新值。 */
export function writePrefs(storage, next) {
  const payload = {schemaVersion: SCHEMA_VERSION, ...sanitize(next)};
  try {
    if (!storage?.setItem) throw new Error('storage unavailable');
    storage.setItem(PREF_KEY, JSON.stringify(payload));
    return true;
  } catch {
    warnOnce(storage, 'cannot persist preferences; the current session still uses the new values.');
    return false;
  }
}

function notify(next) {
  for (const listener of [...listeners]) {
    try {
      listener({...next});
    } catch (error) {
      console.warn('pf-prefs: subscriber failed', error?.message || error);
    }
  }
}

/** 读取完整偏好；旧 `pf-theme` 在缺少 theme 时迁移一次并保留旧键。 */
export function read(storage = defaultStorage()) {
  const stored = readJson(storage);
  const merged = sanitize(stored);
  const storedThemeValid = isPlainObject(stored) && isValid('theme', stored.theme);
  if (!storedThemeValid) {
    const legacy = readLegacyTheme(storage);
    if (legacy) {
      merged.theme = legacy;
      writePrefs(storage, merged);
    }
  }
  return merged;
}

/** 浅合并已知键；非法值忽略（保留当前值）。返回合并后的完整对象。 */
export function update(partial, storage = defaultStorage()) {
  const current = read(storage);
  const next = {...current};
  if (isPlainObject(partial)) {
    for (const key of Object.keys(DEFAULTS)) {
      if (!Object.prototype.hasOwnProperty.call(partial, key)) continue;
      if (isValid(key, partial[key])) next[key] = partial[key];
    }
  }
  writePrefs(storage, next);
  notify(next);
  return next;
}

/** 订阅变更；返回取消函数。同标签页写入与跨标签页 storage 同步都会通知。 */
export function subscribe(listener) {
  listeners.add(listener);
  return () => listeners.delete(listener);
}

/**
 * 监听跨标签页 localStorage `storage` 事件，实时把另一标签页的偏好变化广播到当前页订阅者。
 * 只读取并通知，不回写 localStorage，避免双标签页循环触发；返回安全卸载函数。
 */
export function listenStorageSync(options = {}) {
  const win = options.window ?? globalThis.window;
  const storage = options.storage === undefined ? defaultStorage() : options.storage;
  if (!win?.addEventListener) return () => {};
  const onStorage = event => {
    const key = event?.key ?? null;
    if (key !== null && key !== PREF_KEY && key !== LEGACY_THEME_KEY) return;
    let next;
    if (key === PREF_KEY && typeof event.newValue === 'string') {
      try {
        next = sanitize(JSON.parse(event.newValue));
      } catch {
        next = read(storage);
      }
    } else if (key === LEGACY_THEME_KEY && typeof event.newValue === 'string') {
      const current = read(storage);
      next = VALIDATORS.theme(event.newValue) ? {...current, theme: event.newValue} : current;
    } else if (key === null || event.newValue === null) {
      next = read(storage);
    } else {
      next = read(storage);
    }
    notify(next);
  };
  win.addEventListener('storage', onStorage);
  return () => win.removeEventListener?.('storage', onStorage);
}

/** 清空本应用前缀的键（`pf-` / `pf_`），返回清掉的条数。 */
export function reset(storage = defaultStorage()) {
  const removed = [];
  try {
    const keys = [];
    const length = Number(storage?.length) || 0;
    for (let index = 0; index < length; index += 1) {
      const key = storage.key(index);
      if (typeof key === 'string' && (key.startsWith('pf-') || key.startsWith('pf_'))) keys.push(key);
    }
    for (const key of keys) {
      storage.removeItem(key);
      removed.push(key);
    }
  } catch {
    warnOnce(storage, 'cannot clear local data; nothing else was touched.');
  }
  notify({...DEFAULTS});
  return {removed: removed.length, keys: removed};
}

/** 把“始终减少动效”落到文档根节点；CSS 与弹幕组件都依赖这个属性。 */
export function applyReduceMotion(doc, enabled) {
  const root = doc?.documentElement;
  if (!root) return false;
  if (enabled) root.setAttribute('data-reduce-motion', 'true');
  else root.removeAttribute('data-reduce-motion');
  return Boolean(enabled);
}
