// PF-LV-13 E: wording and small rules for the model-answered questions in the 问视频 card.
// Pure functions; the component owns requests, polling and the request-sequence guard.

/** First poll delay; each further poll waits twice as long, up to QA_POLL_CAP_MS. */
export const QA_POLL_MS = 1000
export const QA_POLL_CAP_MS = 15000
/** Same bounds as the server (VideoQaService). */
export const MAX_QUESTION_CHARS = 200
export const MAX_TURNS = 5

export const VERDICTS = Object.freeze([
  {value: 'HELPFUL', label: '有帮助'},
  {value: 'WRONG_EVIDENCE', label: '引用不对'},
  {value: 'NOT_HELPFUL', label: '没帮助'},
])

const ACTIVE = new Set(['QUEUED', 'RUNNING'])

export function isActiveQaJob(job) {
  return Boolean(job && ACTIVE.has(job.status))
}

/** Delay before poll number `attempt` (0-based): base, 2×, 4×, … never above 15 s. */
export function pollDelay(attempt, base = QA_POLL_MS) {
  return Math.min(QA_POLL_CAP_MS, base * 2 ** Math.max(0, attempt))
}

/** Worth polling again: a network error (no status), 408, 429 or 5xx. Any other 4xx will not heal. */
export function selfHealing(status) {
  if (status === undefined || status === null || status === 0) return true
  return status === 408 || status === 429 || status >= 500
}

/** One idempotency key per click: [A-Za-z0-9_-]{8,100} as the endpoint requires. */
export function qaKey() {
  return `videoqa_${crypto.randomUUID().replaceAll('-', '')}`
}

/** Use the same MM:SS[.mmm] clock as the transcript. Minutes can exceed 59. */
export function qaStamp(text) {
  const match = /^(\d{1,4}):([0-5]\d)(?:\.(\d{1,3}))?$/.exec(text.trim())
  if (!match) return null
  return (Number(match[1]) * 60 + Number(match[2])) * 1000 + Number((match[3] || '').padEnd(3, '0'))
}

export function qaFocus(start, end, durationMs) {
  const startMs = qaStamp(start)
  const endMs = qaStamp(end)
  if (startMs === null || endMs === null || endMs <= startMs || endMs > durationMs || endMs - startMs > 300_000) return null
  return {startMs, endMs}
}

const REFUSALS = {
  SOURCE_RANGE_INVALID: '请检查所选时间范围，单次提问最多选择 5 分钟',
  QA_FOCUS_TOO_DENSE: '所选时段的讲解和画面文字过多，请缩短范围后再试',
  QA_NO_TEXT_EVIDENCE: '当前视频没有可核验的讲解或画面文字',
  QA_BUSY: '你已有 2 个问题在回答中，等其中一个结束再问',
  THREAD_FULL: `这个线程已满 ${MAX_TURNS} 轮，请重新提问`,
  THREAD_STALE: '视频已更新，旧线程只读；请重新提问',
  TURN_IN_PROGRESS: '上一轮还在回答，结束后才能追问',
  // PF-LV-M1 D-7: the old English sentence and its error-table code are both understood for one batch;
  // the next code batch removes the sentence (see PF-LV-M1-report.md, "过渡期映射清单").
  'video source version changed': '视频已更新，请刷新后再提问',
  VIDEO_VERSION_CHANGED: '视频已更新，请刷新后再提问',
  QA_MODEL_UNCONFIGURED: '问答服务暂未开启',
}

/** Chinese reason for a refused question (HTTP status plus the `code` the endpoint returns). */
export function qaRefusalText(status, code) {
  if (code && REFUSALS[code]) return REFUSALS[code]
  if (status === 401) return '登录已失效，请重新登录后提问'
  if (status === 404) return '视频已撤回或不可见，请刷新'
  if (status === 400) return `问题需要 1～${MAX_QUESTION_CHARS} 个字`
  if (status === 429) return REFUSALS.QA_BUSY
  if (status === 503) return REFUSALS.QA_MODEL_UNCONFIGURED
  return `提问失败（${status ?? '网络错误'}${code ? ` ${code}` : ''}）`
}

const FAILURES = {
  VIDEO_VERSION_CHANGED: '回答期间视频换成了新版本，回答没有发布',
  VIDEO_WITHDRAWN: '视频已撤回',
  QA_CITATION_FOREIGN: '回答引用了不属于本视频讲解的内容，已整份拒绝',
  INVALID_DRAFT_STRUCTURE: '回答格式不合规，没有发布',
  EVIDENCE_NOT_READ: '模型没有读取视频内容，没有发布',
  MODEL_CALL_LIMIT: '超出本次回答的轮数上限，没有发布',
  TOOL_EVIDENCE_TOO_LARGE: '证据超出读取上限，本次没有发布回答',
  TOOL_CALL_LIMIT: '超出本次回答的读取次数上限，没有发布',
  OUTPUT_LIMIT: '回答超出长度上限，没有发布',
  EXECUTION_DEADLINE: '回答超时，请稍后重试',
  DEADLINE: '回答超时，请稍后重试',
  EXECUTION_CANCELLED: '已取消',
  CANCELLED: '已取消',
}

/** Chinese reason for a FAILED turn; an unknown code stays visible. */
export function qaFailureText(code) {
  if (!code) return '原因未知'
  return FAILURES[code] ?? `原因：${code}`
}

/** Why 追问 is not offered for this thread right now; empty when it is. */
export function followUpBlocker(thread, pending) {
  if (!thread) return '先提一个问题'
  if (thread.read_only) return `${thread.notice || '视频已更新'}，此线程只读；请重新提问`
  if (pending || thread.turns.some(turn => turn.status === 'PENDING')) return REFUSALS.TURN_IN_PROGRESS
  if (thread.turns.length >= MAX_TURNS) return REFUSALS.THREAD_FULL
  return ''
}
