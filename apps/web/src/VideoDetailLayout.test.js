import {afterEach,beforeEach,expect,test,vi} from 'vitest';
import {createApp,nextTick} from 'vue';
import {readFileSync} from 'node:fs';
import {resolve} from 'node:path';
import VideoLearning from './VideoLearning.vue';

// PF-UI-06: the detail layout (U0 ①–⑥) and the sidebar's tab semantics (W6). Synthetic data only.
const A='aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa',B='bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbbb',D='dddddddd-dddd-4ddd-8ddd-dddddddddddd';
const video=(id,title,status,owner)=>({video_id:id,title,duration_ms:125000,source_version:3,status,owner_id:owner,play_count:1204,danmu_count:86});
const seg=(id,start,origin)=>({segment_id:id,video_id:A,source_version:3,start_ms:start,end_ms:start+900,source_type:'NARRATION',origin,text:`合成片段 ${id}`});
let app,routes;
const response=(body,status=200)=>({ok:status>=200&&status<300,status,headers:{get:()=>null},json:async()=>structuredClone(body),text:async()=>JSON.stringify(body)});
async function settle(){for(let i=0;i<20;i++){await Promise.resolve();await nextTick();}await new Promise(resolve=>setTimeout(resolve,0));}
function mount(){document.body.innerHTML='<div id="root"></div>';app=createApp(VideoLearning,{token:'synthetic-session',playerReady:true});app.mount('#root');}
const button=label=>[...document.querySelectorAll('.video-learning button')].find(item=>item.textContent.trim()===label);
const tabs=()=>[...document.querySelectorAll('.vd-side [role="tab"]')];
const panels=()=>[...document.querySelectorAll('.vd-side [role="tabpanel"]')];
function published(id){
  routes[`GET /api/v1/videos/${id}/segments?sourceVersion=3`]=()=>response([seg(7,100,'SYNTHETIC_SCRIPT'),seg(8,1200,'ASR'),seg(9,2400,'ASR')]);
  routes[`GET /api/v1/videos/${id}/danmu/window?sourceVersion=3&afterMs=0&afterId=0&limit=200`]=()=>response({items:[],has_more:false,next_after_ms:0,next_after_id:0,revision:0});
}
beforeEach(()=>{
  routes={'GET /api/v1/videos':()=>response([video(A,'合成公开 A','PUBLISHED',2),video(B,'合成公开 B','PUBLISHED',2)]),'GET /api/v1/videos/mine':()=>response([])};
  published(A);published(B);
  vi.spyOn(HTMLMediaElement.prototype,'play').mockResolvedValue();
  vi.spyOn(HTMLMediaElement.prototype,'pause').mockImplementation(()=>{});
  vi.spyOn(HTMLMediaElement.prototype,'load').mockImplementation(()=>{});
  globalThis.Element.prototype.scrollIntoView=vi.fn();
  vi.stubGlobal('fetch',vi.fn(async(url,options={})=>{
    const key=`${options.method||'GET'} ${String(url)}`;const route=routes[key];
    if(!route)throw new Error(`unexpected ${key}`);return route(options);
  }));
});
afterEach(()=>{app?.unmount();app=null;delete globalThis.Element.prototype.scrollIntoView;document.documentElement.removeAttribute('data-reduce-motion');vi.restoreAllMocks();vi.unstubAllGlobals();});

test('an open video sits above the lists, with title, data row and the source mix of its loaded segments',async()=>{
  mount();await settle();
  document.querySelector('.video-learning .media-list button').click();await settle();
  const detail=document.querySelector('.video-detail');
  expect(detail.compareDocumentPosition(document.querySelector('.video-learning .media-list'))&Node.DOCUMENT_POSITION_FOLLOWING).toBeTruthy();
  // A card picked in the list brings the detail above it into view.
  expect(globalThis.Element.prototype.scrollIntoView.mock.contexts.at(-1)).toBe(detail);
  expect(globalThis.Element.prototype.scrollIntoView).toHaveBeenLastCalledWith({behavior:'smooth',block:'start'});
  expect(detail.querySelector('h3').textContent).toBe('合成公开 A');
  const meta=detail.querySelector('.vd-meta').textContent;
  expect(meta).toContain('1204 次播放');expect(meta).toContain('86 条弹幕');expect(meta).toContain('02:05');expect(meta).toContain('v3');
  expect(meta).not.toContain('发布时间');
  expect([...detail.querySelectorAll('.vd-chip')].map(item=>item.textContent)).toEqual(['合成片段 1','自动转写 2']);
  // The player and the danmaku bar come before the title; the sidebar sits after the stage in the DOM.
  const stage=detail.querySelector('.vd-stage');
  expect([...stage.children].map(item=>item.className.split(' ')[0])).toEqual(['vd-player','vd-bar','vd-info','vd-actions']);
  expect(stage.compareDocumentPosition(detail.querySelector('.vd-side'))&Node.DOCUMENT_POSITION_FOLLOWING).toBeTruthy();
});

