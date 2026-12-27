import {afterEach,expect,test,vi} from 'vitest';
import {createApp,nextTick} from 'vue';
import {readFileSync} from 'node:fs';
import {resolve} from 'node:path';
import ReviewPanel from './ReviewPanel.vue';

// PF-UI-05 F1/F3 on the review column. Synthetic transcripts only.
let app;
const mediaId='55555555-5555-4555-8555-555555555555';
const RUNNING_SAVE_CONFIRM='正在生成的复盘会因为输入变化而失败，仍然保存吗？';
async function settle(){for(let i=0;i<20;i++){await Promise.resolve();await nextTick();}}
afterEach(()=>{app?.unmount();app=null;vi.unstubAllGlobals();vi.restoreAllMocks();});
const seg=(id,role,startMs,endMs)=>({id,role,startMs,endMs,text:`合成 ${id}`});
const json=body=>({ok:true,status:200,json:async()=>body,text:async()=>JSON.stringify(body)});
const button=label=>[...document.querySelectorAll('button')].find(item=>item.textContent.trim()===label);
const generate=()=>[...document.querySelectorAll('button')].find(item=>item.textContent.includes('生成新报告'));
const blocker=key=>document.querySelector(`[data-generate-blocker="${key}"]`);

function mount(transcript,handler,extra={}){
  vi.stubGlobal('fetch',vi.fn(async(url,options={})=>{
    const path=String(url),method=options.method||'GET';
    const custom=await handler(path,method,options);if(custom)return custom;
    const body=path.endsWith(`/media/${mediaId}/materials`)?{revision:0,materials:[]}:[];
    return json(body);
  }));
  document.body.innerHTML='<div id="save-feedback"></div>';
  app=createApp(ReviewPanel,{token:'fixture-token',mediaId,transcript,...extra});app.mount('#save-feedback');
}
function longTranscript(count){
  const segments=[];
  for(let index=0;index<count;index++)segments.push(seg(`s${index}`,index%2===0?'INTERVIEWER':'ME',index*1000,index*1000+900));
  return {revision:3,current_revision:3,segments};
}
const ready={revision:2,current_revision:2,segments:[seg('i1','INTERVIEWER',0,3000),seg('m1','ME',3100,9000)]};
const savedOutline=()=>({revision:1,transcript_revision:2,bound_transcript_revision:2,groups:[{id:'q-1',question_ids:['i1'],answer_ids:['m1']}]});

test('V1: with 400+ segments the save result is written next to 保存边界修订, for a failure and for a success',async()=>{
  const transcript=longTranscript(402);
  let outline={revision:0,transcript_revision:3,bound_transcript_revision:0,groups:[]},fail=true;
  const puts=[];
  mount(transcript,(path,method,options)=>{
    if(path.endsWith('/outline')&&method==='PUT'){
      const body=JSON.parse(options.body);puts.push(body);
      if(fail)return {ok:false,status:409,json:async()=>({}),text:async()=>'{"status":409,"message":"OUTLINE_REVISION_CONFLICT"}'};
      outline={revision:1,transcript_revision:3,bound_transcript_revision:3,groups:body.groups};
      return json({source_id:'source',...outline});
    }
    if(path.endsWith('/outline'))return json(outline);
    return null;
  });
  await settle();
  const confirm=vi.spyOn(window,'confirm');
  expect(document.querySelectorAll('[data-outline-editor] .review-edit').length).toBeGreaterThanOrEqual(400);
  const statusNextToSave=()=>button('保存边界修订').closest('[data-outline-save-bar]')?.querySelector('[data-outline-save-status]');

  button('保存边界修订').click();await settle();
  expect(puts).toHaveLength(1);
  const failed=statusNextToSave();
  expect(failed).toBeTruthy();
  expect(failed.getAttribute('role')).toBe('alert');
  expect(failed.textContent).toContain('题目边界或转写已被更新');
  expect(failed.textContent).toContain('OUTLINE_REVISION_CONFLICT');
  // The message at the top of the column stays where it was.
  expect(document.querySelector('.review [role="alert"]').textContent).toContain('题目边界或转写已被更新');

  fail=false;
  button('保存边界修订').click();await settle();
  expect(puts).toHaveLength(2);
  const saved=statusNextToSave();
  expect(saved.getAttribute('role')).toBe('status');
  expect(saved.textContent).toContain('题目边界修订 1 已保存（绑定转写修订 3）');
  expect(document.body.textContent).toContain('题目边界已保存为修订 1');
  // No review is running, so nothing asks first.
  expect(confirm).not.toHaveBeenCalled();
});

test('V1: a refusal found before the request is also written next to the button',async()=>{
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
  expect(puts).toHaveLength(0);
  const status=button('保存边界修订').closest('[data-outline-save-bar]').querySelector('[data-outline-save-status]');
  expect(status.getAttribute('role')).toBe('alert');
  expect(status.textContent).toContain('题组 q-9 没有问题段');
});

