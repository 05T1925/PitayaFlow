import {afterEach,expect,test,vi} from 'vitest';
import {createApp,h,nextTick,ref} from 'vue';
import MediaPlayer from './MediaPlayer.vue';

// PF-LV-12 R11: seek(ms) before HAVE_METADATA is remembered and applied on loadedmetadata.
// The element below drops currentTime writes until it has metadata, as a browser that has not
// loaded the resource yet may do; jsdom alone would accept the write.
let app;
async function settle(){for(let i=0;i<8;i++){await Promise.resolve();await nextTick();}}
afterEach(()=>{app?.unmount();app=null;vi.restoreAllMocks();});

function lazyElement(media){
  const state={ready:0,position:0,writes:0};
  Object.defineProperty(media,'readyState',{configurable:true,get:()=>state.ready});
  Object.defineProperty(media,'currentTime',{configurable:true,get:()=>state.position,set:value=>{state.writes++;if(state.ready>=1)state.position=value;}});
  return state;
}
async function mountPlayer(src){
  document.body.innerHTML='<div id="seek-test"></div>';
  vi.spyOn(HTMLMediaElement.prototype,'play').mockResolvedValue();
  vi.spyOn(HTMLMediaElement.prototype,'pause').mockImplementation(()=>{});
  vi.spyOn(HTMLMediaElement.prototype,'load').mockImplementation(()=>{});
  const source=ref(src),player=ref(null);
  app=createApp({setup:()=>()=>h(MediaPlayer,{ref:player,src:source.value,kind:'MP4'})});
  app.mount('#seek-test');await settle();
  return {player,source};
}

test('a seek before metadata lands after loadedmetadata; seek still reports true',async()=>{
  const {player}=await mountPlayer('/api/v1/videos/v/play');
  const media=document.querySelector('video');const state=lazyElement(media);
  expect(player.value.seek(42000)).toBe(true);
  expect(media.currentTime).toBe(0);
  state.ready=1;media.dispatchEvent(new Event('loadedmetadata'));await settle();
  expect(media.currentTime).toBeCloseTo(42,3);
  expect(player.value.currentTime).toBeCloseTo(42,3);
});

test('the latest target wins and an applied target is not applied twice',async()=>{
  const {player}=await mountPlayer('/api/v1/videos/v/play');
  const media=document.querySelector('video');const state=lazyElement(media);
  player.value.seek(10000);player.value.seek(25000);
  state.ready=1;media.dispatchEvent(new Event('loadedmetadata'));await settle();
  expect(media.currentTime).toBeCloseTo(25,3);
  state.position=3;media.dispatchEvent(new Event('loadedmetadata'));await settle();
  expect(media.currentTime).toBe(3);
});

test('after metadata a seek is immediate, and a new source drops a pending target',async()=>{
  const {player,source}=await mountPlayer('/api/v1/videos/v/play');
  const media=document.querySelector('video');const state=lazyElement(media);
  state.ready=1;
  player.value.seek(7000);
  expect(media.currentTime).toBeCloseTo(7,3);
  state.ready=0;state.position=0;
  player.value.seek(30000);
  source.value='/api/v1/videos/w/play';await settle();
  state.ready=1;media.dispatchEvent(new Event('loadedmetadata'));await settle();
  expect(media.currentTime).toBe(0);
});
