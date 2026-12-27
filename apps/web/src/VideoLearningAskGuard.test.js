import {afterEach,beforeEach,expect,test,vi} from 'vitest';
import {createApp,nextTick} from 'vue';
import VideoLearning from './VideoLearning.vue';

// PF-LV-M1 C1 (M9): the deterministic ask carries a request number and the panel generation, like runSearch.
// An answer that arrives after the viewer switched videos (or asked again) is dropped. The R12 ask test in
// VideoLearning.test.js is unchanged; this file only adds cases.

const idA='aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa',idB='bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbbb';
const video=(id,title)=>({video_id:id,title,duration_ms:2000,source_version:1,status:'PUBLISHED',owner_id:1});
const response=(body,status=200)=>({ok:status>=200&&status<300,status,json:async()=>structuredClone(body),text:async()=>JSON.stringify(body)});
const answer=(id,text)=>({status:'SUPPORTED',answer:text,evidence:{segment_id:7,start_ms:100,end_ms:900,source_type:'NARRATION',origin:'SYNTHETIC_SCRIPT',video_id:id}});
let app,pending;
async function settle(){for(let i=0;i<15;i++){await Promise.resolve();await nextTick();}await new Promise(resolve=>setTimeout(resolve,0));}
function button(label){const found=[...document.querySelectorAll('.video-learning button')].find(item=>item.textContent.trim()===label);if(!found)throw new Error(`button missing: ${label}`);return found;}
function card(title){const found=[...document.querySelectorAll('.video-learning .media-list button')].find(item=>item.textContent.includes(title));if(!found)throw new Error(`card missing: ${title}`);return found;}
async function ask(text){const input=document.querySelector('input[placeholder="输入与片段有关的问题"]');input.value=text;input.dispatchEvent(new Event('input',{bubbles:true}));await settle();button('查找依据').click();await settle();}
beforeEach(()=>{
  pending=[];
  vi.spyOn(HTMLMediaElement.prototype,'play').mockResolvedValue();
  vi.spyOn(HTMLMediaElement.prototype,'pause').mockImplementation(()=>{});
  vi.spyOn(HTMLMediaElement.prototype,'load').mockImplementation(()=>{});
  vi.stubGlobal('fetch',vi.fn(async(url,options={})=>{
    const path=String(url),method=options.method||'GET';
    if(path==='/api/v1/videos'&&method==='GET')return response([video(idA,'视频甲'),video(idB,'视频乙')]);
    if(path==='/api/v1/videos/mine')return response([]);
    if(path==='/api/v1/learning-cards')return response([]);
    const id=[idA,idB].find(candidate=>path.includes(candidate));
    if(path.endsWith('/segments?sourceVersion=1'))return response([{segment_id:7,video_id:id,source_version:1,start_ms:100,end_ms:900,source_type:'NARRATION',origin:'SYNTHETIC_SCRIPT',text:'片段'}]);
    if(path.includes('/danmu/window?'))return response({items:[],has_more:false,next_after_ms:0,next_after_id:0,revision:0});
    if(path.endsWith('/ask')&&method==='POST'){
      const question=JSON.parse(options.body).question;
      return new Promise(resolve=>pending.push({id,question,resolve:text=>resolve(response(answer(id,text)))}));
    }
    throw new Error(`unexpected ${method} ${path}`);
  }));
});
afterEach(()=>{app?.unmount();app=null;vi.restoreAllMocks();vi.unstubAllGlobals();});
function mount(){document.body.innerHTML='<div id="root"></div>';app=createApp(VideoLearning,{token:'synthetic-session',playerReady:true});app.mount('#root');}

test('m9 an answer that arrives after switching videos never shows in the new panel',async()=>{
  mount();await settle();
  card('视频甲').click();await settle();
  await ask('甲的问题');
  expect(pending).toHaveLength(1);
  card('视频乙').click();await settle();
  pending[0].resolve('只属于视频甲的回答');await settle();
  expect(document.body.textContent).not.toContain('只属于视频甲的回答');
  expect(document.querySelector('.video-learning [role="alert"]')?.textContent??'').toBe('');
  await ask('乙的问题');
  pending[1].resolve('视频乙的回答');await settle();
  expect(document.body.textContent).toContain('视频乙的回答');
});

test('m9 a second question supersedes the first one on the same video',async()=>{
  mount();await settle();
  card('视频甲').click();await settle();
  await ask('第一个问题');
  const input=document.querySelector('input[placeholder="输入与片段有关的问题"]');input.value='第二个问题';input.dispatchEvent(new Event('input',{bubbles:true}));await settle();
  // busy disables the button while the first answer is outstanding; submit through the handler path again
  button('查找依据').disabled=false;button('查找依据').click();await settle();
  expect(pending).toHaveLength(2);
  pending[1].resolve('第二个回答');await settle();
  pending[0].resolve('迟到的第一个回答');await settle();
  expect(document.body.textContent).toContain('第二个回答');
  expect(document.body.textContent).not.toContain('迟到的第一个回答');
});
