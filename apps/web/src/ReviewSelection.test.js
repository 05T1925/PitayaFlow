import {afterEach,expect,test,vi} from 'vitest';
import {createApp,h,nextTick,reactive} from 'vue';
import ReviewPanel from './ReviewPanel.vue';

let app;
afterEach(()=>{app?.unmount();app=null;vi.unstubAllGlobals();vi.useRealTimers();});
async function settle(){for(let i=0;i<16;i++)await nextTick();}
const json=body=>({ok:true,json:async()=>body});
const summary=id=>({task_id:id,status:'SUCCEEDED',source_revision:2,outline_revision:1,stale:false});
const target={mediaId:'media',taskId:'A',questionId:'q-1'};
function detail(id,text=id){
  return {...summary(id),practice_editable:true,report:{
    source_revision:2,materials:[],unassigned_refs:[],
    questions:[{id:'q-1',status:'answered',question_refs:[{segment_id:'s',start_ms:1250,text}],
      answer_refs:[],covered_points:[],gaps:[]}],
    summary:{preparation:[0],preparation_top:[0],verification:[],conclusion:text},
  }};
}
async function mount({initialTarget=null,history=()=>[summary('A'),summary('B')],read=detail,write}={}){
  const onSeek=vi.fn(),onTargetConsumed=vi.fn();
  const props=reactive({initialTarget,token:'fixture',mediaId:'media',onSeek,onTargetConsumed,
    transcript:{revision:2,current_revision:2,segments:[]}});
  vi.stubGlobal('fetch',vi.fn(async(path,options)=>{
    if(options.method==='PUT'||path.endsWith('/export'))return write(path);
    if(path.endsWith('/outline'))return json({revision:1,groups:[]});
    if(path.endsWith('/media/media/materials'))return json({revision:0,materials:[]});
    if(path.endsWith('/materials')||path.endsWith('/practice'))return json([]);
    if(path.endsWith('/review'))return json(await history());
    return json(await read(path.split('/').at(-1)));
  }));
  document.body.innerHTML='<div id="subject"></div>';
  app=createApp({render:()=>h(ReviewPanel,{...props})});
  app.mount('#subject');await settle();
  return props;
}
const select=index=>document.querySelectorAll('.review-history button')[index].click();
const result=()=>document.querySelector('.review-result');
const conclusion=()=>document.querySelector('[data-review-conclusion]')?.textContent;

test('a late first request for A and a late B error cannot replace the newer choice of A',async()=>{
  const first=Promise.withResolvers(),second=Promise.withResolvers();
  const read=vi.fn().mockReturnValueOnce(first.promise).mockReturnValueOnce(second.promise)
    .mockReturnValueOnce(detail('A','当前选择')).mockRejectedValueOnce(new Error('读取失败'));
  await mount({read});
  select(0);select(1);select(0);await settle();
  expect(conclusion()).toBe('当前选择');
  first.resolve(detail('A','已过时'));second.reject(new Error('已过时'));await settle();
  expect(conclusion()).toBe('当前选择');
  expect(document.body.textContent).not.toContain('已过时');
  select(1);await nextTick();
  expect(result()).toBeNull();
  await settle();
  expect(document.querySelector('[role="alert"]').textContent).toContain('读取失败');
  expect(result()).toBeNull();
});

test('the workbench opens the matching current question and seeks once',async()=>{
  const props=await mount({initialTarget:target});
  expect(props.onTargetConsumed).toHaveBeenCalledTimes(1);
  expect(props.onSeek).toHaveBeenCalledExactlyOnceWith({startMs:1250});
  expect(document.querySelector('.is-active-question').dataset.qIndex).toBe('1');
});

test.each(['stale','revision','wrong-task'])('the workbench refuses a changed detail (%s) after listing a current report',async(change)=>{
  const item=detail('A');
  if(change==='stale')item.stale=true;
  if(change==='revision')item.report.source_revision=1;
  if(change==='wrong-task')item.task_id='B';
  const props=await mount({initialTarget:target,read:()=>item});
  expect(props.onSeek).not.toHaveBeenCalled();
  expect(result()).toBeNull();
  expect(document.body.textContent).toMatch(/报告已变化|报告版本不匹配/);
});

test('manual choice supersedes pending workbench navigation including its seek and notice',async()=>{
  const delayed=Promise.withResolvers();
  const props=await mount({initialTarget:target,read:id=>id==='A'?delayed.promise:detail(id)});
  select(1);await settle();
  delayed.resolve(detail('A'));await settle();
  expect(conclusion()).toBe('B');
  expect(props.onSeek).not.toHaveBeenCalled();
  expect(document.body.textContent).not.toContain('报告已变化');
});

test('a terminal poll cannot restore old history after a session change',async()=>{
  vi.useFakeTimers();
  const delayed=Promise.withResolvers();
  const history=vi.fn().mockReturnValueOnce([{...summary('A'),status:'RUNNING'}])
    .mockReturnValueOnce(delayed.promise).mockReturnValueOnce([summary('B')]);
  const props=await mount({history});
  await vi.advanceTimersByTimeAsync(1500);
  expect(history).toHaveBeenCalledTimes(2);
  props.token='new-session';await settle();
  delayed.resolve([summary('A')]);await settle();
  expect(document.querySelector('.review-history button').textContent).toContain('B ·');
});

test('pending exports and practice saves stay with the clicked report',async()=>{
  const copied=vi.fn(),download=Promise.withResolvers(),saved=Promise.withResolvers();
  vi.stubGlobal('navigator',{clipboard:{writeText:copied}});
  const write=vi.fn().mockReturnValueOnce(download.promise).mockReturnValueOnce(saved.promise);
  await mount({write});
  select(0);await settle();
  [...result().querySelectorAll('button')].find(el=>el.textContent.includes('复制文字报告')).click();
  select(1);await settle();
  download.resolve({ok:true,text:async()=>'A'});await settle();
  expect(write).toHaveBeenCalledWith('/api/v1/media/media/review/A/export');
  expect(copied).not.toHaveBeenCalled();
  const draft=result().querySelector('textarea');
  draft.value='合成练习稿';draft.dispatchEvent(new Event('input'));await nextTick();
  result().querySelector('.practice-foot button').click();
  select(0);await settle();
  saved.resolve(json({revision:1}));await settle();
  expect(write).toHaveBeenCalledWith('/api/v1/media/media/review/B/practice/q-1');
  expect(conclusion()).toBe('A');
  expect(result().textContent).not.toContain('这份报告对应旧输入');
});
