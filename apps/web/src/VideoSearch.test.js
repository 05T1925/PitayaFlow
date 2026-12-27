import {afterEach,beforeEach,expect,test,vi} from 'vitest';
import {createApp,nextTick} from 'vue';
import VideoLearning from './VideoLearning.vue';

// PF-LV-12 R10–R11 and the search panel. Every line below is synthetic.
const A='aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa',B='bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbbb',D='dddddddd-dddd-4ddd-8ddd-dddddddddddd';
const published=(id,title)=>({video_id:id,title,duration_ms:120000,source_version:1,status:'PUBLISHED',owner_id:2});
const draft=(id,title)=>({video_id:id,title,duration_ms:120000,source_version:1,status:'DRAFT',owner_id:1});
const hit=(start,text,origin='ASR',extra={})=>({segment_id:start,start_ms:start,end_ms:start+2000,source_type:'NARRATION',origin,
  time_precision:origin==='ASR'?'UTTERANCE':'AUTHORED',snippet:text,rank:1,...extra});
const searchUrl=(id,q,mode='QUESTION',mine=false)=>`/api/v1/videos/${id}/${mine?'mine/':''}search?sourceVersion=1&q=${encodeURIComponent(q)}&mode=${mode}`;
let app,routes,calls;
const response=(body,status=200)=>({ok:status>=200&&status<300,status,headers:{get:()=>null},json:async()=>structuredClone(body),text:async()=>JSON.stringify(body)});
async function settle(){for(let i=0;i<20;i++){await Promise.resolve();await nextTick();}await new Promise(resolve=>setTimeout(resolve,0));}
function button(label){const found=[...document.querySelectorAll('.video-learning button')].find(item=>item.textContent.trim()===label);if(!found)throw new Error(`button missing: ${label}`);return found;}
function card(list,index){return document.querySelectorAll('.video-learning .media-list')[list].querySelectorAll('button')[index];}
function deferred(){let resolve;const promise=new Promise(done=>{resolve=done;});return {promise,resolve};}
const searchBox=()=>document.querySelector('input[placeholder="搜索本视频的讲解与画面片段"]');
async function type(value){const input=searchBox();input.value=value;input.dispatchEvent(new Event('input',{bubbles:true}));await settle();}
const results=()=>[...document.querySelectorAll('.search-results li')];
function mount(){document.body.innerHTML='<div id="root"></div>';app=createApp(VideoLearning,{token:'synthetic-session',playerReady:true});app.mount('#root');}
function publishedRoutes(id){
  routes[`GET /api/v1/videos/${id}/segments?sourceVersion=1`]=()=>response([]);
  routes[`GET /api/v1/videos/${id}/danmu/window?sourceVersion=1&afterMs=0&afterId=0&limit=200`]=()=>response({items:[],has_more:false,next_after_ms:0,next_after_id:0,revision:0});
}
beforeEach(()=>{
  calls=[];
  routes={'GET /api/v1/videos':()=>response([published(A,'公开 A'),published(B,'公开 B')]),'GET /api/v1/videos/mine':()=>response([])};
  publishedRoutes(A);publishedRoutes(B);
  vi.spyOn(HTMLMediaElement.prototype,'play').mockResolvedValue();
  vi.spyOn(HTMLMediaElement.prototype,'pause').mockImplementation(()=>{});
  vi.spyOn(HTMLMediaElement.prototype,'load').mockImplementation(()=>{});
  vi.stubGlobal('fetch',vi.fn(async(url,options={})=>{
    const key=`${options.method||'GET'} ${String(url)}`;calls.push({key,options});
    const route=routes[key];if(!route)throw new Error(`unexpected ${key}`);
    return route(options);
  }));
});
afterEach(()=>{app?.unmount();app=null;vi.restoreAllMocks();vi.unstubAllGlobals();});

test('search lists time, source label and snippet without a score, and a hit seeks the player',async()=>{
  routes[`GET ${searchUrl(A,'一致性哈希')}`]=()=>response({video_id:A,source_version:1,mode:'QUESTION',items:[
    hit(61000,'一致性哈希把节点放到环上',undefined),hit(5000,'手写：哈希环示意','SYNTHETIC_SCRIPT',{rank:2,score:9})].map((item,index)=>({...item,rank:index+1}))});
  mount();await settle();card(0,0).click();await settle();
  await type('一致性哈希');button('搜索片段').click();await settle();
  const items=results();
  expect(items).toHaveLength(2);
  expect(items[0].querySelector('.origin-tag').textContent.trim()).toBe('自动转写');
  expect(items[1].querySelector('.origin-tag').textContent.trim()).toBe('手写');
  expect(items[0].textContent).toContain('01:01–01:03');
  expect(items[0].textContent).toContain('一致性哈希把节点放到环上');
  expect(document.querySelector('.search-panel').textContent).not.toContain('9');
  expect(document.body.textContent).toContain('相关片段，不代表已回答你的问题');
  items[0].querySelector('button').click();
  expect(document.querySelector('.video-learning video').currentTime).toBeCloseTo(61,3);
  const request=calls.find(call=>call.key.startsWith(`GET /api/v1/videos/${A}/search`));
  expect(request.options.headers.get('Authorization')).toBe('Bearer synthetic-session');
});

