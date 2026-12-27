<script setup>
import {computed, onMounted, ref, watch} from 'vue';
import Icon from '../../Icon.vue';
import MemoryManagerPanel from './MemoryManagerPanel.vue';
import {formatDateTime, formatStamp} from '../../lib/format.js';
import {apiJson} from '../shared/apiClient.js';

const props = defineProps({
  token: { type: String, default: '' },
  demoMode: { type: Boolean, default: false },
  initialVideoId: { type: String, default: '' },
  initialVideoTitle: { type: String, default: '' },
  initialMediaId: { type: String, default: '' },
});

const emit = defineEmits(['open-trace', 'open-video', 'open-workbench', 'back-home']);

const sessions = ref([]);
const activeSessionId = ref('');
const messages = ref([]);
const promptText = ref('');
const sending = ref(false);
const loadingSessions = ref(false);
const errorText = ref('');
const showMemoryPanel = ref(false);
const boundVideoId = ref(props.initialVideoId || '');
const boundMediaId = ref(props.initialMediaId || '');
const demoVideos = ref([]);

const INTENT_LABELS = {
  DANMU_METRICS: '弹幕统计',
  MEMORY_RECALL: '记忆召回',
  FOLLOWUP_REUSE: '复用上轮结论',
  COURSE_QA: '公开课问答',
  INTERVIEW_COACH: '面试复盘教练',
  GENERAL: '综合问答',
};

const STARTER_CHIPS = [
  { icon: 'message', label: '查公开课弹幕与高能区', prompt: '这个视频弹幕有多少条，哪一段讨论最多？' },
  { icon: 'target', label: '定位面试复盘缺口', prompt: '结合我的复盘记录，总结高频薄弱点与 60 秒改写思路' },
  { icon: 'layers', label: '对比缓存三防方案', prompt: '对比缓存击穿 SingleFlight、404 空值哨兵与 TTL 抖动各自防什么' },
  { icon: 'brain', label: '查看我的个人记忆', prompt: '你记得我什么学习目标和偏好？' },
];

const activeVideoMeta = computed(() =>
  demoVideos.value.find(v => v.video_id === boundVideoId.value) || null,
);

let demoCache = null;
async function loadDemoPack() {
  demoCache ||= import('../demo/demoData.js').then(mod => mod.createDemoState());
  return demoCache;
}

async function initSessions() {
  loadingSessions.value = true;
  errorText.value = '';
  try {
    if (props.demoMode || !props.token) {
      const pack = await loadDemoPack();
      demoVideos.value = pack.videos || [];
      if (!boundVideoId.value && demoVideos.value.length) {
        boundVideoId.value = demoVideos.value[0].video_id;
      }
      const preset = pack.assistantThreads || [];
      sessions.value = preset.map(t => ({
        session_id: t.session_id,
        title: t.title,
        video_id: t.video_id || null,
        message_count: (t.messages || []).length,
        last_attempt_id: t.last_attempt_id || null,
        updated_at: t.updated_at || new Date().toISOString(),
        _messages: t.messages || [],
      }));
      if (sessions.value.length && !activeSessionId.value) {
        selectSession(sessions.value[0].session_id);
      }
      return;
    }
    const res = await apiJson('/companion/sessions', { token: props.token });
    sessions.value = Array.isArray(res?.items) ? res.items : [];
    if (sessions.value.length && !activeSessionId.value) {
      await selectSession(sessions.value[0].session_id);
    }
  } catch (err) {
    errorText.value = String(err?.message || err);
  } finally {
    loadingSessions.value = false;
  }
}

async function selectSession(sid) {
  activeSessionId.value = sid;
  errorText.value = '';
  if (props.demoMode || !props.token) {
    const found = sessions.value.find(s => s.session_id === sid);
    messages.value = found ? [...(found._messages || [])] : [];
    if (found?.video_id) boundVideoId.value = found.video_id;
    return;
  }
  try {
    const res = await apiJson(`/companion/sessions/${encodeURIComponent(sid)}`, { token: props.token });
    messages.value = Array.isArray(res?.messages) ? res.messages : [];
    if (res?.video_id) boundVideoId.value = res.video_id;
    if (res?.media_id) boundMediaId.value = res.media_id;
  } catch (err) {
    errorText.value = String(err?.message || err);
  }
}

function startNewSession() {
  activeSessionId.value = '';
  messages.value = [];
  errorText.value = '';
}

