import {afterEach,beforeEach,expect,test,vi} from 'vitest';
import {createApp,nextTick} from 'vue';
import App from './App.vue';
import SpeakerMapPanel from './SpeakerMapPanel.vue';

// PF-CONFIRM-02 A. Synthetic transcript only: two machine speakers, every role still unknown.
const media={media_id:'11111111-1111-4111-8111-111111111111',filename:'synthetic.mp4',kind:'MP4',size_bytes:4096,duration_ms:9000};
let transcript,requests,app;
function response(body,status=200){return {ok:status>=200&&status<300,status,json:async()=>structuredClone(body),text:async()=>JSON.stringify(body)};}
async function settle(){for(let i=0;i<12;i++){await Promise.resolve();await nextTick();}await new Promise(resolve=>setTimeout(resolve,0));}
async function waitFor(selector){for(let i=0;i<50;i++){await settle();if(document.querySelector(selector))return;}throw new Error(`missing ${selector}`);}
async function choose(select,value){select.value=value;select.dispatchEvent(new Event('change',{bubbles:true}));await settle();}
const segment=(id,startMs,endMs,speakerId)=>({id,startMs,endMs,text:`合成 ${id}`,speakerId,role:'UNKNOWN',track:0,confidence:null});
beforeEach(()=>{
  sessionStorage.clear();sessionStorage.setItem('pf_token','synthetic-test-session');requests=[];
  transcript={source_id:'source-fixture',media_id:media.media_id,revision:1,current_revision:1,source_sha256:'a'.repeat(64),
    speaker_revision:0,origin:'MACHINE',provider:'deepgram-fixture',model:'nova-3',segments:[
      segment('seg-1',0,2000,'speaker-0'),segment('seg-2',2100,5000,'speaker-1'),
      segment('seg-3',5100,6000,'speaker-0'),segment('seg-4',6100,9000,'speaker-1')]};
  Object.defineProperty(navigator,'serviceWorker',{configurable:true,value:{controller:{postMessage:vi.fn()},register:vi.fn(async()=>({})),ready:Promise.resolve({}),addEventListener:vi.fn(),removeEventListener:vi.fn()}});
  vi.stubGlobal('fetch',vi.fn(async(url,options={})=>{
    const path=String(url),method=options.method||'GET';requests.push({path,method,body:options.body});
    if(path.endsWith('/media')&&method==='GET')return response([media]);
    if(path.endsWith('/transcript')&&method==='PUT'){
      const payload=JSON.parse(options.body);
      transcript={...transcript,revision:2,current_revision:2,speaker_revision:1,origin:'HUMAN',segments:payload.segments};
      return response(transcript);
    }
    if(path.endsWith('/transcript'))return response(transcript);
    if(path.endsWith('/review/outline'))return response({revision:0,transcript_revision:transcript.current_revision,bound_transcript_revision:0,groups:[]});
    if(path.endsWith('/review')||path.endsWith('/review/practice')||path.endsWith('/materials'))return response(path.endsWith(`/media/${media.media_id}/materials`)?{revision:0,materials:[]}:[]);
    throw new Error(`unexpected request ${method} ${path}`);
  }));
  vi.spyOn(HTMLMediaElement.prototype,'play').mockResolvedValue();
  vi.spyOn(HTMLMediaElement.prototype,'pause').mockImplementation(()=>{});
  vi.spyOn(HTMLMediaElement.prototype,'load').mockImplementation(()=>{});
});
afterEach(()=>{app?.unmount();app=null;vi.restoreAllMocks();vi.unstubAllGlobals();});

test('the panel shows totals per speaker and never preselects an interviewer',async()=>{
  document.body.innerHTML='<div id="panel-test"></div>';
  const applied=[],seeks=[];
  app=createApp(SpeakerMapPanel,{segments:transcript.segments,onApply:map=>applied.push(map),onSeek:item=>seeks.push(item)});
  app.mount('#panel-test');await settle();
  const rows=[...document.querySelectorAll('[data-speaker]')];
  expect(rows.map(row=>row.dataset.speaker)).toEqual(['speaker-0','speaker-1']);
  expect(rows[0].textContent).toContain('2 段');expect(rows[0].textContent).toContain('首次 00:00');
  expect(rows[1].textContent).toContain('首次 00:02');
  expect(document.querySelector('select[aria-label="speaker-0 的角色"]').value).toBe('UNKNOWN');
  expect(document.querySelector('select[aria-label="speaker-1 的角色"]').value).toBe('UNKNOWN');
  expect(document.querySelector('[data-apply-speaker-map]').disabled).toBe(true);
  rows[1].querySelector('button').click();await settle();
  // seg-2 and seg-4 are both 2.9 s; a tie goes to the earlier segment.
  expect(seeks[0].id).toBe('seg-2');
  await choose(document.querySelector('select[aria-label="speaker-1 的角色"]'),'ME');
  document.querySelector('[data-apply-speaker-map]').click();await settle();
  expect(applied).toEqual([{'speaker-0':'UNKNOWN','speaker-1':'ME'}]);
});

test('应用到草稿 only rewrites the draft; 保存为新修订 sends exactly one PUT with the mapped roles',async()=>{
  window.history.replaceState({},'','/workbench');
  document.body.innerHTML='<div id="test-app"></div>';app=createApp(App);app.mount('#test-app');await settle();
  document.querySelector('.media-list button').click();await waitFor('[data-speaker-map]');
  await choose(document.querySelector('select[aria-label="speaker-0 的角色"]'),'INTERVIEWER');
  await choose(document.querySelector('select[aria-label="speaker-1 的角色"]'),'ME');
  document.querySelector('[data-apply-speaker-map]').click();await settle();
  expect(requests.filter(item=>item.method==='PUT')).toHaveLength(0);
  expect([...document.querySelectorAll('select[aria-label="角色"]')].map(select=>select.value)).toEqual(['INTERVIEWER','ME','INTERVIEWER','ME']);
  expect(document.body.textContent).toContain('尚未保存');
  // Per-segment correction still works after the batch apply.
  await choose(document.querySelectorAll('select[aria-label="角色"]')[3],'UNKNOWN');
  expect(requests.filter(item=>item.method==='PUT')).toHaveLength(0);
  [...document.querySelectorAll('button')].find(item=>item.textContent.trim()==='保存为新修订').click();await settle();
  const puts=requests.filter(item=>item.method==='PUT');
  expect(puts).toHaveLength(1);
  expect(puts[0].path).toContain(`/media/${media.media_id}/transcript`);
  const sent=JSON.parse(puts[0].body);
  expect(sent.expectedRevision).toBe(1);
  expect(sent.segments.map(item=>item.role)).toEqual(['INTERVIEWER','ME','INTERVIEWER','UNKNOWN']);
  expect(sent.segments.map(item=>item.speakerId)).toEqual(['speaker-0','speaker-1','speaker-0','speaker-1']);
  expect(document.body.textContent).toContain('修订 2 已保存');
});
