import {ref} from 'vue';
import {apiJson} from '../shared/apiClient.js';

// A first-page refresh, account change or sort change invalidates every in-flight continuation.
export function useCommentPages({comments, token, onError}) {
  const nextCursor = ref(null);
  let current = null;

  function resetPages(page) {
    current = page ? {videoId: page.video_id, version: page.source_version, sort: page.sort,
      token: token(), inFlight: new Set()} : null;
    nextCursor.value = page?.next_cursor ?? null;
  }

  async function fetchPage(root) {
    const page = current;
    const cursor = root ? root.next_reply_cursor : nextCursor.value;
    const key = root?.comment_id ?? '';
    if (!page || !cursor || page.token !== token() || page.inFlight.has(key)) return;
    page.inFlight.add(key);
    try {
      const suffix = root ? '/' + encodeURIComponent(key) + '/replies' : '';
      const query = new URLSearchParams({cursor});
      if (!root) query.set('sort', page.sort);
      const result = await apiJson('/community/videos/' + encodeURIComponent(page.videoId)
        + '/comments' + suffix + '?' + query, {token: page.token});
      if (current !== page || page.token !== token()) return;
      if (result.video_id !== page.videoId || result.source_version !== page.version
          || (root ? result.root_id !== key : result.sort !== page.sort) || !Array.isArray(result.items)) {
        throw new Error('讨论内容已变化，请刷新。');
      }
      const list = root ? root.replies : comments.value;
      const seen = new Set(list.map(comment => comment.comment_id));
      for (const item of result.items) {
        if (!seen.has(item.comment_id)) list.push(item);
        seen.add(item.comment_id);
      }
      if (root) root.next_reply_cursor = result.next_cursor ?? null;
      else nextCursor.value = result.next_cursor ?? null;
    } catch (error) {
      if (current === page && page.token === token()) {
        onError(error?.status === 409 ? '评论已更新，请重新选择排序刷新列表。' : String(error?.message || error));
      }
    } finally {
      page.inFlight.delete(key);
    }
  }

  return {nextCursor, resetPages, loadMore: () => fetchPage(null), loadReplies: fetchPage};
}
