import {afterEach,expect,test,vi} from 'vitest';
import {createApp,nextTick} from 'vue';
import ReviewPanel from './ReviewPanel.vue';
import contract from '../../../packages/contracts/review-degradation-reasons.json';

// PF-MR2-06: a 待确认 group reads as 待确认 with the server's reason first, and counts for 先核对.
let app;
async function settle(){for(let index=0;index<20;index++){await Promise.resolve();await nextTick();}}
afterEach(()=>{app?.unmount();app=null;vi.unstubAllGlobals();});

test('the reason line leads with the server reason only for the 待确认 group',async()=>{
  const card={goal:'',evidence_gap:'',next_step:'',to_verify:[],follow_up:'',reference_answer:''};
  const question=(id,status,reason)=>({id,status,reason,question_refs:[],answer_refs:[],covered_points:[],gaps:[],advice:'',
    material_background:[],revised_answer:'',practice_card:card});
  const report={report_schema:7,questions:[question('q-1','uncertain','合成：说话人待确认'),question('q-2','no_answer','合成：没有回答')],
    degradations:[{question_id:'q-1',status:'uncertain',reasons:['unknown_role_in_group']}],materials:[],unassigned_refs:[],
    summary:{preparation:[1],preparation_top:[1],verification:[0],coverage:{covered:0,gapped:0},distribution:'2 题：待确认 1、未作答 1',conclusion:'先核对 1 题的原文、角色与题目边界；'}};
  vi.stubGlobal('fetch',vi.fn(async url=>{
    const path=String(url);
    const value=path.endsWith('/outline')?{revision:1,groups:[]}:path.endsWith('/media/media/materials')?{revision:0,materials:[]}:
      path.endsWith('/review/task')?{task_id:'task',status:'SUCCEEDED',stale:false,report}:
      path.endsWith('/review')?[{task_id:'task',status:'SUCCEEDED',source_revision:1,outline_revision:1,stale:false}]:[];
    return {ok:true,status:200,json:async()=>structuredClone(value)};
  }));
  document.body.innerHTML='<div id="pending-role"></div>';
  app=createApp(ReviewPanel,{token:'synthetic-only',mediaId:'media',transcript:{revision:1,current_revision:1,segments:[]}});
  app.mount('#pending-role');await settle();
  document.querySelector('.review-history button').click();await settle();
  document.querySelector('[data-toggle-all]')?.click();await settle();
  const first=document.querySelector('[data-q-index="1"]');
  expect(first.querySelector('.status-badge').textContent).toBe('待确认');
  expect(first.querySelector('.reason-line').textContent).toContain(`原因：${contract.reasons.unknown_role_in_group}；合成：说话人待确认`);
  const second=document.querySelector('[data-q-index="2"]');
  expect(second.querySelector('.status-badge').textContent).toBe('未作答');
  expect(second.querySelector('[data-pending-role-reason]')).toBeNull();
  expect(document.querySelector('[data-verification]').textContent).toContain('先核对（1 题）');
});
