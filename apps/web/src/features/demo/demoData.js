/* Demo data is intentionally derived from the checked-in media catalog. */
import {restoreDemoPosts} from './demoInteractions.js';
import catalog from '../../../public/demo-media/catalog.json';
import longIndex from '../../../public/demo-media-long/index.json';
import longExtraCatalog from './longExtraCatalog.json';
import {mapLongVideo} from './longDemo.js';
import {registerDemoModule} from './demoLoader.js';
import {
  AUDIENCE_OPINION_DISCLAIMER,
  DEMO_CHANNELS,
  DEMO_CHANNEL_NAMES,
  DEMO_HOT_SEARCHES,
  buildDemoManifest,
  demoMediaUrl,
} from './demoManifest.js';
import {DEMO_ASSISTANT_THREADS as AUTHENTIC_ASSISTANT_THREADS} from './demoAssistantThreads.js';
import {DEMO_BASELINE_TRACES} from '../trace/liveDemoTraces.js';

export {
  AUDIENCE_OPINION_DISCLAIMER,
  DEMO_CHANNELS,
  DEMO_HOT_SEARCHES,
  buildDemoManifest,
  demoMediaUrl,
};

const CHANNEL_NAMES = DEMO_CHANNEL_NAMES;
const treeCount = comments => (Array.isArray(comments) ? comments : []).reduce((total, comment) => total + 1 + treeCount(comment.replies), 0);

function mapCatalogCaption(caption) {
  return {...caption, segment_id: String(caption.segment_id), start_ms: Number(caption.start_ms), end_ms: Number(caption.end_ms), text: String(caption.text || ''), original_text: String(caption.original_text || ''), source_type: String(caption.source_type || 'ASR'), origin: String(caption.origin || 'CATALOG'), time_precision: String(caption.time_precision || 'EXACT_MS')};
}

function fallbackShortStats(item) {
  let h = 2166136261;
  const key = String(item.video_id || '');
  for (let i = 0; i < key.length; i += 1) {
    h ^= key.charCodeAt(i);
    h = Math.imul(h, 16777619);
  }
  h = h >>> 0;
  const play = Number(item.play_count) > 0 ? Number(item.play_count) : 640 + (h % 3520);
  const like = Number(item.like_count) > 0 ? Number(item.like_count) : Math.max(36, Math.round(play * (0.048 + ((h % 34) / 1000))));
  const fav = Number(item.favorite_count) > 0 ? Number(item.favorite_count) : Math.max(18, Math.round(like * (0.38 + (((h >>> 4) % 30) / 100))));
  return { play_count: play, like_count: like, favorite_count: fav };
}

function mapCatalogVideo(item) {
  const coverUrl = demoMediaUrl(item.cover);
  const playbackUrl = demoMediaUrl(item.file);
  const stats = fallbackShortStats(item);
  const captions = (item.captions || []).map(mapCatalogCaption);
  const keyframes = (item.keyframes || []).map(frame => ({...frame, start_ms: Number(frame.start_ms), sprite_url: demoMediaUrl(frame.sprite_file || item.keyframe_sprite), sprite_index: Number(frame.sprite_index), sprite_count: Number(frame.sprite_count || 3), source_version: Number(frame.source_version || item.source_version || 1)}));
  const danmaku = (item.danmaku || []).map(entry => ({...entry, origin: 'PRE_AUTHORED_DEMO', video_id: item.video_id, source_version: Number(item.source_version || 1), playback_ms: Math.max(0, Math.min(Number(item.duration_ms), Number(entry.playback_ms) || 0))}));
  const authoredComment = comment => ({...comment, video_id: item.video_id, origin: 'PRE_AUTHORED_DEMO', replies: (comment.replies || []).map(authoredComment)});
  const comments = (item.comments || []).map(authoredComment);
  return {
    ...item,
    ...stats,
    channel_name: CHANNEL_NAMES.get(item.channel_slug) || item.channel_slug,
    created_at: item.published_at,
    cover_url: coverUrl,
    playback_url: playbackUrl,
    preview_url: item.media_kind === 'MP3' ? null : playbackUrl,
    media_kind: item.media_kind || 'MP4',
    has_audio: item.media_streams?.has_audio === true,
    // Keep a small, deterministic interaction state for the offline demo.
    following: Number(item.owner_id) === 201 || Number(item.owner_id) === 202,
    favorited: Number(item.owner_id) === 201,
    liked: Number(item.owner_id) === 202,
    danmaku,
    danmu_count: danmaku.length,
    comments,
    comment_count: treeCount(comments),
    captions,
    segments: captions.map(caption => ({segment_id: caption.segment_id, start_ms: caption.start_ms, end_ms: caption.end_ms, text: caption.text, original_text: caption.original_text, source_type: caption.source_type, origin: caption.origin, time_precision: caption.time_precision})),
    keyframes,
    author_bio: String(item.author_name || '技术创作者') + ' · 公开演示作品作者',
    evidence_report: captions.length ? {citation_match_rate: 1, claim_binding_rate: 1, claim_evidence_support_rate: 1, supported_count: 1, contradicted_count: 0, insufficient_count: 0, verdicts: [{claim_id: item.video_id + '-claim-1', segment_id: captions[0].segment_id, status: 'SUPPORTED', reason_code: 'VERIFIED', boundary: 'COMPLETE_SENTENCE', timestamp_ms: captions[0].start_ms, source_type: captions[0].source_type, origin: captions[0].origin, time_precision: captions[0].time_precision, quote: captions[0].text, assertion: captions[0].text}]} : null,
  };
}

