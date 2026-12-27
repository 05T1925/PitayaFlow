import {expect,test} from 'vitest';
import {readFileSync} from 'node:fs';
import {outlineGroupsProblem,outlineRoleProblem,outlineGroupsFrom} from './outline-proposal.js';

// PF-MR2-06 A-2: the same file Java OutlineRoleCasesTest reads; the verdicts must agree.
const fixture=JSON.parse(readFileSync('packages/contracts/outline-role-cases.json','utf8'));
const SERVER={question:'invalid question assignment',answer:'invalid answer assignment'};

test.each(fixture.cases.map(item=>[item.name,item]))('outline role case %s',(_,item)=>{
  const problem=outlineGroupsProblem(fixture.segments,item.groups);
  if(item.accepted){expect(problem).toBeNull();return;}
  expect(problem).toMatchObject({code:item.code,groupId:item.group_id,segmentId:item.segment_id});
  expect(problem.position?SERVER[problem.position]:'invalid outline group').toBe(item.server_message);
});

test('the save-time role check accepts exactly what the shared cases accept', ()=>{
  // Every role-only case, rebuilt as per-segment assignments, reaches the same verdict.
  const roleCases=fixture.cases.filter(item=>item.accepted||['question_role','answer_role'].includes(item.code));
  for(const item of roleCases){
    const assignments={};
    for(const group of item.groups){
      for(const id of group.question_ids)assignments[id]={group:group.id,kind:'question'};
      for(const id of group.answer_ids)assignments[id]={group:group.id,kind:'answer'};
    }
    const segments=fixture.segments.map((segment,index)=>({...segment,startMs:index*1000,endMs:index*1000+900}));
    const problem=outlineRoleProblem(segments,assignments);
    expect(problem===null,item.name).toBe(item.accepted);
    if(problem)expect(problem.segmentId,item.name).toBe(item.segment_id);
    // and the body the page would send for these assignments is accepted or refused the same way
    expect(outlineGroupsProblem(fixture.segments,outlineGroupsFrom(segments,assignments))===null,item.name).toBe(item.accepted);
  }
});
