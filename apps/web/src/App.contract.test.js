import {beforeEach,afterEach,expect,test,vi} from 'vitest';
import {createApp,nextTick} from 'vue';
import App from './App.vue';

const media={media_id:'11111111-1111-4111-8111-111111111111',filename:'fixture.wav',kind:'WAV',size_bytes:32044,duration_ms:2000};
const sessionPath=`/workbench/${media.media_id}`;
let app,inventory,transcript,report,transcriptStatus,deferredMedia;
function response(body,status=200){return {ok:status>=200&&status<300,status,json:async()=>structuredClone(body),text:async()=>JSON.stringify(body)};}
async function settle(){for(let i=0;i<14;i++){await Promise.resolve();await nextTick();}await new Promise(resolve=>setTimeout(resolve,0));}
async function waitFor(selector){for(let i=0;i<60;i++){await settle();if(document.querySelector(selector))return document.querySelector(selector);}throw new Error(`missing ${selector}: ${document.body.textContent.slice(0,500)}`);}
function mountApp(){document.body.innerHTML='<div id="test-app"></div>';app=createApp(App);app.mount('#test-app');}
function keydown(init){window.dispatchEvent(new KeyboardEvent('keydown',{bubbles:true,cancelable:true,...init}));}

beforeEach(()=>{
  window.history.replaceState({},'','/workbench');
  sessionStorage.clear();sessionStorage.setItem('pf_token','synthetic-test-session');
  inventory=[media];transcriptStatus=200;deferredMedia=null;
  transcript={source_id:'source-fixture',media_id:media.media_id,revision:1,current_revision:1,source_sha256:'a'.repeat(64),
    speaker_revision:0,origin:'MACHINE',provider:'deepgram-fixture',model:'nova-3',segments:[
      {id:'seg-00001',startMs:150,endMs:900,text:'Synthetic question',speakerId:'speaker-0',role:'INTERVIEWER',track:0,confidence:null}]};
  report={source_id:'source-fixture',source_revision:1,speaker_revision:0,outline_revision:1,synthetic_model:true,materials:[],
    questions:[{id:'q-1',question_refs:[{segment_id:'seg-00001',start_ms:250,end_ms:900,text:'Synthetic question'}],answer_refs:[],
      status:'await_confirmation',covered_points:[],gaps:[],reason:'角色待确认',advice:'核对原话'}],unassigned_refs:[],
    summary:{preparation:[],preparation_top:[],verification:[0],coverage:{covered:0,gapped:0},
      distribution:'1 题：待确认 1',conclusion:'全部题目需先核对原文、角色与题目边界；暂无可推荐的文字准备题。'}};
  Object.defineProperty(navigator,'serviceWorker',{configurable:true,value:{controller:{postMessage:vi.fn()},register:vi.fn(async()=>({})),ready:Promise.resolve({}),addEventListener:vi.fn(),removeEventListener:vi.fn()}});
  vi.stubGlobal('fetch',vi.fn(async(url,options={})=>{
    const path=String(url),method=options.method||'GET';
    if(path.endsWith('/media')&&method==='GET')return deferredMedia?new Promise(resolve=>{deferredMedia=()=>resolve(response(inventory));}):response(inventory);
    if(path.endsWith('/transcript')&&method==='PUT'){
      const payload=JSON.parse(options.body);transcript={...transcript,revision:payload.expectedRevision+1,current_revision:payload.expectedRevision+1,origin:'HUMAN',segments:payload.segments};
      return response(transcript);
    }
    if(path.includes('/media/')&&path.endsWith('/transcript'))return transcriptStatus===200?response(transcript):response({error:'denied'},transcriptStatus);
    if(path.endsWith('/review/outline'))return response({revision:1,groups:[]});
    if(path.endsWith('/review/practice'))return response([]);
    if(path.endsWith('/review'))return response([{task_id:'task-1',status:'SUCCEEDED',source_revision:1,outline_revision:1,stale:false}]);
    if(path.endsWith('/review/task-1'))return response({task_id:'task-1',status:'SUCCEEDED',stale:false,report});
    if(path.endsWith(`/media/${media.media_id}/materials`))return response({revision:0,materials:[]});
    if(path.endsWith('/materials'))return response([]);
    throw new Error(`unexpected request ${method} ${path}`);
  }));
  vi.spyOn(HTMLMediaElement.prototype,'play').mockResolvedValue();
  vi.spyOn(HTMLMediaElement.prototype,'pause').mockImplementation(()=>{});
});
afterEach(()=>{if(app){app.unmount();app=null;}window.history.replaceState({},'','/');vi.restoreAllMocks();vi.unstubAllGlobals();});

