import {expect,test} from 'vitest';
import {FLAG_LABELS,flaggedFirst,outlineDigest,outlineGroupsFrom,outlineRoleMessage,outlineRoleProblem,pendingUnassignedCount,proposeOutline,sameOutline} from './outline-proposal.js';

const seg=(id,role,startMs,endMs)=>({id,role,startMs,endMs,speakerId:role==='ME'?'speaker-0':'speaker-1',text:`合成 ${id}`});

test('three consecutive interviewer segments and two answers make one question',()=>{
  const proposal=proposeOutline([
    seg('i1','INTERVIEWER',0,2000),seg('i2','INTERVIEWER',2100,4000),seg('i3','INTERVIEWER',4100,6000),
    seg('m1','ME',6200,9000),seg('m2','ME',9100,12000)]);
  expect(proposal.groups).toEqual([{id:'q-1',question_ids:['i1','i2','i3'],answer_ids:['m1','m2']}]);
  expect(proposal.unassigned).toEqual([]);
  expect(proposal.assignments.i2).toEqual({group:'q-1',kind:'question'});
  expect(proposal.assignments.m2).toEqual({group:'q-1',kind:'answer'});
});

test('leading "me" and every unknown segment stay unassigned; unknown breaks a question run',()=>{
  const proposal=proposeOutline([
    seg('m0','ME',0,1000),seg('i1','INTERVIEWER',1100,2000),seg('u1','UNKNOWN',2100,2300),
    seg('i2','INTERVIEWER',2400,3000),seg('m1','ME',3100,9000)]);
  expect(proposal.groups.map(group=>group.id)).toEqual(['q-1','q-2']);
  expect(proposal.groups[0]).toEqual({id:'q-1',question_ids:['i1'],answer_ids:[]});
  expect(proposal.groups[1]).toEqual({id:'q-2',question_ids:['i2'],answer_ids:['m1']});
  expect(proposal.unassigned).toEqual(['m0','u1']);
  expect(proposal.assignments.m0).toEqual({group:'',kind:'unassigned'});
});

test('input order does not matter and the input is never rewritten',()=>{
  const input=[seg('m1','ME',3000,9000),seg('i1','INTERVIEWER',0,2000),seg('i2','INTERVIEWER',2100,2900)];
  const before=JSON.stringify(input);
  expect(proposeOutline(input).groups).toEqual([{id:'q-1',question_ids:['i1','i2'],answer_ids:['m1']}]);
  expect(JSON.stringify(input)).toBe(before);
  expect(proposeOutline(undefined)).toEqual({groups:[],unassigned:[],assignments:{}});
});

test('a trailing question with no answer is one group flagged 无回答',()=>{
  const segments=[seg('i1','INTERVIEWER',0,3000),seg('m1','ME',3100,12000),seg('i2','INTERVIEWER',12100,16000)];
  const proposal=proposeOutline(segments);
  expect(proposal.groups).toHaveLength(2);
  const digest=outlineDigest(segments,proposal.assignments);
  expect(digest[1]).toMatchObject({id:'q-2',questionCount:1,answerCount:0,answerMs:0,flags:['no_answer']});
  expect(digest[0].flags).toEqual([]);
});

test('a 0.8 s interviewer fragment between two "me" segments is flagged; a normal hand-off is not',()=>{
  const segments=[
    seg('i1','INTERVIEWER',0,4000),seg('m1','ME',4500,20000),
    seg('i2','INTERVIEWER',20200,21000),seg('m2','ME',21100,40000),
    seg('i3','INTERVIEWER',43000,47000),seg('m3','ME',49000,60000)];
  const digest=outlineDigest(segments,proposeOutline(segments).assignments);
  expect(digest.map(row=>row.id)).toEqual(['q-1','q-2','q-3']);
  expect(digest[1].flags).toEqual(['short_question','sandwiched']);
  expect(digest[1]).toMatchObject({startMs:20200,endMs:40000,firstSegmentId:'i2',questionMs:800,answerMs:18900});
  expect(digest[2].flags).toEqual([]);
  expect(digest[0].flags).toEqual([]);
  expect(FLAG_LABELS.sandwiched).toBe('问题夹在两段“我”之间');
});

test('a short answer is flagged and the digest follows edited assignments',()=>{
  const segments=[seg('i1','INTERVIEWER',0,3000),seg('m1','ME',3100,6000),seg('i2','INTERVIEWER',9000,12000),seg('m2','ME',12500,30000)];
  const proposal=proposeOutline(segments);
  expect(outlineDigest(segments,proposal.assignments)[0].flags).toEqual(['short_answer']);
  const merged={...proposal.assignments,i2:{group:'q-1',kind:'question'},m2:{group:'q-1',kind:'answer'}};
  const digest=outlineDigest(segments,merged);
  expect(digest).toHaveLength(1);
  expect(digest[0]).toMatchObject({id:'q-1',questionCount:2,answerCount:2,startMs:0,endMs:30000,flags:[]});
});

