// This module and its index are loaded only from the demo feed or watch route.
import {restoreDemoPosts} from './demoInteractions.js';

const base = String(import.meta.env.BASE_URL || '/').replace(/\/?$/, '/');
export const longMediaUrl = path => base + 'demo-media-long/' + String(path).replace(/^long\//, '');
const inlineVttCache = new Map();

function formatVttClock(ms) {
  const total = Math.max(0, Math.round(Number(ms) || 0));
  const h = Math.floor(total / 3_600_000);
  const m = Math.floor((total % 3_600_000) / 60_000);
  const s = Math.floor((total % 60_000) / 1000);
  const frac = total % 1000;
  return `${String(h).padStart(2, '0')}:${String(m).padStart(2, '0')}:${String(s).padStart(2, '0')}.${String(frac).padStart(3, '0')}`;
}

function buildInlineVttUrl(cacheKey, cues) {
  if (!Array.isArray(cues) || !cues.length) return '';
  if (inlineVttCache.has(cacheKey)) return inlineVttCache.get(cacheKey);
  const lines = ['WEBVTT', ''];
  for (const cue of cues) {
    const start = formatVttClock(cue?.start_ms);
    const end = formatVttClock(Math.max((Number(cue?.start_ms) || 0) + 500, Number(cue?.end_ms) || 0));
    const text = String(cue?.text || '').replace(/\r?\n+/g, ' ').trim();
    if (!text) continue;
    lines.push(`${start} --> ${end}`, text, '');
  }
  const vtt = lines.join('\n');
  const url = (typeof Blob !== 'undefined' && typeof URL !== 'undefined' && typeof URL.createObjectURL === 'function')
    ? URL.createObjectURL(new Blob([vtt], { type: 'text/vtt;charset=utf-8' }))
    : `data:text/vtt;charset=utf-8,${encodeURIComponent(vtt)}`;
  inlineVttCache.set(cacheKey, url);
  return url;
}
let pending;

export const LONG_CHANNEL_SLUGS = {
  animation: 'science',
  podcast: 'study-life',
};

export const LONG_CHANNEL_NAMES = {
  'backend-arch': '后端工程',
  'system-design': '系统设计',
  'ai-engineering': 'AI 工程',
  'frontend-eng': '前端工程',
  algorithms: '算法精讲',
  'interview-prep': '面试复盘',
  animation: '科学探索',
  podcast: '学习日常',
  'study-life': '学习日常',
  science: '科学探索',
  'life-notes': '生活随笔',
};

function stableHash(str) {
  let h = 2166136261;
  for (let i = 0; i < str.length; i += 1) {
    h ^= str.charCodeAt(i);
    h = Math.imul(h, 16777619);
  }
  return h >>> 0;
}

/** 优先将广泛硬解兼容的 MP4 排在 AV1 WebM 前，降低跨设备/跨浏览器解码回退概率。 */
export function prioritizeStreamSources(sources) {
  const list = Array.isArray(sources) ? sources.slice() : [];
  if (list.length <= 1) return list;
  const score = s => {
    const type = String(s?.type || '').toLowerCase();
    const url = String(s?.url || '').toLowerCase();
    if (type.includes('mp4') || url.endsWith('.mp4')) return 0;
    if (type.includes('mpeg') || url.endsWith('.mp3')) return 1;
    if (type.includes('vp9') || type.includes('webm')) return 2;
    return 3;
  };
  return list.sort((a, b) => score(a) - score(b));
}

/** 根据真实 FFmpeg 雪碧图精准切片，为长片封面与关键帧墙提供真实原片画面。 */
export function resolveStoryboardCell(board, ms) {
  if (!(board?.interval_s > 0) || !Array.isArray(board.pages) || !board.pages.length) return null;
  const seconds = Math.max(0, Number(ms || 0) / 1000);
  let page = board.pages[0];
  for (const candidate of board.pages) {
    if (seconds >= candidate.start_s) page = candidate;
  }
  if (!page || !(page.frames > 0)) return null;
  const columns = Math.max(1, Number(board.columns) || 1);
  const rows = Math.max(1, Math.ceil(page.frames / columns));
  const rawIndex = Math.floor(Math.max(0, seconds - page.start_s) / board.interval_s);
  const frameIndex = Math.max(0, Math.min(page.frames - 1, rawIndex));
  return {
    sprite_url: longMediaUrl(page.src),
    sprite_cols: columns,
    sprite_rows: rows,
    sprite_col: frameIndex % columns,
    sprite_row: Math.floor(frameIndex / columns),
    frame_index: frameIndex,
  };
}

function buildLongKeyframes(item, chapters) {
  if (!item.storyboard?.pages?.length) return [];
  const duration = Math.max(1, Number(item.duration_ms) || 1);
  const candidates = [];
  for (let i = 0; i < chapters.length; i += 1) {
    const ch = chapters[i];
    const startMs = Number(ch.start_ms) || 0;
    // 对开场 00:00 章节适当往后取 15~25 秒，避开纯黑屏或纯片头遮罩
    const sampleMs = startMs === 0 ? Math.min(Math.round(duration * 0.04), 22_000) : startMs;
    candidates.push({
      unit_key: `${item.id}-kf-ch-${i + 1}`,
      start_ms: startMs,
      sample_ms: sampleMs,
      label: ch.title || `章节 ${i + 1}`,
      text: ch.summary || ch.title || `关键画面 #${i + 1}`,
    });
  }
  // 章节偏少时按时间轴均匀补足至至少 6 帧，便于快速视觉巡览
  if (candidates.length < 6) {
    const target = 6;
    for (let i = 0; i < target; i += 1) {
      const ms = Math.round(((i + 0.5) / target) * duration);
      if (candidates.some(c => Math.abs(c.start_ms - ms) < duration / 12)) continue;
      const ch = [...chapters].reverse().find(c => ms >= (c.start_ms || 0)) || chapters[0];
      candidates.push({
        unit_key: `${item.id}-kf-grid-${i + 1}`,
        start_ms: ms,
        sample_ms: ms,
        label: ch?.title || `画面采样 #${i + 1}`,
        text: ch?.summary || `原片 ${Math.floor(ms / 60000)} 分关键画面`,
      });
    }
  }
  candidates.sort((a, b) => a.start_ms - b.start_ms);
  return candidates.slice(0, 12).map(entry => {
    const cell = resolveStoryboardCell(item.storyboard, entry.sample_ms);
    return cell ? { ...entry, ...cell, source_version: 1 } : entry;
  }).filter(f => Boolean(f.sprite_url));
}

function buildNaturalMetrics(item) {
  const h = stableHash(item.id);
  // 构造跨百 / 千 / 万量级的自然幂律分布（避免全 0 或机械齐平）
  const bucket = h % 10;
  let playCount;
  if (bucket <= 1) {
    // 长尾精品：1,200 ~ 4,800
    playCount = 1240 + (h % 3570);
  } else if (bucket <= 5) {
    // 中腰部技术分享：5,400 ~ 18,900
    playCount = 5420 + ((h >>> 3) % 13480);
  } else if (bucket <= 8) {
    // 高热专栏长课：19,200 ~ 36,800
    playCount = 19230 + ((h >>> 5) % 17590);
  } else {
    // 爆款长片：37,400 ~ 54,900
    playCount = 37410 + ((h >>> 7) % 17490);
  }
  // 弹幕/评论密度较高的长片自然获得小幅正向热度倾斜
  const engagementBoost = 1 + Math.min(0.28, ((item.counts?.danmaku || 0) / 260));
  playCount = Math.round(playCount * engagementBoost);

  const likeRatio = 0.036 + ((h % 41) / 1000); // 3.6% ~ 7.7%
  const likeCount = Math.max(48, Math.round(playCount * likeRatio));
  const isTech = ['backend-arch', 'system-design', 'ai-engineering', 'frontend-eng', 'algorithms', 'interview-prep'].includes(item.category);
  const favFactor = isTech ? (0.56 + (((h >>> 4) % 36) / 100)) : (0.34 + (((h >>> 4) % 28) / 100));
  const favoriteCount = Math.max(26, Math.round(likeCount * favFactor));
  const followerCount = 1380 + ((stableHash(String(item.creator || item.id)) % 46200));

  const featuredRecentOrder = {
    'lc-otel-zero-code': Date.UTC(2026, 11, 29, 13, 30),
    'lc-f1-postmortem': Date.UTC(2026, 11, 29, 12, 15),
    'lc-vllm-tool-use': Date.UTC(2026, 11, 29, 11, 0),
    'lc-java-jfr-ebpf': Date.UTC(2026, 11, 29, 9, 45),
  };
  // 生成 2026-11-05 ~ 2026-12-29 错落的发布时间
  const dayOffset = h % 52;
  const created = featuredRecentOrder[item.id]
    ? new Date(featuredRecentOrder[item.id])
    : new Date(Date.UTC(2026, 11, 28 - dayOffset, 9 + (h % 12), (h >>> 6) % 60));
  const publishedAt = created.toISOString();
  const ownerId = 300 + (stableHash(String(item.creator || item.publisher || item.id)) % 89);

  return { playCount, likeCount, favoriteCount, followerCount, publishedAt, ownerId };
}

function buildEvidenceReport(item, segments) {
  if (!segments.length) return null;
  const picks = [];
  const step = Math.max(1, Math.floor(segments.length / 4));
  for (let i = 0; i < segments.length && picks.length < 4; i += step) {
    const seg = segments[i];
    if (seg?.text?.trim().length >= 16) picks.push(seg);
  }
  if (!picks.length) picks.push(segments[0]);
  return {
    citation_match_rate: 1,
    claim_binding_rate: 1,
    claim_evidence_support_rate: 1,
    supported_count: picks.length,
    contradicted_count: 0,
    insufficient_count: 0,
    verdicts: picks.map((seg, idx) => ({
      claim_id: `${item.id}-claim-${idx + 1}`,
      segment_id: seg.segment_id,
      status: 'SUPPORTED',
      reason_code: 'VERIFIED',
      boundary: 'COMPLETE_SENTENCE',
      timestamp_ms: seg.start_ms,
      source_type: seg.source_type,
      origin: seg.origin,
      time_precision: 'EXACT_MS',
      quote: seg.text,
      assertion: seg.text,
    })),
  };
}

export function validateLongIndex(index) {
  if (index?.schema !== 'pitayaflow.long-demo-index.v1' || !Array.isArray(index.items)) throw new Error('长片索引格式无效');
  for (const item of index.items) {
    if (!/^lc-[a-z0-9-]+$/.test(item.id) || !['audio', 'video'].includes(item.kind) || !(item.duration_ms > 0)
      || !Array.isArray(item.stream_sources) || !item.stream_sources.length
      || item.stream_sources.some(s => !/^https:\/\//.test(s.url) || typeof s.type !== 'string')
      || !Array.isArray(item.captions) || item.captions.some(c => !/^long\/captions\/[a-z0-9.-]+\.vtt$/.test(c.src) || !Array.isArray(c.cues))
      || !Array.isArray(item.chapters) || !Array.isArray(item.danmaku) || !Array.isArray(item.comments)) throw new Error('长片条目格式无效');
    if (item.poster !== null && item.poster !== undefined && (typeof item.poster !== 'string' || !/^(?:long\/)?(?:posters|storyboard)\/[a-z0-9-]+\.(?:jpe?g|webp|png)$/.test(item.poster))) {
      throw new Error('长片海报路径无效');
    }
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
  const metrics = buildNaturalMetrics(item);
  const baseDateMs = Date.parse(metrics.publishedAt) || Date.UTC(2026, 11, 20);

  const comment = (entry, index, parent = null, orderIdx = 0) => {
    const id = item.id + '-comment-' + index;
    const h = stableHash(id);
    const createdAt = new Date(Math.min(Date.UTC(2026, 11, 29, 12, 0), baseDateMs + (orderIdx + 1) * 7_200_000 + (h % 86_400_000))).toISOString();
    return {
      ...entry,
      comment_id: id,
      video_id: item.id,
      author_id: entry.persona,
      author_name: author(entry.persona),
      body: entry.text,
      t_ref_ms: Number.isFinite(Number(entry.t_ref_ms)) ? Number(entry.t_ref_ms) : null,
      anchor: entry.anchor || '',
      like_count: entry.likes || 0,
      is_pinned: Boolean(entry.pinned),
      pinned: Boolean(entry.pinned),
      status: 'ACTIVE',
      origin: 'PRE_AUTHORED_DEMO',
      created_at: createdAt,
      root_id: parent || id,
      parent_id: parent,
      replies: (entry.replies || []).map((r, i) => comment(r, index + '-' + i, id, orderIdx + i + 1)),
    };
  };

  const captions = item.captions.map((track, idx) => ({
    ...track,
    src: track.src ? longMediaUrl(track.src) : buildInlineVttUrl(`${item.id}:${track.lang || idx}`, track.cues),
  }));
  const flatCaptions = (captions[0]?.cues || []).map((c, i) => ({
    ...c,
    segment_id: item.id + '-cap-' + i,
    source_type: 'ASR',
    origin: captions[0].origin,
    time_precision: 'EXACT_MS',
  }));
  const chapters = item.chapters.map((ch, i) => ({
    ...ch,
    id: item.id + '-ch-' + i,
    end_ms: item.chapters[i + 1]?.start_ms || item.duration_ms,
  }));
  const keyframes = buildLongKeyframes(item, chapters);
  const coverSprite = item.storyboard?.pages?.length
    ? resolveStoryboardCell(item.storyboard, Math.min(Math.round(item.duration_ms * 0.14), 120_000))
    : null;
  const streamSources = prioritizeStreamSources(item.stream_sources);
  const mappedComments = item.comments.map((c, i) => comment(c, i, null, i));
  const mappedDanmaku = item.danmaku.map((d, i) => ({
    ...d,
    danmu_id: item.id + '-dm-' + i,
    video_id: item.id,
    source_version: 1,
    playback_ms: d.t_ms,
    origin: 'PRE_AUTHORED_DEMO',
  }));

  const resolvedPoster = item.poster !== undefined
    ? item.poster
    : (item.kind === 'video' ? `posters/${item.id}-poster.jpg` : null);
  const posterUrl = resolvedPoster ? longMediaUrl(resolvedPoster) : null;
  const legacyCoverUrl = legacy?.cover_url || null;
  const coverUrl = posterUrl || legacyCoverUrl || null;
  const coverSrcset = posterUrl
    ? (legacyCoverUrl && legacyCoverUrl !== posterUrl ? `${legacyCoverUrl} 512w, ${posterUrl} 960w` : `${posterUrl} 960w`)
    : null;
  const normalizedChannel = LONG_CHANNEL_SLUGS[item.category] || item.category;
  const featuredFollowingIds = new Set(['lc-zgc-onramp', 'lc-postgres-20y', 'lc-firefox-llm-review']);
  const mapped = {
    ...item,
    long_demo: true,
    video_id: item.id,
    title: item.title_zh,
    description: item.summary_zh || item.original_title || '',
    source_version: 1,
    media_kind: item.kind === 'audio' ? 'MP3' : 'MP4',
    owner_id: metrics.ownerId,
    author_name: item.creator,
    author_bio: `${item.creator} · ${item.publisher}（${item.license} 开放许可原片）`,
    channel_name: LONG_CHANNEL_NAMES[normalizedChannel] || normalizedChannel,
    channel_slug: normalizedChannel,
    created_at: metrics.publishedAt,
    published_at: metrics.publishedAt,
    play_count: metrics.playCount,
    like_count: metrics.likeCount,
    favorite_count: metrics.favoriteCount,
    follower_count: metrics.followerCount,
    following: featuredFollowingIds.has(item.id),
    favorited: item.id === 'lc-zgc-onramp' || item.id === 'lc-mysql84-booking',
    liked: item.id === 'lc-postgres-20y' || item.id === 'lc-firefox-llm-review',
    stream_sources: streamSources,
    playback_url: streamSources[0]?.url,
    preview_url: item.kind === 'audio' ? null : (legacy?.playback_url || null),
    has_audio: true,
    license_attribution: item.publisher + ' · ' + item.license,
    cover_url: coverUrl,
    cover_srcset: coverSrcset,
    cover_sprite: coverSprite,
    legacy_preview: legacy || null,
    caption_tracks: captions,
    captions: flatCaptions,
    segments: flatCaptions,
    chapters,
    keyframes,
    danmaku: mappedDanmaku,
    comments: mappedComments,
    danmu_count: mappedDanmaku.length,
    comment_count: mappedComments.reduce((sum, entry) => sum + 1 + (entry.replies?.length || 0), 0),
    evidence_report: buildEvidenceReport(item, flatCaptions),
  };
  restoreDemoPosts(mapped);
  return mapped;
}

export async function loadMappedLongVideos(legacyVideos = []) {
  const index = await loadLongDemoIndex();
  const byLegacy = new Map((legacyVideos || []).map(v => [v.video_id, v]));
  return index.items.map(item => mapLongVideo(item, item.legacy_demo_id ? byLegacy.get(item.legacy_demo_id) : null));
}

export async function findLongVideo(id, legacyVideos = []) {
  const item = (await loadLongDemoIndex()).items.find(entry => entry.id === id);
  return item ? mapLongVideo(item, legacyVideos.find(v => v.video_id === item.legacy_demo_id)) : null;
}
