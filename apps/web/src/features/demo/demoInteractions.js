// Only explicit, simulated posts survive a refresh in this tab. Never read
// real API state or put private workbench material in browser storage.
const KEY = 'pf-demo-interactions-v1';
const own = row => row?.author_id === 999 && /^cm-(w|demo)-\d+$/.test(row.comment_id);
const identity = video => video.video_id + '@' + video.source_version;

function stored() {
  try {
    const data = JSON.parse(sessionStorage.getItem(KEY) || '{}');
    return data && typeof data === 'object' && !Array.isArray(data) ? data : {};
  } catch {
    return {};
  }
}

export function rememberDemoPosts(video) {
  const id = String(video?.video_id || '');
  if (!id.startsWith('demo-video-') && !id.startsWith('lc-')) return;
  const comments = video.comments || [];
  const posts = comments.flatMap(root => [root, ...(root.replies || [])])
    .filter(own).slice(0, 100).map(({comment_id, body, created_at, parent_id, reply_to_username}) =>
      ({comment_id, body, created_at, parent_id, reply_to_username: reply_to_username || null}));
  const bullets = (video.danmaku || []).filter(item => item.is_self && item.danmu_id?.startsWith('dm-self-'))
    .slice(-100).map(({danmu_id, playback_ms, text, color, mode}) => ({danmu_id, playback_ms, text, color, mode}));
  video.comment_count = comments.reduce((n, row) => n + 1 + (row.replies?.length || 0), 0);
  video.danmu_count = video.danmaku?.length || 0;
  const data = stored();
  data[identity(video)] = {posts, bullets};
  try {
    sessionStorage.setItem(KEY, JSON.stringify(data));
    return true;
  } catch {
    return false;
  }
}

export function restoreDemoPosts(video) {
  const data = stored()[identity(video)];
  if (!data || !Array.isArray(data.posts) || !Array.isArray(data.bullets)) return;
  const byId = new Map((video.comments || []).map(row => [row.comment_id, row]));
  const rows = data.posts.slice(0, 100).filter(row =>
    typeof row?.body === 'string' && row.body.length <= 1000 && /^cm-(w|demo)-\d+$/.test(row.comment_id));
  for (const {comment_id, body, parent_id, created_at, reply_to_username} of [...rows.filter(r => !r.parent_id).reverse(), ...rows.filter(r => r.parent_id)]) {
    if (byId.has(comment_id) || (parent_id && !byId.has(parent_id))) continue;
    const post = {comment_id, video_id: video.video_id, author_id: 999, author_name: '当前体验用户', body,
      parent_id, root_id: parent_id || comment_id, reply_to_username: reply_to_username || null, replies: [],
      can_edit: true, can_delete: true, like_count: 0, status: 'ACTIVE', created_at: typeof created_at === 'string' ? created_at : ''};
    if (parent_id) (byId.get(parent_id).replies ??= []).push(post);
    else { video.comments.unshift(post); byId.set(comment_id, post); }
  }
  const seenBullets = new Set((video.danmaku || []).map(d => d.danmu_id));
  for (const row of data.bullets.slice(-100)) {
    if (seenBullets.has(row?.danmu_id) || typeof row?.text !== 'string' || row.text.length > 200 || !/^dm-self-[\w-]+$/.test(row.danmu_id) ||
        !Number.isSafeInteger(row.playback_ms) || row.playback_ms < 0 || row.playback_ms > video.duration_ms) continue;
    seenBullets.add(row.danmu_id);
    video.danmaku.push({video_id: video.video_id, source_version: video.source_version, is_self: true,
      danmu_id: row.danmu_id, text: row.text, playback_ms: row.playback_ms,
      color: /^[a-z]{1,10}$/.test(row.color) ? row.color : 'white',
      mode: ['top','bottom','scroll'].includes(row.mode) ? row.mode : 'scroll'});
  }
  video.comment_count = video.comments.reduce((n, row) => n + 1 + (row.replies?.length || 0), 0);
  video.danmu_count = video.danmaku.length;
}

export function clearDemoPosts() {
  try { sessionStorage.removeItem(KEY); } catch { return false; }
  return true;
}
