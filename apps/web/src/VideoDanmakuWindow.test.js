import {afterEach,beforeEach,expect,test,vi} from 'vitest';
import {createApp,nextTick} from 'vue';
import VideoLearning from './VideoLearning.vue';

// PF-S3-02: the player reads danmu through /danmu/window pages instead of the legacy first 500 rows.
const A='aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa',B='bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbbb';
const video=(id,title,duration=160000)=>({video_id:id,title,duration_ms:duration,source_version:1,status:'PUBLISHED',owner_id:1});
const row=(id,index,at,prefix)=>({danmu_id:index+1,video_id:id,source_version:1,playback_ms:at,text:`${prefix} ${index}`,sender_id:2,sent_at:'2026-11-20T00:00:00Z'});
let app,inventory,timelines,delays,windowStatus,listPages,requests;
const response=(body,status=200,headers={})=>({ok:status>=200&&status<300,status,headers:new Headers(headers),
  json:async()=>structuredClone(body),text:async()=>JSON.stringify(body)});
async function settle(){for(let i=0;i<20;i++){await Promise.resolve();await nextTick();}await new Promise(resolve=>setTimeout(resolve,0));}
function mount(){document.body.innerHTML='<div id="root"></div>';app=createApp(VideoLearning,{token:'synthetic-session',playerReady:true});app.mount('#root');}
/** The server's window: (playback_ms, id) cursor, one probe row beyond the limit. */
function windowPage(rows,afterMs,afterId,limit){
  const after=rows.filter(item=>item.playback_ms>afterMs||(item.playback_ms===afterMs&&item.danmu_id>afterId));
  const items=after.slice(0,limit),last=items.at(-1);
  return {items,has_more:after.length>limit,next_after_ms:last?last.playback_ms:afterMs,next_after_id:last?last.danmu_id:afterId,revision:rows.length};
}
async function gate(id){if(delays[id])await delays[id];}
beforeEach(()=>{
  inventory=[video(A,'合成视频甲')];timelines={[A]:[],[B]:[]};delays={};windowStatus=200;listPages=null;requests=[];
  vi.spyOn(HTMLMediaElement.prototype,'play').mockResolvedValue();
  vi.spyOn(HTMLMediaElement.prototype,'pause').mockImplementation(()=>{});
  vi.spyOn(HTMLMediaElement.prototype,'load').mockImplementation(()=>{});
  vi.stubGlobal('fetch',vi.fn(async(url,options={})=>{
    const path=String(url),method=options.method||'GET';requests.push(path);
    const parsed=new URL(path,'http://local');
    if(parsed.pathname==='/api/v1/videos'&&method==='GET'){
      if(!listPages)return response(inventory);
      const page=parsed.searchParams.get('beforeId')?listPages[1]:listPages[0];
      return response(page.items,200,page.headers);
    }
    if(parsed.pathname==='/api/v1/videos/mine')return response([]);
    if(parsed.pathname.startsWith('/api/v1/learning-cards'))return response([]);
    const match=/^\/api\/v1\/videos\/([^/]+)\/(segments|danmu|danmu\/window|author-feedback)$/.exec(parsed.pathname);
    if(match){
      const [,id,kind]=match;await gate(id);
      if(kind==='segments')return response([]);
      if(kind==='danmu')return response(timelines[id].slice(0,500));
      if(kind==='danmu/window'){
        if(windowStatus!==200)return response({status:windowStatus},windowStatus);
        const params=parsed.searchParams;
        return response(windowPage(timelines[id],Number(params.get('afterMs')||0),Number(params.get('afterId')||0),Number(params.get('limit')||200)));
      }
    }
    throw new Error(`unexpected ${method} ${path}`);
  }));
});
afterEach(()=>{app?.unmount();app=null;vi.restoreAllMocks();vi.unstubAllGlobals();});
const listed=()=>[...document.querySelectorAll('.video-learning .danmu-timeline li')].map(item=>item.dataset.danmuText);
async function playTo(ms){
  const element=document.querySelector('.video-learning video');
  element.currentTime=ms/1000;element.dispatchEvent(new Event('timeupdate'));await settle();
}

