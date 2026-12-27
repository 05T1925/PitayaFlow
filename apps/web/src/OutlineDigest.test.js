import {afterEach,expect,test,vi} from 'vitest';
import {createApp,nextTick} from 'vue';
import ReviewPanel from './ReviewPanel.vue';

// PF-CONFIRM-02 B/C. Synthetic transcripts only.
let app;
const mediaId='11111111-1111-4111-8111-111111111111';
async function settle(){for(let i=0;i<20;i++){await Promise.resolve();await nextTick();}}
afterEach(()=>{app?.unmount();app=null;vi.unstubAllGlobals();vi.restoreAllMocks();});
const seg=(id,role,startMs,endMs)=>({id,role,startMs,endMs,text:`合成 ${id}`});
function mount(transcript,handler,seeks=[]){
  vi.stubGlobal('fetch',vi.fn(async(url,options={})=>{
    const path=String(url),method=options.method||'GET';
    const custom=await handler(path,method,options);if(custom)return custom;
    const body=path.endsWith(`/media/${mediaId}/materials`)?{revision:0,materials:[]}:[];
    return {ok:true,status:200,json:async()=>body,text:async()=>JSON.stringify(body)};
  }));
  document.body.innerHTML='<div id="outline-test"></div>';
  app=createApp(ReviewPanel,{token:'fixture-token',mediaId,transcript,onSeek:item=>seeks.push(item)});app.mount('#outline-test');
}
const json=body=>({ok:true,status:200,json:async()=>body,text:async()=>JSON.stringify(body)});
const generateButton=()=>[...document.querySelectorAll('button')].find(item=>item.textContent.includes('生成新报告'));
const groupInputs=()=>Object.fromEntries([...document.querySelectorAll('input[aria-label$=" 题组"]')].map(input=>[input.getAttribute('aria-label').replace(' 题组',''),input.value]));

test('an unsaved outline is a labelled suggestion that merges a run of interviewer segments',async()=>{
  const transcript={revision:1,current_revision:1,segments:[
    seg('m0','ME',0,900),seg('i1','INTERVIEWER',1000,2000),seg('i2','INTERVIEWER',2100,3000),seg('i3','INTERVIEWER',3100,4000),
    seg('m1','ME',4100,9000),seg('m2','ME',9100,12000)]};
  const seeks=[];
  mount(transcript,path=>path.endsWith('/outline')?json({revision:0,transcript_revision:1,bound_transcript_revision:0,groups:[]}):null,seeks);
  await settle();
  expect(document.querySelector('[data-outline-digest-title]').textContent).toContain('题目边界：建议（尚未确认）');
  expect(groupInputs()).toEqual({m0:'',i1:'q-1',i2:'q-1',i3:'q-1',m1:'q-1',m2:'q-1'});
  const rows=[...document.querySelectorAll('[data-digest-group]')];
  expect(rows.map(row=>row.dataset.digestGroup)).toEqual(['q-1']);
  expect(rows[0].textContent).toContain('问 3 段 · 答 2 段');
  expect(document.querySelector('[data-outline-digest]').textContent).toContain('未分配 1 段');
  rows[0].click();await settle();
  expect(seeks).toEqual([{startMs:1000}]);
  expect(document.querySelector('[data-outline-stale]')).toBeNull();
});

test('a saved outline wins over the suggestion and flagged groups are listed first',async()=>{
  const transcript={revision:1,current_revision:1,segments:[
    seg('i1','INTERVIEWER',0,3000),seg('m1','ME',3100,20000),seg('i2','INTERVIEWER',20200,21000),seg('m2','ME',21100,40000)]};
  mount(transcript,path=>path.endsWith('/outline')?json({revision:2,transcript_revision:1,bound_transcript_revision:1,groups:[
    {id:'q-1',question_ids:['i1'],answer_ids:['m1']},{id:'q-2',question_ids:['i2'],answer_ids:['m2']}]}):null);
  await settle();
  expect(document.querySelector('[data-outline-digest-title]').textContent).toContain('题目边界：已保存修订 2');
  const rows=[...document.querySelectorAll('[data-digest-group]')];
  expect(rows.map(row=>row.dataset.digestGroup)).toEqual(['q-2','q-1']);
  expect([...rows[0].querySelectorAll('[data-flag]')].map(item=>item.dataset.flag)).toEqual(['short_question','sandwiched']);
  expect(rows[0].textContent).toContain('问题夹在两段“我”之间');
  expect(generateButton().disabled).toBe(false);
});

test('a boundary bound to an older transcript revision blocks generation until it is saved again',async()=>{
  const transcript={revision:2,current_revision:2,segments:[seg('i1','INTERVIEWER',0,3000),seg('m1','ME',3100,9000)]};
  let outline={revision:1,transcript_revision:2,bound_transcript_revision:1,groups:[{id:'q-1',question_ids:['i1'],answer_ids:['m1']}]};
  const writes=[],posts=[];
  mount(transcript,(path,method,options)=>{
    if(path.endsWith('/outline')&&method==='PUT'){
      const body=JSON.parse(options.body);writes.push(body);
      outline={revision:2,transcript_revision:2,bound_transcript_revision:2,groups:body.groups};
      return json({source_id:'source',revision:2,transcript_revision:2,groups:body.groups});
    }
    if(path.endsWith('/outline'))return json(outline);
    if(method==='POST'){posts.push(path);return {ok:true,status:202,json:async()=>({task_id:'x',status:'QUEUED'})};}
    return null;
  });
  await settle();
  const banner=document.querySelector('[data-outline-stale]');
  expect(banner.textContent).toContain('题目边界基于转写修订 1，当前为 2。角色或分段改过后需要重新保存一次题目边界');
  expect(generateButton().disabled).toBe(true);
  generateButton().click();await settle();
  expect(posts).toHaveLength(0);
  [...document.querySelectorAll('button')].find(item=>item.textContent.includes('保存边界修订')).click();await settle();
  expect(writes).toHaveLength(1);
  expect(writes[0]).toMatchObject({expected_revision:1,transcript_revision:2,groups:[{id:'q-1',question_ids:['i1'],answer_ids:['m1']}]});
  expect(document.querySelector('[data-outline-stale]')).toBeNull();
  expect(generateButton().disabled).toBe(false);
});

test('a 409 outline conflict is explained in Chinese instead of a raw status line',async()=>{
  const transcript={revision:1,current_revision:1,segments:[seg('i1','INTERVIEWER',0,3000),seg('m1','ME',3100,9000)]};
  mount(transcript,(path,method)=>{
    if(path.endsWith('/outline')&&method==='PUT')return {ok:false,status:409,json:async()=>({}),text:async()=>'{"status":409,"message":"OUTLINE_REVISION_CONFLICT"}'};
    if(path.endsWith('/outline'))return json({revision:0,transcript_revision:1,bound_transcript_revision:0,groups:[]});
    return null;
  });
  await settle();
  [...document.querySelectorAll('button')].find(item=>item.textContent.includes('保存边界修订')).click();await settle();
  const alert=document.querySelector('.review [role="alert"]').textContent;
  expect(alert).toContain('题目边界或转写已被更新');
  expect(alert).toContain('OUTLINE_REVISION_CONFLICT');
  expect(alert.startsWith('409')).toBe(false);
});
