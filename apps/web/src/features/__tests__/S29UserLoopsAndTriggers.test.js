import {afterEach, beforeEach, describe, expect, test, vi} from 'vitest';
import {createApp, h, nextTick} from 'vue';
import '../demo/demoData.js';
import CommentWatchWorkbench from '../watch/CommentWatchWorkbench.vue';
import AudienceFeedbackPanel from '../workbench/AudienceFeedbackPanel.vue';
import DualPaneWorkbench from '../workbench/DualPaneWorkbench.vue';
import CourseNotesPanel from '../workbench/CourseNotesPanel.vue';
import CourseStudy from '../workbench/CourseStudy.vue';
import CreatorStudioView from '../creator/CreatorStudioView.vue';
import ReviewPanel from '../../ReviewPanel.vue';
import {clearDemoGapCards, readWorkbenchSource} from '../workbench/workbenchSource.js';

let app;

function jsonResponse(body, status = 200) {
  return new Response(JSON.stringify(body), {
    status,
    headers: { 'Content-Type': 'application/json' },
  });
}

async function settle() {
  for (let i = 0; i < 16; i += 1) {
    await Promise.resolve();
    await nextTick();
  }
  await new Promise(resolve => setTimeout(resolve, 0));
}

function mount(Component, props = {}) {
  app?.unmount();
  document.body.innerHTML = '<div id="s29-root"></div>';
  app = createApp(Component, props);
  app.mount('#s29-root');
  return document.querySelector('#s29-root');
}

function setInput(el, value) {
  el.value = value;
  el.dispatchEvent(new Event(el.tagName === 'SELECT' ? 'change' : 'input', { bubbles: true }));
}

beforeEach(() => {
  localStorage.clear();
  sessionStorage.clear();
  clearDemoGapCards();
  HTMLElement.prototype.scrollTo = vi.fn();
  HTMLElement.prototype.scrollIntoView = vi.fn();
  vi.spyOn(HTMLMediaElement.prototype, 'pause').mockImplementation(() => {});
  vi.spyOn(HTMLMediaElement.prototype, 'play').mockResolvedValue();
});

afterEach(() => {
  app?.unmount();
  app = null;
  clearDemoGapCards();
  vi.restoreAllMocks();
  vi.unstubAllGlobals();
});

