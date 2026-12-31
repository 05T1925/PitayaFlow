import {afterEach,beforeEach,expect,test,vi} from 'vitest';
import {createApp,nextTick} from 'vue';
import {readFileSync} from 'node:fs';
import {resolve} from 'node:path';
import VideoLearning from './VideoLearning.vue';
import {qaFocus} from './lib/video-qa.js';

// PF-LV-13 E: the model-answered questions inside UI-06's 问视频 card. Synthetic data only; no model.
const A='aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa',B='bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbbb';
const video=(id,title)=>({video_id:id,title,duration_ms:125000,source_version:3,status:'PUBLISHED',owner_id:2});
let app,routes,jobs,threads;
const response=(body,status=200)=>({ok:status>=200&&status<300,status,headers:{get:()=>null},json:async()=>structuredClone(body),text:async()=>JSON.stringify(body)});
const sleep=ms=>new Promise(done=>setTimeout(done,ms));
async function settle(){for(let i=0;i<20;i++){await Promise.resolve();await nextTick();}await sleep(0);}
async function until(predicate,label){
  for(let round=0;round<200;round++){await settle();if(predicate())return;await sleep(5);}
  throw new Error(`timed out waiting for ${label}; panel: ${qa()?.textContent}`);
}
function mount(token='synthetic-session'){
  document.body.innerHTML='<div id="root"></div>';
  app=createApp(VideoLearning,{token,playerReady:true,qaPollMs:1});app.mount('#root');
}
const qa=()=>document.querySelector('.vd-qa');
const qaText=()=>qa()?.textContent??'';
const qaButton=label=>[...document.querySelectorAll('.vd-qa button')].find(item=>item.textContent.trim()===label);
const card=title=>[...document.querySelectorAll('.video-learning .media-list button')].find(item=>item.textContent.includes(title));
const calls=key=>fetch.mock.calls.filter(call=>`${call[1]?.method||'GET'} ${String(call[0])}`===key).length;
async function open(title='合成公开 A'){card(title).click();await settle();}
async function type(value){const input=qa().querySelector('input');input.value=value;input.dispatchEvent(new Event('input',{bubbles:true}));await settle();}
async function ask(value,label='提问'){await type(value);qaButton(label).click();await settle();}

const citation=(start,text='合成片段 7',origin='SYNTHETIC_SCRIPT')=>({unit_id:`u${start}`,start_ms:start,end_ms:start+900,source_type:'NARRATION',origin,text});
const sentence=(text,start=1200,quote)=>({text,citations:[citation(start,quote)]});
function turn(id,no,question,status,sentences=[],extra={}){
  const answered=status==='ANSWERED'||status==='NO_EVIDENCE';
  return {turn_id:id,turn_no:no,question,job_id:`job-${id}`,status,feedback:null,
    ...(answered?{answer:{status,sentences,uncited_sentence_dropped:0,video_id:A,source_version:3}}:{}),...extra};
}
const thread=(id,turns,extra={})=>({thread_id:id,video_id:A,source_version:3,current_version:3,read_only:false,notice:null,turns,...extra});
/**
 * One question that is accepted as job-{key} in thread-{key}. The job state is a status string, or an HTTP
 * status number the poll answers with; the thread shows PENDING until the job has a terminal status.
 */
