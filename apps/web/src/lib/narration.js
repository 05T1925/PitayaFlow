/**
 * PF-LV-10: wording and small rules for the author's narration (automatic transcription) area.
 * Pure functions; the component owns requests, polling and the panel generation guard.
 */

export const NARRATION_POLL_MS = 1500;

const ACTIVE = new Set(['QUEUED', 'RUNNING']);

export const FAILURES = {
  VIDEO_VERSION_CHANGED: '转写期间视频换成了新版本，结果没有保存',
  VIDEO_STATE_CHANGED: '转写期间视频被发布或撤回，结果没有保存',
  CANCELLED: '已取消',
  DEADLINE: '转写超时，请稍后重试',
  ASR_TIMEOUT: '转写超时，请稍后重试',
  ASR_RETRY_EXHAUSTED: '转写服务多次出错，请稍后重试',
  ASR_NETWORK: '无法连接转写服务，请稍后重试',
  ASR_UNCONFIGURED: '转写服务未配置',
  ASR_CONFIG_CHANGED: '转写配置已变化，请重新生成',
  ASR_DURATION_LIMIT: '视频超过当前实例允许的课程转写时长',
  ASR_NO_AUDIO: '无声视频无需转写，可直接发布',
  ASR_MULTI_TRACK_UNSUPPORTED: '视频有多条音轨，暂不支持',
  ASR_EXTRACT_FAILED: '无法从视频中提取音频',
  MEDIA_HASH_CHANGED: '视频文件与记录不一致，请重新上传',
  PROVIDER_OUTCOME_UNKNOWN: '供应商已收到请求但结果不可确认，已保留账本记录',
  CLAIM_LOST_BEFORE_COMMIT: '任务租约已被新 Worker 接管，旧结果未写入',
};

/** Chinese reason for a job or coverage failure code; an unknown code stays visible. */
export function narrationFailureText(code) {
  if (!code) return '原因未知';
  return FAILURES[code] ?? `转写失败（${code}）`;
}

/** Chinese reason for a refused start (HTTP status plus the `code` the endpoint returns). */
export function acceptRefusalText(status, code) {
  if (status === 404) return '视频不存在或不属于你';
  if (Object.hasOwn(FAILURES, code)) return FAILURES[code];
  if (typeof code === 'string' && code.startsWith('ASR_')) return `${FAILURES.ASR_UNCONFIGURED}（${code}）`;
  // PF-LV-M1 D-7: the old English sentences and their error-table codes are both understood for one batch;
  // the next code batch removes the sentences (see PF-LV-M1-report.md, "过渡期映射清单").
  if (code === 'video source version changed' || code === 'VIDEO_VERSION_CHANGED') return '视频版本已变化，请刷新后再试';
  if (code === 'video is not draft' || code === 'VIDEO_NOT_DRAFT') return '只有草稿可以生成讲解文字';
  return `无法开始自动转写（${status}${code ? ` ${code}` : ''}）`;
}

export function isActiveJob(job) {
  return Boolean(job && ACTIVE.has(job.status));
}

export function jobStatusText(job) {
  if (!job) return '';
  switch (job.status) {
    case 'QUEUED': return '排队中';
    case 'RUNNING': return '转写中';
    case 'SUCCEEDED': return '已完成';
    case 'CANCELLED': return '已取消';
    case 'FAILED': return `失败：${narrationFailureText(job.failure_code)}`;
    default: return String(job.status);
  }
}

/** Coverage of the narration unit: succeeded, no speech (not a failure) or failed. */
export function coverageText(unit) {
  if (!unit) return '';
  if (unit.status === 'SUCCEEDED') return '已生成讲解文字（自动转写）';
  if (unit.status === 'NO_SPEECH') return '没有识别到语音，可直接发布，也可以手写添加说明。';
  if (unit.status === 'FAILED') return `自动转写失败：${narrationFailureText(unit.failure_code)}`;
  return String(unit.status);
}

export const QUOTABLE_SOURCE_TYPES = new Set(['NARRATION', 'VISUAL']);

export const NARRATION_ORIGINS = new Set([
  'ASR',
  'PUBLISHER_ASR',
  'PUBLISHER_MACHINE_TRANSCRIPT',
  'PUBLISHER_TRANSCRIPT',
  'COMMUNITY_SUB',
  'COMMUNITY_SUBTITLE',
  'AUTHOR_FILE',
  'LOCAL_ASR',
  'LOCAL_WHISPER_ASR',
  'SUBTITLE',
  'CAPTION',
  'MANUAL',
  'MANUAL_NARRATION',
  'SYNTHETIC',
  'SYNTHETIC_SCRIPT',
  'SYNTHETIC_DEMO_DIALOGUE',
  'CATALOG',
]);

export const VISUAL_QUOTABLE_ORIGINS = new Set([
  'OCR',
  'ASR+OCR',
  'MANUAL',
  'SYNTHETIC',
  'SYNTHETIC_SCRIPT',
]);

const DIRECT_EVIDENCE_SOURCE_TYPES = new Set([
  'ASR',
  'OCR',
  'ASR+OCR',
  'MATERIAL',
  'MANUAL',
  'MANUAL_NARRATION',
  'SUBTITLE',
  'CAPTION',
]);