describe('S29 Capability 5: creator feedback focus, unanchored candidate labels, queue filter & AudienceFeedbackPanel', () => {
  test('real mode calls POST feedback-focus, renders 4-way counts, timecode vs keyword candidate alignment, and filters left queue into approval flow', async () => {
    const focusBodies = [];
    const batchBodies = [];
    const items = [
      {
        item_id: 'w-focus-1',
        review_revision: '2:1:1',
        video_id: 'vid-5',
        comment_id: 'c-focus-1',
        comment_author_name: '学员甲',
        comment_body: '01:20 提到的 ReadIndex 心跳超时怎么处理？',
        lane: 'NEEDS_REPLY',
        primary_reason: 'AUDIENCE_QUESTION',
        guard_flags: [],
        draft_reply: '心跳超时会返回可重试错误。',
        status: 'PENDING',
      },
      {
        item_id: 'w-other-2',
        review_revision: '2:2:1',
        video_id: 'vid-5',
        comment_id: 'c-other-2',
        comment_author_name: '学员乙',
        comment_body: '讲解很清楚！',
        lane: 'PRAISE_FAST',
        primary_reason: 'PURE_PRAISE_OR_BOOKMARK',
        guard_flags: [],
        draft_reply: '感谢支持！',
        status: 'PENDING',
      },
    ];
    vi.stubGlobal('fetch', vi.fn(async (url, opts = {}) => {
      const path = String(url);
      if (path.endsWith('/creator/watch/portal')) {
        return jsonResponse({
          total_videos: 1,
          total_pending: 2,
          total_praise_fast: 1,
          total_blocked: 0,
          videos: [{ video_id: 'vid-5', title: 'Raft 一致性课', status: 'PUBLISHED', source_version: 2, pending_count: 2 }],
        });
      }
      if (path.endsWith('/creator/watch/videos/vid-5/items')) {
        return jsonResponse({ video_id: 'vid-5', source_version: 2, items });
      }
      if (path.endsWith('/creator/watch/videos/vid-5/feedback-report')) {
        return jsonResponse({
          report_id: 'rep-5',
          snapshot_id: 'snap-5',
          video_id: 'vid-5',
          source_version: 2,
          status: 'READY',
          total_danmu: 12,
          total_comments: 5,
          question_clusters: [],
        });
      }
      if (path.endsWith('/creator/watch/videos/vid-5/feedback-focus') && opts.method === 'POST') {
        focusBodies.push(JSON.parse(opts.body));
        return jsonResponse({
          video_id: 'vid-5',
          source_version: 2,
          focus_query: 'ReadIndex',
          snapshot_id: 'snap-5',
          audience_disclaimer: '以下内容汇总自观众弹幕与评论，仅代表观众观点与疑问，不代表原片事实。',
          counts: { raw_comments: 5, raw_danmu: 12, eligible_comments: 4, eligible_danmu: 7, selected_comments: 2, selected_danmu: 0, focused_comments: 2, focused_danmu: 0, missing_timestamp_comments: 1 },
          focused_threads: [
            {
              root_comment_id: 'c-focus-1',
              matched_comment_id: 'c-focus-1',
              watch_item_id: 'w-focus-1',
              author_name: '学员甲',
              root_body: '01:20 提到的 ReadIndex 心跳超时怎么处理？',
              time_anchor_ms: 80_000,
              matched_terms: ['ReadIndex'],
              replies: [{ comment_id: 'c-focus-1-r1', author_name: '学员丙', body: '同问线性一致读超时' }],
              segment_links: [{ segment_id: 11, start_ms: 78_000, end_ms: 86_000, quote: 'ReadIndex 需等待一轮多数派心跳确认。', match_mode: 'TIMELINE_ALIGNED' }],
            },
          ],
          unanchored_comments: [
            {
              root_comment_id: 'c-unanchored',
              matched_comment_id: 'c-unanchored',
              author_name: '学员丁',
              root_body: 'ReadIndex 没听懂能再讲下吗',
              time_anchor_ms: null,
              matched_terms: ['ReadIndex'],
              match_mode: 'KEYWORD_CANDIDATE',
              replies: [],
              segment_links: [{ segment_id: 11, start_ms: 78_000, end_ms: 86_000, quote: 'ReadIndex 需等待一轮多数派心跳确认。', match_mode: 'KEYWORD_CANDIDATE' }],
            },
          ],
          focused_danmu: [{ danmu_id: 'dm-1', playback_ms: 81_000, text_content: 'ReadIndex 这里关键' }],
        });
      }
      if (path.endsWith('/creator/watch/videos/vid-5/batch') && opts.method === 'POST') {
        const body = JSON.parse(opts.body);
        batchBodies.push(body);
        return jsonResponse({
          batch_key: 'bk-focus',
          video_id: 'vid-5',
          action: body.action,
          affected_count: body.item_ids.length,
          affected_item_ids: body.item_ids,
          undo_expires_at: new Date(Date.now() + 9000).toISOString(),
        });
      }
      throw new Error(`unexpected ${path}`);
    }));

    const root = mount(CommentWatchWorkbench, { token: 'creator-tok', demoMode: false });
    await settle();

    expect(root.querySelector('[data-export-feedback-html]')).not.toBeNull();
    setInput(root.querySelector('[data-feedback-focus-input]'), 'ReadIndex');
    await nextTick();
    root.querySelector('[data-feedback-focus-submit]').click();
    await settle();

    expect(focusBodies).toEqual([{ focus_query: 'ReadIndex', snapshot_id: 'snap-5' }]);
    const countsText = root.querySelector('[data-focus-counts]').textContent;
    expect(countsText).toContain('原始 17');
    expect(countsText).toContain('合格 11');
    expect(countsText).toContain('入选 2');
    expect(countsText).toContain('缺时间码 1');
    expect(root.querySelector('[data-feedback-focus-result]').textContent).toContain('观众观点不构成课程事实');
    expect(root.querySelector('[data-focus-thread="c-focus-1"] [data-focus-alignment="TIMECODE_ALIGNED"]').textContent).toContain('时间轴对齐');
    expect(root.querySelector('[data-focus-thread="c-unanchored"] [data-focus-alignment="KEYWORD_CANDIDATE"]').textContent).toContain('关键词候选 · 需确认');

    // Click "在左侧值守审稿" -> filters left queue down to w-focus-1 and approves cleanly
    expect(root.querySelectorAll('[data-watch-item]')).toHaveLength(2);
    root.querySelector('[data-focus-filter-queue]').click();
    await settle();
    expect(root.querySelector('[data-focus-queue-filter]')).not.toBeNull();
    expect(root.querySelectorAll('[data-watch-item]')).toHaveLength(1);
    expect(root.querySelector('[data-watch-item="w-focus-1"]')).not.toBeNull();

    const approveBtn = [...root.querySelectorAll('[data-watch-item="w-focus-1"] button')].find(b => b.textContent.includes('发布此条回复'));
    approveBtn.click();
    await settle();
    expect(batchBodies[0].item_ids).toEqual(['w-focus-1']);

    root.querySelector('[data-clear-focus-filter]').click();
    await settle();
    expect(root.querySelector('[data-focus-queue-filter]')).toBeNull();
    expect(root.querySelectorAll('[data-watch-item]')).toHaveLength(2);
  });

  test('demo mode feedback focus runs deterministically with zero fetch; AudienceFeedbackPanel preserves comment timecodes and filters by keyword', async () => {
    const fetchMock = vi.fn();
    vi.stubGlobal('fetch', fetchMock);

    const watchRoot = mount(CommentWatchWorkbench, { token: '', demoMode: true });
    await settle();
    await vi.waitFor(() => expect(watchRoot.querySelector('[data-feedback-focus-input]')).not.toBeNull());
    const firstCommentBody = watchRoot.querySelector('[data-watch-item] .pf-watch-card__body')?.textContent?.trim() || '';
    const querySeed = firstCommentBody.slice(0, 4) || '时间';
    setInput(watchRoot.querySelector('[data-feedback-focus-input]'), querySeed);
    await nextTick();
    watchRoot.querySelector('[data-feedback-focus-submit]').click();
    await settle();

    expect(watchRoot.querySelector('[data-feedback-focus-result]')).not.toBeNull();
    expect(watchRoot.querySelector('[data-focus-counts]')).not.toBeNull();
    expect(fetchMock).not.toHaveBeenCalled();

    // AudienceFeedbackPanel keeps t_ref_ms & body-parsed timestamps on comments, respects maxMs, and filters by focus keyword
    const seeks = [];
    app.unmount();
    document.body.innerHTML = '<div id="s29-root"></div>';
    app = createApp({
      setup() {
        return () => h(AudienceFeedbackPanel, {
          videoId: 'v-fb',
          demoMode: true,
          maxMs: 120_000,
          items: [
            { comment_id: 'cm-1', body: '00:45 这里的隔离级别为什么没锁住幻读？', t_ref_ms: 45_000 },
            { comment_id: 'cm-2', body: '01:10 索引下推和回表次数怎么算？' },
            { comment_id: 'cm-3', body: '09:50 超出视频总时长不应被解析成锚点' },
          ],
          onSeek: ms => seeks.push(ms),
        });
      },
    });
    app.mount('#s29-root');
    await settle();

    const pillsBefore = [...document.querySelectorAll('.pf-feedback-cluster .pf-time-pill')].map(n => n.textContent.trim());
    expect(pillsBefore).toContain('00:45');
    expect(pillsBefore).toContain('01:10');
    expect(pillsBefore).not.toContain('09:50');

    setInput(document.querySelector('[data-audience-focus-input]'), '回表');
    await settle();
    expect(document.querySelector('[data-audience-feedback-panel]').textContent).toContain('索引下推');
    expect(document.querySelector('[data-audience-feedback-panel]').textContent).not.toContain('隔离级别');
    document.querySelector('.pf-feedback-cluster .pf-time-pill').click();
    expect(seeks).toEqual([70_000]);
    expect(fetchMock).not.toHaveBeenCalled();
  });
});

