import {afterEach,expect,test,vi} from 'vitest';
import {createApp,nextTick} from 'vue';
import {readFileSync} from 'node:fs';
import ReviewPanel from './ReviewPanel.vue';

// PF-MR2-07: the page marks 待确认 segments exactly as packages/contracts/ref-role-render-cases.json
// says; Java RefRoleCasesTest renders the export from the same reports. A reference line on the page
// (text + marker) equals the export line without its time range, so page and export cannot differ.
const fixture=JSON.parse(readFileSync('packages/contracts/ref-role-render-cases.json','utf8'));
let app;
async function settle(){for(let index=0;index<20;index++){await Promise.resolve();await nextTick();}}
afterEach(()=>{app?.unmount();app=null;vi.unstubAllGlobals();});

async function mount(report){
  vi.stubGlobal('fetch',vi.fn(async url=>{
    const path=String(url);
    const value=path.endsWith('/outline')?{revision:1,groups:[]}:path.endsWith('/media/media/materials')?{revision:0,materials:[]}:
      path.endsWith('/review/task')?{task_id:'task',status:'SUCCEEDED',stale:false,report}:
      path.endsWith('/review')?[{task_id:'task',status:'SUCCEEDED',source_revision:1,outline_revision:1,stale:false}]:[];
    return {ok:true,status:200,json:async()=>structuredClone(value)};
  }));
  document.body.innerHTML='<div id="ref-role"></div>';
  app=createApp(ReviewPanel,{token:'synthetic-only',mediaId:'media',transcript:{revision:1,current_revision:1,segments:[]}});
  app.mount('#ref-role');await settle();
  document.querySelector('.review-history button').click();await settle();
  document.querySelector('[data-toggle-all]')?.click();await settle();
}

const pageLine=button=>{
  const marker=button.querySelector('[data-role-pending]')?.textContent??null;
  return {marker,line:button.querySelector('[data-ref-text]').textContent+(marker?`（${marker}）`:'')};
};
const exportText=line=>line.replace(/^\[[^\]]*\] /,'');

test.each(fixture.cases.map(item=>[item.name,item]))('ref role case %s',async(_,item)=>{
  const report=structuredClone(item.report);
  report.questions=report.questions.map(question=>({...structuredClone(fixture.question_defaults),...question}));
  report.degradations=[];report.materials=[];
  report.summary={preparation:[0],preparation_top:[0],verification:[],coverage:{covered:0,gapped:0},distribution:'1 题',conclusion:'合成结论'};
  await mount(report);
  const card=document.querySelector('[data-q-index="1"]');
  const expect_=item.expect;
  expect(card.querySelector('[data-legacy-role-notice]')?.textContent??null,'legacy notice').toBe(expect_.legacy_notice);
  if(expect_.legacy_notice){
    // above the reference lists
    expect(card.querySelector('[data-legacy-role-notice]').compareDocumentPosition(card.querySelector('[data-ref-list="question"]'))
      &Node.DOCUMENT_POSITION_FOLLOWING).toBeTruthy();
  }
  const advice=card.querySelector('[data-pending-advice]');
  expect(advice?.textContent??null,'advice notice').toBe(expect_.advice_notice);
  if(advice)expect(advice.nextElementSibling.classList.contains('practice-card'),'advice notice sits in front of the practice card').toBe(true);
  const refLines=expect_.export_lines.filter(line=>line.startsWith('['));
  const lists=[['question',expect_.question_markers,card],['answer',expect_.answer_markers,card],['unassigned',expect_.unassigned_markers,document]];
  const pageRefs=[];
  for(const [list,markers,root] of lists){
    const buttons=[...root.querySelectorAll(`[data-ref-list="${list}"]`)];
    expect(buttons.map(button=>pageLine(button).marker),`${list} markers`).toEqual(markers);
    if(list!=='unassigned')pageRefs.push(...buttons.map(button=>pageLine(button).line));
    else expect(buttons.map(button=>pageLine(button).line),'unassigned lines').toEqual(expect_.export_unassigned_lines.map(exportText));
  }
  expect(pageRefs,'page lines equal export lines').toEqual(refLines.map(exportText));
});
