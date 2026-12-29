import {afterEach,beforeEach,expect,test,vi} from 'vitest';
import {createApp,h,nextTick,ref} from 'vue';
import {readFileSync} from 'node:fs';
import {spawnSync} from 'node:child_process';
import {resolve} from 'node:path';
import {createSeekState,densityBuckets,storyboardFrame} from '../../lib/long-media.js';
import {installMediaSession} from '../../lib/media-session.js';
import {mapLongVideo,validateLongIndex} from '../demo/longDemo.js';
import {createDanmuStreamController} from '../community/useDanmuStream.js';
import CommentThread from '../community/CommentThread.vue';
import TranscriptPanel from './TranscriptPanel.vue';
import DualPaneWorkbench from './DualPaneWorkbench.vue';
import {DEMO_VIDEOS} from '../demo/demoData.js';

let app;
async function settle() {for(let i=0;i<20;i++){await Promise.resolve();await nextTick();}}
function mount(component, props) {document.body.innerHTML='<div id="long-test"></div>'; app=createApp({render:()=>h(component,props)});return app.mount('#long-test');}
const fire=(el,event)=>el.dispatchEvent(new Event(event,{bubbles:true}));
function item() {
  return {id:'lc-test',kind:'video',category:'backend-arch',title_zh:'完整长课测试',original_title:'Original',creator:'讲者',publisher:'出版方',license:'CC BY 2.0',license_url:'https://example.org/license',duration_ms:2700000,
    stream_sources:[{url:'https://example.org/whole.webm',type:'video/webm'},{url:'https://example.org/whole.mp4',type:'video/mp4'}],
    captions:[{lang:'en',src:'long/captions/lc-test.en.vtt',origin:'PUBLISHER_MACHINE_TRANSCRIPT',label:'出版方机器转写 · 未经人工校对',cues:Array.from({length:1266},(_,i)=>({start_ms:i*2000,end_ms:(i+1)*2000,text:'原话 '+i}))},
      {lang:'zh-hans',src:'long/captions/lc-test.zh-hans.vtt',origin:'COMMUNITY_SUBTITLE',label:'社区字幕',cues:[{start_ms:2400000,end_ms:2402000,text:'中文原话'}]}],
    chapters:[{title:'开头',start_ms:0},{title:'尾部',start_ms:1200000}],danmaku:[{t_ms:10000,text:'开头讨论'},{t_ms:2400000,text:'尾部讨论'}],
    comments:[{text:'40:00 '+ '长评内容'.repeat(80),persona:'curator',pinned:true,likes:8,replies:[{text:'回复原话',persona:'v01',likes:2}]}],counts:{danmaku:2,comments:1,replies:1}};
}
beforeEach(()=>{
  sessionStorage.clear();localStorage.clear();
  vi.spyOn(HTMLMediaElement.prototype,'pause').mockImplementation(()=>{});
  vi.spyOn(HTMLMediaElement.prototype,'play').mockResolvedValue();
  vi.spyOn(HTMLMediaElement.prototype,'load').mockImplementation(()=>{});
  vi.stubGlobal('fetch',vi.fn(async()=>({ok:true,status:200,json:async()=>({}),text:async()=>''})));
});
afterEach(()=>{app?.unmount();app=null;vi.useRealTimers();vi.restoreAllMocks();vi.unstubAllGlobals();document.body.innerHTML='';});