function question(key,text,finished){
  jobs[`job-${key}`]='RUNNING';
  const ended=()=>['SUCCEEDED','FAILED','CANCELLED'].includes(jobs[`job-${key}`]);
  threads[`thread-${key}`]=()=>thread(`thread-${key}`,[ended()?finished(text):turn(`turn-${key}`,1,text,'PENDING')]);
}
function serve(videoId,version=3){
  routes[`GET /api/v1/videos/${videoId}/segments?sourceVersion=${version}`]=()=>response([{segment_id:7,video_id:videoId,source_version:version,start_ms:100,end_ms:1000,source_type:'NARRATION',origin:'SYNTHETIC_SCRIPT',text:'合成片段 7'}]);
  routes[`GET /api/v1/videos/${videoId}/danmu/window?sourceVersion=${version}&afterMs=0&afterId=0&limit=200`]=()=>response({items:[],has_more:false,next_after_ms:0,next_after_id:0,revision:0});
}
beforeEach(()=>{
  jobs={};threads={};
  routes={'GET /api/v1/videos':()=>response([video(A,'合成公开 A'),video(B,'合成公开 B')]),'GET /api/v1/videos/mine':()=>response([])};
  serve(A);serve(B);
  vi.spyOn(HTMLMediaElement.prototype,'play').mockResolvedValue();
  vi.spyOn(HTMLMediaElement.prototype,'pause').mockImplementation(()=>{});
  vi.spyOn(HTMLMediaElement.prototype,'load').mockImplementation(()=>{});
  globalThis.Element.prototype.scrollIntoView=vi.fn();
  vi.stubGlobal('fetch',vi.fn(async(url,options={})=>{
    const path=String(url),method=options.method||'GET',key=`${method} ${path}`;
    if(routes[key])return routes[key](options);
    if(method==='POST'&&path===`/api/v1/videos/${A}/qa`){
      const body=JSON.parse(options.body);
      const found=Object.keys(threads).find(name=>threads[name]().turns.some(item=>item.question===body.question));
      if(!found)throw new Error(`no fixture for question ${body.question}`);
      const key=found.slice('thread-'.length);
      return response({job_id:`job-${key}`,task_id:`job-${key}`,thread_id:found,turn_id:`turn-${key}`,turn_no:1,status:'QUEUED'},202);
    }
    const job=path.match(/^\/api\/v1\/jobs\/(job-[\w-]+)$/);
    if(method==='GET'&&job&&jobs[job[1]]!==undefined){
      const state=jobs[job[1]];
      if(typeof state==='number')return response({status:state,code:'X'},state);
      return response({task_id:job[1],subject_kind:'PUBLIC_VIDEO',operation:'VIDEO_QA',video_id:A,source_version:3,status:state});
    }
    const read=path.match(new RegExp(`^/api/v1/videos/${A}/qa/threads/(thread-[\\w-]+)$`));
    if(method==='GET'&&read&&threads[read[1]])return response(threads[read[1]]());
    throw new Error(`unexpected ${key}`);
  }));
});
afterEach(()=>{app?.unmount();app=null;delete globalThis.Element.prototype.scrollIntoView;delete globalThis.__pfQaXss;vi.restoreAllMocks();vi.unstubAllGlobals();});

test('course study jumps to QA and seeds its range from the two-hour player position',async()=>{
  const {default:CourseStudy}=await import('./features/workbench/CourseStudy.vue');
  const source={id:A,isReal:true,source_version:3,mediaKind:'MP3',
    rawRef:{...video(A,'两小时分享'),media_kind:'MP3',duration_ms:7200000}};
  document.body.innerHTML='<div id="root"></div>';
  app=createApp(CourseStudy,{token:'synthetic-session',source,positionMs:7170000});
  app.mount('#root');await settle();
  const anchor=[...document.querySelectorAll('[data-course-study-anchors] button')].find(button=>button.textContent==='证据问答');
  const scroll=vi.fn();
  qa().parentElement.scrollIntoView=scroll;
  anchor.click();await settle();
  expect(scroll).toHaveBeenCalledTimes(1);
  qaButton('指定时段').click();await settle();
  expect(qa().querySelector('[aria-label="提问起点"]').value).toBe('119:00');
  expect(qa().querySelector('[aria-label="提问终点"]').value).toBe('120:00');
});

test('focus uses transcript minute stamps with explicit millisecond limits',()=>{
  expect(qaFocus('119:00','120:00',7200000)).toEqual({startMs:7140000,endMs:7200000});
  expect(qaFocus('00:01.23','00:02.001',3000)).toEqual({startMs:1230,endMs:2001});
  for(const [from,to] of [['','01:00'],['00:60','02:00'],['01:00','01:00'],['00:00','05:00.001'],['xx:00','03:00']]){
    expect(qaFocus(from,to,7200000)).toBeNull();
  }
});

