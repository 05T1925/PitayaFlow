<script setup>
import {computed, nextTick, onBeforeUnmount, onMounted, ref, watch} from 'vue';
import Icon from '../../Icon.vue';
import {citationTarget, verifiedTarget} from './citationTarget.js';
import MemoryManagerPanel from './MemoryManagerPanel.vue';
import {formatStamp} from '../../lib/format.js';
import {apiJson} from '../shared/apiClient.js';

const props = defineProps({
  token: { type: String, default: '' },
  demoMode: { type: Boolean, default: false },
  routeName: { type: String, default: 'community' },
  playedMs: { type: Number, default: 0 },
  activeTitle: { type: String, default: '' },
  activeVideoId: { type: String, default: '' },
  activeMediaId: { type: String, default: '' },
  activeSourceVersion: { type: Number, default: 1 },
});

const emit = defineEmits(['seek', 'open-video', 'open-trace', 'open-full-assistant']);

const open = ref(false);
const minimized = ref(false);
const launcherRef = ref(null);
const drawerRef = ref(null);
const closeButtonRef = ref(null);
const previouslyFocused = ref(null);
const activeTab = ref('chat'); // 'chat' | 'memory'
const promptText = ref('');
const sending = ref(false);
const errorText = ref('');
const activeSessionId = ref('');
let activeRequest = null;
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
const messages = ref([
  {
    id: 'welcome',
    role: 'assistant',
    text: '我是 PitayaFlow 个人助手。我会自动感知你当前课程/面试与播放时间戳，支持弹幕高能统计、原文证据检索与个人记忆召回；每轮回答均可打开 Trace Studio 查看执行过程。',
    modeLabel: '上下文就绪',
    citations: [],
    memories: [],
    attemptId: null,
  },
]);

const ROUTE_TITLES = {
  videos: '公开课程学习',
  community: '发现广场',
  workbench: '双栏联动工作台',
  creator: '创作中心',
  space: 'UP主空间',
  assistant: '个人助手',
  traces: 'Trace Studio',
  run: '运行追踪',
};

const MODE_LABELS = {
  GENERAL: '通用概览',
  STUDY: '深度学习',
  AUDIT: '事实核查',
  CREATOR: '创作者诊断',
  HYBRID: '混合检索',
  MODEL_SYNTHESIS: '模型综合建议',
  EVIDENCE_GROUNDED_FALLBACK: '原文证据定位',
  REUSED_VERIFIED_FALLBACK: '复用已验结论',
};

const RETRIEVAL_MODE_LABELS = {
  DENSE_VECTOR_HYBRID: '稠密向量混合检索',
  LEXICAL_NGRAM_HYBRID: '本地 N-gram 降级检索',
  LEXICAL_ONLY: '纯词法检索（无向量降级）',
  DANMU_METRICS_SQL: '弹幕实时统计',
  PRIOR_TURN_REUSED: '复用上轮结论',
};

function resolveHybridModeLabel(hybrid) {
  const mode = hybrid?.retrieval_mode
    || (hybrid?.degraded_mode === 'NONE' ? 'DENSE_VECTOR_HYBRID' : hybrid?.degraded_mode);
  return RETRIEVAL_MODE_LABELS[mode] || RETRIEVAL_MODE_LABELS.LEXICAL_ONLY;
}

const QUICK_PROMPTS = [
  '这个视频弹幕有多少条，哪一段讨论最多？',
  '把当前片段整理成 60 秒面试口播复习卡',
  '核查当前时间戳附近的论断是否存在数字冲突',
];

const contextSummary = computed(() => {
  const page = ROUTE_TITLES[props.routeName] || props.routeName;
  const stamp = props.playedMs > 0 ? ` · ${formatStamp(props.playedMs)}` : '';
  const subject = props.activeTitle ? ` · ${props.activeTitle}` : '';
  return `${page}${subject}${stamp}`;
});

function drawerFocusableElements() {
  const drawer = drawerRef.value;
  if (!drawer) return [];
  return [...drawer.querySelectorAll(
    'button:not([disabled]), [href], input:not([disabled]), select:not([disabled]), textarea:not([disabled]), [tabindex]:not([tabindex="-1"])',
  )].filter(element => element.getAttribute('aria-hidden') !== 'true');
}

function focusDrawer() {
  void nextTick(() => {
    const input = drawerRef.value?.querySelector?.('[data-companion-input]');
    (input || closeButtonRef.value || drawerRef.value)?.focus?.();
  });
}