test('the exact-word switch sends KEYWORD and an empty answer says so',async()=>{
  routes[`GET ${searchUrl(A,'100%','KEYWORD')}`]=()=>response({video_id:A,source_version:1,mode:'KEYWORD',items:[]});
  mount();await settle();card(0,0).click();await settle();
  await type('100%');
  const exact=document.querySelector('.search-panel input[type="checkbox"]');
  exact.checked=true;exact.dispatchEvent(new Event('change',{bubbles:true}));await settle();
  button('搜索片段').click();await settle();
  expect(calls.some(call=>call.key===`GET ${searchUrl(A,'100%','KEYWORD')}`)).toBe(true);
  expect(document.querySelector('.search-panel').textContent).toContain('没有找到相关片段');
});

test('R10: request A answering after request B never replaces B',async()=>{
  const slowA=deferred();
  routes[`GET ${searchUrl(A,'哈希')}`]=()=>slowA.promise;
  routes[`GET ${searchUrl(A,'节点')}`]=()=>response({video_id:A,source_version:1,mode:'QUESTION',items:[hit(3000,'B 的结果：节点')]});
  mount();await settle();card(0,0).click();await settle();
  await type('哈希');button('搜索片段').click();await settle();
  await type('节点');button('搜索片段').click();await settle();
  expect(results()).toHaveLength(1);
  expect(results()[0].textContent).toContain('B 的结果');
  slowA.resolve(response({video_id:A,source_version:1,mode:'QUESTION',items:[hit(1000,'A 的结果：哈希'),hit(2000,'A 的结果：哈希二')]}));
  await settle();
  expect(results()).toHaveLength(1);
  expect(document.querySelector('.search-panel').textContent).not.toContain('A 的结果');
});

test('R10: typing after a request drops its late answer',async()=>{
  const slow=deferred();
  routes[`GET ${searchUrl(A,'哈希')}`]=()=>slow.promise;
  mount();await settle();card(0,0).click();await settle();
  await type('哈希');button('搜索片段').click();await settle();
  await type('哈希环');
  slow.resolve(response({video_id:A,source_version:1,mode:'QUESTION',items:[hit(1000,'过期的结果')]}));await settle();
  expect(document.querySelector('.search-panel').textContent).not.toContain('过期的结果');
});

test('R10: switching videos keeps the old video\'s results out of the new panel',async()=>{
  const slowA=deferred();
  routes[`GET ${searchUrl(A,'哈希')}`]=()=>slowA.promise;
  mount();await settle();card(0,0).click();await settle();
  await type('哈希');button('搜索片段').click();await settle();
  card(0,1).click();await settle();
  expect(document.querySelector('.video-detail h3').textContent).toContain('公开 B');
  slowA.resolve(response({video_id:A,source_version:1,mode:'QUESTION',items:[hit(1000,'A 视频的旧结果')]}));await settle();
  expect(document.body.textContent).not.toContain('A 视频的旧结果');
  expect(results()).toHaveLength(0);
  expect(searchBox().value).toBe('');
});

test('R11: a hit clicked before metadata lands on its time once metadata loads',async()=>{
  routes[`GET ${searchUrl(A,'限流')}`]=()=>response({video_id:A,source_version:1,mode:'QUESTION',items:[hit(42000,'限流保护下游')]});
  mount();await settle();card(0,0).click();await settle();
  const media=document.querySelector('.video-learning video');
  let ready=0,position=0;
  Object.defineProperty(media,'readyState',{configurable:true,get:()=>ready});
  Object.defineProperty(media,'currentTime',{configurable:true,get:()=>position,set:value=>{if(ready>=1)position=value;}});
  await type('限流');button('搜索片段').click();await settle();
  results()[0].querySelector('button').click();await settle();
  expect(media.currentTime).toBe(0);
  ready=1;media.dispatchEvent(new Event('loadedmetadata'));await settle();
  expect(media.currentTime).toBeCloseTo(42,3);
});

test('draft search uses mine/search and shows time codes only, no seek buttons',async()=>{
  routes['GET /api/v1/videos']=()=>response([]);
  routes['GET /api/v1/videos/mine']=()=>response([draft(D,'草稿 D')]);
  routes[`GET /api/v1/videos/${D}/mine/segments?sourceVersion=1`]=()=>response([]);
  routes[`GET /api/v1/videos/${D}/mine/units?sourceVersion=1`]=()=>response({video_id:D,source_version:1,units:[],latest_job:null});
  routes[`GET ${searchUrl(D,'排队','QUESTION',true)}`]=()=>response({video_id:D,source_version:1,mode:'QUESTION',items:[hit(1200,'合成讲解：队列先排队再执行')]});
  mount();await settle();card(1,0).click();await settle();
  await type('排队');button('搜索片段').click();await settle();
  const items=results();
  expect(items).toHaveLength(1);
  expect(items[0].textContent).toContain('00:01–00:03');
  expect(items[0].querySelector('button')).toBeNull();
  expect(document.querySelector('.search-panel').textContent).toContain('草稿没有播放器');
  expect(calls.some(call=>call.key.startsWith(`GET /api/v1/videos/${D}/search`))).toBe(false);
});
