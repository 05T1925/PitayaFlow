import {afterEach,describe,expect,test} from 'vitest';
import {createApp,h,nextTick,ref} from 'vue';
import SectionTabs from './SectionTabs.vue';
import CardGrid from './CardGrid.vue';
import VideoCard from './VideoCard.vue';

let app;
function mount(render) {
  document.body.innerHTML = '<div id="root"></div>';
  app = createApp({render});
  app.mount('#root');
  return document.querySelector('#root');
}
afterEach(() => { app?.unmount(); app = null; });

describe('VideoCard', () => {
  test('shows a 16:9 cover, duration badge, counts, tag and two-line title', () => {
    mount(() => h(VideoCard, {title: '合成面试复盘.wav', meta: 'WAV · 31 KB', durationMs: 125000,
      playCount: 12, danmuCount: 3, tag: '待复盘'}));
    const card = document.querySelector('.video-card');
    expect(card.querySelector('.video-card__cover')).not.toBeNull();
    expect(card.querySelector('.video-card__duration').textContent).toBe('02:05');
    expect(card.querySelector('.video-card__counts').textContent).toContain('12');
    expect(card.querySelector('.video-card__counts').textContent).toContain('3');
    expect(card.querySelector('.video-card__tag').textContent).toContain('待复盘');
    expect(card.className).not.toContain('active');
  });

  test('missing counters say so instead of inventing numbers', () => {
    mount(() => h(VideoCard, {title: '无计数视频', kind: 'VIDEO'}));
    const counts = document.querySelector('.video-card__counts');
    expect(counts.textContent).toContain('计数未提供');
    expect(counts.textContent).not.toMatch(/\d/);
  });

  test('cover images load lazily and fall back to the placeholder on error', async () => {
    mount(() => h(VideoCard, {title: '有封面', coverUrl: '/api/v1/videos/a/cover?sourceVersion=1'}));
    const card = document.querySelector('.video-card');
    const image = card.querySelector('img.video-card__cover-img');
    expect(image).not.toBeNull();
    expect(image.getAttribute('loading')).toBe('lazy');
    expect(image.getAttribute('src')).toBe('/api/v1/videos/a/cover?sourceVersion=1');
    image.dispatchEvent(new Event('error'));
    await nextTick();
    expect(card.querySelector('img.video-card__cover-img')).toBeNull();
    expect(card.querySelector('.icon')).not.toBeNull();
  });

  test('compact cards keep the same structure for the detail sidebar', () => {
    mount(() => h(VideoCard, {title: '右栏小卡', kind: 'VIDEO', compact: true}));
    const card = document.querySelector('.video-card');
    expect(card.className).toContain('video-card--compact');
    expect(card.querySelector('.video-card__title').textContent).toBe('右栏小卡');
  });

  test('loading renders skeletons, disables the card and marks aria-busy', () => {
    mount(() => h(VideoCard, {title: '载入中', loading: true}));
    const card = document.querySelector('.video-card');
    expect(card.getAttribute('aria-busy')).toBe('true');
    expect(card.disabled).toBe(true);
    expect(card.querySelector('.ui-skeleton')).not.toBeNull();
  });
});

describe('CardGrid', () => {
  test('renders a semantic list container with all cards inside', () => {
    mount(() => h(CardGrid, {label: '媒体列表'}, () => [
      h(VideoCard, {title: 'a.wav'}), h(VideoCard, {title: 'b.wav'}), h(VideoCard, {title: 'c.wav'}),
    ]));
    const grid = document.querySelector('.card-grid');
    expect(grid.getAttribute('role')).toBe('list');
    expect(grid.getAttribute('aria-label')).toBe('媒体列表');
    expect(grid.querySelectorAll('.video-card')).toHaveLength(3);
  });
});

describe('SectionTabs', () => {
  const items = [{value: 'all', label: '全部', count: 3}, {value: 'pending', label: '待复盘', count: 2}, {value: 'done', label: '已完成', count: 1}];

  function mountTabs() {
    const seen = [];
    const value = ref('all');
    mount(() => h(SectionTabs, {items, modelValue: value.value,
      'onUpdate:modelValue': next => { seen.push(next); value.value = next; }}));
    return {seen, value};
  }

  test('clicking a tab emits the new value and marks aria-selected', async () => {
    const {seen, value} = mountTabs();
    const tabs = [...document.querySelectorAll('.section-tab')];
    expect(tabs[0].getAttribute('aria-selected')).toBe('true');
    tabs[1].click();
    await nextTick(); await nextTick();
    expect(seen).toEqual(['pending']);
    expect(value.value).toBe('pending');
    expect(tabs[1].getAttribute('aria-selected')).toBe('true');
  });

  test('ArrowRight / Home move selection and roving focus follows', async () => {
    const {seen, value} = mountTabs();
    const tabs = [...document.querySelectorAll('.section-tab')];
    tabs[0].dispatchEvent(new KeyboardEvent('keydown', {key: 'ArrowRight', bubbles: true}));
    await nextTick(); await nextTick();
    expect(seen).toEqual(['pending']);
    expect(value.value).toBe('pending');
    tabs[2].dispatchEvent(new KeyboardEvent('keydown', {key: 'Home', bubbles: true}));
    await nextTick(); await nextTick();
    expect(seen).toEqual(['pending', 'all']);
    expect(tabs[0].getAttribute('tabindex')).toBe('0');
    expect(tabs[1].getAttribute('tabindex')).toBe('-1');
  });
});
