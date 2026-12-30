/*
 * PitayaFlow Chrome MV3 侧边栏主逻辑：
 * - 明暗双主题同步（持久化到 chrome.storage.local）；
 * - 服务端地址与 Bearer Token 登录（POST /api/v1/login）；
 * - 用户按需抓取当前标签页视频链接并提交私有导入（POST /api/v1/imports/url）；
 * - 活跃任务恢复（GET /api/v1/tasks/active）与转写 SSE 实时流订阅（错峰重连 + 断网暂停）；
 * - 时间戳摘要展示，点击通过 chrome.tabs.update 精准回跳原播放页对应秒数。
 */
import {
  buildTimestampUrl,
  formatSeconds,
  normalizeServerOrigin,
  parseVideoUrl,
} from './lib/url-parser.js';
import { connectSseStream, isOnline } from './lib/sse-client.js';
import { createStreamLifecycle } from './lib/stream-lifecycle.js';
import { buildLearningCardPayload, extractTimedCitations, formatCourseNoteSummary } from './lib/study-client.js';
import { deleteNote, enqueueOfflineCard, flushOfflineCards, listNotes, normalizePageUrl, readVideoContext, saveNote, seekVideoInTab } from './lib/video-companion.js';
import { clearExtensionTokens, loadExtensionState, saveExtensionState } from './lib/token-storage.js';

const DEFAULT_SERVER_ORIGIN = 'http://127.0.0.1:18080';

const state = {
  serverOrigin: DEFAULT_SERVER_ORIGIN,
  token: '',
  rememberToken: false,
  username: '',
  userId: '',
  theme: 'light',
  activeTabId: null,
  capturedUrl: '',
  capturedParsed: null,
  importEnabled: false,
  importBusy: false,
  tasks: [],
  pollTimerId: null,
  recommendedPollMs: 15_000,
  summarySourceUrl: '',
  summaryItems: [],
  sseAbort: null,
  sseJobKey: '',
  sseConfig: null,
  courseNotes: null,
  videoContext: null,
  frozenNoteTime: null,
  companionNotes: [],
};

const els = {
  networkBadge: document.getElementById('network-badge'),
  themeToggle: document.getElementById('theme-toggle'),
  statusBanner: document.getElementById('status-banner'),
  authState: document.getElementById('auth-state'),
  serverOrigin: document.getElementById('server-origin'),
  loginForm: document.getElementById('login-form'),
  loginUsername: document.getElementById('login-username'),
  loginPassword: document.getElementById('login-password'),
  loginBtn: document.getElementById('login-btn'),
  logoutBtn: document.getElementById('logout-btn'),
  tokenInput: document.getElementById('token-input'),
  rememberToken: document.getElementById('remember-token'),
  saveTokenBtn: document.getElementById('save-token-btn'),
  providerBadge: document.getElementById('provider-badge'),
  captureTabBtn: document.getElementById('capture-tab-btn'),
  submitImportBtn: document.getElementById('submit-import-btn'),
  importConfirmed: document.getElementById('private-study-confirmed'),
  importAvailability: document.getElementById('import-availability'),
  videoUrlInput: document.getElementById('video-url-input'),
  videoTitleInput: document.getElementById('video-title-input'),
  normalizedPreview: document.getElementById('normalized-preview'),
  sseBadge: document.getElementById('sse-badge'),
  refreshTasksBtn: document.getElementById('refresh-tasks-btn'),
  tasksEmpty: document.getElementById('tasks-empty'),
  tasksList: document.getElementById('tasks-list'),
  summaryCount: document.getElementById('summary-count'),
  summaryEmpty: document.getElementById('summary-empty'),
  summaryList: document.getElementById('summary-list'),
  studyVideoId: document.getElementById('study-video-id'),
  loadNotesBtn: document.getElementById('load-notes-btn'),
  generateNotesBtn: document.getElementById('generate-notes-btn'),
  courseSelect: document.getElementById('course-select'),
  companionRefreshBtn: document.getElementById('companion-refresh-btn'),
  companionNoteText: document.getElementById('companion-note-text'),
  companionSaveBtn: document.getElementById('companion-save-btn'),
  companionState: document.getElementById('companion-state'),
  companionList: document.getElementById('companion-list'),
  studyState: document.getElementById('study-state'),
  studySummary: document.getElementById('study-summary'),
  studyCitations: document.getElementById('study-citations'),
};

const panelLifecycle = createStreamLifecycle({
  onAbort: () => {
    stopSseStream({preserve: true});
    stopTaskPolling();
  },
  onResume: () => {
    if (state.token) {
      void refreshActiveTasks({silent: true});
      if (state.sseConfig && !state.sseAbort) startTranscriptSse(...state.sseConfig);
    }
  },
});
const panelChannel = typeof BroadcastChannel !== 'undefined'
  ? new BroadcastChannel('pitayaflow-extension-streams')
  : null;
const panelSourceId = Math.random().toString(36).slice(2);
panelChannel?.addEventListener?.('message', event => {
  if (event?.data?.source === panelSourceId || event?.data?.type !== 'extension-stream-resume') return;
  setTimeout(() => panelLifecycle.start(), Math.round(Math.random() * 250));
});

async function ensureServerOriginPermission(origin) {
  const parsed = new URL(origin);
  if (['localhost', '127.0.0.1', '::1'].includes(parsed.hostname)) return true;
  if (!globalThis.chrome?.permissions?.request) return true;
  const granted = await chrome.permissions.request({origins: [parsed.origin + '/*']});
  if (!granted) throw new Error('未获得远程服务权限，请允许扩展访问该服务端地址后重试。');
  return true;
}

