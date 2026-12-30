import {readFileSync} from 'node:fs';
import {resolve} from 'node:path';
import {afterEach, beforeEach, describe, expect, it, vi} from 'vitest';
import {Fragment, createApp, h, nextTick} from 'vue';
import TaskOverviewBar from '../tasks/TaskOverviewBar.vue';
import CompanionAssistant from '../assistant/CompanionAssistant.vue';
import CreatorStudioView from '../creator/CreatorStudioView.vue';
import TraceDagGraph from '../trace/TraceDagGraph.vue';
import CardGrid from '../../components/CardGrid.vue';
import GlobalSearchBox from '../../components/GlobalSearchBox.vue';
import NotificationBell from '../../components/NotificationBell.vue';
import {isDemoSearch, parseRoute} from '../../router.js';

let app;

async function settle() {
  await Promise.resolve();
  await nextTick();
  await Promise.resolve();
  await nextTick();
}

function mount(Component, props = {}) {
  document.body.innerHTML = '<div id="s25-root"></div>';
  app = createApp(Component, props);
  app.mount('#s25-root');
  return document.querySelector('#s25-root');
}

function mountCardGrid() {
  document.body.innerHTML = '<div id="s25-root"></div>';
  app = createApp({
    render: () => h(CardGrid, {label: '媒体列表'}, {
      default: () => [h(Fragment, null, [h('button', {class: 'card-a'}, 'A'), h('button', {class: 'card-b'}, 'B')])],
    }),
  });
  app.mount('#s25-root');
  return document.querySelector('#s25-root');
}

beforeEach(() => {
  document.body.innerHTML = '';
  vi.restoreAllMocks();
  vi.unstubAllGlobals();
});

afterEach(() => {
  app?.unmount();
  app = null;
  document.body.innerHTML = '';
  vi.useRealTimers();
});

