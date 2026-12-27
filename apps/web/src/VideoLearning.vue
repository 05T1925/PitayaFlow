<script setup>
import {computed,nextTick,onBeforeUnmount,onMounted,ref} from 'vue';
import LearningCards from './LearningCards.vue';
import MediaPlayer from './MediaPlayer.vue';
import DanmakuOverlay from './components/DanmakuOverlay.vue';
import Icon from './Icon.vue';
import VideoCard from './components/VideoCard.vue';
import CardGrid from './components/CardGrid.vue';
import SectionTabs from './components/SectionTabs.vue';
import VideoQa from './VideoQa.vue';
import EmptyState from './ui/EmptyState.vue';
import Tag from './ui/Tag.vue';
import {formatClock,formatCount,formatDateTime,formatStamp} from './lib/format.js';
import {applyReduceMotion,read as readPrefs,subscribe as subscribePrefs} from './lib/prefs.js';
import {applyWindowPage,emptyDanmakuWindow,nextWindowRequest,DANMAKU_TRAIL_MS,DANMAKU_WINDOW_LIMIT} from './lib/danmaku.js';

import {danmuBody,prepareDanmuSend,retryableDanmuFailure} from './lib/danmu-send.js';
import {NARRATION_POLL_MS,acceptRefusalText,coverageText,isActiveJob,jobStatusText,narrationKey,originLabel} from './lib/narration.js';
import {MAX_SEARCH_CHARS,SEARCH_HINT,searchFailureText,searchPath,searchScope} from './lib/video-search.js';
import {QA_POLL_MS} from './lib/video-qa.js';
import {httpError} from './lib/http-error.js';
import {notifyUnauthorized} from './lib/apiClient.js';

const emit = defineEmits(['open-interview']);

const props=defineProps({token:{type:String,required:true},playerReady:{type:Boolean,required:true},
  initialDueOnly:{type:Boolean,default:false},
  // PF-LV-10: job polling interval; tests shorten it.
  narrationPollMs:{type:Number,default:NARRATION_POLL_MS},
  // PF-LV-13: first poll delay of a video question; tests shorten it.
  qaPollMs:{type:Number,default:QA_POLL_MS}});
