import {afterEach,beforeEach,expect,test,vi} from 'vitest';
import {createApp,nextTick} from 'vue';
import VideoLearning from './VideoLearning.vue';

// PF-LV-10 R12: the author's draft narration area. Every line below is synthetic.
const A='aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa',B='bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbbb';
const draft=(id,title,extra={})=>({video_id:id,title,duration_ms:3000,source_version:1,status:'DRAFT',owner_id:1,...extra});
const handwritten=id=>({segment_id:1,video_id:id,source_version:1,start_ms:0,end_ms:900,source_type:'NARRATION',origin:'SYNTHETIC_SCRIPT',time_precision:'AUTHORED',text:`手写讲解 ${id.slice(0,1)}`});
const asr=id=>({segment_id:2,video_id:id,source_version:1,start_ms:1200,end_ms:2400,source_type:'NARRATION',origin:'ASR',time_precision:'UTTERANCE',text:`自动讲解 ${id.slice(0,1)}`});
const coverage=(status,failure_code=null)=>({modality:'NARRATION',unit_key:'audio-0',start_ms:0,end_ms:3000,status,failure_code});
let app,routes,calls;
const response=(body,status=200)=>({ok:status>=200&&status<300,status,headers:{get:()=>null},json:async()=>structuredClone(body),text:async()=>JSON.stringify(body)});
async function settle(){for(let i=0;i<20;i++){await Promise.resolve();await nextTick();}await new Promise(resolve=>setTimeout(resolve,0));}
async function until(check){for(let i=0;i<60;i++){if(check())return;await settle();await new Promise(resolve=>setTimeout(resolve,5));}throw new Error('condition never held');}
function button(label){const found=[...document.querySelectorAll('.video-learning button')].find(item=>item.textContent.trim()===label);if(!found)throw new Error(`button missing: ${label}`);return found;}
function mine(index){return document.querySelectorAll('.video-learning .media-list')[1].querySelectorAll('button')[index];}
function deferred(){let resolve;const promise=new Promise(done=>{resolve=done;});return {promise,resolve};}
function mount(){document.body.innerHTML='<div id="root"></div>';app=createApp(VideoLearning,{token:'synthetic-session',playerReady:true,narrationPollMs:1});app.mount('#root');}
beforeEach(()=>{
  calls=[];
  routes={
    'GET /api/v1/videos':()=>response([]),
    'GET /api/v1/videos/mine':()=>response([draft(A,'草稿 A')]),
    [`GET /api/v1/videos/${A}/mine/segments?sourceVersion=1`]:()=>response([handwritten(A)]),
    [`GET /api/v1/videos/${A}/mine/units?sourceVersion=1`]:()=>response({video_id:A,source_version:1,units:[],latest_job:null}),
  };
  vi.stubGlobal('fetch',vi.fn(async(url,options={})=>{
    const key=`${options.method||'GET'} ${String(url)}`;calls.push({key,options});
    const route=routes[key];if(!route)throw new Error(`unexpected ${key}`);
    return route(options);
  }));
});
afterEach(()=>{app?.unmount();app=null;vi.restoreAllMocks();vi.unstubAllGlobals();});

test('button → 202 → polling → unit list with source labels and a review hint',async()=>{
  const polls=['RUNNING','SUCCEEDED'];
  routes[`POST /api/v1/videos/${A}/narration-jobs`]=()=>response({task_id:'job-1',status:'QUEUED',video_id:A,source_version:1},202);
  routes['GET /api/v1/jobs/job-1']=()=>response({task_id:'job-1',subject_kind:'PUBLIC_VIDEO',video_id:A,source_version:1,status:polls.shift()??'SUCCEEDED'});
  mount();await settle();mine(0).click();await settle();
  expect(document.body.textContent).toContain('自动转写可能有误，发布前请核对');
  routes[`GET /api/v1/videos/${A}/mine/segments?sourceVersion=1`]=()=>response([handwritten(A),asr(A)]);
  routes[`GET /api/v1/videos/${A}/mine/units?sourceVersion=1`]=()=>response({video_id:A,source_version:1,units:[coverage('SUCCEEDED')],latest_job:{task_id:'job-1',status:'SUCCEEDED'}});
  button('生成讲解文字（自动转写）').click();
  await until(()=>document.body.textContent.includes('自动讲解 a'));
  const post=calls.find(call=>call.key===`POST /api/v1/videos/${A}/narration-jobs`);
  const body=JSON.parse(post.options.body);
  expect(body.sourceVersion).toBe(1);expect(body.idempotencyKey).toMatch(/^[A-Za-z0-9_-]{8,100}$/);
  expect(post.options.headers.get('Authorization')).toBe('Bearer synthetic-session');
  expect(calls.filter(call=>call.key==='GET /api/v1/jobs/job-1').length).toBeGreaterThanOrEqual(2);
  const items=[...document.querySelectorAll('.narration-units li')];
  expect(items).toHaveLength(2);
  const tag=item=>item.querySelector('.origin-tag')?.textContent.trim();
  expect(tag(items[0])).toBe('合成片段');expect(items[0].textContent).toContain('手写讲解 a');
  expect(tag(items[1])).toBe('自动转写');expect(items[1].textContent).toContain('自动讲解 a');
  expect(items[0].textContent).not.toContain('自动转写');
  expect(document.body.textContent).toContain('已生成讲解文字');
});

