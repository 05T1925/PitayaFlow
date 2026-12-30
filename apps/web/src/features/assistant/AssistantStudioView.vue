<script setup>
import {computed, nextTick, onBeforeUnmount, onMounted, ref, watch} from 'vue';
import Icon from '../../Icon.vue';
import {citationTarget, sessionPath, verifiedTarget} from './citationTarget.js';
import MemoryManagerPanel from './MemoryManagerPanel.vue';
import {formatDateTime, formatStamp} from '../../lib/format.js';
import {originLabel} from '../../lib/narration.js';
import {apiJson, apiRequest} from '../shared/apiClient.js';
import {parseSseChunk} from '../community/useDanmuStream.js';
import {loadDemoModule} from '../demo/demoLoader.js';

const props = defineProps({
  token: { type: String, default: '' },
  demoMode: { type: Boolean, default: false },
  initialVideoId: { type: String, default: '' },
  initialVideoTitle: { type: String, default: '' },
  initialSourceVersion: { type: Number, default: null },
  initialPlaybackMs: { type: Number, default: 0 },
  initialMediaId: { type: String, default: '' },
});

const emit = defineEmits(['open-trace', 'open-video', 'open-workbench', 'back-home']);

const sessions = ref([]);
const sessionSearch = ref('');
const showAllDemoSessions = ref(false);
const activeSessionId = ref('');
const renamingSessionId = ref('');
const renameDraft = ref('');
const confirmDeleteId = ref('');
const messages = ref([]);
const promptText = ref('');
const sending = ref(false);
const streamingStage = ref('');
const loadingSessions = ref(false);
const errorText = ref('');
const showMemoryPanel = ref(false);
const boundVideoId = ref(props.initialVideoId || '');
const sessionSourceVersion = ref(props.initialSourceVersion);
const playbackMs = ref(props.initialPlaybackMs);
const boundMediaId = ref(props.initialVideoId ? '' : props.initialMediaId);
const boundMediaTitle = ref(props.initialVideoId ? '' : (props.initialMediaId ? props.initialVideoTitle || '' : ''));
const availableVideos = ref([]);
const threadElRef = ref(null);
const expandedTools = ref(new Set());
const savedSuggestionKeys = ref(new Set());
const mobileRailOpen = ref(false);
const copiedMsgId = ref('');
const slashActiveIndex = ref(0);
const renameInputRef = ref(null);
const composerInputRef = ref(null);
let activeStreamController = null;
let sessionRequestSeq = 0;
const loadingThread = ref(false);
let assistantThreadsPromise = null;
let liveTracesMod = null;
let liveTracesPromise = null;

function preloadLiveDemoTraces() {
  if (liveTracesMod) return Promise.resolve(liveTracesMod);
  liveTracesPromise ||= import('../trace/liveDemoTraces.js').then(mod => {
    liveTracesMod = mod;
    return mod;
  });
  return liveTracesPromise;
}

function toDemoSessionRows(threads) {
  return (Array.isArray(threads) ? threads : []).map(t => ({
    session_id: t.session_id,
    title: t.title,
    video_id: t.video_id || null,
    media_id: t.media_id || null,
    message_count: (t.messages || []).length,
    last_attempt_id: t.last_attempt_id || null,
    updated_at: t.updated_at || new Date().toISOString(),
    _messages: t.messages || [],
  }));
}

async function loadDemoPack(onBase, {waitForAssistant = true} = {}) {
  void preloadLiveDemoTraces();
  const mod = await loadDemoModule();
  const base = mod.getSharedDemoState();
  onBase?.(base);
  assistantThreadsPromise ||= import('../demo/demoAssistantThreads.js');
  if (!waitForAssistant) {
    return {...base, assistantThreads: base.assistantThreads || []};
  }
  const [assistantMod] = await Promise.all([assistantThreadsPromise, preloadLiveDemoTraces()]);
  return {
    ...base,
    assistantThreads: assistantMod.DEMO_ASSISTANT_THREADS,
  };
}

function abortActiveStream() {
  if (activeStreamController) {
    activeStreamController.abort();
    activeStreamController = null;
  }
}

const SLASH_COMMANDS = [
  { cmd: '/danmu', label: '查弹幕高能区', prompt: '这个视频弹幕有多少条，哪一段讨论最多？' },
  { cmd: '/compare', label: '对比热门课程热度', prompt: '帮我对比热门公开课程的播放和弹幕热度' },
  { cmd: '/cards', label: '查今日到期学习卡', prompt: '查看我今天到期的学习卡复习计划' },
  { cmd: '/weakness', label: '按面试薄弱点推荐补课', prompt: '针对我的面试薄弱点推荐补强课程片段' },
  { cmd: '/creator', label: '查我的创作者课程数据', prompt: '查看我的课程数据和待审评论情况' },
  { cmd: '/memory', label: '查我的生效个人记忆', prompt: '你记得我的哪些学习目标和个人偏好？' },
];

const visibleSlashCommands = computed(() => {
  const raw = String(promptText.value || '');
  if (!raw.startsWith('/')) return [];
  const q = raw.trim().toLowerCase();
  return SLASH_COMMANDS.filter(item => item.cmd.startsWith(q) || item.label.toLowerCase().includes(q.slice(1)));
});

function applySlashCommand(item) {
  promptText.value = item.prompt;
  slashActiveIndex.value = 0;
  void nextTick(() => composerInputRef.value?.focus?.());
}

function slashCommandFor(raw) {
  const clean = String(raw || '').trim().toLowerCase();
  return SLASH_COMMANDS.find(item => item.cmd === clean) || null;
}

function handleComposerKeydown(event) {
  const commands = visibleSlashCommands.value;
  if (!commands.length) {
    if (event.key === 'Enter' && !event.shiftKey) {
      event.preventDefault();
      void sendPrompt();
    }
    return;
  }
  if (event.key === 'ArrowDown') {
    event.preventDefault();
    slashActiveIndex.value = (slashActiveIndex.value + 1) % commands.length;
    return;
  }
  if (event.key === 'ArrowUp') {
    event.preventDefault();
    slashActiveIndex.value = (slashActiveIndex.value - 1 + commands.length) % commands.length;
    return;
  }
  if (event.key === 'Tab') {
    event.preventDefault();
    applySlashCommand(commands[slashActiveIndex.value] || commands[0]);
    return;
  }
  if (event.key === 'Escape') {
    event.preventDefault();
    promptText.value = '';
    slashActiveIndex.value = 0;
    return;
  }
  if (event.key === 'Enter' && !event.shiftKey) {
    event.preventDefault();
    const selected = commands[slashActiveIndex.value] || commands[0];
    void sendPrompt(selected.prompt);
  }
}

async function copyMessageText(msg) {
  try {
    await navigator.clipboard?.writeText?.(String(msg?.content || ''));
    copiedMsgId.value = msg.id;
    setTimeout(() => { if (copiedMsgId.value === msg.id) copiedMsgId.value = ''; }, 1500);
  } catch {
    copiedMsgId.value = '';
  }
}

function applyClarificationOption(opt) {
  if (opt?.video_id) switchCourse(opt.video_id);
  void sendPrompt(opt?.prompt || opt?.label || '继续回答刚才的问题');
}

const INTENT_LABELS = {
  DANMU_METRICS: '弹幕统计',
  MEMORY_RECALL: '记忆召回',
  FOLLOWUP_REUSE: '复用上轮结论',
  COURSE_QA: '公开课问答',
  INTERVIEW_COACH: '面试复盘教练',
  SECURITY_BLOCKED: '安全拦截',
  FAQ_FAST_PATH: '秒回 FAQ',
  FAQ_FAST: '秒回 FAQ',
  COMPARE_VIDEOS: '视频横向对比',
  LEARNING_CARDS: '学习卡计划',
  CREATOR_INSIGHTS: '创作者数据',
  WEAKNESS_TO_COURSE: '薄弱点补课',
  CLARIFICATION_REQUIRED: '待补充上下文',
  GENERAL: '综合问答',
};