test('focus stays fixed during playback, sends the time span only for a new thread and guards follow-up',async()=>{
  const sent=[];
  const focus={startMs:95000,endMs:125000};
  routes[`POST /api/v1/videos/${A}/qa`]=options=>{
    sent.push(JSON.parse(options.body));
    return response({job_id:'job-part',turn_id:'turn-part',thread_id:'thread-part'},202);
  };
  jobs['job-part']='SUCCEEDED';
  threads['thread-part']=()=>thread('thread-part',[turn('turn-part',1,'收尾','ANSWERED',[sentence('最后一句',110000)])],{focus});
  mount();await settle();await open();
  const media=document.querySelector('.video-learning video');
  const tick=async seconds=>{
    media.currentTime=seconds;
    media.dispatchEvent(new Event('timeupdate'));
    await settle();
  };
  await tick(117);
  qaButton('指定时段').click();await settle();
  const start=qa().querySelector('[aria-label="提问起点"]');
  const end=qa().querySelector('[aria-label="提问终点"]');
  expect(start.value).toBe('01:05');
  expect(end.value).toBe('02:05');
  await tick(12);
  expect(start.value).toBe('01:05');
  start.value='01:35';start.dispatchEvent(new Event('input',{bubbles:true}));await settle();
  qaButton('回听起点').click();await settle();
  expect(media.currentTime).toBe(95);
  await ask('收尾');
  await until(()=>qaText().includes('最后一句'),'scoped answer');
  expect(sent[0].focus).toEqual(focus);
  expect(qaText()).toContain('本次对话 · 01:35–02:05');
  await until(()=>!qaButton('追问').disabled||!qaText().includes('上一轮还在回答'),'turn finished');
  await ask('追问细节','追问');
  expect(sent[1].threadId).toBe('thread-part');
  expect(sent[1]).not.toHaveProperty('focus');
  await until(()=>!qaText().includes('上一轮还在回答'),'follow-up finished');
  qaButton('全片').click();await type('回到整课');
  expect(qaButton('追问').disabled).toBe(true);
  expect(qaText()).toContain('更换范围');
  qaButton('提问').click();await settle();
  expect(sent[2].threadId).toBeNull();
  expect(sent[2]).not.toHaveProperty('focus');
});

test('invalid interval blocks even Enter, empty focus never retries as full video',async()=>{
  routes[`POST /api/v1/videos/${A}/qa`]=()=>response({code:'QA_NO_TEXT_EVIDENCE'},409);
  mount();await settle();await open();
  qaButton('指定时段').click();await settle();
  const end=qa().querySelector('[aria-label="提问终点"]');
  end.value='02:06';end.dispatchEvent(new Event('input',{bubbles:true}));await type('这里说什么');
  expect(qaButton('提问').disabled).toBe(true);
  qa().querySelector('input').dispatchEvent(new KeyboardEvent('keydown',{key:'Enter',bubbles:true}));
  await settle();
  expect(calls(`POST /api/v1/videos/${A}/qa`)).toBe(0);
  expect(qa().querySelector('[role="alert"]').textContent).toContain('最多 5 分钟');
  end.value='01:00';end.dispatchEvent(new Event('input',{bubbles:true}));await settle();
  qaButton('提问').click();await settle();
  expect(qaText()).toContain('这一段没有讲解或画面文字');
  expect(calls(`POST /api/v1/videos/${A}/qa`)).toBe(1);
});

test('Q16 rapid questions: only the last question and its answer are ever shown',async()=>{
  question('a','第一问',text=>turn('turn-a',1,text,'ANSWERED',[sentence('旧问题的回答。')]));
  question('b','第二问',text=>turn('turn-b',1,text,'ANSWERED',[sentence('新问题的回答。')]));
  mount();await settle();await open();
  await ask('第一问');await until(()=>qaText().includes('第一问'),'first question');
  await ask('第二问');await until(()=>qaText().includes('第二问'),'second question');
  expect(qaText()).not.toContain('第一问');
  const pollsOfFirst=calls('GET /api/v1/jobs/job-a'),readsOfFirst=calls(`GET /api/v1/videos/${A}/qa/threads/thread-a`);
  jobs['job-a']='SUCCEEDED';
  await sleep(60);await settle();
  expect(qaText()).not.toContain('旧问题的回答');
  expect(calls(`GET /api/v1/videos/${A}/qa/threads/thread-a`)).toBe(readsOfFirst);
  expect(calls('GET /api/v1/jobs/job-a')).toBeLessThanOrEqual(pollsOfFirst+1);
  jobs['job-b']='SUCCEEDED';
  await until(()=>qaText().includes('新问题的回答。'),'second answer');
  expect(qaText()).not.toContain('旧问题的回答');
});

