// This module and its index are loaded only from the long-media entry or watch route.
const base = String(import.meta.env.BASE_URL || '/').replace(/\/?$/, '/');
export const longMediaUrl = path => base + 'demo-media-long/' + String(path).replace(/^long\//, '');
let pending;
export function validateLongIndex(index) {
  if (index?.schema !== 'pitayaflow.long-demo-index.v1' || !Array.isArray(index.items)) throw new Error('长片索引格式无效');
  for (const item of index.items) {
    if (!/^lc-[a-z0-9-]+$/.test(item.id) || !['audio','video'].includes(item.kind) || !(item.duration_ms > 0)
      || !Array.isArray(item.stream_sources) || !item.stream_sources.length
      || item.stream_sources.some(s => !/^https:\/\//.test(s.url) || typeof s.type !== 'string')
      || !Array.isArray(item.captions) || item.captions.some(c => !/^long\/captions\/[a-z0-9.-]+\.vtt$/.test(c.src) || !Array.isArray(c.cues))
      || !Array.isArray(item.chapters) || !Array.isArray(item.danmaku) || !Array.isArray(item.comments)) throw new Error('长片条目格式无效');
  }
  return index;
}
export function loadLongDemoIndex() {
  pending ||= fetch(longMediaUrl('long/index.json')).then(r => {
    if (!r.ok) throw new Error('长片索引暂不可用');
    return r.json();
  }).then(validateLongIndex).catch(e => { pending = null; throw e; });
  return pending;
}
export function mapLongVideo(item, legacy) {
  const names = item.persona_names || {};
  const author = key => names[key] || (key === 'curator' ? '火龙果搬运组' : '预写演示观众 ' + key);
  const comment = (entry, index, parent = null) => {
    const id = item.id + '-comment-' + index;
    return {...entry, comment_id: id, video_id: item.id, author_id: entry.persona, author_name: author(entry.persona), body: entry.text,
      like_count: entry.likes || 0, is_pinned: Boolean(entry.pinned), pinned: Boolean(entry.pinned), status: 'ACTIVE', origin: 'PRE_AUTHORED_DEMO',
      root_id: parent || id, parent_id: parent, replies: (entry.replies || []).map((r,i) => comment(r, index + '-' + i, id))};
  };
  const captions = item.captions.map(track => ({...track, src: longMediaUrl(track.src)}));
  return {...item, long_demo: true, video_id: item.id, title: item.title_zh, source_version: 1, media_kind: item.kind === 'audio' ? 'MP3' : 'MP4',
    author_name: item.creator, channel_name: item.category, channel_slug: item.category,
    playback_url: item.stream_sources[0]?.url, has_audio: true, license_attribution: item.publisher + ' · ' + item.license,
    cover_url: legacy?.cover_url || null, legacy_preview: legacy || null, caption_tracks: captions,
    captions: (captions[0]?.cues || []).map((c,i) => ({...c, segment_id: item.id + '-cap-' + i, origin: captions[0].origin})),
    chapters: item.chapters.map((ch,i) => ({...ch, id: item.id + '-ch-' + i, end_ms: item.chapters[i+1]?.start_ms || item.duration_ms})),
    danmaku: item.danmaku.map((d,i) => ({...d, danmu_id: item.id + '-dm-' + i, video_id: item.id, source_version: 1, playback_ms: d.t_ms, origin: 'PRE_AUTHORED_DEMO'})),
    comments: item.comments.map((c,i) => comment(c,i)), danmu_count: item.counts.danmaku, comment_count: item.counts.comments + item.counts.replies};
}
export async function findLongVideo(id, legacyVideos = []) {
  const item = (await loadLongDemoIndex()).items.find(item => item.id === id);
  return item ? mapLongVideo(item, legacyVideos.find(v => v.video_id === item.legacy_demo_id)) : null;
}