// 偏好只在挂载时作为初始值；组件内的临时开关不写回偏好。
const prefs=ref(readPrefs());
applyReduceMotion(document,prefs.value.forceReducedMotion);
const stopPrefs=subscribePrefs(next=>{prefs.value=next;applyReduceMotion(document,next.forceReducedMotion);});
onBeforeUnmount(stopPrefs);
const published=ref([]),mine=ref([]),selected=ref(null),segments=ref([]),result=ref(null),feedback=ref(null);
// PF-S3-02: danmu are a loaded window of /danmu/window pages, not the legacy first 500 rows.
const danmuWindow=ref(emptyDanmakuWindow());
const danmu=computed(()=>danmuWindow.value.items);
// Every panel load bumps the generation; a response from an older generation (previous video or
// version, or a window that was reset) is dropped instead of overwriting the current panel.
let panelGeneration=0,danmuPending=null;
// PF-S3-03: the danmu send whose outcome is unknown (network error or 5xx); a retry repeats it.
let danmuSend=null;
// List cursors from the X-Has-More / X-Next-Before-* headers; null when there is no next page.
const publishedNext=ref(null),mineNext=ref(null);
const title=ref('合成视频学习示例'),file=ref(null),rights=ref(false);
const sourceText=ref(''),sourceType=ref('NARRATION'),fromMs=ref(0),toMs=ref(1000);
const danmuText=ref(''),question=ref(''),player=ref(null),notice=ref(''),error=ref(''),busy=ref(false);
const playerMs=ref(0),danmakuOn=ref(prefs.value.danmakuEnabled),danmakuDensity=ref(prefs.value.danmakuDensity),danmakuStats=ref({visible:0,placed:0,overflow:0,lanes:0});
const section=ref('all'),sort=ref('latest');
// PF-LV-10: the draft's narration coverage (GET mine/units) and the job being followed.
const narration=ref(null),narrationJob=ref(null);
const narrationCoverage=computed(()=>narration.value?.units?.find(unit=>unit.modality==='NARRATION')??null);
const narrationActive=computed(()=>isActiveJob(narrationJob.value));
const narrationTooLong=computed(()=>Number(selected.value?.duration_ms)>2400000);
// PF-LV-12: in-video search (no model). searchSeq moves on every keystroke, switch change, submit and
// panel load; an answer whose number is no longer current is dropped, on top of the S3-02 generation.
const searchQuery=ref(''),searchExact=ref(false),searchHits=ref(null),searchError=ref(''),searchPending=ref(false);
let searchSeq=0,searchKey='';
// PF-LV-M1 C1: the deterministic ask is numbered like the search; an answer for an older number or panel is dropped.
let askSeq=0;
const searchMode=computed(()=>searchScope(selected.value,owned.value));
const sectionTabs=computed(()=>[
  {value:'all',label:'全部',count:published.value.length+mine.value.length},
  {value:'published',label:'已发布',count:published.value.length},
  {value:'mine',label:'我的',count:mine.value.length},
]);
// 列表接口不返回发布时间/播放计数：'最多播放' 只在存在 play_count 时改变顺序，
// 否则保持服务端顺序并在工具栏说明（不编造数字）。
function sortVideos(list){
  if(sort.value!=='plays')return list;
  return [...list].sort((a,b)=>(b.play_count??-1)-(a.play_count??-1));
}
const publishedView=computed(()=>sortVideos(published.value));
const mineView=computed(()=>sortVideos(mine.value));
// Detail sidebar: same author first (when the API exposes owner_id), then latest; max 8.
const moreVideos=computed(()=>{
  const current=selected.value;
  if(!current)return [];
  const seen=new Set([current.video_id]);
  const pool=[...published.value,...mine.value].filter(video=>{
    if(!video||seen.has(video.video_id))return false;
    seen.add(video.video_id);return true;
  });
  return [...pool].sort((a,b)=>{
    const left=current.owner_id!==undefined&&a.owner_id===current.owner_id?0:1;
    const right=current.owner_id!==undefined&&b.owner_id===current.owner_id?0:1;
    return left-right;
  }).slice(0,8);
});
const owned=computed(()=>mine.value.some(item=>item.video_id===selected.value?.video_id));
const playable=computed(()=>props.playerReady&&selected.value?.status==='PUBLISHED');
const playback=computed(()=>playable.value?`/api/v1/videos/${selected.value.video_id}/play`:null);
// PF-UI-06: the upload form opens from the page head; it stays in the DOM while closed.
const uploadOpen=ref(false);
// PF-UI-06: detail sidebar tabs. A panel that does not apply to the selected video is not offered,
// and the chosen tab falls back to the first one that is. Hidden panels stay in the DOM.
const sideTab=ref('search');
const sideTabs=computed(()=>{
  const video=selected.value;
  if(!video)return [];
  const items=[];
  if(searchMode.value)items.push({value:'search',label:'视频内搜索'});
  if(video.status==='PUBLISHED')items.push({value:'sources',label:'可核对来源',count:segments.value.length},{value:'danmu',label:'弹幕'});
  items.push({value:'more',label:'更多视频',count:moreVideos.value.length});
  return items;
});
const activeSide=computed(()=>sideTabs.value.some(item=>item.value===sideTab.value)?sideTab.value:(sideTabs.value[0]?.value??'more'));
// PF-UI-06 (U0 ④): the source mix of the segments already loaded, counted here; no extra request.
const originCounts=computed(()=>{
  const counts=new Map();
  for(const part of segments.value){const label=originLabel(part);counts.set(label,(counts.get(label)||0)+1);}
  return [...counts].map(([label,count])=>({label,count}));
});
const STATUS_VIEW={PUBLISHED:{label:'已发布',tone:'ok'},DRAFT:{label:'草稿',tone:'info'},WITHDRAWN:{label:'已撤回',tone:'warn'}};
const statusView=computed(()=>STATUS_VIEW[selected.value?.status]??{label:selected.value?.status||'',tone:'neutral'});
const authorTools=computed(()=>owned.value&&(selected.value?.status==='DRAFT'||(selected.value?.status==='PUBLISHED'&&!!feedback.value)));
const askCard=ref(null),cardsPanel=ref(null),detailRef=ref(null);
function prefersReducedMotion(){
  return document.documentElement.getAttribute('data-reduce-motion')==='true'||window.matchMedia?.('(prefers-reduced-motion: reduce)')?.matches===true;
}
/** PF-UI-06 (U0 ②): the action bar's in-page jumps; they only scroll and focus, no request. */
function jumpTo(target){
  const element=target==='ask'?askCard.value:cardsPanel.value?.$el;
  if(!element)return;
  element.scrollIntoView?.({behavior:prefersReducedMotion()?'auto':'smooth',block:'start'});
  element.querySelector('select, input, textarea')?.focus({preventScroll:true});
}
const json={'Content-Type':'application/json'};
async function request(path,options={}){
  const headers=new Headers(options.headers||{});headers.set('Authorization',`Bearer ${props.token}`);
  const response=await fetch(`/api/v1/videos${path}`,{...options,headers,cache:'no-store'});
  if(response.status===401)notifyUnauthorized();
  // PF-LV-M1 B6: Chinese text from the error table; `status` stays for the danmu, window and search rules.
  if(!response.ok)throw await httpError(response);
  return response;
}
async function api(path,options={}){
  const response=await request(path,options);
  if(response.status===204)return null;return response.json();
}
/** One list page; the body stays an array, the cursor comes from response headers. */
async function apiPage(path){
  const response=await request(path);
  const header=name=>response.headers?.get?.(name)??null;
  const next=header('X-Has-More')==='true'&&header('X-Next-Before-Created-At')&&header('X-Next-Before-Id')
    ?{createdAt:header('X-Next-Before-Created-At'),id:header('X-Next-Before-Id')}:null;
  return {items:await response.json(),next};
}
/**
 * One /danmu/window page applied to `state`. An older backend without the window endpoint (404)
 * still gets the legacy first screen, once, with no further paging.
 */