describe('S29 Capability 6: repractice return-jump, full answer_refs concatenation, 3-column workbench & condition check', () => {
  test('workbenchSource allows source_stale=false && stale=true and concatenates all answer_refs without substituting question_refs', async () => {
    vi.stubGlobal('fetch', vi.fn(async url => {
      const path = String(url);
      if (path.endsWith('/transcript')) {
        return jsonResponse({ revision: 3, segments: [{ id: 's1', startMs: 0, endMs: 1000, role: 'ME', text: 'A1' }] });
      }
      if (path.endsWith('/review')) {
        return jsonResponse([{ task_id: 'rev-s29', status: 'SUCCEEDED', stale: true, source_stale: false, practice_editable: true, source_revision: 3 }]);
      }
      if (path.endsWith('/review/rev-s29')) {
        return jsonResponse({
          task_id: 'rev-s29',
          status: 'SUCCEEDED',
          stale: true,
          source_stale: false,
          practice_editable: true,
          report: {
            source_revision: 3,
            questions: [
              {
                id: 'q-multi',
                status: 'answered',
                question_refs: [{ segment_id: 'q1', start_ms: 0, end_ms: 1000, text: '面试官问题：缓存雪崩怎么办？' }],
                answer_refs: [
                  { segment_id: 'a1', start_ms: 1000, end_ms: 3000, text: '第一段原回答：加随机过期抖动。' },
                  { segment_id: 'a2', start_ms: 3000, end_ms: 6000, text: '第二段原回答：互斥锁重建并配合只读快照。' },
                ],
                gaps: ['补充锁超时边界'],
              },
              {
                id: 'q-no-ans',
                status: 'no_answer',
                question_refs: [{ segment_id: 'q2', start_ms: 7000, end_ms: 9000, text: '面试官问题：脑裂为什么丢数据？' }],
                answer_refs: [],
                gaps: ['解释全量同步覆盖机制'],
              },
            ],
          },
        });
      }
      throw new Error(`unexpected ${path}`);
    }));

    const out = await readWorkbenchSource({ id: 'm-s29', kind: 'INTERVIEW', source_version: 1 }, 'tok');
    expect(out.reviewTaskId).toBe('rev-s29');
    expect(out.questions).toHaveLength(2);
    expect(out.questions[0].original_answer).toBe('第一段原回答：加随机过期抖动。\n第二段原回答：互斥锁重建并配合只读快照。');
    expect(out.questions[1].original_answer).toBe('');
    expect(out.questions[1].original_answer).not.toContain('面试官问题');
  });

  test('ReviewPanel allows source_stale=false && stale=true return-jump, renders 3-column repractice workbench, loads repractice-context and runs repractice-check', async () => {
    const calls = [];
    const onSeek = vi.fn();
    const onOpenCourse = vi.fn();
    vi.stubGlobal('fetch', vi.fn(async (url, opts = {}) => {
      const path = String(url);
      const method = opts.method || 'GET';
      calls.push(`${method} ${path}`);
      if (path.endsWith('/outline')) return jsonResponse({ revision: 1, groups: [] });
      if (path.endsWith('/media/m-re/materials')) return jsonResponse({ revision: 0, materials: [] });
      if (path.endsWith('/materials') || path.endsWith('/practice')) return jsonResponse([]);
      if (path.endsWith('/media/m-re/review')) {
        return jsonResponse([{ task_id: 'task-re', status: 'SUCCEEDED', source_revision: 2, outline_revision: 1, stale: true, source_stale: false, practice_editable: true }]);
      }
      if (path.endsWith('/media/m-re/review/task-re')) {
        return jsonResponse({
          task_id: 'task-re',
          status: 'SUCCEEDED',
          source_revision: 2,
          stale: true,
          source_stale: false,
          practice_editable: true,
          report: {
            source_revision: 2,
            materials: [],
            unassigned_refs: [],
            summary: { preparation: [0], preparation_top: [0], verification: [], conclusion: '准备 Q1' },
            questions: [{
              id: 'q-brain',
              status: 'too_brief',
              question_refs: [{ segment_id: 'qs1', start_ms: 2000, end_ms: 4000, text: '主从脑裂为什么会丢数据？' }],
              answer_refs: [
                { segment_id: 'as1', start_ms: 4500, end_ms: 7000, text: '我只记得是异步复制导致的。' },
                { segment_id: 'as2', start_ms: 7000, end_ms: 9500, text: '具体参数没记清。' },
              ],
              covered_points: [],
              gaps: ['缺少 min-replicas-to-write 与 max-lag 止损条件说明'],
              reason: '回答过短',
              advice: '补充止损条件与旧主重连覆盖过程',
            }],
          },
        });
      }
      if (path.endsWith('/media/m-re/review/questions/q-brain/repractice-context')) {
        return jsonResponse({
          course_cards: [
            { card_id: 'lc-1', video_id: 'v-raft', video_title: 'Redis 复制与脑裂排查', source_version: 2, start_ms: 95_000, end_ms: 112_000, availability: 'AVAILABLE', quote: '配置 min-replicas-to-write 与 max-lag 限制旧主写入窗口。' },
            { card_id: 'lc-2', video_id: 'v-old', video_title: '旧版课程片段', source_version: 1, start_ms: 10_000, end_ms: 20_000, availability: 'SOURCE_STALE', note: '旧版字幕摘录' },
          ],
        });
      }
      if (path.endsWith('/media/m-re/review/questions/q-brain/repractice-check') && method === 'POST') {
        const body = JSON.parse(opts.body);
        const hasCondition = body.revised_answer.includes('当') || body.revised_answer.includes('小于');
        return jsonResponse({
          scoring_enabled: false,
          mode: 'DETERMINISTIC_REPRACTICE_CHECK',
          sentence_checks: [{ sentence: body.revised_answer, verdict: hasCondition ? 'CONDITION_GROUNDED' : 'KEYWORD_ONLY_UNSUPPORTED', missing_conditions: hasCondition ? [] : ['未说明 min-replicas-to-write 触发拒绝写入的阈值条件'] }],
          summary: {
            total_added_sentences: 1,
            condition_grounded_count: hasCondition ? 1 : 0,
            keyword_only_count: hasCondition ? 0 : 1,
            ungrounded_count: 0,
            remaining_conditions: hasCondition ? [] : ['未说明 min-replicas-to-write 触发拒绝写入的阈值条件'],
          },
        });
      }
      throw new Error(`unexpected ${method} ${path}`);
    }));

    const root = mount({
      setup() {
        return () => h(ReviewPanel, {
          token: 'tok-re',
          mediaId: 'm-re',
          initialTarget: { mediaId: 'm-re', questionId: 'q-brain' },
          transcript: { revision: 2, current_revision: 2, segments: [] },
          onSeek,
          onOpenCourse,
        });
      },
    });
    await settle();

    // Return-jump was NOT blocked by stale=true when source_stale=false!
    expect(onSeek).toHaveBeenCalledWith({ startMs: 2000 });
    const workbench = root.querySelector('[data-repractice-workbench="q-brain"]');
    expect(workbench).not.toBeNull();
    expect(workbench.querySelector('[data-repractice-col="fact"] [data-repractice-original-answer]').textContent)
      .toBe('我只记得是异步复制导致的。\n具体参数没记清。');

    // Load repractice context cards (AVAILABLE & SOURCE_STALE)
    workbench.querySelector('[data-load-repractice-context="q-brain"]').click();
    await settle();
    expect(calls).toContain('GET /api/v1/media/m-re/review/questions/q-brain/repractice-context');
    expect(workbench.querySelector('[data-repractice-card-status="AVAILABLE"]')).not.toBeNull();
    expect(workbench.querySelector('[data-repractice-card-status="SOURCE_STALE"]')).not.toBeNull();

    // Jump to course carries interviewContext
    workbench.querySelector('[data-repractice-card-jump="lc-1"]').click();
    expect(onOpenCourse).toHaveBeenCalledWith(expect.objectContaining({
      video_id: 'v-raft',
      start_ms: 95_000,
      interviewContext: expect.objectContaining({ mediaId: 'm-re', questionId: 'q-brain' }),
    }));

    // Keyword-only draft -> KEYWORD_ONLY_UNSUPPORTED + remaining_conditions
    const ta = workbench.querySelector('textarea[aria-label="q-brain 文字练习稿"]');
    setInput(ta, '加上 min-replicas-to-write 和 max-lag。');
    await nextTick();
    workbench.querySelector('[data-run-repractice-check="q-brain"]').click();
    await settle();
    expect(calls).toContain('POST /api/v1/media/m-re/review/questions/q-brain/repractice-check');
    expect(workbench.querySelector('[data-repractice-check-result="q-brain"]').dataset.checkVerdict).toBe('KEYWORD_ONLY_UNSUPPORTED');
    expect(workbench.querySelector('[data-remaining-conditions]').textContent).toContain('阈值条件');
    expect(workbench.querySelector('[data-repractice-check-disclaimer]').textContent).toContain('确定性校验 · 不打综合分');

    // Condition-grounded draft -> CONDITION_GROUNDED
    setInput(ta, '当健康从节点数小于 min-replicas-to-write 且复制延迟超过 max-lag 阈值时，旧主拒绝继续写入以止损。');
    await nextTick();
    workbench.querySelector('[data-run-repractice-check="q-brain"]').click();
    await settle();
    expect(workbench.querySelector('[data-repractice-check-result="q-brain"]').dataset.checkVerdict).toBe('CONDITION_GROUNDED');
  });

  test('demo mode closes full loop: gap save-card in tab memory -> open course with return banner -> return to original question -> deterministic condition check without fetch', async () => {
    const fetchMock = vi.fn();
    vi.stubGlobal('fetch', fetchMock);

    const root = mount(DualPaneWorkbench, { demoMode: true, token: '' });
    await settle();
    await vi.waitFor(() => expect(root.querySelector('[data-gap-links="q-2"] button')).not.toBeNull());

    // Expand gap course links for q-2 & save demo card into tab memory
    root.querySelector('[data-gap-links="q-2"] button').click();
    await settle();
    await vi.waitFor(() => expect(root.querySelector('[data-gap-links="q-2"] [data-save-gap-card]')).not.toBeNull());
    const saveBtn = root.querySelector('[data-gap-links="q-2"] [data-save-gap-card]');
    expect(saveBtn.disabled).toBe(false);
    saveBtn.click();
    await settle();
    expect(root.querySelector('[data-demo-saved-gap-cards]')).not.toBeNull();

    // Jump to course -> shows [data-interview-repractice-banner]
    root.querySelector('[data-gap-links="q-2"] [data-open-gap-course]').click();
    await settle();
    const banner = root.querySelector('[data-interview-repractice-banner]');
    expect(banner).not.toBeNull();
    expect(banner.textContent).toContain('正在为面试原题补课');

    // Return to interview original question -> auto-opens q-2 practice drawer
    banner.querySelector('[data-return-interview-repractice]').click();
    await settle();
    await vi.waitFor(() => expect(root.querySelector('[data-practice-draft-input="q-2"]')).not.toBeNull());

    // Keyword-only vs condition-grounded check in demo mode (zero fetch)
    const input = root.querySelector('[data-practice-draft-input="q-2"]');
    setInput(input, '用本地缓存和加盐。');
    await nextTick();
    root.querySelector('[data-run-repractice-check="q-2"]').click();
    await settle();
    expect(root.querySelector('[data-repractice-check-result="q-2"]').dataset.checkVerdict).toBe('KEYWORD_ONLY_UNSUPPORTED');

    setInput(input, '当单热 Key 超过 5000 QPS 阈值时下发本地 2s 短 TTL 并配合写后广播失效，同时权衡加盐拆分后的写放大成本。');
    await nextTick();
    root.querySelector('[data-run-repractice-check="q-2"]').click();
    await settle();
    expect(root.querySelector('[data-repractice-check-result="q-2"]').dataset.checkVerdict).toBe('CONDITION_GROUNDED');
    expect(fetchMock).not.toHaveBeenCalled();
  });
});