function closeDrawer() {
  if (!open.value) return;
  open.value = false;
  void nextTick(() => {
    if (launcherRef.value?.isConnected) {
      launcherRef.value.focus();
      return;
    }
    previouslyFocused.value?.focus?.();
  });
}

function openDrawer(prefillPrompt = '') {
  previouslyFocused.value = document.activeElement;
  minimized.value = false;
  activeTab.value = 'chat';
  open.value = true;
  focusDrawer();
  if (prefillPrompt && typeof prefillPrompt === 'string' && prefillPrompt.trim()) {
    void sendPrompt(prefillPrompt.trim());
  }
}

function toggleDrawer() {
  if (open.value) closeDrawer();
  else openDrawer();
}

defineExpose({ openDrawer, toggleDrawer });

function minimizeLauncher() {
  closeDrawer();
  minimized.value = true;
}

function openFullAssistant() {
  closeDrawer();
  const playbackMs = Math.max(0, Math.round(Number(props.playedMs) || 0));
  const payload = props.activeVideoId
    ? {
        videoId: props.activeVideoId,
        mediaId: '',
        sourceVersion: Math.max(1, Number(props.activeSourceVersion) || 1),
        playbackMs,
        title: props.activeTitle || '',
      }
    : props.activeMediaId
      ? {
          videoId: '',
          mediaId: props.activeMediaId,
          sourceVersion: null,
          playbackMs,
          title: props.activeTitle || '',
        }
      : null;
  emit('open-full-assistant', payload);
}

function onKeydown(event) {
  if (!open.value) return;
  if (event.key === 'Escape') {
    event.preventDefault();
    closeDrawer();
    return;
  }
  if (event.key !== 'Tab') return;
  const focusable = drawerFocusableElements();
  if (!focusable.length) {
    event.preventDefault();
    drawerRef.value?.focus?.();
    return;
  }
  const first = focusable[0];
  const last = focusable[focusable.length - 1];
  if (!drawerRef.value?.contains(document.activeElement)) {
    event.preventDefault();
    (event.shiftKey ? last : first).focus();
  } else if (event.shiftKey && document.activeElement === first) {
    event.preventDefault();
    last.focus();
  } else if (!event.shiftKey && document.activeElement === last) {
    event.preventDefault();
    first.focus();
  }
}

async function openCitation(cite) {
  if (props.demoMode || !props.token) {
    emit('seek', cite.startMs || 0);
    return;
  }
  const sid = activeSessionId.value;
  const token = props.token;
  try {
    const target = await verifiedTarget(cite, sid, token);
    if (sid !== activeSessionId.value || token !== props.token) return;
    if (!target) errorText.value = '无法确认引用来源，请重新提问。';
    else emit('open-video', target);
  } catch (err) {
    if (sid !== activeSessionId.value || token !== props.token) return;
    if (err?.status === 404) clearContext();
    errorText.value = '引用来源已更新或暂不可用，请重新查询。';
  }
}

