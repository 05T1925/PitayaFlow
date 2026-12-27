import {beforeEach,afterEach,expect,test,vi} from 'vitest';
import {createApp,nextTick} from 'vue';
import App from './App.vue';

// PF-UI-05 F1/F2/F3 across the transcript column and the review column. Synthetic data only.
const media={media_id:'66666666-6666-4666-8666-666666666666',filename:'synthetic.wav',kind:'WAV',size_bytes:32044,duration_ms:9000};
const sessionPath=`/workbench/${media.media_id}`;
const RUNNING_SAVE_CONFIRM='正在生成的复盘会因为输入变化而失败，仍然保存吗？';
let app,transcript,outline,reviews,puts;
function response(body,status=200){return {ok:status>=200&&status<300,status,json:async()=>structuredClone(body),text:async()=>JSON.stringify(body)};}
async function settle(){for(let i=0;i<14;i++){await Promise.resolve();await nextTick();}await new Promise(resolve=>setTimeout(resolve,0));}
async function waitFor(selector){for(let i=0;i<60;i++){await settle();if(document.querySelector(selector))return document.querySelector(selector);}throw new Error(`missing ${selector}: ${document.body.textContent.slice(0,500)}`);}
function mountApp(){document.body.innerHTML='<div id="test-app"></div>';app=createApp(App);app.mount('#test-app');}
function button(text){const found=[...document.querySelectorAll('button')].find(item=>item.textContent.trim()===text);if(!found)throw new Error(`button missing: ${text}`);return found;}
async function change(element,value){element.value=value;element.dispatchEvent(new Event('input',{bubbles:true}));element.dispatchEvent(new Event('change',{bubbles:true}));await settle();}
const generate=()=>[...document.querySelectorAll('button')].find(item=>item.textContent.includes('生成新报告'));
const blocker=key=>document.querySelector(`[data-generate-blocker="${key}"]`);
const notice=()=>document.querySelector('.shell > .message.alert-success')?.textContent||'';
async function openSession(){
  window.history.replaceState({},'',sessionPath);
  mountApp();await settle();await waitFor('.jump');await waitFor('.review-history');await settle();
}

beforeEach(()=>{
  window.history.replaceState({},'','/');
  sessionStorage.clear();sessionStorage.setItem('pf_token','synthetic-test-session');puts=[];reviews=[];
  transcript={source_id:'source-fixture',media_id:media.media_id,revision:1,current_revision:1,source_sha256:'b'.repeat(64),
    speaker_revision:0,origin:'MACHINE',provider:'deepgram-fixture',model:'nova-3',segments:[
      {id:'seg-1',startMs:100,endMs:900,text:'合成问题',speakerId:'speaker-0',role:'INTERVIEWER',track:0,confidence:null},
      {id:'seg-2',startMs:1000,endMs:1900,text:'合成回答',speakerId:'speaker-1',role:'ME',track:1,confidence:null}]};
  outline={revision:1,transcript_revision:1,bound_transcript_revision:1,groups:[]};
  Object.defineProperty(navigator,'serviceWorker',{configurable:true,value:{controller:{postMessage:vi.fn()},register:vi.fn(async()=>({})),ready:Promise.resolve({}),addEventListener:vi.fn(),removeEventListener:vi.fn()}});
  vi.stubGlobal('fetch',vi.fn(async(url,options={})=>{
    const path=String(url),method=options.method||'GET';
    if(path.endsWith('/media')&&method==='GET')return response([media]);
    if(path.endsWith('/transcript')&&method==='PUT'){
      const payload=JSON.parse(options.body);puts.push(payload);
      transcript={...transcript,revision:payload.expectedRevision+1,current_revision:payload.expectedRevision+1,origin:'HUMAN',segments:payload.segments};
      return response(transcript);
    }
    if(path.endsWith(`/media/${media.media_id}/transcript`))return response(transcript);
    if(path.endsWith('/review/outline'))return response({...outline,transcript_revision:transcript.current_revision});
    if(path.endsWith('/review/practice'))return response([]);
    if(path.endsWith('/review')&&method==='GET')return response(reviews);
    if(path.includes('/review/task-'))return response({task_id:'task-run',status:'RUNNING',stale:false,stage:'working'});
    if(path.endsWith(`/media/${media.media_id}/materials`))return response({revision:0,materials:[]});
    if(path.endsWith('/materials'))return response([]);
    throw new Error(`unexpected request ${method} ${path}`);
  }));
  vi.spyOn(HTMLMediaElement.prototype,'play').mockResolvedValue();
  vi.spyOn(HTMLMediaElement.prototype,'pause').mockImplementation(()=>{});
  vi.spyOn(HTMLMediaElement.prototype,'load').mockImplementation(()=>{});
});
afterEach(()=>{if(app){app.unmount();app=null;}window.history.replaceState({},'','/');vi.restoreAllMocks();vi.unstubAllGlobals();});

