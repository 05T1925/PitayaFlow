// @vitest-environment jsdom
import {createApp, nextTick} from 'vue';
import {afterEach, beforeEach, describe, expect, it} from 'vitest';
import AssistantStudioView from '../assistant/AssistantStudioView.vue';
import TraceStudioView from '../trace/TraceStudioView.vue';
import CreatorSpaceView from '../community/CreatorSpaceView.vue';
import {resetSharedDemoState} from '../demo/demoData.js';

let app = null;

async function settle(rounds = 8) {
  for (let i = 0; i < rounds; i += 1) {
    await Promise.resolve();
    await nextTick();
  }
}

function mount(component, props = {}) {
  document.body.innerHTML = '<div id="s15-root"></div>';
  app = createApp(component, props);
  app.mount('#s15-root');
  return document.getElementById('s15-root');
}

describe('S15 前端交互精雕', () => {
  beforeEach(() => resetSharedDemoState());
  afterEach(() => {
    app?.unmount();
    app = null;
  });

  it('renders assistant markdown safely and maps slash command keyboard selection', async () => {
    const root = mount(AssistantStudioView, {demoMode: true});
    await settle();
    const input = root.querySelector('[data-assistant-composer-input]');
    input.value = '**粗体**\n- 列表\n[01:30]';
    input.dispatchEvent(new Event('input', {bubbles: true}));
    input.dispatchEvent(new KeyboardEvent('keydown', {key: 'Enter', bubbles: true}));
    await settle(14);
    expect(root.textContent).toContain('粗体');
    expect(root.querySelector('.pf-assistant-markdown-list')).not.toBeNull();
    expect(root.querySelector('.pf-inline-timestamp')).not.toBeNull();

    input.value = '/danmu';
    input.dispatchEvent(new Event('input', {bubbles: true}));
    input.dispatchEvent(new KeyboardEvent('keydown', {key: 'Enter', bubbles: true}));
    await settle(10);
    const userMessages = [...root.querySelectorAll('.pf-assistant-msg.is-user')];
    expect(userMessages.at(-1)?.textContent).not.toContain('/danmu');
  });

  it('shows deterministic trace analytics and dims non-selected DAG span types', async () => {
    const root = mount(TraceStudioView, {demoMode: true});
    await settle(14);
    expect(root.querySelector('[data-trace-analytics]')).not.toBeNull();
    expect(root.querySelectorAll('.pf-trace-analytics__day').length).toBe(30);
    const modelFilter = [...root.querySelectorAll('.pf-trace-bottleneck-bar .pf-chip-btn')]
      .find(button => button.textContent.includes('模型'));
    modelFilter?.click();
    await settle(3);
    const dagNodes = [...root.querySelectorAll('[data-dag-node]')];
    expect(dagNodes.some(node => node.style.opacity === '0.28')).toBe(true);
  });

  it('keeps empty demo folders empty and toggles membership from favorite cards', async () => {
    const root = mount(CreatorSpaceView, {demoMode: true, userId: 201});
    await settle(12);
    root.querySelector('[data-space-tab="favorites"]')?.click();
    await settle(3);
    const input = root.querySelector('[data-new-folder-input]');
    input.value = '空文件夹';
    input.dispatchEvent(new Event('input', {bubbles: true}));
    input.closest('form')?.dispatchEvent(new Event('submit', {bubbles: true, cancelable: true}));
    await settle(3);
    const folders = [...root.querySelectorAll('[data-favorite-folders] .pf-chip-btn')];
    const emptyFolder = folders.at(-1);
    emptyFolder?.click();
    await settle(3);
    expect(root.textContent).toContain('暂无收藏记录');

    root.querySelector('[data-favorite-folders] .pf-chip-btn')?.click();
    await settle(2);
    const select = root.querySelector('.pf-folder-select');
    expect(select).not.toBeNull();
    const emptyOption = [...select.options].find(option => option.textContent.includes('空文件夹'));
    expect(emptyOption).not.toBeUndefined();
    select.value = emptyOption.value;
    select.dispatchEvent(new Event('change', {bubbles: true}));
    await settle(3);
    expect(root.textContent).toContain('已加入收藏夹');
  });
});
