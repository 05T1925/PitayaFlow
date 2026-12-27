/*
 * PF-UI-05 F2/F3: what blocks "生成新报告", and what a transcript save has to say about the saved
 * boundary. Pure functions shared by the transcript column (App.vue) and the review column
 * (ReviewPanel.vue); the server still refuses a stale input on its own, this only says so earlier.
 */

/** Asked before a save while a review of the same session is queued or running. */
export const RUNNING_SAVE_CONFIRM = '正在生成的复盘会因为输入变化而失败，仍然保存吗？';

// Every field the segment editor can change. The task names roles and text; speaker and times are
// editable too, and saving any of them makes a new revision that fails a running review alike.
const DRAFT_FIELDS = ['id', 'role', 'text', 'speakerId', 'startMs', 'endMs'];

/**
 * True when the editable draft differs from the saved revision it was copied from.
 * @param {Array<object>} draft
 * @param {Array<object>} saved
 */
export function transcriptDraftDirty(draft, saved) {
  const left = draft || [], right = saved || [];
  if (left.length !== right.length) return true;
  return left.some((part, index) => DRAFT_FIELDS.some(field => part?.[field] !== right[index]?.[field]));
}

export const GENERATE_BLOCKER_TEXT = {
  history: '正在查看历史转写修订；切到最新修订后才能生成复盘。',
  'transcript-dirty': '转写有未保存的改动：先点“保存为新修订”，再重新保存题目边界。',
  'outline-dirty': '题目边界有未保存的改动：先点“保存边界修订”。',
  'outline-missing': '请先确认题目边界再生成复盘：在“调整题目边界”里保存一次。',
  'outline-stale': '题目边界基于旧的转写修订，请先重新保存题目边界。',
  'review-active': '本场已有复盘任务在排队或运行，结束后才能再生成。',
};

/**
 * Reasons in the order a user would fix them; an empty list means the button may be pressed.
 * @param {{current:boolean,transcriptDirty:boolean,outlineDirty:boolean,hasOutline:boolean,outlineStale:boolean,reviewActive:boolean}} state
 * @returns {Array<{key:string,text:string}>}
 */
export function generateBlockers(state) {
  const keys = [];
  if (!state.current) keys.push('history');
  if (state.transcriptDirty) keys.push('transcript-dirty');
  if (state.outlineDirty) keys.push('outline-dirty');
  if (!state.hasOutline) keys.push('outline-missing');
  else if (state.outlineStale) keys.push('outline-stale');
  if (state.reviewActive) keys.push('review-active');
  return keys.map(key => ({key, text: GENERATE_BLOCKER_TEXT[key]}));
}

/**
 * The sentence a transcript save adds when a saved boundary is still bound to an older revision.
 * A boundary that was never saved, or a server that does not report the binding, adds nothing.
 * @param {{revision:number,boundTranscriptRevision:number}|null} binding
 * @param {number} currentRevision
 */
export function staleOutlineAfterSave(binding, currentRevision) {
  if (!binding || !(Number(binding.revision) > 0)) return '';
  const bound = binding.boundTranscriptRevision;
  if (!Number.isSafeInteger(bound) || bound === currentRevision) return '';
  return `题目边界仍绑定转写修订 ${bound}，需要重新保存题目边界后才能生成复盘。`;
}
