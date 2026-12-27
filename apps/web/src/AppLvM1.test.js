import {afterEach,beforeEach,expect,test,vi} from 'vitest';
import {createApp,nextTick} from 'vue';
import App from './App.vue';

// PF-LV-M1 App-level cases: transcript events stop on 401/404 (M10), the delete warning for a running task
// (M15, U10), "加载更多" on the paged private list (M12, client half) and the error envelope shown as Chinese
// text instead of the raw body (B6). App.test.js is unchanged.

const media={media_id:'11111111-1111-4111-8111-111111111111',filename:'fixture.wav',kind:'WAV',size_bytes:32044,duration_ms:2000};
const older={...media,media_id:'22222222-2222-4222-8222-222222222222',filename:'older.wav'};
let app,inventory,eventStatus,jobStatus,pages,transcriptConflict;
function response(body,status=200,headers={}){
  return {ok:status>=200&&status<300,status,headers:{get:name=>headers[name]??null},json:async()=>structuredClone(body),text:async()=>JSON.stringify(body)};
}
const transcript={source_id:'s',media_id:media.media_id,revision:1,current_revision:1,source_sha256:'a'.repeat(64),speaker_revision:0,origin:'MACHINE',
  provider:'deepgram-fixture',model:'nova-3',segments:[{id:'seg-00001',startMs:150,endMs:900,text:'Synthetic fixture text',speakerId:'speaker-0',role:'UNKNOWN',track:0,confidence:null}]};
async function settle(){for(let i=0;i<12;i++){await Promise.resolve();await nextTick();}await new Promise(resolve=>setTimeout(resolve,0));}
async function waitFor(selector){for(let i=0;i<50;i++){await settle();if(document.querySelector(selector))return;}throw new Error(`missing ${selector}`);}
function mountApp(){document.body.innerHTML='<div id="test-app"></div>';app=createApp(App);app.mount('#test-app');}
function button(text){const found=[...document.querySelectorAll('button')].find(item=>item.textContent.trim()===text);if(!found)throw new Error(`button missing: ${text}`);return found;}
const eventCalls=()=>fetch.mock.calls.filter(call=>String(call[0]).includes('/events?after=')).length;
beforeEach(()=>{
  sessionStorage.clear();inventory=[media];eventStatus=200;jobStatus='RUNNING';pages=null;transcriptConflict=false;
  sessionStorage.setItem('pf_token','synthetic-test-session');window.history.replaceState(null,'','/workbench');
  Object.defineProperty(navigator,'serviceWorker',{configurable:true,value:{controller:{postMessage:vi.fn()},register:vi.fn(async()=>({})),ready:Promise.resolve({}),addEventListener:vi.fn(),removeEventListener:vi.fn()}});
  vi.stubGlobal('fetch',vi.fn(async(url,options={})=>{
    const path=String(url),method=options.method||'GET';
    if(path==='/api/v1/media'&&method==='GET')return pages?pages.first():response(inventory);
    if(path.startsWith('/api/v1/media?beforeCreatedAt='))return pages.second(path);
    if(path.endsWith('/transcript')&&method==='POST')return response({task_id:'job-fixture',status:'QUEUED'},202);
    if(path.includes('/transcript/jobs/job-fixture/events?after=')){
      if(eventStatus!==200)return response({status:eventStatus,code:`HTTP_${eventStatus}`},eventStatus);
      return {ok:true,status:200,body:new ReadableStream({start(controller){controller.enqueue(new TextEncoder().encode('event:terminal\ndata:{"status":"SUCCEEDED"}\n\n'));controller.close();}})};
    }
    if(path.endsWith('/jobs/job-fixture'))return response({task_id:'job-fixture',status:jobStatus});
    if(path.endsWith('/transcript')&&method==='PUT')return response({status:409,code:'TRANSCRIPT_REVISION_CONFLICT',message:'转写已被更新，请重新载入当前版本'},409);
    if(path.endsWith('/transcript'))return transcriptConflict?response(transcript):response({status:404,code:'NOT_FOUND'},404);
    if(path.includes('/review'))return response(path.endsWith('/outline')?{revision:0,groups:[]}:[]);
    if(path.includes('/materials'))return response(path.endsWith('/materials')?{revision:0,materials:[]}:[]);
    throw new Error(`unexpected request ${method} ${path}`);
  }));
  vi.spyOn(HTMLMediaElement.prototype,'play').mockResolvedValue();
  vi.spyOn(HTMLMediaElement.prototype,'pause').mockImplementation(()=>{});
  vi.spyOn(HTMLMediaElement.prototype,'load').mockImplementation(()=>{});
});
afterEach(()=>{if(app){app.unmount();app=null;}vi.restoreAllMocks();vi.unstubAllGlobals();});

