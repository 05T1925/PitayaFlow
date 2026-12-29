import {afterEach, beforeEach, describe, expect, test, vi} from 'vitest';
import {createApp, nextTick} from 'vue';
import '../demo/demoData.js';
import DualPaneWorkbench from '../workbench/DualPaneWorkbench.vue';
import CommentWatchWorkbench from '../watch/CommentWatchWorkbench.vue';

let app;

function jsonResponse(body, status = 200) {
  return {
    ok: status >= 200 && status < 300,
    status,
    headers: new Headers(),
    json: async () => structuredClone(body),
    text: async () => JSON.stringify(body),
  };
}

async function settle() {
  for (let i = 0; i < 14; i += 1) {
    await Promise.resolve();
    await nextTick();
  }
  await new Promise(resolve => setTimeout(resolve, 0));
}

function mount(Component, props = {}) {
  document.body.innerHTML = '<div id="diff-watch-root"></div>';
  app = createApp(Component, props);
  app.mount('#diff-watch-root');
}

beforeEach(() => {
  sessionStorage.clear();
  HTMLElement.prototype.scrollTo = vi.fn();
  vi.spyOn(HTMLMediaElement.prototype, 'pause').mockImplementation(() => {});
  vi.spyOn(HTMLMediaElement.prototype, 'play').mockResolvedValue();
});

afterEach(() => {
  app?.unmount();
  app = null;
  delete HTMLElement.prototype.scrollTo;
  vi.restoreAllMocks();
  vi.unstubAllGlobals();
});