test('switching videos drops the older panel responses, including a pending poll',async()=>{
  routes['GET /api/v1/videos/mine']=()=>response([draft(A,'草稿 A'),draft(B,'草稿 B')]);
  const slowA=deferred();
  routes[`GET /api/v1/videos/${A}/mine/segments?sourceVersion=1`]=()=>slowA.promise;
  routes[`GET /api/v1/videos/${B}/mine/segments?sourceVersion=1`]=()=>response([handwritten(B)]);
  routes[`GET /api/v1/videos/${B}/mine/units?sourceVersion=1`]=()=>response({video_id:B,source_version:1,units:[],latest_job:null});
  mount();await settle();
  mine(0).click();await settle();
  mine(1).click();await settle();
  expect(document.body.textContent).toContain('手写讲解 b');
  slowA.resolve(response([handwritten(A),asr(A)]));await settle();
  expect(document.body.textContent).toContain('手写讲解 b');
  expect(document.body.textContent).not.toContain('自动讲解 a');

  // A poll that answers after the author moved on must not paint the new panel.
  routes[`GET /api/v1/videos/${A}/mine/segments?sourceVersion=1`]=()=>response([handwritten(A)]);
  routes[`POST /api/v1/videos/${A}/narration-jobs`]=()=>response({task_id:'job-a',status:'QUEUED'},202);
  const pollA=deferred();
  routes['GET /api/v1/jobs/job-a']=()=>pollA.promise;
  mine(0).click();await settle();
  button('生成讲解文字（自动转写）').click();
  await until(()=>calls.some(call=>call.key==='GET /api/v1/jobs/job-a'));
  mine(1).click();await settle();
  routes[`GET /api/v1/videos/${A}/mine/units?sourceVersion=1`]=()=>response({video_id:A,source_version:1,units:[coverage('SUCCEEDED')],latest_job:null});
  routes[`GET /api/v1/videos/${A}/mine/segments?sourceVersion=1`]=()=>response([handwritten(A),asr(A)]);
  pollA.resolve(response({task_id:'job-a',status:'SUCCEEDED'}));await settle();await settle();
  expect(document.body.textContent).toContain('草稿 B');
  expect(document.body.textContent).toContain('手写讲解 b');
  expect(document.body.textContent).not.toContain('自动讲解 a');
  expect(document.body.textContent).not.toContain('已生成讲解文字');
});

test('no speech is explained and the author can publish without fabricated evidence',async()=>{
  routes[`GET /api/v1/videos/${A}/mine/segments?sourceVersion=1`]=()=>response([]);
  routes[`GET /api/v1/videos/${A}/mine/units?sourceVersion=1`]=()=>response({video_id:A,source_version:1,units:[coverage('NO_SPEECH')],latest_job:{task_id:'job-2',status:'SUCCEEDED'}});
  mount();await settle();mine(0).click();await settle();
  expect(document.body.textContent).toContain('没有识别到语音');
  expect(document.body.textContent).toContain('可直接发布');
  expect(button('显式发布').disabled).toBe(false);
});

test('failed coverage and a refused start are shown in Chinese with the reason',async()=>{
  routes[`GET /api/v1/videos/${A}/mine/units?sourceVersion=1`]=()=>response({video_id:A,source_version:1,units:[coverage('FAILED','ASR_RETRY_EXHAUSTED')],latest_job:{task_id:'job-3',status:'FAILED',failure_code:'ASR_RETRY_EXHAUSTED'}});
  routes[`POST /api/v1/videos/${A}/narration-jobs`]=()=>response({status:409,code:'ASR_DURATION_LIMIT'},409);
  mount();await settle();mine(0).click();await settle();
  expect(document.body.textContent).toContain('自动转写失败');
  expect(document.body.textContent).toContain('转写服务多次出错');
  button('生成讲解文字（自动转写）').click();await settle();
  expect(document.body.textContent).toContain('超过当前实例允许的课程转写时长');
});