async function danmuPage(video,windowRequest,state){
  const base=`/${video.video_id}/danmu`;
  try {
    const page=await api(`${base}/window?sourceVersion=${video.source_version}&afterMs=${windowRequest.afterMs}&afterId=${windowRequest.afterId}&limit=${DANMAKU_WINDOW_LIMIT}`);
    return applyWindowPage(state,page,windowRequest);
  } catch(failure) {
    if(failure.status!==404||!windowRequest.reset)throw failure;
    const legacy=await api(`${base}?sourceVersion=${video.source_version}`);
    return applyWindowPage(emptyDanmakuWindow(),{items:legacy,has_more:false},{afterMs:0,afterId:0,reset:true});
  }
}
/** Keep the play head covered: next page near the end, a fresh window after a seek. One request at a time. */
async function ensureDanmu(position){
  const video=selected.value;
  if(!video||video.status!=='PUBLISHED'||danmuPending)return;
  const windowRequest=nextWindowRequest(danmuWindow.value,position);
  if(!windowRequest)return;
  const generation=panelGeneration;
  const pending=danmuPage(video,windowRequest,danmuWindow.value);danmuPending=pending;
  try {const next=await pending;if(generation===panelGeneration)danmuWindow.value=next;}
  catch(failure) {if(generation===panelGeneration)error.value=String(failure.message||failure);}
  finally {if(danmuPending===pending)danmuPending=null;}
}
function onPlayerTime(ms){playerMs.value=ms;void ensureDanmu(ms);}
async function act(work){error.value='';notice.value='';busy.value=true;try{await work();}catch(e){error.value=String(e.message||e);}finally{busy.value=false;}}
async function refresh(){
  const [publishedPage,minePage]=await Promise.all([apiPage(''),apiPage('/mine')]);
  published.value=publishedPage.items;publishedNext.value=publishedPage.next;mine.value=minePage.items;mineNext.value=minePage.next;
  if(selected.value){const current=[...mine.value,...published.value].find(v=>v.video_id===selected.value.video_id);
    if(current){selected.value=current;await loadDetails();}else{selected.value=null;segments.value=[];danmuWindow.value=emptyDanmakuWindow();result.value=null;}}
}
async function loadMore(kind){await act(async()=>{
  const cursor=kind==='mine'?mineNext.value:publishedNext.value;if(!cursor)return;
  const page=await apiPage(`${kind==='mine'?'/mine':''}?beforeCreatedAt=${encodeURIComponent(cursor.createdAt)}&beforeId=${encodeURIComponent(cursor.id)}`);
  const list=kind==='mine'?mine:published;
  const seen=new Set(list.value.map(video=>video.video_id));
  list.value=[...list.value,...page.items.filter(video=>!seen.has(video.video_id))];
  if(kind==='mine')mineNext.value=page.next;else publishedNext.value=page.next;
});}
async function loadDetails(){
  const video=selected.value;if(!video)return;
  const generation=++panelGeneration;danmuPending=null;
  const current=()=>generation===panelGeneration;
  result.value=null;feedback.value=null;danmuWindow.value=emptyDanmakuWindow();narration.value=null;narrationJob.value=null;
  resetSearch(`${video.video_id}:${video.source_version}`);
  if(video.status==='PUBLISHED'){
    const first=danmuPage(video,{afterMs:0,afterId:0,reset:true},emptyDanmakuWindow());danmuPending=first;
    const [nextSegments,firstWindow]=await Promise.all([api(`/${video.video_id}/segments?sourceVersion=${video.source_version}`),first]);
    if(!current())return; // a newer selection owns the panel
    danmuPending=null;segments.value=nextSegments;danmuWindow.value=firstWindow;
    if(owned.value){const next=await api(`/${video.video_id}/author-feedback?sourceVersion=${video.source_version}`);if(current())feedback.value=next;}
  }else if(owned.value&&video.status==='DRAFT'){
    const [next,units]=await Promise.all([api(`/${video.video_id}/mine/segments?sourceVersion=${video.source_version}`),
      api(`/${video.video_id}/mine/units?sourceVersion=${video.source_version}`)]);
    if(!current())return; // a newer selection owns the panel
    segments.value=next;narration.value=units;narrationJob.value=units?.latest_job??null;
    if(isActiveJob(narrationJob.value))void followNarration(video,narrationJob.value.task_id,generation);
  }else{segments.value=[];}
}
/** PF-LV-10: GET /api/v1/jobs/{id}; the job endpoint lives outside /videos. */
async function jobApi(taskId){
  const headers=new Headers();headers.set('Authorization',`Bearer ${props.token}`);
  const response=await fetch(`/api/v1/jobs/${encodeURIComponent(taskId)}`,{headers,cache:'no-store'});
  if(response.status===401)notifyUnauthorized();
  if(!response.ok)throw await httpError(response);
  return response.json();
}
/** Draft segments and coverage together, applied only while `generation` still owns the panel. */
async function reloadDraft(video,generation){
  const [next,units]=await Promise.all([api(`/${video.video_id}/mine/segments?sourceVersion=${video.source_version}`),
    api(`/${video.video_id}/mine/units?sourceVersion=${video.source_version}`)]);
  if(generation!==panelGeneration)return;
  segments.value=next;narration.value=units;
}
/** Polls one narration job until it ends; any panel change (S3-02 generation guard) stops it silently. */
async function followNarration(video,taskId,generation){
  const current=()=>generation===panelGeneration;
  while(current()){
    await new Promise(resolve=>setTimeout(resolve,props.narrationPollMs));
    if(!current())return;
    let job;
    try {job=await jobApi(taskId);}
    catch(failure){if(current())error.value=String(failure.message||failure);return;}
    if(!current())return;
    narrationJob.value=job;
    if(!isActiveJob(job)){
      try {await reloadDraft(video,generation);}
      catch(failure){if(current())error.value=String(failure.message||failure);}
      return;
    }
  }
}
async function startNarration(){const video=selected.value;if(!video)return;await act(async()=>{
  const generation=panelGeneration;
  const headers=new Headers(json);headers.set('Authorization',`Bearer ${props.token}`);
  const response=await fetch(`/api/v1/videos/${video.video_id}/narration-jobs`,{method:'POST',headers,cache:'no-store',
    body:JSON.stringify({sourceVersion:video.source_version,idempotencyKey:narrationKey()})});
  if(response.status===401)notifyUnauthorized();
  if(!response.ok){
    let code=null;try{code=(await response.json())?.code??null;}catch{/* the body only explains the refusal */}
    throw new Error(acceptRefusalText(response.status,code));
  }
  const job=await response.json();
  if(generation!==panelGeneration)return;
  narrationJob.value=job;notice.value='已开始自动转写；完成后讲解文字会出现在下方';
  if(isActiveJob(job))void followNarration(video,job.task_id,generation);
  else await reloadDraft(video,generation);
});}
/** After a send: a fresh window around the play head (so the new danmu shows there), and author feedback. */
async function reloadAround(position){
  const video=selected.value;if(!video||video.status!=='PUBLISHED')return;
  const generation=++panelGeneration;danmuPending=null;
  const from=Math.max(0,position-DANMAKU_TRAIL_MS);
  const next=await danmuPage(video,{afterMs:from,afterId:0,reset:true},emptyDanmakuWindow());
  if(generation!==panelGeneration)return;
  danmuWindow.value=next;
  if(owned.value){const fresh=await api(`/${video.video_id}/author-feedback?sourceVersion=${video.source_version}`);if(generation===panelGeneration)feedback.value=fresh;}
}
// PF-UI-06 (U0 ①): the detail sits above the lists, so a card picked further down brings it into view.
async function choose(video){selected.value=video;await act(loadDetails);
  await nextTick();detailRef.value?.scrollIntoView?.({behavior:prefersReducedMotion()?'auto':'smooth',block:'start'});}
