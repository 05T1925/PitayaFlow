import {afterEach, beforeEach, expect, test, vi} from 'vitest';
import {createApp, nextTick} from 'vue';
import {readPracticeDrafts, writePracticeDrafts} from '../../lib/practice-drafts.js';
import {PRACTICE_DRAFTS_KEY} from '../../lib/storage-keys.js';
import CreatorSpaceView from '../community/CreatorSpaceView.vue';
import CreatorStudioView from '../creator/CreatorStudioView.vue';

let app;
const settle = async () => {
  for (let i = 0; i < 10; i++) {
    await Promise.resolve();
    await nextTick();
  }
  await new Promise(resolve => setTimeout(resolve, 0));
};

beforeEach(() => {
  sessionStorage.clear();
  document.body.innerHTML = '<div id="s9-root"></div>';
});

afterEach(() => {
  app?.unmount();
  app = null;
  vi.restoreAllMocks();
  vi.unstubAllGlobals();
});

test('practice-drafts isolates scopes and ignores legacy flat string entries', () => {
  sessionStorage.setItem(PRACTICE_DRAFTS_KEY, JSON.stringify({ q1: 'flat-legacy', 'media-a': { q1: 'draft-a' } }));
  expect(readPracticeDrafts('media-a')).toEqual({ q1: 'draft-a' });
  expect(readPracticeDrafts('q1')).toEqual({});
  writePracticeDrafts('media-b', { q1: 'draft-b', q2: 'draft-b2' });
  expect(readPracticeDrafts('media-a')).toEqual({ q1: 'draft-a' });
  expect(readPracticeDrafts('media-b')).toEqual({ q1: 'draft-b', q2: 'draft-b2' });
});

test('CreatorSpaceView loads real creator space and toggles follow state', async () => {
  vi.stubGlobal('fetch', vi.fn(async (url, options = {}) => {
    const path = String(url);
    if (path.endsWith('/community/users/42/space')) {
      return {
        ok: true, status: 200,
        json: async () => ({
          user_id: 42, username: 'arch_up', public_video_count: 1, follower_count: 10, following_count: 2,
          viewer_following: false,
          videos: [{ video_id: 'v-1', title: '高并发缓存设计', play_count: 500, danmu_count: 18, duration_ms: 120000, channel_name: '后端架构' }],
        }),
      };
    }
    if (path.endsWith('/community/users/42/follow') && options.method === 'POST') {
      return { ok: true, status: 200, json: async () => ({ following: true, follower_count: 11 }) };
    }
    throw new Error(`unexpected ${path}`);
  }));

  app = createApp(CreatorSpaceView, { userId: '42', token: 'tok-1', demoMode: false });
  app.mount('#s9-root');
  await settle();

  expect(document.body.textContent).toContain('arch_up');
  expect(document.body.textContent).toContain('高并发缓存设计');
  const followBtn = document.querySelector('[data-space-follow]');
  expect(followBtn.textContent).toContain('关注');
  followBtn.click();
  await settle();
  expect(followBtn.textContent).toContain('已关注');
});

test('creator audio drafts reopen the author editor and do not expose keyframe or public-only actions', async () => {
  const onOpenSubmission = vi.fn(), onOpenWorkbench = vi.fn();
  const draft = {video_id: 'notes', title: '听觉笔记', media_kind: 'MP3', status: 'DRAFT', duration_ms: 20000};
  vi.stubGlobal('fetch', vi.fn(async path => ({
    ok: true, status: 200, json: async () => ({items: path.includes('/community/my-videos') ? [draft] : []}),
  })));
  app = createApp(CreatorStudioView, { token: 'owner', initialTab: 'manage', onOpenSubmission, onOpenWorkbench });
  app.mount('#s9-root');
  await settle();
  const row = document.querySelector('[data-creator-manage] .pf-ui-manage-row');
  expect(row.textContent).toContain('音频');
  expect(row.textContent).not.toContain('关键帧索引');
  expect(row.textContent).not.toContain('反馈 HTML');
  expect(document.querySelector('.pf-series-video-picks')).toBeNull();
  document.querySelector('[data-create-submission]').click();
  expect(onOpenSubmission).toHaveBeenCalledWith();
  [...row.querySelectorAll('button')].find(node => node.textContent.includes('继续编辑')).click();
  expect(onOpenSubmission).toHaveBeenCalledWith('notes');
  expect(onOpenWorkbench).not.toHaveBeenCalled();
});

test('CreatorStudioView manages video channel binding via PUT /community/videos/{id}/channel', async () => {
  const calls = [];
  vi.stubGlobal('fetch', vi.fn(async (url, options = {}) => {
    const path = String(url);
    calls.push({ path, method: options.method || 'GET', body: options.body });
    if (path.endsWith('/community/channels')) {
      return { ok: true, status: 200, json: async () => ({ items: [{ slug: 'backend-arch', name: '后端架构' }, { slug: 'ai-agent', name: 'AI 与 Agent' }] }) };
    }
    if (path.includes('/community/my-videos')) {
      return { ok: true, status: 200, json: async () => ({ items: [{ video_id: 'v-9', title: 'Agent 评测体系', channel_slug: 'backend-arch', channel_name: '后端架构', duration_ms: 90000 }] }) };
    }
    if (path.endsWith('/community/videos/v-9/channel') && options.method === 'PUT') {
      return { ok: true, status: 200, json: async () => ({ video_id: 'v-9', channel_slug: 'ai-agent', channel_name: 'AI 与 Agent' }) };
    }
    throw new Error(`unexpected ${path}`);
  }));

  app = createApp(CreatorStudioView, { token: 'tok-1', demoMode: false, initialTab: 'manage' });
  app.mount('#s9-root');
  await settle();

  const select = document.querySelector('[data-creator-manage] select');
  expect(select).not.toBeNull();
  select.value = 'ai-agent';
  select.dispatchEvent(new Event('change', { bubbles: true }));
  await settle();

  const putCall = calls.find(c => c.method === 'PUT' && c.path.endsWith('/community/videos/v-9/channel'));
  expect(putCall).toBeTruthy();
  expect(JSON.parse(putCall.body)).toEqual({ channel_slug: 'ai-agent' });
  expect(document.body.textContent).toContain('AI 与 Agent');
});
