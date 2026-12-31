<script setup>
import {computed,nextTick,onBeforeUnmount,onMounted,ref,watch} from 'vue';
import VideoDraftUpload from './VideoDraftUpload.vue';
import {buildTimestampShareUrl} from './features/workbench/caption-utils.js';
import {DEFAULT_UPLOAD_LIMITS} from './lib/chunk-upload.js';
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
import {NARRATION_POLL_MS,acceptRefusalText,coverageText,formatWindowRange,isActiveJob,isQuotableSegment,jobStatusText,ledgerStateLabel,narrationKey,originLabel,summarizeWindowStages,windowStageIndex,windowStageLabel} from './lib/narration.js';
import {MAX_SEARCH_CHARS,SEARCH_HINT,searchFailureText,searchPath,searchScope} from './lib/video-search.js';
import {QA_POLL_MS} from './lib/video-qa.js';
import {httpError} from './lib/http-error.js';
import {apiJson,notifyUnauthorized} from './lib/apiClient.js';
import {appHref} from './router.js';

const emit = defineEmits(['open-interview','open-course']);

const props=defineProps({token:{type:String,required:true},playerReady:{type:Boolean,required:true},
  initialDueOnly:{type:Boolean,default:false},
  initialDraftId:{type:String,default:''},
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
let detailKey='',listGeneration=0;
// PF-S3-03: the danmu send whose outcome is unknown (network error or 5xx); a retry repeats it.
let danmuSend=null;
// List cursors from the X-Has-More / X-Next-Before-* headers; null when there is no next page.
const publishedNext=ref(null),mineNext=ref(null);
const sourceText=ref(''),sourceType=ref('NARRATION'),fromMs=ref(0),toMs=ref(1000);
const danmuText=ref(''),question=ref(''),player=ref(null),notice=ref(''),error=ref(''),busy=ref(false);
const playerMs=ref(0),danmakuOn=ref(prefs.value.danmakuEnabled),danmakuDensity=ref(prefs.value.danmakuDensity),danmakuStats=ref({visible:0,placed:0,overflow:0,lanes:0});
const section=ref('all'),sort=ref('latest');
// PF-LV-10: the draft's narration coverage (GET mine/units) and the job being followed.
const narration=ref(null),narrationJob=ref(null);
const LONG_COURSE_WINDOW_MS=1_200_000;
const narrationCoverage=computed(()=>narration.value?.units?.find(unit=>unit.modality==='NARRATION')??null);
const narrationActive=computed(()=>isActiveJob(narrationJob.value));
const windowProgress=computed(()=>{
  const progress=narrationJob.value?.window_progress;
  if(!narrationActive.value || !Number.isInteger(progress?.total) || !Number.isInteger(progress?.completed)
    || progress.total<2 || progress.completed<0 || progress.completed>progress.total)return null;
  return progress;
});
const narrationWindowStages=computed(()=>Array.isArray(narrationJob.value?.window_stages)
  && narrationJob.value.window_stages.length ? narrationJob.value.window_stages : []);
const narrationWindowSummary=computed(()=>summarizeWindowStages(narrationJob.value));
const narrationTraceHref=computed(()=>{
  const attemptId=narrationJob.value?.trace_attempt_id;
  return typeof attemptId==='string'&&attemptId ? appHref(`/traces/${encodeURIComponent(attemptId)}`) : '';
});
const narrationLimit=computed(()=>narration.value?.asr_max_duration_ms || DEFAULT_UPLOAD_LIMITS.course_asr_ms);
const audioOnly=computed(()=>selected.value?.media_kind==='MP3');
const hasAudio=computed(()=>selected.value?.media_streams?.has_audio ?? selected.value?.has_audio);
const transcriptionBlock=computed(()=>{
  if(hasAudio.value===false || narration.value?.audio_stream_count===0)return '无声视频无需转写，可以直接发布。';
  if(narration.value?.audio_stream_count>1)return '自动转写只支持单音轨，请选择仅含一条音轨的原片。';
  if(Number(selected.value?.duration_ms)>narrationLimit.value)return '作品超过当前实例的课程转写上限（'+narrationLimit.value/60000+' 分钟）。';
  if(narration.value?.asr_configured===false)return '当前实例未配置语音识别，仍可发布或手写字幕。';
  return '';
});
const quotableSegments=computed(()=>segments.value.filter(isQuotableSegment));
const interactionSegments=computed(()=>segments.value.filter(part=>String(part?.source_type||'').trim().toUpperCase()==='INTERACTION'));
const draftCaptionSegments=computed(()=>segments.value.filter(part=>String(part?.source_type||'').trim().toUpperCase()!=='INTERACTION'));
const canAsk=computed(()=>quotableSegments.value.length>0);
const publicLink=computed(()=>{
  if(selected.value?.status!=='PUBLISHED')return '';
  const url=new URL(buildTimestampShareUrl(window.location.href,{videoId:selected.value.video_id,startMs:0}));
  return url.origin + url.pathname;
});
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
const preview=computed(()=>owned.value&&selected.value?.status==='DRAFT');
const playable=computed(()=>props.playerReady&&(selected.value?.status==='PUBLISHED'||preview.value));
const playback=computed(()=>playable.value
  ? '/api/v1/videos/'+selected.value.video_id+'/play?sourceVersion='+selected.value.source_version+(preview.value?'&preview=true':'')
  : null);
const uploadOpen=ref(new URLSearchParams(window.location.search).get('upload')==='1');
// PF-UI-06: detail sidebar tabs. A panel that does not apply to the selected video is not offered,
// and the chosen tab falls back to the first one that is. Hidden panels stay in the DOM.
const sideTab=ref('search');
const sideTabs=computed(()=>{
  const video=selected.value;
  if(!video)return [];
  const items=[];
  if(searchMode.value)items.push({value:'search',label:audioOnly.value?'音频内搜索':'视频内搜索'});
  if(video.status==='PUBLISHED')items.push({value:'sources',label:'可核对来源',count:quotableSegments.value.length},{value:'danmu',label:'弹幕'});
  items.push({value:'more',label:audioOnly.value?'更多作品':'更多视频',count:moreVideos.value.length});
  return items;
});
const activeSide=computed(()=>sideTabs.value.some(item=>item.value===sideTab.value)?sideTab.value:(sideTabs.value[0]?.value??'more'));
// PF-UI-06 (U0 ④): the source mix of the quotable segments already loaded, counted here; no extra request.
const originCounts=computed(()=>{
  const counts=new Map();
  for(const part of quotableSegments.value){const label=originLabel(part);counts.set(label,(counts.get(label)||0)+1);}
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
async function act(work){
  const token=props.token;
  error.value='';notice.value='';busy.value=true;
  try{await work();}
  catch(e){if(token===props.token)error.value=String(e.message||e);}
  finally{if(token===props.token)busy.value=false;}
}
async function refresh(){
  const generation=++listGeneration;
  const [publishedPage,minePage]=await Promise.all([apiPage(''),apiPage('/mine')]);
  if(generation!==listGeneration)return;
  published.value=publishedPage.items;publishedNext.value=publishedPage.next;mine.value=minePage.items;mineNext.value=minePage.next;
  if(selected.value){const current=[...mine.value,...published.value].find(v=>v.video_id===selected.value.video_id);
    if(current){selected.value=current;await loadDetails();}else{panelGeneration++;selected.value=null;segments.value=[];danmuWindow.value=emptyDanmakuWindow();result.value=null;}}
}
async function loadMore(kind){await act(async()=>{
  const generation=listGeneration;
  const cursor=kind==='mine'?mineNext.value:publishedNext.value;if(!cursor)return;
  const page=await apiPage(`${kind==='mine'?'/mine':''}?beforeCreatedAt=${encodeURIComponent(cursor.createdAt)}&beforeId=${encodeURIComponent(cursor.id)}`);
  if(generation!==listGeneration)return;
  const list=kind==='mine'?mine:published;
  const seen=new Set(list.value.map(video=>video.video_id));
  list.value=[...list.value,...page.items.filter(video=>!seen.has(video.video_id))];
  if(kind==='mine')mineNext.value=page.next;else publishedNext.value=page.next;
});}
async function loadDetails(){
  const video=selected.value;if(!video)return;
  const generation=++panelGeneration;danmuPending=null;
  const current=()=>generation===panelGeneration;
  const key=[video.video_id,video.source_version,video.status].join(':');
  if(key!==detailKey){
    detailKey=key;
    segments.value=[];playerMs.value=0;
    sourceText.value=question.value=danmuText.value='';
    sourceType.value='NARRATION';
  }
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
    segments.value=next;narration.value=units;
    let latestJob=units?.latest_job??null;
    if(latestJob?.task_id && !isActiveJob(latestJob) && Number(video.duration_ms)>LONG_COURSE_WINDOW_MS
      && !Array.isArray(latestJob.window_stages)) {
      try {
        const detailed=await jobApi(latestJob.task_id);
        if(!current())return;
        if(detailed?.task_id===latestJob.task_id)latestJob=detailed;
      } catch {
        // The list projection remains usable when the optional terminal detail is unavailable.
      }
    }
    if(!current())return;
    narrationJob.value=latestJob;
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
async function startNarration(){const video=selected.value;if(!video||transcriptionBlock.value||narrationActive.value)return;await act(async()=>{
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
async function onUploaded({id,message}){
  uploadOpen.value=false;
  await act(async()=>{
    selected.value=null;
    const generation=++panelGeneration;
    await refresh();
    if(generation!==panelGeneration)return;
    const draft=mine.value.find(item=>item.video_id===id);
    if(draft){selected.value=draft;await loadDetails();}
    notice.value=message;
  });
}
async function indexFrames(){
  const video=selected.value;
  if(!preview.value||busy.value)return;
  const generation=panelGeneration;
  await act(async()=>{
    const stats=await api('/'+video.video_id+'/visual-index?sourceVersion='+video.source_version,{method:'POST'});
    if(generation!==panelGeneration)return;
    await reloadDraft(video,generation);
    if(generation===panelGeneration)notice.value='已索引 '+stats.visual_units_persisted+' 个画面时间点。'
      +(stats.ocr_configured?'请核对画面文字与识别状态。':'未配置画面识别，仅保留关键帧。')
      +(stats.unsampled_gaps?.length?'有 '+stats.unsampled_gaps.length+' 处采样间隔较大，最长 '
        +Math.ceil(stats.actual_max_static_gap_ms/1000)+' 秒。请对照原片补充遗漏。':'');
  });
}
async function addSegment(){if(!selected.value)return;await act(async()=>{
  const generation=panelGeneration;
  await api(`/${selected.value.video_id}/segments`,{method:'POST',headers:json,body:JSON.stringify({
    sourceVersion:selected.value.source_version,startMs:Number(fromMs.value),endMs:Number(toMs.value),
    sourceType:sourceType.value,text:sourceText.value,origin:'MANUAL'})});
  if(generation!==panelGeneration)return;
  sourceText.value='';await loadDetails();notice.value='手写说明已绑定当前作品版本';
});}
async function changePublication(action){if(!selected.value)return;await act(async()=>{
  const generation=panelGeneration;
  const updated=await api(`/${selected.value.video_id}/${action}`,{method:'POST',headers:json,
    body:JSON.stringify({sourceVersion:selected.value.source_version})});
  if(generation!==panelGeneration)return;
  if(action==='withdraw'&&player.value){player.value.stop();}
  selected.value=updated;
  await refresh();
  if(selected.value?.video_id!==updated.video_id)return;
  notice.value=action==='publish'?'已显式发布':'已撤回；旧播放和片段入口已失效';
});}
async function sendDanmu(){if(!selected.value||!player.value)return;await act(async()=>{
  const generation=panelGeneration;
  const at=Math.round((player.value.currentTime??playerMs.value/1000)*1000);
  // PF-S3-03: a retry of a send whose outcome is unknown repeats it (same clientEventId and position).
  const send=prepareDanmuSend(danmuSend,{videoId:selected.value.video_id,sourceVersion:selected.value.source_version,text:danmuText.value,playbackMs:at});
  danmuSend=send;
  try {await api(`/${send.videoId}/danmu`,{method:'POST',headers:json,body:JSON.stringify(danmuBody(send))});}
  catch(failure){if(generation===panelGeneration&&!retryableDanmuFailure(failure))danmuSend=null;throw failure;}
  if(generation!==panelGeneration)return;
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
let cardRequest=0;
async function openCardCourse(source){
  const request=++cardRequest;
  const token=props.token;
  const {video_id:videoId,source_version:version,start_ms:startMs}=source;
  let segmentId=source.segment_id;
  // 旧回源事件只提供版本和时间。同一起点可能有多个片段，只采用唯一匹配的卡片来源。
  if(segmentId===null||segmentId===undefined){
    try{
      const cards=await apiJson(props.initialDueOnly?'/learning-cards?dueOnly=true':'/learning-cards',{token});
      const ids=new Set(cards.filter(card=>card.video_id===videoId&&card.source_version===version&&card.start_ms===startMs
        &&card.source_status==='AVAILABLE').map(card=>card.segment_id));
      if(ids.size===1)segmentId=ids.values().next().value;
    }catch(failure){
      if(request!==cardRequest||token!==props.token||failure.status===401)return;
      notice.value='片段编号暂不可用，将按已核验的时间码定位。';
    }
  }
  if(request===cardRequest&&token===props.token)emit('open-course',{videoId,startMs,segmentId:segmentId??null},version);
}
/** PF-LV-13: a NO_EVIDENCE answer hands its question to the in-video search (no model involved). */
function searchFromQa(text){
  if(!searchMode.value)return;
  sideTab.value='search';searchQuery.value=String(text).slice(0,MAX_SEARCH_CHARS);searchExact.value=false;
  void runSearch();
}
watch(()=>props.token,()=>{
  cardRequest++;
  panelGeneration++;
  selected.value=null;published.value=[];mine.value=[];segments.value=[];
  detailKey='';publishedNext.value=mineNext.value=null;
  result.value=feedback.value=narration.value=narrationJob.value=danmuSend=null;
  danmuWindow.value=emptyDanmakuWindow();
  resetSearch('');
  question.value=sourceText.value=danmuText.value='';
  void act(refresh);
});
onBeforeUnmount(()=>{panelGeneration++;listGeneration++;cardRequest++;});
onMounted(()=>{void act(async()=>{
  const token=props.token;
  await refresh();
  if(token!==props.token||!props.initialDraftId||selected.value)return;
  // The URL is only a hint. Preview comes exclusively from the authenticated author's draft list.
  const draft=mine.value.find(item=>item.video_id===props.initialDraftId&&item.status==='DRAFT');
  if(!draft){notice.value='草稿不可用，请刷新并检查我的作品。';return;}
  selected.value=draft;
  await loadDetails();
});});
</script>

<template>
  <section class="panel video-learning" aria-label="公开视频学习">
    <!-- PF-UI-06: the page head carries refresh and the upload toggle; the source note moves into 简介 once a video is open. -->
    <div class="row vl-head"><div><h2>音视频投稿与学习</h2><p v-if="!selected">可以分享一段独立录音、技术讲解或日常影像。上传先存为草稿，发布后其他人才能播放、评论与发送弹幕。</p></div>
      <div class="vl-head__actions"><button type="button" class="btn btn-primary btn-sm" aria-controls="vl-upload" :aria-expanded="uploadOpen?'true':'false'" @click="uploadOpen=!uploadOpen"><Icon name="upload" :size="15" />上传音视频</button><button class="btn btn-ghost btn-sm" @click="act(refresh)"><Icon name="refresh" :size="15" />刷新视频</button></div></div>
    <p v-if="error" class="message bad" role="alert">{{error}}</p><p v-if="notice" class="message">{{notice}}</p>
    <VideoDraftUpload v-show="uploadOpen" :key="token" :token="token" :open="uploadOpen"
      :replace-target="owned&&selected?.status!=='WITHDRAWN'?selected:null" @uploaded="onUploaded" />

    <!-- PF-UI-06 (U0 ①): an open video sits above the lists; left column stage + body, right sidebar. -->
    <div v-if="selected" ref="detailRef" class="video-detail vd">
      <div class="vd-stage">
        <div class="vd-player" :class="{'audio-only':audioOnly,'is-empty':!playable,'has-bar':selected.status==='PUBLISHED'}">
          <MediaPlayer v-if="playable" ref="player" :key="playback" :src="playback" :kind="audioOnly?'MP3':'MP4'" :label="preview?'作者草稿预览':audioOnly?'公开音频':'公开视频'" :default-volume="prefs.volume" :default-muted="prefs.muted" @time="onPlayerTime">
            <DanmakuOverlay v-if="!preview&&danmakuOn" :items="danmu" :current-ms="playerMs" :density="danmakuDensity" :force-reduced-motion="prefs.forceReducedMotion" :paused="player?.paused===true" @stats="danmakuStats=$event" />
          </MediaPlayer>
          <p v-else-if="selected.status==='PUBLISHED'" class="vd-player__state">正在准备鉴权播放器…</p>
          <p v-else-if="selected.status==='WITHDRAWN'" class="vd-player__state">此版本已撤回，观众无法再播放、读取弹幕或提问。</p>
          <p v-else class="vd-player__state"><Icon name="video" :size="18" />正在准备草稿预览…</p>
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
            <span v-if="audioOnly"><Icon name="mic" :size="14" />MP3 音频</span>
            <span v-else>{{ hasAudio===false?'无声视频':hasAudio===true?'原声音轨':'音轨待确认' }}</span>
            <span v-if="preview && !audioOnly && hasAudio===true">{{ selected.media_streams?.av_duration_diff_ms==null?'音画时长差待确认':'音画时长差 '+selected.media_streams.av_duration_diff_ms+' ms' }}</span>
            <span class="vd-meta__version">v{{selected.source_version}}</span>
          </div>
          <div class="vd-tags"><Tag :tone="statusView.tone" size="sm">{{statusView.label}}</Tag><span v-for="item in originCounts" :key="item.label" class="vd-chip">{{item.label}} {{item.count}}</span></div>
        </div>
        <div v-if="selected.status==='PUBLISHED'||(owned&&selected.status==='DRAFT')" class="vd-actions" role="group" aria-label="视频操作">
          <template v-if="selected.status==='PUBLISHED'">
            <a class="btn btn-primary btn-sm" :href="publicLink">打开公开播放页</a>
            <button type="button" class="btn btn-ghost btn-sm" @click="jumpTo('cards')"><Icon name="book" :size="15" />写学习卡</button>
            <button type="button" class="btn btn-ghost btn-sm" :disabled="!canAsk" @click="jumpTo('ask')"><Icon name="search" :size="15" />{{ audioOnly?'问音频':'问视频' }}</button>
          </template>
          <template v-if="preview&&playable">
            <button v-for="point in [{title:'片头',at:0},{title:'中段',at:selected.duration_ms/2},{title:'片尾',at:Math.max(0,selected.duration_ms-3000)}]"
              :key="point.title" class="btn btn-ghost btn-sm" @click="seek(point.at)">{{ point.title }}</button>
          </template>
          <span class="vd-actions__spacer" aria-hidden="true"></span>
          <template v-if="owned"><button v-if="selected.status==='DRAFT'" class="btn btn-sm" :disabled="busy" @click="changePublication('publish')">显式发布</button><button v-if="selected.status==='PUBLISHED'" class="btn btn-sm" :disabled="busy" @click="changePublication('withdraw')">撤回发布</button></template>
        </div>
      </div>

      <aside class="vd-side" aria-label="视频侧栏">
        <SectionTabs class="vd-side__tabs" :model-value="activeSide" :items="sideTabs" aria-label="视频侧栏" id-base="vd-side" @update:model-value="sideTab=$event" />
        <section v-if="searchMode" id="vd-side-panel-search" class="search-panel vd-panel" role="tabpanel" aria-labelledby="vd-side-tab-search" :hidden="activeSide!=='search'">
          <div class="row">
            <label class="search-field">关键词或问题<input v-model="searchQuery" :maxlength="MAX_SEARCH_CHARS" :placeholder="audioOnly?'搜索讲解文字':'搜索本视频的讲解与画面片段'" @input="onSearchInput" @keydown.enter.prevent="runSearch"></label>
            <label class="search-exact"><input v-model="searchExact" type="checkbox" @change="onSearchInput"> 精确词</label>
            <button class="btn btn-primary btn-sm" :disabled="!searchQuery.trim()" @click="runSearch">搜索片段</button>
          </div>
          <p v-if="searchPending" class="muted" role="status">搜索中…</p>
          <p v-if="searchError" class="message bad" role="alert">{{searchError}}</p>
          <template v-if="searchHits">
            <p v-if="!searchHits.length" class="muted">没有找到相关片段（至少输入两个字；“精确词”要求每个词都出现）。</p>
            <ul v-else class="search-results vd-list">
              <li v-for="hit in searchHits" :key="hit.segment_id">
                <button v-if="playable" class="vd-time" @click="seek(hit.start_ms)">▶ {{formatStamp(hit.start_ms)}}–{{formatStamp(hit.end_ms)}}</button>
                <span v-else class="search-stamp">{{formatStamp(hit.start_ms)}}–{{formatStamp(hit.end_ms)}}</span>
                <span class="origin-tag" :data-origin="hit.origin">{{originLabel(hit)}}</span>
                <span class="search-snippet">{{hit.snippet}}</span>
              </li>
            </ul>
            <p class="muted search-hint">{{SEARCH_HINT}}<template v-if="searchMode==='mine'">。草稿预览仅作者可见。</template></p>
          </template>
        </section>
        <section v-if="selected.status==='PUBLISHED'" id="vd-side-panel-sources" class="vd-panel" role="tabpanel" aria-labelledby="vd-side-tab-sources" :hidden="activeSide!=='sources'">
          <ul class="source-list vd-list"><li v-for="part in quotableSegments" :key="part.segment_id"><button class="vd-time" @click="seek(part.start_ms)">▶ {{formatStamp(part.start_ms)}}–{{formatStamp(part.end_ms)}}</button> <span class="origin-tag" :data-origin="part.origin">{{originLabel(part)}}</span> {{part.source_type}} · {{part.text}}</li></ul>
          <p v-if="!quotableSegments.length" class="muted">暂无可核对的来源片段。</p>
          <div v-if="interactionSegments.length" class="vd-interaction-segments" data-interaction-segments>
            <p class="muted">互动备注（非字幕 · 不作事实依据，共 {{interactionSegments.length}} 条）</p>
            <ul class="interaction-list vd-list"><li v-for="part in interactionSegments" :key="`inter-${part.segment_id}`"><button class="vd-time" @click="seek(part.start_ms)">▶ {{formatStamp(part.start_ms)}}–{{formatStamp(part.end_ms)}}</button> <Tag tone="neutral" size="sm">互动标注</Tag> {{part.text}}</li></ul>
          </div>
        </section>
        <section v-if="selected.status==='PUBLISHED'" id="vd-side-panel-danmu" class="vd-panel" role="tabpanel" aria-labelledby="vd-side-tab-danmu" :hidden="activeSide!=='danmu'">
          <ul class="danmu-timeline vd-list"><li v-for="item in danmu" :key="item.danmu_id" :data-danmu-text="item.text"><button class="vd-time" @click="seek(item.playback_ms)">▶ {{formatStamp(item.playback_ms)}}</button> {{item.text}} <small>发送 {{formatDateTime(item.sent_at)}}</small></li></ul>
          <p v-if="!danmu.length" class="muted">暂无弹幕。</p>
        </section>
        <section id="vd-side-panel-more" class="video-more vd-panel" role="tabpanel" aria-labelledby="vd-side-tab-more" :hidden="activeSide!=='more'">
          <p class="video-more__hint">同作者优先，其余按最新；最多 8 条。</p>
          <div class="video-more__list">
            <VideoCard v-for="video in moreVideos" :key="`more-${video.video_id}`" :kind="video.media_kind||'MP4'" compact
              :title="video.title" :meta="`${video.media_kind==='MP3'?'音频 · ':''}v${video.source_version} · ${video.status}`" :duration-ms="video.duration_ms"
              :play-count="video.play_count??null" :danmu-count="video.danmu_count??null"
              :cover-url="video.cover_url||null"
              :active="false" @click="choose(video)" />
          </div>
          <p v-if="!moreVideos.length" class="muted">暂无更多作品。</p>
        </section>
      </aside>

      <div class="vd-body">
        <section class="vd-card" aria-label="简介">
          <h4>简介</h4>
          <p v-if="preview && audioOnly">请试听原声并检查文件标签与内嵌封面。发布后，所有观众均可收听原文件并查看附加说明。</p>
          <p v-else-if="preview">发布后所有观众均可观看原片及附加的公开说明。请核对作品授权、音画和敏感信息，无需生成字幕即可发布。</p>
          <p v-if="preview&&narrationActive" role="status">转写尚未完成。现在发布会丢弃本次未完成的转写结果。</p>
          <p v-if="selected.status!=='WITHDRAWN'&&!canAsk">暂无可核验的文字依据，问答暂不可用。</p>
          <p v-else-if="canAsk">自动转写、画面文字识别和作者说明分别标注，请回放核对。</p>
        </section>
        <section v-if="selected.status==='PUBLISHED'&&canAsk" ref="askCard" class="vd-card" :aria-label="audioOnly?'问音频':'问视频'">
          <h4>{{ audioOnly?'问音频':'问视频' }}</h4>
          <div class="row"><label class="vd-ask"><span class="sr-only">{{ audioOnly?'问音频':'问视频' }}</span><input v-model="question" maxlength="200" placeholder="输入与片段有关的问题"></label><button class="btn btn-sm" :disabled="busy||!question.trim()" @click="ask">查找依据</button></div>
          <p v-if="result?.status==='UNANSWERABLE'">{{result.message}}</p>
          <div v-if="result?.status==='SUPPORTED'" class="message"><p>{{originLabel(result.evidence)+'原文'}}：{{result.answer}}</p><button @click="seek(result.evidence.start_ms)">▶ {{formatStamp(result.evidence.start_ms)}}–{{formatStamp(result.evidence.end_ms)}} · {{result.evidence.source_type}} · {{result.evidence.origin}}</button></div>
          <!-- PF-LV-13 E: model answers with jumpable citations, inside the card; the layout above is UI-06's.
               Q21 (r1.3): keyed by video, version and status only. Refreshing the same version keeps the thread
               and its poll; a new version or a withdraw mounts a fresh panel and the old one drops its work. -->
          <VideoQa :key="`qa-${selected.video_id}-${selected.source_version}-${selected.status}`" :token="props.token" :video="selected" :position-ms="playerMs" :poll-ms="props.qaPollMs" @seek="seek" @search="searchFromQa" />
        </section>
        <!-- PF-UI-06 (U0 ⑤): everything only the author sees, always open. -->
        <section v-if="authorTools" class="vd-card vd-author" aria-label="作者工具">
          <h4>作者工具 <Tag tone="warn" size="sm">仅作者可见</Tag></h4>
          <details v-if="selected.status==='DRAFT'"><summary>可选 · 手写字幕、转写{{ audioOnly?'':'与画面识别' }}</summary>
          <div><h5>手写说明</h5><div class="row"><label>起点 ms<input v-model.number="fromMs" type="number" min="0"></label><label>终点 ms<input v-model.number="toMs" type="number" min="1"></label><label>来源类型<select v-model="sourceType"><option value="NARRATION">讲解</option><option v-if="!audioOnly" value="VISUAL">画面</option><option value="INTERACTION">互动</option></select></label></div><label class="vd-field">说明文字<textarea v-model="sourceText" rows="2" maxlength="600"></textarea></label><button :disabled="busy||!sourceText.trim()" @click="addSegment">保存片段</button></div>
          <section v-if="selected.status==='DRAFT'" class="narration" aria-label="讲解文字（自动转写）">
            <h5>语音识别</h5>
            <p>自动转写可能有误，发布前请核对。点击转写会将音频发送至实例配置的识别服务，可能产生费用。课程转写最长 {{ narrationLimit / 60000 }} 分钟。</p>
            <div class="row"><button :disabled="busy||narrationActive||!!transcriptionBlock" @click="startNarration">生成讲解文字（自动转写）</button>
              <span v-if="narrationJob" class="task-status">自动转写任务：{{jobStatusText(narrationJob)}}</span></div>
            <p v-if="windowProgress" role="status" class="message">
              <progress aria-label="长课转写进度" :value="windowProgress.completed" :max="windowProgress.total"></progress>
              已保存 {{ windowProgress.completed }} / {{ windowProgress.total }} 段，全部合并后可校对。
            </p>
            <section v-if="narrationWindowStages.length" class="narration-window-stages" aria-label="长课窗口阶段" data-narration-windows>
              <div class="narration-window-stages__head">
                <strong>长课窗口检查点</strong>
                <span class="muted pf-tabular">{{ narrationWindowSummary }}</span>
              </div>
              <ol class="narration-window-stages__list">
                <li v-for="stage in narrationWindowStages" :key="`${stage.window_index}-${stage.start_ms}-${stage.end_ms}`" class="narration-window-stage">
                  <div class="narration-window-stage__top">
                    <strong>窗口 {{ (windowStageIndex(stage) ?? 0) + 1 }} · {{ formatWindowRange(stage.start_ms, stage.end_ms) }}</strong>
                    <span class="pf-badge" :class="stage.reused ? 'pf-badge--accent' : (stage.status === 'COMPLETED' ? 'pf-badge--ok' : (stage.status === 'UNKNOWN' || stage.status === 'FAILED' ? 'pf-badge--conflict' : 'pf-badge--warn'))">
                      <Icon v-if="stage.reused" name="refresh" :size="12" />{{ stage.reused ? '已复用' : windowStageLabel(stage.status) }}
                    </span>
                  </div>
                  <div class="narration-window-stage__meta pf-tabular">
                    <span v-if="stage.ledger_state">账本：{{ ledgerStateLabel(stage.ledger_state) }}<template v-if="stage.ledger_state === 'UNKNOWN'">，未记为零成本</template></span>
                    <span v-if="stage.failure_code">原因码：{{ stage.failure_code }}</span>
                    <span v-if="stage.blocked_by">阻断：{{ stage.blocked_by }}</span>
                  </div>
                </li>
              </ol>
              <p v-if="typeof narrationJob.captions_published === 'boolean'" class="message" :class="narrationJob.captions_published ? 'narration-window-publish narration-window-publish--ok' : 'narration-window-publish narration-window-publish--blocked'" data-narration-publish-state>
                {{ narrationJob.captions_published ? '全部窗口已校验并发布为可引用字幕' : '字幕尚未发布，暂不进入问答证据库' }}
              </p>
              <a v-if="narrationTraceHref" class="pf-link-btn narration-window-trace" :href="narrationTraceHref">查看阶段追踪</a>
            </section>
            <a v-if="narrationTraceHref && !narrationWindowStages.length" class="pf-link-btn narration-window-trace" :href="narrationTraceHref">查看阶段追踪</a>
            <p v-if="transcriptionBlock" class="message">{{ transcriptionBlock }}</p>
            <p v-if="narrationCoverage" class="message" :class="{bad:narrationCoverage.status==='FAILED'}">{{coverageText(narrationCoverage)}}</p>
            <template v-if="!audioOnly">
            <h5>关键帧与画面文字</h5>
            <p>抽帧后，如已配置 OCR，画面将发送至识别服务，可能产生费用。重建将替换此前机器提取的画面。</p>
            <button class="btn btn-sm" type="button" :disabled="busy" @click="indexFrames">提取关键帧与可用画面文字</button>
            </template>
            <ul v-if="draftCaptionSegments.length" class="narration-units">
              <li v-for="part in draftCaptionSegments" :key="part.segment_id"><span class="origin-tag" :data-origin="part.origin">{{originLabel(part)}}</span> {{formatStamp(part.start_ms)}}–{{formatStamp(part.end_ms)}} · {{part.text}}</li>
            </ul>
            <div v-if="interactionSegments.length" class="vd-interaction-segments" data-draft-interaction-segments>
              <p class="muted">互动标注（不进入可引用字幕，共 {{interactionSegments.length}} 条）</p>
              <ul class="interaction-list">
                <li v-for="part in interactionSegments" :key="`draft-inter-${part.segment_id}`"><Tag tone="neutral" size="sm">互动标注</Tag> {{formatStamp(part.start_ms)}}–{{formatStamp(part.end_ms)}} · {{part.text}}</li>
              </ul>
            </div>
            <p v-if="draftCaptionSegments.length" class="muted">发布前请对照原片复核。</p>
          </section>
          </details>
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
    <LearningCards ref="cardsPanel" :token="props.token" :video="selected" :segments="quotableSegments" :initial-due-only="props.initialDueOnly" @seek="cardSeek" @open-course="openCardCourse" @open-interview="emit('open-interview', $event)" />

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
      <h3>已发布作品</h3>
      <div class="media-list is-grid">
        <EmptyState v-if="!publishedView.length" title="还没有已发布作品" description="作者显式发布后，观众才能在这里看到。" icon="video" compact />
        <CardGrid v-else label="已发布作品">
          <VideoCard v-for="video in publishedView" :key="video.video_id" :kind="video.media_kind||'MP4'"
            :title="video.title" :meta="`${video.media_kind==='MP3'?'音频 · ':''}v${video.source_version} · 已发布`" :duration-ms="video.duration_ms"
            :play-count="video.play_count??null" :danmu-count="video.danmu_count??null"
            :cover-url="video.cover_url||null"
            tag="已发布" tag-tone="ok" :active="selected?.video_id===video.video_id" @click="choose(video)" />
        </CardGrid>
      </div>
      <button v-if="publishedNext" class="load-more" :disabled="busy" @click="loadMore('published')">加载更多已发布作品</button>
    </template>
    <template v-if="section!=='published'">
      <h3>我的作品</h3>
      <div class="media-list is-grid">
        <EmptyState v-if="!mineView.length" title="还没有我上传的作品" description="上传获准公开的 MP3 或 MP4 后会先成为草稿。" icon="upload" compact />
        <CardGrid v-else label="我的作品">
          <VideoCard v-for="video in mineView" :key="video.video_id" :kind="video.media_kind||'MP4'"
            :title="video.title" :meta="`${video.media_kind==='MP3'?'音频 · ':''}v${video.source_version} · ${video.status}`" :duration-ms="video.duration_ms"
            :play-count="video.play_count??null" :danmu-count="video.danmu_count??null"
            :cover-url="video.cover_url||null"
            :tag="video.status==='PUBLISHED'?'已发布':(video.status==='DRAFT'?'草稿':'已撤回')"
            :tag-tone="video.status==='PUBLISHED'?'ok':(video.status==='DRAFT'?'info':'warn')"
            :active="selected?.video_id===video.video_id" @click="choose(video)" />
        </CardGrid>
      </div>
      <button v-if="mineNext" class="load-more" :disabled="busy" @click="loadMore('mine')">加载更多我的作品</button>
    </template>
  </section>
</template>

<style scoped>
/* Reserve a separate lane area so time-anchored replies do not cover native MP3 controls. */
.vd-player.audio-only.has-bar :deep(.player-frame) {
  min-height: 200px;
  align-items: end;
}
.vd-player.audio-only.has-bar :deep(.danmaku-overlay) { bottom: 86px; }
.vd-player.audio-only :deep(audio) { min-width: 0; padding: var(--sp-3); }
</style>