async function removeSession(sid) {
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

async function sendPrompt(raw = promptText.value) {
  const clean = String(raw || '').trim();
  if (!clean || sending.value) return;
  errorText.value = '';
  promptText.value = '';
  const userMsg = {
    id: `u-${Date.now()}`,
    role: 'user',
    content: clean,
    created_at: new Date().toISOString(),
  };
  messages.value = [...messages.value, userMsg];
  sending.value = true;
  try {
    if (!props.demoMode && props.token) {
      const history = messages.value.slice(-7, -1).map(m => ({ role: m.role, content: m.content }));
      const res = await apiJson('/companion/chat', {
        token: props.token,
        method: 'POST',
        body: {
          message: clean,
          video_id: boundVideoId.value || null,
          source_version: boundVideoId.value ? 1 : null,
          media_id: boundMediaId.value || null,
          played_ms: 0,
          history,
          session_id: activeSessionId.value || null,
          persist: true,
        },
      });
      if (res?.session_id && res.session_id !== activeSessionId.value) {
        activeSessionId.value = res.session_id;
        void initSessions();
      }
      messages.value = [...messages.value, {
        id: `a-${Date.now() + 1}`,
        role: 'assistant',
        content: String(res?.reply || ''),
        intent: res?.intent || 'GENERAL',
        generation_mode: res?.generation_mode || 'EVIDENCE_GROUNDED_FALLBACK',
        retrieval_mode: res?.retrieval_mode || 'NONE',
        followup_reused: Boolean(res?.followup_reused),
        attempt_id: res?.attempt_id || null,
        citations: Array.isArray(res?.citations) ? res.citations : [],
        tool_calls: Array.isArray(res?.tool_calls) ? res.tool_calls : [],
        created_at: new Date().toISOString(),
      }];
      return;
    }

    // Demo deterministic rich replay
    const pack = await loadDemoPack();
    const vid = activeVideoMeta.value || pack.videos?.[0];
    const isDanmu = /弹幕|高能|讨论最多|几条/i.test(clean);
    const isMem = /记得|记忆|偏好|目标/i.test(clean);
    const isReuse = messages.value.length > 2 && /刚才|总结|几条/i.test(clean);
    let intent = 'COURSE_QA';
    let reply = '';
    let cites = [];
    let tools = [];
    let attemptId = pack.traces?.[2]?.attempt_id || pack.traces?.[0]?.attempt_id || 'demo-trace-companion-03';
    if (isReuse) {
      intent = 'FOLLOWUP_REUSE';
      const prev = [...messages.value].reverse().find(m => m.role === 'assistant');
      reply = `已复用上一轮已核验结论（零重复查询）：${prev ? prev.content.slice(0, 140) : '已确认前序指标与引用。'}`;
      tools = [{ name: 'reuse_verified_turn', status: 'ok', duration_ms: 1, summary: '复用上一轮已校验上下文与引用' }];
    } else if (isMem) {
      intent = 'MEMORY_RECALL';
      const activeMems = (pack.memories || []).filter(m => m.status === 'ACTIVE');
      reply = `当前生效的个人记忆共 ${activeMems.length} 条：${activeMems.slice(0, 3).map((m, i) => `（${i + 1}）${m.content}`).join('；')}。所有记忆均经宿主版本复核，模型无写/删权限。`;
      tools = [{ name: 'recall_personal_memory', status: 'ok', duration_ms: 4, summary: `召回 ${activeMems.length} 条生效记忆` }];
    } else if (isDanmu && vid) {
      intent = 'DANMU_METRICS';
      const dm = vid.danmaku || [];
      reply = `课程《${vid.title}》当前累计装填弹幕 ${vid.danmu_count || dm.length} 条（演示统计，属于观众观点而非权威知识事实）。讨论最密集的高能区集中在 00:15–00:45 附近，观众集中围绕核心边界与实战压测数据展开追问。`;
      cites = (vid.chapters || []).slice(0, 2).map((ch, idx) => ({
        id: `ch-${idx + 1}`,
        start_ms: ch.start_ms || 0,
        text: ch.summary || ch.title,
        source: 'COURSE_SEGMENT',
      }));
      tools = [
        { name: 'query_danmu_metrics', status: 'ok', duration_ms: 14, summary: `统计弹幕 ${vid.danmu_count || dm.length} 条（观众观点）` },
        { name: 'hybrid_course_retrieve', status: 'ok', duration_ms: 21, summary: `对照检索 ${cites.length} 条课程权威原文` },
      ];
    } else {
      intent = /面试|复盘|缺口|口播/i.test(clean) ? 'INTERVIEW_COACH' : 'COURSE_QA';
      attemptId = intent === 'INTERVIEW_COACH'
        ? (pack.traces?.[0]?.attempt_id || 'demo-trace-review-01')
        : (pack.traces?.[1]?.attempt_id || 'demo-trace-videoqa-02');
      const chapters = vid?.chapters || [];
      cites = chapters.slice(0, 2).map((ch, idx) => ({
        id: `seg-${idx + 1}`,
        start_ms: ch.start_ms || 0,
        text: ch.summary || ch.title,
        source: 'COURSE_SEGMENT',
      }));
      reply = `已围绕「${clean.slice(0, 28)}」检索《${vid?.title || '精选课程'}》并结合你的生效个人记忆整理要点：建议先锚定时间码原文确认完整句边界，再按「问题现象 → 根因定位 → 量化提升」三步口述作答。`;
      tools = [
        { name: 'hybrid_course_retrieve', status: 'ok', duration_ms: 24, summary: `BM25 + RRF 命中 ${cites.length} 条原文片段` },
        { name: 'recall_personal_memory', status: 'ok', duration_ms: 5, summary: '按 owner_id 复核个人学习目标' },
      ];
    }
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
      created_at: new Date().toISOString(),
    };
    messages.value = [...messages.value, assistantMsg];

    if (!activeSessionId.value) {
      const sid = `demo-sess-${Date.now()}`;
      activeSessionId.value = sid;
      sessions.value = [{
        session_id: sid,
        title: clean.length > 26 ? `${clean.slice(0, 26)}…` : clean,
        video_id: boundVideoId.value || null,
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
    errorText.value = String(err?.message || err);
  } finally {
    sending.value = false;
  }
}

watch(() => props.initialVideoId, v => { if (v) boundVideoId.value = v; });
onMounted(() => { void initSessions(); });
</script>

<template>
  <section class="pf-assistant-studio" aria-label="个人助手工作台" data-assistant-studio>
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

      <div class="pf-assistant-rail__head">
        <span>最近对话</span>
        <span class="pf-tabular">{{ sessions.length }}</span>
      </div>

      <p v-if="!sessions.length && !loadingSessions" class="muted pf-assistant-empty-hint">
        聊过的内容会留在这里，随时回来继续。
      </p>

      <ul v-else class="pf-session-list" data-assistant-sessions>
        <li v-for="sess in sessions" :key="sess.session_id" class="pf-session-item">
          <button
            type="button"
            class="pf-session-btn"
            :class="{ 'is-active': activeSessionId === sess.session_id }"
            :data-assistant-session="sess.session_id"
            @click="selectSession(sess.session_id)"
          >
            <strong>{{ sess.title }}</strong>
            <small class="pf-tabular">{{ sess.message_count }} 条 · {{ formatDateTime(sess.updated_at).slice(5, 16) }}</small>
          </button>
          <button
            type="button"
            class="pf-session-del"
            aria-label="删除此会话"
            title="删除会话"
            @click.stop="removeSession(sess.session_id)"
          >
            ×
          </button>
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
        <div v-else class="pf-assistant-thread" aria-live="polite" data-assistant-thread>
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
            <p class="pf-assistant-msg__body">{{ msg.content }}</p>

            <ul v-if="msg.citations?.length" class="pf-assistant-cites">
              <li v-for="(c, idx) in msg.citations" :key="c.id || idx">
                <button
                  type="button"
                  class="pf-cite-jump"
                  @click="emit('open-video', { videoId: boundVideoId, startMs: c.start_ms || 0 })"
                >
                  <span class="pf-badge pf-badge--accent pf-tabular">{{ formatStamp(c.start_ms || 0) }}</span>
                  <span>「{{ c.text }}」</span>
                </button>
              </li>
            </ul>

            <div v-if="msg.role === 'assistant' && (msg.tool_calls?.length || msg.attempt_id)" class="pf-assistant-trace-bar">
              <span v-for="(tc, idx) in (msg.tool_calls || [])" :key="idx" class="pf-tool-pill pf-tabular">
                ✓ {{ tc.name }} ({{ tc.duration_ms }}ms)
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
          </article>
        </div>

        <p v-if="errorText" class="message alert-error" role="alert">{{ errorText }}</p>

        <form class="pf-assistant-composer" @submit.prevent="sendPrompt()">
          <textarea
            v-model="promptText"
            rows="2"
            placeholder="选择示例，或输入「这个视频弹幕有多少条」「面试缺口怎么改」「对比缓存三防」…"
            aria-label="向个人助手提问"
            data-assistant-composer-input
            @keydown.enter.exact.prevent="sendPrompt()"
          ></textarea>
          <div class="pf-assistant-composer__foot">
            <div class="pf-assistant-ctx-meta">
              <span class="pf-badge pf-badge--neutral">
                {{ activeVideoMeta ? `上下文：${activeVideoMeta.title.slice(0, 18)}…` : (initialVideoTitle || '全局知识与个人记忆') }}
              </span>
              <span class="muted">按 Enter 发送 · 证据锚定零编造</span>
            </div>
            <button type="submit" class="btn btn-primary btn-sm" :disabled="sending || !promptText.trim()" data-assistant-composer-send>
              <Icon name="send" :size="14" />发送
            </button>
          </div>
        </form>
      </template>
    </div>
  </section>
</template>
