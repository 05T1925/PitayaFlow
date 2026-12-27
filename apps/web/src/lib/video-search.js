// PF-LV-12: pure helpers for the in-video search panel (no model involved anywhere).

/** Same bound as the server: 1 to 100 characters. */
export const MAX_SEARCH_CHARS = 100

/** Shown under every result list: a hit is a related passage, not an answer. */
export const SEARCH_HINT = '相关片段，不代表已回答你的问题'

/**
 * Which endpoint serves the selected video: published videos use the public `/search` (owners too),
 * an owned draft uses `/mine/search`, anything else (withdrawn, someone else's draft) has no search.
 */
export function searchScope(video, owned) {
  if (!video) return null
  if (video.status === 'PUBLISHED') return 'public'
  if (video.status === 'DRAFT' && owned) return 'mine'
  return null
}

/** Path under /api/v1/videos; the exact-word switch selects KEYWORD, otherwise QUESTION. */
export function searchPath(video, {query, exact, scope}) {
  const base = `/${video.video_id}/${scope === 'mine' ? 'mine/' : ''}search`
  return `${base}?sourceVersion=${video.source_version}&q=${encodeURIComponent(query)}&mode=${exact ? 'KEYWORD' : 'QUESTION'}`
}

export function searchFailureText(status) {
  if (status === 400) return '请输入 1～100 个字符的搜索内容'
  if (status === 404) return '视频已变更或不可见，请刷新后再搜索'
  return `搜索失败（${status}）`
}