test('Q16 switching video drops the old thread and any answer still on its way',async()=>{
  question('a','第一问',text=>turn('turn-a',1,text,'ANSWERED',[sentence('旧视频的回答。')]));
  mount();await settle();await open();
  await ask('第一问');await until(()=>qaText().includes('回答生成中'),'pending turn');
  await open('合成公开 B');
  expect(document.querySelector('.vd-title').textContent).toBe('合成公开 B');
  expect(qaText()).not.toContain('第一问');
  const reads=calls(`GET /api/v1/videos/${A}/qa/threads/thread-a`);
  jobs['job-a']='SUCCEEDED';
  await sleep(60);await settle();
  expect(document.body.textContent).not.toContain('旧视频的回答');
  expect(calls(`GET /api/v1/videos/${A}/qa/threads/thread-a`)).toBe(reads);
});

test('Q21 refreshing the same version keeps the thread and its poll; a new version or a withdraw rebuilds the panel',async()=>{
  const pageButton=label=>[...document.querySelectorAll('.video-learning button')].find(item=>item.textContent.trim()===label);
  question('k','刷新前的问题',text=>turn('turn-k',1,text,'ANSWERED',[sentence('刷新后才到的回答。')]));
  mount();await settle();await open();
  await ask('刷新前的问题');await until(()=>qaText().includes('回答生成中'),'pending turn');
  // Same version: the panel load from 刷新视频 keeps the thread on screen and the poll alive.
  pageButton('刷新视频').click();await settle();
  expect(qaText()).toContain('刷新前的问题');
  jobs['job-k']='SUCCEEDED';
  await until(()=>qaText().includes('刷新后才到的回答。'),'answer that arrives after the refresh');

  // A new version of the same video: the panel is rebuilt and the old thread is gone.
  serve(A,4);
  routes['GET /api/v1/videos']=()=>response([{...video(A,'合成公开 A'),source_version:4},video(B,'合成公开 B')]);
  pageButton('刷新视频').click();await settle();
  expect(document.querySelector('.vd-meta').textContent).toContain('v4');
  expect(qa()).not.toBeNull();
  expect(qaText()).not.toContain('刷新前的问题');
  expect(qaText()).not.toContain('刷新后才到的回答。');

  // A withdraw: the author's own video leaves the published state, the 问视频 card and its thread go away,
  // and an answer that finishes afterwards shows up nowhere.
  app.unmount();jobs={};threads={};
  routes['GET /api/v1/videos']=()=>response([video(A,'合成公开 A')]);
  routes['GET /api/v1/videos/mine']=()=>response([video(A,'合成公开 A')]);
  routes[`GET /api/v1/videos/${A}/author-feedback?sourceVersion=3`]=()=>response({video_id:A,source_version:3,sampling:'合成',rule:'问号',disclaimer:'合成',groups:[]});
  routes[`POST /api/v1/videos/${A}/withdraw`]=()=>{
    routes['GET /api/v1/videos']=()=>response([]);
    routes['GET /api/v1/videos/mine']=()=>response([{...video(A,'合成公开 A'),status:'WITHDRAWN'}]);
    return response({...video(A,'合成公开 A'),status:'WITHDRAWN'});
  };
  question('w','撤回前的问题',text=>turn('turn-w',1,text,'ANSWERED',[sentence('撤回后才到的回答。')]));
  mount();await settle();await open();
  await ask('撤回前的问题');await until(()=>qaText().includes('回答生成中'),'pending turn before withdraw');
  pageButton('撤回发布').click();await settle();
  expect(document.body.textContent).toContain('此版本已撤回');
  expect(qa()).toBeNull();
  jobs['job-w']='SUCCEEDED';
  await sleep(60);await settle();
  expect(document.body.textContent).not.toContain('撤回后才到的回答。');
  expect(document.body.textContent).not.toContain('撤回前的问题');
});