async function loadPersistedState() {
  return loadExtensionState();
}

async function savePersistedState() {
  await saveExtensionState({
    serverOrigin: state.serverOrigin,
    token: state.token,
    rememberToken: state.rememberToken,
    username: state.username,
    userId: state.userId,
    theme: state.theme,
  });
}

function showBanner(message, tone = 'ok') {
  if (!message) {
    els.statusBanner.hidden = true;
    els.statusBanner.textContent = '';
    return;
  }
  els.statusBanner.hidden = false;
  els.statusBanner.className = `pf-banner pf-banner-${tone}`;
  els.statusBanner.textContent = message;
}

function applyTheme(theme) {
  const resolved = theme === 'system'
    ? (window.matchMedia?.('(prefers-color-scheme: dark)')?.matches ? 'dark' : 'light')
    : (theme === 'dark' ? 'dark' : 'light');
  state.theme = theme === 'system' ? 'system' : resolved;
  document.documentElement.setAttribute('data-theme', resolved);
  els.themeToggle.textContent = resolved === 'dark' ? '浅色' : '深色';
}

function updateNetworkBadge() {
  const online = isOnline();
  els.networkBadge.textContent = online ? '在线' : '离线暂停';
  els.networkBadge.className = `pf-pill ${online ? 'pf-pill-ok' : 'pf-pill-warn'}`;
}

function updateAuthUi() {
  const loggedIn = Boolean(state.token);
  els.authState.textContent = loggedIn ? (state.username ? `已登录 · ${state.username}` : 'Token 已连接') : '未登录';
  els.authState.className = `pf-pill ${loggedIn ? 'pf-pill-ok' : 'pf-pill-muted'}`;
  els.logoutBtn.hidden = !loggedIn;
  const authCard = document.getElementById('auth-card');
  if (authCard) authCard.open = !loggedIn;
  state.importEnabled = false;
  els.importConfirmed.checked = false;
  els.importAvailability.textContent = loggedIn ? '正在检查导入服务…' : '请先登录以检查导入服务。';
  updateSubmitAvailability();
  if (loggedIn) void refreshImportCapability();
}

async function refreshImportCapability() {
  const { token, serverOrigin } = state;
  try {
    const capability = await apiRequest('/api/v1/imports/url/capabilities');
    if (token !== state.token || serverOrigin !== state.serverOrigin) return;
    state.importEnabled = capability?.enabled === true;
    els.importAvailability.textContent = state.importEnabled ? '' : '当前服务未配置隔离抓取器，无法提交链接导入。';
  } catch {
    if (token !== state.token || serverOrigin !== state.serverOrigin) return;
    state.importEnabled = false;
    els.importAvailability.textContent = '无法确认导入服务是否可用，暂时无法提交。';
  }
  updateSubmitAvailability();
}

function updateSubmitAvailability() {
  els.importConfirmed.disabled = !state.importEnabled || state.importBusy;
  els.submitImportBtn.disabled = !(state.token && state.importEnabled && !state.importBusy
    && state.capturedParsed?.ok && els.importConfirmed.checked);
}

async function apiRequest(path, { method = 'GET', body = null, requireAuth = true } = {}) {
  const originCheck = normalizeServerOrigin(els.serverOrigin.value || state.serverOrigin);
  if (!originCheck.ok) {
    throw new Error(originCheck.reason);
  }
  if (requireAuth && originCheck.origin !== state.serverOrigin) {
    throw new Error('服务端地址已变更，请重新登录。');
  }
  if (!requireAuth && originCheck.origin !== state.serverOrigin) {
    await handleUnauthorized();
    state.serverOrigin = originCheck.origin;
  }
  await ensureServerOriginPermission(originCheck.origin);

  const headers = { Accept: 'application/json' };
  if (body !== null) {
    headers['Content-Type'] = 'application/json';
  }
  if (requireAuth) {
    if (!state.token) {
      const err = new Error('请先登录后再执行该操作');
      err.status = 401;
      throw err;
    }
    headers.Authorization = `Bearer ${state.token}`;
  }

  const response = await fetch(`${state.serverOrigin}${path}`, {
    method,
    headers,
    body: body !== null ? JSON.stringify(body) : undefined,
  });

  const text = await response.text();
  let json = null;
  if (text) {
    try {
      json = JSON.parse(text);
    } catch {
      json = null;
    }
  }

  if (response.status === 401) {
    await handleUnauthorized();
    const err = new Error(json?.message || '登录已失效，请重新登录');
    err.status = 401;
    throw err;
  }

  if (!response.ok) {
    const msg = json?.message || json?.error || `请求失败（HTTP ${response.status}）`;
    const err = new Error(msg);
    err.status = response.status;
    err.code = json?.code || null;
    throw err;
  }
  return json;
}

async function handleUnauthorized() {
  stopSseStream();
  stopTaskPolling();
  state.token = '';
  state.username = '';
  state.userId = '';
  els.tokenInput.value = '';
  await clearExtensionTokens();
  await savePersistedState();
  updateAuthUi();
}