const STAGE_LABELS = {
  security_guard: '安全护栏校验中…',
  faq_fast_match: '检索高频秒回知识…',
  reference_resolve: '解析指代与时间窗口…',
  intent_route: '识别意图与工具路由…',
  memory_recall: '按版本守卫召回个人记忆…',
  tool_exec: '执行课程检索 / 弹幕统计工具…',
  context_pack: '装配 6 分类受控上下文…',
  auxiliary_synthesis: '辅助模型流式生成中…',
};

const STARTER_CHIPS = [
  { icon: 'message', label: '查公开课弹幕与高能区', prompt: '这个视频弹幕有多少条，哪一段讨论最多？' },
  { icon: 'target', label: '定位面试复盘缺口', prompt: '结合我的复盘记录，总结高频薄弱点与 60 秒改写思路' },
  { icon: 'layers', label: '对比缓存三防方案', prompt: '对比缓存击穿 SingleFlight、404 空值哨兵与 TTL 抖动各自防什么' },
  { icon: 'brain', label: '查看我的个人记忆', prompt: '你记得我什么学习目标和偏好？' },
];

const activeVideoMeta = computed(() =>
  availableVideos.value.find(v => v.video_id === boundVideoId.value) || null,
);
const contextSelectValue = computed(() => {
  if (boundMediaId.value) return `media:${boundMediaId.value}`;
  if (boundVideoId.value) return boundVideoId.value;
  return '';
});

const comparisonVideos = computed(() => {
  if (props.demoMode || !props.token) return availableVideos.value.filter(video => video.long_demo);
  const rows = availableVideos.value;
  if (!props.initialVideoId || rows.some(video => video.video_id === props.initialVideoId)) return rows;
  return [{video_id: props.initialVideoId, title: props.initialVideoTitle, source_version: props.initialSourceVersion}, ...rows];
});
const compareExpanded = ref(!window.matchMedia?.('(max-width: 768px)')?.matches);
const leftCourse = ref('');
const rightCourse = ref('');
const compareTopic = ref('');
const comparison = ref(null);
const comparing = ref(false);
const comparisonError = ref('');
let comparisonSeq = 0;
watch(comparisonVideos, videos => {
  const current = videos.find(video => video.video_id === props.initialVideoId);
  leftCourse.value = (current || videos[0])?.video_id || '';
  rightCourse.value = videos.find(video => video.video_id !== leftCourse.value)?.video_id || '';
}, {immediate: true});
function clearComparison() {
  comparisonSeq++;
  comparison.value = null;
  comparisonError.value = '';
  comparing.value = false;
}
watch([leftCourse, rightCourse, compareTopic], clearComparison, {flush: 'sync'});
const comparisonReady = computed(() => leftCourse.value && rightCourse.value && leftCourse.value !== rightCourse.value && compareTopic.value.trim());

const demoOrigins = {
  PUBLISHER_MACHINE_TRANSCRIPT: '出版方自动字幕', PUBLISHER_TRANSCRIPT: '出版方逐字稿',
  COMMUNITY_SUBTITLE: '社区字幕', LOCAL_WHISPER_ASR: '本地识别字幕',
};
const termAliases = new Map([['索引', 'index'], ['故障切换', 'failover'], ['数据库', 'database'], ['缓存', 'cache'], ['内存', 'memory']]);
const normalizeText = text => text.normalize('NFKC').toLowerCase();
function demoComparisonSide(video, topic) {
  const phrase = normalizeText(topic);
  const terms = phrase.match(/[a-z0-9_]+|[\p{Script=Han}]+/gu) || [];
  const candidates = [];
  for (const cue of video.captions) {
    if (!demoOrigins[cue.origin] || !cue.text) continue;
    const text = normalizeText(cue.text);
    const exact = text.includes(phrase);
    if (!exact && (!terms.length || !terms.every(term => text.includes(term) || (termAliases.has(term) && text.includes(termAliases.get(term)))))) continue;
    candidates.push({cue, exact});
  }
  const citations = candidates.sort((a, b) => Number(b.exact) - Number(a.exact) || a.cue.start_ms - b.cue.start_ms)
    .slice(0, 3).map(({cue}) => ({
      segment_id: cue.segment_id, start_ms: cue.start_ms, end_ms: cue.end_ms, quote: cue.text,
      origin: cue.origin, source_type: cue.source_type, time_precision: cue.time_precision,
      chapter: video.chapters.find(ch => ch.start_ms <= cue.start_ms && cue.start_ms < ch.end_ms)?.title,
      conditional_markers: cue.text.match(/\b(?:only when|when|if)\s+[^,.!?\n]{1,60}|单机|集群|高并发|单节点|多节点|主从|分布式/gi) || [],
    }));
  return {video_id: video.video_id, title: video.title, source_version: video.source_version, evidence_gap: !citations.length, citations};
}

function compareDemoCourses(leftVideo, rightVideo, topic) {
  const left = demoComparisonSide(leftVideo, topic);
  const right = demoComparisonSide(rightVideo, topic);
  const markers = side => [...new Set(side.citations.flatMap(cite => cite.conditional_markers))].sort();
  const conditions = {left: markers(left), right: markers(right)};
  const comparable = !left.evidence_gap && !right.evidence_gap;
  let status = 'BOTH_GROUNDED';
  if (left.evidence_gap && right.evidence_gap) status = 'BOTH_EVIDENCE_GAP';
  else if (left.evidence_gap) status = 'LEFT_EVIDENCE_GAP';
  else if (right.evidence_gap) status = 'RIGHT_EVIDENCE_GAP';
  return {
    topic, left, right, comparison_status: status, comparable, condition_contrast: conditions,
    has_condition_difference: comparable && conditions.left.join('\n') !== conditions.right.join('\n'),
  };
}

async function compareCourses() {
  if (!comparisonReady.value || comparing.value) return;
  clearComparison();
  const request = comparisonSeq;
  const left = comparisonVideos.value.find(video => video.video_id === leftCourse.value);
  const right = comparisonVideos.value.find(video => video.video_id === rightCourse.value);
  const topic = compareTopic.value.trim();
  comparing.value = true;
  try {
    const result = props.demoMode || !props.token ? compareDemoCourses(left, right, topic)
      : await apiJson('/companion/compare-courses', {
        token: props.token, method: 'POST', body: {left_video_id: left.video_id, right_video_id: right.video_id, topic},
      });
    if (request !== comparisonSeq) return;
    for (const [side, video] of [[result?.left, left], [result?.right, right]]) {
      if (side?.video_id !== video.video_id || (video.source_version && side.source_version !== video.source_version)) {
        throw new Error('课程版本已变化，请刷新后重新对照。');
      }
      if (!Array.isArray(side.citations) || side.citations.some(cite => !cite?.quote || !Number.isFinite(cite.start_ms) || cite.start_ms < 0)) {
        throw new Error('课程引文信息不完整，请重新对照。');
      }
    }
    comparison.value = result;
  } catch (error) {
    if (request === comparisonSeq) comparisonError.value = error.status === 409 ? '课程已更新，请刷新后重新对照。' : error.message;
  } finally {
    if (request === comparisonSeq) comparing.value = false;
  }
}

function playComparison(side, citation) {
  emit('open-video', {videoId: side.video_id, sourceVersion: side.source_version, startMs: citation.start_ms, segmentId: citation.segment_id});
}

const filteredSessions = computed(() => {
  const q = sessionSearch.value.trim().toLowerCase();
  if (!q) return sessions.value;
  return sessions.value.filter(s => String(s.title || '').toLowerCase().includes(q));
});
const visibleSessions = computed(() => {
  if (!props.demoMode || showAllDemoSessions.value || sessionSearch.value.trim()) return filteredSessions.value;
  return filteredSessions.value.slice(0, 3);
});