test('V3: saving the transcript names the transcript revision, next to the button and at the top, and says the boundary is now stale',async()=>{
  await openSession();
  await change(document.querySelectorAll('select[aria-label="角色"]')[1],'UNKNOWN');
  button('保存为新修订').click();await settle();
  expect(puts).toHaveLength(1);
  expect(notice()).toContain('转写修订 2 已保存');
  expect(notice()).toContain('题目边界仍绑定转写修订 1，需要重新保存题目边界后才能生成复盘');
  const status=button('保存为新修订').parentElement.querySelector('[data-transcript-save-status]');
  expect(status).toBeTruthy();
  expect(status.getAttribute('role')).toBe('status');
  expect(status.textContent).toContain('转写修订 2 已保存');
  expect(status.textContent).toContain('仍绑定转写修订 1');
});

test('V3: with no saved boundary the transcript notice does not claim a binding',async()=>{
  outline={revision:0,transcript_revision:1,bound_transcript_revision:0,groups:[]};
  await openSession();
  await change(document.querySelector('textarea'),'合成问题（已校对）');
  button('保存为新修订').click();await settle();
  expect(notice()).toContain('转写修订 2 已保存');
  expect(notice()).not.toContain('仍绑定');
  expect(document.querySelector('[data-transcript-save-status]').textContent).toContain('转写修订 2 已保存');
});

test('V3: a refused transcript save is written next to the button',async()=>{
  // The page shows history revision 1 while revision 2 is current.
  transcript={...transcript,revision:1,current_revision:2};
  await openSession();
  expect(button('保存为新修订').disabled).toBe(true);
  // A history revision cannot be saved; Ctrl+S reaches save() anyway and the refusal is shown here.
  window.dispatchEvent(new KeyboardEvent('keydown',{key:'s',code:'KeyS',ctrlKey:true,bubbles:true,cancelable:true}));await settle();
  expect(puts).toHaveLength(0);
  const status=document.querySelector('[data-transcript-save-status]');
  expect(status.getAttribute('role')).toBe('alert');
  expect(status.textContent).toContain('历史修订只读');
});

test('V4-1 through the page: editing the transcript blocks 生成新报告 until it is saved, then the stale boundary does',async()=>{
  await openSession();
  expect(generate().disabled).toBe(false);
  expect(document.querySelector('[data-generate-blockers]')).toBeNull();
  await change(document.querySelector('textarea'),'合成问题（未保存）');
  expect(generate().disabled).toBe(true);
  expect(blocker('transcript-dirty').textContent).toContain('转写有未保存的改动');
  await change(document.querySelector('textarea'),'合成问题');
  expect(blocker('transcript-dirty')).toBeNull();
  expect(generate().disabled).toBe(false);
  await change(document.querySelectorAll('select[aria-label="角色"]')[0],'UNKNOWN');
  expect(blocker('transcript-dirty')).not.toBeNull();
  button('保存为新修订').click();await settle();await settle();
  expect(blocker('transcript-dirty')).toBeNull();
  expect(blocker('outline-stale').textContent).toContain('题目边界基于旧的转写修订');
  expect(generate().disabled).toBe(true);
});

test('V5: with a running review 保存为新修订 (and Ctrl+S) asks first; cancel sends nothing, confirm saves',async()=>{
  reviews=[{task_id:'task-run',status:'RUNNING',source_revision:1,outline_revision:1,stale:false}];
  await openSession();
  expect(blocker('review-active')).not.toBeNull();
  await change(document.querySelector('textarea'),'合成问题（改）');
  const confirm=vi.spyOn(window,'confirm').mockReturnValue(false);
  button('保存为新修订').click();await settle();
  expect(confirm).toHaveBeenCalledTimes(1);
  expect(confirm.mock.calls[0][0]).toBe(RUNNING_SAVE_CONFIRM);
  expect(puts).toHaveLength(0);
  window.dispatchEvent(new KeyboardEvent('keydown',{key:'s',code:'KeyS',ctrlKey:true,bubbles:true,cancelable:true}));await settle();
  expect(confirm).toHaveBeenCalledTimes(2);
  expect(puts).toHaveLength(0);
  confirm.mockReturnValue(true);
  button('保存为新修订').click();await settle();
  expect(confirm).toHaveBeenCalledTimes(3);
  expect(puts).toHaveLength(1);
  expect(notice()).toContain('转写修订 2 已保存');
});
