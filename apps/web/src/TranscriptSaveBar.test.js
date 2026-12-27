import {afterEach,beforeEach,expect,test,vi} from 'vitest';
import {createApp,nextTick} from 'vue';
import {readFileSync} from 'node:fs';
import {resolve} from 'node:path';
import App from './App.vue';

// PF-OPS-JOURNEY-01 J4: the transcript editor's "保存为新修订" bar stays at the bottom of the visible
// column while a long transcript scrolls, like the outline editor's bar (PF-UI-05 F1). jsdom has no
// layout, so this checks the structure and the CSS that make sticky work; a real-stack screenshot
// covers the rendering. Synthetic data only.
const media={media_id:'77777777-7777-4777-8777-777777777777',filename:'synthetic.wav',kind:'WAV',size_bytes:32044,duration_ms:90000};
let app,transcript,puts;
function response(body,status=200){return {ok:status>=200&&status<300,status,json:async()=>structuredClone(body),text:async()=>JSON.stringify(body)};}
async function settle(){for(let i=0;i<14;i++){await Promise.resolve();await nextTick();}await new Promise(resolve=>setTimeout(resolve,0));}
async function waitFor(selector){for(let i=0;i<60;i++){await settle();if(document.querySelector(selector))return document.querySelector(selector);}throw new Error(`missing ${selector}: ${document.body.textContent.slice(0,500)}`);}
function button(text){const found=[...document.querySelectorAll('button')].find(item=>item.textContent.trim()===text);if(!found)throw new Error(`button missing: ${text}`);return found;}
function cssRule(css,selector){return css.match(new RegExp(`(?:^|\\n)${selector.replace(/[.*+?^${}()|[\]\\]/g,'\\$&')}\\s*\\{([^}]*)\\}`))?.[1]??null;}
async function openSession(){
  window.history.replaceState({},'',`/workbench/${media.media_id}`);
  document.body.innerHTML='<div id="test-app"></div>';app=createApp(App);app.mount('#test-app');
  await settle();await waitFor('.jump');await settle();
}

beforeEach(()=>{
  window.history.replaceState({},'','/');
  sessionStorage.clear();sessionStorage.setItem('pf_token','synthetic-test-session');puts=[];
  // 40 rows: far taller than the column, so the bar has something to stay above.
  transcript={source_id:'source-fixture',media_id:media.media_id,revision:1,current_revision:1,source_sha256:'c'.repeat(64),
    speaker_revision:0,origin:'MACHINE',provider:'deepgram-fixture',model:'nova-3',
    segments:Array.from({length:40},(_,index)=>({id:`seg-${index+1}`,startMs:index*2000,endMs:index*2000+1800,text:`合成句段 ${index+1}`,
      speakerId:`speaker-${index%2}`,role:index%2?'ME':'INTERVIEWER',track:index%2,confidence:null}))};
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
    if(path.endsWith('/review/outline'))return response({revision:0,transcript_revision:transcript.current_revision,bound_transcript_revision:0,groups:[]});
    if(path.endsWith('/review/practice'))return response([]);
    if(path.endsWith('/review')&&method==='GET')return response([]);
    if(path.endsWith(`/media/${media.media_id}/materials`))return response({revision:0,materials:[]});
    if(path.endsWith('/materials'))return response([]);
    throw new Error(`unexpected request ${method} ${path}`);
  }));
  vi.spyOn(HTMLMediaElement.prototype,'play').mockResolvedValue();
  vi.spyOn(HTMLMediaElement.prototype,'pause').mockImplementation(()=>{});
  vi.spyOn(HTMLMediaElement.prototype,'load').mockImplementation(()=>{});
});
afterEach(()=>{if(app){app.unmount();app=null;}window.history.replaceState({},'','/');vi.restoreAllMocks();vi.unstubAllGlobals();});

test('J4: the bar holding 保存为新修订 is the last, sticky element of the transcript editor, after every segment row',async()=>{
  await openSession();
  const bar=document.querySelector('[data-transcript-save-bar]');
  expect(bar).not.toBeNull();
  expect(bar.classList.contains('transcript-save-bar')).toBe(true);
  expect(bar.contains(button('保存为新修订'))).toBe(true);
  // Last child of the transcript panel, so it stays pinned over all 40 rows of the segment list.
  const panel=bar.parentElement;
  expect(panel.matches('section.panel')).toBe(true);
  expect(panel.lastElementChild).toBe(bar);
  const list=panel.querySelector('.segment-list');
  expect(list.querySelectorAll('.segment')).toHaveLength(40);
  expect(list.compareDocumentPosition(bar)&Node.DOCUMENT_POSITION_FOLLOWING).toBeTruthy();
  // Its scroll container is the listening column; nothing in between is a details element (whose
  // overflow:hidden would turn sticky off).
  expect(bar.closest('.col-listen')).not.toBeNull();
  expect(bar.closest('details')).toBeNull();
});

test('J4: the save result is still written inside the bar, right next to the button',async()=>{
  await openSession();
  button('保存为新修订').click();await settle();
  expect(puts).toHaveLength(1);
  const bar=document.querySelector('[data-transcript-save-bar]');
  const status=bar.querySelector('[data-transcript-save-status]');
  expect(status).not.toBeNull();
  expect(status.parentElement).toBe(button('保存为新修订').parentElement);
  expect(status.textContent).toContain('转写修订 2 已保存');
});

test('J4: style.css makes the bar sticky at the bottom, beside the outline bar, and the panel does not clip it',()=>{
  const css=readFileSync(resolve('apps/web/src/style.css'),'utf8').replace(/\r\n/g,'\n');
  const rule=cssRule(css,'.transcript-save-bar');
  expect(rule).not.toBeNull();
  expect(rule).toMatch(/position:\s*sticky/);
  expect(rule).toMatch(/bottom:\s*0/);
  expect(rule).toMatch(/background:\s*var\(--/);
  // Written next to the PF-UI-05 F1 outline bar, not appended at the end of the file.
  const outlineAt=css.indexOf('.outline-save-bar {'),transcriptAt=css.indexOf('.transcript-save-bar {');
  expect(outlineAt).toBeGreaterThan(-1);
  expect(Math.abs(transcriptAt-outlineAt)).toBeLessThan(1500);
  expect(transcriptAt).toBeLessThan(css.length/2);
  // A clipping panel or column would turn sticky off.
  for(const selector of ['.panel','.panel-compact'])expect(cssRule(css,selector)??'').not.toMatch(/overflow\s*:\s*(hidden|clip)/);
});