function scrollToBottom() {
  void nextTick(() => {
    const el = threadElRef.value;
    if (el) el.scrollTop = el.scrollHeight;
  });
}

function parseTimestampMs(value) {
  const raw = String(value || '').replace(/\[|\]/g, '');
  const parts = raw.split(':').map(Number);
  if (parts.length === 2) return (parts[0] * 60 + parts[1]) * 1000;
  if (parts.length === 3) return (parts[0] * 3600 + parts[1] * 60 + parts[2]) * 1000;
  return null;
}

function parseInlineMarkdown(line) {
  const source = String(line || '');
  const tokenPattern = /(\[?\d{1,2}:\d{2}(?::\d{2})?\]?|\*\*[^*]+\*\*|\x60[^\x60]+\x60)/g;
  const tokens = [];
  let cursor = 0;
  let match;
  while ((match = tokenPattern.exec(source))) {
    if (match.index > cursor) tokens.push({kind: 'text', text: source.slice(cursor, match.index)});
    const raw = match[0];
    if (/^\[?\d{1,2}:\d{2}(?::\d{2})?\]?$/.test(raw)) {
      tokens.push({kind: 'time', text: raw.replace(/\[|\]/g, ''), ms: parseTimestampMs(raw)});
    } else if (raw.startsWith('**')) {
      tokens.push({kind: 'bold', text: raw.slice(2, -2)});
    } else {
      tokens.push({kind: 'code', text: raw.slice(1, -1)});
    }
    cursor = match.index + raw.length;
  }
  if (cursor < source.length) tokens.push({kind: 'text', text: source.slice(cursor)});
  return tokens.length ? tokens : [{kind: 'text', text: source}];
}

function markdownBlocks(text) {
  const lines = String(text || '').replace(/\r/g, '').split('\n');
  const blocks = [];
  let codeLines = null;
  let list = null;
  const flushList = () => {
    if (list?.items?.length) blocks.push(list);
    list = null;
  };
  for (const rawLine of lines) {
    const line = rawLine.trimEnd();
    if (line.trim().startsWith(String.fromCharCode(96).repeat(3))) {
      if (codeLines) {
        blocks.push({kind: 'code-block', text: codeLines.join('\n')});
        codeLines = null;
      } else {
        flushList();
        codeLines = [];
      }
      continue;
    }
    if (codeLines) {
      codeLines.push(line);
      continue;
    }
    const unordered = line.match(/^\s*[-*]\s+(.+)$/);
    const ordered = line.match(/^\s*\d+[.)]\s+(.+)$/);
    if (unordered || ordered) {
      const kind = unordered ? 'ul' : 'ol';
      if (!list || list.kind !== kind) {
        flushList();
        list = {kind, items: []};
      }
      list.items.push(parseInlineMarkdown((unordered || ordered)[1]));
      continue;
    }
    flushList();
    if (line.trim()) blocks.push({kind: 'paragraph', tokens: parseInlineMarkdown(line.trim())});
  }
  if (codeLines) blocks.push({kind: 'code-block', text: codeLines.join('\n')});
  flushList();
  return blocks;
}

function markUnavailable(sid) {
  sessions.value = sessions.value.map(item => item.session_id === sid
    ? {session_id: sid, source_available: false} : item);
  startNewSession();
  errorText.value = '原课程、证据或媒体已更新或不可用。请重新提问。';
}

async function openCitation(cite) {
  if (props.demoMode || !props.token) {
    emit('open-video', cite.media_id ? {mediaId: cite.media_id, startMs: cite.start_ms}
      : {videoId: cite.video_id || boundVideoId.value, startMs: cite.start_ms});
    return;
  }
  const request = sessionRequestSeq;
  const sid = activeSessionId.value;
  try {
    const target = await verifiedTarget(cite, sid, props.token);
    if (request !== sessionRequestSeq || sid !== activeSessionId.value) return;
    if (!target) errorText.value = '无法确认引用来源，请重新提问。';
    else emit('open-video', target);
  } catch (err) {
    if (request !== sessionRequestSeq) return;
    if (err?.status === 404) markUnavailable(sid);
    else errorText.value = '暂时无法核实引用来源，请稍后重试。';
  }
}

function openInlineTimestamp(token) {
  if (token?.kind !== 'time' || !Number.isFinite(token.ms)) return;
  if (boundMediaId.value) {
    emit('open-video', {mediaId: boundMediaId.value, startMs: token.ms});
    return;
  }
  emit('open-video', {videoId: boundVideoId.value, startMs: token.ms});
}

function toolStatusClass(status) {
  return 'pf-tool-pill--' + String(status || 'ok').toLowerCase();
}

function toolStatusIcon(status) {
  const value = String(status || 'ok').toLowerCase();
  if (value === 'blocked') return 'lock';
  if (value === 'error') return 'alert';
  if (value === 'not_executed') return 'minus';
  return 'check';
}

function toggleToolsFor(msgId) {
  const next = new Set(expandedTools.value);
  if (next.has(msgId)) next.delete(msgId);
  else next.add(msgId);
  expandedTools.value = next;
}

async function loadVideoChoices(initSeq) {
  try {
    const res = await apiJson('/community/feed?limit=24', { token: props.token });
    if (sessionRequestSeq === initSeq) availableVideos.value = Array.isArray(res?.items) ? res.items : [];
  } catch {
    if (sessionRequestSeq === initSeq) availableVideos.value = [];
  }
}

async function initSessions() {
  const initSeq = sessionRequestSeq;
  loadingSessions.value = true;
  errorText.value = '';
  try {
    if (props.demoMode || !props.token) {
      const pack = await loadDemoPack(base => {
        if (sessionRequestSeq !== initSeq) return;
        if (!sessions.value.length) {
          sessions.value = toDemoSessionRows(base.assistantThreads);
          if (sessions.value.length && !activeSessionId.value && !props.initialVideoId && !props.initialMediaId) {
            void selectSession(sessions.value[0].session_id, {closeMemoryPanel: false});
          }
        }
        const longList = Array.isArray(base.longVideos) ? base.longVideos : [];
        const replaced = new Set(longList.map(v => v.legacy_demo_id).filter(Boolean));
        availableVideos.value = [...longList, ...(base.videos || []).filter(v => !replaced.has(v.video_id) && v.video_id !== 'demo-video-blender-sintel')];
        if (!boundVideoId.value && !boundMediaId.value && availableVideos.value.length) {
          boundVideoId.value = availableVideos.value[0].video_id;
        }
      });
      if (sessionRequestSeq !== initSeq) return;
      const longList = Array.isArray(pack.longVideos) ? pack.longVideos : [];
      const replaced = new Set(longList.map(v => v.legacy_demo_id).filter(Boolean));
      availableVideos.value = [...longList, ...(pack.videos || []).filter(v => !replaced.has(v.video_id) && v.video_id !== 'demo-video-blender-sintel')];
      if (!boundVideoId.value && !boundMediaId.value && availableVideos.value.length) {
        boundVideoId.value = availableVideos.value[0].video_id;
      }
      const preset = pack.assistantThreads || [];
      sessions.value = toDemoSessionRows(preset);
      if (sessionRequestSeq === initSeq && sessions.value.length && !activeSessionId.value && !props.initialVideoId && !props.initialMediaId) {
        await selectSession(sessions.value[0].session_id, {closeMemoryPanel: false});
      }
      return;
    }
    const [res] = await Promise.all([
      apiJson('/companion/sessions', { token: props.token }),
      loadVideoChoices(initSeq),
    ]);
    if (sessionRequestSeq !== initSeq) return;
    sessions.value = Array.isArray(res?.items) ? res.items : [];
    const available = sessions.value.find(item => item.source_available === true);
    if (available && !activeSessionId.value && !boundVideoId.value && !boundMediaId.value && !messages.value.length) {
      await selectSession(available.session_id, {closeMemoryPanel: false});
    }
  } catch (err) {
    if (sessionRequestSeq === initSeq) errorText.value = String(err?.message || err);
  } finally {
    if (sessionRequestSeq === initSeq) loadingSessions.value = false;
  }
}

