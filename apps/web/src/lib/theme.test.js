import {existsSync,readFileSync} from 'node:fs';
import {resolve} from 'node:path';
import {beforeEach,describe,expect,test,vi} from 'vitest';
import {
  applyTheme,
  createThemeController,
  normalizeTheme,
  readTheme,
  resolveTheme,
  THEME_KEY,
  writeTheme,
} from './theme.js';
import {PREF_KEY, read as readPrefs} from './prefs.js';

// vitest 的 root 是 apps/web，但从仓库根直接跑时 cwd 会不同；两处都探测一次。
const indexHtmlPath = [resolve(process.cwd(), 'index.html'), resolve(process.cwd(), 'apps/web/index.html')]
  .find(candidate => existsSync(candidate));
const indexHtml = readFileSync(indexHtmlPath, 'utf8');

function memoryStorage(initial = {}) {
  const map = new Map(Object.entries(initial));
  return {
    get length() { return map.size; },
    key: index => [...map.keys()][index] ?? null,
    getItem: key => (map.has(key) ? map.get(key) : null),
    setItem: (key, value) => map.set(key, String(value)),
    removeItem: key => map.delete(key),
    dump: () => Object.fromEntries(map),
  };
}

function fakeMedia(initial) {
  const listeners = new Set();
  return {
    matches: initial,
    addEventListener: (type, listener) => listeners.add(listener),
    removeEventListener: (type, listener) => listeners.delete(listener),
    dispatch(matches) {
      this.matches = matches;
      for (const listener of listeners) listener({matches});
    },
    listenerCount: () => listeners.size,
  };
}

function readFirstPaint({prefs = null, legacy = null, systemDark = false, denyStorage = false}) {
  const script = indexHtml.match(/<script>([\s\S]*?)<\/script>/)[1];
  const attributes = {};
  const documentElement = {
    setAttribute: (name, value) => { attributes[name] = value; },
    removeAttribute: name => { delete attributes[name]; },
  };
  const window = {
    localStorage: {
      getItem(key) {
        if (denyStorage) throw new Error('storage denied');
        if (key === 'pf-prefs') return prefs ? JSON.stringify(prefs) : null;
        if (key === 'pf-theme') return legacy;
        return null;
      },
    },
    matchMedia: () => ({matches: systemDark}),
  };
  new Function('window', 'document', script)(window, {documentElement});
  return attributes;
}

beforeEach(() => {
  document.documentElement.removeAttribute('data-theme');
  document.documentElement.style.colorScheme = '';
});

describe('theme preference resolution', () => {
  test('missing or invalid values fall back to system, explicit values stay', () => {
    expect(normalizeTheme(undefined)).toBe('system');
    expect(normalizeTheme(null)).toBe('system');
    expect(normalizeTheme('sepia')).toBe('system');
    expect(normalizeTheme('light')).toBe('light');
    expect(normalizeTheme('dark')).toBe('dark');
  });

  test('system resolves from matchMedia, explicit preference ignores the system', () => {
    expect(resolveTheme('system', true)).toBe('dark');
    expect(resolveTheme('system', false)).toBe('light');
    expect(resolveTheme('dark', false)).toBe('dark');
    expect(resolveTheme('light', true)).toBe('light');
  });

  test('applyTheme always writes an explicit data-theme and syncs color-scheme', () => {
    expect(applyTheme(document, 'dark')).toBe('dark');
    expect(document.documentElement.getAttribute('data-theme')).toBe('dark');
    expect(document.documentElement.style.colorScheme).toBe('dark');
    applyTheme(document, 'light');
    expect(document.documentElement.getAttribute('data-theme')).toBe('light');
    expect(document.documentElement.style.colorScheme).toBe('light');
  });
});

