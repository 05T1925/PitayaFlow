/*
 * PF-HARNESS-02 F: turn the backend's derived review stage into a short label and an elapsed
 * counter. Pure functions only; the panel owns the ticking clock.
 */
export const STAGE_LABELS = {starting: '启动中', working: '读取转写 · 生成中', verifying: '校验中'};

export function stageLabel(stage) {
  return STAGE_LABELS[stage] ?? '';
}

/** Whole seconds since the stage started; null when the server gave no timestamp. */
export function elapsedSeconds(startedAtMs, nowMs = Date.now()) {
  if (!Number.isFinite(startedAtMs) || !Number.isFinite(nowMs)) return null;
  return Math.max(0, Math.floor((nowMs - startedAtMs) / 1000));
}

/** A report keeps its stage only while the job is queued or running. */
export function isActiveStatus(status) {
  return status === 'QUEUED' || status === 'RUNNING';
}

const FAILURE_TEXT = {
  CANCELLED: '任务已取消，本次未生成新报告',
  OUTPUT_LIMIT: '达到生成限制（输出字节上限），本次未生成新报告；此前版本仍可打开',
  MODEL_CALL_LIMIT: '达到生成限制（模型请求准入次数），本次未生成新报告；此前版本仍可打开',
  TOOL_EVIDENCE_TOO_LARGE: '单页证据超过工具上限，未生成新报告。请缩短补充材料或拆分过长的转写段后重试',
  TOOL_CALL_LIMIT: '达到生成限制（工具调用次数），本次未生成新报告；此前版本仍可打开',
  EXECUTION_DEADLINE: '达到生成时限，本次未生成新报告；此前版本仍可打开',
  EXECUTION_CANCELLED: '生成已取消，本次未发布新报告',
  EXECUTION_CLEANUP_FAILED: '生成进程清理未完成，本次未发布新报告',
  EXECUTION_AUDIT_MISSING: '生成护栏记录不完整，本次未发布新报告',
  EXECUTION_ENVELOPE_INVALID: '生成交付校验失败，本次未发布新报告',
  EXECUTION_REJECTED: '生成执行未获准交付，本次未发布新报告',
  EXECUTION_POLICY_INVALID: '生成策略不可执行，请重新发起任务',
  POLICY_SNAPSHOT_INVALID: '持久生成策略缺失或已失效，请重新发起任务',
  EVIDENCE_NOT_READ: '模型没有读取转写，未生成报告；可重新生成',
  REVIEW_DRAFT_REJECTED: '草稿不符合复盘契约，未生成报告',
  // PF-MR2-08 C1 (PF-STABLE-01 codes): a rejected draft now keeps its structural reason.
  EMPTY_QUESTIONS: '草稿里没有任何题目，未生成报告；可重新生成',
  QUESTION_COUNT_MISMATCH: '草稿的题数与题目边界的组数不一致，未生成报告；可重新生成',
  QUESTION_OUTLINE_MISMATCH: '草稿引用的问题句段越出了对应的题目边界，未生成报告；可重新生成',
  REVIEW_SOURCE_STALE: '转写或题目边界已变更，请重新生成',
  PROVIDER_CREDENTIAL_MISSING: '缺少模型凭据，未调用供应商',
  // PF-CONSISTENCY-01 B: the product refuses a review without a confirmed outline.
  OUTLINE_REQUIRED: '还没确认题目边界，未生成复盘；请先保存题目边界',
  // PF-CONFIRM-02 C: the two outline conflicts used to surface as a raw English 409.
  OUTLINE_STALE_RESET_REQUIRED: '题目边界基于旧的转写修订；角色或分段改过后，请重新保存一次题目边界再生成复盘',
  OUTLINE_REVISION_CONFLICT: '题目边界或转写已被更新，修订号对不上；请刷新后重新保存题目边界',
  REVIEW_FAILED: '复盘失败，可重新生成',
};

/** Human-readable failure text; unknown codes fall back to the raw code so nothing is hidden. */
export function failureText(code) {
  if (!code) return '';
  return FAILURE_TEXT[code] ?? code;
}

const CONFLICT_CODES = ['OUTLINE_STALE_RESET_REQUIRED', 'OUTLINE_REVISION_CONFLICT'];
// PF-MR2-05 C: the server's two outline 400s are plain English. The page checks roles before it
// saves, so these are a fallback (e.g. a segment assigned twice, or a role changed elsewhere).
const ASSIGNMENT_TEXT = {
  // PF-MR2-06: 待确认 is accepted in both positions (outline-roles.json).
  'invalid question assignment': '题目边界里有句段被设为“问题”，但它现在不是面试官（也不是待确认），或同一段被分到了两处；可点“按当前角色重新建议”后再保存',
  'invalid answer assignment': '题目边界里有句段被设为“回答”，但它现在不是“我”（也不是待确认），或同一段被分到了两处；可点“按当前角色重新建议”后再保存',
};
// PF-LV-M1 B6: the error envelope names the same two refusals by code (packages/contracts/error-codes.json).
ASSIGNMENT_TEXT.OUTLINE_QUESTION_ASSIGNMENT_INVALID = ASSIGNMENT_TEXT['invalid question assignment'];
ASSIGNMENT_TEXT.OUTLINE_ANSWER_ASSIGNMENT_INVALID = ASSIGNMENT_TEXT['invalid answer assignment'];

/**
 * PF-CONFIRM-02 C: a failed save or generate whose body names an outline conflict reads as the
 * Chinese explanation, with the code kept for support. PF-MR2-05 C adds the two assignment 400s.
 * Any other message is returned unchanged.
 */
export function explainConflict(message) {
  const text = String(message ?? '');
  const code = CONFLICT_CODES.find(item => text.includes(item));
  if (code) return `${FAILURE_TEXT[code]}（${code}）`;
  const raw = Object.keys(ASSIGNMENT_TEXT).find(item => text.includes(item));
  return raw ? `${ASSIGNMENT_TEXT[raw]}（${raw}）` : text;
}
