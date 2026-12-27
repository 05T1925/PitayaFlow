/*
 * PF-CONFIRM-02 B: a question-boundary *suggestion* and a per-group digest (D5/D36).
 *
 * The old default opened one group per interviewer segment, so a 70-segment interviewer track became
 * 70 groups, 53 of them without an answer. Here one run of consecutive interviewer segments is one
 * question, the "me" segments until the next run are its answer, "me" before the first question and
 * every UNKNOWN segment stay unassigned. This is the same rule PF-FULL-01 used through the API
 * (`.local/pf-full-01-20261116/tools/full-01-real.ps1:123-136`): segments sorted by start then end,
 * and a run breaks on any segment whose role is not INTERVIEWER, UNKNOWN included.
 *
 * A suggestion is not a confirmation: the panel labels it as such until the user saves it.
 */
import {formatStamp} from './format.js';
import outlineRoles from '../../../../packages/contracts/outline-roles.json';

const byTime = (left, right) => (Number(left.startMs) || 0) - (Number(right.startMs) || 0)
  || (Number(left.endMs) || 0) - (Number(right.endMs) || 0);
const span = segment => Math.max(0, (Number(segment.endMs) || 0) - (Number(segment.startMs) || 0));

export const SHORT_ANSWER_MS = 5000;
export const SHORT_QUESTION_MS = 1500;
/**
 * Every question run after the first sits between two "me" segments, so adjacency alone flags
 * almost every group. The signal is a run that interrupts the candidate: "me" right before and right
 * after, with neither gap above one second — e.g. a 0.8 s interviewer fragment inside an answer.
 */
export const SANDWICH_GAP_MS = 1000;

export const FLAG_LABELS = {
  // PF-MR2-06 A-5: a 待确认 segment the user put into the group; the report will say 待确认.
  pending_role: '含待确认句段',
  no_answer: '无回答',
  short_answer: '回答<5 s',
  short_question: '问题<1.5 s',
  sandwiched: '问题夹在两段“我”之间',
};

/**
 * @param {Array<{id:string,startMs:number,endMs:number,role?:string}>} segments
 * @returns {{groups:Array<{id:string,question_ids:string[],answer_ids:string[]}>,unassigned:string[],
 *   assignments:Record<string,{group:string,kind:'question'|'answer'|'unassigned'}>}}
 */
export function proposeOutline(segments) {
  const groups = [], unassigned = [], assignments = {};
  let current = null, lastRole = '';
  for (const segment of [...(segments || [])].sort(byTime)) {
    if (segment.role === 'INTERVIEWER') {
      if (!current || lastRole !== 'INTERVIEWER') {
        current = {id: `q-${groups.length + 1}`, question_ids: [], answer_ids: []};
        groups.push(current);
      }
      current.question_ids.push(segment.id);
      assignments[segment.id] = {group: current.id, kind: 'question'};
    } else if (segment.role === 'ME' && current) {
      current.answer_ids.push(segment.id);
      assignments[segment.id] = {group: current.id, kind: 'answer'};
    } else {
      unassigned.push(segment.id);
      assignments[segment.id] = {group: '', kind: 'unassigned'};
    }
    lastRole = segment.role;
  }
  return {groups, unassigned, assignments};
}

/**
 * One row per group in time order, with what a reviewer needs to decide where to listen first.
 * Reads assignments as the panel holds them, so it follows edits; it never changes them.
 * @param {Array<object>} segments
 * @param {Record<string,{group:string,kind:string}>} assignments
 */
export function outlineDigest(segments, assignments) {
  const ordered = [...(segments || [])].sort(byTime);
  const chosen = assignments || {};
  const rows = new Map();
  const assignmentOf = segment => chosen[segment.id];
  ordered.forEach(segment => {
    const item = assignmentOf(segment);
    if (!item || item.kind === 'unassigned' || !item.group) return;
    let row = rows.get(item.group);
    if (!row) {
      row = {id: item.group, startMs: segment.startMs, endMs: segment.endMs, firstSegmentId: segment.id,
        questionCount: 0, answerCount: 0, questionMs: 0, answerMs: 0, pendingCount: 0, flags: []};
      rows.set(item.group, row);
    }
    row.endMs = Math.max(row.endMs, segment.endMs);
    if (segment.role === 'UNKNOWN') row.pendingCount += 1;
    if (item.kind === 'question') {row.questionCount += 1; row.questionMs += span(segment);}
    else if (item.kind === 'answer') {row.answerCount += 1; row.answerMs += span(segment);}
  });
  const sandwiched = new Set();
  for (let index = 0; index < ordered.length; index += 1) {
    const item = assignmentOf(ordered[index]);
    if (item?.kind !== 'question' || !item.group) continue;
    let end = index;
    while (end + 1 < ordered.length && assignmentOf(ordered[end + 1])?.kind === 'question'
      && assignmentOf(ordered[end + 1])?.group === item.group) end += 1;
    const before = ordered[index - 1], after = ordered[end + 1];
    if (before?.role === 'ME' && after?.role === 'ME'
      && ordered[index].startMs - before.endMs <= SANDWICH_GAP_MS
      && after.startMs - ordered[end].endMs <= SANDWICH_GAP_MS) sandwiched.add(item.group);
    index = end;
  }
  return [...rows.values()].map(row => {
    const flags = [];
    if (row.pendingCount > 0) flags.push('pending_role');
    if (row.answerCount === 0) flags.push('no_answer');
    else if (row.answerMs < SHORT_ANSWER_MS) flags.push('short_answer');
    if (row.questionMs < SHORT_QUESTION_MS) flags.push('short_question');
    if (sandwiched.has(row.id)) flags.push('sandwiched');
    return {...row, flags};
  });
}