export const DEMO_VIDEOS = (catalog.videos || []).map(mapCatalogVideo);
const legacyById = new Map(DEMO_VIDEOS.map(v => [v.video_id, v]));
const allLongRawItems = [...(longExtraCatalog?.items || []), ...(longIndex?.items || [])];
export const DEMO_LONG_VIDEOS = allLongRawItems.map(item =>
  mapLongVideo(item, item.legacy_demo_id ? legacyById.get(item.legacy_demo_id) : null),
);

const interviewSegments = [
  {segment_id: 'seg-01', source_type: 'ASR', speakerId: 'speaker-0', role: 'INTERVIEWER', start_ms: 600, end_ms: 8022, text: '先聊聊你在高并发场景下怎么处理缓存雪崩，大促流量进来时如果缓存层瞬间失效怎么兜底？'},
  {segment_id: 'seg-02', source_type: 'ASR', speakerId: 'speaker-1', role: 'ME', start_ms: 8622, end_ms: 28366, text: '我们在网关后做了两级缓存，L1 本地缓存 30 秒，Redis 集群对热点 Key 加 15% 随机过期抖动。重建时采用分布式互斥锁，峰值 12000 QPS 下 P99 延迟稳定在 18 ms 以内，并配合只读快照降级。'},
  {segment_id: 'seg-03', source_type: 'ASR', speakerId: 'speaker-0', role: 'INTERVIEWER', start_ms: 28966, end_ms: 32012, text: '单个热 Key 把单分片网卡打满怎么办？'},
  {segment_id: 'seg-04', source_type: 'ASR', speakerId: 'speaker-1', role: 'ME', start_ms: 32612, end_ms: 40467, text: '我们当时没有上线自动分片，只是计划以后结合流式 Top-K 探测把热 Key 推送到本地内存。'},
  {segment_id: 'seg-05', source_type: 'ASR', speakerId: 'speaker-0', role: 'INTERVIEWER', start_ms: 41067, end_ms: 46812, text: 'Redis 异步复制在主节点发生网络分区产生脑裂时，已写入的数据为什么会丢失？'},
  {segment_id: 'seg-06', source_type: 'ASR', speakerId: 'speaker-1', role: 'ME', start_ms: 47412, end_ms: 52784, text: '嗯……这块具体参数我记不太清了，平时主要靠云厂商托管。'},
  {segment_id: 'seg-07', source_type: 'ASR', speakerId: 'speaker-0', role: 'INTERVIEWER', start_ms: 53384, end_ms: 57788, text: '能讲讲去年你们风控链路具体的阈值配置与线上事故金额吗？'},
  {segment_id: 'seg-08', source_type: 'ASR', speakerId: 'speaker-1', role: 'ME', start_ms: 58388, end_ms: 63638, text: '这块我没有接触过，阈值配置和事故核算都由风控团队负责。'},
  {segment_id: 'seg-09', source_type: 'ASR', speakerId: 'speaker-2', role: 'UNKNOWN', start_ms: 64238, end_ms: 72469, text: '任务失败退还额度时我们通过事务 Outbox 保证最终一致性，并按唯一任务票据防重入，不依赖强一致分布式事务。'},
];
const diagnosis = (relevance, tier, risks = [], gaps = []) => ({ai_label: 'AI_SUGGESTION', relevance_flag: relevance, diagnostic_tier: tier, technical_risks: risks, star_gaps: gaps, disclaimer: 'AI 诊断建议仅供参考，不代表录音事实'});
const interviewQuestions = [
  {id: 'q-1', title: '缓存雪崩与多级熔断兜底', status: 'answered', start_ms: 600, end_ms: 28366, quote_text: interviewSegments[1].text, covered_points: [{summary: 'L1 本地缓存 30s + Redis 随机 15% 过期抖动错峰防雪崩', segment_id: 'seg-02', start_ms: 8622}, {summary: '分布式互斥锁和只读快照降级，给出 12000 QPS / P99 18ms 指标', segment_id: 'seg-02', start_ms: 8622}], gaps: ['可补充锁超时与后台续期边界'], advice: '复盘时把逻辑过期、异步刷新和快速失败的取舍补充完整。', quality_diagnosis: diagnosis('ON_TOPIC', 'SOLID')},
  {id: 'q-2', title: '单热 Key 打满网卡的治理方案', status: 'too_brief', start_ms: 28966, end_ms: 40467, quote_text: interviewSegments[3].text, covered_points: [{summary: '明确区分为未来规划，没有编造未落地经历', segment_id: 'seg-04', start_ms: 32612}], gaps: ['缺少本地副本一致性失效策略', '未说明 Key 加盐拆分后的写放大权衡'], advice: '按探测、分流、失效收敛三段式补全。', practice_prompt: '请用 60 秒说明热 Key 推送到本地内存后，如何把数据陈旧窗口控制在 2 秒内？', practice_outline: '从本地硬 TTL、写后异步失效通知和强一致场景回源三点作答。', quality_diagnosis: diagnosis('PARTIALLY_OFF_TOPIC', 'NEEDS_DEPTH', ['仅停留在规划阶段'], ['缺少 Action 细节'])},
  {id: 'q-3', title: '主从异步复制脑裂与丢数据机制', status: 'no_answer', start_ms: 41067, end_ms: 52784, quote_text: interviewSegments[5].text, covered_points: [], gaps: ['未说明旧主分区写入在全量同步后被覆盖的过程', '缺少 min-replicas-to-write 与 max-lag 止损参数说明'], advice: '重点复习异步复制的写入窗口、复制确认和 fencing token。', quality_diagnosis: diagnosis('OFF_TOPIC', 'HIGH_RISK', ['未解释脑裂下的写入覆盖机制'], ['缺少核心机制原理'])},
  {id: 'q-4', title: '风控阈值与线上事故金额追问', status: 'declined', start_ms: 53384, end_ms: 63638, quote_text: interviewSegments[7].text, covered_points: [{summary: '明确说明未接触风控阈值与事故核算', segment_id: 'seg-08', start_ms: 58388}], gaps: [], advice: '只记录未接触的事实，不推断经历或能力。'},
  {id: 'q-5', title: '事务 Outbox 与唯一票据退票', status: 'await_confirmation', start_ms: 64238, end_ms: 72469, quote_text: interviewSegments[8].text, covered_points: [{summary: '原声提到事务 Outbox 与唯一任务票据防重入', segment_id: 'seg-09', start_ms: 64238}], gaps: ['原声片段 seg-09 的说话人角色为 UNKNOWN，需先确认角色'], advice: '确认 speaker-2 身份后再重算复盘结论。'},
];
const interviewVerdicts = [
  {claim_id: 'claim-1', segment_id: 'seg-02', status: 'SUPPORTED', reason_code: 'VERIFIED', timestamp_ms: 8622, quote: interviewSegments[1].text},
  {claim_id: 'claim-2', segment_id: 'seg-04', status: 'INSUFFICIENT', reason_code: 'PLANNING_ONLY', timestamp_ms: 32612, quote: interviewSegments[3].text},
  {claim_id: 'claim-3', segment_id: 'seg-06', status: 'INSUFFICIENT', reason_code: 'NO_EXPLANATION', timestamp_ms: 47412, quote: interviewSegments[5].text},
  {claim_id: 'claim-4', segment_id: 'seg-08', status: 'INSUFFICIENT', reason_code: 'NOT_EXPOSED', timestamp_ms: 58388, quote: interviewSegments[7].text},
  {claim_id: 'claim-5', segment_id: 'seg-09', status: 'INSUFFICIENT', reason_code: 'ROLE_PENDING', timestamp_ms: 64238, quote: interviewSegments[8].text},
];
export const DEMO_INTERVIEW_SESSION = {
  media_id: 'demo-session-cache-01', filename: '高并发分布式缓存与存储二面-有声演示.mp3', kind: 'MP3', media_kind: 'MP3',
  size_bytes: Number(catalog.interview_audio?.size_bytes || 439005), duration_ms: Number(catalog.interview_audio?.duration_ms || 73091),
  playback_url: demoMediaUrl(catalog.interview_audio?.file || 'interview-cache-demo.mp3'), preview_url: demoMediaUrl(catalog.interview_audio?.file || 'interview-cache-demo.mp3'),
  has_audio: true, license_attribution: 'CC0 1.0 · 合成三人角色技术面试对话演示音频', audio_source: 'SYNTHETIC_DEMO_DIALOGUE', source_version: 1,
  chapters: interviewQuestions.map(question => ({id: question.id, title: question.id.toUpperCase() + ' · ' + question.title, start_ms: question.start_ms, end_ms: question.end_ms, role: 'INTERVIEWER', status: question.status, summary: question.quote_text})),
  segments: interviewSegments,
  captions: interviewSegments.map(segment => ({...segment, original_text: segment.text, origin: 'SYNTHETIC_DEMO_DIALOGUE', time_precision: 'SEGMENT_MS'})),
  questions: interviewQuestions,
  evidence_report: {citation_match_rate: 1, claim_binding_rate: 1, claim_evidence_support_rate: 0.2, supported_count: 1, contradicted_count: 0, insufficient_count: 4, verdicts: interviewVerdicts},
};
const ids = DEMO_VIDEOS.map(video => video.video_id);
export const DEMO_SERIES = [
  {series_id: 'demo-series-backend', owner_id: DEMO_VIDEOS[0]?.owner_id || 201, author_name: DEMO_VIDEOS[0]?.author_name || '技术演讲作者', title: '后端系统与数据库工程精选', description: '从运行时、数据库到分布式存储的真实原声作品。', video_ids: ids.slice(0, 7)},
  {series_id: 'demo-series-platform', owner_id: DEMO_VIDEOS[7]?.owner_id || 202, author_name: DEMO_VIDEOS[7]?.author_name || '平台工程作者', title: '平台工程与开发者工具', description: '浏览器、平台、工具链与本地 AI 工程实践。', video_ids: ids.slice(7, 14)},
  {series_id: 'demo-series-science', owner_id: DEMO_VIDEOS[14]?.owner_id || 203, author_name: DEMO_VIDEOS[14]?.author_name || '科学影像作者', title: '科学影像与视听叙事', description: '科学家原声与开源 CG 原片组成的视听合集。', video_ids: ids.slice(14, 20)},
  {series_id: 'demo-series-field-notes', owner_id: DEMO_VIDEOS[20].owner_id, author_name: DEMO_VIDEOS[20].author_name, title: '身边的声音', description: '从机械键盘、蒸汽机到草地上的风，听一段真实的现场声。', video_ids: ids.slice(20)},
];
function historyEntry(video, ratio, completed = false) { if (!video) return null; return {video_id: video.video_id, source_version: video.source_version, title: video.title, cover_url: video.cover_url, author_name: video.author_name, channel_name: video.channel_name, position_ms: completed ? video.duration_ms : Math.round(video.duration_ms * ratio), duration_ms: video.duration_ms, completed, available: true, updated_at: video.published_at}; }
export const DEMO_WATCH_HISTORY = [historyEntry(DEMO_VIDEOS[0], 0.45), historyEntry(DEMO_VIDEOS[2], 0.55), historyEntry(DEMO_VIDEOS[1], 1, true)].filter(Boolean);
function mapWatchItem(video, comment, index) {
  const lanes = ['NEEDS_REPLY', 'PRAISE_FAST', 'CHATTER'];
  const lane = lanes[index % lanes.length];
  return {
    item_id: `${video.video_id}-watch-${index + 1}`,
    video_id: video.video_id,
    comment_id: comment.comment_id,
    comment_author_name: comment.author_name || '观众',
    comment_body: comment.body || '',
    lane,
    primary_reason: lane === 'NEEDS_REPLY' ? 'AUDIENCE_QUESTION' : lane === 'PRAISE_FAST' ? 'PURE_PRAISE_OR_BOOKMARK' : 'LOW_SIGNAL_CHATTER',
    secondary_reason: lane === 'NEEDS_REPLY' ? 'TECHNICAL_OR_LEARNING_INQUIRY' : lane === 'PRAISE_FAST' ? 'TEMPLATE_REPLY_READY' : 'CANDIDATE_FOR_BATCH_IGNORE',
    guard_flags: [],
    draft_reply: lane === 'NEEDS_REPLY' ? '可以回到对应时间码核对原声，并补充适用边界。' : lane === 'PRAISE_FAST' ? '感谢支持！' : '',
    status: 'PENDING',
    source_version: video.source_version,
  };
}
export const DEMO_WATCH_ITEMS = Object.fromEntries(DEMO_VIDEOS.slice(0, 3).map(video => [
  video.video_id,
  (video.comments || []).flatMap((comment, index) => [mapWatchItem(video, comment, index)]),
]));
const demoWatchVideos = DEMO_VIDEOS.slice(0, 3).map(video => {
  const items = DEMO_WATCH_ITEMS[video.video_id] || [];
  return {
    video_id: video.video_id,
    title: video.title,
    status: 'PUBLISHED',
    source_version: video.source_version,
    enabled: true,
    auto_clear_chatter: false,
    pending_count: items.filter(item => item.status === 'PENDING').length,
    needs_reply_count: items.filter(item => item.lane === 'NEEDS_REPLY').length,
    praise_fast_count: items.filter(item => item.lane === 'PRAISE_FAST').length,
    chatter_count: items.filter(item => item.lane === 'CHATTER').length,
    blocked_count: 0,
    auto_ignored_count: 0,
  };
});
export const DEMO_WATCH_PORTAL = {
  total_videos: demoWatchVideos.length,
  total_pending: demoWatchVideos.reduce((sum, video) => sum + video.pending_count, 0),
  total_praise_fast: demoWatchVideos.reduce((sum, video) => sum + video.praise_fast_count, 0),
  total_blocked: 0,
  videos: demoWatchVideos,
  items: DEMO_WATCH_HISTORY,
  disclaimer: AUDIENCE_OPINION_DISCLAIMER,
};
const reportVideo = DEMO_VIDEOS[0];
const reportDanmu = reportVideo?.danmaku || [];
export const DEMO_FEEDBACK_REPORTS = reportVideo ? {[reportVideo.video_id]: {report_id: 'fr-demo-authentic-01', video_id: reportVideo.video_id, source_version: reportVideo.source_version, total_danmu: reportDanmu.length, total_comments: reportVideo.comment_count, disclaimer: AUDIENCE_OPINION_DISCLAIMER, created_at: reportVideo.published_at, question_clusters: reportDanmu.slice(0, 2).map((entry, index) => ({source: 'DANMU', start_ms: entry.playback_ms, end_ms: Math.min(reportVideo.duration_ms, entry.playback_ms + 2500), timestamp_label: String(Math.floor(entry.playback_ms / 60000)).padStart(2, '0') + ':' + String(Math.floor(entry.playback_ms / 1000 % 60)).padStart(2, '0'), question_count: index + 1, participant_count: index + 1, quotes: [{playback_ms: entry.playback_ms, text: entry.text}]}))}} : {};
export const DEMO_TRACES = DEMO_BASELINE_TRACES;
export const DEMO_ACTIVE_TASKS = {active_count: 4, recommended_poll_ms: 15000, max_concurrent_sse: 3, tasks: [
  {task_id: 'task-demo-asr-1', kind: 'JOB', subject_kind: 'MEDIA', target_id: DEMO_INTERVIEW_SESSION.media_id, operation: 'TRANSCRIBE', status: 'RUNNING', title: '高并发分布式缓存二面-转写中', updated_at: '2026-12-28T08:20:00Z'},
  {task_id: 'task-demo-rev-2', kind: 'JOB', subject_kind: 'MEDIA', target_id: DEMO_INTERVIEW_SESSION.media_id, operation: 'REVIEW', status: 'RUNNING', title: '逐题复盘与证据核验', updated_at: '2026-12-28T08:19:40Z'},
  {task_id: 'task-demo-vid-3', kind: 'JOB', subject_kind: 'PUBLIC_VIDEO', target_id: DEMO_VIDEOS[0]?.video_id, operation: 'VIDEO_ASR', status: 'QUEUED', detached: true, title: String(DEMO_VIDEOS[0]?.title || '公开作品') + ' · 转写索引', updated_at: '2026-12-28T08:19:10Z',
    trace_attempt_id: 'demo-trace-longasr-09', captions_published: false,
    window_stages: [
      {window_index: 0, start_ms: 0, end_ms: 1_200_000, status: 'COMPLETED', call_id: 'call-longasr-w0', attempt_id: 'demo-trace-longasr-09', ledger_state: 'COMMITTED', reused: true},
      {window_index: 1, start_ms: 1_200_000, end_ms: 2_400_000, status: 'COMPLETED', call_id: 'call-longasr-w1', attempt_id: 'demo-trace-longasr-09', ledger_state: 'COMMITTED', reused: true},
      {window_index: 2, start_ms: 2_400_000, end_ms: 3_600_000, status: 'UNKNOWN', call_id: 'call-longasr-w2', attempt_id: 'demo-trace-longasr-09', ledger_state: 'UNKNOWN', failure_code: 'PROVIDER_OUTCOME_UNKNOWN', retryable: true},
    ],
    call_ledger_summary: {total_calls: 3, committed_calls: 2, unknown_calls: 1, unknown_charged_calls: 0, reused_windows: 2, usage_status: 'UNREPORTED'},
  },
  {task_id: 'task-demo-vid-4', kind: 'JOB', subject_kind: 'PUBLIC_VIDEO', target_id: DEMO_VIDEOS[1]?.video_id, operation: 'KEYFRAME_INDEX', status: 'QUEUED', detached: false, title: String(DEMO_VIDEOS[1]?.title || '公开作品') + ' · 关键帧索引', updated_at: '2026-12-28T08:18:50Z'},
]};
export const DEMO_MEMORIES = [
  {id: 'mem-demo-1', category: 'GOAL', fact_key: 'target_role_2026', content: '目标岗位：后端基础架构与分布式存储研发工程师。', source_kind: 'USER_MANUAL', version: 2, status: 'ACTIVE', updated_at: '2026-12-22T09:00:00Z'},
  {id: 'mem-demo-2', category: 'WEAKNESS', fact_key: 'redis_split_brain', content: '薄弱项：Redis 异步复制脑裂参数与 ReadIndex 边界。', source_kind: 'REVIEW_OBSERVATION', version: 1, status: 'ACTIVE', updated_at: '2026-12-23T10:15:00Z'},
  {id: 'mem-demo-3', category: 'PREFERENCE', fact_key: 'feedback_style', content: '复盘输出先列证据不足与数字冲突，再给口播改进框架。', source_kind: 'USER_MANUAL', version: 3, status: 'ACTIVE', updated_at: '2026-12-21T18:30:00Z'},
];
export const DEMO_ASSISTANT_THREADS = AUTHENTIC_ASSISTANT_THREADS;
function cloneCommentTree(list) {
  if (!Array.isArray(list) || !list.length) return [];
  return list.map(comment => ({
    ...comment,
    replies: Array.isArray(comment.replies) && comment.replies.length ? cloneCommentTree(comment.replies) : [],
  }));
}