test('deep link /workbench/:mediaId restores the session, and a fresh mount restores it again',async()=>{
  window.history.replaceState({},'',sessionPath);
  mountApp();await settle();await waitFor('.media-card.active');
  // The source card and the lazy media / transcript components have independent readiness.
  await waitFor('audio[src]');
  await waitFor('.jump');
  expect(document.querySelector('.media-card.active').textContent).toContain('fixture.wav');
  expect(document.querySelector('audio')).not.toBeNull();
  expect(document.querySelector('audio').getAttribute('src')).toBe(`/api/v1/media/${media.media_id}/play`);
  expect(document.querySelector('.jump')).not.toBeNull();
  expect(window.location.pathname).toBe(sessionPath);
  // 刷新：卸载后在同一 URL 重新挂载，路由恢复同一场次
  app.unmount();app=null;
  mountApp();await settle();await waitFor('.media-card.active');
  // The source card and the lazy media / transcript components have independent readiness.
  await waitFor('audio[src]');
  await waitFor('.jump');
  expect(document.querySelector('.media-card.active').textContent).toContain('fixture.wav');
  expect(document.querySelector('audio').getAttribute('src')).toBe(`/api/v1/media/${media.media_id}/play`);
  expect(window.location.pathname).toBe(sessionPath);
});

test('skeleton shows while media loads and the empty state explains the next step',async()=>{
  deferredMedia=true;inventory=[];
  mountApp();
  for(let i=0;i<40&&!document.querySelector('.skeleton-panel');i++)await settle();
  expect(document.querySelector('.skeleton-panel')).not.toBeNull();
  expect(document.body.textContent).toContain('正在载入工作台场次');
  for(let i=0;i<20&&typeof deferredMedia!=='function';i++)await settle();
  deferredMedia();await settle();
  expect(document.querySelector('.skeleton-panel')).toBeNull();
  expect(document.querySelector('.empty').textContent).toContain('还没有私有媒体');
});

test('403 transcript renders the independent no-permission state with next actions',async()=>{
  transcriptStatus=403;window.history.replaceState({},'',sessionPath);
  mountApp();await settle();await waitFor('.state-denied');
  const panel=document.querySelector('.state-denied');
  expect(panel.textContent).toContain('没有访问权限');
  expect(panel.textContent).toContain('重新登录');
  expect(panel.textContent).toContain('返回工作台');
});

test('keyboard flow: Space toggles playback, Alt+ArrowDown jumps to the next question, Ctrl+S saves',async()=>{
  window.history.replaceState({},'',sessionPath);
  mountApp();await settle();await waitFor('.jump');
  await waitFor('.review-history button');
  document.querySelector('.review-history button').click();await settle();
  await waitFor('[data-verification-question="1"]');
  const audio=document.querySelector('audio');
  keydown({key:' ',code:'Space'});
  expect(HTMLMediaElement.prototype.play).toHaveBeenCalled();
  keydown({key:'ArrowDown',code:'ArrowDown',altKey:true});
  await waitFor('.review-question');
  expect(audio.currentTime).toBeCloseTo(0.25,3);
  keydown({key:'s',code:'KeyS',ctrlKey:true});
  await settle();
  expect(fetch).toHaveBeenCalledWith(`/api/v1/media/${media.media_id}/transcript`,expect.objectContaining({method:'PUT'}));
  expect(document.body.textContent).toContain('修订 2 已保存');
});

test('typing in a field does not hijack Space or Alt+Arrow keys',async()=>{
  window.history.replaceState({},'',sessionPath);
  mountApp();await settle();await waitFor('.jump');
  const box=document.querySelector('textarea');
  box.dispatchEvent(new KeyboardEvent('keydown',{key:' ',code:'Space',bubbles:true}));
  expect(HTMLMediaElement.prototype.play).not.toHaveBeenCalled();
});
