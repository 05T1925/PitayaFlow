/**
 * 轻量 Demo 首页/搜索清单：仅导出频道、热搜、基础统计与卡片摘要投影，
 * 严禁引入重字幕、全量评论弹幕、Trace 或助手对话回放数据。
 */
import demoFeedSummary from './demoFeedSummary.json';

export const DEMO_MEDIA_BASE = String(import.meta.env?.BASE_URL || '/').replace(/\/?$/, '/');

export function demoMediaUrl(file) {
  return file ? DEMO_MEDIA_BASE + 'demo-media/' + file : '';
}

export const AUDIENCE_OPINION_DISCLAIMER = '以下内容汇总自观众弹幕与评论，仅代表观众观点与疑问，不代表原片事实，不污染视频事实库或个人面试数据。';

export const DEMO_CHANNELS = [
  {slug: 'backend-arch', name: '后端工程', description: 'JVM 调优、存储引擎与数据库工程实践', sort_order: 1},
  {slug: 'system-design', name: '系统设计', description: '分布式一致性、高并发架构与容量规划', sort_order: 2},
  {slug: 'ai-engineering', name: 'AI 工程', description: 'Agent 编排、上下文控制与证据核验', sort_order: 3},
  {slug: 'frontend-eng', name: '前端工程', description: '浏览器、渲染与性能优化', sort_order: 4},
  {slug: 'algorithms', name: '算法精讲', description: '内核追踪、内存分配与多媒体底层原理', sort_order: 5},
  {slug: 'interview-prep', name: '面试复盘', description: '模拟面试拆解、逐题复盘与 STAR 表达训练', sort_order: 6},
  {slug: 'study-life', name: '学习日常', description: '技术播客、有声朗读与动手实验记录', sort_order: 7},
  {slug: 'science', name: '科学探索', description: '开源影视、机械、影像与自然科学', sort_order: 8},
  {slug: 'life-notes', name: '生活随笔', description: '见闻、环境原声和生活思考', sort_order: 9},
];

export const DEMO_CHANNEL_NAMES = new Map(DEMO_CHANNELS.map(channel => [channel.slug, channel.name]));

export const DEMO_HOT_SEARCHES = [
  {query: 'OpenTelemetry 分布式追踪', score: 99},
  {query: 'F1 高压事故复盘', score: 96},
  {query: 'vLLM 工具调用原理', score: 94},
  {query: 'Java JFR eBPF 剖析', score: 91},
  {query: 'PostgreSQL 性能演进', score: 88},
  {query: 'ZGC 延迟解除映射', score: 84},
];

export const DEMO_MANIFEST_STATS = Object.freeze({
  channelCount: DEMO_CHANNELS.length,
  hotSearchCount: DEMO_HOT_SEARCHES.length,
});

export const DEMO_INTERVIEW_MEDIA_ID = 'demo-session-cache-01';

export const DEMO_ACTIVE_TASKS = {
  active_count: 4,
  recommended_poll_ms: 15000,
  max_concurrent_sse: 3,
  tasks: [
    {task_id: 'task-demo-asr-1', kind: 'JOB', subject_kind: 'MEDIA', target_id: DEMO_INTERVIEW_MEDIA_ID, operation: 'TRANSCRIBE', status: 'RUNNING', title: '高并发分布式缓存二面-转写中', updated_at: '2026-12-28T08:20:00Z'},
    {task_id: 'task-demo-rev-2', kind: 'JOB', subject_kind: 'MEDIA', target_id: DEMO_INTERVIEW_MEDIA_ID, operation: 'REVIEW', status: 'RUNNING', title: '逐题复盘与证据核验', updated_at: '2026-12-28T08:19:40Z'},
    {
      task_id: 'task-demo-vid-3',
      kind: 'JOB',
      subject_kind: 'PUBLIC_VIDEO',
      target_id: 'demo-video-zgc-onramp',
      operation: 'VIDEO_ASR',
      status: 'QUEUED',
      detached: true,
      title: 'ZGC 延迟解除映射与 GC On-Ramp 实践（FOSDEM 25 原声） · 转写索引',
      updated_at: '2026-12-28T08:19:10Z',
      trace_attempt_id: 'demo-trace-longasr-09',
      captions_published: false,
      window_stages: [
        {window_index: 0, start_ms: 0, end_ms: 1_200_000, status: 'COMPLETED', call_id: 'call-longasr-w0', attempt_id: 'demo-trace-longasr-09', ledger_state: 'COMMITTED', reused: true},
        {window_index: 1, start_ms: 1_200_000, end_ms: 2_400_000, status: 'COMPLETED', call_id: 'call-longasr-w1', attempt_id: 'demo-trace-longasr-09', ledger_state: 'COMMITTED', reused: true},
        {window_index: 2, start_ms: 2_400_000, end_ms: 3_600_000, status: 'UNKNOWN', call_id: 'call-longasr-w2', attempt_id: 'demo-trace-longasr-09', ledger_state: 'UNKNOWN', failure_code: 'PROVIDER_OUTCOME_UNKNOWN', retryable: true},
      ],
      call_ledger_summary: {total_calls: 3, committed_calls: 2, unknown_calls: 1, unknown_charged_calls: 0, reused_windows: 2, usage_status: 'UNREPORTED'},
    },
    {task_id: 'task-demo-vid-4', kind: 'JOB', subject_kind: 'PUBLIC_VIDEO', target_id: 'demo-video-mysql84-booking', operation: 'KEYFRAME_INDEX', status: 'QUEUED', detached: false, title: 'Booking.com 升级 MySQL 8.4 LTS 实战复盘（FOSDEM 25 原声） · 关键帧索引', updated_at: '2026-12-28T08:18:50Z'},
  ],
};