function validateUrlInput(rawUrl) {
  const result = parseVideoUrl(rawUrl);
  state.capturedUrl = rawUrl.trim();
  state.capturedParsed = result;
  els.importConfirmed.checked = false;

  if (!rawUrl.trim()) {
    els.providerBadge.textContent = '未读取';
    els.providerBadge.className = 'pf-pill pf-pill-muted';
    els.normalizedPreview.hidden = true;
  } else if (result.ok) {
    els.providerBadge.textContent = result.videoId
      ? `${result.providerLabel} · ${result.videoId}`
      : result.providerLabel;
    els.providerBadge.className = 'pf-pill pf-pill-brand';
    els.normalizedPreview.hidden = false;
    els.normalizedPreview.textContent = `规范链接：${result.normalizedUrl}`;
    if (!state.summarySourceUrl) {
      state.summarySourceUrl = result.normalizedUrl;
    }
  } else {
    els.providerBadge.textContent = '不支持';
    els.providerBadge.className = 'pf-pill pf-pill-danger';
    els.normalizedPreview.hidden = false;
    els.normalizedPreview.textContent = result.reason;
  }
  updateSubmitAvailability();
}

async function captureActiveTab() {
  showBanner('');
  if (globalThis.chrome?.runtime?.sendMessage) {
    const response = await chrome.runtime.sendMessage({ type: 'PF_GET_ACTIVE_TAB' });
    if (!response) {
      showBanner('无法联系扩展后台，请刷新扩展后重试', 'danger');
      return;
    }
    state.activeTabId = response.tabId ?? null;
    if (response.url) {
      els.videoUrlInput.value = response.url;
      validateUrlInput(response.url);
    }
    if (response.title && !els.videoTitleInput.value.trim()) {
      els.videoTitleInput.value = response.title.slice(0, 120);
    }
    if (response.ok) {
      state.summarySourceUrl = response.parsed.normalizedUrl;
      showBanner(`已读取当前标签页（${response.parsed.providerLabel}）`, 'ok');
    } else {
      showBanner(response.reason || '当前标签页不是受支持的公开学习视频链接', 'warn');
    }
    return;
  }
  showBanner('当前不在 Chrome 扩展运行环境，请手动粘贴受支持的 HTTPS 视频链接', 'warn');
}

async function submitPrivateImport() {
  if (!state.importEnabled || state.importBusy || !els.importConfirmed.checked) return;
  if (!state.capturedParsed?.ok) {
    showBanner('请先读取或填写受支持的 HTTPS 学习视频链接', 'warn');
    return;
  }
  state.importBusy = true;
  updateSubmitAvailability();
  try {
    const title = els.videoTitleInput.value.trim() || undefined;
    const result = await apiRequest('/api/v1/imports/url', {
      method: 'POST',
      body: {
        url: state.capturedParsed.normalizedUrl,
        private_study_confirmed: true,
        title,
      },
    });
    state.summarySourceUrl = result?.normalized_url || state.capturedParsed.normalizedUrl;
    const suffix = result?.reused ? '（复用已有导入任务）' : '（已进入私有队列）';
    showBanner(`提交成功${suffix}：${result?.status || 'QUEUED'}`, 'ok');
    await refreshActiveTasks();
    await loadCourseChoices();
  } catch (err) {
    showBanner(String(err?.message || err), 'danger');
  } finally {
    state.importBusy = false;
    els.importConfirmed.checked = false;
    updateSubmitAvailability();
  }
}

function stopTaskPolling() {
  if (state.pollTimerId !== null) {
    clearTimeout(state.pollTimerId);
    state.pollTimerId = null;
  }
}

function scheduleTaskPolling() {
  stopTaskPolling();
  if (!state.token || !isOnline() || document.visibilityState === 'hidden') return;
  state.pollTimerId = setTimeout(() => {
    void refreshActiveTasks({ silent: true });
  }, state.recommendedPollMs);
}

function statusPillClass(status) {
  const upper = String(status || '').toUpperCase();
  if (upper === 'SUCCEEDED' || upper === 'COMPLETED') return 'pf-pill pf-pill-ok';
  if (upper === 'FAILED' || upper === 'CANCELLED') return 'pf-pill pf-pill-danger';
  if (upper === 'RUNNING' || upper === 'QUEUED') return 'pf-pill pf-pill-warn';
  return 'pf-pill pf-pill-muted';
}

function renderTasks() {
  els.tasksList.replaceChildren();
  if (!state.tasks.length) {
    els.tasksEmpty.hidden = false;
    els.tasksList.hidden = true;
    return;
  }
  els.tasksEmpty.hidden = true;
  els.tasksList.hidden = false;

  for (const task of state.tasks) {
    const li = document.createElement('li');
    li.className = 'pf-task-item';

    const top = document.createElement('div');
    top.className = 'pf-task-top';

    const title = document.createElement('span');
    title.className = 'pf-task-title';
    title.textContent = task.title || task.source_url || `${task.operation || task.kind} · ${task.task_id}`;

    const badge = document.createElement('span');
    badge.className = statusPillClass(task.status);
    badge.textContent = String(task.status || 'UNKNOWN');

    top.append(title, badge);
    li.appendChild(top);

    const meta = document.createElement('div');
    meta.className = 'pf-task-meta';
    const opSpan = document.createElement('span');
    opSpan.textContent = `${task.operation || task.kind || 'TASK'}`;
    meta.appendChild(opSpan);

    const actions = document.createElement('div');
    actions.className = 'pf-row-tight';

    if (task.target_id && task.operation === 'TRANSCRIBE' && (task.status === 'QUEUED' || task.status === 'RUNNING')) {
      const watchBtn = document.createElement('button');
      watchBtn.type = 'button';
      watchBtn.className = 'pf-btn pf-btn-ghost';
      watchBtn.textContent = '实时订阅';
      watchBtn.addEventListener('click', () => {
        startTranscriptSse(task.target_id, task.task_id, task.source_url || state.summarySourceUrl);
      });
      actions.appendChild(watchBtn);
    }

    if (task.target_id && (task.status === 'COMPLETED' || task.status === 'SUCCEEDED')) {
      const loadBtn = document.createElement('button');
      loadBtn.type = 'button';
      loadBtn.className = 'pf-btn pf-btn-ghost';
      loadBtn.textContent = '加载摘要';
      loadBtn.addEventListener('click', () => {
        void loadMediaTranscriptSummary(task.target_id, task.source_url || state.summarySourceUrl);
      });
      actions.appendChild(loadBtn);
    }

    meta.appendChild(actions);
    li.appendChild(meta);
    els.tasksList.appendChild(li);
  }
}