test('Q17 HTML in the question, an answer sentence or a quote is shown as plain text',async()=>{
  const evil='<img src=x onerror="globalThis.__pfQaXss=1">';
  question('x',`<b>粗体</b>问题${evil}`,text=>turn('turn-x',1,text,'ANSWERED',[sentence(evil,1200,evil)]));
  mount();await settle();await open();
  await ask(`<b>粗体</b>问题${evil}`);
  jobs['job-x']='SUCCEEDED';
  await until(()=>qaText().includes('▶'),'answer with citation');
  expect(qa().querySelector('img')).toBeNull();
  expect(qa().querySelector('b')).toBeNull();
  expect(qaText()).toContain(evil);
  expect(qaText()).toContain('<b>粗体</b>问题');
  expect(globalThis.__pfQaXss).toBeUndefined();
  for(const file of ['VideoQa.vue','VideoLearning.vue']){
    expect(readFileSync(resolve('apps/web/src',file),'utf8')).not.toMatch(/v-html|innerHTML/);
  }
});

test('every sentence lists its citation time codes, and a click seeks the player there',async()=>{
  question('s','分片上传怎么做？',text=>turn('turn-s',1,text,'ANSWERED',[sentence('先切块。',1200),sentence('失败只重传一块。',2400,'自动转写原文')],{}));
  mount();await settle();await open();
  await ask('分片上传怎么做？');jobs['job-s']='SUCCEEDED';
  await until(()=>qaText().includes('失败只重传一块。'),'answer');
  const stamps=[...qa().querySelectorAll('.vd-time')].map(item=>item.textContent.trim());
  expect(stamps).toEqual(['▶ 00:01–00:02 · 合成片段','▶ 00:02–00:03 · 合成片段']);
  qa().querySelectorAll('.vd-time')[1].click();await settle();
  expect(document.querySelector('.video-learning video').currentTime).toBeCloseTo(2.4);
});

test('NO_EVIDENCE reads 无法回答／待核查 and offers the in-video search with the question',async()=>{
  question('n','视频讲了限流吗',text=>turn('turn-n',1,text,'NO_EVIDENCE',[]));
  routes[`GET /api/v1/videos/${A}/search?sourceVersion=3&q=${encodeURIComponent('视频讲了限流吗')}&mode=QUESTION`]=()=>response({items:[{segment_id:7,start_ms:100,end_ms:1000,origin:'SYNTHETIC_SCRIPT',snippet:'合成片段 7'}]});
  mount();await settle();await open();
  await ask('视频讲了限流吗');jobs['job-n']='SUCCEEDED';
  await until(()=>qaText().includes('无法回答／待核查'),'no evidence');
  expect(qaText()).not.toContain('与引用不符');
  qaButton('到视频内搜索').click();
  await until(()=>!document.getElementById('vd-side-panel-search').hidden&&document.querySelectorAll('.search-results li').length===1,'search results');
  expect(document.querySelector('.search-field input').value).toBe('视频讲了限流吗');
});

test.each(['ANSWERED','NO_EVIDENCE'])('shows citation conflicts separately from missing citations for %s',async status=>{
  question('filtered','限流阈值？',text=>{
    const result=turn('turn-filtered',1,text,status,status==='ANSWERED'?[sentence('取决于负载。')]:[]);
    Object.assign(result.answer,{uncited_sentence_dropped:1,unsupported_sentence_dropped:2});
    return result;
  });
  mount();await settle();await open();
  await ask('限流阈值？');jobs['job-filtered']='SUCCEEDED';
  await until(()=>qaText().includes('已删去 2 句与引用不符'),'filtered answer');
  expect(qaText()).toContain('1 句没有合法引用');
  if(status==='NO_EVIDENCE'){
    expect(qaText()).toContain('检索到的引用无法支撑本轮回答');
    expect(qaButton('到视频内搜索')).toBeDefined();
    expect(qa().querySelector('.vd-time')).toBeNull();
  }else{
    expect(qaText()).toContain('取决于负载。');
    expect(qa().querySelector('.vd-time')).not.toBeNull();
    expect(qaText()).not.toContain('无法回答');
  }
});