function cloneDanmakuList(list) {
  if (!Array.isArray(list) || !list.length) return [];
  return list.map(entry => ({...entry}));
}

/**
 * Copy-on-Write 视频状态拷贝：
 * - 只读静态字段（captions / segments / chapters / keyframes / evidence_report 等）直接共享不可变引用；
 * - 顶层互动状态（liked / favorited / following / 计数）轻量浅拷贝；
 * - 可变集合（comments / danmaku）按视频惰性按需克隆，消除初始化整包 structuredClone 开销。
 */
function createCowVideo(template) {
  const copy = {...template};
  let clonedComments = null;
  let clonedDanmaku = null;
  Object.defineProperties(copy, {
    comments: {
      enumerable: true,
      configurable: true,
      get() {
        if (clonedComments === null) clonedComments = cloneCommentTree(template.comments);
        return clonedComments;
      },
      set(next) {
        clonedComments = Array.isArray(next) ? next : [];
      },
    },
    danmaku: {
      enumerable: true,
      configurable: true,
      get() {
        if (clonedDanmaku === null) clonedDanmaku = cloneDanmakuList(template.danmaku);
        return clonedDanmaku;
      },
      set(next) {
        clonedDanmaku = Array.isArray(next) ? next : [];
      },
    },
  });
  return copy;
}