async function refreshActiveTasks({ silent = false } = {}) {
  if (!state.token) {
    state.tasks = [];
    renderTasks();
    return;
  }
  if (!isOnline()) {
    updateNetworkBadge();
    stopTaskPolling();
    return;
  }
  try {
    const snapshot = await apiRequest('/api/v1/tasks/active');
    state.tasks = Array.isArray(snapshot?.tasks) ? snapshot.tasks : [];
    if (Number.isFinite(snapshot?.recommended_poll_ms) && snapshot.recommended_poll_ms >= 3000) {
      state.recommendedPollMs = snapshot.recommended_poll_ms;
    }
    renderTasks();
    scheduleTaskPolling();
  } catch (err) {
    if (!silent) {
      showBanner(String(err?.message || err), 'danger');
    }
    scheduleTaskPolling();
  }
}

function stopSseStream({preserve = false} = {}) {
  if (state.sseAbort) {
    state.sseAbort.abort();
    state.sseAbort = null;
  }
  if (!preserve) { state.sseJobKey = ''; state.sseConfig = null; }
  els.sseBadge.textContent = 'SSE 空闲';
  els.sseBadge.className = 'pf-pill pf-pill-muted';
}

function updateSseBadge(sseState) {
  const labels = {
    connecting: ['SSE 连接中', 'pf-pill-warn'],
    open: ['SSE 实时同步', 'pf-pill-ok'],
    retrying: ['SSE 错峰重连中', 'pf-pill-warn'],
    offline: ['离线已暂停', 'pf-pill-warn'],
    terminal: ['SSE 已完成', 'pf-pill-ok'],
    unauthorized: ['鉴权失效', 'pf-pill-danger'],
    refused: ['SSE 已拒绝', 'pf-pill-danger'],
    stopped: ['SSE 空闲', 'pf-pill-muted'],
  };
  const [text, cls] = labels[sseState] || ['SSE 空闲', 'pf-pill-muted'];
  els.sseBadge.textContent = text;
  els.sseBadge.className = `pf-pill ${cls}`;
}

function startTranscriptSse(mediaId, taskId, sourceUrl) {
  stopSseStream();
  if (sourceUrl) state.summarySourceUrl = sourceUrl;
  const controller = new AbortController();
  state.sseAbort = controller;
  state.sseJobKey = `${mediaId}:${taskId}`;
  state.sseConfig = [mediaId, taskId, sourceUrl];

  void connectSseStream({
    buildUrl: cursor =>
      `${state.serverOrigin}/api/v1/media/${encodeURIComponent(mediaId)}/transcript/jobs/${encodeURIComponent(taskId)}/events?after=${cursor}`,
    getToken: () => state.token,
    signal: controller.signal,
    onState: sseState => updateSseBadge(sseState),
    onEvent: event => {
      const startMs = Number(event?.start_ms ?? event?.payload?.start_ms ?? 0);
      const text = String(event?.payload?.text || '').trim();
      if (!text) return;
      appendSummaryItem({
        seconds: Math.max(0, Math.floor(startMs / 1000)),
        text,
        sourceUrl: state.summarySourceUrl,
      });
    },
    onTerminal: () => {
      void refreshActiveTasks({ silent: true });
      void loadMediaTranscriptSummary(mediaId, state.summarySourceUrl);
    },
    onUnauthorized: () => {
      void handleUnauthorized();
      showBanner('登录已过期，请重新登录', 'danger');
    },
    onError: err => {
      showBanner(`实时流连接波动：${err?.message || err}`, 'warn');
    },
  });
}

async function loadMediaTranscriptSummary(mediaId, sourceUrl) {
  if (sourceUrl) state.summarySourceUrl = sourceUrl;
  try {
    const data = await apiRequest(`/api/v1/media/${encodeURIComponent(mediaId)}/transcript`);
    const segments = Array.isArray(data?.segments) ? data.segments : [];
    state.summaryItems = segments.slice(0, 50).map(seg => ({
      seconds: Math.max(0, Math.floor(Number(seg.start_ms ?? seg.startMs ?? 0) / 1000)),
      text: String(seg.text || '').trim(),
      sourceUrl: state.summarySourceUrl,
    })).filter(item => item.text.length > 0);
    renderSummaryList();
    showBanner(`已加载 ${state.summaryItems.length} 条时间戳摘要`, 'ok');
  } catch (err) {
    showBanner(`加载转写摘要失败：${err?.message || err}`, 'danger');
  }
}

function appendSummaryItem(item) {
  const duplicate = state.summaryItems.some(
    existing => existing.seconds === item.seconds && existing.text === item.text,
  );
  if (duplicate) return;
  state.summaryItems.push(item);
  renderSummaryList();
}