test('follow-up waits for the previous turn, says why, and carries the thread id',async()=>{
  question('f','第一问',text=>turn('turn-f',1,text,'ANSWERED',[sentence('第一轮回答。')]));
  mount();await settle();await open();
  await ask('第一问');await until(()=>qaText().includes('回答生成中'),'pending');
  await type('接着问');
  expect(qaButton('追问').disabled).toBe(true);
  expect(qaText()).toContain('上一轮还在回答');
  jobs['job-f']='SUCCEEDED';
  await until(()=>qaText().includes('第一轮回答。'),'first answer');
  expect(qaButton('追问').disabled).toBe(false);
  let body=null;
  routes[`POST /api/v1/videos/${A}/qa`]=options=>{body=JSON.parse(options.body);return response({status:409,code:'TURN_IN_PROGRESS'},409);};
  qaButton('追问').click();await settle();
  expect(body).toMatchObject({sourceVersion:3,question:'接着问',threadId:'thread-f'});
  expect(body.idempotencyKey).toMatch(/^[A-Za-z0-9_-]{8,100}$/);
  expect(document.querySelector('.vd-qa [role="alert"]').textContent).toContain('上一轮还在回答');
});

test('an oversized transcript preserves the question and offers a smaller time range',async()=>{
  mount();await settle();await open();
  let body;
  routes[`POST /api/v1/videos/${A}/qa`]=options=>{
    body=JSON.parse(options.body);
    return response({status:409,code:'QA_FOCUS_TOO_DENSE'},409);
  };
  await ask('分片上传怎么做？');
  expect(qaText()).toContain('全片文字过多，请改用“指定时段”提问');
  expect(qa().querySelector('input').value).toBe('分片上传怎么做？');
  qaButton('指定时段').click();await settle();
  qaButton('提问').click();await settle();
  expect(body.focus).toEqual({startMs:0,endMs:60000});
  expect(qaText()).toContain('请缩短范围后再试');
});

test('QA_BUSY, a full thread and a stale thread each have a visible explanation',async()=>{
  mount();await settle();await open();
  routes[`POST /api/v1/videos/${A}/qa`]=()=>response({status:429,code:'QA_BUSY'},429);
  await ask('第三个问题');
  expect(document.querySelector('.vd-qa [role="alert"]').textContent).toContain('2 个问题');
  delete routes[`POST /api/v1/videos/${A}/qa`];

  const five=Array.from({length:5},(_,index)=>turn(`turn-${index}`,index+1,index===0?'满的线程':`第 ${index+1} 轮`,'ANSWERED',[sentence(`回答 ${index+1}。`)]));
  threads['thread-full']=()=>thread('thread-full',five);
  jobs['job-full']='SUCCEEDED';
  await ask('满的线程');await until(()=>qaText().includes('回答 5。'),'full thread');
  await type('第六轮');
  expect(qaButton('追问').disabled).toBe(true);
  expect(qaText()).toContain('已满 5 轮');

  threads['thread-stale']=()=>thread('thread-stale',[turn('turn-stale',1,'旧版本的问题','ANSWERED',[sentence('旧版本的回答。')])],{read_only:true,notice:'视频已更新',current_version:4});
  jobs['job-stale']='SUCCEEDED';
  await ask('旧版本的问题');await until(()=>qaText().includes('旧版本的回答。'),'stale thread');
  await type('还能追问吗');
  expect(qaButton('追问').disabled).toBe(true);
  expect(qaText()).toContain('视频已更新');
  expect(qaText()).toContain('只读');
});