function cloneWatchItems(sourceMap) {
  const result = {};
  for (const [videoId, rows] of Object.entries(sourceMap || {})) {
    result[videoId] = Array.isArray(rows)
      ? rows.map(row => ({...row, guard_flags: Array.isArray(row.guard_flags) ? [...row.guard_flags] : []}))
      : [];
  }
  return result;
}

function cloneAssistantThreads(threads) {
  return (Array.isArray(threads) ? threads : []).map(thread => ({
    ...thread,
    messages: Array.isArray(thread.messages) ? [...thread.messages] : [],
  }));
}

export function createDemoState() {
  const history = DEMO_WATCH_HISTORY.map(entry => ({...entry}));
  return {
    channels: DEMO_CHANNELS.map(ch => ({...ch})),
    interview: {...DEMO_INTERVIEW_SESSION},
    videos: DEMO_VIDEOS.map(createCowVideo),
    longVideos: DEMO_LONG_VIDEOS.map(createCowVideo),
    series: DEMO_SERIES.map(s => ({...s, video_ids: [...s.video_ids]})),
    hotSearches: DEMO_HOT_SEARCHES.map(h => ({...h})),
    history,
    watchPortal: {
      ...DEMO_WATCH_PORTAL,
      videos: DEMO_WATCH_PORTAL.videos.map(v => ({...v})),
      items: history.map(entry => ({...entry})),
    },
    watchItems: cloneWatchItems(DEMO_WATCH_ITEMS),
    feedbackReports: {...DEMO_FEEDBACK_REPORTS},
    traces: [...DEMO_TRACES],
    assistantThreads: cloneAssistantThreads(DEMO_ASSISTANT_THREADS),
    activeTasks: {
      ...DEMO_ACTIVE_TASKS,
      tasks: DEMO_ACTIVE_TASKS.tasks.map(t => ({...t})),
    },
    memories: DEMO_MEMORIES.map(m => ({...m})),
  };
}
let sharedDemoInstance = null;
export function getSharedDemoState() {
  if (!sharedDemoInstance) {
    sharedDemoInstance = createDemoState();
    sharedDemoInstance.videos.forEach(restoreDemoPosts);
    sharedDemoInstance.longVideos.forEach(restoreDemoPosts);
  }
  return sharedDemoInstance;
}
export function resetSharedDemoState() { sharedDemoInstance = null; }
registerDemoModule({
  DEMO_CHANNELS,
  DEMO_VIDEOS,
  DEMO_LONG_VIDEOS,
  DEMO_INTERVIEW_SESSION,
  DEMO_SERIES,
  DEMO_HOT_SEARCHES,
  DEMO_WATCH_HISTORY,
  DEMO_WATCH_PORTAL,
  DEMO_WATCH_ITEMS,
  DEMO_FEEDBACK_REPORTS,
  DEMO_TRACES,
  DEMO_ACTIVE_TASKS,
  DEMO_MEMORIES,
  DEMO_ASSISTANT_THREADS,
  buildDemoManifest,
  getSharedDemoState,
  createDemoState,
  resetSharedDemoState,
});
export default DEMO_VIDEOS;

export async function findDemoVideo(id) {
  const shared = getSharedDemoState();
  const existing = (shared.longVideos || []).find(v => v.video_id === id)
    || shared.videos.find(v => v.video_id === id);
  if (existing || !id.startsWith('lc-')) return existing;
  const {findLongVideo} = await import('./longDemo.js');
  const found = await findLongVideo(id, DEMO_VIDEOS);
  if (found && !shared.longVideos.some(v => v.video_id === found.video_id)) {
    const copy = createCowVideo(found);
    shared.longVideos.push(copy);
    return copy;
  }
  return found;
}
