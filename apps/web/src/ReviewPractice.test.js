import {afterEach,expect,test,vi} from 'vitest';
import {createApp,nextTick} from 'vue';
import {readFileSync} from 'node:fs';
import ReviewPanel from './ReviewPanel.vue';

const fixture=JSON.parse(readFileSync('packages/contracts/practice-review-cases.json','utf8'));
let app;
async function settle(){for(let index=0;index<20;index++){await Promise.resolve();await nextTick();}}
afterEach(()=>{app?.unmount();app=null;vi.unstubAllGlobals();});

async function mountPractice({kind='variant',old=false}={}){
  const questions=structuredClone(fixture.draft.questions).map(question=>({...question,status:'too_brief',
    question_refs:question.question_refs.map(ref=>({...ref,...fixture.segments.find(segment=>segment.id===ref.segment_id)}))}));
  questions[0].practice_card.practice_kind=kind;
  if(old)for(const question of questions){delete question.practice_card.practice_kind;delete question.practice_card.not_repeat_of;
    delete question.practice_card.practice_targets;delete question.practice_card.follow_up_deeper;}
  const saved=new Map(),writes=[];
  let stale=false,conflict=false;
  vi.stubGlobal('fetch',vi.fn(async(url,options={})=>{
    const path=String(url),method=options.method||'GET';
    if(method!=='GET'){
      const body=JSON.parse(options.body);writes.push({path,method,body});
      if(conflict)return {ok:false,status:409,text:async()=>'PRACTICE_REVISION_CONFLICT'};
      const id=path.split('/').at(-1),entry={question_id:id,revision:(saved.get(id)?.revision||0)+1,text:body.text};
      saved.set(id,entry);stale=true;
      return {ok:true,status:200,json:async()=>entry};
    }
    const body=path.endsWith('/outline')?{revision:1,groups:fixture.groups}:
      path.endsWith('/media/media/materials')?{revision:0,materials:[]}:
      path.endsWith('/materials')?[]:
      path.endsWith('/practice')?[...saved.values()]:
      path.endsWith('/review/task')?{task_id:'task',status:'SUCCEEDED',stale,practice_editable:true,
        report:{questions,materials:[],unassigned_refs:[],summary:{preparation:[0,1],preparation_top:[0,1],
          verification:[],coverage:{covered:0,gapped:0},distribution:'2 题：过短 2',conclusion:'文字准备优先 Q1、Q2。'}}}:
      [{task_id:'task',status:'SUCCEEDED',source_revision:1,outline_revision:1,stale}];
    return {ok:true,status:200,json:async()=>structuredClone(body)};
  }));
  document.body.innerHTML='<div id="practice-flow"></div>';
  app=createApp(ReviewPanel,{token:'synthetic-only',mediaId:'media',transcript:{revision:1,current_revision:1,segments:[]}});
  app.mount('#practice-flow');await settle();
  document.querySelector('.review-history button').click();await settle();
  return {saved,writes,conflict:()=>{conflict=true;}};
}

test.each(Object.entries(fixture.kinds))('the actual practice card identifies %s in Chinese with its source',async(kind,label)=>{
  await mountPractice({kind});
  const card=document.querySelector('.practice-card');
  expect(card.textContent).toContain(`练习类型：${label}`);
  expect(card.textContent).toContain('原题定位：00:00');
  expect(card.textContent).not.toContain('seg-q1');
  expect(card.textContent).toContain('针对缺口：缺口 1「故障处理细节待核查」；缺口 2「结果证据尚未核对」');
  expect(card.textContent).toContain('答不出就问自己这条：'+fixture.draft.questions[0].practice_card.follow_up_deeper);
});

test('old cards remain readable without invented type or original-question metadata',async()=>{
  await mountPractice({old:true});
  const card=document.querySelector('.practice-card');
  expect(card.textContent).toContain('类型未记录');
  expect(card.textContent).toContain('原题未记录');
  expect(card.textContent).toContain(fixture.draft.questions[0].practice_card.follow_up);
  expect(card.textContent).not.toContain('针对缺口：');
  expect(card.textContent).not.toContain('答不出就问自己这条：');
});

test('save Q1 then Q2 without creating a model job; a 409 keeps the draft and stored revision',async()=>{
  const flow=await mountPractice();
  async function edit(id,text){
    const field=document.querySelector(`textarea[aria-label="${id} 文字练习稿"]`);
    field.value=text;field.dispatchEvent(new Event('input',{bubbles:true}));await settle();
    return document.querySelector(`[data-q-index="${id==='q-1'?1:2}"] .practice-foot button`);
  }
  (await edit('q-1','第一题文字准备稿')).click();await settle();
  expect(flow.saved.get('q-1').revision).toBe(1);
  expect(document.body.textContent).toContain('这份报告对应旧输入');
  const second=await edit('q-2','第二题文字准备稿');
  expect(second.disabled).toBe(false);
  second.click();await settle();
  expect(flow.saved.get('q-2').revision).toBe(1);
  expect(flow.writes.map(item=>item.body.expected_revision)).toEqual([0,0]);
  expect(flow.writes.every(item=>item.method==='PUT')).toBe(true);
  flow.conflict();
  (await edit('q-1','冲突时不能覆盖')).click();await settle();
  expect(flow.writes.at(-1).body.expected_revision).toBe(1);
  expect(flow.saved.get('q-1')).toMatchObject({revision:1,text:'第一题文字准备稿'});
  expect(document.querySelector('textarea[aria-label="q-1 文字练习稿"]').value).toBe('冲突时不能覆盖');
  expect(document.querySelector('[role="alert"]').textContent).toMatch(/未覆盖.*刷新.*来源/);
});
