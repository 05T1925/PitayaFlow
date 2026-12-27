import {afterEach,expect,test,vi} from 'vitest';
import {createApp,nextTick} from 'vue';
import {readFileSync} from 'node:fs';
import ReviewPanel from './ReviewPanel.vue';

// PF-MR2-05 B (D21): the comparison under the practice editor. Synthetic report only.
const cases=JSON.parse(readFileSync('packages/contracts/practice-feedback-render-cases.json','utf8')).cases;
let app;
async function settle(){for(let index=0;index<20;index++){await Promise.resolve();await nextTick();}}
afterEach(()=>{app?.unmount();app=null;vi.unstubAllGlobals();});

async function mountReport(report,saved){
  const questions=report.questions.map(question=>({question_refs:[],answer_refs:[],covered_points:[],advice:'',reason:'',
    material_background:[],revised_answer:'',practice_card:{goal:'',evidence_gap:'',next_step:'',to_verify:[],follow_up:'',reference_answer:''},...question}));
  const body={...report,questions,materials:[],unassigned_refs:[],summary:{preparation:[0],preparation_top:[0],verification:[],
    coverage:{covered:0,gapped:1},distribution:'1 题：过短 1',conclusion:'合成'}};
  vi.stubGlobal('fetch',vi.fn(async url=>{
    const path=String(url);
    const value=path.endsWith('/outline')?{revision:1,groups:[]}:
      path.endsWith('/media/media/materials')?{revision:0,materials:[]}:
      path.endsWith('/materials')?[]:
      path.endsWith('/practice')?saved:
      path.endsWith('/review/task')?{task_id:'task',status:'SUCCEEDED',stale:false,practice_editable:true,report:body}:
      [{task_id:'task',status:'SUCCEEDED',source_revision:1,outline_revision:1,stale:false}];
    return {ok:true,status:200,json:async()=>structuredClone(value)};
  }));
  document.body.innerHTML='<div id="feedback-flow"></div>';
  app=createApp(ReviewPanel,{token:'synthetic-only',mediaId:'media',transcript:{revision:1,current_revision:1,segments:[]}});
  app.mount('#feedback-flow');await settle();
  document.querySelector('.review-history button').click();await settle();
  return document.querySelector('[data-practice-feedback="q-1"]');
}

test('the page shows the same lines the export prints, under the practice editor',async()=>{
  const recorded=cases.find(item=>item.name==='recorded');
  const block=await mountReport(recorded.report,[{question_id:'q-1',revision:2,text:'合成练习稿'}]);
  expect([...block.querySelectorAll('p:not([data-practice-feedback-stale])')].map(item=>item.textContent)).toEqual(recorded.lines);
  expect(block.querySelector('[data-practice-feedback-stale]')).toBeNull();
  // Below the editor, never inside the transcript quotes.
  const article=block.closest('article');
  expect(article.querySelector('.practice-foot').compareDocumentPosition(block)&Node.DOCUMENT_POSITION_FOLLOWING).toBeTruthy();
});

test('a newer saved draft says which revision the feedback belongs to',async()=>{
  const recorded=cases.find(item=>item.name==='recorded');
  const block=await mountReport(recorded.report,[{question_id:'q-1',revision:3,text:'合成练习稿第三版'}]);
  expect(block.querySelector('[data-practice-feedback-stale]').textContent).toContain('反馈对应修订 2，你已保存修订 3，重新生成后更新');
});

test('an old report says the feedback was not recorded',async()=>{
  const legacy=cases.find(item=>item.name==='legacy_schema_6');
  const block=await mountReport(legacy.report,[{question_id:'q-1',revision:2,text:'合成练习稿'}]);
  expect(block.textContent).toContain('练习稿反馈：未记录（旧版本报告）');
  expect(block.textContent).not.toContain('补上了');
});
