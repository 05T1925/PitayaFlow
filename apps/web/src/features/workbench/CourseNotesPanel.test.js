import {afterEach, describe, expect, test, vi} from 'vitest';
import {createApp, h, nextTick} from 'vue';
import CourseNotesPanel from './CourseNotesPanel.vue';
import {exportCourseNotesMarkdown} from '../../lib/course-notes-export.js';
import {readFileSync} from 'node:fs';
import {resolve} from 'node:path';

let app;

async function settle() {
  for (let i = 0; i < 8; i += 1) {
    await nextTick();
    await Promise.resolve();
  }
}

afterEach(() => {
  app?.unmount();
  app = null;
  vi.restoreAllMocks();
});

describe('CourseNotesPanel & Markdown Export', () => {
  test('S6 styles use only declared UI tokens', () => {
    const files = ['../../components/ByokCredentialsPanel.vue', './CourseNotesPanel.vue'];
    const ghost = /var\(--(?:border|surface-subtle|surface|ink-muted|brand|brand-on|brand-soft|brand-ink|danger|accent)(?:,|\))/;
    for (const file of files) {
      expect(readFileSync(resolve(import.meta.dirname, file), 'utf8')).not.toMatch(ghost);
    }
  });
  test('renders chapters safely without executing injected HTML, toggles quiz answers, seeks timestamps, revises one chapter, and saves a learning card', async () => {
    const seeks = [];
    const cardPosts = [];
    const onCardCreated = vi.fn();
    const baseNotes = {
      exists: true,
      notes_id: 'note-1',
      video_id: 'vid-1',
      video_title: '算法基础课',
      source_version: 1,
      plan_rule: 'chapter-plan-1',
      generation_mode: 'EXTRACTIVE_LOCAL',
      status: 'READY',
      read_only: false,
      ready_chapters: 2,
      total_chapters: 2,
      chapters: [
        {
          chapter_no: 1,
          start_ms: 0,
          end_ms: 300_000,
          unit_count: 2,
          rev: 1,
          revision_count: 0,
          max_revisions: 3,
          status: 'READY',
          title: '第 1 章 · 动态规划',
          key_points: [
            {
              text: '状态转移必须无后效性 <img src=x onerror="window.__xss=1">',
              citations: [{unit_id: 'u10', segment_id: 10, start_ms: 12_000, end_ms: 20_000, time_precision: 'UTTERANCE'}],
            },
          ],
          self_test: [
            {
              question: '为什么需要无后效性？',
              answer: '确保子问题最优解可以独立复用。',
              citations: [{unit_id: 'u10', segment_id: 10, start_ms: 12_000, end_ms: 20_000, time_precision: 'UTTERANCE'}],
            },
          ],
          mistakes: [],
        },
        {
          chapter_no: 2,
          start_ms: 300_000,
          end_ms: 4_503_000,
          unit_count: 1,
          rev: 1,
          revision_count: 0,
          max_revisions: 3,
          status: 'READY',
          title: '第 2 章 · 边界条件',
          key_points: [
            {
              text: '初始化 dp[0] 时注意区分极值边界。',
              citations: [{unit_id: 'u20', segment_id: 20, start_ms: 4_503_000, end_ms: 4_510_000, time_precision: 'UTTERANCE'}],
            },
          ],
          self_test: [],
          mistakes: [],
        },
      ],
    };

    vi.stubGlobal('fetch', vi.fn(async (url, init = {}) => {
      const method = (init.method || 'GET').toUpperCase();
      if (url === '/api/v1/videos/vid-1/course-notes' && method === 'GET') {
        return new Response(JSON.stringify(baseNotes), {status: 200, headers: {'Content-Type': 'application/json'}});
      }
      if (url === '/api/v1/course-notes/note-1/chapters/1/revise' && method === 'POST') {
        const updated = structuredClone(baseNotes);
        updated.chapters[0].rev = 2;
        updated.chapters[0].revision_count = 1;
        updated.chapters[0].key_points[0].text = '【聚焦：无后效性】状态转移必须无后效性';
        return new Response(JSON.stringify(updated), {status: 200, headers: {'Content-Type': 'application/json'}});
      }
      if (url === '/api/v1/learning-cards' && method === 'POST') {
        cardPosts.push(JSON.parse(init.body));
        return new Response(JSON.stringify({card_id: 'c-1', source_status: 'AVAILABLE', revision: 1}), {
          status: 201,
          headers: {'Content-Type': 'application/json'},
        });
      }
      return new Response('{}', {status: 404});
    }));

    document.body.innerHTML = '<div id="root"></div>';
    app = createApp({
      setup() {
        return () => h(CourseNotesPanel, {
          token: 'bearer-token-32-chars-minimum-value',
          video: {video_id: 'vid-1', source_version: 1, title: '算法基础课'},
          onSeek: ms => seeks.push(ms),
          onCardCreated,
        });
      },
    });
    app.mount('#root');
    await settle();

    // N18 XSS check: raw HTML string rendered literally, zero injected <img> elements.
    expect(document.querySelectorAll('img')).toHaveLength(0);
    expect(document.body.textContent).toContain('<img src=x onerror="window.__xss=1">');

    // N17 UI shows 1:15:03 for 75m03s, export shows 01:15:03 with source provenance.
    expect(document.body.textContent).toContain('1:15:03');
    const md = exportCourseNotesMarkdown(baseNotes);
    expect(md).toContain('[01:15:03–01:15:10 · 讲解转写 · 句级]');
    expect(md).toContain('r1');

    // Answer hidden by default, shown on toggle.
    expect(document.body.textContent).not.toContain('确保子问题最优解可以独立复用。');
    const toggleBtn = [...document.querySelectorAll('button')].find(b => b.textContent.includes('查看参考要点'));
    toggleBtn.click();
    await settle();
    expect(document.body.textContent).toContain('确保子问题最优解可以独立复用。');

    // Timecode seek works.
    const timeBtn = [...document.querySelectorAll('.cn-time-btn')].find(b => b.textContent.trim() === '00:12');
    timeBtn.click();
    expect(seeks).toContain(12_000);

    // Save as learning card binds real video_id + sourceVersion + segmentId.
    const saveCardBtn = document.querySelector('.cn-card-btn');
    saveCardBtn.click();
    await settle();
    expect(cardPosts).toHaveLength(1);
    expect(cardPosts[0].videoId).toBe('vid-1');
    expect(cardPosts[0].segmentId).toBe(10);
    expect(cardPosts[0].source_kind).toBe('COURSE_NOTE');
    expect(onCardCreated).toHaveBeenCalledOnce();

    // Local single-chapter revision updates chapter 1 to r2 while keeping chapter 2 at r1.
    const ch1 = document.querySelector('[data-chapter-no="1"]');
    const reviseBtn = [...ch1.querySelectorAll('button')].find(b => b.textContent.includes('修订本章'));
    reviseBtn.click();
    await settle();
    expect(document.querySelector('[data-chapter-no="1"]').textContent).toContain('r2');
    expect(document.querySelector('[data-chapter-no="2"]').textContent).toContain('r1');
  });

  test('switches generation mode, renders Chinese fallback reasons and exports chapter modes cleanly', async () => {
    const requests = [];
    vi.stubGlobal('fetch', vi.fn(async (url, init = {}) => {
      const method = (init.method || 'GET').toUpperCase();
      if (url === '/api/v1/videos/vid-2/course-notes' && method === 'GET') {
        return new Response(JSON.stringify({exists: false}), {status: 200, headers: {'Content-Type': 'application/json'}});
      }
      if (url === '/api/v1/videos/vid-2/course-notes' && method === 'POST') {
        requests.push(JSON.parse(init.body));
        return new Response(JSON.stringify({
          exists: true,
          notes_id: 'note-2',
          video_id: 'vid-2',
          video_title: '分布式存储课',
          source_version: 1,
          plan_rule: 'chapter-plan-1',
          generation_mode: 'EXTRACTIVE_LOCAL',
          fallback_reason: 'NOTES_MODEL_DISABLED',
          status: 'READY',
          read_only: false,
          ready_chapters: 1,
          total_chapters: 1,
          chapters: [{
            chapter_no: 1, start_ms: 0, end_ms: 60_000, unit_count: 1, rev: 1,
            revision_count: 0, max_revisions: 3, status: 'READY', title: '第 1 章',
            generation_mode: 'EXTRACTIVE_LOCAL', fallback_reason: 'NOTES_MODEL_DISABLED',
            key_points: [{text: '原文摘录', citations: [{unit_id: 'u1', segment_id: 1, start_ms: 1000, end_ms: 3000, time_precision: 'UTTERANCE'}]}],
            self_test: [], mistakes: [],
          }],
        }), {status: 201, headers: {'Content-Type': 'application/json'}});
      }
      return new Response('{}', {status: 404});
    }));

    document.body.innerHTML = '<div id="root"></div>';
    app = createApp({
      setup() {
        return () => h(CourseNotesPanel, {
          token: 'bearer-token-32-chars-minimum-value',
          video: {video_id: 'vid-2', source_version: 1, title: '分布式存储课'},
        });
      },
    });
    app.mount('#root');
    await settle();

    const select = document.querySelector('.cn-mode select');
    select.value = 'MODEL_GENERATED';
    select.dispatchEvent(new Event('change'));
    await settle();
    document.querySelector('.btn-primary').click();
    await settle();

    expect(requests).toEqual([{source_version: 1, generation_mode: 'MODEL_GENERATED'}]);
    expect(document.body.textContent).toContain('服务端未开启模型模式');
    const md = exportCourseNotesMarkdown({
      video_title: '分布式存储课',
      source_version: 1,
      generation_mode: 'EXTRACTIVE_LOCAL',
      fallback_reason: 'NOTES_MODEL_DISABLED',
      chapters: [{chapter_no: 1, start_ms: 0, end_ms: 60_000, rev: 1, title: '第 1 章', generation_mode: 'EXTRACTIVE_LOCAL', fallback_reason: 'NOTES_MODEL_DISABLED', status: 'READY', key_points: [], self_test: [], mistakes: []}],
    });
    expect(md).toContain('回退原因：NOTES_MODEL_DISABLED');
    expect(md).toContain('本章生成模式：本地原文抽取 · 已回退：NOTES_MODEL_DISABLED');
  });
});
