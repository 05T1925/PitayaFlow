<script setup>
/*
 * 受控媒体播放器。鉴权链路不变：src 始终是 /api/v1/media/{id}/play，
 * 由 media-auth-sw.js 注入 Authorization 并转发 Range 请求。
 * 对外契约：props `src` / `kind`，expose `seek(ms)` / `currentTime` / `currentTimeMs`，
 * 额外提供 `toggle()` 供键盘播放/暂停使用；App.vue 不再直接写 media.currentTime。
 */
import {onBeforeUnmount,onMounted,ref,watch} from 'vue';
import Icon from './Icon.vue';
import {read as readPrefs, update as updatePrefs} from './lib/prefs.js';
import {formatWebVtt, sortCaptions} from './features/workbench/caption-utils.js';
const props=defineProps({
  src:{type:String,default:null},
  kind:{type:String,default:'WAV'},
  label:{type:String,default:'受控媒体'},
  // PF-UI-04 C: 只在挂载时应用默认值；用户手动调节不回写偏好。
  defaultVolume:{type:Number,default:null},
  defaultMuted:{type:Boolean,default:false},
  captions:{type:Array,default:()=>[]},
});
const emit=defineEmits(['time','duration','error']);
const element=ref(null);
const currentTime=ref(0);
const duration=ref(0);
const paused=ref(true);
const failed=ref(false);
const trackUrl=ref('');
const prefs=readPrefs();

function syncTime(){currentTime.value=element.value?.currentTime||0;emit('time',Math.round(currentTime.value*1000));}
function syncDuration(){duration.value=Number.isFinite(element.value?.duration)?element.value.duration:0;emit('duration',Math.round(duration.value*1000));}
// PF-LV-12: before HAVE_METADATA an element may drop a currentTime write (or throw), so the target is
// remembered and applied on loadedmetadata; the newest seek wins and a new src drops it. The write is
// still attempted at once, so an element that already accepts it behaves exactly as before.
const HAVE_METADATA=1;
let pendingSeconds=null;
function seek(ms){
  const media=element.value;
  if(!media)return false;
  const seconds=Math.max(0,Number(ms)||0)/1000;
  const early=(media.readyState??0)<HAVE_METADATA;
  pendingSeconds=early?seconds:null;
  try{media.currentTime=seconds;}catch{if(!early)return false;}
  const started=media.play?.();if(started?.catch)started.catch(()=>{});
  syncTime();
  return true;
}
function applyPendingSeek(){
  const media=element.value;
  if(!media||pendingSeconds===null)return;
  const seconds=pendingSeconds;pendingSeconds=null;
  try{media.currentTime=seconds;}catch{/* a later seek tries again */}
  syncTime();
}
function onLoadedMetadata(){syncDuration();applyPendingSeek();applyPlaybackPrefs();}
function applyPlaybackPrefs(){
  const media=element.value;
  if(!media)return;
  media.volume=Number.isFinite(props.defaultVolume) ? props.defaultVolume : (Number.isFinite(prefs.volume) ? prefs.volume : 0.8);
  media.muted=props.defaultMuted || Boolean(prefs.muted);
}
function onVolumeChange(){
  const media=element.value;
  if(!media)return;
  updatePrefs({volume:Number(media.volume)||0,muted:Boolean(media.muted)});
}
function onRateChange(){
  const media=element.value;
  if(media)updatePrefs({playbackRate:Number(media.playbackRate)||1});
}
function refreshTrack(){
  if(trackUrl.value)URL.revokeObjectURL(trackUrl.value);
  trackUrl.value='';
  const captions=sortCaptions(props.captions);
  if(typeof URL !== 'undefined' && typeof Blob !== 'undefined' && captions.length){
    trackUrl.value=URL.createObjectURL(new Blob([formatWebVtt(captions)],{type:'text/vtt;charset=utf-8'}));
  }
}
watch(()=>props.src,()=>{pendingSeconds=null;failed.value=false;refreshTrack();});
watch(()=>props.captions,refreshTrack,{deep:true,immediate:true});
function retry(){failed.value=false;const media=element.value;if(media){media.load();applyPlaybackPrefs();}}
function play(){const started=element.value?.play?.();if(started?.catch)started.catch(()=>{});}
function pause(){element.value?.pause?.();}
function toggle(){const media=element.value;if(!media)return;if(media.paused)play();else pause();}
function stop(){pendingSeconds=null;const media=element.value;if(!media)return;media.pause();media.removeAttribute('src');media.load();}
onMounted(()=>{
  const media=element.value;
  if(!media)return;
  if(Number.isFinite(props.defaultVolume))media.volume=Math.min(1,Math.max(0,props.defaultVolume));
  media.muted=props.defaultMuted;
  applyPlaybackPrefs();
});
onBeforeUnmount(()=>{if(trackUrl.value)URL.revokeObjectURL(trackUrl.value);});
defineExpose({seek,play,pause,toggle,stop,retry,currentTime,duration,paused,element});
</script>

<template>
  <div class="player-frame" :class="{'is-video':kind==='MP4'}">
    <video v-if="kind==='MP4'" ref="element" class="player-media" controls preload="metadata" crossorigin="anonymous"
      :src="src" :aria-label="label" @timeupdate="syncTime" @loadedmetadata="onLoadedMetadata" @durationchange="syncDuration"
      @play="paused=false" @pause="paused=true" @volumechange="onVolumeChange" @ratechange="onRateChange" @error="failed=true">
      <track v-if="trackUrl" :src="trackUrl" kind="subtitles" srclang="zh" label="双语字幕" default />
      </video>
    <audio v-else ref="element" class="player-media" controls preload="metadata" crossorigin="anonymous"
      :src="src" :aria-label="label" @timeupdate="syncTime" @loadedmetadata="onLoadedMetadata" @durationchange="syncDuration"
      @play="paused=false" @pause="paused=true" @volumechange="onVolumeChange" @ratechange="onRateChange" @error="failed=true">
      <track v-if="trackUrl" :src="trackUrl" kind="subtitles" srclang="zh" label="双语字幕" default />
      </audio>
    <div v-if="!src" class="player-loading"><Icon name="loader" />正在准备鉴权播放器…</div>
    <div v-else-if="failed" class="player-error" role="alert">媒体加载失败；请确认登录仍有效，或重试加载。 <button type="button" class="btn btn-ghost btn-sm" @click="retry">重试</button></div>
    <!-- PF-UI-03: overlay slot sits inside the relative player container. -->
    <slot />
  </div>
</template>