test('V2: the footer holding both outline buttons is the last, sticky element of the editor',async()=>{
  mount(longTranscript(40),path=>path.endsWith('/outline')?json({revision:0,transcript_revision:3,bound_transcript_revision:0,groups:[]}):null);
  await settle();
  const bar=document.querySelector('[data-outline-save-bar]');
  expect(bar).not.toBeNull();
  expect(bar.classList.contains('outline-save-bar')).toBe(true);
  expect(bar.contains(button('保存边界修订'))).toBe(true);
  expect(bar.contains(button('按当前角色重新建议'))).toBe(true);
  // Last child of the editor body: it stays pinned over every segment row and parent field.
  expect(bar.parentElement.lastElementChild).toBe(bar);
  expect(bar.closest('details').hasAttribute('data-outline-editor')).toBe(true);
  const css=readFileSync(resolve('apps/web/src/style.css'),'utf8');
  const rule=css.match(/\.outline-save-bar\s*\{([^}]*)\}/);
  expect(rule?.[1]).toMatch(/position:\s*sticky/);
  expect(rule?.[1]).toMatch(/bottom:\s*0/);
  // A plain details clips with overflow:hidden, which turns sticky off; the editor must not.
  const editor=css.match(/details\.outline-editor\s*\{([^}]*)\}/);
  expect(editor?.[1]).toMatch(/overflow:\s*clip/);
});

test('V4: everything satisfied leaves 生成新报告 clickable with no reason shown',async()=>{
  const posts=[];
  mount(ready,(path,method)=>{
    if(path.endsWith('/outline'))return json(savedOutline());
    if(method==='POST'){posts.push(path);return {ok:true,status:202,json:async()=>({task_id:'x',status:'QUEUED'})};}
    return null;
  });
  await settle();
  expect(generate().disabled).toBe(false);
  expect(document.querySelector('[data-generate-blockers]')).toBeNull();
  generate().click();await settle();
  expect(posts).toHaveLength(1);
});

test('V4-1: an unsaved transcript draft disables 生成新报告 with a visible reason',async()=>{
  const posts=[];
  mount(ready,(path,method)=>{
    if(path.endsWith('/outline'))return json(savedOutline());
    if(method==='POST'){posts.push(path);return json({task_id:'x',status:'QUEUED'});}
    return null;
  },{transcriptDirty:true});
  await settle();
  expect(generate().disabled).toBe(true);
  expect(blocker('transcript-dirty').textContent).toContain('转写有未保存的改动');
  expect(document.querySelector('[data-generate-blockers]').hidden).toBe(false);
  generate().click();await settle();
  expect(posts).toHaveLength(0);
});

test('V4-2: an unsaved outline edit disables 生成新报告 with a visible reason',async()=>{
  mount(ready,path=>path.endsWith('/outline')?json(savedOutline()):null);
  await settle();
  expect(generate().disabled).toBe(false);
  const select=document.querySelector('select[aria-label="m1 归属"]');
  select.value='unassigned';select.dispatchEvent(new Event('change',{bubbles:true}));await settle();
  expect(generate().disabled).toBe(true);
  expect(blocker('outline-dirty').textContent).toContain('题目边界有未保存的改动');
  select.value='answer';select.dispatchEvent(new Event('change',{bubbles:true}));await settle();
  expect(generate().disabled).toBe(false);
  expect(blocker('outline-dirty')).toBeNull();
});

test('V4-3: an unconfirmed or stale outline disables 生成新报告 with visible text and keeps the title',async()=>{
  mount(ready,path=>path.endsWith('/outline')?json({revision:0,transcript_revision:2,bound_transcript_revision:0,groups:[]}):null);
  await settle();
  expect(generate().disabled).toBe(true);
  expect(generate().title).toContain('请先确认题目边界再生成复盘');
  expect(blocker('outline-missing').textContent).toContain('请先确认题目边界再生成复盘');
  app.unmount();app=null;

  mount(ready,path=>path.endsWith('/outline')?json({...savedOutline(),bound_transcript_revision:1}):null);
  await settle();
  expect(generate().disabled).toBe(true);
  expect(generate().title).toContain('题目边界基于旧的转写修订，请先重新保存题目边界');
  expect(blocker('outline-stale').textContent).toContain('题目边界基于旧的转写修订');
});

test('V4-4: a queued or running review of this session disables 生成新报告 with a visible reason',async()=>{
  for(const status of ['QUEUED','RUNNING']){
    mount(ready,(path,method)=>{
      if(path.endsWith('/outline'))return json(savedOutline());
      if(path.endsWith('/review')&&method==='GET')return json([{task_id:'t-1',status,source_revision:2,outline_revision:1,stale:false}]);
      return null;
    });
    await settle();
    expect(generate().disabled,status).toBe(true);
    expect(blocker('review-active').textContent,status).toContain('已有复盘任务在排队或运行');
    app.unmount();app=null;
  }
});

test('V5: with a running review 保存边界修订 asks first; cancel sends nothing, confirm saves',async()=>{
  let outline=savedOutline();
  const puts=[];
  mount(ready,(path,method,options)=>{
    if(path.endsWith('/outline')&&method==='PUT'){
      const body=JSON.parse(options.body);puts.push(body);
      outline={revision:outline.revision+1,transcript_revision:2,bound_transcript_revision:2,groups:body.groups};
      return json({source_id:'source',...outline});
    }
    if(path.endsWith('/outline'))return json(outline);
    if(path.endsWith('/review')&&method==='GET')return json([{task_id:'t-run',status:'RUNNING',source_revision:2,outline_revision:1,stale:false}]);
    return null;
  });
  await settle();
  const confirm=vi.spyOn(window,'confirm').mockReturnValue(false);
  button('保存边界修订').click();await settle();
  expect(confirm).toHaveBeenCalledTimes(1);
  expect(confirm.mock.calls[0][0]).toBe(RUNNING_SAVE_CONFIRM);
  expect(puts).toHaveLength(0);
  confirm.mockReturnValue(true);
  button('保存边界修订').click();await settle();
  expect(confirm).toHaveBeenCalledTimes(2);
  expect(puts).toHaveLength(1);
});
