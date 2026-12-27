import {afterEach,beforeEach,describe,expect,test,vi} from 'vitest';
import {createApp,h,nextTick,ref} from 'vue';
import SettingsDrawer from './SettingsDrawer.vue';
import {DEFAULTS} from '../lib/prefs.js';

let app;

function mount({open = true, prefs = {}} = {}) {
  document.body.innerHTML = '<div id="root"></div>';
  const state = ref({...DEFAULTS, ...prefs});
  const updates = [];
  const closes = [];
  const cleared = [];
  app = createApp({
    setup() {
      return () => h(SettingsDrawer, {
        open,
        prefs: state.value,
        reviewedCount: 3,
        onUpdate: patch => { updates.push(patch); state.value = {...state.value, ...patch}; },
        onClose: () => { closes.push(true); },
        onCleared: count => { cleared.push(count); },
      });
    },
  });
  app.mount('#root');
  return {state, updates, closes, cleared};
}

async function settle() {
  for (let index = 0; index < 5; index += 1) await nextTick();
}

function tab(label) {
  return [...document.querySelectorAll('.settings-tab')].find(item => item.textContent.includes(label));
}

function byLabel(text) {
  return [...document.querySelectorAll('.settings-panel label')].find(item => item.textContent.includes(text));
}

beforeEach(() => {
  localStorage.clear();
  document.documentElement.removeAttribute('data-reduce-motion');
});
afterEach(() => {
  app?.unmount();
  app = null;
  vi.restoreAllMocks();
});

describe('SettingsDrawer', () => {
  test('renders a modal dialog, focuses the close button and exposes four groups', async () => {
    mount();
    await settle();
    const dialog = document.querySelector('[role="dialog"]');
    expect(dialog).not.toBeNull();
    expect(dialog.getAttribute('aria-modal')).toBe('true');
    expect(dialog.getAttribute('aria-labelledby')).toBe('settings-title');
    expect(document.activeElement).toBe(document.querySelector('.settings-close'));
    const tabs = [...document.querySelectorAll('[role="tab"]')];
    expect(tabs.map(item => item.textContent.trim())).toEqual(['外观', '播放与弹幕', '数据与隐私', '快捷键']);
    expect(tabs[0].getAttribute('aria-selected')).toBe('true');
    expect(tabs[0].getAttribute('tabindex')).toBe('0');
    expect(tabs[1].getAttribute('tabindex')).toBe('-1');
    expect(document.querySelector('[role="radiogroup"]')).not.toBeNull();
  });

  test('Escape asks the parent to close', async () => {
    const {closes} = mount();
    await settle();
    document.dispatchEvent(new KeyboardEvent('keydown', {key: 'Escape', bubbles: true, cancelable: true}));
    expect(closes).toHaveLength(1);
  });

  test('Tab is trapped inside the drawer and Shift+Tab wraps backwards', async () => {
    mount();
    await settle();
    const dialog = document.querySelector('.settings-drawer');
    const radios = [...dialog.querySelectorAll('input[type="radio"]')];
    radios.at(-1).focus();
    radios.at(-1).dispatchEvent(new KeyboardEvent('keydown', {key: 'Tab', bubbles: true, cancelable: true}));
    expect(document.activeElement).toBe(document.querySelector('.settings-close'));
    document.querySelector('.settings-close').dispatchEvent(
      new KeyboardEvent('keydown', {key: 'Tab', shiftKey: true, bubbles: true, cancelable: true}),
    );
    expect(document.activeElement).toBe(radios.at(-1));
  });

  test('appearance radios emit the selected theme', async () => {
    const {updates} = mount();
    await settle();
    const dark = [...document.querySelectorAll('input[name="settings-theme"]')].find(input => input.value === 'dark');
    dark.checked = true;
    dark.dispatchEvent(new Event('change', {bubbles: true}));
    expect(updates.at(-1)).toEqual({theme: 'dark'});
  });

  test('playback controls emit volume, mute, danmaku and density values', async () => {
    const {updates} = mount();
    await settle();
    tab('播放与弹幕').click();
    await settle();

    const range = document.querySelector('#settings-volume');
    range.value = '35';
    range.dispatchEvent(new Event('input', {bubbles: true}));
    expect(updates.at(-1)).toEqual({volume: 0.35});

    const mute = byLabel('默认静音').querySelector('input');
    mute.checked = true;
    mute.dispatchEvent(new Event('change', {bubbles: true}));
    expect(updates.at(-1)).toEqual({muted: true});

    const danmaku = byLabel('弹幕默认开').querySelector('input');
    danmaku.checked = false;
    danmaku.dispatchEvent(new Event('change', {bubbles: true}));
    expect(updates.at(-1)).toEqual({danmakuEnabled: false});

    const density = document.querySelector('#settings-density');
    density.value = 'high';
    density.dispatchEvent(new Event('change', {bubbles: true}));
    expect(updates.at(-1)).toEqual({danmakuDensity: 'high'});

    const reduce = byLabel('始终减少动效').querySelector('input');
    reduce.checked = true;
    reduce.dispatchEvent(new Event('change', {bubbles: true}));
    expect(updates.at(-1)).toEqual({forceReducedMotion: true});
  });

  test('data group shows the local count, requires confirmation and clears only app keys', async () => {
    localStorage.setItem('pf-theme', 'dark');
    localStorage.setItem('pf-prefs', JSON.stringify({schemaVersion: 1, theme: 'dark'}));
    localStorage.setItem('other-app', 'keep');
    const {cleared} = mount();
    await settle();
    tab('数据与隐私').click();
    await settle();
    expect(document.body.textContent).toContain('3 条');
    expect(document.body.textContent).toContain('只清本机浏览器');

    const clear = [...document.querySelectorAll('.settings-panel button')].find(item => item.textContent === '清空本机数据');
    clear.click();
    await settle();
    expect(document.querySelector('[aria-label="确认清空本机数据"]')).not.toBeNull();
    const confirm = [...document.querySelectorAll('[aria-label="确认清空本机数据"] button')].find(item => item.textContent === '确认清空');
    confirm.click();
    await settle();

    expect(cleared).toEqual([2]);
    expect(localStorage.getItem('pf-theme')).toBeNull();
    expect(localStorage.getItem('pf-prefs')).toBeNull();
    expect(localStorage.getItem('other-app')).toBe('keep');
    expect(document.body.textContent).toContain('已清空 2 项本机数据');
  });

  test('left groups move with arrow keys and keep focus on the tab', async () => {
    mount();
    await settle();
    const first = tab('外观');
    first.focus();
    first.dispatchEvent(new KeyboardEvent('keydown', {key: 'ArrowDown', bubbles: true, cancelable: true}));
    await settle();
    expect(tab('播放与弹幕').getAttribute('aria-selected')).toBe('true');
    expect(document.activeElement).toBe(tab('播放与弹幕'));
    document.activeElement.dispatchEvent(new KeyboardEvent('keydown', {key: 'End', bubbles: true, cancelable: true}));
    await settle();
    expect(tab('快捷键').getAttribute('aria-selected')).toBe('true');
  });
});