async function selectSession(sid, {closeMemoryPanel = true} = {}) {
  resetThread(closeMemoryPanel);
  const requestSeq = sessionRequestSeq;
  activeSessionId.value = sid;
  if (props.demoMode || !props.token) {
    const found = sessions.value.find(s => s.session_id === sid);
    if (requestSeq !== sessionRequestSeq) return;
    messages.value = found ? [...(found._messages || [])] : [];
    if (found?.video_id) boundVideoId.value = found.video_id;
    if (found?.media_id) {
      boundMediaId.value = found.media_id;
      boundMediaTitle.value = found.title || found.media_id;
    }
    scrollToBottom();
    return;
  }
  loadingThread.value = true;
  try {
    const res = await apiJson(sessionPath(sid), {token: props.token});
    if (requestSeq !== sessionRequestSeq) return;
    if (res?.session_id !== sid || res.source_available !== true
        || (res.video_id && (!Number.isSafeInteger(res.source_version) || res.source_version < 1
          || !Number.isSafeInteger(res.evidence_revision) || res.evidence_revision < 1))) {
      markUnavailable(sid);
      return;
    }
    sessionSourceVersion.value = res.video_id ? res.source_version : null;
    messages.value = Array.isArray(res?.messages) ? res.messages : [];
    if (res?.video_id) boundVideoId.value = res.video_id;
    if (res?.media_id) {
      boundMediaId.value = res.media_id;
      boundMediaTitle.value = res.title || res.media_id;
    }
    scrollToBottom();
  } catch (err) {
    if (requestSeq !== sessionRequestSeq) return;
    if (err?.status === 404) {
      markUnavailable(sid);
      return;
    }
    activeSessionId.value = '';
    errorText.value = String(err?.message || err);
  } finally {
    if (requestSeq === sessionRequestSeq) loadingThread.value = false;
  }
}

function startNewSession() {
  resetThread(true);
}

function switchContext(rawValue) {
  const value = String(rawValue || '').trim();
  if (!value) {
    // 切换至全局知识与个人记忆时无条件开启全新会话，彻底清空旧会话 ID、面试场次与视频绑定
    startNewSession();
    return;
  }
  if (value.startsWith('media:')) {
    const nextMediaId = value.slice('media:'.length);
    if (nextMediaId === boundMediaId.value && !boundVideoId.value) return;
    const preservedTitle = boundMediaTitle.value;
    startNewSession();
    boundMediaId.value = nextMediaId;
    boundMediaTitle.value = preservedTitle || nextMediaId;
    return;
  }
  const nextVideoId = value.startsWith('video:') ? value.slice('video:'.length) : value;
  if (nextVideoId === boundVideoId.value && !boundMediaId.value) return;
  startNewSession();
  boundVideoId.value = nextVideoId;
}

function switchCourse(videoId) {
  switchContext(videoId);
}

function resetThread(closeMemoryPanel) {
  ++sessionRequestSeq;
  abortActiveStream();
  loadingThread.value = false;
  loadingSessions.value = false;
  sending.value = false;
  streamingStage.value = '';
  promptText.value = '';
  mobileRailOpen.value = false;
  if (closeMemoryPanel) showMemoryPanel.value = false;
  confirmDeleteId.value = '';
  renamingSessionId.value = '';
  activeSessionId.value = '';
  sessionSourceVersion.value = null;
  playbackMs.value = 0;
  boundVideoId.value = '';
  boundMediaId.value = '';
  boundMediaTitle.value = '';
  messages.value = [];
  errorText.value = '';
}

function beginRename(sess) {
  renamingSessionId.value = sess.session_id;
  renameDraft.value = sess.title || '';
  void nextTick(() => {
    const input = renameInputRef.value;
    input?.focus?.();
    input?.select?.();
  });
}

async function commitRename(sess) {
  const clean = renameDraft.value.trim();
  renamingSessionId.value = '';
  if (!clean || clean === sess.title) return;
  if (props.demoMode || !props.token) {
    sess.title = clean;
    return;
  }
  try {
    await apiJson(`/companion/sessions/${encodeURIComponent(sess.session_id)}`, {
      token: props.token,
      method: 'PATCH',
      body: { title: clean },
    });
    sess.title = clean;
  } catch (err) {
    errorText.value = String(err?.message || err);
  }
}

async function removeSession(sid) {
  confirmDeleteId.value = '';
  if (props.demoMode || !props.token) {
    sessions.value = sessions.value.filter(s => s.session_id !== sid);
    if (activeSessionId.value === sid) startNewSession();
    return;
  }
  try {
    await apiJson(`/companion/sessions/${encodeURIComponent(sid)}`, { token: props.token, method: 'DELETE' });
    sessions.value = sessions.value.filter(s => s.session_id !== sid);
    if (activeSessionId.value === sid) startNewSession();
  } catch (err) {
    errorText.value = String(err?.message || err);
  }
}

async function confirmMemorySuggestion(suggestion) {
  const key = `${suggestion.fact_key || suggestion.content}`;
  if (savedSuggestionKeys.value.has(key)) return;
  if (props.demoMode || !props.token) {
    const shared = await loadDemoPack();
    shared.memories = [
      {
        id: `mem-sug-${Date.now()}`,
        category: suggestion.category || 'GOAL',
        fact_key: suggestion.fact_key || `user_note_${Date.now()}`,
        content: suggestion.content,
        source_kind: 'USER_CONFIRMED_SUGGESTION',
        version: 1,
        status: 'ACTIVE',
        updated_at: new Date().toISOString(),
      },
      ...(shared.memories || []),
    ];
    const next = new Set(savedSuggestionKeys.value);
    next.add(key);
    savedSuggestionKeys.value = next;
    return;
  }
  try {
    await apiJson('/memory', {
      token: props.token,
      method: 'POST',
      body: {
        category: suggestion.category || 'GOAL',
        fact_key: suggestion.fact_key || null,
        content: suggestion.content,
        source_kind: 'USER_MANUAL',
      },
    });
    const next = new Set(savedSuggestionKeys.value);
    next.add(key);
    savedSuggestionKeys.value = next;
  } catch (err) {
    errorText.value = String(err?.message || err);
  }
}

async function sendRealStream(payload, draftMsg) {
  abortActiveStream();
  const controller = new AbortController();
  activeStreamController = controller;
  try {
    const response = await apiRequest('/companion/chat/stream', {
      token: props.token,
      method: 'POST',
      headers: {Accept: 'text/event-stream'},
      body: payload,
      signal: controller.signal,
    });
    controller.signal.throwIfAborted();
    if (!response.body?.getReader) throw new Error('未收到对话流');
    const reader = response.body.getReader();
    const decoder = new TextDecoder();
    let carry = '';
    let finalResult = null;
    while (true) {
      const { value, done } = await reader.read();
      controller.signal.throwIfAborted();
      if (done) break;
      const text = typeof value === 'string' ? value : decoder.decode(value, { stream: true });
      const parsed = parseSseChunk(text, carry);
      carry = parsed.remainder;
      for (const evt of parsed.events) {
        if (evt.event === 'stage' && evt.data) {
          const st = String(evt.data.stage || '');
          streamingStage.value = STAGE_LABELS[st] || evt.data.label || st;
        } else if (evt.event === 'retrieval' && evt.data) {
          if (Array.isArray(evt.data.citations)) draftMsg.citations = evt.data.citations;
        } else if (evt.event === 'delta' && evt.data) {
          draftMsg.content += String(evt.data.text || '');
          scrollToBottom();
        } else if (evt.event === 'done' && evt.data) {
          finalResult = evt.data;
        } else if (evt.event === 'error' && evt.data) {
          throw new Error(evt.data.message || '流式对话中断');
        }
      }
    }
    if (typeof finalResult?.reply !== 'string' || !finalResult.reply.trim()) throw new Error('未收到完整的对话结果');
    return finalResult;
  } finally {
    if (activeStreamController === controller) {
      activeStreamController = null;
    }
  }
}

