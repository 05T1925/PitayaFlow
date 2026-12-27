import {expect,test} from 'vitest';
import cases from '../../../../packages/contracts/review-provenance-cases.json';
import {provenanceLines,disclosureText} from './review-provenance.js';

test.each(cases.cases)('$name: independent source meaning and legacy correction',item=>{
  const report=item.legacy||{report_schema:6,provenance:{media:{origin:'unknown'},transcript:{source_id:'source',revision:3,...item.metadata,
    human_revised:item.metadata.origin==='HUMAN'?true:item.metadata.origin==='MACHINE'?false:null},
  model:{mode:item.provider==='pf-scripted'?'scripted':'live',provider_configured:item.provider,model_configured:item.model,response_model:item.response_model,requests_admitted:2,
    ...(item.usage?{usage:item.usage}:{})}}};
  const before=JSON.stringify(report),lines=provenanceLines(report).join('\n');
  for(const text of item.contains)expect(lines).toContain(text);
  expect(disclosureText(report)).toContain(item.disclosure);
  expect(JSON.stringify(report)).toBe(before);
});

test('an unobserved response model explains the runtime boundary',()=>{
  const lines=provenanceLines({report_schema:6,provenance:{model:{mode:'live',response_model:'unrecorded',requests_admitted:1}}});
  expect(lines.at(-1)).toContain('响应模型：未记录（当前运行内核未暴露响应侧型号）');
});

// PF-MR2-04 A-2: HUMAN only says the revision arrived through the user API.
test('a user-submitted revision is never rendered as a manual revision',()=>{
  const lines=provenanceLines({report_schema:6,provenance:{media:{origin:'unknown'},
    transcript:{source_id:'source',revision:3,origin:'HUMAN',human_revised:true,origin_note:'origin=HUMAN 表示修订经用户 API 写入，不表示有人逐条核过'},
    model:{mode:'live',response_model:'unrecorded',requests_admitted:1}}}).join('\n');
  expect(lines).toContain('转写来源：用户提交的修订');
  expect(lines).toContain('经用户提交：是');
  expect(lines).not.toContain('人工修订');
});

// PF-MR2-04 A-1: a report without provider counters says so instead of printing 0.
test('a report without usage prints 未记录',()=>{
  const lines=provenanceLines({report_schema:6,provenance:{media:{origin:'unknown'},transcript:{origin:'MACHINE'},
    model:{mode:'live',response_model:'unrecorded',requests_admitted:2}}}).join('\n');
  expect(lines).toContain('／用量 未记录');
});