async function jumpToTimestamp(sourceUrl, seconds) {
  const targetBaseUrl = sourceUrl || state.summarySourceUrl || state.capturedParsed?.normalizedUrl || '';
  if (!targetBaseUrl) {
    showBanner('请先读取或选择关联的视频链接再回跳', 'warn');
    return;
  }

  let jumpUrl;
  try {
    jumpUrl = buildTimestampUrl(targetBaseUrl, seconds);
  } catch (err) {
    showBanner(String(err?.message || err), 'danger');
    return;
  }

  if (globalThis.chrome?.tabs?.update && state.activeTabId !== null) {
    try {
      await chrome.tabs.update(state.activeTabId, { url: jumpUrl, active: true });
      showBanner(`已回跳至 ${formatSeconds(seconds)}`, 'ok');
      return;
    } catch {
      // 交由后台路由处理（例如原标签页已关闭时兜底打开）
    }
  }

  if (globalThis.chrome?.runtime?.sendMessage) {
    const response = await chrome.runtime.sendMessage({
      type: 'PF_SEEK_TAB',
      payload: {
        tabId: state.activeTabId,
        url: targetBaseUrl,
        seconds,
      },
    });
    if (response?.ok) {
      state.activeTabId = response.tabId ?? state.activeTabId;
      showBanner(`已回跳至 ${formatSeconds(seconds)}`, 'ok');
    } else {
      showBanner(response?.reason || '时间戳回跳失败', 'danger');
    }
    return;
  }

  window.open(jumpUrl, '_blank', 'noopener,noreferrer');
}

function renderSummaryList() {
  els.summaryList.replaceChildren();
  els.summaryCount.textContent = `${state.summaryItems.length} 条`;
  if (!state.summaryItems.length) {
    els.summaryEmpty.hidden = false;
    els.summaryList.hidden = true;
    return;
  }
  els.summaryEmpty.hidden = true;
  els.summaryList.hidden = false;

  for (const item of state.summaryItems) {
    const li = document.createElement('li');
    li.className = 'pf-summary-item';

    const tsBtn = document.createElement('button');
    tsBtn.type = 'button';
    tsBtn.className = 'pf-ts-btn';
    tsBtn.textContent = formatSeconds(item.seconds);
    tsBtn.title = `跳转到 ${formatSeconds(item.seconds)}`;
    tsBtn.addEventListener('click', () => {
      void jumpToTimestamp(item.sourceUrl, item.seconds);
    });

    const text = document.createElement('p');
    text.className = 'pf-summary-text';
    text.textContent = item.text;

    li.append(tsBtn, text);
    els.summaryList.appendChild(li);
  }
}

function renderCourseNotes() {
  els.studyCitations.replaceChildren();
  const note = state.courseNotes;
  if (!note) {
    els.studyState.textContent = '未读取';
    els.studySummary.textContent = '登录后读取当前账号的私有课程笔记。';
    els.studyCitations.hidden = true;
    return;
  }
  els.studyState.textContent = note.generation_mode === 'MODEL_GENERATED' ? '模型归纳' : '本地抽取';
  els.studySummary.textContent = formatCourseNoteSummary(note);
  const citations = extractTimedCitations(note);
  els.studyCitations.hidden = citations.length === 0;
  for (const citation of citations) {
    const li = document.createElement('li');
    li.className = 'pf-task-item';
    const text = document.createElement('span');
    text.className = 'pf-task-title';
    text.textContent = citation.question + ' · ' + formatSeconds(Math.floor(citation.startMs / 1000));
    const button = document.createElement('button');
    button.type = 'button';
    button.className = 'pf-btn pf-btn-ghost';
    button.textContent = '沉淀学习卡';
    button.addEventListener('click', () => { void saveCourseCard(citation); });
    li.append(text, button);
    els.studyCitations.appendChild(li);
  }
}

function renderCompanionNotes() {
  if (!els.companionList) return;
  els.companionList.replaceChildren();
  const emptyEl = document.getElementById('companion-empty');
  if (emptyEl) emptyEl.hidden = state.companionNotes.length > 0;
  for (const note of state.companionNotes) {
    const item = document.createElement('li');
    const button = document.createElement('button');
    button.type = 'button'; button.className = 'pf-btn pf-btn-ghost';
    button.textContent = formatSeconds(note.seconds);
    button.addEventListener('click', async () => {
      const targetPageUrl = note.pageUrl || state.videoContext?.url || '';
      const active = await chrome.runtime.sendMessage({type: 'PF_GET_ACTIVE_TAB'}).catch(() => null);
      const tabId = active?.tabId ?? state.activeTabId;
      let samePage = false;
      if (active?.url && targetPageUrl) {
        try { samePage = normalizePageUrl(active.url) === normalizePageUrl(targetPageUrl); } catch { samePage = false; }
      }
      if (samePage && tabId !== null && await seekVideoInTab(tabId, note.seconds, {frameId: note.frameId, mediaKind: note.mediaKind})) {
        showBanner(`已定位当前视频至 ${formatSeconds(note.seconds)}`, 'ok');
        return;
      }
      if (targetPageUrl && /^https?:\/\//i.test(targetPageUrl)) {
        if (chrome?.tabs?.create) {
          await chrome.tabs.create({ url: targetPageUrl, active: true }).catch(() => null);
        } else {
          window.open(targetPageUrl, '_blank', 'noopener,noreferrer');
        }
        showBanner(`已打开原视频页面（请定位至 ${formatSeconds(note.seconds)}）`, 'info');
        return;
      }
      showBanner('未能直接定位到对应视频页，请切回视频页后重试', 'warn');
    });
    const text = document.createElement('span'); text.textContent = note.text;
    item.append(button, text);
    if (note.courseId) {
      const sync = document.createElement('button');
      sync.type = 'button'; sync.className = 'pf-btn pf-btn-ghost'; sync.textContent = '沉淀学习卡';
      sync.addEventListener('click', () => {
        void saveCompanionCard(note).catch(err => showBanner(String(err?.message || err), 'danger'));
      });
      item.appendChild(sync);
    }
    const del = document.createElement('button');
    del.type = 'button'; del.className = 'pf-btn pf-btn-ghost'; del.textContent = '删除';
    del.addEventListener('click', async () => {
      const pageUrl = note.pageUrl || state.videoContext?.url;
      if (!pageUrl) return;
      state.companionNotes = await deleteNote(pageUrl, note.createdAt);
      renderCompanionNotes();
      showBanner('已删除伴随笔记', 'ok');
    });
    item.appendChild(del);
    els.companionList.appendChild(item);
  }
}

