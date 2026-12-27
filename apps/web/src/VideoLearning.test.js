import {afterEach,beforeEach,expect,test,vi} from 'vitest';
import {createApp,nextTick} from 'vue';
import VideoLearning from './VideoLearning.vue';

const id='aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa';
const video={video_id:id,title:'获准合成片段',duration_ms:2000,source_version:1,status:'PUBLISHED',owner_id:1};
let app,inventory,mine,danmu;
const feedback={video_id:id,source_version:1,sampling:'当前已发布版本的最近 500 条弹幕；按 10 秒播放区间聚合',rule:'问号或明确疑问词',disclaimer:'观众疑问提示；原话不代表视频事实。',groups:[{start_ms:0,end_ms:10000,question_count:3,participant_count:2,samples:[{playback_ms:800,sent_at:'2026-11-06T00:00:00Z',text:'为什么这里这样？'},{playback_ms:1200,sent_at:'2026-11-06T00:00:01Z',text:'怎么操作？'}]}]};
const response=(body,status=200)=>({ok:status>=200&&status<300,status,json:async()=>structuredClone(body),text:async()=>JSON.stringify(body)});
async function settle(){for(let i=0;i<15;i++){await Promise.resolve();await nextTick();}await new Promise(resolve=>setTimeout(resolve,0));}
function button(label){const found=[...document.querySelectorAll('.video-learning button')].find(item=>item.textContent.trim()===label);if(!found)throw new Error(`button missing: ${label}`);return found;}
async function change(element,value){element.value=value;element.dispatchEvent(new Event('input',{bubbles:true}));await settle();}
function mount(){document.body.innerHTML='<div id="root"></div>';app=createApp(VideoLearning,{token:'synthetic-session',playerReady:true});app.mount('#root');}
beforeEach(()=>{
  inventory=[{...video}];mine=[];danmu=[];
  vi.spyOn(HTMLMediaElement.prototype,'play').mockResolvedValue();
  vi.spyOn(HTMLMediaElement.prototype,'pause').mockImplementation(()=>{});
  vi.spyOn(HTMLMediaElement.prototype,'load').mockImplementation(()=>{});
  vi.stubGlobal('fetch',vi.fn(async(url,options={})=>{
    const path=String(url),method=options.method||'GET';
    if(path==='/api/v1/videos'&&method==='GET')return response(inventory);
    if(path==='/api/v1/videos/mine')return response(mine);
    if(path===`/api/v1/videos/${id}/segments?sourceVersion=1`)return response([{segment_id:7,video_id:id,source_version:1,start_ms:100,end_ms:900,source_type:'NARRATION',origin:'SYNTHETIC_SCRIPT',text:'合成片段说明工作原理'}]);
    if(path===`/api/v1/videos/${id}/danmu?sourceVersion=1`)return response(danmu);
    // PF-S3-02: the player now reads /danmu/window pages; this fixture serves everything as one page.
    if(path.startsWith(`/api/v1/videos/${id}/danmu/window?sourceVersion=1&`))return response({items:danmu,has_more:false,next_after_ms:danmu.at(-1)?.playback_ms??0,next_after_id:danmu.at(-1)?.danmu_id??0,revision:danmu.length});
    if(path===`/api/v1/videos/${id}/author-feedback?sourceVersion=1`)return response(feedback);
    if(path===`/api/v1/videos/${id}/danmu`&&method==='POST'){
      danmu.push({danmu_id:9,video_id:id,source_version:1,playback_ms:Math.round(JSON.parse(options.body).playbackMs),text:JSON.parse(options.body).text,sent_at:'2026-11-06T00:00:00Z'});
      return response(danmu.at(-1),201);
    }
    if(path===`/api/v1/videos/${id}/ask`&&method==='POST')return response({status:'SUPPORTED',answer:'合成片段说明工作原理',evidence:{segment_id:7,start_ms:100,end_ms:900,source_type:'NARRATION',origin:'SYNTHETIC_SCRIPT'}});
    if(path===`/api/v1/videos/${id}/withdraw`&&method==='POST'){
      inventory=[];mine=[{...video,status:'WITHDRAWN'}];return response(mine[0]);
    }
    throw new Error(`unexpected ${method} ${path}`);
  }));
});
afterEach(()=>{app?.unmount();app=null;vi.restoreAllMocks();vi.unstubAllGlobals();});
test('viewer asks, seeks cited range and sends timeline danmu',async()=>{
  mount();await settle();document.querySelector('.video-learning .media-list button').click();await settle();
  expect(document.querySelector('.video-learning video')).not.toBeNull();
  expect(document.querySelector('[aria-label="作者只读反馈"]')).toBeNull();
  expect(fetch.mock.calls.some(call=>String(call[0]).includes('/author-feedback'))).toBe(false);
  await change(document.querySelector('input[placeholder="输入与片段有关的问题"]'),'工作原理');
  button('查找依据').click();await settle();
  expect(document.body.textContent).toContain('合成片段原文');
  const cite=[...document.querySelectorAll('.video-learning button')].find(item=>item.textContent.includes('SYNTHETIC_SCRIPT'));
  cite.click();expect(document.querySelector('video').currentTime).toBeCloseTo(0.1);
  await change(document.querySelector('input[placeholder="按当前播放位置发送"]'),'合成弹幕');
  button('发送弹幕').click();await settle();
  expect(document.body.textContent).toContain('合成弹幕');
  expect(fetch).toHaveBeenCalledWith(`/api/v1/videos/${id}/danmu`,expect.objectContaining({method:'POST'}));
});
test('author withdraw removes the player and viewer-facing actions',async()=>{
  mine=[{...video}];mount();await settle();
  document.querySelectorAll('.video-learning .media-list')[1].querySelector('button').click();await settle();
  button('撤回发布').click();await settle();
  expect(document.querySelector('.video-learning video')).toBeNull();
  expect(document.body.textContent).toContain('此版本已撤回');
  expect(document.querySelector('.video-learning .media-list').textContent).not.toContain('获准合成片段');
});
test('published author sees current-version read-only question samples with deduplicated people',async()=>{
  mine=[{...video}];mount();await settle();
  document.querySelectorAll('.video-learning .media-list')[1].querySelector('button').click();await settle();
  expect(document.querySelector('[aria-label="作者只读反馈"]')).not.toBeNull();
  expect(document.body.textContent).toContain('3 条疑问弹幕 · 2 位参与者');
  expect(document.body.textContent).toContain('原话不代表视频事实');
  const request=fetch.mock.calls.find(call=>String(call[0]).includes('/author-feedback'));
  expect(request?.[1]?.headers?.get('Authorization')).toBe('Bearer synthetic-session');
});

test('detail sidebar lists at most 8 other videos and excludes the current one',async()=>{
  inventory=Array.from({length:10},(_,index)=>({...video,
    video_id:index===0?video.video_id:`vid-${index}`,title:`合成视频 ${index}`,owner_id:1}));
  mine=[{...video,video_id:'mine-draft',title:'我的合成草稿',status:'DRAFT',owner_id:1}];
  mount();await settle();
  document.querySelectorAll('.video-learning .media-list')[0].querySelector('button').click();await settle();
  const aside=document.querySelector('.video-more');
  expect(aside).not.toBeNull();
  const cards=[...aside.querySelectorAll('.video-card')];
  expect(cards).toHaveLength(8);
  expect(cards.some(card=>card.textContent.includes('合成视频 0'))).toBe(false);
  expect(aside.querySelectorAll('.video-card').length).toBeLessThanOrEqual(8);
});