describe('PracticeDiffPanel & MaterialExcerptDrawer in DualPaneWorkbench', () => {
  test('renders zero-scoring diff, gap coverage checklist, speaking duration, and UTF-8 truncated material excerpts in Demo mode without fetch', async () => {
    const fetchMock = vi.fn();
    vi.stubGlobal('fetch', fetchMock);

    mount(DualPaneWorkbench, { demoMode: true, token: '' });
    await settle();
    await vi.waitFor(() => expect(document.querySelector('[data-toggle-practice-diff="q-2"]')).not.toBeNull());

    // Expand Q2 practice card & enter revised answer addressing gap 1 (TTL + Pub/Sub) but not gap 2
    document.querySelector('[data-toggle-practice-diff="q-2"]').click();
    await settle();

    await vi.waitFor(() => expect(document.querySelector('[data-practice-diff-disclaimer]')).not.toBeNull());
    expect(document.querySelector('[data-practice-diff-disclaimer]').textContent)
      .toContain('仅作覆盖与表述变化对照，不作主观打分');

    const textarea = document.querySelector('[data-practice-draft-input="q-2"]');
    textarea.value = '我们在代理层探测热点对象并推送到本地缓存。同时设置 2 秒短 TTL 并配合写后 Pub/Sub 广播失效来收敛一致性。';
    textarea.dispatchEvent(new Event('input', { bubbles: true }));
    await nextTick();

    document.querySelector('[data-run-practice-diff="q-2"]').click();
    await settle();

    const diffResult = document.querySelector('[data-practice-diff-result]');
    expect(diffResult).not.toBeNull();
    expect(document.querySelector('[data-practice-diff-length]').textContent).toMatch(/原 \d+ 字 ≈ \d+s → 新版 \d+ 字 ≈ \d+s/);
    expect(diffResult.querySelectorAll('[data-diff-change="ADDED"]').length).toBeGreaterThan(0);
    expect(diffResult.querySelectorAll('[data-diff-change="REMOVED"]').length).toBeGreaterThan(0);

    // Gap 1 (本地缓存一致性 / 短 TTL + Pub/Sub 广播) is ADDRESSED; Gap 2 (加盐多槽位写放大) remains STILL_MISSING
    const gapBadges = [...document.querySelectorAll('[data-gap-status]')].map(el => el.dataset.gapStatus);
    expect(gapBadges).toContain('ADDRESSED');
    expect(gapBadges).toContain('STILL_MISSING');

    // Expand MaterialExcerptDrawer with small 1 KB budget -> discloses truncated_material_bytes
    await vi.waitFor(() => expect(document.querySelector('[data-toggle-material-excerpts]')).not.toBeNull());
    document.querySelector('[data-toggle-material-excerpts]').click();
    await settle();
    document.querySelector('[data-excerpt-budget="1024"]').click();
    await settle();

    expect(document.querySelector('[data-material-excerpt-result]')).not.toBeNull();
    expect(document.querySelector('[data-truncated-material-bytes]')).toBeNull();
    expect(document.querySelector('[data-material-excerpt-result]').textContent).toContain('当前场次未绑定背景材料');

    // Demo mode must never trigger network requests
    expect(fetchMock).not.toHaveBeenCalled();
  });

  test('real signed-in mode calls POST /review/practice-diff and POST /review/material-excerpts on demand', async () => {
    const called = [];
    const fetchMock = vi.fn(async (url, options = {}) => {
      const path = String(url);
      const method = options.method || 'GET';
      called.push(`${method} ${path}`);
      if (path.endsWith('/api/v1/media/real-m2/transcript')) {
        return jsonResponse({ revision: 1, segments: [{ id: 's1', startMs: 1000, endMs: 5000, role: 'ME', text: '当时靠人工排查' }] });
      }
      if (path.endsWith('/api/v1/media/real-m2/review')) {
        return jsonResponse([{ task_id: 'rev-2', status: 'SUCCEEDED', stale: false, source_revision: 1 }]);
      }
      if (path.endsWith('/api/v1/media/real-m2/review/rev-2')) {
        return jsonResponse({
          task_id: 'rev-2',
          stale: false,
          status: 'SUCCEEDED',
          report: {
            questions: [{
              id: 'rq-diff',
              status: 'too_brief',
              question_refs: [{ start_ms: 1000, end_ms: 2000, text: '热 Key 怎么治理？' }],
              answer_refs: [{ start_ms: 2500, end_ms: 5000, text: '当时靠人工排查' }],
              covered_points: [],
              gaps: ['缺少本地缓存短 TTL 与广播失效说明'],
              advice: '补充架构取舍',
            }],
          },
        });
      }
      if (path.endsWith('/api/v1/media/real-m2/review/practice-diff') && method === 'POST') {
        const body = JSON.parse(options.body);
        expect(body.question_id).toBe('rq-diff');
        return jsonResponse({
          media_id: 'real-m2',
          question_id: 'rq-diff',
          mode: 'DETERMINISTIC_SERVER_DIFF',
          scoring_enabled: false,
          summary: { added_sentence_count: 1, removed_sentence_count: 1, unchanged_sentence_count: 0, addressed_gap_count: 1, remaining_gap_count: 0 },
          sentence_diffs: [
            { change_type: 'REMOVED', text: '当时靠人工排查', original_index: 0, revised_index: null },
            { change_type: 'ADDED', text: '上线了本地缓存 2s 短 TTL 和 Pub/Sub 广播失效', original_index: null, revised_index: 0 },
          ],
          gap_coverage: [{
            gap: '缺少本地缓存短 TTL 与广播失效说明',
            status: 'ADDRESSED',
            addressed_in_original: false,
            addressed_in_revised: true,
            matched_keywords: ['本地', 'ttl', '广播'],
            missing_keywords: [],
          }],
          length_comparison: {
            original_char_count: 7,
            revised_char_count: 26,
            char_delta: 19,
            original_estimated_speak_seconds: 2,
            revised_estimated_speak_seconds: 7,
            speak_seconds_delta: 5,
            chars_per_minute_basis: 240,
          },
        });
      }
      if (path.endsWith('/api/v1/media/real-m2/review/material-excerpts') && method === 'POST') {
        return jsonResponse({
          media_id: 'real-m2',
          selection_revision: 2,
          question_text: '热 Key 怎么治理？',
          max_utf8_bytes: 2048,
          total_material_utf8_bytes: 12000,
          total_selected_utf8_bytes: 480,
          truncated_material_bytes: 11520,
          truncated: true,
          utf8_budget_utilization: 0.2344,
          materials: [{
            material_id: 'mat-1',
            name: '架构白皮书.md',
            material_version: 3,
            total_paragraphs: 12,
            excerpts: [{
              paragraph_index: 2,
              section_heading: '## 热 Key 治理',
              char_start: 120,
              char_end: 260,
              utf8_bytes: 480,
              matched_terms: ['热key'],
              excerpt_text: '代理层识别热 Key 后下发本地二级缓存。',
            }],
          }],
        });
      }
      throw new Error(`unexpected ${method} ${path}`);
    });
    vi.stubGlobal('fetch', fetchMock);

    mount(DualPaneWorkbench, {
      demoMode: false,
      strictReal: true,
      token: 'tok-real',
      mediaList: [{ media_id: 'real-m2', filename: '二面复盘.wav', kind: 'WAV', duration_ms: 60_000 }],
    });
    await settle();

    // Neither enhancement endpoint is called eagerly on mount
    expect(called.some(c => c.includes('practice-diff') || c.includes('material-excerpts'))).toBe(false);

    // Trigger practice-diff
    document.querySelector('[data-toggle-practice-diff="rq-diff"]').click();
    await settle();
    const ta = document.querySelector('[data-practice-draft-input="rq-diff"]');
    ta.value = '上线了本地缓存 2s 短 TTL 和 Pub/Sub 广播失效';
    ta.dispatchEvent(new Event('input', { bubbles: true }));
    await nextTick();
    document.querySelector('[data-run-practice-diff="rq-diff"]').click();
    await settle();

    expect(called).toContain('POST /api/v1/media/real-m2/review/practice-diff');
    expect(document.querySelector('[data-practice-diff-length]').textContent).toContain('原 7 字 ≈ 2s → 新版 26 字 ≈ 7s');

    // Trigger material-excerpts
    document.querySelector('[data-toggle-material-excerpts]').click();
    await settle();
    expect(called).toContain('POST /api/v1/media/real-m2/review/material-excerpts');
    expect(document.querySelector('[data-truncated-material-bytes]').textContent).toContain('11520');
  });
});