test('task overview restores the selected media transcription and skips unrelated jobs',async()=>{
  const request=fetch;
  vi.stubGlobal('fetch',vi.fn((url,options)=>{
    if(String(url).endsWith('/tasks/active'))return Promise.resolve(response({
      tasks:[
        {task_id:'unrelated',target_id:older.media_id,status:'RUNNING',operation:'TRANSCRIBE'},
        {task_id:'job-fixture',target_id:media.media_id,status:'RUNNING',operation:'TRANSCRIBE'},
      ],active_count:2,
    }));
    return request(url,options);
  }));
  mountApp();await settle();
  document.querySelector('[data-task-capsule]').click();await settle();
  const item=document.querySelector('[data-task-id="job-fixture"]');
  expect(item.textContent).toContain('定时同步');
  item.querySelector('.btn').click();await settle();
  expect(sessionStorage.getItem('pf_task')).toBe('job-fixture');
  expect(sessionStorage.getItem('pf_media')).toBe(media.media_id);
  expect(eventCalls()).toBe(1);
  expect(request.mock.calls.some(([url])=>String(url).includes('/jobs/unrelated'))).toBe(false);
});

async function startTranscript(){
  mountApp();await settle();document.querySelector('.media-list button').click();await waitFor('audio');
  button('开始转写').click();await settle();
}

test('m10 a 401 on the event stream clears the session and stops',async()=>{
  eventStatus=401;
  await startTranscript();
  expect(eventCalls()).toBe(1);
  expect(sessionStorage.getItem('pf_token')).toBeNull();
  expect(document.body.textContent).toContain('没有访问权限');
  await new Promise(resolve=>setTimeout(resolve,1100));
  expect(eventCalls()).toBe(1);
});

test('m10 a 404 on the event stream stops with readable text instead of retrying every 750 ms',async()=>{
  eventStatus=404;
  await startTranscript();
  await new Promise(resolve=>setTimeout(resolve,1100));
  expect(eventCalls()).toBe(1);
  const alert=document.querySelector('[role="alert"]').textContent;
  expect(alert).toContain('内容不存在');
  expect(alert).not.toContain('增量事件 404');
  expect(sessionStorage.getItem('pf_token')).toBe('synthetic-test-session');
});

test('m15 deleting media with a running task says the task will be cancelled; without one the text is unchanged',async()=>{
  await startTranscript();
  expect(document.body.textContent).toContain('RUNNING');
  button('删除当前媒体').click();await settle();
  let dialog=document.querySelector('[role="alertdialog"]').textContent;
  expect(dialog).toContain('任务会被取消');
  expect(dialog).toContain('未完成任务将取消');
  button('保留媒体').click();await settle();
  app.unmount();app=null;sessionStorage.removeItem('pf_task');
  mountApp();await settle();document.querySelector('.media-list button').click();await waitFor('audio');
  button('删除当前媒体').click();await settle();
  dialog=document.querySelector('[role="alertdialog"]').textContent;
  expect(dialog).not.toContain('任务会被取消');
  expect(dialog).toContain('未完成任务将取消，媒体、转写及关联复盘正文会变得不可访问。');
});

test('m12 the library shows the first page and loads the next one from the header cursor',async()=>{
  const first=Array.from({length:100},(_,index)=>({...media,media_id:`m-${String(index).padStart(3,'0')}`,filename:`page1-${index}.wav`}));
  const second=Array.from({length:50},(_,index)=>({...older,media_id:`n-${String(index).padStart(3,'0')}`,filename:`page2-${index}.wav`}));
  let cursorPath='';
  pages={
    first:()=>response(first,200,{'X-Has-More':'true','X-Next-Before-Created-At':'2026-11-23T00:00:00.033Z','X-Next-Before-Id':'m-099'}),
    second:path=>{cursorPath=path;return response(second,200,{'X-Has-More':'false'});},
  };
  mountApp();await settle();
  expect(document.querySelectorAll('.media-list .video-card').length).toBe(100);
  button('加载更多').click();await settle();
  expect(cursorPath).toBe('/api/v1/media?beforeCreatedAt=2026-11-23T00%3A00%3A00.033Z&beforeId=m-099');
  expect(document.querySelectorAll('.media-list .video-card').length).toBe(150);
  expect(document.querySelector('[data-media-load-more]')).toBeNull();
});

test('b6 a refused save shows the table text and code, not the response body',async()=>{
  transcriptConflict=true;
  mountApp();await settle();document.querySelector('.media-list button').click();await waitFor('.jump');
  const area=document.querySelector('textarea');area.value='edited';area.dispatchEvent(new Event('input',{bubbles:true}));await settle();
  button('保存为新修订').click();await settle();
  const alert=document.querySelector('[role="alert"]').textContent;
  expect(alert).toContain('转写已被更新，请重新载入当前版本（TRANSCRIPT_REVISION_CONFLICT）');
  expect(alert).not.toContain('{');
  expect(alert).not.toContain('"status"');
});
