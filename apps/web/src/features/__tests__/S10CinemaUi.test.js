import {afterEach, beforeEach, expect, test, vi} from 'vitest';
import {createApp, nextTick} from 'vue';
import GlobalSearchBox from '../../components/GlobalSearchBox.vue';
import NotificationBell from '../../components/NotificationBell.vue';
import SpeechFlowRadarPanel from '../workbench/SpeechFlowRadarPanel.vue';
import CommentWatchWorkbench from '../watch/CommentWatchWorkbench.vue';

let app;
const settle = async () => {
  for (let i = 0; i < 8; i++) {
    await Promise.resolve();
    await nextTick();
  }
  await new Promise(resolve => setTimeout(resolve, 0));
};

beforeEach(() => {
  sessionStorage.clear();
  document.body.innerHTML = '<div id="s10-root"></div>';
});

afterEach(() => {
  app?.unmount();
  app = null;
  vi.restoreAllMocks();
  vi.unstubAllGlobals();
  vi.useRealTimers();
});

test('SpeechFlowRadarPanel requests /api/v1/media/{id}/speech-flow (no double prefix), renders real backend fields, and surfaces errors honestly', async () => {
  const urls = [];
  vi.stubGlobal('fetch', vi.fn(async url => {
    const path = String(url);
    urls.push(path);
    if (path === '/api/v1/media/m-10/speech-flow') {
      return {
        ok: true, status: 200,
        json: async () => ({
          source: 'SERVER_DETERMINISTIC',
          chars_per_minute: 215,
          candidate_talk_ratio: 0.68,
          filler_count: 2,
          long_pause_count: 1,
          long_pauses: [{ start_ms: 42000, gap_ms: 4500 }],
          tips: ['结论先行节奏良好，建议压缩第 42 秒前的停顿。'],
        }),
      };
    }
    if (path === '/api/v1/analytics/weakness-radar') {
      return {
        ok: true, status: 200,
        json: async () => ({
          session_count: 3,
          total_questions: 12,
          top_weaknesses: [{ gap: '缺少压测 QPS 指标对比', occurrences: 2 }],
        }),
      };
    }
    throw new Error(`unexpected ${path}`);
  }));

  app = createApp(SpeechFlowRadarPanel, {
    mediaId: 'm-10',
    token: 'tok-real',
    demoMode: false,
    isReal: true,
    segments: [],
    questions: [],
  });
  app.mount('#s10-root');
  await settle();

  document.querySelector('[data-toggle-speech-radar]').click();
  await settle();

  expect(urls).toContain('/api/v1/media/m-10/speech-flow');
  expect(urls.some(u => u.includes('/api/v1/api/v1'))).toBe(false);
  const text = document.body.textContent;
  expect(text).toContain('215 字/分');
  expect(text).toContain('结论先行节奏良好');
  expect(text).toContain('00:42 (+5s)');
  expect(text).toContain('已分析 3 场');
  expect(text).toContain('缺少压测 QPS 指标对比');

  // Verify honest error reporting when server returns 500
  app.unmount();
  document.body.innerHTML = '<div id="s10-root"></div>';
  vi.stubGlobal('fetch', vi.fn(async () => ({
    ok: false, status: 500,
    json: async () => ({ code: 'INTERNAL_ERROR', message: 'analytics unavailable' }),
  })));
  app = createApp(SpeechFlowRadarPanel, {
    mediaId: 'm-err',
    token: 'tok-real',
    demoMode: false,
    isReal: true,
  });
  app.mount('#s10-root');
  await settle();
  document.querySelector('[data-toggle-speech-radar]').click();
  await settle();
  expect(document.querySelector('[data-speech-radar-error]')?.textContent).toContain('表达节奏读取失败');
});

test('GlobalSearchBox queries /api/v1/search with debounce and renders grouped videos, segments, and private interviews', async () => {
  const opened = { video: null, segment: null, interview: null };
  const calls = [];
  vi.stubGlobal('fetch', vi.fn(async url => {
    calls.push(String(url));
    return {
      ok: true, status: 200,
      json: async () => ({
        query: '分布式锁',
        engine: 'MYSQL_NGRAM_FULLTEXT',
        total_hits: 3,
        videos: [{ video_id: 'v-1', title: '分布式锁深度剖析', author_name: '架构师', duration_ms: 120000 }],
        segments: [{ segment_id: 's-1', video_id: 'v-1', video_title: '分布式锁深度剖析', start_ms: 95000, end_ms: 112000, snippet: '红锁算法与时钟漂移风险' }],
        interviews: [{ media_id: 'm-9', filename: '高并发一面复盘.wav', kind: 'AUDIO', duration_ms: 600000, matched_snippet: '我们用 Redis 看门狗续期' }],
      }),
    };
  }));

  app = createApp(GlobalSearchBox, {
    modelValue: '',
    token: 'tok-1',
    demoMode: false,
    'onUpdate:modelValue': () => {},
    onOpenVideo: v => { opened.video = v; },
    onOpenSegment: s => { opened.segment = s; },
    onOpenInterview: i => { opened.interview = i; },
  });
  app.mount('#s10-root');
  await settle();

  const input = document.querySelector('[data-global-search-input]');
  input.value = '分布式锁';
  input.dispatchEvent(new Event('input', { bubbles: true }));
  await new Promise(resolve => setTimeout(resolve, 260));
  await settle();

  expect(calls.some(u => u.startsWith('/api/v1/search?q='))).toBe(true);
  const dropdown = document.querySelector('[data-global-search-dropdown]');
  expect(dropdown).not.toBeNull();
  expect(dropdown.textContent).toContain('ngram 全文索引');
  expect(dropdown.textContent).toContain('分布式锁深度剖析');
  expect(dropdown.textContent).toContain('红锁算法与时钟漂移风险');
  expect(dropdown.textContent).toContain('高并发一面复盘.wav');
  expect(dropdown.textContent).toContain('我们用 Redis 看门狗续期');

  const items = dropdown.querySelectorAll('.pf-ui-search-item');
  expect(items.length).toBe(3);
  items[2].click();
  await settle();
  expect(opened.interview?.media_id).toBe('m-9');
});

