// @vitest-environment jsdom
import {createApp, nextTick} from 'vue';
import {afterEach, beforeEach, describe, expect, it, vi} from 'vitest';
import DualPaneWorkbench from '../workbench/DualPaneWorkbench.vue';
import TraceStudioView from '../trace/TraceStudioView.vue';
import AssistantStudioView from '../assistant/AssistantStudioView.vue';
import MemoryManagerPanel from '../assistant/MemoryManagerPanel.vue';
import CreatorStudioView from '../creator/CreatorStudioView.vue';
import {resetSharedDemoState} from '../demo/demoData.js';

let activeApp = null;

async function settle(rounds = 8) {
  for (let i = 0; i < rounds; i += 1) {
    await Promise.resolve();
    await nextTick();
  }
}

function mountComp(component, props = {}) {
  document.body.innerHTML = '<div id="s14-root"></div>';
  activeApp = createApp(component, props);
  activeApp.mount('#s14-root');
  return document.getElementById('s14-root');
}

describe('S14 UI P0 fixes, Cinema polish, Trace 2.0, Assistant 2.0 & Memory 2.0', () => {
  beforeEach(() => {
    resetSharedDemoState();
    localStorage.clear();
  });

  afterEach(() => {
    activeApp?.unmount();
    activeApp = null;
    vi.restoreAllMocks();
  });

  it('mounts watch-page CommentThread, fixes full-assistant button, supports lights-out & danmaku search', async () => {
    const emittedAssistant = [];
    const root = mountComp(DualPaneWorkbench, {
      demoMode: true,
      onOpenAssistant: payload => emittedAssistant.push(payload),
    });
    await settle();

    const select = root.querySelector('[data-workbench-source-select]');
    const courseOpt = [...select.querySelectorAll('option')].find(o => o.textContent.includes('[课程]'));
    expect(courseOpt).toBeTruthy();
    select.value = courseOpt.value;
    select.dispatchEvent(new Event('change', { bubbles: true }));
    await settle();

    // Watch-page comments section is mounted
    expect(root.querySelector('[data-watch-comment-section]')).not.toBeNull();

    // Full assistant button emits __FULL__ so App.vue routes directly to /assistant
    root.querySelector('[data-docked-open-full-assistant]').click();
    await settle(2);
    expect(emittedAssistant[0]).toBe('__FULL__');

    // Lights-out mode toggles cleanly
    root.querySelector('[data-workbench-lights-out]').click();
    await settle(2);
    expect(root.querySelector('.pf-dual-shell.is-lights-out')).not.toBeNull();

    // Snapshot button captures current timestamp marker
    root.querySelector('[data-workbench-snapshot]').click();
    await settle(2);
    expect(root.querySelector('[data-captured-frame]')).not.toBeNull();

    // Danmu drawer search input filters items
    root.querySelector('[data-danmu-drawer-toggle]').click();
    await settle(2);
    expect(root.querySelector('[data-danmu-drawer-search]')).not.toBeNull();
  });

  it('supports Trace Studio 2.0 A/B compare, bottleneck highlight & BLOCKED filter', async () => {
    const root = mountComp(TraceStudioView, { demoMode: true });
    await vi.waitFor(() => {
      expect(root.querySelector('[data-trace-bottleneck]')).not.toBeNull();
      expect(root.querySelector('[data-trace-filter-blocked]')).not.toBeNull();
    });

    root.querySelector('[data-trace-view="compare"]').click();
    await vi.waitFor(() => {
      expect(root.querySelector('[data-trace-compare-panel]')).not.toBeNull();
      expect(root.querySelector('[data-trace-compare-result]')).not.toBeNull();
    });
  });

  it('supports Assistant Studio 2.0 slash commands and MemoryManagerPanel global toggle + weakness import', async () => {
    const root = mountComp(AssistantStudioView, { demoMode: true });
    await settle();

    const input = root.querySelector('[data-assistant-composer-input]');
    input.value = '/';
    input.dispatchEvent(new Event('input', { bubbles: true }));
    await settle(3);
    expect(root.querySelector('[data-slash-commands]')).not.toBeNull();
    root.querySelector('.pf-slash-item').click();
    await settle(2);
    expect(input.value.length).toBeGreaterThan(4);
    activeApp.unmount();
    activeApp = null;

    const memRoot = mountComp(MemoryManagerPanel, { demoMode: true });
    await settle();
    const toggle = memRoot.querySelector('[data-memory-global-toggle]');
    expect(toggle.textContent).toContain('已开启');
    toggle.click();
    await settle();
    expect(toggle.textContent).toContain('已暂停');

    memRoot.querySelector('[data-memory-weakness-btn]').click();
    await settle();
    expect(memRoot.querySelector('[data-weakness-suggestions]')).not.toBeNull();
  });

  it('renders CreatorStudioView 7-day trend chart, clickable watch KPI & multi-P series manager', async () => {
    const tabChanges = [];
    const root = mountComp(CreatorStudioView, {
      demoMode: true,
      initialTab: 'overview',
      onTabChange: tab => tabChanges.push(tab),
    });
    await settle();

    expect(root.querySelector('[data-creator-daily-trend]')).not.toBeNull();
    root.querySelector('[data-kpi-jump-watch]').click();
    await settle();
    expect(tabChanges).toContain('watch');

    root.querySelector('[data-studio-tab="manage"]').click();
    await settle();
    expect(root.querySelector('[data-creator-series-manager]')).not.toBeNull();
    const titleInput = root.querySelector('[data-series-title-input]');
    titleInput.value = 'S14 分布式合集';
    titleInput.dispatchEvent(new Event('input', { bubbles: true }));
    await settle(2);
    root.querySelector('[data-series-create-btn]').closest('form').dispatchEvent(new Event('submit', { bubbles: true, cancelable: true }));
    await settle();
    expect(root.textContent).toContain('S14 分布式合集');
  });
});