function chooseFile(event){file.value=event.target.files?.[0]||null;}
async function upload(replace=false){await act(async()=>{
  if(!file.value||!rights.value)throw new Error('请选择获准合成 MP4 并勾选发布授权');
  const body=new FormData();body.append('file',file.value);body.append('title',title.value);body.append('rightsConfirmed','true');
  let path='';if(replace){if(!owned.value||!selected.value)throw new Error('请选择自己的视频');
    path=`/${selected.value.video_id}/revisions`;body.append('expectedVersion',String(selected.value.source_version));}
  const created=await api(path,{method:'POST',body});file.value=null;rights.value=false;
  await refresh();selected.value=mine.value.find(v=>v.video_id===created.video_id)||created;await loadDetails();
  notice.value=replace?'新视频源为草稿；旧版本已停止公开':'合成视频已作为草稿上传；请先添加有时间范围的合成片段，再显式发布';
});}
async function addSegment(){if(!selected.value)return;await act(async()=>{
  await api(`/${selected.value.video_id}/segments`,{method:'POST',headers:json,body:JSON.stringify({
    sourceVersion:selected.value.source_version,startMs:Number(fromMs.value),endMs:Number(toMs.value),
    sourceType:sourceType.value,text:sourceText.value,synthetic:true})});
  sourceText.value='';await loadDetails();notice.value='合成片段已绑定当前视频版本';
});}
async function changePublication(action){if(!selected.value)return;await act(async()=>{
  const updated=await api(`/${selected.value.video_id}/${action}`,{method:'POST',headers:json,
    body:JSON.stringify({sourceVersion:selected.value.source_version})});
  if(action==='withdraw'&&player.value){player.value.stop();}
  await refresh();selected.value=mine.value.find(v=>v.video_id===updated.video_id)||updated;await loadDetails();
  notice.value=action==='publish'?'已显式发布':'已撤回；旧播放和片段入口已失效';
});}
async function sendDanmu(){if(!selected.value||!player.value)return;await act(async()=>{
  const at=Math.round((player.value.currentTime??playerMs.value/1000)*1000);
  // PF-S3-03: a retry of a send whose outcome is unknown repeats it (same clientEventId and position).
  const send=prepareDanmuSend(danmuSend,{videoId:selected.value.video_id,sourceVersion:selected.value.source_version,text:danmuText.value,playbackMs:at});
  danmuSend=send;
  try {await api(`/${send.videoId}/danmu`,{method:'POST',headers:json,body:JSON.stringify(danmuBody(send))});}
  catch(failure){if(!retryableDanmuFailure(failure))danmuSend=null;throw failure;}
  danmuSend=null;
  danmuText.value='';await reloadAround(send.playbackMs);notice.value='弹幕已按播放位置保存';
});}
async function ask(){const video=selected.value;if(!video)return;
  const seq=++askSeq,generation=panelGeneration;
  const current=()=>seq===askSeq&&generation===panelGeneration;
  await act(async()=>{
    try {
      const answer=await api(`/${video.video_id}/ask`,{method:'POST',headers:json,
        body:JSON.stringify({sourceVersion:video.source_version,question:question.value})});
      if(current())result.value=answer; // a newer question or another video owns the panel
    } catch(failure) {if(current())throw failure;}
  });}
