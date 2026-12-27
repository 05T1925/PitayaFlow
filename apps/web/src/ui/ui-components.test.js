import {afterEach,describe,expect,test,vi} from 'vitest';
import {createApp,h} from 'vue';
import BaseButton from './BaseButton.vue';
import Tag from './Tag.vue';
import Skeleton from './Skeleton.vue';
import EmptyState from './EmptyState.vue';

let app;
function mount(root) {
  document.body.innerHTML = '<div id="root"></div>';
  app = createApp(root);
  app.mount('#root');
  return document.querySelector('#root');
}
afterEach(() => { app?.unmount(); app = null; });

describe('BaseButton', () => {
  test('primary variant is cosmetic only and disabled blocks the click handler', () => {
    const onClick = vi.fn();
    mount({setup: () => () => h(BaseButton, {variant: 'primary', disabled: true, onClick}, () => '保存')});
    const button = document.querySelector('button.ui-btn');
    expect(button.className).toContain('ui-btn--primary');
    expect(button.disabled).toBe(true);
    button.click();
    expect(onClick).not.toHaveBeenCalled();
  });

  test('block + sm modifiers keep an explicit type so forms do not submit by accident', () => {
    mount({setup: () => () => h(BaseButton, {size: 'sm', block: true}, () => '次要操作')});
    const button = document.querySelector('button.ui-btn');
    expect(button.getAttribute('type')).toBe('button');
    expect(button.className).toContain('ui-btn--block');
    expect(button.className).toContain('ui-btn--sm');
  });
});

describe('Tag / Skeleton / EmptyState', () => {
  test('tag tone maps to a semantic class and renders its slot', () => {
    mount({setup: () => () => h(Tag, {tone: 'warn'}, () => '待确认')});
    const tag = document.querySelector('.ui-tag');
    expect(tag.className).toContain('ui-tag--warn');
    expect(tag.textContent).toBe('待确认');
  });

  test('skeleton renders the requested number of bars and stays out of the a11y tree', () => {
    mount({setup: () => () => h(Skeleton, {variant: 'title', count: 3})});
    const root = document.querySelector('.ui-skeleton');
    expect(root.getAttribute('aria-hidden')).toBe('true');
    expect(root.querySelectorAll('.ui-skeleton__bar')).toHaveLength(3);
  });

  test('empty state renders title, description and action slot', () => {
    mount({setup: () => () => h(EmptyState, {title: '还没有私有媒体', description: '上传后开始复盘', icon: 'upload'},
      {default: () => h('span', null, '上传入口')})});
    const empty = document.querySelector('.empty');
    expect(empty.textContent).toContain('还没有私有媒体');
    expect(empty.textContent).toContain('上传后开始复盘');
    expect(empty.querySelector('.empty-actions').textContent).toContain('上传入口');
  });
});