describe('theme controller', () => {
  test('fresh install defaults to system and applies an explicit resolved theme', () => {
    const storage = memoryStorage();
    const media = fakeMedia(false);
    const controller = createThemeController({document, storage, matchMedia: () => media});
    expect(controller.get()).toEqual({preference: 'system', resolved: 'light'});
    expect(document.documentElement.getAttribute('data-theme')).toBe('light');
    expect(storage.getItem(THEME_KEY)).toBeNull();
    controller.destroy();
  });

  test('a stored dark preference is applied on start without being overwritten', () => {
    const storage = memoryStorage({[THEME_KEY]: 'dark'});
    const media = fakeMedia(false);
    const controller = createThemeController({document, storage, matchMedia: () => media});
    expect(controller.get()).toEqual({preference: 'dark', resolved: 'dark'});
    expect(document.documentElement.getAttribute('data-theme')).toBe('dark');
    // 旧键保留，同时迁移进 pf-prefs。
    expect(storage.getItem(THEME_KEY)).toBe('dark');
    expect(JSON.parse(storage.getItem(PREF_KEY)).theme).toBe('dark');
    expect(readPrefs(storage).theme).toBe('dark');
    controller.destroy();
  });

  test('an invalid stored value falls back to system and follows the system', () => {
    const storage = memoryStorage({[THEME_KEY]: 'sepia'});
    const media = fakeMedia(true);
    const controller = createThemeController({document, storage, matchMedia: () => media});
    expect(controller.get().preference).toBe('system');
    expect(document.documentElement.getAttribute('data-theme')).toBe('dark');
    controller.destroy();
  });

  test('system preference follows matchMedia changes and notifies subscribers', () => {
    const storage = memoryStorage({[THEME_KEY]: 'system'});
    const media = fakeMedia(false);
    const controller = createThemeController({document, storage, matchMedia: () => media});
    const seen = vi.fn();
    controller.subscribe(seen);
    media.dispatch(true);
    expect(document.documentElement.getAttribute('data-theme')).toBe('dark');
    expect(seen).toHaveBeenLastCalledWith({preference: 'system', resolved: 'dark'});
    media.dispatch(false);
    expect(document.documentElement.getAttribute('data-theme')).toBe('light');
    controller.destroy();
  });

  test('an explicit preference stops following the system until system is chosen again', () => {
    const storage = memoryStorage({[THEME_KEY]: 'dark'});
    const media = fakeMedia(false);
    const controller = createThemeController({document, storage, matchMedia: () => media});
    media.dispatch(false);
    expect(document.documentElement.getAttribute('data-theme')).toBe('dark');
    controller.set('system');
    expect(JSON.parse(storage.getItem(PREF_KEY)).theme).toBe('system');
    expect(storage.getItem(THEME_KEY)).toBe('dark');
    expect(document.documentElement.getAttribute('data-theme')).toBe('light');
    media.dispatch(true);
    expect(document.documentElement.getAttribute('data-theme')).toBe('dark');
    controller.destroy();
  });

  test('selecting a theme persists it so a reload keeps the same preference', () => {
    const storage = memoryStorage();
    const media = fakeMedia(false);
    const first = createThemeController({document, storage, matchMedia: () => media});
    first.set('light');
    expect(JSON.parse(storage.getItem(PREF_KEY)).theme).toBe('light');
    first.destroy();
    document.documentElement.removeAttribute('data-theme');
    const second = createThemeController({document, storage, matchMedia: () => media});
    expect(second.get()).toEqual({preference: 'light', resolved: 'light'});
    expect(document.documentElement.getAttribute('data-theme')).toBe('light');
    second.destroy();
  });

  test('localStorage that throws does not block switching or startup', () => {
    const storage = {
      getItem() { throw new Error('denied'); },
      setItem() { throw new Error('denied'); },
    };
    expect(readTheme(storage)).toBe('system');
    expect(writeTheme(storage, 'dark')).toBe(false);
    const controller = createThemeController({document, storage, matchMedia: () => fakeMedia(false)});
    expect(controller.get().preference).toBe('system');
    expect(controller.set('dark')).toEqual({preference: 'dark', resolved: 'dark'});
    expect(document.documentElement.getAttribute('data-theme')).toBe('dark');
    controller.destroy();
  });
});

describe('first-paint inline script', () => {
  test('runs before the module entry and sets an explicit theme from storage', () => {
    const inline = indexHtml.indexOf('<script>');
    const moduleScript = indexHtml.indexOf('type="module"');
    expect(inline).toBeGreaterThan(-1);
    expect(moduleScript).toBeGreaterThan(inline);
    expect(indexHtml.indexOf('</head>')).toBeGreaterThan(inline);
    expect(indexHtml.indexOf('<body>')).toBeGreaterThan(inline);
    expect(readFirstPaint({legacy: 'dark'})['data-theme']).toBe('dark');
    expect(readFirstPaint({legacy: 'light', systemDark: true})['data-theme']).toBe('light');
  });

  test('invalid storage and denied storage fall back to system without throwing', () => {
    expect(readFirstPaint({legacy: 'sepia', systemDark: true})['data-theme']).toBe('dark');
    expect(readFirstPaint({legacy: 'sepia', systemDark: false})['data-theme']).toBe('light');
    expect(readFirstPaint({denyStorage: true, systemDark: true})['data-theme']).toBe('dark');
    expect(readFirstPaint({denyStorage: true, systemDark: false})['data-theme']).toBe('light');
  });

  test('reads the same pf-prefs source as the runtime and honours reduce-motion', () => {
    const prefs = {schemaVersion: 1, theme: 'dark', forceReducedMotion: true};
    const attributes = readFirstPaint({prefs, legacy: 'light'});
    expect(attributes['data-theme']).toBe('dark');
    expect(attributes['data-reduce-motion']).toBe('true');
    expect(readFirstPaint({prefs: {schemaVersion: 1, theme: 'light'}, legacy: 'dark'})['data-theme']).toBe('light');
  });

  test('a prefs theme wins over the legacy key for both runtime and first paint', () => {
    const storage = memoryStorage({[PREF_KEY]: JSON.stringify({schemaVersion: 1, theme: 'light'}), [THEME_KEY]: 'dark'});
    expect(readTheme(storage)).toBe('light');
    expect(readFirstPaint({prefs: {schemaVersion: 1, theme: 'light'}, legacy: 'dark'})['data-theme']).toBe('light');
  });
});