async function sendPrompt(text = promptText.value) {
  const clean = String(text || '').trim();
  if (!clean || sending.value) return;
  errorText.value = '';
  messages.value.push({ id: `u-${Date.now()}`, role: 'user', text: clean });
  promptText.value = '';
  sending.value = true;
  const request = new AbortController();
  const {signal} = request;
  activeRequest = request;
  try {
    if (!props.demoMode && props.token) {
      try {
        const res = await apiJson('/companion/chat', {
          token: props.token,
          signal,
          method: 'POST',
          body: {
            message: clean,
            video_id: props.activeVideoId || null,
            source_version: props.activeVideoId ? Math.max(1, Number(props.activeSourceVersion) || 1) : null,
            media_id: props.activeMediaId || null,
            played_ms: Math.max(0, Number(props.playedMs) || 0),
            // Only the server can verify a persisted turn and its evidence scope.
            history: [],
            session_id: activeSessionId.value || null,
            persist: true,
          },
        });
        if (signal.aborted) return;
        if (res?.session_id) activeSessionId.value = res.session_id;
        const cites = Array.isArray(res?.citations) ? res.citations : [];
        const mems = Array.isArray(res?.memories) ? res.memories : [];
        messages.value.push({
          id: `a-${Date.now() + 1}`,
          role: 'assistant',
          modeLabel: MODE_LABELS[res?.generation_mode] || resolveHybridModeLabel(res),
          text: String(res?.reply || '已检索当前上下文证据。'),
          attemptId: res?.attempt_id || null,
          citations: cites.slice(0, 3).map(h => ({
            ...h,
            id: h.id || h.document_id,
            startMs: Number.isFinite(h.start_ms) ? h.start_ms : 0,
            stamp: Number.isFinite(h.start_ms) ? formatStamp(h.start_ms) : '',
            text: h.text,
          })),
          memories: mems.slice(0, 2),
        });
        return;
      } catch (companionErr) {
        if (signal.aborted) return;
        if (companionErr?.status >= 400 && companionErr.status < 500) throw companionErr;
      }

      let hybrid = null;
      let routed = null;
      if (props.activeVideoId) {
        hybrid = await apiJson('/retrieval/hybrid', {
          token: props.token,
          signal,
          method: 'POST',
          body: {
            video_id: props.activeVideoId,
            source_version: Math.max(1, Number(props.activeSourceVersion) || 1),
            query: clean,
            top_k: 4,
            include_personal_memory: true,
          },
        });
      } else {
        routed = await apiJson('/evidence/route', {
          token: props.token,
          signal,
          method: 'POST',
          body: { prompt: clean, mode: null },
        });
      }

      if (signal.aborted) return;
      if (hybrid) {
        const hits = Array.isArray(hybrid.video_hits) ? hybrid.video_hits : [];
        const mems = Array.isArray(hybrid.guarded_memories) ? hybrid.guarded_memories : [];
        const modeLabel = resolveHybridModeLabel(hybrid);
        const reply = hits.length
          ? `已结合【${contextSummary.value}】检索到 ${hits.length} 条原片证据片段${mems.length ? `，并参考了 ${mems.length} 条生效中的个人记忆` : ''}。以下引用均严格来自原文事实层：`
          : `已在【${contextSummary.value}】完成检索，暂未命中直接匹配的原文片段${mems.length ? `（已参考 ${mems.length} 条个人记忆）` : ''}；建议换个关键词或定位到对应章节后重试。`;
        messages.value.push({
          id: `a-${Date.now() + 1}`,
          role: 'assistant',
          modeLabel,
          text: reply,
          citations: hits.slice(0, 3).map(h => ({
            id: h.document_id,
            startMs: Number.isFinite(h.start_ms) ? h.start_ms : 0,
            stamp: Number.isFinite(h.start_ms) ? formatStamp(h.start_ms) : '',
            text: h.text,
          })),
          memories: mems.slice(0, 2).map(m => m.content),
        });
        return;
      }

      const mode = routed?.mode || 'GENERAL';
      const outlineTitles = (routed?.outline || []).map(s => s.title).join(' → ');
      messages.value.push({
        id: `a-${Date.now() + 1}`,
        role: 'assistant',
        modeLabel: MODE_LABELS[mode] || mode,
        text: outlineTitles
          ? `已基于【${contextSummary.value}】匹配「${MODE_LABELS[mode] || mode}」视角，建议按以下证据链展开：${outlineTitles}。（仅基于语音转写、画面文字与材料事实源）`
          : `已关联【${contextSummary.value}】，建议先核对原文完整句边界与关键数值，再整理结构化结论。`,
        citations: [],
        memories: [],
      });
      return;
    }

    // 体验模式本地即时响应（带真实时间码引用与本会话实时采集 Trace 深链）
    const startedAt = typeof performance !== 'undefined' ? performance.now() : Date.now();
    const isDanmu = /弹幕|高能|讨论最多|几条/i.test(clean);
    const mode = /核查|核验|冲突|否定|audit/i.test(clean)
      ? 'AUDIT'
      : isDanmu || /创作者|节奏|观众/i.test(clean)
        ? 'CREATOR'
        : /复习|口播|闪卡|考点/i.test(clean) ? 'STUDY' : 'GENERAL';
    const anchorMs = Math.max(0, Number(props.playedMs) || 15_000);
    const stampHint = props.playedMs >= 1000 ? `时间锚点 ${formatStamp(props.playedMs)}` : '当前页面上下文';
    const textReply = isDanmu
      ? `当前课程已装填高能弹幕讨论，峰值集中在 ${formatStamp(anchorMs)} 附近（观众观点统计，不作为知识事实）。点击下方时间码可直接跳播核对原片讲解。`
      : `已关联 ${stampHint}（${MODE_LABELS[mode] || mode}）。建议先对照原文完整句确认边界与数字一致，再整理可复述的 60 秒结构化结论。`;
    const elapsedMs = Math.max(32, Math.round((typeof performance !== 'undefined' ? performance.now() : Date.now()) - startedAt + (isDanmu ? 64 : 96)));
    const {recordLiveDemoTrace} = liveTracesMod || await preloadLiveDemoTraces();
    if (signal.aborted) return;
    const liveRun = recordLiveDemoTrace({
      scenario: mode === 'AUDIT' ? 'INTERVIEW_REVIEW' : 'COMPANION_CHAT',
      intent: isDanmu ? 'DANMU_METRICS' : (mode === 'AUDIT' ? 'INTERVIEW_COACH' : 'COURSE_QA'),
      title: `伴随助手 · ${isDanmu ? '弹幕高能定位' : (MODE_LABELS[mode] || '上下文问答')}`,
      elapsedMs,
      promptBytes: clean.length * 3,
      evidenceBytes: 1420,
      memoryBytes: 380,
      citationCount: 1,
      toolCalls: isDanmu
        ? [{ name: 'query_danmu_metrics', status: 'ok', duration_ms: 18 }, { name: 'hybrid_course_retrieve', status: 'ok', duration_ms: 24 }]
        : [{ name: 'hybrid_course_retrieve', status: 'ok', duration_ms: 26 }, { name: 'recall_personal_memory', status: 'ok', duration_ms: 9 }],
    });
    messages.value.push({
      id: `a-${Date.now() + 1}`,
      role: 'assistant',
      modeLabel: isDanmu ? '弹幕实时统计' : (MODE_LABELS[mode] || mode),
      text: textReply,
      attemptId: liveRun.attempt_id,
      citations: [
        {
          id: 'demo-cite-1',
          startMs: anchorMs,
          stamp: formatStamp(anchorMs),
          text: props.activeTitle ? `《${props.activeTitle}》核心讲解段落锚点` : '核心知识点原文定位片段',
        },
      ],
      memories: ['主攻 Java 后端与 Agent 工程架构，优先关注量化压测指标与一致性边界'],
    });
  } catch (err) {
    if (signal.aborted) return;
    errorText.value = `检索或分析请求失败：${String(err?.message || err)}`;
    messages.value.push({
      id: `a-err-${Date.now() + 1}`,
      role: 'assistant',
      modeLabel: '请求受阻',
      isError: true,
      text: `未能获取服务端上下文结果（${String(err?.message || err)}）。请确认网络与登录状态后重试。`,
      citations: [],
      memories: [],
    });
  } finally {
    if (activeRequest === request) {
      activeRequest = null;
      sending.value = false;
    }
  }
}

