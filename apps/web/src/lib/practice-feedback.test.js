import {expect,test} from 'vitest';
import {readFileSync} from 'node:fs';
import {practiceFeedbackLines,practiceFeedbackRevisionHint} from './practice-feedback.js';

// PF-MR2-05 B: the same file Java PracticeFeedbackCasesTest renders for the export.
const fixture=JSON.parse(readFileSync('packages/contracts/practice-feedback-render-cases.json','utf8'));

test.each(fixture.cases.map(item=>[item.name,item]))('render case %s matches the export lines',(_,item)=>{
  expect(practiceFeedbackLines(item.report,item.question_id)).toEqual(item.lines);
});

test('the revision hint names both revisions only when they differ',()=>{
  const recorded=fixture.cases.find(item=>item.name==='recorded').report;
  expect(practiceFeedbackRevisionHint(recorded,'q-1',2)).toBe('');
  expect(practiceFeedbackRevisionHint(recorded,'q-1',3)).toBe('反馈对应修订 2，你已保存修订 3，重新生成后更新。');
  const unbound=fixture.cases.find(item=>item.name==='no_bound_draft').report;
  expect(practiceFeedbackRevisionHint(unbound,'q-1',1)).toContain('这份报告生成时还没有你的练习稿');
  expect(practiceFeedbackRevisionHint(unbound,'q-1',0)).toBe('');
  // An old report has no comparison to be out of date.
  expect(practiceFeedbackRevisionHint(fixture.cases.find(item=>item.name==='legacy_schema_6').report,'q-1',3)).toBe('');
});