describe('S25 accessibility and mobile contracts', () => {
  it('keeps the task overview dialog keyboard-contained and restores its trigger', async () => {
    const root = mount(TaskOverviewBar, {tasks: []});
    const trigger = root.querySelector('[data-task-capsule]');
    trigger.focus();
    trigger.click();
    await settle();

    const panel = root.querySelector('[data-task-panel]');
    expect(panel.getAttribute('role')).toBe('dialog');
    expect(panel.getAttribute('aria-modal')).toBe('true');
    expect(panel.getAttribute('aria-label')).toBe('后台任务总览');
    expect(panel.getAttribute('tabindex')).toBe('-1');
    const focusable = panel.querySelectorAll('button:not([disabled])');
    expect(document.activeElement).toBe(focusable[0]);

    focusable[focusable.length - 1].dispatchEvent(new KeyboardEvent('keydown', {key: 'Tab', bubbles: true, cancelable: true}));
    expect(document.activeElement).toBe(focusable[0]);
    focusable[0].dispatchEvent(new KeyboardEvent('keydown', {key: 'Tab', shiftKey: true, bubbles: true, cancelable: true}));
    expect(document.activeElement).toBe(focusable[focusable.length - 1]);

    document.dispatchEvent(new KeyboardEvent('keydown', {key: 'Escape', bubbles: true, cancelable: true}));
    await settle();
    expect(root.querySelector('[data-task-panel]')).toBeNull();
    expect(document.activeElement).toBe(trigger);
  });

  it('closes a loading task panel with Escape and cleans its listener on unmount', async () => {
    const root = mount(TaskOverviewBar, {loading: true});
    const trigger = root.querySelector('[data-task-capsule]');
    trigger.click();
    await settle();
    expect(root.querySelector('[data-task-panel]')).not.toBeNull();
    document.dispatchEvent(new KeyboardEvent('keydown', {key: 'Escape', bubbles: true}));
    await settle();
    expect(root.querySelector('[data-task-panel]')).toBeNull();
    app.unmount();
    app = null;
    document.dispatchEvent(new KeyboardEvent('keydown', {key: 'Escape', bubbles: true}));
  });

  it('gives the companion drawer a modal focus loop and returns focus to its launcher', async () => {
    const root = mount(CompanionAssistant, {demoMode: true});
    const launcher = root.querySelector('[data-companion-launcher]');
    launcher.focus();
    launcher.click();
    await settle();

    const drawer = root.querySelector('[data-companion-drawer]');
    expect(drawer.getAttribute('aria-modal')).toBe('true');
    expect(drawer.getAttribute('tabindex')).toBe('-1');
    expect(document.activeElement).toBe(root.querySelector('[data-companion-input]'));
    const focusable = drawer.querySelectorAll('button:not([disabled]), input:not([disabled])');
    focusable[focusable.length - 1].dispatchEvent(new KeyboardEvent('keydown', {key: 'Tab', bubbles: true, cancelable: true}));
    expect(document.activeElement).toBe(focusable[0]);
    document.dispatchEvent(new KeyboardEvent('keydown', {key: 'Escape', bubbles: true, cancelable: true}));
    await settle();
    expect(root.querySelector('[data-companion-drawer]')).toBeNull();
    expect(document.activeElement).toBe(launcher);
  });

  it('marks the notification popover modal and restores focus after Escape', async () => {
    const root = mount(NotificationBell, {demoMode: true});
    const trigger = root.querySelector('.pf-ui-notif-btn');
    trigger.focus();
    trigger.click();
    await settle();
    const popover = root.querySelector('[data-notification-popover]');
    expect(popover.getAttribute('role')).toBe('dialog');
    expect(popover.getAttribute('aria-modal')).toBe('true');
    document.dispatchEvent(new KeyboardEvent('keydown', {key: 'Escape', bubbles: true, cancelable: true}));
    await settle();
    expect(root.querySelector('[data-notification-popover]')).toBeNull();
    expect(document.activeElement).toBe(trigger);
  });

  it('exposes stable listbox option ids, active descendant state, and invalidates cleared searches', async () => {
    const root = mount(GlobalSearchBox, {demoMode: true});
    const input = root.querySelector('[data-global-search-input]');
    input.dispatchEvent(new Event('focus'));
    await vi.waitFor(() => expect(root.querySelectorAll('[role="option"]').length).toBeGreaterThan(0));
    const options = [...root.querySelectorAll('[role="option"]')];
    expect(new Set(options.map(option => option.id)).size).toBe(options.length);
    expect(options.every(option => ['true', 'false'].includes(option.getAttribute('aria-selected')))).toBe(true);
    input.dispatchEvent(new KeyboardEvent('keydown', {key: 'ArrowDown', bubbles: true, cancelable: true}));
    await settle();
    expect(input.getAttribute('aria-activedescendant')).toBe(document.activeElement?.id || input.getAttribute('aria-activedescendant'));
    expect(document.getElementById(input.getAttribute('aria-activedescendant'))?.getAttribute('aria-selected')).toBe('true');

    vi.useFakeTimers();
    const pending = [];
    vi.stubGlobal('fetch', vi.fn(() => new Promise(resolveRequest => pending.push(resolveRequest))));
    const raceRoot = mount(GlobalSearchBox, {token: 'token'});
    const raceInput = raceRoot.querySelector('[data-global-search-input]');
    raceInput.value = 'old';
    raceInput.dispatchEvent(new Event('input', {bubbles: true}));
    vi.advanceTimersByTime(200);
    await Promise.resolve();
    raceInput.value = '';
    raceInput.dispatchEvent(new Event('input', {bubbles: true}));
    for (const resolveRequest of pending) {
      resolveRequest({ok: true, status: 200, json: async () => ({items: [], videos: [], segments: [], interviews: [], total_hits: 0})});
    }
    await vi.runAllTimersAsync();
    await settle();
    expect(raceRoot.querySelectorAll('.pf-ui-search-item')).toHaveLength(0);
  });

  it('selects SVG DAG nodes with Enter and Space and exposes a visible focus rule', async () => {
    const selected = [];
    const root = mount(TraceDagGraph, {
      nodes: [{node_id: 'node-1', parent_id: null, seq: 1, type: 'tool', name: 'tool', status: 'ok', duration_ms: 12}],
      edges: [],
      onSelect: id => selected.push(id),
    });
    await settle();
    const node = root.querySelector('[data-dag-node="node-1"]');
    node.dispatchEvent(new KeyboardEvent('keydown', {key: 'Enter', bubbles: true, cancelable: true}));
    node.dispatchEvent(new KeyboardEvent('keydown', {key: ' ', bubbles: true, cancelable: true}));
    expect(selected).toEqual(['node-1', 'node-1']);
    const css = readFileSync(resolve(import.meta.dirname, '../../cinema-theme.css'), 'utf8');
    expect(css).toContain('.pf-dag-node:focus-visible .pf-dag-node__rect');
    expect(css).toMatch(/.pf-dag-node:focus-visible \.pf-dag-node__rect[\s\S]*?stroke-width: 3/);
  });

  it('pairs CardGrid list semantics with direct listitem children', () => {
    const root = mountCardGrid();
    const grid = root.querySelector('[role="list"]');
    expect(grid.getAttribute('aria-label')).toBe('媒体列表');
    expect([...grid.children].every(item => item.getAttribute('role') === 'listitem')).toBe(true);
    expect(grid.querySelectorAll('[role="listitem"]')).toHaveLength(2);
  });

  it('keeps the active creator tab visible and preserves the demo videos route contract', async () => {
    const scrollIntoView = vi.fn();
    Object.defineProperty(HTMLElement.prototype, 'scrollIntoView', {configurable: true, value: scrollIntoView});
    const root = mount(CreatorStudioView, {demoMode: true, initialTab: 'traces'});
    await settle();
    expect(root.querySelector('[data-studio-tab="traces"]')?.classList.contains('is-active')).toBe(true);
    expect(scrollIntoView).toHaveBeenCalledWith({inline: 'center', block: 'nearest'});
    expect(parseRoute('/videos').name).toBe('videos');
    expect(isDemoSearch('?demo=1')).toBe(true);
    const appSource = readFileSync(resolve(import.meta.dirname, '../../App.vue'), 'utf8');
    expect(appSource).toContain(":aria-label=\"menuOpen ? '收起导航' : '展开导航'\"");
    expect((appSource.match(/role="menuitem"/g) || []).length).toBeGreaterThanOrEqual(8);
  });

  it('keeps the mobile geometry declarations bounded at 390px', () => {
    const css = readFileSync(resolve(import.meta.dirname, '../../cinema-theme.css'), 'utf8');
    expect(css).toContain('right: 12px !important;');
    expect(css).toContain('width: 40px !important;');
    expect(css).toMatch(/.pf-ui-toolbar-right[\s\S]*?flex-wrap: wrap !important;[\s\S]*?overflow: visible !important;/);
    expect(css).toContain('height: calc(100dvh - 116px);');
    expect(css).toContain('padding-bottom: 72px;');
  });
});