async function saveCompanionCard(note) {
  if (!state.token || !note?.courseId) throw new Error('请先登录并绑定课程');
  const video = await apiRequest('/api/v1/videos/' + encodeURIComponent(note.courseId));
  const version = Number(video?.source_version || video?.sourceVersion || 0);
  if (!Number.isSafeInteger(version) || version < 1) throw new Error('课程版本不可用');
  const segments = await apiRequest('/api/v1/videos/' + encodeURIComponent(note.courseId) + '/segments?sourceVersion=' + version);
  const rows = Array.isArray(segments) ? segments : [];
  const targetMs = note.seconds * 1000;
  const validRows = rows.filter(row => Number.isSafeInteger(Number(row?.segment_id)));
  const containing = validRows.filter(row => targetMs >= Number(row.start_ms || 0) && targetMs <= Number(row.end_ms || Number(row.start_ms || 0)));
  const nearest = [...(containing.length ? containing : validRows)]
    .sort((a, b) => Math.abs(Number(a.start_ms || 0) - targetMs) - Math.abs(Number(b.start_ms || 0) - targetMs))[0];
  if (!nearest) throw new Error('课程没有可引用的时间段');
  const payload = buildLearningCardPayload({
    videoId: note.courseId, sourceVersion: version,
    citation: {segmentId: Number(nearest.segment_id), startMs: Number(nearest.start_ms || 0)},
    question: state.videoContext?.title || '页面伴随笔记', note: note.text,
  });
  payload.client_card_id = note.client_card_id || ('card-' + Date.now().toString(36));
  payload.courseVersion = note.courseVersion || version;
  await apiRequest('/api/v1/learning-cards', {method: 'POST', body: payload});
  showBanner('已将伴随笔记沉淀为私有学习卡', 'ok');
}

async function refreshVideoCompanion() {
  const active = await chrome.runtime.sendMessage({type: 'PF_GET_ACTIVE_TAB'});
  state.activeTabId = active?.tabId ?? null;
  if (state.activeTabId === null) throw new Error('未检测到当前标签页');
  state.videoContext = await readVideoContext(state.activeTabId);
  if (!state.videoContext.hasMedia && !state.videoContext.hasVideo) throw new Error('当前页面没有 HTML5 video 或 audio');
  state.frozenNoteTime = state.videoContext.currentTime;
  state.companionNotes = await listNotes(state.videoContext.url);
  if (els.companionState) els.companionState.textContent = (state.videoContext.title || '当前页面') + ' · ' + formatSeconds(state.videoContext.currentTime);
  renderCompanionNotes();
}

async function addVideoCompanionNote() {
  const text = els.companionNoteText?.value?.trim();
  if (!text) throw new Error('请先填写学习笔记');
  // Preserve already-captured draft timestamp to avoid +2s/+3s playback drift on save;
  // only read live video context if no timestamp was captured yet for this draft.
  const frozenSeconds = Number.isFinite(state.frozenNoteTime) ? state.frozenNoteTime : null;
  const priorUrl = state.videoContext?.url || '';
  if (!priorUrl || frozenSeconds === null) {
    await refreshVideoCompanion();
  }
  const targetUrl = state.videoContext.url;
  const capturedSeconds = frozenSeconds !== null && priorUrl === targetUrl
    ? frozenSeconds
    : state.videoContext.currentTime;
  const companionCourseSelect = document.getElementById('companion-course-select');
  const boundCourse = companionCourseSelect?.value || els.courseSelect?.value || els.studyVideoId?.value?.trim() || '';
  const note = await saveNote(targetUrl, capturedSeconds, text, boundCourse, state.videoContext);
  state.companionNotes = [...state.companionNotes, note];
  state.frozenNoteTime = null;
  els.companionNoteText.value = '';
  renderCompanionNotes();
}

async function loadCourseChoices() {
  if (!els.courseSelect || !state.token) return;
  try {
    const feed = await apiRequest('/api/v1/community/feed');
    const videos = Array.isArray(feed?.items) ? feed.items : Array.isArray(feed?.videos) ? feed.videos : Array.isArray(feed) ? feed : [];
    els.courseSelect.replaceChildren();
    const placeholder = document.createElement('option');
    placeholder.value = '';
    placeholder.textContent = '手动输入视频 ID';
    els.courseSelect.appendChild(placeholder);
    for (const video of videos.slice(0, 100)) {
      const option = document.createElement('option');
      option.value = String(video.video_id || video.id || '');
      option.textContent = String(video.title || option.value);
      if (option.value) els.courseSelect.appendChild(option);
    }
    const companionSelect = document.getElementById('companion-course-select');
    if (companionSelect) {
      companionSelect.replaceChildren();
      const noneOpt = document.createElement('option');
      noneOpt.value = '';
      noneOpt.textContent = '暂不绑定课程';
      companionSelect.appendChild(noneOpt);
      for (const video of videos.slice(0, 100)) {
        const opt = document.createElement('option');
        opt.value = String(video.video_id || video.id || '');
        opt.textContent = String(video.title || opt.value);
        if (opt.value) companionSelect.appendChild(opt);
      }
    }
  } catch { /* 手动 ID 仍可用 */ }
}

