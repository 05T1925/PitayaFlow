import {afterEach,expect,test,vi} from 'vitest';
import {createApp,nextTick} from 'vue';
import ReviewPanel from './ReviewPanel.vue';

// PF-MR2-05 C: a role changed after the boundary was saved. Synthetic transcript only.
let app;
const mediaId='22222222-2222-4222-8222-222222222222';
async function settle(){for(let i=0;i<20;i++){await Promise.resolve();await nextTick();}}
afterEach(()=>{app?.unmount();app=null;vi.unstubAllGlobals();vi.restoreAllMocks();});
const seg=(id,role,startMs,endMs)=>({id,role,startMs,endMs,text:`合成 ${id}`});
const json=body=>({ok:true,status:200,json:async()=>body,text:async()=>JSON.stringify(body)});
const button=label=>[...document.querySelectorAll('button')].find(item=>item.textContent.includes(label));
const title=()=>document.querySelector('[data-outline-digest-title]').textContent;

function mount(transcript,handler){
  vi.stubGlobal('fetch',vi.fn(async(url,options={})=>{
    const path=String(url),method=options.method||'GET';
    const custom=await handler(path,method,options);if(custom)return custom;
    const body=path.endsWith(`/media/${mediaId}/materials`)?{revision:0,materials:[]}:[];
    return json(body);
  }));
  document.body.innerHTML='<div id="role-check"></div>';
  app=createApp(ReviewPanel,{token:'fixture-token',mediaId,transcript});app.mount('#role-check');
}

test('a question segment that is now "me" is refused locally; re-suggesting fixes it and only the save writes',async()=>{
  // x was the interviewer when q-2 was saved; the user then changed it to ME in the transcript.
  const transcript={revision:2,current_revision:2,segments:[seg('i1','INTERVIEWER',0,3000),seg('m1','ME',3100,20000),
    seg('x','ME',1758000,1758800),seg('m2','ME',1759000,1790000)]};
  let outline={revision:1,transcript_revision:2,bound_transcript_revision:2,groups:[
    {id:'q-1',question_ids:['i1'],answer_ids:['m1']},{id:'q-2',question_ids:['x'],answer_ids:['m2']}]};
  const puts=[];
  mount(transcript,(path,method,options)=>{
    if(path.endsWith('/outline')&&method==='PUT'){
      const body=JSON.parse(options.body);puts.push(body);
      outline={revision:2,transcript_revision:2,bound_transcript_revision:2,groups:body.groups};
      return json({source_id:'source',...outline});
    }
    if(path.endsWith('/outline'))return json(outline);
    return null;
  });
  await settle();
  expect(title()).toContain('题目边界：已保存修订 1');
  expect(document.querySelector('[data-outline-dirty]')).toBeNull();

  button('保存边界修订').click();await settle();
  const alert=document.querySelector('.review [role="alert"]').textContent;
  expect(alert).toContain('29:18 的句段现在是“我”，不能作为 q-2 的问题');
  expect(alert).toContain('按当前角色重新建议');
  expect(puts).toHaveLength(0);

  button('按当前角色重新建议').click();await settle();
  expect(puts).toHaveLength(0);
  expect(document.querySelector('[data-outline-dirty]').textContent).toContain('有未保存的修改');
  expect(title()).toContain('题目边界：已保存修订 1');

  button('保存边界修订').click();await settle();
  expect(puts).toHaveLength(1);
  expect(puts[0].groups).toEqual([{id:'q-1',question_ids:['i1'],answer_ids:['m1','x','m2']}]);
  expect(title()).toContain('题目边界：已保存修订 2');
  expect(document.querySelector('[data-outline-dirty]')).toBeNull();
});

test('editing one assignment marks the saved boundary as changed until it is saved',async()=>{
  const transcript={revision:1,current_revision:1,segments:[seg('i1','INTERVIEWER',0,3000),seg('m1','ME',3100,9000),
    seg('i2','INTERVIEWER',9100,12000),seg('m2','ME',12100,20000)]};
  const outline={revision:3,transcript_revision:1,bound_transcript_revision:1,groups:[
    {id:'q-1',question_ids:['i1'],answer_ids:['m1']},{id:'q-2',question_ids:['i2'],answer_ids:['m2']}]};
  mount(transcript,path=>path.endsWith('/outline')?json(outline):null);
  await settle();
  expect(document.querySelector('[data-outline-dirty]')).toBeNull();
  const select=document.querySelector('select[aria-label="m2 归属"]');
  select.value='unassigned';select.dispatchEvent(new Event('change',{bubbles:true}));await settle();
  expect(document.querySelector('[data-outline-dirty]').textContent).toContain('有未保存的修改');
  select.value='answer';select.dispatchEvent(new Event('change',{bubbles:true}));await settle();
  expect(document.querySelector('[data-outline-dirty]')).toBeNull();
});