function seek(ms){if(!player.value)return;player.value.seek(ms);}
/** A panel load drops any search in flight and its results; the text is kept only for the same video version. */
function resetSearch(key){
  searchSeq++;searchHits.value=null;searchError.value='';searchPending.value=false;
  if(key!==searchKey){searchKey=key;searchQuery.value='';searchExact.value=false;}
}
function onSearchInput(){searchSeq++;searchPending.value=false;}
async function runSearch(){
  const video=selected.value,scope=searchMode.value,query=searchQuery.value;
  if(!video||!scope||!query.trim())return;
  const seq=++searchSeq,generation=panelGeneration;
  const current=()=>seq===searchSeq&&generation===panelGeneration;
  searchPending.value=true;searchError.value='';
  try {
    const answer=await api(searchPath(video,{query,exact:searchExact.value,scope}));
    if(!current())return; // a newer input, submit or panel owns the list
    searchHits.value=answer?.items??[];
  } catch(failure) {
    if(!current())return;
    searchHits.value=null;searchError.value=searchFailureText(failure.status);
  } finally {
    if(seq===searchSeq)searchPending.value=false;
  }
}
function cardSeek(ms){seek(ms);}
/** PF-LV-13: a NO_EVIDENCE answer hands its question to the in-video search (no model involved). */
function searchFromQa(text){
  if(!searchMode.value)return;
  sideTab.value='search';searchQuery.value=String(text).slice(0,MAX_SEARCH_CHARS);searchExact.value=false;
  void runSearch();
}
onMounted(()=>{void act(refresh);});
</script>