async function loadCourseNotes(generate = false) {
  if (!state.token) {
    showBanner('请先登录后读取课程笔记', 'warn');
    return;
  }
  const videoId = els.studyVideoId.value.trim();
  if (!videoId) {
    showBanner('请填写已授权课程视频 ID', 'warn');
    return;
  }
  try {
    const path = '/api/v1/videos/' + encodeURIComponent(videoId) + '/course-notes';
    const loaded = generate
      ? await apiRequest(path, {method: 'POST', body: {source_version: 0, generation_mode: 'EXTRACTIVE_LOCAL'}})
      : await apiRequest(path);
    if (!generate && loaded && loaded.exists === false) {
      state.courseNotes = null;
      renderCourseNotes();
      showBanner('该视频暂无课程笔记，可点击“生成本地笔记”', 'warn');
      return;
    }
    state.courseNotes = loaded;
    renderCourseNotes();
    showBanner(generate ? '已生成本地课程笔记' : '已读取课程笔记', 'ok');
  } catch (err) {
    showBanner(String(err?.message || err), 'danger');
  }
}

async function saveCourseCard(citation) {
  const videoId = els.studyVideoId.value.trim();
  const payload = buildLearningCardPayload({
    videoId,
    sourceVersion: state.courseNotes?.source_version || 1,
    citation,
  });
  try {
    await apiRequest('/api/v1/learning-cards', {method: 'POST', body: payload});
    showBanner('已沉淀为私有学习卡', 'ok');
  } catch (err) {
    if (!isOnline() || !err?.status) {
      const queued = await enqueueOfflineCard(payload, {serverOrigin: state.serverOrigin, userId: state.userId || state.username}).catch(() => 0);
      showBanner(`当前离线，已加入待同步队列（${queued} 条），恢复联网后自动重试`, 'warn');
      return;
    }
    showBanner(String(err?.message || err), 'danger');
  }
}

async function syncPendingOfflineCards() {
  if (!state.token || !isOnline()) return;
  const res = await flushOfflineCards(payload => apiRequest('/api/v1/learning-cards', { method: 'POST', body: payload }), {serverOrigin: state.serverOrigin, userId: state.userId || state.username}).catch(() => null);
  if (res && res.flushed > 0) {
    showBanner(`已自动补同步 ${res.flushed} 张离线学习卡`, 'ok');
  }
}

async function handleLoginSubmit(event) {
  event.preventDefault();
  const username = els.loginUsername.value.trim();
  const password = els.loginPassword.value;
  if (!username || !password) {
    showBanner('请填写用户名和密码', 'warn');
    return;
  }
  els.loginBtn.disabled = true;
  try {
    const data = await apiRequest('/api/v1/login', {
      method: 'POST',
      body: { username, password },
      requireAuth: false,
    });
    if (!data?.token) {
      throw new Error('登录响应未返回有效 Token');
    }
    state.token = String(data.token);
    state.username = username;
    state.userId = String(data.user_id || data.userId || data.user?.user_id || username);
    state.rememberToken = Boolean(els.rememberToken?.checked);
    els.loginPassword.value = '';
    els.tokenInput.value = state.token;
    await savePersistedState();
    updateAuthUi();
    showBanner('登录成功，正在同步活跃任务', 'ok');
    await refreshActiveTasks();
    await loadCourseChoices();
  } catch (err) {
    showBanner(String(err?.message || err), 'danger');
  } finally {
    els.loginBtn.disabled = false;
  }
}

async function handleSaveToken() {
  const token = els.tokenInput.value.trim();
  if (token.length < 32) {
    showBanner('Token 长度不足，请粘贴服务端签发的完整 Bearer Token', 'warn');
    return;
  }
  const originCheck = normalizeServerOrigin(els.serverOrigin.value);
  if (!originCheck.ok) {
    showBanner(originCheck.reason, 'danger');
    return;
  }
  state.serverOrigin = originCheck.origin;
  state.token = token;
  state.username = '';
  state.userId = String(state.userId || token.slice(0, 16));
  state.rememberToken = Boolean(els.rememberToken?.checked);
  await savePersistedState();
  updateAuthUi();
  showBanner('已保存 Token，正在拉取活跃任务', 'ok');
  await refreshActiveTasks();
  await loadCourseChoices();
}