/** 正向白名单判断片段是否可作为字幕/可引用事实依据（排除 INTERACTION/DANMU/COMMENT/KEYFRAME/OCR_FAILED/OCR_EMPTY/UNKNOWN）。 */
export function isQuotableSegment(seg) {
  if (!seg || typeof seg !== 'object') return false;
  if (!String(seg.text || '').trim()) return false;
  const sourceType = String(seg.source_type || '').trim().toUpperCase();
  const origin = (seg.origin === null || seg.origin === undefined) ? '' : String(seg.origin).trim().toUpperCase();

  if (QUOTABLE_SOURCE_TYPES.has(sourceType)) {
    if (sourceType === 'NARRATION') {
      return origin ? NARRATION_ORIGINS.has(origin) : true;
    }
    return origin ? VISUAL_QUOTABLE_ORIGINS.has(origin) : false;
  }
  if (DIRECT_EVIDENCE_SOURCE_TYPES.has(sourceType)) {
    return origin ? (NARRATION_ORIGINS.has(origin) || VISUAL_QUOTABLE_ORIGINS.has(origin)) : true;
  }
  return false;
}

export const ORIGINS = new Map([
  ['ASR', '自动转写'], ['MANUAL', '作者手写'], ['MANUAL_NARRATION', '作者手写'],
  ['SYNTHETIC', '合成片段'], ['SYNTHETIC_SCRIPT', '合成片段'],
  ['OCR', '画面文字识别'], ['VISUAL_KEYFRAME', '关键帧'], ['KEYFRAME', '关键帧'],
  ['OCR_FAILED', '画面识别失败'], ['OCR_EMPTY', '画面未识别出文字'], ['ASR+OCR', '音画互证'],
  ['PUBLISHER_ASR', '出版方字幕'], ['PUBLISHER_MACHINE_TRANSCRIPT', '出版方机器转写'],
  ['PUBLISHER_TRANSCRIPT', '出版方逐字稿'], ['COMMUNITY_SUB', '社区字幕'],
  ['COMMUNITY_SUBTITLE', '社区字幕'], ['AUTHOR_FILE', '作者导入字幕'],
  ['LOCAL_ASR', '本地识别字幕'], ['LOCAL_WHISPER_ASR', '本机识别字幕'],
  ['SUBTITLE', '字幕'], ['CAPTION', '字幕'],
  ['UNKNOWN', '来源未知'],
]);

export function originLabel(segment) {
  return ORIGINS.get(segment?.origin) || '来源待确认';
}

const WINDOW_STAGE_LABELS = {
  COMPLETED: '已提交',
  RUNNING: '转写中',
  UNKNOWN: '结果未知',
  FAILED: '失败',
  NOT_EXECUTED: '未执行',
  PENDING: '待执行',
};

const LEDGER_STATE_LABELS = {
  PREPARED: '已预留额度',
  DISPATCHING: '调用中',
  RESULT_STAGED: '回执暂存中',
  COMMITTED: '已结算',
  UNKNOWN: '外部结果未知',
  UNKNOWN_CHARGED: '未知已保守计费',
  RELEASED: '已释放预留',
  NOT_DISPATCHED: '未发起',
};

export function windowStageLabel(status) {
  const key = String(status || '').toUpperCase();
  return WINDOW_STAGE_LABELS[key] || '状态未知';
}

export function ledgerStateLabel(state) {
  const key = String(state || '').toUpperCase();
  return LEDGER_STATE_LABELS[key] || '账本状态未知';
}

function formatWindowClock(value) {
  const milliseconds = Number(value);
  if (value === '' || value === null || value === undefined) return '--:--';
  if (!Number.isFinite(milliseconds) || milliseconds < 0) return '--:--';
  const totalSeconds = Math.floor(milliseconds / 1000);
  const minutes = Math.floor(totalSeconds / 60);
  const seconds = totalSeconds % 60;
  return `${String(minutes).padStart(2, '0')}:${String(seconds).padStart(2, '0')}`;
}

export function formatWindowRange(startMs, endMs) {
  return `${formatWindowClock(startMs)}–${formatWindowClock(endMs)}`;
}

export function windowStageIndex(stage) {
  const index = Number(stage?.window_index ?? stage?.index);
  return Number.isInteger(index) && index >= 0 ? index : null;
}

function stageWindowNumber(stage) {
  const index = windowStageIndex(stage);
  return index === null ? '?' : index + 1;
}

export function summarizeWindowStages(job) {
  const stages = Array.isArray(job?.window_stages) ? job.window_stages : [];
  const progress = job?.window_progress;
  const hasProgress = Number.isInteger(progress?.total) && progress.total > 0
    && Number.isInteger(progress?.completed) && progress.completed >= 0 && progress.completed <= progress.total;
  if (!stages.length && !hasProgress) return '';

  const total = stages.length || progress.total;
  const completed = stages.length
    ? stages.filter(stage => String(stage?.status || '').toUpperCase() === 'COMPLETED').length
    : progress.completed;
  const parts = [`已提交 ${completed}/${total} 窗口`];
  const unknown = stages.find(stage => String(stage?.status || '').toUpperCase() === 'UNKNOWN');
  const failed = stages.find(stage => String(stage?.status || '').toUpperCase() === 'FAILED');
  const notExecuted = stages.find(stage => String(stage?.status || '').toUpperCase() === 'NOT_EXECUTED');
  if (unknown) parts.push(`窗口 ${stageWindowNumber(unknown)} 结果未知`);
  else if (failed) parts.push(`窗口 ${stageWindowNumber(failed)} 失败`);
  else if (notExecuted) parts.push(`窗口 ${stageWindowNumber(notExecuted)} 未执行`);
  if (typeof job?.captions_published === 'boolean') {
    parts.push(job.captions_published ? '字幕已发布' : '字幕未发布');
  }
  return parts.join(' · ');
}

/** One idempotency key per click: [A-Za-z0-9_-]{8,100} as the endpoint requires. */
export function narrationKey() {
  return `narration_${crypto.randomUUID().replaceAll('-', '')}`;
}
