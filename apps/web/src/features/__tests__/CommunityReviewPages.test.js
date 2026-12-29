import {afterEach, expect, test, vi} from 'vitest';
import {createApp, h, nextTick, ref} from 'vue';
import {useCommentPages} from '../community/useCommentPages.js';
import CommentThread from '../community/CommentThread.vue';
import AudienceFeedbackPanel from '../workbench/AudienceFeedbackPanel.vue';

let app;
function mount(component, props) {
  document.body.innerHTML = '<div id="test"></div>';
  app = createApp(component, props);
  app.mount('#test');
}

function response(data) {
  return {status: 200, ok: true, json: async () => data};
}

afterEach(() => {
  app?.unmount();
  vi.unstubAllGlobals();
  vi.restoreAllMocks();
});

test('a reply continuation is scoped to the selected thread and late pages cannot overwrite a new video', async () => {
  const comments = ref([{comment_id: 'r', status: 'DELETED', body: '该评论已删除', reply_count: 3,
    replies: [{comment_id: 'one', body: 'first'}, {comment_id: 'two', body: 'second'}], next_reply_cursor: 'reply'}]);
  const onError = vi.fn();
  const page = useCommentPages({comments, token: () => 'viewer', onError});
  const base = {video_id: 'v', source_version: 2, sort: 'hot'};
  page.resetPages({...base, next_cursor: 'roots'});
  let finish;
  const mock = vi.fn(async url => {
    if (url.endsWith('/comments/r/replies?cursor=reply')) return response({...base, root_id: 'r',
      items: [{comment_id: 'two', body: 'second'}, {comment_id: 'three', body: 'third'}]});
    return new Promise(resolve => { finish = resolve; });
  });
  vi.stubGlobal('fetch', mock);
  mount({render: () => h(CommentThread, {comments: comments.value, nextCursor: page.nextCursor.value,
    onLoadMore: page.loadMore, onLoadReplies: page.loadReplies})});
  expect(document.body.textContent).not.toContain('用户 #null');
  document.querySelector('[data-load-replies]').click();
  await vi.waitFor(() => expect(document.querySelector('[data-comment-id="three"]')).not.toBeNull());
  expect(comments.value[0].replies).toHaveLength(3);
  document.querySelector('[data-load-comments]').click();
  document.querySelector('[data-load-comments]').click();
  expect(mock).toHaveBeenCalledTimes(2);
  page.resetPages();
  comments.value = [];
  finish(response({...base, items: [{comment_id: 'old'}]}));
  await new Promise(resolve => setTimeout(resolve, 0));
  expect(comments.value).toEqual([]);
  expect(onError).not.toHaveBeenCalled();
});

test('only the author loads frozen clusters and exports the displayed report ID', async () => {
  const owner = ref(false);
  const videoId = ref('v');
  const data = {status: 'READY', video_id: 'v', source_version: 2, snapshot_id: 's', report_id: 'r',
    created_at: '2026-12-29T14:00:00Z',
    selection_counts: {raw_comment_count: 3, eligible_comment_count: 2, selected_comment_count: 1,
      raw_danmu_count: 5, eligible_danmu_count: 4, selected_danmu_count: 4},
    question_clusters: [{topic: '原理与原因', source: 'COMMENT', question_count: 1, participant_count: 1,
      quotes: [{comment_id: 'c', text: '为什么会这样？'}]}]};
  const mock = vi.fn(async url => url.includes('export.html')
    ? {status: 200, ok: true, blob: async () => new Blob(['report'])} : response(data));
  vi.stubGlobal('fetch', mock);
  vi.spyOn(window.HTMLAnchorElement.prototype, 'click').mockImplementation(() => {});
  vi.stubGlobal('URL', {createObjectURL: () => 'blob:sample', revokeObjectURL: vi.fn()});
  mount({render: () => h(AudienceFeedbackPanel, {videoId: videoId.value, isOwner: owner.value, token: 'token',
    sourceVersion: 2, isReal: true, items: [{comment_id: 'public', body: '公开评论'}]})});
  expect(document.querySelector('[data-refresh-feedback]')).toBeNull();
  expect(document.querySelector('[data-export-feedback]')).toBeNull();
  expect(document.body.textContent).toContain('公开评论');
  owner.value = true;
  await nextTick();
  document.querySelector('[data-refresh-feedback]').click();
  await vi.waitFor(() => expect(document.body.textContent).toContain('原理与原因'));
  expect(document.body.textContent).toContain('评论 3 / 2 / 1');
  expect(document.querySelector('.pf-time-pill')).toBeNull();
  document.querySelector('[data-export-feedback]').click();
  await vi.waitFor(() => expect(document.body.textContent).toContain('已生成离线'));
  expect(mock.mock.calls[1][0]).toBe('/api/v1/videos/v/watch/feedback-report/export.html?reportId=r');
  videoId.value = 'v2';
  await nextTick();
  expect(document.body.textContent).not.toContain('为什么会这样？');
  expect(document.querySelector('[data-export-feedback]')).toBeNull();
});
