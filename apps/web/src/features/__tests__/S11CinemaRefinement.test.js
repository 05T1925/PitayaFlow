import {afterEach, beforeEach, describe, expect, it} from 'vitest';
import {createApp, nextTick} from 'vue';
import '../demo/demoData.js';
import CommunityHub from '../community/CommunityHub.vue';
import DualPaneWorkbench from '../workbench/DualPaneWorkbench.vue';
import CreatorSpaceView from '../community/CreatorSpaceView.vue';
import CommentThread from '../community/CommentThread.vue';

let app;
const settle = async () => {
  for (let i = 0; i < 8; i++) {
    await Promise.resolve();
    await nextTick();
  }
  await new Promise(resolve => setTimeout(resolve, 0));
};

beforeEach(() => {
  document.body.innerHTML = '<div id="s11-root"></div>';
});

afterEach(() => {
  app?.unmount();
  app = null;
});

describe('S11 Cinema UI-grade UI refinements', () => {
  it('renders Cinema UI shuffle button without duplicate inline search and rotates the demo cards', async () => {
    app = createApp(CommunityHub, { demoMode: true, token: '' });
    app.mount('#s11-root');
    await settle();

    const root = document.getElementById('s11-root');
    expect(root.querySelector('.pf-ui-inline-search')).toBeNull();
    const shuffleBtn = root.querySelector('[data-community-shuffle]');
    expect(shuffleBtn).not.toBeNull();
    const before = [...root.querySelectorAll('[data-community-video]')].map(el => el.getAttribute('data-community-video'));
    expect(before.length).toBeGreaterThanOrEqual(23);

    shuffleBtn.click();
    await settle();
    const after = [...root.querySelectorAll('[data-community-video]')].map(el => el.getAttribute('data-community-video'));
    expect(after.length).toBe(before.length);
    expect(after.join(',')).not.toBe(before.join(','));
  });

  it('places player controls inside cinema frame above white danmaku bar and provides keyframe filmstrip + hotkey modal', async () => {
    app = createApp(DualPaneWorkbench, { demoMode: true, token: '' });
    app.mount('#s11-root');
    await settle();

    const root = document.getElementById('s11-root');
    const select = root.querySelector('[data-workbench-source-select]');
    const courseOpt = [...select.querySelectorAll('option')].find(o => o.textContent.includes('[视频]'));
    expect(courseOpt).toBeTruthy();
    select.value = courseOpt.value;
    select.dispatchEvent(new Event('change'));
    await settle();

    // Cinema controls sit BEFORE white danmaku input bar (authentic Cinema UI player anatomy)
    const html = root.querySelector('[data-workbench-player]').innerHTML;
    expect(html.indexOf('pf-cinema-controls-slot')).toBeGreaterThan(-1);
    expect(html.indexOf('pf-cinema-controls-slot')).toBeLessThan(html.indexOf('data-danmu-composer'));

    expect(root.querySelector('[data-danmu-drawer]')).not.toBeNull();
    expect(root.querySelector('[data-related-courses]')).not.toBeNull();

    // Keyframe filmstrip tab opens and renders frames
    const kfTab = root.querySelector('[data-workbench-tab="keyframes"]');
    expect(kfTab).not.toBeNull();
    kfTab.click();
    await settle();
    expect(root.querySelector('[data-keyframe-filmstrip]')).not.toBeNull();
    expect(root.querySelectorAll('[data-keyframe-item]').length).toBeGreaterThan(0);

    // Hotkey help modal toggles via button
    root.querySelector('[data-hotkey-help-btn]').click();
    await settle();
    expect(root.querySelector('[data-hotkey-modal]')).not.toBeNull();
  });

  it('renders Cinema UI 2-tier UP space with 5-dimension locally aggregated stats and tabs', async () => {
    app = createApp(CreatorSpaceView, { userId: 1, demoMode: true, token: '' });
    app.mount('#s11-root');
    await settle();

    const root = document.getElementById('s11-root');
    expect(root.querySelector('[data-space-nav-bar]')).not.toBeNull();
    expect(root.querySelectorAll('[data-space-stats] .pf-ui-space__stat').length).toBe(5);
    root.querySelector('[data-space-tab="about"]').click();
    await settle();
    expect(root.querySelector('[data-space-about]')).not.toBeNull();
  });

  it('renders CommentThread with UP badge, pin badge, sort pills, and collapses replies only when >2', async () => {
    let emittedSort = null;
    app = createApp(CommentThread, {
      videoOwnerId: 10,
      sort: 'hot',
      totalActive: 4,
      onSortChange: val => { emittedSort = val; },
      comments: [
        {
          comment_id: 'c1',
          author_id: 10,
          author_name: '架构师UP',
          body: '置顶说明',
          is_pinned: true,
          like_count: 5,
          viewer_liked: false,
          replies: [
            { comment_id: 'r1', author_id: 2, author_name: '同学A', body: '回复1', like_count: 0 },
            { comment_id: 'r2', author_id: 3, author_name: '同学B', body: '回复2', like_count: 0 },
            { comment_id: 'r3', author_id: 4, author_name: '同学C', body: '回复3', like_count: 0 },
          ],
        },
      ],
    });
    app.mount('#s11-root');
    await settle();

    const root = document.getElementById('s11-root');
    expect(root.querySelector('.pf-ui-pin-badge').textContent).toBe('置顶');
    expect(root.querySelector('.pf-ui-up-tag').textContent).toBe('UP');
    expect(root.querySelectorAll('.pf-reply-card').length).toBe(2);
    root.querySelector('.pf-reply-expand-row button').click();
    await settle();
    expect(root.querySelectorAll('.pf-reply-card').length).toBe(3);

    root.querySelector('[data-comment-sort="latest"]').click();
    await settle();
    expect(emittedSort).toBe('latest');
  });
});