async function sendPrompt(raw = promptText.value) {
  const slash = slashCommandFor(raw);
  const clean = String(slash?.prompt || raw || '').trim();
  if (!clean || sending.value || loadingThread.value) return;
  const requestSeq = sessionRequestSeq;
  showMemoryPanel.value = false;
  errorText.value = '';
  promptText.value = '';
  const userMsg = {
    id: `u-${Date.now()}`,
    role: 'user',
    content: clean,
    created_at: new Date().toISOString(),
  };
  messages.value = [...messages.value, userMsg];
  scrollToBottom();
  sending.value = true;
  streamingStage.value = STAGE_LABELS.security_guard;
  try {
    if (!props.demoMode && props.token) {
      const payload = {
        message: clean,
        video_id: boundVideoId.value || null,
        source_version: boundVideoId.value ? (sessionSourceVersion.value ?? activeVideoMeta.value?.source_version ?? null) : null,
        media_id: boundMediaId.value || null,
        played_ms: playbackMs.value,
        history: [],
        session_id: activeSessionId.value || null,
        persist: true,
      };
      const draftMsg = {
        id: `a-${Date.now() + 1}`,
        role: 'assistant',
        content: '',
        intent: 'GENERAL',
        generation_mode: 'STREAMING',
        retrieval_mode: 'NONE',
        followup_reused: false,
        attempt_id: null,
        citations: [],
        tool_calls: [],
        memory_suggestions: [],
        created_at: new Date().toISOString(),
      };
      messages.value = [...messages.value, draftMsg];
      const reactiveDraft = messages.value[messages.value.length - 1];
      let res;
      try {
        res = await sendRealStream(payload, reactiveDraft);
      } catch (err) {
        if (requestSeq !== sessionRequestSeq) return;
        // The server may have persisted this turn before we lost the final event.
        messages.value = messages.value.filter(m => m !== reactiveDraft);
        if (err?.name === 'AbortError') {
          errorText.value = '已停止接收回答。请刷新会话核对服务端结果。';
        } else {
          errorText.value = '本轮结果未确认，请刷新会话核对。没有自动重复提交。' + String(err?.message || '');
        }
        return;
      }
      if (requestSeq !== sessionRequestSeq) return;
      if (res?.video_id === boundVideoId.value && res.source_version) sessionSourceVersion.value = res.source_version;
      if (res?.session_id && res.session_id !== activeSessionId.value) {
        activeSessionId.value = res.session_id;
        void initSessions();
      }
      reactiveDraft.content = String(res?.reply || reactiveDraft.content || '');
      reactiveDraft.intent = res?.intent || 'GENERAL';
      reactiveDraft.generation_mode = res?.generation_mode || 'EVIDENCE_GROUNDED_FALLBACK';
      reactiveDraft.retrieval_mode = res?.retrieval_mode || 'NONE';
      reactiveDraft.followup_reused = Boolean(res?.followup_reused);
      reactiveDraft.attempt_id = res?.attempt_id || null;
      reactiveDraft.citations = Array.isArray(res?.citations) ? res.citations : reactiveDraft.citations;
      reactiveDraft.tool_calls = Array.isArray(res?.tool_calls) ? res.tool_calls : [];
      reactiveDraft.memory_suggestions = Array.isArray(res?.memory_suggestions) ? res.memory_suggestions : [];
      reactiveDraft.clarification_options = Array.isArray(res?.clarification_options) ? res.clarification_options : [];
      scrollToBottom();
      return;
    }

    // Demo deterministic rich replay + 实时记录脱敏 Trace
    const t0 = typeof performance !== 'undefined' ? performance.now() : Date.now();
    const pack = await loadDemoPack(undefined, {waitForAssistant: false});
    if (requestSeq !== sessionRequestSeq) return;
    const vid = activeVideoMeta.value || availableVideos.value[0] || pack.longVideos?.[0] || pack.videos?.[0];
    const isDanmu = /弹幕|高能|讨论最多|几条/i.test(clean);
    const isMem = /记得|记忆|偏好|目标/i.test(clean);
    const isReuse = messages.value.length > 2 && /刚才|总结|几条/i.test(clean) && !/昨天|前天|近7天/i.test(clean);
    const memSuggestions = /(?:我(?:正在准备|目标岗位是|想冲刺|偏好)|记住我)/.test(clean)
      ? [{ category: 'GOAL', fact_key: `goal_${Date.now().toString(36)}`, content: clean.slice(0, 80), requires_user_confirmation: true }]
      : [];
    let intent = 'COURSE_QA';
    let reply = '';
    let cites = [];
    let tools = [];
    if (isReuse) {
      intent = 'FOLLOWUP_REUSE';
      const prev = [...messages.value].reverse().find(m => m.role === 'assistant');
      reply = `已复用上一轮已核验结论（零重复查询）：${prev ? prev.content.slice(0, 140) : '已确认前序指标与引用。'}`;
      cites = prev?.citations || [];
      tools = [{ name: 'reuse_verified_turn', status: 'ok', duration_ms: 4, summary: '复用上一轮已校验上下文与引用' }];
    } else if (isMem) {
      intent = 'MEMORY_RECALL';
      const activeMems = (pack.memories || []).filter(m => m.status === 'ACTIVE');
      reply = `当前生效的个人记忆共 ${activeMems.length} 条：\n${activeMems.slice(0, 3).map((m, i) => `${i + 1}. ${m.content}`).join('\n')}\n所有记忆均经宿主版本复核，模型无写/删权限。`;
      tools = [{ name: 'recall_personal_memory', status: 'ok', duration_ms: 6, summary: `召回 ${activeMems.length} 条生效记忆` }];
    } else if (isDanmu && vid) {
      intent = 'DANMU_METRICS';
      const dm = vid.danmaku || [];
      const bucketMs = 60_000;
      const buckets = new Map();
      for (const item of dm) {
        const b = Math.floor((Number(item.playback_ms) || 0) / bucketMs);
        buckets.set(b, (buckets.get(b) || 0) + 1);
      }
      let peakBucket = 0;
      let peakCount = 0;
      for (const [b, cnt] of buckets.entries()) {
        if (cnt > peakCount) { peakBucket = b; peakCount = cnt; }
      }
      const peakStart = formatStamp(peakBucket * bucketMs);
      const peakEnd = formatStamp((peakBucket + 1) * bucketMs);
      reply = `课程《${vid.title}》当前累计装填弹幕 ${vid.danmu_count || dm.length} 条（演示统计，属于观众观点而非权威知识事实）。\n讨论最密集的高能区集中在 ${peakStart}–${peakEnd}（单分钟 ${peakCount || Math.min(dm.length, 4)} 条弹幕），点击下方时间码可直接跳播核对原片讲解。`;
      cites = (vid.chapters || []).slice(0, 2).map((ch, idx) => ({
        id: `ch-${idx + 1}`,
        video_id: vid.video_id,
        start_ms: ch.start_ms || 0,
        text: ch.summary || ch.title,
        source: 'COURSE_SEGMENT',
      }));
      tools = [
        { name: 'query_danmu_metrics', status: 'ok', duration_ms: 16, summary: `统计弹幕 ${vid.danmu_count || dm.length} 条（峰值 ${peakStart}）` },
        { name: 'hybrid_course_retrieve', status: 'ok', duration_ms: 24, summary: `对照检索 ${cites.length} 条课程权威原文` },
      ];
    } else {
      intent = /面试|复盘|缺口|口播/i.test(clean) ? 'INTERVIEW_COACH' : 'COURSE_QA';
      const tokens = clean.toLowerCase().split(/[\s,，。？！?!、/]+/).filter(w => w.length >= 2);
      const segs = Array.isArray(vid?.segments) ? vid.segments : [];
      const matchedSegs = tokens.length
        ? segs.filter(s => tokens.some(t => String(s.text || '').toLowerCase().includes(t))).slice(0, 3)
        : [];
      if (matchedSegs.length) {
        cites = matchedSegs.map((seg, idx) => ({
          id: seg.segment_id || `seg-hit-${idx + 1}`,
          video_id: vid?.video_id || boundVideoId.value,
          start_ms: seg.start_ms || 0,
          text: String(seg.text || '').slice(0, 120),
          source: 'COURSE_SEGMENT',
        }));
      } else {
        const chapters = vid?.chapters || [];
        cites = chapters.slice(0, 2).map((ch, idx) => ({
          id: `seg-${idx + 1}`,
          video_id: vid?.video_id || boundVideoId.value,
          start_ms: ch.start_ms || 0,
          text: ch.summary || ch.title,
          source: 'COURSE_SEGMENT',
        }));
      }
      reply = `已围绕「${clean.slice(0, 28)}」检索《${vid?.title || '精选课程'}》（命中 ${cites.length} 处原文时间码）并结合你的生效个人记忆整理要点：\n1. 先锚定时间码原文确认完整句边界与量化数字；\n2. 按「问题现象 → 根因定位 → 量化提升」三步口述作答。`;
      tools = [
        { name: 'hybrid_course_retrieve', status: 'ok', duration_ms: 28, summary: `BM25 + RRF 命中 ${cites.length} 条原文片段` },
        { name: 'recall_personal_memory', status: 'ok', duration_ms: 6, summary: '按 owner_id 复核个人学习目标' },
      ];
    }
    const elapsedMs = Math.max(36, Math.round((typeof performance !== 'undefined' ? performance.now() : Date.now()) - t0 + (isReuse ? 48 : 118)));
    const evidenceBytes = cites.reduce((sum, c) => sum + String(c.text || '').length * 3, 420);
    const {recordLiveDemoTrace} = liveTracesMod || await preloadLiveDemoTraces();
    if (requestSeq !== sessionRequestSeq) return;
    const liveTrace = recordLiveDemoTrace({
      scenario: intent === 'INTERVIEW_COACH' ? 'INTERVIEW_REVIEW' : (intent === 'COURSE_QA' ? 'VIDEO_QA' : 'COMPANION_CHAT'),
      intent,
      title: `个人助手 · ${INTENT_LABELS[intent] || '综合问答'}`,
      elapsedMs,
      promptBytes: clean.length * 3,
      evidenceBytes,
      memoryBytes: 420,
      citationCount: cites.length,
      toolCalls: tools,
      reused: isReuse,
    });
    const attemptId = liveTrace.attempt_id;
    const assistantMsg = {
      id: `a-${Date.now() + 1}`,
      role: 'assistant',
      content: reply,
      intent,
      generation_mode: isReuse ? 'REUSED_VERIFIED_FALLBACK' : 'EVIDENCE_GROUNDED_FALLBACK',
      followup_reused: isReuse,
      attempt_id: attemptId,
      citations: cites,
      tool_calls: tools,
      memory_suggestions: memSuggestions,
      created_at: new Date().toISOString(),
    };
    messages.value = [...messages.value, assistantMsg];
    scrollToBottom();

    if (!activeSessionId.value) {
      const sid = `demo-sess-${Date.now()}`;
      activeSessionId.value = sid;
      sessions.value = [{
        session_id: sid,
        title: clean.length > 26 ? `${clean.slice(0, 26)}…` : clean,
        video_id: boundVideoId.value || null,
        media_id: boundMediaId.value || null,
        message_count: messages.value.length,
        last_attempt_id: attemptId,
        updated_at: new Date().toISOString(),
        _messages: [...messages.value],
      }, ...sessions.value];
    } else {
      const target = sessions.value.find(s => s.session_id === activeSessionId.value);
      if (target) {
        target._messages = [...messages.value];
        target.message_count = messages.value.length;
        target.last_attempt_id = attemptId;
      }
    }
  } catch (err) {
    if (requestSeq === sessionRequestSeq) errorText.value = String(err?.message || err);
  } finally {
    if (requestSeq === sessionRequestSeq) {
      sending.value = false;
      streamingStage.value = '';
    }
  }
}