test('NotificationBell loads /api/v1/notifications, displays unread count, and supports mark-read & mark-all-read', async () => {
  const calls = [];
  const navigated = [];
  vi.stubGlobal('fetch', vi.fn(async (url, opts = {}) => {
    const path = String(url);
    calls.push({ path, method: opts.method || 'GET' });
    if (path.startsWith('/api/v1/notifications?')) {
      return {
        ok: true, status: 200,
        json: async () => ({
          unread_count: 2,
          items: [
            { id: 'n-1', title: '高优先提问', body: 'InnoDB 锁序追问', target_url: '/creator', read_at: null },
            { id: 'n-2', title: '复盘完成', body: '已生成双轨报告', target_url: '/workbench', read_at: null },
          ],
        }),
      };
    }
    if (path.endsWith('/notifications/n-1/read') && opts.method === 'POST') {
      return { ok: true, status: 200, json: async () => ({ ok: true }) };
    }
    if (path.endsWith('/notifications/read-all') && opts.method === 'POST') {
      return { ok: true, status: 200, json: async () => ({ ok: true }) };
    }
    throw new Error(`unexpected ${path}`);
  }));

  app = createApp(NotificationBell, {
    token: 'tok-1',
    demoMode: false,
    onNavigate: url => navigated.push(url),
  });
  app.mount('#s10-root');
  await settle();

  document.querySelector('[data-notification-bell] .pf-ui-notif-btn').click();
  await settle();

  expect(document.querySelector('.pf-ui-notif-badge')?.textContent.trim()).toBe('2');
  const firstItem = document.querySelector('.pf-ui-notif-item');
  firstItem.click();
  await settle();

  expect(calls.some(c => c.method === 'POST' && c.path.endsWith('/notifications/n-1/read'))).toBe(true);
  expect(navigated).toEqual(['/creator']);
  expect(document.querySelector('.pf-ui-notif-badge')?.textContent.trim()).toBe('1');

  document.querySelector('[data-notification-bell] .pf-ui-notif-btn').click();
  await settle();
  const markAllBtn = document.querySelector('.pf-ui-notif-popover .pf-link-btn');
  markAllBtn.click();
  await settle();
  expect(calls.some(c => c.method === 'POST' && c.path.endsWith('/notifications/read-all'))).toBe(true);
  expect(document.querySelector('.pf-ui-notif-badge')).toBeNull();
});

test('CommentWatchWorkbench displays P1-B priority_score and risk_reason badges', async () => {
  vi.stubGlobal('fetch', vi.fn(async url => {
    const path = String(url);
    if (path.includes('/creator/watch/portal')) {
      return {
        ok: true, status: 200,
        json: async () => ({
          total_videos: 1, total_pending: 1, total_praise_fast: 0, total_blocked: 0,
          videos: [{ video_id: 'v-1', source_version: 1, title: '高并发课程', pending_count: 1, praise_fast_count: 0, blocked_count: 0 }],
        }),
      };
    }
    if (path.includes('/creator/watch/videos/v-1/items')) {
      return {
        ok: true, status: 200,
        json: async () => ({
          video_id: 'v-1',
          source_version: 1,
          items: [
            {
              item_id: 'cw-1',
              lane: 'NEEDS_REPLY',
              status: 'PENDING',
              author_name: '架构听众',
              comment_body: '这里 12:30 的图有并发竞态错误，会丢消息吗？',
              priority_score: 92,
              risk_reason: 'CORRECTION_FEEDBACK',
              reasons: ['CORRECTION_FEEDBACK'],
              guard_flags: [],
              draft_reply: '感谢指正，这里应加分布式幂等键保护。',
              draft_source: 'MODEL_GENERATED',
              created_at: '2026-12-27T08:00:00Z',
            },
          ],
        }),
      };
    }
    if (path.includes('/author-feedback')) {
      return { ok: true, status: 200, json: async () => ({ video_id: 'v-1', source_version: 1, summary: 'ok', clusters: [] }) };
    }
    return { ok: true, status: 200, json: async () => ({ items: [] }) };
  }));

  app = createApp(CommentWatchWorkbench, { token: 'tok-1', demoMode: false });
  app.mount('#s10-root');
  await settle();

  const text = document.body.textContent;
  expect(text).toContain('P0 急 92');
  expect(text).toContain('风险：勘误/纠错反馈');
});