/**
 * Groups holding a 待确认 segment first, then other flagged groups, then the rest; each part keeps
 * time order, so the first rows are where to listen.
 */
export function flaggedFirst(rows) {
  const all = rows || [];
  const pending = row => row.flags.includes('pending_role');
  return all.filter(pending).concat(all.filter(row => row.flags.length && !pending(row)), all.filter(row => !row.flags.length));
}

/** PF-MR2-06 A-5: 待确认 segments still outside every group; the user may put them into one by hand. */
export function pendingUnassignedCount(segments, assignments) {
  return (segments || []).filter(segment => segment.role === 'UNKNOWN'
    && ((assignments || {})[segment.id]?.kind || 'unassigned') === 'unassigned').length;
}

/*
 * PF-MR2-05 C: the editor's assignments as the groups a save would send, a local role check before
 * that save, and a comparison with the saved outline. The server check stays the authority; this
 * only names the first offending segment before a 400 does.
 */
const ROLE_LABELS = {INTERVIEWER: '面试官', ME: '我', UNKNOWN: '待确认'};

/**
 * Groups in transcript order, exactly as saveOutline sends them.
 * @param {Array<object>} segments
 * @param {Record<string,{group:string,kind:string}>} assignments
 * @param {Record<string,string>} [parents]
 */
export function outlineGroupsFrom(segments, assignments, parents = {}) {
  const groups = new Map();
  for (const segment of segments || []) {
    const item = (assignments || {})[segment.id];
    if (!item || item.kind === 'unassigned') continue;
    if (!groups.has(item.group)) groups.set(item.group, {id: item.group, question_ids: [], answer_ids: []});
    groups.get(item.group)[item.kind === 'question' ? 'question_ids' : 'answer_ids'].push(segment.id);
  }
  for (const group of groups.values()) if (parents?.[group.id]) group.parent_id = parents[group.id];
  return [...groups.values()];
}

// PF-MR2-06 A-1: the accepted roles per position are a contract shared with Java, not a JS copy.
const accepts = (position, role) => outlineRoles[position].includes(role);

/**
 * The earliest segment whose current role cannot hold its assigned place: a question must be the
 * interviewer or 待确认, an answer must be "me" or 待确认 (outline-roles.json). Null when every
 * assignment fits.
 */
export function outlineRoleProblem(segments, assignments) {
  for (const segment of [...(segments || [])].sort(byTime)) {
    const item = (assignments || {})[segment.id];
    if (item?.kind === 'question' && !accepts('question', segment.role) || item?.kind === 'answer' && !accepts('answer', segment.role)) {
      return {segmentId: segment.id, startMs: Number(segment.startMs) || 0, group: item.group, kind: item.kind, role: segment.role};
    }
  }
  return null;
}

/**
 * The server's check over a save body, in the server's order (groups in order, question ids then
 * answer ids): a question in every group, each segment at most once, every id in the transcript and
 * every position holding a role it accepts. Mirrors QuestionReviewService.validateOutlineGroups; both
 * read packages/contracts/outline-role-cases.json.
 * @param {Array<{id:string,role:string}>} segments
 * @param {Array<{id:string,question_ids:string[],answer_ids:string[]}>} groups
 * @returns {{code:'question_role'|'answer_role'|'duplicate'|'no_question'|'unknown_segment',position:'question'|'answer'|null,groupId:string,segmentId:string|null}|null}
 */
export function outlineGroupsProblem(segments, groups) {
  const roles = new Map((segments || []).map(segment => [segment.id, segment.role]));
  const seen = new Set();
  for (const group of groups || []) {
    if (!Array.isArray(group.question_ids) || !group.question_ids.length || !Array.isArray(group.answer_ids)) {
      return {code: 'no_question', position: null, groupId: group.id, segmentId: null};
    }
    for (const position of ['question', 'answer']) {
      for (const id of group[`${position}_ids`]) {
        const fail = code => ({code, position, groupId: group.id, segmentId: id});
        if (!roles.has(id)) return fail('unknown_segment');
        if (!accepts(position, roles.get(id))) return fail(`${position}_role`);
        if (seen.has(id)) return fail('duplicate');
        seen.add(id);
      }
    }
  }
  return null;
}

/** e.g. "29:18 的句段现在是“我”，不能作为 q-15 的问题；可点“按当前角色重新建议”。" */
export function outlineRoleMessage(problem) {
  if (!problem) return '';
  const role = ROLE_LABELS[problem.role] ?? (problem.role || '未记录');
  return `${formatStamp(problem.startMs)} 的句段现在是“${role}”，不能作为 ${problem.group || '未命名题组'} 的${problem.kind === 'question' ? '问题' : '回答'}；`
    + '可点“按当前角色重新建议”，或在下方逐段改归属后再保存。';
}

const sorted = ids => [...(ids || [])].sort();
const sameIds = (left, right) => sorted(left).join('\u0000') === sorted(right).join('\u0000');

/** True when the editor's groups and the saved groups describe the same boundary (order-insensitive). */
export function sameOutline(current, saved) {
  const mine = new Map((current || []).map(group => [group.id, group]));
  const theirs = saved || [];
  if (mine.size !== theirs.length) return false;
  return theirs.every(group => {
    const other = mine.get(group.id);
    return Boolean(other) && sameIds(other.question_ids, group.question_ids) && sameIds(other.answer_ids, group.answer_ids)
      && (other.parent_id || '') === (group.parent_id || '');
  });
}
