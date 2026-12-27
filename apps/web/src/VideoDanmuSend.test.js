import {afterEach,beforeEach,expect,test,vi} from 'vitest';
import {createApp,nextTick} from 'vue';
import VideoLearning from './VideoLearning.vue';

// PF-S3-03: every danmu send carries a clientEventId. A retry after a network error or a 5xx with the
// same text repeats the very same request (same id, same playback position), so the server can answer
// with the original row instead of storing a second one. Success or changed text starts a new id.
const id='aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa';
const video={video_id:id,title:'获准合成片段',duration_ms:20000,source_version:1,status:'PUBLISHED',owner_id:2};
const UUID=/^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$/;
let app,posts,script;
const response=(body,status=200)=>({ok:status>=200&&status<300,status,headers:new Headers(),json:async()=>structuredClone(body),text:async()=>JSON.stringify(body)});
async function settle(){for(let i=0;i<15;i++){await Promise.resolve();await nextTick();}await new Promise(resolve=>setTimeout(resolve,0));}
function button(label){const found=[...document.querySelectorAll('.video-learning button')].find(item=>item.textContent.trim()===label);if(!found)throw new Error(`button missing: ${label}`);return found;}
async function type(value){const input=document.querySelector('input[placeholder="按当前播放位置发送"]');input.value=value;input.dispatchEvent(new Event('input',{bubbles:true}));await settle();}
async function playTo(ms){const element=document.querySelector('.video-learning video');element.currentTime=ms/1000;element.dispatchEvent(new Event('timeupdate'));await settle();}
async function send(){button('发送弹幕').click();await settle();}
async function open(){
  document.body.innerHTML='<div id="root"></div>';app=createApp(VideoLearning,{token:'synthetic-session',playerReady:true});app.mount('#root');await settle();
  document.querySelector('.video-learning .media-list button').click();await settle();
}
beforeEach(()=>{
  posts=[];script=[];
  vi.spyOn(HTMLMediaElement.prototype,'play').mockResolvedValue();
  vi.spyOn(HTMLMediaElement.prototype,'pause').mockImplementation(()=>{});
  vi.spyOn(HTMLMediaElement.prototype,'load').mockImplementation(()=>{});
  vi.stubGlobal('fetch',vi.fn(async(url,options={})=>{
    const path=String(url),method=options.method||'GET';
    if(path==='/api/v1/videos'&&method==='GET')return response([video]);
    if(path==='/api/v1/videos/mine')return response([]);
    if(path===`/api/v1/videos/${id}/segments?sourceVersion=1`)return response([]);
    if(path.startsWith(`/api/v1/videos/${id}/danmu/window?`))return response({items:[],has_more:false,next_after_ms:0,next_after_id:0,revision:0});
    if(path===`/api/v1/videos/${id}/danmu`&&method==='POST'){
      const body=JSON.parse(options.body);posts.push(body);
      const next=script.length?script.shift():201;
      if(next==='network')throw new TypeError('Failed to fetch');
      if(next!==201)return response({status:next},next);
      return response({danmu_id:posts.length,video_id:id,source_version:1,playback_ms:body.playbackMs,text:body.text,sender_id:3},201);
    }
    throw new Error(`unexpected ${method} ${path}`);
  }));
});
afterEach(()=>{app?.unmount();app=null;vi.restoreAllMocks();vi.unstubAllGlobals();});

test('a network failure retried with the same text repeats the same request and clientEventId',async()=>{
  script=['network'];
  await open();await playTo(500);await type('合成重试弹幕');
  await send();
  expect(document.body.textContent).toContain('Failed to fetch');
  expect(posts[0].clientEventId).toMatch(UUID);
  await playTo(1500); // the player moved on; the retry is still the original send
  await send();
  expect(posts).toHaveLength(2);
  expect(posts[1].clientEventId).toBe(posts[0].clientEventId);
  expect(posts[1]).toEqual(posts[0]);
  expect(posts[1].playbackMs).toBe(500);
  expect(document.body.textContent).toContain('弹幕已按播放位置保存');
  // After a success the same words are a new danmu: a new id at the current position.
  await type('合成重试弹幕');await send();
  expect(posts[2].clientEventId).toMatch(UUID);
  expect(posts[2].clientEventId).not.toBe(posts[1].clientEventId);
  expect(posts[2].playbackMs).toBe(1500);
});

test('a 5xx keeps the id for the same text; changed text gets a new id',async()=>{
  script=[503,'network'];
  await open();await playTo(800);await type('合成五百');
  await send();
  expect(posts[0].clientEventId).toMatch(UUID);
  await type('合成五百（改）');await send();
  expect(posts[1].clientEventId).toMatch(UUID);
  expect(posts[1].clientEventId,'changed text is a new send').not.toBe(posts[0].clientEventId);
  await send();
  expect(posts[2].clientEventId,'the network retry of the changed text reuses its id').toBe(posts[1].clientEventId);
  expect(posts[2]).toEqual(posts[1]);
});

test('a definitive refusal (429) is not retried under the same id',async()=>{
  script=[429];
  await open();await playTo(300);await type('合成限流');
  await send();
  await playTo(2600);await send();
  expect(posts).toHaveLength(2);
  expect(posts[1].clientEventId).toMatch(UUID);
  expect(posts[1].clientEventId).not.toBe(posts[0].clientEventId);
  expect(posts[1].playbackMs).toBe(2600);
});
