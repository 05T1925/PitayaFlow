import {afterEach,expect,test,vi} from 'vitest';
import {readFileSync} from 'node:fs';
import {resolve} from 'node:path';
import {createApp,nextTick} from 'vue';
import MediaPlayer from './MediaPlayer.vue';

let app;
async function settle(){for(let i=0;i<8;i++){await Promise.resolve();await nextTick();}}
afterEach(()=>{app?.unmount();app=null;vi.restoreAllMocks();});

async function mountPlayer(props={}){
  document.body.innerHTML='<div id="player-test"></div>';
  const play=vi.spyOn(HTMLMediaElement.prototype,'play').mockResolvedValue();
  const pause=vi.spyOn(HTMLMediaElement.prototype,'pause').mockImplementation(()=>{});
  app=createApp(MediaPlayer,{src:'/api/v1/media/fixture/play',kind:'WAV',...props});
  const instance=app.mount('#player-test');
  await settle();
  return {instance,play,pause};
}

test('player exposes src/kind and seek(ms)/currentTime without the parent writing currentTime',async()=>{
  const {instance}=await mountPlayer();
  const audio=document.querySelector('audio');
  expect(audio).not.toBeNull();
  expect(audio.getAttribute('src')).toBe('/api/v1/media/fixture/play');
  expect(audio.getAttribute('crossorigin')).toBe('anonymous');
  expect(instance.currentTime).toBe(0);
  expect(instance.seek(1500)).toBe(true);
  expect(instance.currentTime).toBeCloseTo(1.5,3);
  expect(audio.currentTime).toBeCloseTo(1.5,3);
  instance.seek(0);
  expect(instance.currentTime).toBe(0);
  const source=readFileSync(resolve(process.cwd(),'apps/web/src/App.vue'),'utf8');
  expect(source).toContain('<MediaPlayer');
  expect(source).not.toMatch(/\.currentTime\s*=/);
});

test('video kind renders a video element and toggle plays then pauses',async()=>{
  const {instance,play,pause}=await mountPlayer({kind:'MP4',src:'/api/v1/media/other/play'});
  const video=document.querySelector('video');
  expect(video).not.toBeNull();
  expect(video.getAttribute('src')).toBe('/api/v1/media/other/play');
  instance.toggle();
  expect(play).toHaveBeenCalled();
  Object.defineProperty(video,'paused',{configurable:true,value:false});
  instance.toggle();
  expect(pause).toHaveBeenCalled();
});