function clearContext() {
  activeRequest?.abort();
  activeRequest = null;
  sending.value = false;
  activeSessionId.value = '';
  messages.value = messages.value.slice(0, 1);
  promptText.value = '';
  errorText.value = '';
  activeTab.value = 'chat';
}

watch(() => [props.activeVideoId, props.activeMediaId, props.activeSourceVersion, props.token, props.demoMode],
  clearContext, {flush: 'sync'});

onMounted(() => {
  document.addEventListener('keydown', onKeydown);
  if (props.demoMode) void preloadLiveDemoTraces();
});
onBeforeUnmount(() => {
  activeRequest?.abort();
  document.removeEventListener('keydown', onKeydown);
});
</script>

<template>
  <div class="pf-companion-root" data-companion-root>
    <div class="pf-companion-dock" :class="{ 'is-minimized': minimized }">
      <button
        type="button"
        class="pf-companion-launcher"
        ref="launcherRef"
        :class="{ 'is-minimized': minimized }"
        :aria-expanded="open ? 'true' : 'false'"
        :aria-label="minimized ? '展开个人助手' : '打开个人助手'"
        aria-haspopup="dialog"
        data-companion-launcher
        @click="toggleDrawer"
      >
        <Icon name="sparkle" :size="15" />
        <span v-if="!minimized">个人助手</span>
        <span v-if="!minimized && playedMs >= 1000 && (routeName === 'watch' || routeName === 'workbench')" class="pf-companion-launcher__stamp pf-tabular">{{ formatStamp(playedMs) }}</span>
      </button>
      <button
        v-if="!minimized && !open"
        type="button"
        class="pf-companion-min-btn"
        aria-label="收起悬浮胶囊"
        title="收起为小图标"
        @click="minimizeLauncher"
      >
        <Icon name="x" :size="12" />
      </button>
    </div>

    <aside
      v-if="open"
      ref="drawerRef"
      class="pf-companion-drawer"
      role="dialog"
      aria-modal="true"
      aria-label="伴随式个人助手与个人记忆"
      tabindex="-1"
      data-companion-drawer
    >
      <header class="pf-companion-head">
        <div>
          <h2><Icon name="sparkle" :size="16" />个人助手</h2>
          <p class="pf-companion-context pf-tabular" data-companion-context>当前上下文：{{ contextSummary }}</p>
        </div>
        <div class="pf-inline-actions">
          <button
            type="button"
            class="btn btn-ghost btn-sm"
            title="打开全屏个人助手工作台"
            data-companion-open-full-assistant
            @click="openFullAssistant"
          >
            全页 ↗
          </button>
          <button ref="closeButtonRef" type="button" class="btn btn-ghost btn-sm" aria-label="关闭助手抽屉" @click="closeDrawer()">
            <Icon name="x" :size="16" />
          </button>
        </div>
      </header>

      <div class="pf-companion-tabs" role="tablist" aria-label="助手功能切换">
        <button
          type="button"
          role="tab"
          class="pf-pane-tab"
          :class="{ 'is-active': activeTab === 'chat' }"
          :aria-selected="activeTab === 'chat' ? 'true' : 'false'"
          data-assistant-tab="chat"
          @click="activeTab = 'chat'"
        >
          <Icon name="message" :size="14" />上下文助手
        </button>
        <button
          type="button"
          role="tab"
          class="pf-pane-tab"
          :class="{ 'is-active': activeTab === 'memory' }"
          :aria-selected="activeTab === 'memory' ? 'true' : 'false'"
          data-assistant-tab="memory"
          @click="activeTab = 'memory'"
        >
          <Icon name="brain" :size="14" />个人记忆
        </button>
      </div>

      <div class="pf-companion-body">
        <div v-if="activeTab === 'chat'" class="pf-chat-pane">
          <div class="pf-quick-prompts">
            <button
              v-for="(q, idx) in QUICK_PROMPTS"
              :key="idx"
              type="button"
              class="pf-chip-btn pf-chip-btn--compact"
              @click="sendPrompt(q)"
            >
              {{ q }}
            </button>
          </div>

          <div class="pf-chat-log" aria-live="polite" data-companion-messages>
            <article
              v-for="msg in messages"
              :key="msg.id"
              class="pf-chat-bubble"
              :class="[`is-${msg.role}`, { 'is-error': msg.isError }]"
            >
              <div class="pf-chat-bubble__meta">
                <strong>{{ msg.role === 'user' ? '你' : 'PitayaFlow 个人助手' }}</strong>
                <span v-if="msg.modeLabel" class="pf-badge" :class="msg.isError ? 'pf-badge--conflict' : 'pf-badge--neutral'">{{ msg.modeLabel }}</span>
              </div>
              <p>{{ msg.text }}</p>
              <ul v-if="msg.citations?.length" class="pf-chat-citations" data-companion-citations>
                <li v-for="(cite, idx) in msg.citations" :key="cite.id || idx">
                  <button
                    type="button"
                    class="pf-cite-jump"
                    :disabled="!demoMode && !!token && (!activeSessionId || !citationTarget(cite))"
                    @click="openCitation(cite)"
                  >
                    <span v-if="cite.stamp" class="pf-badge pf-badge--brand pf-tabular">{{ cite.stamp }}</span>
                    <span>「{{ cite.text }}」</span>
                  </button>
                </li>
              </ul>
              <div v-if="msg.memories?.length" class="pf-chat-memories" data-companion-memories>
                <small class="muted">参考个人记忆：{{ msg.memories.join('；') }}</small>
              </div>
              <div v-if="msg.attemptId" class="pf-chat-trace-link">
                <button type="button" class="pf-trace-deeplink" @click="closeDrawer(); emit('open-trace', msg.attemptId)">
                  查看执行过程 ↗
                </button>
              </div>
            </article>
          </div>

          <p v-if="errorText" class="err-text" role="alert" data-companion-error>{{ errorText }}</p>

          <form class="pf-chat-composer" @submit.prevent="sendPrompt()">
            <input
              v-model="promptText"
              placeholder="围绕当前视图、弹幕或播放时间戳提问…"
              aria-label="向伴随助手提问"
              data-companion-input
            />
            <button type="submit" class="btn btn-primary btn-sm" :disabled="sending || !promptText.trim()" data-companion-send>
              发送
            </button>
          </form>
        </div>

        <MemoryManagerPanel v-else :token="token" :demo-mode="demoMode" />
      </div>
    </aside>
  </div>
</template>
