import {afterEach,beforeEach,describe,expect,test,vi} from 'vitest';
import {
  applyReduceMotion,
  DEFAULTS,
  PREF_KEY,
  read,
  reset,
  SCHEMA_VERSION,
  subscribe,
  update,
} from './prefs.js';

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

function storedPrefs(values) {
  return JSON.stringify({schemaVersion: SCHEMA_VERSION, ...values});
}

beforeEach(() => {
  document.documentElement.removeAttribute('data-reduce-motion');
});
afterEach(() => {
  vi.restoreAllMocks();
});

describe('read', () => {
  test('empty storage returns the full defaults', () => {
    const storage = memoryStorage();
    expect(read(storage)).toEqual(DEFAULTS);
    expect(storage.dump()).toEqual({});
  });

  test('valid values are merged and unknown keys are dropped', () => {
    const storage = memoryStorage({
      [PREF_KEY]: storedPrefs({theme: 'dark', volume: 0.35, muted: true, unknown: 'kept?'}),
    });
    expect(read(storage)).toEqual({...DEFAULTS, theme: 'dark', volume: 0.35, muted: true});
    expect(read(storage)).not.toHaveProperty('unknown');
  });

  test('type mismatches fall back per key without throwing', () => {
    const storage = memoryStorage({
      [PREF_KEY]: storedPrefs({
        theme: 2,
        danmakuEnabled: 'false',
        danmakuDensity: 'ultra',
        volume: '0.4',
        muted: 0,
        forceReducedMotion: 'yes',
      }),
    });
    expect(read(storage)).toEqual(DEFAULTS);
  });

  test('volume outside 0–1 falls back to the default', () => {
    const high = memoryStorage({[PREF_KEY]: storedPrefs({volume: 1.4})});
    const low = memoryStorage({[PREF_KEY]: storedPrefs({volume: -0.2})});
    expect(read(high).volume).toBe(DEFAULTS.volume);
    expect(read(low).volume).toBe(DEFAULTS.volume);
    expect(read(memoryStorage({[PREF_KEY]: storedPrefs({volume: 0})})).volume).toBe(0);
    expect(read(memoryStorage({[PREF_KEY]: storedPrefs({volume: 1})})).volume).toBe(1);
  });

  test('corrupt JSON and a throwing storage both return defaults', () => {
    expect(read(memoryStorage({[PREF_KEY]: '{not-json'}))).toEqual(DEFAULTS);
    const denied = {
      getItem() { throw new Error('denied'); },
      setItem() { throw new Error('denied'); },
      removeItem() {},
      length: 0,
      key: () => null,
    };
    expect(read(denied)).toEqual(DEFAULTS);
  });
});

describe('update', () => {
  test('shallow merge writes schemaVersion and returns the full object', () => {
    const storage = memoryStorage();
    const next = update({volume: 0.25, danmakuDensity: 'low'}, storage);
    expect(next).toEqual({...DEFAULTS, volume: 0.25, danmakuDensity: 'low'});
    const stored = JSON.parse(storage.getItem(PREF_KEY));
    expect(stored.schemaVersion).toBe(SCHEMA_VERSION);
    expect(stored.volume).toBe(0.25);
    expect(stored.danmakuEnabled).toBe(true);
  });

  test('unknown keys and invalid values are ignored while valid ones apply', () => {
    const storage = memoryStorage();
    const next = update({volume: 'loud', muted: true, nope: 1}, storage);
    expect(next).toEqual({...DEFAULTS, muted: true});
    expect(read(storage)).toEqual(next);
  });

  test('a storage that throws warns once and still returns the new value', () => {
    const warn = vi.spyOn(console, 'warn').mockImplementation(() => {});
    const storage = {
      getItem: () => null,
      setItem() { throw new Error('quota'); },
      removeItem() {},
      length: 0,
      key: () => null,
    };
    expect(update({theme: 'dark'}, storage).theme).toBe('dark');
    expect(update({volume: 0.1}, storage).volume).toBe(0.1);
    expect(warn).toHaveBeenCalledTimes(1);
  });
});

describe('subscribe', () => {
  test('notifies with the merged object and stops after unsubscribe', () => {
    const storage = memoryStorage();
    const seen = vi.fn();
    const stop = subscribe(seen);
    update({muted: true}, storage);
    expect(seen).toHaveBeenLastCalledWith({...DEFAULTS, muted: true});
    stop();
    update({muted: false}, storage);
    expect(seen).toHaveBeenCalledTimes(1);
  });
});

describe('migration', () => {
  test('legacy pf-theme is copied into pf-prefs once and the old key is kept', () => {
    const storage = memoryStorage({'pf-theme': 'dark'});
    expect(read(storage).theme).toBe('dark');
    const stored = JSON.parse(storage.getItem(PREF_KEY));
    expect(stored.schemaVersion).toBe(SCHEMA_VERSION);
    expect(stored.theme).toBe('dark');
    expect(storage.getItem('pf-theme')).toBe('dark');
    // 第二次读取不再重写：手动改掉 prefs 后应被尊重。
    storage.setItem(PREF_KEY, storedPrefs({theme: 'light'}));
    expect(read(storage).theme).toBe('light');
  });

  test('legacy pf-theme is ignored when pf-prefs already has a valid theme', () => {
    const storage = memoryStorage({
      [PREF_KEY]: storedPrefs({theme: 'light'}),
      'pf-theme': 'dark',
    });
    expect(read(storage).theme).toBe('light');
  });

  test('an unsupported schemaVersion keeps recognised keys and defaults the rest', () => {
    const storage = memoryStorage({
      [PREF_KEY]: JSON.stringify({schemaVersion: 99, theme: 'dark', volume: 'loud', muted: true}),
    });
    expect(read(storage)).toEqual({...DEFAULTS, theme: 'dark', muted: true});
  });
});

describe('reset', () => {
  test('removes only pf-/pf_ keys and reports how many were cleared', () => {
    const storage = memoryStorage({
      [PREF_KEY]: storedPrefs({theme: 'dark'}),
      'pf-theme': 'dark',
      pf_reviewed_media: '["a"]',
      'other-app': 'keep',
      pfx: 'keep too',
    });
    const result = reset(storage);
    expect(result.removed).toBe(3);
    expect(result.keys.sort()).toEqual(['pf-prefs', 'pf-theme', 'pf_reviewed_media'].sort());
    expect(storage.dump()).toEqual({'other-app': 'keep', pfx: 'keep too'});
  });

  test('reset notifies subscribers with defaults', () => {
    const storage = memoryStorage({[PREF_KEY]: storedPrefs({theme: 'dark'})});
    const seen = vi.fn();
    const stop = subscribe(seen);
    reset(storage);
    expect(seen).toHaveBeenLastCalledWith(DEFAULTS);
    stop();
  });
});

describe('applyReduceMotion', () => {
  test('toggles the root attribute without touching other attributes', () => {
    document.documentElement.setAttribute('data-theme', 'dark');
    expect(applyReduceMotion(document, true)).toBe(true);
    expect(document.documentElement.getAttribute('data-reduce-motion')).toBe('true');
    expect(document.documentElement.getAttribute('data-theme')).toBe('dark');
    expect(applyReduceMotion(document, false)).toBe(false);
    expect(document.documentElement.hasAttribute('data-reduce-motion')).toBe(false);
  });
});