test('feedback is one of three verdicts and can be changed; it never reloads the answer',async()=>{
  question('v','打分的问题',text=>turn('turn-v',1,text,'ANSWERED',[sentence('可打分的回答。')]));
  const sent=[];
  routes[`PUT /api/v1/videos/${A}/qa/turns/turn-v/feedback`]=options=>{sent.push(JSON.parse(options.body).verdict);return response({turn_id:'turn-v',verdict:sent.at(-1)});};
  mount();await settle();await open();
  await ask('打分的问题');jobs['job-v']='SUCCEEDED';
  await until(()=>qaText().includes('可打分的回答。'),'answer');
  const verdicts=()=>[...qa().querySelectorAll('[aria-label="这条回答怎么样"] button')];
  expect(verdicts().map(item=>item.textContent.trim())).toEqual(['有帮助','引用不对','没帮助']);
  const reads=calls(`GET /api/v1/videos/${A}/qa/threads/thread-v`);
  verdicts()[0].click();await settle();
  expect(verdicts().map(item=>item.getAttribute('aria-pressed'))).toEqual(['true','false','false']);
  verdicts()[1].click();await settle();
  expect(verdicts().map(item=>item.getAttribute('aria-pressed'))).toEqual(['false','true','false']);
  expect(sent).toEqual(['HELPFUL','WRONG_EVIDENCE']);
  expect(calls(`GET /api/v1/videos/${A}/qa/threads/thread-v`)).toBe(reads);
});

test('polling retries a 503 but stops at a 4xx that will not heal',async()=>{
  question('r','会恢复的问题',text=>turn('turn-r',1,text,'ANSWERED',[sentence('恢复后的回答。')]));
  question('t','会终止的问题',text=>turn('turn-t',1,text,'ANSWERED',[sentence('不该出现。')]));
  mount();await settle();await open();
  jobs['job-r']=503;
  await ask('会恢复的问题');
  await until(()=>calls('GET /api/v1/jobs/job-r')>=2,'two polls');
  jobs['job-r']='SUCCEEDED';
  await until(()=>qaText().includes('恢复后的回答。'),'recovered answer');

  await ask('会终止的问题');
  jobs['job-t']=404;
  await until(()=>document.querySelector('.vd-qa [role="alert"]')!==null,'terminal error');
  const polls=calls('GET /api/v1/jobs/job-t');
  await sleep(80);await settle();
  expect(calls('GET /api/v1/jobs/job-t')).toBe(polls);
  expect(qaText()).not.toContain('回答生成中');
});

test('anonymous viewers see 登录后提问, while the deterministic ask and in-video search stay',async()=>{
  mount('');await settle();await open();
  expect(qaText()).toContain('登录后提问');
  expect(qaButton('提问')).toBeUndefined();
  expect(qa().querySelector('input')).toBeNull();
  expect([...document.querySelectorAll('.video-learning button')].some(item=>item.textContent.trim()==='查找依据')).toBe(true);
  expect(document.getElementById('vd-side-panel-search')).not.toBeNull();
});

test('board text has its own origin and old evidence cannot trigger a seek or follow-up', async () => {
  jobs['job-board'] = 'SUCCEEDED';
  const visual = {...citation(2700, 'MDC', 'OCR'), source_type: 'VISUAL'};
  threads['thread-board'] = () => thread('thread-board', [
    turn('turn-board', 1, '板书写了什么', 'ANSWERED', [{text: '画面中有 MDC', citations: [visual]}]),
  ], {read_only: true, notice: '视频证据已更新'});
  mount();
  await settle();
  await open();
  await ask('板书写了什么');
  await until(() => qaText().includes('画面文字识别'), 'board citation');
  expect(qaText()).toContain('视频证据已更新');
  expect(qa().querySelector('.vd-time').disabled).toBe(true);
  const ratings = [...qa().querySelectorAll('.vd-qa__verdict')];
  expect(ratings).toHaveLength(3);
  expect(ratings.every(button => button.disabled)).toBe(true);
  await type('接着问');
  expect(qaButton('追问').disabled).toBe(true);
});