async function init() {
  const saved = await loadPersistedState();
  state.serverOrigin = saved.serverOrigin || DEFAULT_SERVER_ORIGIN;
  state.token = saved.token || '';
  state.rememberToken = saved.rememberToken === true;
  state.username = saved.username || '';
  state.userId = saved.userId || state.username || (state.token ? state.token.slice(0, 16) : '');
  applyTheme(saved.theme || 'system');

  els.serverOrigin.value = state.serverOrigin;
  if (state.token) {
    els.tokenInput.value = state.token;
  }
  if (els.rememberToken) els.rememberToken.checked = state.rememberToken;

  updateNetworkBadge();
  updateAuthUi();
  renderTasks();
  renderSummaryList();
  renderCourseNotes();

  const tabButtons = document.querySelectorAll('[data-ext-tab]');
  const tabPanels = document.querySelectorAll('[data-ext-panel]');
  function selectExtTab(tabId) {
    for (const btn of tabButtons) {
      const active = btn.getAttribute('data-ext-tab') === tabId;
      btn.classList.toggle('is-active', active);
      btn.setAttribute('aria-selected', active ? 'true' : 'false');
    }
    for (const panel of tabPanels) {
      panel.classList.toggle('is-tab-hidden', panel.getAttribute('data-ext-panel') !== tabId);
    }
  }
  for (const btn of tabButtons) {
    btn.addEventListener('click', () => selectExtTab(btn.getAttribute('data-ext-tab') || 'companion'));
  }
  selectExtTab('companion');

  els.themeToggle.addEventListener('click', () => {
    applyTheme(state.theme === 'dark' ? 'light' : 'dark');
    void savePersistedState();
  });

  els.loginForm.addEventListener('submit', event => {
    void handleLoginSubmit(event);
  });

  els.saveTokenBtn.addEventListener('click', () => {
    void handleSaveToken();
  });

  els.rememberToken?.addEventListener('change', () => {
    state.rememberToken = Boolean(els.rememberToken.checked);
    void savePersistedState();
  });

  els.logoutBtn.addEventListener('click', async () => {
    if (state.token) {
      try { await apiRequest('/api/v1/auth/logout', { method: 'POST' }); } catch { /* local cleanup still wins */ }
    }
    await handleUnauthorized();
    state.tasks = [];
    renderTasks();
    showBanner('已退出登录并清除本地会话凭据', 'ok');
  });

  els.captureTabBtn.addEventListener('click', () => {
    void captureActiveTab();
  });

  els.videoUrlInput.addEventListener('input', event => {
    validateUrlInput(event.target.value);
  });

  els.importConfirmed.addEventListener('change', updateSubmitAvailability);
  els.submitImportBtn.addEventListener('click', () => {
    void submitPrivateImport();
  });

  els.refreshTasksBtn.addEventListener('click', () => {
    void refreshActiveTasks();
  });
  els.loadNotesBtn.addEventListener('click', () => { void loadCourseNotes(false); });
  els.generateNotesBtn.addEventListener('click', () => { void loadCourseNotes(true); });
  els.courseSelect?.addEventListener('change', event => { if (event.target.value) els.studyVideoId.value = event.target.value; });
  els.companionRefreshBtn?.addEventListener('click', () => { void refreshVideoCompanion().catch(err => showBanner(String(err?.message || err), 'warn')); });
  els.companionSaveBtn?.addEventListener('click', () => { void addVideoCompanionNote().catch(err => showBanner(String(err?.message || err), 'warn')); });
  els.companionNoteText?.addEventListener('keydown', event => {
    if ((event.ctrlKey || event.metaKey) && event.key === 'Enter') {
      event.preventDefault();
      void addVideoCompanionNote().catch(err => showBanner(String(err?.message || err), 'warn'));
    }
  });
  document.getElementById('companion-export-btn')?.addEventListener('click', () => {
    if (!state.companionNotes.length) {
      showBanner('当前页面暂无可导出的伴随笔记', 'warn');
      return;
    }
    const title = state.videoContext?.title || '视频伴随笔记';
    const md = [`# ${title}`, '', ...state.companionNotes.map(n => `- [${formatSeconds(n.seconds)}] ${n.text}`)].join('\n');
    const blob = new Blob([md], { type: 'text/markdown;charset=utf-8' });
    const url = URL.createObjectURL(blob);
    const a = document.createElement('a');
    a.href = url;
    a.download = `pitayaflow-notes-${Date.now()}.md`;
    a.click();
    URL.revokeObjectURL(url);
    showBanner(`已导出 ${state.companionNotes.length} 条伴随笔记 Markdown`, 'ok');
  });

  window.addEventListener('online', () => {
    updateNetworkBadge();
    if (state.token) {
      void refreshActiveTasks({ silent: true });
      void syncPendingOfflineCards();
    }
  });
  window.addEventListener('offline', () => {
    updateNetworkBadge();
    stopTaskPolling();
  });
  document.addEventListener('visibilitychange', () => {
    if (document.visibilityState === 'hidden') {
      panelLifecycle.pause?.('hidden');
    } else {
      panelChannel?.postMessage?.({type: 'extension-stream-resume', source: panelSourceId});
      panelLifecycle.start();
    }
  });
  window.addEventListener('pagehide', () => {
    stopSseStream();
    stopTaskPolling();
  });
  if (globalThis.chrome?.runtime?.onMessage?.addListener) {
    chrome.runtime.onMessage.addListener(message => {
      if (message?.type === 'PF_TAB_CHANGED') {
        void refreshVideoCompanion().catch(() => {});
      } else if (message?.type === 'PF_SHORTCUT_CAPTURE') {
        selectExtTab('companion');
        void refreshVideoCompanion()
          .then(() => {
            els.companionNoteText?.focus();
            showBanner('已通过快捷键抓取当前时间戳，按 Ctrl/Cmd+Enter 快速保存', 'ok');
          })
          .catch(err => showBanner(String(err?.message || err), 'warn'));
      }
    });
  }
  panelLifecycle.start();

  if (state.token) {
    void refreshActiveTasks({ silent: true });
    void loadCourseChoices();
    void syncPendingOfflineCards();
  }
}

void init();