function lightMediaUrl(path) {
  if (!path) return '';
  const value = String(path);
  if (/^(?:https?:|data:|blob:)/i.test(value)) return value;
  const relative = value.replace(/^\/+/, '');
  if (relative.startsWith('demo-media/') || relative.startsWith('demo-media-long/')) {
    return DEMO_MEDIA_BASE + relative;
  }
  return value;
}

function lightSrcset(value) {
  return String(value || '').split(',').map(part => {
    const [path, descriptor] = part.trim().split(/\s+/, 2);
    if (!path) return '';
    return descriptor ? `${lightMediaUrl(path)} ${descriptor}` : lightMediaUrl(path);
  }).filter(Boolean).join(', ');
}

function normalizeLightStoryboard(storyboard) {
  if (!storyboard || typeof storyboard !== 'object') return null;
  return {
    interval_s: Number(storyboard.interval_s) || 0,
    columns: Number(storyboard.columns) || 0,
    rows: Number(storyboard.rows) || 0,
    pages: Array.isArray(storyboard.pages) ? storyboard.pages.map(page => ({
      ...page,
      // resolveStoryboardCell() adds the long-media base itself.
      src: String(page.src || '').replace(/^\/+/, '').replace(/^demo-media-long\//, '').replace(/^long\//, ''),
    })) : [],
  };
}

function toLightCard(item) {
  if (!item || typeof item !== 'object') return null;
  const storyboard = normalizeLightStoryboard(item.storyboard);
  return {
    ...item,
    summary: item.description || '',
    cover_url: lightMediaUrl(item.cover_url),
    cover_srcset: lightSrcset(item.cover_srcset),
    poster_path: lightMediaUrl(item.poster_path),
    preview_url: lightMediaUrl(item.preview_url),
    preview_sprite_url: lightMediaUrl(item.preview_sprite_url),
    storyboard,
    storyboard_path: lightMediaUrl(item.storyboard_path),
    preview_frames: Array.isArray(item.preview_frames) ? item.preview_frames.map(frame => Array.isArray(frame) ? [...frame] : frame) : [],
  };
}

export function buildLightDemoFeed() {
  const items = (Array.isArray(demoFeedSummary?.items) ? demoFeedSummary.items : []).map(toLightCard).filter(Boolean);
  const longCount = items.filter(item => item.long_demo).length;
  return {
    items,
    cards: items,
    channels: DEMO_CHANNELS.map(channel => ({...channel})),
    hotSearches: DEMO_HOT_SEARCHES.map(item => ({...item})),
    stats: {total: items.length, longCount, shortCount: items.length - longCount},
  };
}

export function buildLightDemoHistory() {
  const rawItems = Array.isArray(demoFeedSummary?.items) ? demoFeedSummary.items : [];
  const byId = new Map(rawItems.map(item => [item.video_id, item]));
  const byLegacy = new Map(rawItems.filter(item => item?.legacy_demo_id).map(item => [item.legacy_demo_id, item]));
  return (Array.isArray(demoFeedSummary?.history) ? demoFeedSummary.history : []).map(entry => {
    const matched = byId.get(entry.video_id) || byLegacy.get(entry.video_id);
    if (!matched) {
      return {...entry, cover_url: lightMediaUrl(entry.cover_url)};
    }
    return {
      ...entry,
      video_id: matched.video_id,
      source_version: matched.source_version,
      title: matched.title,
      cover_url: lightMediaUrl(matched.cover_url),
      author_name: matched.author_name,
      channel_name: matched.channel_name,
      duration_ms: matched.duration_ms,
      position_ms: Math.min(matched.duration_ms, Math.round(matched.duration_ms * 0.28)),
    };
  });
}

/**
 * 将完整视频对象投影为首页卡片 / 搜索列表所需的轻量元数据，剥离重字幕与全量评论弹幕。
 */
export function toDemoCardSummary(video) {
  if (!video) return null;
  return {
    video_id: video.video_id,
    title: video.title,
    original_title: video.original_title || '',
    channel_slug: video.channel_slug || '',
    channel_name: video.channel_name || DEMO_CHANNEL_NAMES.get(video.channel_slug) || '',
    owner_id: video.owner_id,
    author_name: video.author_name || '',
    media_kind: video.media_kind || 'MP4',
    duration_ms: Number(video.duration_ms) || 0,
    source_version: Number(video.source_version) || 1,
    created_at: video.created_at || video.published_at || '',
    published_at: video.published_at || video.created_at || '',
    cover_url: video.cover_url || '',
    cover_srcset: video.cover_srcset || '',
    preview_url: video.preview_url || null,
    play_count: Number(video.play_count) || 0,
    danmu_count: Number(video.danmu_count) || 0,
    like_count: Number(video.like_count) || 0,
    favorite_count: Number(video.favorite_count) || 0,
    comment_count: Number(video.comment_count) || 0,
    long_demo: Boolean(video.long_demo),
    legacy_demo_id: video.legacy_demo_id || null,
  };
}

export function buildDemoManifest({videos = [], longVideos = []} = {}) {
  const longList = Array.isArray(longVideos) ? longVideos : [];
  const shortList = Array.isArray(videos) ? videos : [];
  const replacedLegacy = new Set(longList.map(v => v.legacy_demo_id).filter(Boolean));
  const combined = [
    ...longList,
    ...shortList.filter(v => !replacedLegacy.has(v.video_id) && v.video_id !== 'demo-video-blender-sintel'),
  ];
  const cards = combined.map(toDemoCardSummary).filter(Boolean);
  const longCount = cards.filter(c => c.long_demo).length;
  return {
    channels: DEMO_CHANNELS,
    hotSearches: DEMO_HOT_SEARCHES,
    cards,
    stats: {
      total: cards.length,
      longCount,
      shortCount: cards.length - longCount,
    },
  };
}