describe('S29 Trigger 7: creator index gap health check and async idempotent repair', () => {
  test('real mode inspects GET /retrieval/videos/{id}/index-gap and triggers POST /index-repair with { async: true }', async () => {
    const repairRequests = [];
    vi.stubGlobal('fetch', vi.fn(async (url, opts = {}) => {
      const path = String(url);
      if (path.endsWith('/community/channels')) return jsonResponse({ items: [{ slug: 'backend', name: '后端' }] });
      if (path.endsWith('/community/my-videos?limit=50')) {
        return jsonResponse({ items: [{ video_id: 'v-idx-1', title: '存储引擎实战', status: 'PUBLISHED', source_version: 2, duration_ms: 180_000 }] });
      }
      if (path.endsWith('/retrieval/videos/v-idx-1/index-gap')) {
        return jsonResponse({
          video_id: 'v-idx-1',
          active_namespace: 'bge-small-zh-v1.5',
          eligible_segments: 24,
          indexed_segments: 20,
          missing_segments: 4,
          orphan_embeddings: 1,
          stale_version_embeddings: 0,
          needs_repair: true,
          gap_reasons: ['NOT_INDEXED_AFTER_IMPORT_OR_EDIT', 'ORPHAN_EMBEDDINGS_PRESENT'],
        });
      }
      if (path.endsWith('/retrieval/videos/v-idx-1/index-repair') && opts.method === 'POST') {
        repairRequests.push(JSON.parse(opts.body));
        return jsonResponse({ job_id: 'job-repair-77', status: 'QUEUED', idempotent: true }, 202);
      }
      return jsonResponse({ items: [] });
    }));

    const root = mount(CreatorStudioView, { token: 'creator-tok', demoMode: false, initialTab: 'manage' });
    await settle();

    root.querySelector('[data-index-gap-btn="v-idx-1"]').click();
    await settle();
    const panel = root.querySelector('[data-index-gap-panel="v-idx-1"]');
    expect(panel).not.toBeNull();
    expect(panel.textContent).toContain('bge-small-zh-v1.5');
    expect(panel.textContent).toContain('24');
    expect(panel.textContent).toContain('20');
    expect(panel.textContent).toContain('4');
    expect(panel.textContent).toContain('1');
    expect(panel.textContent).toContain('NOT_INDEXED_AFTER_IMPORT_OR_EDIT');

    panel.querySelector('[data-index-repair-btn="v-idx-1"]').click();
    await settle();
    expect(repairRequests).toEqual([{ async: true }]);
    expect(panel.querySelector('[data-index-repair-result]').textContent).toContain('job-repair-77');
    expect(panel.querySelector('[data-index-repair-result]').textContent).toContain('幂等');
  });

  test('demo mode shows simulated index health summary with zero fetch and explicit worker note', async () => {
    const fetchMock = vi.fn();
    vi.stubGlobal('fetch', fetchMock);

    const root = mount(CreatorStudioView, { token: '', demoMode: true, initialTab: 'manage' });
    await settle();
    await vi.waitFor(() => expect(root.querySelector('[data-index-gap-btn]')).not.toBeNull());

    const btn = root.querySelector('[data-index-gap-btn]');
    const videoId = btn.dataset.indexGapBtn;
    btn.click();
    await settle();

    const panel = root.querySelector(`[data-index-gap-panel="${videoId}"]`);
    expect(panel).not.toBeNull();
    expect(panel.querySelector('[data-index-gap-demo-note]').textContent).toContain('演示态仅展示模拟体检，真实补建由自部署 Worker 幂等执行');
    expect(fetchMock).not.toHaveBeenCalled();
  });
});