<template>
  <section class="panel video-learning" aria-label="公开视频学习">
    <!-- PF-UI-06: the page head carries refresh and the upload toggle; the source note moves into 简介 once a video is open. -->
    <div class="row vl-head"><div><h2>公开视频学习 · 合成工程演示</h2><p v-if="!selected">作者明确授权后才发布；片段标明来源：“手写”由作者录入，“自动转写”由讲解音频识别得到、可能有误。</p></div>
      <div class="vl-head__actions"><button type="button" class="btn btn-primary btn-sm" aria-controls="vl-upload" :aria-expanded="uploadOpen?'true':'false'" @click="uploadOpen=!uploadOpen"><Icon name="upload" :size="15" />上传视频</button><button class="btn btn-ghost btn-sm" @click="act(refresh)"><Icon name="refresh" :size="15" />刷新视频</button></div></div>
    <p v-if="error" class="message bad" role="alert">{{error}}</p><p v-if="notice" class="message">{{notice}}</p>
    <section v-show="uploadOpen" id="vl-upload" class="vl-upload" aria-label="上传合成视频">
      <div class="row"><label>标题<input v-model="title" maxlength="120"></label><label>选择获准合成 MP4<input type="file" accept="video/mp4,.mp4" @change="chooseFile"></label></div>
      <label class="consent-line"><input v-model="rights" type="checkbox"> <span>我确认拥有本合成 MP4 的发布权，且不含私有面试录音或个人材料</span></label>
      <div class="row"><button :disabled="busy||!rights||!file" @click="upload(false)">上传为草稿</button><button v-if="owned&&selected?.status!=='WITHDRAWN'" :disabled="busy||!rights||!file" @click="upload(true)">替换当前视频源</button></div>
    </section>

    <!-- PF-UI-06 (U0 ①): an open video sits above the lists; left column stage + body, right sidebar. -->
    <div v-if="selected" ref="detailRef" class="video-detail vd">
      <div class="vd-stage">
        <div class="vd-player" :class="{'is-empty':!playable,'has-bar':selected.status==='PUBLISHED'}">
          <MediaPlayer v-if="playable" ref="player" :key="`${selected.video_id}-${selected.source_version}`" :src="playback" kind="MP4" label="公开视频" :default-volume="prefs.volume" :default-muted="prefs.muted" @time="onPlayerTime">
            <DanmakuOverlay v-if="danmakuOn" :items="danmu" :current-ms="playerMs" :density="danmakuDensity" :force-reduced-motion="prefs.forceReducedMotion" :paused="player?.paused===true" @stats="danmakuStats=$event" />
          </MediaPlayer>
          <p v-else-if="selected.status==='PUBLISHED'" class="vd-player__state">正在准备鉴权播放器…</p>
          <p v-else-if="selected.status==='WITHDRAWN'" class="vd-player__state">此版本已撤回，观众无法再播放、读取弹幕或提问。</p>
          <p v-else class="vd-player__state"><Icon name="video" :size="18" />草稿没有播放器</p>
        </div>
        <div v-if="selected.status==='PUBLISHED'" class="vd-bar" role="group" aria-label="弹幕">
          <div v-if="playable" class="danmaku-controls" aria-label="弹幕显示设置">
            <label class="vd-switch"><input v-model="danmakuOn" type="checkbox"> 显示弹幕</label>
            <label>密度<select v-model="danmakuDensity"><option value="low">少</option><option value="medium">中</option><option value="high">多</option></select></label>
            <small v-if="danmakuStats.overflow">本帧抽稀 {{danmakuStats.overflow}} 条</small>
          </div>
          <label class="vd-send"><span class="sr-only">弹幕</span><input v-model="danmuText" maxlength="160" placeholder="按当前播放位置发送"></label>
          <button class="btn btn-primary btn-sm" :disabled="busy||!playable||!danmuText.trim()" @click="sendDanmu">发送弹幕</button>
        </div>
        <div class="vd-info">
          <h3 class="vd-title">{{selected.title}}</h3>
          <div class="vd-meta">
            <span v-if="selected.play_count!=null"><Icon name="play" :size="14" />{{formatCount(selected.play_count)}} 次播放</span>
            <span v-if="selected.danmu_count!=null"><Icon name="message" :size="14" />{{formatCount(selected.danmu_count)}} 条弹幕</span>
            <span v-if="selected.duration_ms"><Icon name="clock" :size="14" />{{formatClock(selected.duration_ms)}}</span>
            <span class="vd-meta__version">v{{selected.source_version}}</span>
          </div>
          <div class="vd-tags"><Tag :tone="statusView.tone" size="sm">{{statusView.label}}</Tag><span v-for="item in originCounts" :key="item.label" class="vd-chip">{{item.label}} {{item.count}}</span></div>
        </div>
        <div v-if="selected.status==='PUBLISHED'||(owned&&selected.status==='DRAFT')" class="vd-actions" role="group" aria-label="视频操作">
          <template v-if="selected.status==='PUBLISHED'">
            <button type="button" class="btn btn-ghost btn-sm" @click="jumpTo('cards')"><Icon name="book" :size="15" />写学习卡</button>
            <button type="button" class="btn btn-ghost btn-sm" @click="jumpTo('ask')"><Icon name="search" :size="15" />问视频</button>
          </template>
          <span class="vd-actions__spacer" aria-hidden="true"></span>
          <template v-if="owned"><button v-if="selected.status==='DRAFT'" class="btn btn-sm" :disabled="busy||!segments.length" @click="changePublication('publish')">显式发布</button><button v-if="selected.status==='PUBLISHED'" class="btn btn-sm" :disabled="busy" @click="changePublication('withdraw')">撤回发布</button></template>
        </div>
      </div>

      <aside class="vd-side" aria-label="视频侧栏">
        <SectionTabs class="vd-side__tabs" :model-value="activeSide" :items="sideTabs" aria-label="视频侧栏" id-base="vd-side" @update:model-value="sideTab=$event" />
        <section v-if="searchMode" id="vd-side-panel-search" class="search-panel vd-panel" role="tabpanel" aria-labelledby="vd-side-tab-search" :hidden="activeSide!=='search'">
          <div class="row">
            <label class="search-field">关键词或问题<input v-model="searchQuery" :maxlength="MAX_SEARCH_CHARS" placeholder="搜索本视频的讲解与画面片段" @input="onSearchInput" @keydown.enter.prevent="runSearch"></label>
            <label class="search-exact"><input v-model="searchExact" type="checkbox" @change="onSearchInput"> 精确词</label>
            <button class="btn btn-primary btn-sm" :disabled="!searchQuery.trim()" @click="runSearch">搜索片段</button>
          </div>
          <p v-if="searchPending" class="muted" role="status">搜索中…</p>
          <p v-if="searchError" class="message bad" role="alert">{{searchError}}</p>
          <template v-if="searchHits">
            <p v-if="!searchHits.length" class="muted">没有找到相关片段（至少输入两个字；“精确词”要求每个词都出现）。</p>
            <ul v-else class="search-results vd-list">
              <li v-for="hit in searchHits" :key="hit.segment_id">
                <button v-if="searchMode==='public'" class="vd-time" @click="seek(hit.start_ms)">▶ {{formatStamp(hit.start_ms)}}–{{formatStamp(hit.end_ms)}}</button>
                <span v-else class="search-stamp">{{formatStamp(hit.start_ms)}}–{{formatStamp(hit.end_ms)}}</span>
                <span class="origin-tag" :data-origin="hit.origin">{{originLabel(hit)}}</span>
                <span class="search-snippet">{{hit.snippet}}</span>
              </li>
            </ul>
            <p class="muted search-hint">{{SEARCH_HINT}}<template v-if="searchMode==='mine'">；草稿没有播放器，发布后才能点击时间跳播。</template></p>
          </template>
        </section>
        <section v-if="selected.status==='PUBLISHED'" id="vd-side-panel-sources" class="vd-panel" role="tabpanel" aria-labelledby="vd-side-tab-sources" :hidden="activeSide!=='sources'">
          <ul class="source-list vd-list"><li v-for="part in segments" :key="part.segment_id"><button class="vd-time" @click="seek(part.start_ms)">▶ {{formatStamp(part.start_ms)}}–{{formatStamp(part.end_ms)}}</button> <span class="origin-tag" :data-origin="part.origin">{{originLabel(part)}}</span> {{part.source_type}} · {{part.text}}</li></ul>
          <p v-if="!segments.length" class="muted">暂无可核对的来源片段。</p>
        </section>
        <section v-if="selected.status==='PUBLISHED'" id="vd-side-panel-danmu" class="vd-panel" role="tabpanel" aria-labelledby="vd-side-tab-danmu" :hidden="activeSide!=='danmu'">
          <ul class="danmu-timeline vd-list"><li v-for="item in danmu" :key="item.danmu_id" :data-danmu-text="item.text"><button class="vd-time" @click="seek(item.playback_ms)">▶ {{formatStamp(item.playback_ms)}}</button> {{item.text}} <small>发送 {{formatDateTime(item.sent_at)}}</small></li></ul>
          <p v-if="!danmu.length" class="muted">暂无弹幕。</p>
        </section>
        <section id="vd-side-panel-more" class="video-more vd-panel" role="tabpanel" aria-labelledby="vd-side-tab-more" :hidden="activeSide!=='more'">
          <p class="video-more__hint">同作者优先，其余按最新；最多 8 条。</p>
          <div class="video-more__list">
            <VideoCard v-for="video in moreVideos" :key="`more-${video.video_id}`" kind="VIDEO" compact
              :title="video.title" :meta="`v${video.source_version} · ${video.status}`" :duration-ms="video.duration_ms"
              :play-count="video.play_count??null" :danmu-count="video.danmu_count??null"
              :cover-url="video.cover_url||null"
              :active="false" @click="choose(video)" />
          </div>
          <p v-if="!moreVideos.length" class="muted">暂无更多视频。</p>
        </section>
      </aside>

      <div class="vd-body">
        <section class="vd-card" aria-label="简介">
          <h4>简介</h4>
          <p>作者明确授权后才发布；片段标明来源：“手写”由作者录入，“自动转写”由讲解音频识别得到、可能有误。</p>
        </section>
        <section v-if="selected.status==='PUBLISHED'" ref="askCard" class="vd-card" aria-label="问视频">
          <h4>问视频</h4>
          <div class="row"><label class="vd-ask"><span class="sr-only">问视频</span><input v-model="question" maxlength="200" placeholder="输入与片段有关的问题"></label><button class="btn btn-sm" :disabled="busy||!question.trim()" @click="ask">查找依据</button></div>
          <p v-if="result?.status==='UNANSWERABLE'">{{result.message}}</p>
          <div v-if="result?.status==='SUPPORTED'" class="message"><p>{{result.evidence?.origin==='ASR'?'自动转写原文':'合成片段原文'}}：{{result.answer}}</p><button @click="seek(result.evidence.start_ms)">▶ {{formatStamp(result.evidence.start_ms)}}–{{formatStamp(result.evidence.end_ms)}} · {{result.evidence.source_type}} · {{result.evidence.origin}}</button></div>
          <!-- PF-LV-13 E: model answers with jumpable citations, inside the card; the layout above is UI-06's.
               Q21 (r1.3): keyed by video, version and status only. Refreshing the same version keeps the thread
               and its poll; a new version or a withdraw mounts a fresh panel and the old one drops its work. -->
          <VideoQa :key="`qa-${selected.video_id}-${selected.source_version}-${selected.status}`" :token="props.token" :video="selected" :poll-ms="props.qaPollMs" @seek="seek" @search="searchFromQa" />
        </section>
        <!-- PF-UI-06 (U0 ⑤): everything only the author sees, always open. -->
        <section v-if="authorTools" class="vd-card vd-author" aria-label="作者工具">
          <h4>作者工具 <Tag tone="warn" size="sm">仅作者可见</Tag></h4>
          <div v-if="selected.status==='DRAFT'"><h5>添加合成来源片段</h5><div class="row"><label>起点 ms<input v-model.number="fromMs" type="number" min="0"></label><label>终点 ms<input v-model.number="toMs" type="number" min="1"></label><label>来源类型<select v-model="sourceType"><option value="NARRATION">讲解</option><option value="VISUAL">画面</option><option value="INTERACTION">互动</option></select></label></div><label class="vd-field">合成片段文字<textarea v-model="sourceText" rows="2" maxlength="600"></textarea></label><button :disabled="busy||!sourceText.trim()" @click="addSegment">保存片段</button></div>
          <section v-if="selected.status==='DRAFT'" class="narration" aria-label="讲解文字（自动转写）">
            <h5>讲解文字</h5>
            <div class="row"><button :disabled="busy||narrationActive||narrationTooLong" @click="startNarration">生成讲解文字（自动转写）</button>
              <span v-if="narrationJob" class="task-status">自动转写任务：{{jobStatusText(narrationJob)}}</span></div>
            <p v-if="narrationTooLong" class="message">视频超过 40 分钟，暂不支持自动转写。</p>
            <p v-if="narrationCoverage" class="message" :class="{bad:narrationCoverage.status==='FAILED'}">{{coverageText(narrationCoverage)}}</p>
            <p class="message">自动转写可能有误，发布前请核对。</p>
            <ul v-if="segments.length" class="narration-units">
              <li v-for="part in segments" :key="part.segment_id"><span class="origin-tag" :data-origin="part.origin">{{originLabel(part)}}</span> {{formatStamp(part.start_ms)}}–{{formatStamp(part.end_ms)}} · {{part.text}}</li>
            </ul>
            <p v-if="segments.length" class="muted">草稿没有播放器；发布后可在“可核对来源”里点击时间跳播。</p>
          </section>
          <section v-if="selected.status==='PUBLISHED'&&feedback" class="feedback" aria-label="作者只读反馈">
            <h5>观众疑问提示 · 当前版本 v{{feedback.source_version}}</h5>
            <p>{{feedback.sampling}}。{{feedback.disclaimer}}</p>
            <p>识别规则：{{feedback.rule}}</p>
            <p v-if="!feedback.groups.length">当前范围没有识别到疑问弹幕。</p>
            <article v-for="group in feedback.groups" :key="group.start_ms" class="segment">
              <strong>{{formatStamp(group.start_ms)}}–{{formatStamp(group.end_ms)}} · {{group.question_count}} 条疑问弹幕 · {{group.participant_count}} 位参与者</strong>
              <ul><li v-for="(sample,index) in group.samples" :key="`${sample.playback_ms}-${index}`"><button @click="seek(sample.playback_ms)">▶ {{formatStamp(sample.playback_ms)}}</button> “{{sample.text}}” <small>发送于 {{formatDateTime(sample.sent_at)}}</small></li></ul>
            </article>
          </section>
        </section>
      </div>
    </div>

    <!-- Private cards stay visible even when no video is selected or the source
         was withdrawn: the viewer's own notes must never disappear with the
         public object. Creation needs a selected published video; the list and
         SOURCE_STALE state do not. -->
    <LearningCards ref="cardsPanel" :token="props.token" :video="selected" :segments="segments" :initial-due-only="props.initialDueOnly" @seek="cardSeek" @open-interview="emit('open-interview', $event)" />

    <!-- PF-UI-06 P2: the section tabs and sort stay pinned while the grid scrolls. -->
    <div class="video-toolbar">
      <SectionTabs v-model="section" :items="sectionTabs" aria-label="视频分区" />
      <label class="sort-field">
        <Icon name="sort" :size="15" />
        <select v-model="sort" aria-label="排序方式"><option value="latest">最新</option><option value="plays">最多播放</option></select>
      </label>
    </div>
    <p class="toolbar-note">排序说明：「最新」按服务端顺序，「最多播放」按去重后的播放数（同用户同视频 10 分钟只记 1 次）；无数据时计数为 0，封面缺失显示占位块。</p>

    <template v-if="section!=='mine'">
      <h3>已发布视频</h3>
      <div class="media-list is-grid">
        <EmptyState v-if="!publishedView.length" title="还没有已发布视频" description="作者显式发布后，观众才能在这里看到。" icon="video" compact />
        <CardGrid v-else label="已发布视频">
          <VideoCard v-for="video in publishedView" :key="video.video_id" kind="VIDEO"
            :title="video.title" :meta="`v${video.source_version} · 已发布`" :duration-ms="video.duration_ms"
            :play-count="video.play_count??null" :danmu-count="video.danmu_count??null"
            :cover-url="video.cover_url||null"
            tag="已发布" tag-tone="ok" :active="selected?.video_id===video.video_id" @click="choose(video)" />
        </CardGrid>
      </div>
      <button v-if="publishedNext" class="load-more" :disabled="busy" @click="loadMore('published')">加载更多已发布视频</button>
    </template>
    <template v-if="section!=='published'">
      <h3>我的视频</h3>
      <div class="media-list is-grid">
        <EmptyState v-if="!mineView.length" title="还没有我上传的视频" description="上传获准合成的 MP4 后会先成为草稿。" icon="upload" compact />
        <CardGrid v-else label="我的视频">
          <VideoCard v-for="video in mineView" :key="video.video_id" kind="VIDEO"
            :title="video.title" :meta="`v${video.source_version} · ${video.status}`" :duration-ms="video.duration_ms"
            :play-count="video.play_count??null" :danmu-count="video.danmu_count??null"
            :cover-url="video.cover_url||null"
            :tag="video.status==='PUBLISHED'?'已发布':(video.status==='DRAFT'?'草稿':'已撤回')"
            :tag-tone="video.status==='PUBLISHED'?'ok':(video.status==='DRAFT'?'info':'warn')"
            :active="selected?.video_id===video.video_id" @click="choose(video)" />
        </CardGrid>
      </div>
      <button v-if="mineNext" class="load-more" :disabled="busy" @click="loadMore('mine')">加载更多我的视频</button>
    </template>
  </section>
</template>