test('the server 400 for a bad assignment reads as Chinese with the raw text kept',async()=>{
  const transcript={revision:1,current_revision:1,segments:[seg('i1','INTERVIEWER',0,3000),seg('m1','ME',3100,9000)]};
  mount(transcript,(path,method)=>{
    if(path.endsWith('/outline')&&method==='PUT')return {ok:false,status:400,json:async()=>({}),text:async()=>'{"status":400,"message":"invalid answer assignment"}'};
    if(path.endsWith('/outline'))return json({revision:0,transcript_revision:1,bound_transcript_revision:0,groups:[]});
    return null;
  });
  await settle();
  button('保存边界修订').click();await settle();
  const alert=document.querySelector('.review [role="alert"]').textContent;
  expect(alert).toContain('被设为“回答”，但它现在不是“我”');
  expect(alert).toContain('（invalid answer assignment）');
  expect(alert.startsWith('400')).toBe(false);
});

// PF-MR2-06 A-5: the user may put a 待确认 segment into a group by hand; the page no longer refuses it.
test('a pending segment can be put into an answer slot by hand and saved; the digest says so',async()=>{
  const transcript={revision:1,current_revision:1,segments:[seg('i1','INTERVIEWER',0,3000),seg('m1','ME',3100,9000),
    seg('i2','INTERVIEWER',9100,9800),seg('u1','UNKNOWN',9900,20000)]};
  let outline={revision:0,transcript_revision:1,bound_transcript_revision:0,groups:[]};
  const puts=[];
  mount(transcript,(path,method,options)=>{
    if(path.endsWith('/outline')&&method==='PUT'){
      const body=JSON.parse(options.body);puts.push(body);
      outline={revision:1,transcript_revision:1,bound_transcript_revision:1,groups:body.groups};
      return json({source_id:'source',...outline});
    }
    if(path.endsWith('/outline'))return json(outline);
    return null;
  });
  await settle();
  expect(document.querySelector('[data-outline-pending-outside]').textContent).toContain('另有 1 段待确认未归组');
  const kind=document.querySelector('select[aria-label="u1 归属"]');
  kind.value='answer';kind.dispatchEvent(new Event('change',{bubbles:true}));await settle();
  const group=document.querySelector('input[aria-label="u1 题组"]');
  group.value='q-2';group.dispatchEvent(new Event('input',{bubbles:true}));await settle();
  expect(document.querySelector('[data-outline-pending-outside]')).toBeNull();
  const first=document.querySelector('[data-digest-group]');
  expect(first.dataset.digestGroup).toBe('q-2');
  expect(first.querySelector('[data-flag="pending_role"]').textContent).toBe('含待确认句段');
  button('保存边界修订').click();await settle();
  expect(document.querySelector('.review [role="alert"]')).toBeNull();
  expect(puts).toHaveLength(1);
  expect(puts[0].groups).toEqual([{id:'q-1',question_ids:['i1'],answer_ids:['m1']},{id:'q-2',question_ids:['i2'],answer_ids:['u1']}]);
});

test('a group with answers but no question is refused locally with its id',async()=>{
  const transcript={revision:1,current_revision:1,segments:[seg('i1','INTERVIEWER',0,3000),seg('m1','ME',3100,9000),seg('m2','ME',9100,12000)]};
  const puts=[];
  mount(transcript,(path,method)=>{
    if(path.endsWith('/outline')&&method==='PUT'){puts.push(1);return json({});}
    if(path.endsWith('/outline'))return json({revision:0,transcript_revision:1,bound_transcript_revision:0,groups:[]});
    return null;
  });
  await settle();
  const group=document.querySelector('input[aria-label="m2 题组"]');
  group.value='q-9';group.dispatchEvent(new Event('input',{bubbles:true}));await settle();
  button('保存边界修订').click();await settle();
  expect(document.querySelector('.review [role="alert"]').textContent).toContain('题组 q-9 没有问题段');
  expect(puts).toHaveLength(0);
});