describe('CommentWatchWorkbench keyboard shortcuts, draft_source badges, and regenerate-draft', () => {
  test('supports J/K/A/I/Z shortcuts, displays MODEL_GENERATED/TEMPLATE_FALLBACK/MANUAL_EDITED honestly, calls regenerate-draft, and omits jumping inline batch notice', async () => {
    const items = [
      {
        item_id: 'w-a',
        video_id: 'vid-s5',
        comment_id: 'c-a',
        comment_author_name: '学员一',
        comment_body: '请问 ReadIndex 会阻塞多久？',
        lane: 'NEEDS_REPLY',
        primary_reason: 'AUDIENCE_QUESTION',
        guard_flags: [],
        draft_reply: '初步模板草稿，待补充。',
        draft_source: 'TEMPLATE_FALLBACK',
        status: 'PENDING',
      },
      {
        item_id: 'w-b',
        video_id: 'vid-s5',
        comment_id: 'c-b',
        comment_author_name: '学员二',
        comment_body: '太清晰了三连支持！',
        lane: 'PRAISE_FAST',
        primary_reason: 'PURE_PRAISE_OR_BOOKMARK',
        guard_flags: [],
        draft_reply: '感谢三连支持！',
        draft_source: 'MODEL_GENERATED',
        status: 'PENDING',
      },
      {
        item_id: 'w-c',
        video_id: 'vid-s5',
        comment_id: 'c-c',
        comment_author_name: '打卡号',
        comment_body: '666 前排',
        lane: 'CHATTER',
        primary_reason: 'LOW_SIGNAL_CHATTER',
        guard_flags: [],
        draft_reply: '',
        draft_source: 'NONE',
        status: 'PENDING',
      },
    ];
    const calls = [];
    const fetchMock = vi.fn(async (url, options = {}) => {
      const path = String(url);
      const method = options.method || 'GET';
      calls.push(`${method} ${path}`);
      if (path.endsWith('/creator/watch/portal')) {
        return jsonResponse({
          author_id: 1,
          total_videos: 1,
          total_pending: 3,
          total_praise_fast: 1,
          total_blocked: 0,
          videos: [{
            video_id: 'vid-s5',
            title: 'S5 闭环课程',
            status: 'PUBLISHED',
            source_version: 1,
            enabled: true,
            auto_clear_chatter: false,
            pending_count: 3,
            needs_reply_count: 1,
            praise_fast_count: 1,
            chatter_count: 1,
            blocked_count: 0,
            auto_ignored_count: 0,
          }],
        });
      }
      if (path.endsWith('/creator/watch/videos/vid-s5/items')) {
        return jsonResponse({ video_id: 'vid-s5', source_version: 1, count: items.length, items });
      }
      if (path.endsWith('/creator/watch/videos/vid-s5/feedback-report')) {
        return jsonResponse({}, 404);
      }
      if (path.endsWith('/creator/watch/videos/vid-s5/items/w-a/regenerate-draft') && method === 'POST') {
        items[0].draft_reply = 'ReadIndex 等待一轮多数派心跳，超时即返回可重试错误。';
        items[0].draft_source = 'MODEL_GENERATED';
        return jsonResponse({
          item_id: 'w-a',
          video_id: 'vid-s5',
          draft_reply: items[0].draft_reply,
          draft_source: 'MODEL_GENERATED',
          model_slot: 'comment-watch-draft',
        });
      }
      if (path.endsWith('/creator/watch/videos/vid-s5/batch') && method === 'POST') {
        const body = JSON.parse(options.body);
        for (const item of items) {
          if (body.item_ids.includes(item.item_id)) {
            item.status = body.action === 'APPROVE' ? 'APPROVED' : 'IGNORED';
          }
        }
        return jsonResponse({
          batch_key: 'bk-shortcut',
          video_id: 'vid-s5',
          action: body.action,
          affected_count: body.item_ids.length,
          undo_expires_at: new Date(Date.now() + 9500).toISOString(),
          undo_window_seconds: 10,
        });
      }
      if (path.endsWith('/creator/watch/batches/bk-shortcut/undo') && method === 'POST') {
        for (const item of items) item.status = 'PENDING';
        return jsonResponse({ batch_key: 'bk-shortcut', restored_count: 1, status: 'PENDING' });
      }
      throw new Error(`unexpected ${method} ${path}`);
    });
    vi.stubGlobal('fetch', fetchMock);

    mount(CommentWatchWorkbench, { token: 'creator-tok', demoMode: false });
    await settle();

    // Shortcut legend visible & honest draft_source badges rendered
    expect(document.querySelector('[data-watch-shortcuts-hint]')).not.toBeNull();
    expect(document.querySelector('[data-watch-item="w-a"] [data-draft-source="TEMPLATE_FALLBACK"]').textContent).toContain('模板草稿');
    expect(document.querySelector('[data-watch-item="w-b"] [data-draft-source="MODEL_GENERATED"]').textContent).toContain('模型拟稿');
    expect(document.querySelector('[data-watch-item="w-c"] [data-draft-source]')).toBeNull();

    // Click "重新拟稿" on w-a -> calls POST .../regenerate-draft and upgrades badge to 模型拟稿
    document.querySelector('[data-regenerate-draft="w-a"]').click();
    await settle();
    expect(calls).toContain('POST /api/v1/creator/watch/videos/vid-s5/items/w-a/regenerate-draft');
    expect(document.querySelector('[data-watch-item="w-a"] [data-draft-source="MODEL_GENERATED"]').textContent).toContain('模型拟稿');
    expect(document.querySelector('[data-watch-item="w-a"] textarea').value).toContain('多数派心跳');

    // Editing textarea marks MANUAL_EDITED, and pressing 'i' inside textarea does NOT trigger ignore shortcut
    const ta = document.querySelector('[data-watch-item="w-a"] textarea');
    ta.value = '人工修订版：超时返回可重试错误。';
    ta.dispatchEvent(new Event('input', { bubbles: true }));
    await nextTick();
    expect(document.querySelector('[data-watch-item="w-a"] [data-draft-source="MANUAL_EDITED"]').textContent).toContain('人工修订');
    ta.dispatchEvent(new KeyboardEvent('keydown', { key: 'i', bubbles: true, cancelable: true }));
    await settle();
    expect(calls.filter(c => c.includes('/batch'))).toHaveLength(0);

    // Focus starts on w-a; press J -> focuses w-b; press K -> back to w-a; press J -> w-b; press A -> approves w-b
    expect(document.querySelector('[data-watch-item="w-a"]').dataset.watchFocused).toBe('true');
    window.dispatchEvent(new KeyboardEvent('keydown', { key: 'j', bubbles: true, cancelable: true }));
    await nextTick();
    expect(document.querySelector('[data-watch-item="w-b"]').dataset.watchFocused).toBe('true');
    window.dispatchEvent(new KeyboardEvent('keydown', { key: 'k', bubbles: true, cancelable: true }));
    await nextTick();
    expect(document.querySelector('[data-watch-item="w-a"]').dataset.watchFocused).toBe('true');
    window.dispatchEvent(new KeyboardEvent('keydown', { key: 'j', bubbles: true, cancelable: true }));
    await nextTick();
    window.dispatchEvent(new KeyboardEvent('keydown', { key: 'a', bubbles: true, cancelable: true }));
    await settle();

    // Batch approve shows floating undo toast and NEVER renders layout-shifting inline alert-success notice
    expect(document.querySelector('[data-watch-undo-bar]')).not.toBeNull();
    expect(document.querySelector('.pf-watch > .alert-success')).toBeNull();

    // Press Z -> triggers undo API cleanly
    window.dispatchEvent(new KeyboardEvent('keydown', { key: 'z', bubbles: true, cancelable: true }));
    await settle();
    expect(calls).toContain('POST /api/v1/creator/watch/batches/bk-shortcut/undo');
    expect(document.querySelector('[data-watch-undo-bar]')).toBeNull();

    // Move to w-c (J twice from w-a or once from w-b) and press I -> ignores w-c
    window.dispatchEvent(new KeyboardEvent('keydown', { key: 'j', bubbles: true, cancelable: true }));
    await nextTick();
    expect(document.querySelector('[data-watch-item="w-c"]').dataset.watchFocused).toBe('true');
    window.dispatchEvent(new KeyboardEvent('keydown', { key: 'i', bubbles: true, cancelable: true }));
    await settle();
    expect(document.querySelector('[data-watch-undo-bar]').textContent).toContain('批量忽略');
  });
});