test('sidebar tabs are a tablist with linked panels; arrows switch panels and hidden ones stay in the DOM (W6)',async()=>{
  mount();await settle();
  document.querySelector('.video-learning .media-list button').click();await settle();
  const list=document.querySelector('.vd-side [role="tablist"]');
  expect(list.getAttribute('aria-label')).toBe('视频侧栏');
  expect(tabs().map(tab=>tab.textContent.replace(/\d+$/,''))).toEqual(['视频内搜索','可核对来源','弹幕','更多视频']);
  for(const tab of tabs()){
    const panel=document.getElementById(tab.getAttribute('aria-controls'));
    expect(panel?.getAttribute('role')).toBe('tabpanel');
    expect(panel.getAttribute('aria-labelledby')).toBe(tab.id);
  }
  const visible=()=>panels().filter(panel=>!panel.hidden).map(panel=>panel.id);
  expect(visible()).toEqual(['vd-side-panel-search']);
  expect(tabs()[0].getAttribute('tabindex')).toBe('0');
  // Hidden panels keep their content: the source list is there before its tab is chosen.
  expect(document.querySelectorAll('.source-list li')).toHaveLength(3);
  tabs()[0].dispatchEvent(new KeyboardEvent('keydown',{key:'ArrowRight',bubbles:true}));await settle();
  expect(visible()).toEqual(['vd-side-panel-sources']);
  expect(document.activeElement).toBe(tabs()[1]);
  tabs()[1].dispatchEvent(new KeyboardEvent('keydown',{key:'End',bubbles:true}));await settle();
  expect(visible()).toEqual(['vd-side-panel-more']);
  expect(document.querySelector('#vd-side-panel-more').classList.contains('video-more')).toBe(true);
});

test('a draft offers only search and more videos, and the chosen tab falls back when it no longer applies',async()=>{
  routes['GET /api/v1/videos/mine']=()=>response([video(D,'合成草稿 D','DRAFT',1)]);
  routes[`GET /api/v1/videos/${D}/mine/segments?sourceVersion=3`]=()=>response([]);
  routes[`GET /api/v1/videos/${D}/mine/units?sourceVersion=3`]=()=>response({video_id:D,source_version:3,units:[],latest_job:null});
  mount();await settle();
  document.querySelector('.video-learning .media-list button').click();await settle();
  tabs()[2].click();await settle();
  expect(panels().filter(panel=>!panel.hidden).map(panel=>panel.id)).toEqual(['vd-side-panel-danmu']);
  document.querySelectorAll('.video-learning .media-list')[1].querySelector('button').click();await settle();
  expect(tabs().map(tab=>tab.textContent.replace(/\d+$/,''))).toEqual(['视频内搜索','更多视频']);
  expect(panels().filter(panel=>!panel.hidden).map(panel=>panel.id)).toEqual(['vd-side-panel-search']);
  expect(document.querySelector('.vd-player video').getAttribute('src')).toContain('preview=true');
  // The author's tools are one always-open card; viewers never see it.
  expect(document.querySelector('[aria-label="作者工具"]').textContent).toContain('仅作者可见');
  expect(button('显式发布')).toBeTruthy();
  expect(button('写学习卡')).toBeUndefined();
});

test('the action bar jumps to the ask box and the learning cards without a request; reduced motion jumps instantly',async()=>{
  mount();await settle();
  document.querySelector('.video-learning .media-list button').click();await settle();
  const before=fetch.mock.calls.length;
  button('问视频').click();await settle();
  expect(globalThis.Element.prototype.scrollIntoView).toHaveBeenLastCalledWith({behavior:'smooth',block:'start'});
  expect(document.activeElement).toBe(document.querySelector('input[placeholder="输入与片段有关的问题"]'));
  document.documentElement.setAttribute('data-reduce-motion','true');
  button('写学习卡').click();await settle();
  expect(globalThis.Element.prototype.scrollIntoView).toHaveBeenLastCalledWith({behavior:'auto',block:'start'});
  expect(document.activeElement.closest('.learning-cards')).not.toBeNull();
  expect(fetch.mock.calls.length).toBe(before);
  expect(document.querySelector('[aria-label="作者工具"]')).toBeNull();
});

test('the upload form opens from the page head and stays in the DOM while closed',async()=>{
  mount();await settle();
  const toggle=button('上传音视频');
  const form=document.getElementById(toggle.getAttribute('aria-controls'));
  expect(toggle.getAttribute('aria-expanded')).toBe('false');
  expect(form.style.display).toBe('none');
  expect(form.querySelector('input[type="file"]')).not.toBeNull();
  expect(button('上传为草稿')).toBeTruthy();
  toggle.click();await settle();
  expect(toggle.getAttribute('aria-expanded')).toBe('true');
  expect(form.style.display).toBe('');
});

test('the new styles only use tokens, add no motion, and pin only the review card head (W4, W6, U0 ⑦)',()=>{
  const css=readFileSync(resolve('apps/web/src/style.css'),'utf8');
  const section=css.slice(css.indexOf('PF-UI-06 · 视频详情页'));
  expect(section.length).toBeGreaterThan(1000);
  expect(section).not.toMatch(/#[0-9a-fA-F]{3,8}\b|rgba?\(|hsla?\(/);
  expect(section).not.toMatch(/\btransition\s*:|\banimation\s*:/);
  expect(section).toMatch(/\.review > \.panel-head \{ position: sticky;/);
  expect(css.match(/\.generate-blockers \{[^}]*\}/)[0]).not.toMatch(/sticky/);
  const tokens=readFileSync(resolve('apps/web/src/ui/tokens.css'),'utf8');
  const dark=tokens.slice(tokens.indexOf(':root[data-theme="dark"]'));
  for(const name of ['--chip-bg','--chip-fg','--danmaku-bar-bg','--card-hover-border','--toolbar-bg','--shadow-sticky']){
    expect(tokens.slice(0,tokens.indexOf(':root[data-theme="dark"]'))).toContain(`${name}:`);
    expect(dark).toContain(`${name}:`);
  }
});