test('a running course reports saved windows until final publication',async()=>{
  routes['GET /api/v1/videos/mine']=()=>response([draft(A,'长课',{duration_ms:7_200_000})]);
  const job={task_id:'course',status:'RUNNING'};
  routes[`GET /api/v1/videos/${A}/mine/units?sourceVersion=1`]=()=>response({units:[],latest_job:job});
  const done=deferred();
  let count=0;
  routes['GET /api/v1/jobs/course']=()=>++count===1
    ?response({...job,window_progress:{completed:2,total:6}}):done.promise;
  mount();await settle();mine(0).click();
  await until(()=>document.querySelector('progress[aria-label="长课转写进度"]'));
  const saved=document.querySelector('progress[aria-label="长课转写进度"]');
  expect(saved.value).toBe(2);
  expect(saved.max).toBe(6);
  expect(document.body.textContent).toContain('已保存 2 / 6 段');
  done.resolve(response({...job,status:'SUCCEEDED'}));
  await until(()=>!document.querySelector('progress[aria-label="长课转写进度"]'));
  expect(document.body.textContent).toContain('已完成');
});

test('the visual index explicitly reports large sampling gaps',async()=>{
  routes[`POST /api/v1/videos/${A}/visual-index?sourceVersion=1`]=()=>response({
    visual_units_persisted:48,actual_max_static_gap_ms:150000,unsampled_gaps:[{start_ms:0,end_ms:150000}],
  });
  mount();await settle();mine(0).click();await settle();
  button('提取关键帧与可用画面文字').click();
  await until(()=>document.body.textContent.includes('最长 150 秒'));
});

test('an active job found on load resumes polling',async()=>{
  const polls=['RUNNING','SUCCEEDED'];
  routes[`GET /api/v1/videos/${A}/mine/units?sourceVersion=1`]=()=>response({video_id:A,source_version:1,units:[],latest_job:{task_id:'job-4',status:'RUNNING'}});
  routes['GET /api/v1/jobs/job-4']=()=>{
    const status=polls.shift()??'SUCCEEDED';
    if(status==='SUCCEEDED'){
      routes[`GET /api/v1/videos/${A}/mine/segments?sourceVersion=1`]=()=>response([asr(A)]);
      routes[`GET /api/v1/videos/${A}/mine/units?sourceVersion=1`]=()=>response({video_id:A,source_version:1,units:[coverage('SUCCEEDED')],latest_job:{task_id:'job-4',status:'SUCCEEDED'}});
    }
    return response({task_id:'job-4',status});
  };
  mount();await settle();mine(0).click();
  await until(()=>document.body.textContent.includes('自动讲解 a'));
  expect(button('生成讲解文字（自动转写）').disabled).toBe(false);
});

test('published sources show the origin label and an ASR unit seeks the player',async()=>{
  const published={...draft(A,'已发布 A'),status:'PUBLISHED'};
  routes['GET /api/v1/videos']=()=>response([published]);
  routes['GET /api/v1/videos/mine']=()=>response([]);
  routes[`GET /api/v1/videos/${A}/segments?sourceVersion=1`]=()=>response([handwritten(A),asr(A)]);
  routes[`GET /api/v1/videos/${A}/danmu/window?sourceVersion=1&afterMs=0&afterId=0&limit=200`]=()=>response({items:[],has_more:false,next_after_ms:0,next_after_id:0,revision:0});
  vi.spyOn(HTMLMediaElement.prototype,'play').mockResolvedValue();
  vi.spyOn(HTMLMediaElement.prototype,'pause').mockImplementation(()=>{});
  vi.spyOn(HTMLMediaElement.prototype,'load').mockImplementation(()=>{});
  mount();await settle();document.querySelector('.video-learning .media-list button').click();await settle();
  const sources=[...document.querySelectorAll('.source-list li')];
  expect(sources).toHaveLength(2);
  expect(sources[0].querySelector('.origin-tag').textContent.trim()).toBe('合成片段');
  expect(sources[1].querySelector('.origin-tag').textContent.trim()).toBe('自动转写');
  sources[1].querySelector('button').click();
  expect(document.querySelector('video').currentTime).toBeCloseTo(1.2);
});
