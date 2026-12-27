/**
 * PF-LV-10: wording and small rules for the author's narration (automatic transcription) area.
 * Pure functions; the component owns requests, polling and the panel generation guard.
 */

export const NARRATION_POLL_MS = 1500;

const ACTIVE = new Set(['QUEUED', 'RUNNING']);

const FAILURES = {
  VIDEO_VERSION_CHANGED: '转写期间视频换成了新版本，结果没有保存',
  VIDEO_STATE_CHANGED: '转写期间视频被发布或撤回，结果没有保存',
  CANCELLED: '已取消',
  DEADLINE: '转写超时，请稍后重试',
  ASR_TIMEOUT: '转写超时，请稍后重试',
  ASR_RETRY_EXHAUSTED: '转写服务多次出错，请稍后重试',
  ASR_NETWORK: '无法连接转写服务，请稍后重试',
  ASR_UNCONFIGURED: '转写服务未配置',
  ASR_CONFIG_CHANGED: '转写配置已变化，请重新生成',
  ASR_DURATION_LIMIT: '视频超过 40 分钟，暂不支持自动转写',
  ASR_MULTI_TRACK_UNSUPPORTED: '视频有多条音轨，暂不支持',
  ASR_EXTRACT_FAILED: '无法从视频中提取音频',
  MEDIA_HASH_CHANGED: '视频文件与记录不一致，请重新上传',
};

/** Chinese reason for a job or coverage failure code; an unknown code stays visible. */
export function narrationFailureText(code) {
  if (!code) return '原因未知';
  return FAILURES[code] ?? `转写失败（${code}）`;
}

/** Chinese reason for a refused start (HTTP status plus the `code` the endpoint returns). */
export function acceptRefusalText(status, code) {
  if (status === 404) return '视频不存在或不属于你';
  if (code === 'ASR_DURATION_LIMIT') return FAILURES.ASR_DURATION_LIMIT;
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
  if (unit.status === 'NO_SPEECH') return '没有识别到语音，未生成讲解文字；发布前至少需要 1 个片段，可以手写添加。';
  if (unit.status === 'FAILED') return `自动转写失败：${narrationFailureText(unit.failure_code)}`;
  return String(unit.status);
}

/** Source label of one segment: only ASR rows are automatic; everything else was written by the author. */
export function originLabel(segment) {
  return segment?.origin === 'ASR' ? '自动转写' : '手写';
}

/** One idempotency key per click: [A-Za-z0-9_-]{8,100} as the endpoint requires. */
export function narrationKey() {
  return `narration_${crypto.randomUUID().replaceAll('-', '')}`;
}
