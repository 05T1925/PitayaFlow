<script setup>
/*
 * 受控媒体播放器。鉴权链路不变：src 始终是 /api/v1/media/{id}/play，
 * 由 media-auth-sw.js 注入 Authorization 并转发 Range 请求。
 * 对外契约：props `src` / `kind`，expose `seek(ms)` / `currentTime` / `currentTimeMs`，
 * 额外提供 `toggle()` 供键盘播放/暂停使用；App.vue 不再直接写 media.currentTime。
 */
import {onBeforeUnmount,ref,watch} from 'vue';
import Icon from './Icon.vue';
import {formatWebVtt, sortCaptions} from './features/workbench/caption-utils.js';
import {useUnifiedPlayer} from './lib/useUnifiedPlayer.js';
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
const failed=ref(false);
const trackUrl=ref('');
const element=ref(null);
const player=useUnifiedPlayer({
  media:element, src:()=>props.src, durationMs:()=>duration.value * 1000,
  volume:()=>Number.isFinite(props.defaultVolume) ? props.defaultVolume : undefined,
  muted:()=>props.defaultMuted ? true : undefined, keyboard:false,
  onTime:ms=>emit('time',ms), onDuration:ms=>emit('duration',ms),
  onPlayError:()=>{failed.value=true;},
});
const {currentMs:currentTimeMs,duration,seek:playerSeek,onMetadata,onTimeUpdate,onError:playerError}=player;
const currentTime=ref(0);
const paused=ref(true);
function syncTime(event){onTimeUpdate(event);currentTime.value=(currentTimeMs.value||0)/1000;}
function syncDuration(event){onMetadata(event);currentTime.value=(currentTimeMs.value||0)/1000;}
function seek(ms){if(!element.value)return false;playerSeek(ms);void player.play();currentTime.value=currentTimeMs.value/1000;return true;}
function onLoadedMetadata(event){syncDuration(event);}
function onVolumeChange(){player.setVolume(element.value?.volume ?? player.volume.value);}
function onRateChange(){player.setPlaybackRate(element.value?.playbackRate ?? player.playbackRate.value);}
function refreshTrack(){
  if(trackUrl.value)URL.revokeObjectURL(trackUrl.value);
  trackUrl.value='';
  const captions=sortCaptions(props.captions);
  if(typeof URL !== 'undefined' && typeof Blob !== 'undefined' && captions.length){
    trackUrl.value=URL.createObjectURL(new Blob([formatWebVtt(captions)],{type:'text/vtt;charset=utf-8'}));
  }
}
watch(()=>props.src,()=>{failed.value=false;refreshTrack();player.resetSources();});
watch(()=>props.captions,refreshTrack,{deep:true,immediate:true});
function retry(){failed.value=false;const media=element.value;if(media){media.load();player.resetSources();}}
function play(){return player.play();}
function pause(){player.pause();}
function toggle(){return player.toggle();}
function stop(){const media=element.value;if(!media)return;player.pause();media.removeAttribute('src');media.load();}
function onMediaError(event){if(!playerError(event))failed.value=true;}
onBeforeUnmount(()=>{if(trackUrl.value)URL.revokeObjectURL(trackUrl.value);});
defineExpose({seek,play,pause,toggle,stop,retry,currentTime,duration,paused,element});
</script>

<template>
  <div class="player-frame" :class="{'is-video':kind==='MP4'}">
    <video v-if="kind==='MP4'" ref="element" class="player-media" controls preload="metadata" crossorigin="anonymous"
      :src="src" :aria-label="label" @timeupdate="syncTime" @loadedmetadata="onLoadedMetadata" @durationchange="syncDuration"
      @play="paused=false" @pause="paused=true" @volumechange="onVolumeChange" @ratechange="onRateChange" @error="onMediaError">
      <track v-if="trackUrl" :src="trackUrl" kind="subtitles" srclang="zh" label="双语字幕" default />
      </video>
    <audio v-else ref="element" class="player-media" controls preload="metadata" crossorigin="anonymous"
      :src="src" :aria-label="label" @timeupdate="syncTime" @loadedmetadata="onLoadedMetadata" @durationchange="syncDuration"
      @play="paused=false" @pause="paused=true" @volumechange="onVolumeChange" @ratechange="onRateChange" @error="onMediaError">
      <track v-if="trackUrl" :src="trackUrl" kind="subtitles" srclang="zh" label="双语字幕" default />
      </audio>
    <div v-if="!src" class="player-loading"><Icon name="loader" />正在准备鉴权播放器…</div>
    <div v-else-if="failed" class="player-error" role="alert">媒体加载失败；请确认登录仍有效，或重试加载。 <button type="button" class="btn btn-ghost btn-sm" @click="retry">重试</button></div>
    <!-- PF-UI-03: overlay slot sits inside the relative player container. -->
    <slot />
  </div>
</template>