describe('S29 Trigger 8: course notes subtitle impact preview, manual protection & demo local recompute', () => {
  test('CourseNotesPanel loads impact-preview on STALE notes, preserves manual revisions by default, allows explicit chapter overwrite and calls recompute-affected', async () => {
    const recomputeBodies = [];
    const staleNotes = {
      exists: true,
      notes_id: 'cn-stale-1',
      video_id: 'vid-cn-8',
      video_title: '分布式事务精讲',
      source_version: 2,
      plan_rule: 'chapter-plan-1',
      generation_mode: 'EXTRACTIVE_LOCAL',
      status: 'STALE',
      read_only: true,
      notice: '字幕已修订，建议核对受影响章节。',
      ready_chapters: 3,
      total_chapters: 3,
      chapters: [
        { chapter_no: 1, start_ms: 0, end_ms: 60_000, unit_count: 2, rev: 1, revision_count: 0, max_revisions: 3, status: 'READY', title: '两阶段提交', key_points: [], self_test: [], mistakes: [] },
        { chapter_no: 2, start_ms: 60_000, end_ms: 120_000, unit_count: 2, rev: 2, revision_count: 1, max_revisions: 3, status: 'READY', title: 'Outbox 幂等', key_points: [], self_test: [], mistakes: [] },
        { chapter_no: 3, start_ms: 120_000, end_ms: 180_000, unit_count: 2, rev: 1, revision_count: 0, max_revisions: 3, status: 'READY', title: '补偿对账', key_points: [], self_test: [], mistakes: [] },
      ],
    };

    vi.stubGlobal('fetch', vi.fn(async (url, opts = {}) => {
      const path = String(url);
      if (path.endsWith('/videos/vid-cn-8/course-notes')) return jsonResponse(staleNotes);
      if (path.endsWith('/course-notes/cn-stale-1/impact-preview')) {
        return jsonResponse({
          summary: { total_chapters: 3, reusable_chapters: 1, recompute_chapters: 1, review_chapters: 1, manual_revision_chapters: 1, reusable_ratio: 0.3333 },
          chapters: [
            { chapter_no: 1, title: '两阶段提交', impact_status: 'TEXT_CHANGED', has_manual_revision: false },
            { chapter_no: 2, title: 'Outbox 幂等', impact_status: 'BOUNDARY_DRIFT', has_manual_revision: true },
            { chapter_no: 3, title: '补偿对账', impact_status: 'REUSABLE_REBIND', has_manual_revision: false },
          ],
        });
      }
      if (path.endsWith('/course-notes/cn-stale-1/recompute-affected') && opts.method === 'POST') {
        const body = JSON.parse(opts.body);
        recomputeBodies.push(body);
        return jsonResponse({
          ...staleNotes,
          status: 'READY',
          read_only: false,
          notice: '',
          recompute_summary: { reused_chapters: 1, recomputed_chapters: 1, preserved_manual_chapters: body.overwrite_chapter_nos.length ? 0 : 1 },
        });
      }
      throw new Error(`unexpected ${path}`);
    }));

    const root = mount(CourseNotesPanel, { token: 'tok-cn', video: { video_id: 'vid-cn-8', source_version: 2, title: '分布式事务精讲' } });
    await settle();

    const impactPanel = root.querySelector('[data-notes-impact-panel]');
    expect(impactPanel).not.toBeNull();
    expect(impactPanel.querySelector('[data-notes-impact-summary]').textContent).toContain('可复用重绑 1 章（33%）');
    expect(impactPanel.querySelector('[data-impact-chapter="1"]').textContent).toContain('正文变化');
    expect(impactPanel.querySelector('[data-impact-chapter="2"]').textContent).toContain('人工修订受保护');
    expect(impactPanel.querySelector('[data-impact-chapter="3"]').textContent).toContain('可复用重绑');
    const overwriteBox = impactPanel.querySelector('[data-allow-overwrite-manual="2"]');
    expect(overwriteBox.checked).toBe(false);

    // Default recompute protects chapter 2 manual revision
    impactPanel.querySelector('[data-recompute-affected-btn]').click();
    await settle();
    expect(recomputeBodies).toEqual([{
      generation_mode: 'EXTRACTIVE_LOCAL',
      preserve_manual_revisions: true,
      overwrite_chapter_nos: [],
    }]);
    expect(root.querySelector('[data-recompute-summary]').textContent).toContain('复用 1 章 / 重算 1 章 / 保留人工修订 1 章');

    // Re-open impact preview and explicitly opt in to overwrite chapter 2
    root.querySelector('[data-check-notes-impact]').click();
    await settle();
    const box2 = root.querySelector('[data-allow-overwrite-manual="2"]');
    box2.click();
    await nextTick();
    root.querySelector('[data-recompute-affected-btn]').click();
    await settle();
    expect(recomputeBodies[1].overwrite_chapter_nos).toEqual([2]);
  });

  test('CourseStudy demo mode provides zero-fetch subtitle revision impact preview and local recompute', async () => {
    const fetchMock = vi.fn();
    vi.stubGlobal('fetch', fetchMock);

    const root = mount(CourseStudy, {
      token: '',
      source: {
        id: 'demo-course-8',
        kind: 'VIDEO',
        mediaKind: 'MP4',
        isReal: false,
        source_version: 1,
        duration_ms: 180_000,
        chapters: [
          { id: 'c1', title: '缓存雪崩背景', start_ms: 0, end_ms: 60_000, summary: '介绍背景' },
          { id: 'c2', title: '互斥锁与抖动', start_ms: 60_000, end_ms: 120_000, summary: '介绍机制' },
          { id: 'c3', title: '线上观测指标', start_ms: 120_000, end_ms: 180_000, summary: '介绍指标' },
        ],
        segments: [{ segment_id: 's1', start_ms: 0, end_ms: 5000, text: '示例逐字稿' }],
      },
    });
    await settle();

    root.querySelector('[data-toggle-demo-notes-impact]').click();
    await settle();
    const panel = root.querySelector('[data-demo-notes-impact]');
    expect(panel).not.toBeNull();
    expect(panel.querySelector('[data-demo-impact-chapter="1"]').textContent).toContain('正文变化');
    expect(panel.querySelector('[data-demo-impact-chapter="2"]').textContent).toContain('人工修订受保护');
    expect(panel.querySelector('[data-demo-impact-chapter="3"]').textContent).toContain('可复用重绑');

    panel.querySelector('[data-demo-recompute-affected]').click();
    await settle();
    expect(panel.querySelector('[data-demo-recompute-summary]').textContent).toContain('复用 1 章 / 重算 1 章 / 保留人工修订 1 章');
    expect(panel.querySelector('[data-demo-impact-chapter="1"]').textContent).toContain('r2');
    expect(panel.querySelector('[data-demo-impact-chapter="2"]').textContent).toContain('r2');
    expect(fetchMock).not.toHaveBeenCalled();
  });
});