test('generator node:test fixtures cover validation, copying, duration, missing data and byte budget',()=>{
  const result=spawnSync('node',['--test',resolve(import.meta.dirname,'../../lib/long-demo-generator.node-test.mjs')],{encoding:'utf8'});
  expect(result.status,result.stdout+result.stderr).toBe(0);
  expect(result.stdout).toMatch(/pass 2/);
});
test('index is validated at the fetch boundary',()=>{
  expect(validateLongIndex({schema:'pitayaflow.long-demo-index.v1',items:[item()]}).items).toHaveLength(1);
  expect(()=>validateLongIndex({schema:'wrong',items:[]})).toThrow();
  expect(()=>validateLongIndex({schema:'pitayaflow.long-demo-index.v1',items:[{...item(),duration_ms:0}]})).toThrow();
  expect(()=>validateLongIndex({schema:'pitayaflow.long-demo-index.v1',items:[{...item(),captions:[{src:'https://foreign/captions.vtt'}]}]})).toThrow();
});
test('long index stays lazy and concurrent callers share one fetch',async()=>{
  vi.resetModules();
  const fetcher=vi.fn(async()=>({ok:true,json:async()=>({schema:'pitayaflow.long-demo-index.v1',items:[item()]})}));
  vi.stubGlobal('fetch',fetcher);
  const loader=await import('../demo/longDemo.js');
  expect(fetcher).not.toHaveBeenCalled();
  await Promise.all([loader.loadLongDemoIndex(),loader.loadLongDemoIndex()]);
  expect(fetcher).toHaveBeenCalledTimes(1);
  expect(fetcher.mock.calls[0][0]).toBe('/demo-media-long/index.json');
  const main=readFileSync(resolve(import.meta.dirname,'../../App.vue'),'utf8');
  expect(main).not.toMatch(/import\s+.*from\s+['"].*longDemo/);
});
test('storyboard locates frames across pages and clamps last frame',()=>{
  const board={interval_s:10,tile:[160,90],columns:10,pages:[{src:'first.jpg',frames:100,start_s:0},{src:'last.jpg',frames:171,start_s:1000}]};
  expect(storyboardFrame(board,24000)).toMatchObject({src:'first.jpg',frame:2,x:-320,y:0});
  expect(storyboardFrame(board,1640000)).toMatchObject({src:'last.jpg',frame:64,x:-640,y:-540});
  expect(storyboardFrame(board,2700000).frame).toBe(170);
  expect(storyboardFrame(board,2710000)).toBeNull();
  expect(storyboardFrame(null,1000)).toBeNull();
});
test('60 buckets use the full duration, include endpoint and reject invalid timestamps',()=>{
  const rows=[{t_ms:0},{playback_ms:2400000},{t_ms:2700000},{t_ms:-1},{t_ms:2700001}];
  const counts=densityBuckets(rows,2700000);
  expect(counts).toHaveLength(60);expect(counts[0]).toBe(1);expect(counts[53]).toBe(1);expect(counts[59]).toBe(1);expect(counts.reduce((a,b)=>a+b)).toBe(3);
});
test('latest long seek survives absent metadata, stale updates and source reset',()=>{
  const state=createSeekState();let ready=0,pos=0;
  const media={get readyState(){return ready;},get currentTime(){return pos;},set currentTime(v){if(ready)pos=v;}};
  state.request(media,10000,2700000);state.request(media,2400000,2700000);
  expect(state.accept(media)).toBeNull();ready=1;state.apply(media);
  expect(pos).toBe(2400);pos=8;expect(state.accept(media,true)).toBeNull();pos=2400;
  expect(state.accept(media,true)).toBe(2400000);expect(state.pending).toBeNull();
  state.request(media,2500000,2700000);state.reset();expect(state.pending).toBeNull();
});
test('workbench prioritizes MP4 over AV1 WebM and keeps full timeline until user opts into matching short preview',async()=>{
  const legacy=DEMO_VIDEOS[0];
  mount(DualPaneWorkbench,{demoMode:true,selectedVideo:mapLongVideo(item(),legacy)});await settle();
  let media=document.querySelector('video');
  expect([...media.querySelectorAll('source')].map(s=>s.getAttribute('src'))).toEqual(['https://example.org/whole.mp4','https://example.org/whole.webm']);
  expect([...media.querySelectorAll('track')].map(s=>s.getAttribute('src'))).toEqual(['/demo-media-long/captions/lc-test.en.vtt','/demo-media-long/captions/lc-test.zh-hans.vtt']);
  expect(document.querySelector('[data-prewritten-badge]').textContent).toContain('预写演示互动');
  fire(media,'error');await settle();
  // Never silently hijacks the 45-minute timeline on transient network error; user can retry or explicitly opt into local preview.
  expect(document.querySelector('[data-original-unavailable]').textContent).toContain('出版方原片暂不可用');
  expect(document.querySelector('[data-workbench-scrubber]').max).toBe('2700000');
  document.querySelector('[data-switch-local-preview]').click();await settle();
  media=document.querySelector('video');
  expect(document.querySelector('[data-original-unavailable]').textContent).toContain('片段预览');
  expect(media.getAttribute('src')).toBe(legacy.playback_url);
  expect(media.querySelectorAll('source')).toHaveLength(0);
});
test('unavailable original with no preview never substitutes unrelated media',async()=>{
  mount(DualPaneWorkbench,{demoMode:true,selectedVideo:mapLongVideo(item())});await settle();
  fire(document.querySelector('video'),'error');await settle();
  expect(document.querySelector('[data-original-unavailable]').textContent).toContain('出版方原片暂不可用');
  expect(document.querySelector('[data-switch-local-preview]')).toBeNull();
  expect(document.querySelector('video source').getAttribute('src')).toBe('https://example.org/whole.mp4');
});
test('45 minute workbench seeks to 40:00, keeps density stable, pages transcript and changes language',async()=>{
  mount(DualPaneWorkbench,{demoMode:true,selectedVideo:mapLongVideo(item())});await settle();
  const media=document.querySelector('video');let ready=0,pos=0;
  Object.defineProperty(media,'readyState',{get:()=>ready,configurable:true});
  Object.defineProperty(media,'duration',{value:2700,configurable:true});
  Object.defineProperty(media,'currentTime',{get:()=>pos,set:v=>{if(ready)pos=v;},configurable:true});
  const polygon=document.querySelector('[data-danmu-energy-bar] polygon').getAttribute('points');
  const scrub=document.querySelector('[data-workbench-scrubber]');scrub.value='2400000';fire(scrub,'input');await settle();
  fire(media,'timeupdate');await settle();expect(document.querySelector('[data-workbench-time]').textContent).toBe('40:00');
  ready=1;fire(media,'loadedmetadata');expect(pos).toBe(2400);fire(media,'seeked');await settle();
  expect(document.querySelector('[data-transcript-panel]').textContent).toContain('原话 1200');
  expect(document.querySelector('[data-transcript-panel] ol').children).toHaveLength(60);
  expect(document.querySelector('[data-danmu-energy-bar] polygon').getAttribute('points')).toBe(polygon);
  document.querySelector('.pf-cc-btn').click();await settle();
  expect(document.querySelector('[data-caption-overlay]').textContent).toContain('原话 1200');
  const language=document.querySelector('[aria-label="字幕语言"]');language.value='zh-hans';fire(language,'change');await settle();
  expect(document.querySelector('[data-caption-overlay]').textContent).toContain('中文原话');
  expect(document.body.textContent).toContain('未经人工校对');
});
test('comments fold at 280 characters, retain timestamp seek, likes, pin and insert current time',async()=>{
  const video=mapLongVideo(item());const seek=vi.fn(),submit=vi.fn();
  mount(CommentThread,{comments:video.comments,totalActive:2,maxMs:2700000,currentMs:2400000,onSeek:seek,onSubmit:submit});await settle();
  expect(document.body.textContent).not.toContain(video.comments[0].body);
  document.querySelector('[data-comment-expand]').click();await settle();
  expect(document.body.textContent).toContain(video.comments[0].body);
  document.querySelector('.ts-link').click();expect(seek).toHaveBeenCalledWith(2400000);
  expect(document.body.textContent).toContain('置顶');expect(document.body.textContent).toContain('预写演示互动');
  document.querySelector('[data-comment-insert-time]').click();await settle();
  expect(document.querySelector('textarea').value).toBe('40:00 ');
  document.querySelector('[data-comment-submit]').click();await settle();expect(submit.mock.calls[0][0].body).toBe('40:00');
});
test('transcript search renders only one page and click emits original timestamp',async()=>{
  const seek=vi.fn();mount(TranscriptPanel,{captions:mapLongVideo(item()).captions,onSeek:seek});await settle();
  expect(document.querySelector('ol').children).toHaveLength(60);
  const search=document.querySelector('input');search.value='原话 1200';fire(search,'input');await settle();
  expect(document.querySelector('ol').children).toHaveLength(1);document.querySelector('ol button').click();expect(seek).toHaveBeenCalledWith(2400000);
});
test('template danmaku are disabled by default; explicit test opt-in still works',async()=>{
  vi.useFakeTimers();const controller=createDanmuStreamController({demoIntervalMs:10});
  controller.connect({videoId:'v',demoMode:true,isReal:false});await vi.advanceTimersByTimeAsync(100);
  expect(controller.items.value).toEqual([]);controller.disconnect();
  const enabled=createDanmuStreamController({demoIntervalMs:10,enableTemplateDemo:true});enabled.connect({videoId:'v',demoMode:true,isReal:false});await vi.advanceTimersByTimeAsync(100);
  expect(enabled.items.value.length).toBeGreaterThan(0);enabled.disconnect();
});
test('audio Media Session metadata and chapter actions clean up and unsupported browsers degrade',()=>{
  const handlers={},session={setActionHandler:vi.fn((a,h)=>{handlers[a]=h;})};
  const seek=vi.fn(),media={currentTime:70,play:vi.fn(),pause:vi.fn()};
  const cleanup=installMediaSession({media,title:'播客',artist:'作者',chapters:[{start_ms:0},{start_ms:60000},{start_ms:120000}],seek,session,Metadata:class {constructor(v){Object.assign(this,v);}}});
  expect(session.metadata.title).toBe('播客');handlers.nexttrack();expect(seek).toHaveBeenLastCalledWith(120000);handlers.previoustrack();expect(seek).toHaveBeenLastCalledWith(60000);
  handlers.seekto({seekTime:2400});expect(seek).toHaveBeenLastCalledWith(2400000);cleanup();expect(session.metadata).toBeNull();expect(handlers.play).toBeNull();
  expect(()=>installMediaSession({media,seek,session:null})()).not.toThrow();
});

test('each source failure is tried before showing retry and optional local preview controls',async()=>{
  mount(DualPaneWorkbench,{demoMode:true,selectedVideo:mapLongVideo(item(),DEMO_VIDEOS[0])});await settle();
  const sources=document.querySelectorAll('video source');fire(sources[0],'error');await settle();
  expect(document.querySelector('[data-original-unavailable]')).toBeNull();
  fire(sources[1],'error');await settle();
  expect(document.querySelector('[data-original-unavailable]').textContent).toContain('出版方原片暂不可用');
  expect(document.querySelector('[data-switch-local-preview]')).not.toBeNull();
});
test('static authored danmaku remain complete beyond the old 600-item presentation limit',()=>{
  const controller=createDanmuStreamController();
  const seed=Array.from({length:900},(_,i)=>({danmu_id:'dm-'+i,video_id:'long',source_version:1,playback_ms:i*3000,text:'此处讨论 '+i,origin:'PRE_AUTHORED_DEMO'}));
  controller.connect({videoId:'long',demoMode:true,isReal:false,seedItems:seed});
  expect(controller.items.value).toHaveLength(900);controller.cover(2400000,true);expect(controller.items.value[800].text).toBe('此处讨论 800');controller.disconnect();
});
test('service histogram requests 60 buckets and rejects a response from an older source',async()=>{
  let resolveDensity;const counts=Array(60).fill(0);counts[20]=8;
  const request=vi.fn(async(url)=>{
    if(url.includes('/danmu/density')) return new Promise(resolve=>{resolveDensity=()=>resolve({ok:true,status:200,json:async()=>({video_id:'service-video',source_version:3,buckets:counts})});});
    return {ok:true,status:200,json:async()=>url.includes('/segments')?[]:{},body:null};
  });vi.stubGlobal('fetch',request);
  mount(DualPaneWorkbench,{token:'test',demoMode:false,strictReal:true,playerReady:true,selectedVideo:{video_id:'service-video',source_version:3,title:'课程',duration_ms:2700000}});await settle();
  expect(request.mock.calls.some(([url])=>url.includes('/danmu/density?buckets=60&sourceVersion=3'))).toBe(true);
  expect(document.querySelector('[data-local-density]').textContent).toBe('局部估算');
  resolveDensity();await settle();expect(document.querySelector('[data-local-density]')).toBeNull();
});
test('audio uses official MP3 sources and retains chapters and transcript',async()=>{
  const audioItem={...item(),kind:'audio',stream_sources:[{url:'https://example.org/podcast.mp3',type:'audio/mpeg'}]};
  mount(DualPaneWorkbench,{demoMode:true,selectedVideo:mapLongVideo(audioItem)});await settle();
  expect(document.querySelector('video')).toBeNull();
  expect(document.querySelector('audio source').getAttribute('src')).toBe('https://example.org/podcast.mp3');
  expect(document.querySelector('[data-public-audio]').textContent).toContain('完整长课测试');
  expect(document.querySelector('[data-transcript-panel]')).not.toBeNull();
  expect(document.body.textContent).toContain('尾部');
});

test('metadata at an unchanged playhead does not wait for a seeked event that browsers will never send',()=>{
  const state=createSeekState(),media={readyState:1,seeking:false,currentTime:0};
  expect(state.request(media,0,2700000)).toBe(0);expect(state.pending).toBeNull();
  media.currentTime=5;expect(state.accept(media)).toBe(5000);
});

test('hover preview loads only the matching storyboard page and chapter title',async()=>{
  const board={interval_s:10,tile:[160,90],columns:10,pages:[{src:'long/storyboard/page0.jpg',frames:100,start_s:0},{src:'long/storyboard/page1.jpg',frames:171,start_s:1000}]};
  mount(DualPaneWorkbench,{demoMode:true,selectedVideo:mapLongVideo({...item(),storyboard:board})});await settle();
  expect(document.querySelector('[data-storyboard-preview]')).toBeNull();
  const scrub=document.querySelector('.pf-scrubber-wrap');scrub.getBoundingClientRect=()=>({left:0,width:270});
  scrub.dispatchEvent(new MouseEvent('mousemove',{clientX:240,bubbles:true}));await settle();
  const preview=document.querySelector('[data-storyboard-preview]');
  expect(preview.style.backgroundImage).toContain('/demo-media-long/storyboard/page1.jpg');
  expect(document.querySelector('.pf-scrubber-preview').textContent).toContain('40:00');
  expect(document.querySelector('.pf-scrubber-preview').textContent).toContain('尾部');
  fire(scrub,'mouseleave');await settle();expect(document.querySelector('[data-storyboard-preview]')).toBeNull();
});
test.each(['failure','wrong-version'])('service density %s keeps the local estimate labelled',async mode=>{
  vi.stubGlobal('fetch',vi.fn(async url=>{
    if(url.includes('/danmu/density')) {
      if(mode==='failure') throw new Error('offline');
      return {ok:true,status:200,json:async()=>({video_id:'service-video',source_version:2,buckets:Array(60).fill(9)})};
    }
    return {ok:true,status:200,json:async()=>url.includes('/segments')?[]:{},body:null};
  }));
  mount(DualPaneWorkbench,{token:'test',strictReal:true,playerReady:true,selectedVideo:{video_id:'service-video',source_version:3,title:'课程',duration_ms:2700000}});await settle();
  expect(document.querySelector('[data-local-density]').textContent).toBe('局部估算');
});


test('actual media duration survives reactive source remapping after an estimated index duration',async()=>{
  const video=ref(mapLongVideo(item()));
  mount({render:()=>h(DualPaneWorkbench,{demoMode:true,selectedVideo:video.value})});await settle();
  const media=document.querySelector('video');
  Object.defineProperty(media,'duration',{value:2680,configurable:true});
  Object.defineProperty(media,'readyState',{value:1,configurable:true});
  fire(media,'loadedmetadata');await settle();
  expect(document.querySelector('[data-workbench-scrubber]').max).toBe('2680000');
  video.value.title='更新展示标题';await settle();
  expect(document.querySelector('[data-workbench-scrubber]').max).toBe('2680000');
});

test('external publisher long streams omit crossorigin to prevent CORS blocking while same-origin previews keep it',async()=>{
  mount(DualPaneWorkbench,{demoMode:true,selectedVideo:mapLongVideo(item())});await settle();
  const externalVideo=document.querySelector('video');
  expect(externalVideo.hasAttribute('crossorigin')).toBe(false);
  app.unmount();
  mount(DualPaneWorkbench,{demoMode:true,selectedVideo:{video_id:'local-short',source_version:1,title:'同源短片',media_kind:'MP4',duration_ms:20000,playback_url:'/demo-media/fosdem-zgc-onramp.mp4'}});await settle();
  const localVideo=document.querySelector('video');
  expect(localVideo.getAttribute('crossorigin')).toBe('anonymous');
});