test('flagged groups come first and keep time order on both sides',()=>{
  const rows=[{id:'a',flags:[]},{id:'b',flags:['no_answer']},{id:'c',flags:[]},{id:'d',flags:['short_answer']}];
  expect(flaggedFirst(rows).map(row=>row.id)).toEqual(['b','d','a','c']);
  expect(rows.map(row=>row.id)).toEqual(['a','b','c','d']);
});

// PF-MR2-05 C: the local role check names the earliest misfit; groups compare without order.
test('outlineRoleProblem names the earliest question that is no longer the interviewer', () => {
  const segments = [seg('a', 'ME', 5000, 6000), seg('q', 'ME', 1758000, 1758800), seg('i', 'INTERVIEWER', 0, 900)];
  const assignments = {i: {group: 'q-1', kind: 'question'}, a: {group: 'q-1', kind: 'answer'}, q: {group: 'q-15', kind: 'question'}};
  const problem = outlineRoleProblem(segments, assignments);
  expect(problem).toMatchObject({segmentId: 'q', group: 'q-15', kind: 'question', role: 'ME'});
  expect(outlineRoleMessage(problem)).toContain('29:18 的句段现在是“我”，不能作为 q-15 的问题');
  expect(outlineRoleProblem(segments, {...assignments, q: {group: 'q-1', kind: 'answer'}})).toBeNull();
  // PF-MR2-06 (主审裁定): 待确认 is accepted in both positions, so it is no longer refused (was a
  // “待确认 … 不能作为 q-2 的回答” message); the answer-position refusal is now for the interviewer.
  expect(outlineRoleProblem([seg('u', 'UNKNOWN', 2000, 3000)], {u: {group: 'q-2', kind: 'answer'}})).toBeNull();
  const interviewer = outlineRoleProblem([seg('i9', 'INTERVIEWER', 2000, 3000)], {i9: {group: 'q-2', kind: 'answer'}});
  expect(outlineRoleMessage(interviewer)).toContain('00:02 的句段现在是“面试官”，不能作为 q-2 的回答');
  expect(outlineRoleMessage(null)).toBe('');
});

test('outlineGroupsFrom builds the save body and sameOutline ignores order but not parents', () => {
  const segments = [seg('i1', 'INTERVIEWER', 0, 1), seg('m1', 'ME', 2, 3), seg('i2', 'INTERVIEWER', 4, 5), seg('m2', 'ME', 6, 7)];
  const assignments = proposeOutline(segments).assignments;
  const groups = outlineGroupsFrom(segments, assignments, {'q-2': 'q-1'});
  expect(groups).toEqual([{id: 'q-1', question_ids: ['i1'], answer_ids: ['m1']},
    {id: 'q-2', question_ids: ['i2'], answer_ids: ['m2'], parent_id: 'q-1'}]);
  expect(sameOutline(groups, [...groups].reverse())).toBe(true);
  expect(sameOutline(groups, groups.map(group => ({...group, parent_id: undefined})))).toBe(false);
  expect(sameOutline(groups.slice(0, 1), groups)).toBe(false);
  expect(sameOutline(groups, [{...groups[0], answer_ids: []}, groups[1]])).toBe(false);
});

// PF-MR2-06 A-5: a group holding a 待确认 segment is flagged and listed first; the suggestion still
// leaves 待确认 unassigned, and the count of those is what the digest header reports.
test('pending-role groups are flagged first and unassigned pending segments are counted', () => {
  const segments = [seg('i1', 'INTERVIEWER', 0, 1000), seg('m1', 'ME', 1100, 9000), seg('i2', 'INTERVIEWER', 9100, 9500),
    seg('u1', 'UNKNOWN', 9600, 20000), seg('i3', 'INTERVIEWER', 20100, 23000), seg('m3', 'ME', 23100, 40000)];
  const proposal = proposeOutline(segments);
  expect(proposal.unassigned).toEqual(['u1']);
  expect(pendingUnassignedCount(segments, proposal.assignments)).toBe(1);
  const manual = {...proposal.assignments, u1: {group: 'q-2', kind: 'answer'}};
  expect(pendingUnassignedCount(segments, manual)).toBe(0);
  const rows = flaggedFirst(outlineDigest(segments, manual));
  expect(rows.map(row => row.id)).toEqual(['q-2', 'q-1', 'q-3']);
  expect(rows[0].flags[0]).toBe('pending_role');
  expect(rows[0].flags).not.toContain('no_answer');
  expect(FLAG_LABELS.pending_role).toBe('含待确认句段');
});