watch(() => [props.token, props.demoMode, props.initialVideoId, props.initialMediaId, props.initialSourceVersion, props.initialPlaybackMs, props.initialVideoTitle], () => {
  startNewSession();
  boundVideoId.value = props.initialVideoId;
  sessionSourceVersion.value = props.initialSourceVersion;
  playbackMs.value = props.initialPlaybackMs;
  boundMediaId.value = props.initialVideoId ? '' : props.initialMediaId;
  boundMediaTitle.value = props.initialVideoId ? '' : (props.initialMediaId ? props.initialVideoTitle || '' : '');
  clearComparison();
  compareTopic.value = '';
  sessions.value = [];
  sessionSearch.value = '';
  availableVideos.value = [];
  savedSuggestionKeys.value = new Set();
  expandedTools.value = new Set();
  renameDraft.value = '';
  void initSessions();
});
onMounted(() => { void initSessions(); });
onBeforeUnmount(() => {
  clearComparison();
  ++sessionRequestSeq;
  abortActiveStream();
});
</script>

<template>
  <section class="pf-assistant-studio" :class="{ 'is-rail-open': mobileRailOpen }" aria-label="个人助手工作台" data-assistant-studio>
    <div class="pf-assistant-mobile-bar">
      <button type="button" class="btn btn-ghost btn-sm" data-assistant-rail-toggle @click="mobileRailOpen = !mobileRailOpen">
        <Icon name="menu" :size="14" />{{ mobileRailOpen ? '收起历史会话' : `历史会话 (${sessions.length})` }}
      </button>
      <button type="button" class="btn btn-primary btn-sm" @click="startNewSession">
        <Icon name="plus" :size="13" />新对话
      </button>
    </div>
    <aside class="pf-assistant-rail" aria-label="对话会话列表">
      <div class="pf-assistant-rail__top">
        <button type="button" class="btn btn-primary btn-sm pf-assistant-new-btn" data-new-session @click="startNewSession">
          <Icon name="plus" :size="14" />新对话
        </button>
        <button
          type="button"
          class="btn btn-ghost btn-sm"
          :class="{ 'is-active': showMemoryPanel }"
          data-toggle-memory-panel
          @click="showMemoryPanel = !showMemoryPanel"
        >
          <Icon name="brain" :size="14" />个人记忆
        </button>
      </div>

      <input
        v-model="sessionSearch"
        type="search"
        class="pf-assistant-session-search"
        placeholder="搜索历史对话…"
        aria-label="搜索历史会话"
        data-assistant-session-search
      />

      <div class="pf-assistant-rail__head">
        <span>最近对话</span>
          <span class="pf-tabular">{{ filteredSessions.length }}</span>
          <button v-if="props.demoMode && filteredSessions.length > 3 && !sessionSearch.trim()" type="button" class="pf-link-btn" data-toggle-all-assistant-sessions @click="showAllDemoSessions = !showAllDemoSessions">{{ showAllDemoSessions ? '收起场景' : '查看全部场景' }}</button>
      </div>

      <p v-if="!filteredSessions.length && !loadingSessions" class="muted pf-assistant-empty-hint">
        {{ sessionSearch.trim() ? '未找到匹配的历史会话。' : '聊过的内容会留在这里，随时回来继续。' }}
      </p>

      <ul v-else class="pf-session-list" style="max-height: calc(100dvh - 260px); overflow-y: auto;" data-assistant-sessions>
        <li v-for="sess in visibleSessions" :key="sess.session_id" class="pf-session-item">
          <form v-if="renamingSessionId === sess.session_id" class="pf-session-rename-form" @submit.prevent="commitRename(sess)">
            <input ref="renameInputRef" v-model="renameDraft" type="text" maxlength="80" aria-label="重命名会话" @blur="commitRename(sess)" />
          </form>
          <template v-else>
            <button
              type="button"
              class="pf-session-btn"
              :class="{ 'is-active': activeSessionId === sess.session_id && !showMemoryPanel }"
              :data-assistant-session="sess.session_id"
              :disabled="sess.source_available === false"
              @click="selectSession(sess.session_id)"
              @dblclick.stop="beginRename(sess)"
            >
              <strong>{{ sess.source_available === false ? '来源已更新或不可用' : sess.title }}</strong>
              <small v-if="sess.source_available !== false" class="pf-tabular">{{ sess.message_count }} 条 · {{ formatDateTime(sess.updated_at).slice(5, 16) }}</small>
            </button>
            <button v-if="sess.source_available !== false" type="button" class="pf-session-act" aria-label="重命名会话" title="重命名" @click.stop="beginRename(sess)">✎</button>
            <button
              v-if="confirmDeleteId === sess.session_id"
              type="button"
              class="pf-session-del is-confirm"
              @click.stop="removeSession(sess.session_id)"
            >
              确认
            </button>
            <button
              v-else
              type="button"
              class="pf-session-del"
              aria-label="删除此会话"
              title="删除会话"
              @click.stop="confirmDeleteId = sess.session_id"
            >
              ×
            </button>
          </template>
        </li>
      </ul>

      <div class="pf-assistant-rail__foot">
        <button type="button" class="btn btn-ghost btn-sm" @click="emit('open-trace', '')">
          <Icon name="activity" :size="14" />运行追踪 ↗
        </button>
        <button type="button" class="btn btn-ghost btn-sm" @click="emit('back-home')">
          返回网站 ↗
        </button>
      </div>
    </aside>

    <div class="pf-assistant-main">
      <div v-if="showMemoryPanel" class="pf-assistant-memory-wrap">
        <MemoryManagerPanel :token="token" :demo-mode="demoMode" />
      </div>

      <template v-else>
        <details class="pf-course-compare" data-course-compare-panel :open="compareExpanded" @toggle="compareExpanded = $event.target.open">
          <summary :aria-expanded="compareExpanded ? 'true' : 'false'">双课原文对照</summary>
          <form class="pf-course-compare__form" @submit.prevent="compareCourses">
            <label>左课
              <select v-model="leftCourse" class="pf-input" data-compare-left aria-label="左课" required>
                <option v-for="video in comparisonVideos" :key="video.video_id" :value="video.video_id">{{ video.title || video.video_id }}</option>
              </select>
            </label>
            <label>右课
              <select v-model="rightCourse" class="pf-input" data-compare-right aria-label="右课" required>
                <option v-for="video in comparisonVideos" :key="video.video_id" :value="video.video_id">{{ video.title || video.video_id }}</option>
              </select>
            </label>
            <label>技术问题
              <input v-model="compareTopic" class="pf-input" data-compare-topic required maxlength="120"
                :placeholder="demoMode ? '例如 database、MySQL' : '例如 Redis 故障切换'" />
            </label>
            <button type="submit" class="btn btn-primary btn-sm" data-compare-submit :disabled="!comparisonReady || comparing">
              {{ comparing ? '正在检索…' : '并排对照原文' }}
            </button>
          </form>
          <p v-if="comparisonError" role="alert" class="message alert-error">{{ comparisonError }}</p>
          <p v-else-if="!loadingSessions && comparisonVideos.length < 2" class="muted" role="status">需要两门可选的公开课程。</p>
          <p v-else-if="leftCourse && leftCourse === rightCourse" class="muted" role="status">请选择两门不同的课程。</p>
          <div v-if="comparison" aria-live="polite" :data-comparison-status="comparison.comparison_status">
            <p v-if="comparison.has_condition_difference" class="muted">适用条件有差异，请结合时间码核对两侧原文中的前提。</p>
            <div class="pf-course-compare__columns">
              <section v-for="key in ['left','right']" :key="key" :data-compare-side="key">
                <h3>{{ key === 'left' ? '左课' : '右课' }} · {{ comparison[key].title }}</h3>
                <p v-if="comparison[key].evidence_gap || !comparison[key].citations.length" data-evidence-gap>
                  {{ key === 'left' ? '左' : '右' }}侧课程未检出相关原文，暂不强作对比结论。
                </p>
                <template v-else>
                  <p v-if="comparison.has_condition_difference" class="muted">条件短语 · {{ comparison.condition_contrast?.[key]?.join('、') || '未检出' }}</p>
                  <blockquote v-for="cite in comparison[key].citations.slice(0, 3)" :key="cite.segment_id">
                    <div class="pf-inline-actions">
                      <button type="button" class="pf-link-btn pf-tabular" :data-compare-seek="cite.start_ms"
                        :aria-label="'跳播至' + comparison[key].title + ' ' + formatStamp(cite.start_ms)"
                        @click="playComparison(comparison[key], cite)">▶ {{ formatStamp(cite.start_ms) }}</button>
                      <span class="pf-badge pf-badge--neutral" :data-origin="cite.origin">{{ demoOrigins[cite.origin] || originLabel(cite) }}</span>
                      <small v-if="cite.chapter" class="muted">{{ cite.chapter }}</small>
                    </div>
                    <p>{{ cite.quote }}</p>
                  </blockquote>
                </template>
              </section>
            </div>
          </div>
        </details>
        <!-- 空态居中欢迎屏 -->
        <div v-if="!messages.length" class="pf-assistant-hero" data-assistant-welcome>
          <h1><Icon name="sparkle" :size="24" />今天想聊什么？</h1>
          <p class="muted">支持公开课弹幕高能统计、原文时间码检索、面试复盘缺口诊断与宿主守卫个人记忆，每轮执行均可直达 Trace Studio 追踪。</p>
          <div class="pf-assistant-starters">
            <button
              v-for="(chip, idx) in STARTER_CHIPS"
              :key="idx"
              type="button"
              class="pf-starter-chip"
              :data-starter-chip="idx"
              @click="sendPrompt(chip.prompt)"
            >
              <Icon :name="chip.icon" :size="14" /><span>{{ chip.label }}</span>
            </button>
          </div>
        </div>

        <!-- 多轮对话流 -->
        <div v-else ref="threadElRef" class="pf-assistant-thread" aria-live="polite" data-assistant-thread>
          <article
            v-for="msg in messages"
            :key="msg.id"
            class="pf-assistant-msg"
            :class="`is-${msg.role}`"
          >
            <div class="pf-assistant-msg__head">
              <strong>{{ msg.role === 'user' ? '你' : 'PitayaFlow 个人助手' }}</strong>
              <span v-if="msg.intent" class="pf-badge pf-badge--brand">{{ INTENT_LABELS[msg.intent] || msg.intent }}</span>
              <span v-if="msg.followup_reused" class="pf-badge pf-badge--ok">复用已验结果</span>
              <span v-if="msg.role === 'assistant'" class="pf-badge pf-badge--neutral">AI 建议</span>
            </div>
            <div class="pf-assistant-msg__body">
              <template v-for="(block, bIdx) in markdownBlocks(msg.content)" :key="bIdx">
                <pre v-if="block.kind === 'code-block'" class="pf-assistant-code-block">{{ block.text }}</pre>
                <component v-else-if="block.kind === 'ul' || block.kind === 'ol'" :is="block.kind === 'ul' ? 'ul' : 'ol'" class="pf-assistant-markdown-list">
                  <li v-for="(tokens, itemIdx) in block.items" :key="itemIdx">
                    <template v-for="(token, tokenIdx) in tokens" :key="tokenIdx">
                      <strong v-if="token.kind === 'bold'">{{ token.text }}</strong>
                      <code v-else-if="token.kind === 'code'">{{ token.text }}</code>
                      <button v-else-if="token.kind === 'time' && (demoMode || !props.token)" type="button" class="pf-inline-timestamp" @click="openInlineTimestamp(token)">{{ token.text }}</button>
                      <span v-else>{{ token.text }}</span>
                    </template>
                  </li>
                </component>
                <p v-else>
                  <template v-for="(token, tokenIdx) in block.tokens" :key="tokenIdx">
                    <strong v-if="token.kind === 'bold'">{{ token.text }}</strong>
                    <code v-else-if="token.kind === 'code'">{{ token.text }}</code>
                    <button v-else-if="token.kind === 'time' && (demoMode || !props.token)" type="button" class="pf-inline-timestamp" @click="openInlineTimestamp(token)">{{ token.text }}</button>
                    <span v-else>{{ token.text }}</span>
                  </template>
                </p>
              </template>
            </div>

            <ul v-if="msg.citations?.length" class="pf-assistant-cites">
              <li v-for="(c, idx) in msg.citations" :key="c.id || idx">
                <button
                  type="button"
                  class="pf-cite-jump"
                  :disabled="!demoMode && !!props.token && (!activeSessionId || !citationTarget(c))"
                  @click="openCitation(c)"
                >
                  <span class="pf-badge pf-badge--accent pf-tabular">{{ formatStamp(c.start_ms || 0) }}</span>
                  <span>「{{ c.text }}」</span>
                </button>
              </li>
            </ul>

            <!-- 宿主安全记忆建议气泡（模型仅提议，用户显式点击确认才落库） -->
            <div v-if="msg.memory_suggestions?.length" class="pf-memory-suggestions" data-memory-suggestions>
              <div v-for="(sug, sIdx) in msg.memory_suggestions" :key="sIdx" class="pf-memory-suggestion-card">
                <div>
                  <span class="pf-badge pf-badge--accent">建议记住</span>
                  <span>{{ sug.content }}</span>
                </div>
                <button
                  type="button"
                  class="btn btn-sm"
                  :class="savedSuggestionKeys.has(String(sug.fact_key || sug.content)) ? 'btn-ghost' : 'btn-primary'"
                  :disabled="savedSuggestionKeys.has(String(sug.fact_key || sug.content))"
                  @click="confirmMemorySuggestion(sug)"
                >
                  {{ savedSuggestionKeys.has(String(sug.fact_key || sug.content)) ? '✓ 已存入记忆' : '确认存入个人记忆' }}
                </button>
              </div>
            </div>

            <!-- S14 结构化澄清可点击快捷按钮 -->
            <div v-if="msg.clarification_options?.length" class="pf-assistant-clarifications" data-clarification-options>
              <button
                v-for="(opt, oIdx) in msg.clarification_options"
                :key="oIdx"
                type="button"
                class="pf-starter-chip"
                @click="applyClarificationOption(opt)"
              >
                <Icon name="compass" :size="13" /><span>{{ opt.label }}</span>
              </button>
            </div>

            <div v-if="msg.role === 'assistant'" class="pf-assistant-trace-bar">
              <button type="button" class="pf-tool-pill" :data-copy-msg="msg.id" @click="copyMessageText(msg)">
                {{ copiedMsgId === msg.id ? '✓ 已复制' : '复制正文' }}
              </button>
              <button
                v-if="msg.tool_calls?.length"
                type="button"
                class="pf-tool-pill pf-tabular"
                @click="toggleToolsFor(msg.id)"
              >
                ⚙ 工具调用 ({{ msg.tool_calls.length }}) {{ expandedTools.has(msg.id) ? '▴' : '▾' }}
              </button>
              <span v-for="(tc, idx) in (msg.tool_calls || [])" :key="idx" class="pf-tool-pill pf-tabular" :class="toolStatusClass(tc.status)" :data-tool-status="tc.status || 'ok'">
                <Icon :name="toolStatusIcon(tc.status)" :size="12" /> {{ tc.name }} ({{ tc.duration_ms }}ms)
              </span>
              <button
                v-if="msg.attempt_id"
                type="button"
                class="pf-trace-deeplink"
                :data-open-trace-attempt="msg.attempt_id"
                @click="emit('open-trace', msg.attempt_id)"
              >
                查看执行过程 ↗
              </button>
            </div>
            <ul v-if="expandedTools.has(msg.id) && msg.tool_calls?.length" class="pf-tool-detail-list">
              <li v-for="(tc, idx) in msg.tool_calls" :key="`td-${idx}`" class="pf-tabular">
                <strong>{{ tc.name }}</strong> · {{ tc.status }} · {{ tc.duration_ms }}ms — {{ tc.summary }}
              </li>
            </ul>
          </article>

          <div v-if="sending && streamingStage" class="pf-assistant-streaming-pill" role="status" data-assistant-stream-stage>
            <span class="pf-stream-dot"></span>{{ streamingStage }}
          </div>
        </div>

        <p v-if="errorText" class="message alert-error" role="alert">{{ errorText }}</p>

        <form class="pf-assistant-composer" @submit.prevent="sendPrompt()">
          <div v-if="visibleSlashCommands.length" class="pf-slash-palette" role="listbox" aria-label="斜杠快捷指令" data-slash-commands>
            <button
              v-for="item in visibleSlashCommands"
              :key="item.cmd"
              type="button"
              class="pf-slash-item"
              :class="{ 'is-active': visibleSlashCommands.indexOf(item) === slashActiveIndex }"
              @click="applySlashCommand(item)"
            >
              <code>{{ item.cmd }}</code>
              <span>{{ item.label }}</span>
            </button>
          </div>
          <textarea
            ref="composerInputRef"
            v-model="promptText"
            rows="2"
            placeholder="输入 / 唤起快捷工具指令，或直接输入「这个视频弹幕有多少条」「查看今日到期学习卡」…"
            aria-label="向个人助手提问"
            data-assistant-composer-input
            @keydown="handleComposerKeydown"
          ></textarea>
          <div class="pf-assistant-composer__foot">
            <div class="pf-assistant-ctx-meta">
              <select
                :value="contextSelectValue"
                @change="switchContext($event.target.value)"
                class="pf-assistant-ctx-select"
                aria-label="切换绑定课程上下文"
                data-assistant-context-select
                :data-context-kind="boundMediaId ? 'media' : (boundVideoId ? 'video' : 'global')"
              >
                <option value="">全局知识与个人记忆</option>
                <option v-if="boundMediaId" :value="'media:' + boundMediaId">
                  私有面试：{{ String(boundMediaTitle || boundMediaId).slice(0, 22) }}
                </option>
                <option v-if="boundVideoId && !activeVideoMeta" :value="boundVideoId">{{ boundVideoId === initialVideoId && initialVideoTitle || '会话绑定课程' }}</option>
                <option v-for="v in availableVideos" :key="v.video_id" :value="v.video_id">
                  课程：{{ String(v.title || v.video_id).slice(0, 22) }}
                </option>
              </select>
              <span v-if="(boundVideoId || boundMediaId) && playbackMs" class="muted pf-tabular" data-assistant-position>播放位置 {{ formatStamp(playbackMs) }}</span>
              <span v-else class="muted">输入 / 选工具 · 按 Enter 发送</span>
            </div>
            <div class="pf-inline-actions">
              <button
                v-if="sending"
                type="button"
                class="btn btn-danger-ghost btn-sm"
                data-assistant-stop-btn
                @click="abortActiveStream"
              >
                停止生成
              </button>
              <button type="submit" class="btn btn-primary btn-sm" :disabled="sending || loadingThread || !promptText.trim()" data-assistant-composer-send>
                <Icon name="send" :size="14" />{{ sending ? '生成中…' : '发送' }}
              </button>
            </div>
          </div>
        </form>
      </template>
    </div>
  </section>
</template>