test('playing to the end shows the last 20 of 520 danmu (the legacy read stops at 500)',async()=>{
  timelines[A]=Array.from({length:520},(_,index)=>row(A,index,index*300,'合成尾部'));
  mount();await settle();
  document.querySelector('.video-learning .media-list button').click();await settle();
  for(let at=0;at<=156000;at+=10000)await playTo(at);
  await playTo(155800);
  const shown=new Set(listed());
  const tail=timelines[A].slice(-20).map(item=>item.text);
  expect(tail.filter(text=>!shown.has(text)),'last 20 rows missing').toEqual([]);
  expect(requests.some(path=>path.includes('/danmu/window?')),'reads through the window').toBe(true);
});

test('seeking far ahead reloads the window from the new position',async()=>{
  timelines[A]=Array.from({length:520},(_,index)=>row(A,index,index*300,'合成跳转'));
  mount();await settle();
  document.querySelector('.video-learning .media-list button').click();await settle();
  await playTo(150000);
  const reload=requests.filter(path=>path.includes('/danmu/window?')).at(-1);
  expect(new URL(reload,'http://local').searchParams.get('afterMs')).toBe(String(150000-6500));
  expect(listed()).toContain('合成跳转 499');
  expect(listed()).not.toContain('合成跳转 0');
});

test('a late response for the previous video never overwrites the new panel',async()=>{
  inventory=[video(A,'合成视频甲'),video(B,'合成视频乙')];
  timelines[A]=[row(A,0,100,'甲的弹幕')];timelines[B]=[row(B,0,100,'乙的弹幕')];
  let releaseA;delays[A]=new Promise(resolve=>{releaseA=resolve;});
  mount();await settle();
  const cards=()=>[...document.querySelectorAll('.video-learning .media-list button')];
  cards()[0].click();await settle();
  cards()[1].click();await settle();
  expect(listed()).toEqual(['乙的弹幕 0']);
  releaseA();await settle();
  expect(document.querySelector('.video-detail h3').textContent).toContain('合成视频乙');
  expect(listed(),'the stale response for 甲 is dropped').toEqual(['乙的弹幕 0']);
});

test('without the window endpoint the first screen still renders from the legacy read',async()=>{
  timelines[A]=Array.from({length:3},(_,index)=>row(A,index,index*500,'合成兼容'));
  windowStatus=404;
  mount();await settle();
  document.querySelector('.video-learning .media-list button').click();await settle();
  expect(listed()).toEqual(['合成兼容 0','合成兼容 1','合成兼容 2']);
  expect(document.querySelector('.video-learning [role="alert"]')).toBeNull();
});

test('the published list loads the next page through the cursor headers',async()=>{
  const first=Array.from({length:100},(_,index)=>video(`v-${index}`,`合成列表 ${index}`));
  listPages=[{items:first,headers:{'X-Has-More':'true','X-Next-Before-Created-At':'2026-11-20T00:00:00.123Z','X-Next-Before-Id':'v-99'}},
    {items:[video('v-100','合成列表 100')],headers:{'X-Has-More':'false'}}];
  mount();await settle();
  expect(document.querySelectorAll('.video-learning .media-list')[0].querySelectorAll('.video-card').length).toBe(100);
  [...document.querySelectorAll('.video-learning button')].find(item=>item.textContent.trim()==='加载更多已发布作品').click();await settle();
  const next=requests.find(path=>path.includes('beforeId='));
  expect(new URL(next,'http://local').searchParams.get('beforeCreatedAt')).toBe('2026-11-20T00:00:00.123Z');
  expect(document.querySelectorAll('.video-learning .media-list')[0].querySelectorAll('.video-card').length).toBe(101);
  expect([...document.querySelectorAll('.video-learning button')].some(item=>item.textContent.trim()==='加载更多已发布作品')).toBe(false);
});
