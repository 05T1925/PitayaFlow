<script setup>
import {getLoadedDemoModule} from './features/demo/demoLoader.js';
import {clearDemoPosts} from './features/demo/demoInteractions.js';
import {clearLiveDemoTraces} from './features/trace/liveTraceStorage.js';
import {provide,ref,computed,watch,onMounted,onBeforeUnmount,onErrorCaptured,nextTick} from 'vue';
import {lazyPanel as lazy} from './features/shared/lazyPanel.js';
const ReviewPanel=lazy(()=>import('./ReviewPanel.vue'));
const VideoLearning=lazy(()=>import('./VideoLearning.vue'));
const RunTrace=lazy(()=>import('./RunTrace.vue'));
const loadWorkbench=()=>import('./features/workbench/DualPaneWorkbench.vue');
const DualPaneWorkbench=lazy(loadWorkbench);
const CommunityHub=lazy(()=>import('./features/community/CommunityHub.vue'));
const CreatorSpaceView=lazy(()=>import('./features/community/CreatorSpaceView.vue'));
const CreatorStudioView=lazy(()=>import('./features/creator/CreatorStudioView.vue'));
const CompanionAssistant=lazy(()=>import('./features/assistant/CompanionAssistant.vue'));
const AssistantStudioView=lazy(()=>import('./features/assistant/AssistantStudioView.vue'));
const TraceStudioView=lazy(()=>import('./features/trace/TraceStudioView.vue'));
const MediaPlayer=lazy(()=>import('./MediaPlayer.vue'));
const SpeakerMapPanel=lazy(()=>import('./SpeakerMapPanel.vue'));
import Icon from './Icon.vue';
import VideoCard from './components/VideoCard.vue';
import CardGrid from './components/CardGrid.vue';
import SectionTabs from './components/SectionTabs.vue';
const SettingsDrawer=lazy(()=>import('./components/SettingsDrawer.vue'));
import GlobalSearchBox from './components/GlobalSearchBox.vue';
import NotificationBell from './components/NotificationBell.vue';
import EmptyState from './ui/EmptyState.vue';
import Tag from './ui/Tag.vue';
import Skeleton from './ui/Skeleton.vue';
import TaskOverviewBar from './features/tasks/TaskOverviewBar.vue';
import {createTaskOverviewController} from './features/tasks/useTaskOverview.js';
import DemoBanner from './features/demo/DemoBanner.vue';
import {canSaveProgress} from './lib/playback-keys.js';
import {CHUNK_SESSION_KEY,URL_IMPORTS_SESSION_KEY,WATCH_UNDO_STORAGE_KEY,PRACTICE_DRAFTS_KEY} from './lib/storage-keys.js';
import {formatClock,formatStamp} from './lib/format.js';
import {appHref,createRouter,getBasePrefix,isStaticDemoBuild} from './router.js';
import {takeWatchRead} from './lib/watch-entry.js';
import {createThemeController} from './lib/theme.js';
import {applyReduceMotion,listenStorageSync,read as readPrefs,subscribe as subscribePrefs,update as updatePrefs} from './lib/prefs.js';
import {applySpeakerMap} from './lib/speaker-map.js';
import {RUNNING_SAVE_CONFIRM,transcriptDraftDirty,staleOutlineAfterSave} from './lib/review-readiness.js';
import {HttpError,httpError} from './lib/http-error.js';
import {followTranscriptEvents} from './lib/transcript-stream.js';
import {createStreamLifecycle} from './lib/stream-lifecycle.js';
import {onUnauthorized} from './lib/apiClient.js';

const stamp=ms=>formatStamp(ms,{millis:true});

const {route,query,demo:demoMode,go,setDemo,destroy:destroyRouter}=createRouter();
const traceAttempt=computed(()=>query.value?.attempt||'');
const creatorTab=computed(()=>query.value?.tab||'watch');
const theme=createThemeController();
const resolvedTheme=ref(theme.get().resolved);
const stopThemeSub=theme.subscribe(state=>{resolvedTheme.value=state.resolved;});
function toggleQuickTheme(){
  theme.set(resolvedTheme.value==='dark'?'light':'dark');
}
const prefs=ref(readPrefs());
const settingsOpen=ref(false),settingsTrigger=ref(null);
const userMenuOpen=ref(false);
const accountWrapRef=ref(null);
const quickBarRef=ref(null);
const quickPopover=ref(null); // null | 'favorites' | 'history'
const quickFavItems=ref([]);
const quickHistoryItems=ref([]);
const quickLoading=ref(false);
const communityFeedScope=ref('all'); // 'all' | 'following'
const companionRef=ref(null);
const workbenchRef=ref(null);
const globalSearchInput=ref('');
const communitySearchQuery=ref('');
const workbenchMode=ref('library'); // 'library' | 'dual'
applyReduceMotion(document,prefs.value.forceReducedMotion);
const stopPrefs=subscribePrefs(next=>{prefs.value=next;applyReduceMotion(document,next.forceReducedMotion);});
const stopStorageSync=listenStorageSync();
function savePrefs(partial){updatePrefs(partial);}
function openSettings(){menuOpen.value=false;userMenuOpen.value=false;settingsOpen.value=true;}
function closeSettings(){settingsOpen.value=false;nextTick(()=>settingsTrigger.value?.focus?.());}
function onLocalCleared(count){reviewedIds.value=new Set();notice.value=`已清空 ${count} 项本机数据（仅本机浏览器）`;}
function openTrace(attemptId){if(attemptId)goTraces(attemptId);}
function openDueCards(){
  menuOpen.value=false;userMenuOpen.value=false;
  void go({name:'videos',query:{due:'1'}});
  nextTick(()=>{
    const panel=document.querySelector('[data-learning-cards]');
    panel?.scrollIntoView?.({behavior:'smooth',block:'start'});
  });
}
function toggleMenu(){menuOpen.value=!menuOpen.value;}
function submitGlobalSearch(explicitQuery){
  const q=typeof explicitQuery==='string'?explicitQuery.trim():globalSearchInput.value.trim();
  communitySearchQuery.value=q;
  if(route.value.name!=='community'){
    void go({name:'community',query:q?{q}:{}});
  }
}
function onSearchOpenVideo(v){
  if(!v?.video_id)return;
  openVideoInWorkbench({
    video_id:v.video_id,
    media_kind:v.media_kind,
    title:v.title||v.video_id,
    source_version:Number(v.source_version)||1,
    duration_ms:Number(v.duration_ms)||600_000,
    author_name:v.author_name||'',
    status:'PUBLISHED',
  });
}
function onSearchOpenSegment(seg){
  if(!seg?.video_id)return;
  openVideoInWorkbench({
    video_id:seg.video_id,
    media_kind:seg.media_kind,
    title:seg.video_title||seg.video_id,
    source_version:Number(seg.source_version)||1,
    duration_ms:Number(seg.duration_ms)||Math.max(Number(seg.end_ms)||0,600_000),
    status:'PUBLISHED',
    resume_ms:Number(seg.start_ms)||0,
  });
}
function onSearchOpenInterview(item){
  if(!item?.media_id)return;
  void openMedia(item.media_id);
}
function onNotificationNavigate(targetUrl){
  if(!targetUrl)return;
  if(targetUrl.startsWith('/creator')){void goCreator('watch');return;}
  if(targetUrl.startsWith('/workbench')){void goWorkbench();return;}
  void goHome();
}
function onGlobalDocClick(e){
  if(userMenuOpen.value&&!accountWrapRef.value?.contains?.(e.target)){
    userMenuOpen.value=false;
  }
  if(quickPopover.value&&!quickBarRef.value?.contains?.(e.target)){
    quickPopover.value=null;
  }
}
async function toggleQuickPopover(kind){
  if(quickPopover.value===kind){quickPopover.value=null;return;}
  quickPopover.value=kind;
  userMenuOpen.value=false;
  quickLoading.value=true;
  try{
    if(demoMode.value||!token.value){
      const mod=await import('./features/demo/demoData.js');
      const state=mod.getSharedDemoState();
      if(kind==='favorites'){
        const allDemo=[...(state.longVideos||[]), ...(state.videos||[])];
        const seenFav=new Set();
        quickFavItems.value=allDemo.filter(v=>{
          if(!v?.favorited || seenFav.has(v.video_id)) return false;
          seenFav.add(v.video_id);
          return true;
        });
      }else{
        quickHistoryItems.value=state.history||[];
      }
      return;
    }
    if(kind==='favorites'){
      const res=await api('/community/me/reactions?kind=FAVORITE&limit=12');
      quickFavItems.value=Array.isArray(res?.items)?res.items:[];
    }else{
      const res=await api('/community/history');
      quickHistoryItems.value=Array.isArray(res?.items)?res.items:[];
    }
  }catch{
    if(kind==='favorites')quickFavItems.value=[];
    else quickHistoryItems.value=[];
  }finally{
    quickLoading.value=false;
  }
}
async function deleteQuickHistoryItem(videoId){
  if(!videoId)return;
  if(demoMode.value||!token.value){
    const mod=await import('./features/demo/demoData.js');
    const state=mod.getSharedDemoState();
    state.history=(state.history||[]).filter(i=>i.video_id!==videoId);
    quickHistoryItems.value=state.history;
    return;
  }
  try{
    await api(`/community/history/${encodeURIComponent(videoId)}`,{method:'DELETE'});
    quickHistoryItems.value=quickHistoryItems.value.filter(i=>i.video_id!==videoId);
  }catch{/* ignore */}
}
async function clearQuickHistory(){
  quickHistoryItems.value=[];
  if(demoMode.value||!token.value){
    const mod=await import('./features/demo/demoData.js');
    mod.getSharedDemoState().history=[];
    return;
  }
  try{
    await api('/community/history',{method:'DELETE'});
  }catch{/* ignore */}
}
function openQuickVideo(item){
  quickPopover.value=null;
  if(!item?.video_id)return;
  openVideoInWorkbench({
    ...item,
    source_version:Number(item.source_version)||1,
    duration_ms:Number(item.duration_ms)||600_000,
    resume_ms:Number(item.position_ms)||0,
    status:'PUBLISHED',
  });
}
function onCompanionSeek(ms){
  const target=Math.max(0,Number(ms)||0);
  if(workbenchRef.value?.seekTo){workbenchRef.value.seekTo(target);return;}
  playerRef.value?.seek?.(target);
}
async function onAssistantOpenVideo(payload){
  const session=token.value;
  const isDemo=demoMode.value;
  if(payload?.mediaId){
    if(demoMode.value||!token.value){
      const mod=await import('./features/demo/demoData.js');
      const interview=mod.DEMO_INTERVIEW_SESSION;
      if(interview?.media_id===payload.mediaId){
        workbenchVideo.value={...interview, media_id:interview.media_id, resume_ms:Number(payload.startMs)||0};
        workbenchMode.value='dual';
        await go({name:'workbench',params:{mediaId:payload.mediaId},query:(Number(payload.startMs)||0)>0?{t:String(Math.floor(Number(payload.startMs)/1000))}:{} });
        return;
      }
    }
    await openMedia(payload.mediaId,{mediaId:payload.mediaId});
    if(session===token.value&&selected.value?.media_id===payload.mediaId){
      await nextTick();
      onCompanionSeek(payload.startMs);
    }
    return;
  }
  if(!payload?.videoId){goHome();return;}
  let meta;
  if(demoMode.value||!token.value){
    const mod=await import('./features/demo/demoData.js');
    meta=await mod.findDemoVideo(payload.videoId);
  }else{
    try{meta=await api(`/videos/${encodeURIComponent(payload.videoId)}`);}catch{meta=null;}
  }
  if(session!==token.value||isDemo!==demoMode.value)return;
  if(!meta||meta.video_id!==payload.videoId||
    (payload.sourceVersion!==null&&payload.sourceVersion!==undefined&&Number(meta.source_version)!==Number(payload.sourceVersion))){
    error.value='引用的视频已更换或不可用，请重新查询。';
    return;
  }
  openVideoInWorkbench({
    ...meta,
    video_id:payload.videoId,
    title:meta?.title||payload.title||payload.videoId,
    source_version:Number(meta?.source_version||payload.sourceVersion)||1,
    duration_ms:Number(meta.duration_ms)||0,
    resume_ms:Number(payload.startMs)||0,
    status:'PUBLISHED',
  });
}
const sessionToken=ref(sessionStorage.getItem('pf_token')||'');
const token=computed(()=>demoMode.value?'':sessionToken.value);
const currentUser=ref(null);
const stopUnauthorized=onUnauthorized(()=>{
  if(token.value){clearAccount();void go({name:'login'},{replace:true,demo:false});}
});
provide(canSaveProgress, ownerToken=>Boolean(token.value)&&ownerToken===token.value);
const reviewTarget=ref(null);
const interviewRepracticeContext=ref(null);
const username=ref(''),password=ref(''),displayName=ref(''),inviteCode=ref(''),authMode=ref('login');
const authConfig=ref({registration_mode:'ADMIN_ONLY',invite_required:false,has_admin:false});
const media=ref([]),selected=ref(null),task=ref(null),transcript=ref(null),draft=ref([]);
const versionChoice=ref(''),partialSegments=ref([]),failedIntervals=ref([]);
const error=ref(''),notice=ref(''),busy=ref(false),playerReady=ref(false),deleteConfirmationOpen=ref(false);
const loadingMedia=ref(false),mediaLoaded=ref(false),denied=ref(false),missing=ref(false);
const REVIEW_KEY='pf_reviewed_media';
const libraryQuery=ref(''),libraryFilter=ref('all'),menuOpen=ref(false),reviewedIds=ref(new Set(readReviewed()));
const mediaNext=ref(null);

const taskOverview=createTaskOverviewController({
  getToken:()=>token.value,
  isDemo:()=>demoMode.value,
});

function readReviewed(){
  try{const raw=localStorage.getItem(REVIEW_KEY);const list=raw?JSON.parse(raw):[];return Array.isArray(list)?list:[];}catch{return [];}
}
function markReviewed(mediaId){
  if(!mediaId||reviewedIds.value.has(mediaId))return;
  const next=new Set(reviewedIds.value);next.add(mediaId);reviewedIds.value=next;
  try{localStorage.setItem(REVIEW_KEY,JSON.stringify([...next].slice(-500)));}catch{/* best-effort cache */}
}
const playedMs=ref(0),playerRef=ref(null),reviewRef=ref(null);
const workbenchVideo=ref(null),workbenchContext=ref({title:'',videoId:'',mediaId:'',sourceVersion:1});
const isWorkbench=computed(()=>route.value.name==='workbench'||route.value.name==='watch');
const isWatchRoute=computed(()=>route.value.name==='watch');
const isWorkbenchSession=computed(()=>route.value.name==='workbench'&&Boolean(route.value.params?.mediaId)&&!demoMode.value&&Boolean(token.value));
const isRun=computed(()=>route.value.name==='run');
const isVideos=computed(()=>route.value.name==='videos');
const isCommunity=computed(()=>route.value.name==='community');
const isCreator=computed(()=>route.value.name==='creator');
const isSpace=computed(()=>route.value.name==='space');
const assistantContext=ref(null);
const isAssistant=computed(()=>route.value.name==='assistant');
const isTraces=computed(()=>route.value.name==='traces');
const tracesAttemptParam=computed(()=>route.value.params?.attemptId||query.value?.attempt||'');
const hasAccess=computed(()=>Boolean(token.value)||demoMode.value);
const showDualPaneWorkbench=computed(()=>isWatchRoute.value||(isWorkbench.value&&!isWorkbenchSession.value&&(demoMode.value||workbenchMode.value==='dual'||Boolean(workbenchVideo.value))));
const companionTitle=computed(()=>isWorkbenchSession.value?selected.value?.filename||'':isWorkbench.value?workbenchContext.value.title:'');
const companionVideoId=computed(()=>isWorkbench.value&&!isWorkbenchSession.value?workbenchContext.value.videoId:'');
const companionMediaId=computed(()=>isWorkbenchSession.value?(selected.value?.media_id||''):(isWorkbench.value?(workbenchContext.value.mediaId||''):''));
const companionSourceVersion=computed(()=>companionVideoId.value?workbenchContext.value.sourceVersion:1);
const deleteCancelsTask=computed(()=>['QUEUED','RUNNING'].includes(task.value?.status)||reviewActive.value);
const reviewActive=ref(false),outlineBinding=ref(null),transcriptSaveStatus=ref(null);
const transcriptDirty=computed(()=>!!transcript.value&&transcriptDraftDirty(draft.value,transcript.value.segments));
watch(transcriptDirty,dirty=>{if(dirty&&transcriptSaveStatus.value?.tone==='ok')transcriptSaveStatus.value=null;});
let transcriptRead=0,mediaSelection=0;
let poll=null,pollAbort=null,pollGeneration=0,pollSchedule=null,streamAbort=null,streamEpoch=0,pendingRoute=null;
const taskPollLifecycle=createStreamLifecycle({
  channelName:'pitayaflow-transcript-poll',
  onAbort:()=>{pollAbort?.abort();pollAbort=null;if(poll){clearTimeout(poll);poll=null;}},
  onConnect:()=>{pollSchedule?.();},
});
const playback=computed(()=>selected.value&&playerReady.value?`/api/v1/media/${selected.value.media_id}/play`:null);
const userInitial=computed(()=>{
  const raw=String(currentUser.value?.username||username.value||'').trim();
  return raw?[...raw][0].toUpperCase():'U';
});

const libraryTabs=computed(()=>[
  {value:'all',label:'全部',count:media.value.length},
  {value:'pending',label:'未看转写',count:media.value.filter(item=>!reviewedIds.value.has(item.media_id)).length},
  {value:'done',label:'已看转写',count:media.value.filter(item=>reviewedIds.value.has(item.media_id)).length},
]);
const filteredMedia=computed(()=>{
  const q=libraryQuery.value.trim().toLowerCase();
  return media.value.filter(item=>{
    if(libraryFilter.value==='pending'&&reviewedIds.value.has(item.media_id))return false;
    if(libraryFilter.value==='done'&&!reviewedIds.value.has(item.media_id))return false;
    return !q||String(item.filename||'').toLowerCase().includes(q);
  });
});

function tellWorker(){navigator.serviceWorker?.controller?.postMessage({type:'PF_TOKEN',token:token.value});}
function answerWorker(event){if(event.data?.type==='PF_TOKEN_REQUEST')event.ports?.[0]?.postMessage({token:token.value});}
const playerIssue=ref('');
let deferredPlayerRegistration=false;
function connectPlayer(){
  void setupPlayer().catch(()=>{playerIssue.value='浏览器未能启用受控播放，请在安全连接中重试。';});
}
async function setupPlayer(){
  if(isStaticDemoBuild())return;
  if(!('serviceWorker'in navigator)){playerIssue.value='浏览器不支持受控回听';return;}
  navigator.serviceWorker.addEventListener('message',answerWorker);
  // A fresh public deep link needs no token relay. Keep answering an existing
  // controller (or one claimed by a different tab), and register on sign-in.
  deferredPlayerRegistration=isWatchRoute.value&&!token.value&&!navigator.serviceWorker.controller;
  if(deferredPlayerRegistration)return;
  const base=getBasePrefix();
  await navigator.serviceWorker.register(`${base}/media-auth-sw.js`,{scope:`${base}/`});
  await navigator.serviceWorker.ready;
  if(!navigator.serviceWorker.controller){await new Promise(resolve=>{navigator.serviceWorker.addEventListener('controllerchange',resolve,{once:true});setTimeout(resolve,3000);});}
  tellWorker();playerReady.value=!!navigator.serviceWorker.controller;
}
let workspace=new AbortController();
async function request(path,options={},signal=workspace.signal){
  if(demoMode.value)throw new Error('体验模式仅使用合成数据');
  const headers=new Headers(options.headers||{});if(token.value)headers.set('Authorization',`Bearer ${token.value}`);
  const response=await fetch(`/api/v1${path}`,{...options,headers,signal,cache:'no-store'});
  return checked(response,signal);
}
async function checked(response,signal){
  signal.throwIfAborted();
  if(!response.ok){
    const failure=await httpError(response);
    signal.throwIfAborted();
    throw failure;
  }
  return response;
}
async function api(path,options={}){
  const {signal}=workspace;
  const {signal:requestSignal,...requestOptions}=options;
  const activeSignal=requestSignal||signal;
  const response=await request(path,requestOptions,activeSignal);
  const data=response.status===204?null:await response.json();
  activeSignal.throwIfAborted();
  return data;
}
async function apiPage(path){
  const {signal}=workspace;
  const response=await request(path,{},signal);
  const header=name=>response.headers?.get?.(name)??null;
  const next=header('X-Has-More')==='true'&&header('X-Next-Before-Created-At')&&header('X-Next-Before-Id')
    ?{createdAt:header('X-Next-Before-Created-At'),id:header('X-Next-Before-Id')}:null;
  const items=await response.json();
  signal.throwIfAborted();
  return {items,next};
}
function handleFailure(failure){
  if(failure?.name==='AbortError')return true;
  if(failure instanceof HttpError&&(failure.status===401||failure.status===403)){
    denied.value=true;
    if(failure.status===401){
      clearAccount();denied.value=true;
      if(isWatchRoute.value)void go({name:'login'},{replace:true,demo:false});
      else if(route.value.name==='login')error.value='登录失败，请检查用户名与密码。';
    }
    return true;
  }
  error.value=String(failure?.message||failure);
  return false;
}
async function run(work){
  error.value='';notice.value='';busy.value=true;
  try{await work();}
  catch(failure){handleFailure(failure);}
  finally{busy.value=false;}
}
async function loadCurrentUser(){
  if(!token.value||demoMode.value){currentUser.value=null;return;}
  try{currentUser.value=await api('/auth/me');}catch{currentUser.value=null;}
}
async function openMedia(item,target=null){
  if(demoMode.value){workbenchMode.value='dual';void go({name:'workbench'});return;}
  reviewTarget.value=target;
  workbenchVideo.value=null;
  workbenchMode.value='library';
  const mediaId=typeof item==='string'?item:item?.media_id||target?.mediaId;
  if(!mediaId)return;
  let resolved=item&&typeof item==='object'&&item.filename?item:media.value.find(entry=>entry.media_id===mediaId);
  if(!resolved){
    try{resolved=await api(`/media/${encodeURIComponent(mediaId)}`);}
    catch(failure){
      if(failure?.status===404){missing.value=true;await go({name:'workbench',params:{mediaId}});return;}
      handleFailure(failure);return;
    }
  }
  try{await selectMedia(resolved);}catch(failure){handleFailure(failure);}
}
function openCourseFromGap(item){
  interviewRepracticeContext.value=item?.interviewContext?.mediaId?{...item.interviewContext}:null;
  if(!item?.video_id){goView('community');return;}
  if(token.value && (!item.media_kind || !Number(item.duration_ms))){
    // Gap recommendations may only carry a segment. Resolve the published source and its current medium.
    return onAssistantOpenVideo({videoId:item.video_id,sourceVersion:item.source_version,startMs:item.start_ms});
  }
  openVideoInWorkbench({
    video_id:item.video_id,
    media_kind:item.media_kind,
    title:item.video_title||item.video_id,
    source_version:Number(item.source_version)||1,
    duration_ms:Number(item.duration_ms)||Math.max(Number(item.end_ms)||0,600_000),
    status:'PUBLISHED',
    resume_ms:Number(item.start_ms)||0,
  });
}
function returnToInterviewFromCourse(ctx){
  const target=ctx||interviewRepracticeContext.value;
  interviewRepracticeContext.value=null;
  if(!target?.mediaId)return;
  if(demoMode.value||!token.value){
    workbenchVideo.value={media_id:target.mediaId,focus_question_id:target.questionId||''};
    workbenchMode.value='dual';
    void go({name:'workbench'});
    return;
  }
  void openMedia(target.mediaId,{mediaId:target.mediaId,questionId:target.questionId||null,allowPracticeStale:true});
}
function openInterviewFromLearningCard(card){
  const mediaId=card?.interview_media_id;
  if(!mediaId)return;
  void openMedia(mediaId,{mediaId,questionId:card.interview_question_id||null});
}
function goView(name,extra={}){
  menuOpen.value=false;userMenuOpen.value=false;quickPopover.value=null;
  if(name==='workbench'&&!extra.params?.mediaId&&!workbenchVideo.value){
    selected.value=null;
  }
  void go({name,...extra});
}
function goHome(){communityFeedScope.value='all';goView('community');}
function goFollowing(){communityFeedScope.value='following';goView('community');}
function goWorkbench(){
  workbenchVideo.value=null;
  workbenchMode.value=demoMode.value?'dual':'library';
  goView('workbench');
}
function goVideos(){goView('videos');}
function goCreator(tab='watch'){goView('creator',{query:{tab}});}
function goAssistant(context){
  if(context&&typeof context==='object'&&(context.videoId||context.mediaId)){
    assistantContext.value={
      videoId:context.videoId||'',
      mediaId:context.videoId?'':(context.mediaId||''),
      sourceVersion:context.videoId?(context.sourceVersion??null):null,
      playbackMs:Number.isFinite(Number(context.playbackMs))?Math.max(0,Math.round(Number(context.playbackMs))):0,
      title:context.title||'',
    };
  }else{
    assistantContext.value=null;
  }
  goView('assistant');
}
function onWorkbenchAssistant(prompt,context){
  if(prompt==='__FULL__')goAssistant(context);
  else if(!String(prompt||'').startsWith('__DOCKED__:'))companionRef.value?.openDrawer?.(prompt);
}
watch([isAssistant,token],([active,session],[,previous])=>{
  if(!active||session!==previous)assistantContext.value=null;
});
function goTraces(attemptId=''){
  const query = demoMode.value ? {demo:'1'} : undefined;
  if(attemptId)goView('traces',{params:{attemptId:String(attemptId)}, ...(query?{query}:{})});
  else goView('traces', query?{query}:{});
}
function openSpace(userId){
  if(!userId)return;
  menuOpen.value=false;userMenuOpen.value=false;
  void go({name:'space',params:{userId:String(userId)}});
}
function openVideoInWorkbench(video){
  workbenchVideo.value=video?{...video}:null;
  workbenchMode.value='dual';
  if(video){
    workbenchContext.value={
      title:video.title||'',
      videoId:video.video_id||'',
      mediaId:'',
      sourceVersion:Number(video.source_version)||1,
    };
    const tSec=Math.round(Number(video.resume_ms)||0)/1000;
    goView('watch',{params:{videoId:video.video_id},query:tSec>0?{t:String(tSec)}:{}});
    return;
  }
  goView('workbench');
}
function onWorkbenchContext(ctx){
  if(!ctx)return;
  workbenchContext.value={
    title:ctx.title||'',
    videoId:ctx.videoId||'',
    mediaId:ctx.mediaId||'',
    sourceVersion:Number(ctx.sourceVersion)||1,
  };
}
function enterDemo(){
  menuOpen.value=false;userMenuOpen.value=false;
  denied.value=false;missing.value=false;error.value='';
  setDemo(true,{name:'community',params:{}});
}
function exitDemo(){
  clearDemoPosts();
  clearLiveDemoTraces();
  getLoadedDemoModule()?.resetSharedDemoState?.();
  menuOpen.value=false;userMenuOpen.value=false;
  if(sessionToken.value){
    setDemo(false,{name:'workbench',params:{}});
  }else{
    media.value=[];mediaLoaded.value=false;
    setDemo(false,{name:'login',params:{}});
  }
}
function openBackgroundTask(taskItem){
  if(!taskItem)return;
  if(taskItem.operation==='LINK_IMPORT'){
    workbenchMode.value='dual';
    goView('workbench');
    return;
  }
  if(taskItem.subject_kind==='PUBLIC_VIDEO'){
    goView(demoMode.value?'community':'videos');
    return;
  }
  if(taskItem.target_id&&token.value){
    if(taskItem.operation==='TRANSCRIBE'&&selected.value?.media_id===taskItem.target_id&&
        ['QUEUED','RUNNING'].includes(taskItem.status)) {
      void restoreTranscription(taskItem.task_id,taskItem.target_id,mediaSelection).catch(handleFailure);
    }
    void go({name:'workbench',params:{mediaId:taskItem.target_id}});
    return;
  }
  goWorkbench();
}
function clearLibraryFilters(){libraryQuery.value='';libraryFilter.value='all';}
async function loadAuthConfig(){
  if(demoMode.value)return;
  try{const response=await fetch('/api/v1/auth/config',{cache:'no-store'});if(response.ok){const value=await response.json();authConfig.value={...authConfig.value,...value};}}
  catch{/* Older servers keep login-only form */}
}
async function login(){await run(async()=>{
  const registering=authMode.value==='register';
  const response=await api(registering?'/auth/register':'/login',{method:'POST',headers:{'Content-Type':'application/json'},body:JSON.stringify(registering
    ? {username:username.value,password:password.value,display_name:displayName.value||undefined,invite_code:inviteCode.value||undefined}
    : {username:username.value,password:password.value})});
  sessionToken.value=response.token;sessionStorage.setItem('pf_token',token.value);password.value='';tellWorker();denied.value=false;
  await Promise.all([loadMedia(),loadCurrentUser()]);
  const target=pendingRoute;pendingRoute=null;
  await go(target||{name:'workbench'},{replace:true,demo:false});
});}
function stopStream(){streamEpoch++;streamAbort?.abort();streamAbort=null;}
function stopTaskPoll(){
  pollGeneration++;
  pollSchedule=null;
  pollAbort?.abort();
  pollAbort=null;
  if(poll){clearTimeout(poll);clearInterval(poll);poll=null;}
  taskPollLifecycle.stop();
}
function clearAccount(){
  stopTaskPoll();stopStream();sessionToken.value='';currentUser.value=null;
  sessionStorage.removeItem('pf_token');sessionStorage.removeItem('pf_media');sessionStorage.removeItem('pf_task');
  sessionStorage.removeItem(CHUNK_SESSION_KEY);sessionStorage.removeItem(URL_IMPORTS_SESSION_KEY);
  sessionStorage.removeItem(WATCH_UNDO_STORAGE_KEY);sessionStorage.removeItem(PRACTICE_DRAFTS_KEY);
  tellWorker();
  selected.value=null;workbenchVideo.value=null;workbenchContext.value={title:'',videoId:'',mediaId:'',sourceVersion:1};
  task.value=null;transcript.value=null;media.value=[];mediaLoaded.value=false;
  taskOverview.tasks.value=[];taskOverview.activeCount.value=0;
  partialSegments.value=[];failedIntervals.value=[];deleteConfirmationOpen.value=false;denied.value=false;missing.value=false;
  pendingRoute=null;userMenuOpen.value=false;
  clearLibraryFilters();mediaNext.value=null;draft.value=[];versionChoice.value='';
  transcriptSaveStatus.value=null;outlineBinding.value=null;reviewActive.value=false;
  username.value='';password.value='';displayName.value='';inviteCode.value='';authMode.value='login';
}
function logout(){
  if(token.value){try{void fetch('/api/v1/auth/logout',{method:'POST',headers:{Authorization:'Bearer '+token.value},keepalive:true});}catch{/* best effort */}}
  clearAccount();
  void go({name:'login'},{replace:true,demo:false});
  void loadAuthConfig();
}
async function loadMedia(){
  if(demoMode.value)return;
  const {signal}=workspace;
  loadingMedia.value=true;
  try{const page=await apiPage('/media');media.value=page.items;mediaNext.value=page.next;mediaLoaded.value=true;}
  finally{if(!signal.aborted)loadingMedia.value=false;}
}
async function onImported(event){
  if(!token.value)return;
  void taskOverview.refresh({silent:true});
  if(event.kind==='chunk'&&event.session?.media_id){
    await run(loadMedia);
    if(!demoMode.value&&!error.value)notice.value='已加入私有媒体库，可在工作台场次列表中选择本次上传。';
  }
}
async function loadMoreMedia(){await run(async()=>{
  const cursor=mediaNext.value;if(!cursor)return;
  const page=await apiPage(`/media?beforeCreatedAt=${encodeURIComponent(cursor.createdAt)}&beforeId=${encodeURIComponent(cursor.id)}`);
  const seen=new Set(media.value.map(item=>item.media_id));
  media.value=[...media.value,...page.items.filter(item=>!seen.has(item.media_id))];mediaNext.value=page.next;
});}
async function upload(event){
  const file=event.target.files?.[0];if(!file)return;
  await run(async()=>{
    const body=new FormData();body.append('file',file);
    const created=await api('/media',{method:'POST',body});await loadMedia();await selectMedia(created);
    notice.value='私有媒体已上传；转写需由实例管理员配置 ASR。';event.target.value='';
  });
}
async function selectMedia(item,options={}){
  const selection=++mediaSelection;
  transcriptRead++;
  const previous=sessionStorage.getItem('pf_media');
  if(previous!==item.media_id)sessionStorage.removeItem('pf_task');
  stopTaskPoll();stopStream();partialSegments.value=[];failedIntervals.value=[];
  selected.value=item;deleteConfirmationOpen.value=false;missing.value=false;denied.value=false;
  sessionStorage.setItem('pf_media',item.media_id);
  task.value=null;transcript.value=null;draft.value=[];playedMs.value=0;
  await nextTick();
  if(selection!==mediaSelection)return;
  playerRef.value?.pause();
  if(options.navigate!==false&&route.value.params?.mediaId!==item.media_id){
    await go({name:'workbench',params:{mediaId:item.media_id}},{replace:options.replace===true});
  }
  try{await loadTranscript();}catch(failure){if(failure?.status!==404)throw failure;}
  if(selection!==mediaSelection)return;
  const active=taskOverview.tasks.value.find(entry=>entry.operation==='TRANSCRIBE'&&entry.target_id===item.media_id&&
    ['QUEUED','RUNNING'].includes(entry.status));
  const taskId=active?.task_id||sessionStorage.getItem('pf_task');
  if(taskId)await restoreTranscription(taskId,item.media_id,selection);
}
async function restoreTranscription(taskId,mediaId,selection){
  try{
    const restored=await api(`/jobs/${encodeURIComponent(taskId)}`);
    if(selection!==mediaSelection||restored.task_id!==taskId||
        (restored.media_id&&restored.media_id!==mediaId))return;
    task.value=restored;
    sessionStorage.setItem('pf_task',taskId);
    if(['QUEUED','RUNNING'].includes(restored.status)){beginPoll();beginStream(taskId,mediaId);}
  }catch(failure){
    if(selection!==mediaSelection||failure.name==='AbortError')return;
    if(failure.status!==404)throw failure;
    sessionStorage.removeItem('pf_task');
  }
}
async function loadTranscript(version){
  if(!selected.value)return;
  const mediaId=selected.value.media_id;
  const requestId=++transcriptRead;
  const suffix=typeof version==='number'?`?revision=${version}`:'';
  const loaded=await api(`/media/${mediaId}/transcript${suffix}`);
  if(requestId!==transcriptRead||selected.value?.media_id!==mediaId)return;
  transcript.value=loaded;
  versionChoice.value=String(transcript.value.revision);
  draft.value=transcript.value.segments.map(segment=>({...segment}));
  transcriptSaveStatus.value=null;
  markReviewed(mediaId);
}
async function chooseVersion(){
  const version=Number(versionChoice.value);
  if(!Number.isSafeInteger(version)||version<1){error.value='修订号必须是正整数';return;}
  await run(()=>loadTranscript(version));
}
async function startTranscript(){
  if(!selected.value)return;
  await run(async()=>{
    const mediaId=selected.value.media_id;
    const accepted=await api(`/media/${mediaId}/transcript`,{method:'POST',headers:{'Idempotency-Key':crypto.randomUUID()}});
    if(selected.value?.media_id!==mediaId)return;
    task.value=accepted;sessionStorage.setItem('pf_task',task.value.task_id);
    partialSegments.value=[];failedIntervals.value=[];
    beginPoll();beginStream(task.value.task_id,mediaId);
    notice.value='转写任务已受理；句段事件可断线续读。';
  });
}
function beginStream(id,mediaId){
  stopStream();const epoch=streamEpoch;
  void followTranscriptEvents({
    isCurrent:()=>epoch===streamEpoch&&!!token.value&&selected.value?.media_id===mediaId,
    open:cursor=>{const controller=new AbortController();streamAbort=controller;
      return fetch(`/api/v1/media/${mediaId}/transcript/jobs/${id}/events?after=${cursor}`,
        {headers:{Authorization:`Bearer ${token.value}`,Accept:'text/event-stream'},signal:controller.signal,cache:'no-store'});},
    onEvent:event=>{
      if(event.kind==='partial_segment'&&event.payload&&!partialSegments.value.some(item=>item.id===event.payload.id))partialSegments.value.push(event.payload);
      if(event.kind==='failed_interval')failedIntervals.value.push(event.payload?.code||'FAILED');
    },
    onError:failure=>{error.value=String(failure.message||failure);},
    onUnauthorized:failure=>{stopStream();handleFailure(failure);},
  });
}
function beginPoll(){
  stopTaskPoll();
  if(!task.value)return;
  const id=task.value.task_id,mediaId=selected.value?.media_id;
  const selection=mediaSelection;
  const generation=pollGeneration;
  const isCurrent=()=>generation===pollGeneration&&task.value?.task_id===id&&selected.value?.media_id===mediaId;
  const schedule=()=>{
    if(!isCurrent()||!taskPollLifecycle.state.visible||!taskPollLifecycle.state.online)return;
    const delay=Math.max(3000,Number(taskOverview.recommendedPollMs.value)||15000);
    poll=setTimeout(()=>{poll=null;void check();},delay);
  };
  const check=async()=>{try{
    if(!isCurrent()||!taskPollLifecycle.state.visible||!taskPollLifecycle.state.online)return;
    const controller=new AbortController();pollAbort=controller;
    const latest=await api(`/jobs/${id}`,{signal:controller.signal});
    if(!isCurrent()||selection!==mediaSelection)return;
    task.value=latest;
    if(['SUCCEEDED','FAILED','CANCELLED'].includes(task.value.status)){
      stopTaskPoll();
      if(task.value.status==='SUCCEEDED')await loadTranscript();
      return;
    }
  }catch(failure){if(failure?.name!=='AbortError'&&isCurrent())handleFailure(failure);}finally{pollAbort=null;}
    if(isCurrent())schedule();
  };
  pollSchedule=()=>{if(isCurrent()){if(poll){clearTimeout(poll);poll=null;}void check();}};
  taskPollLifecycle.start();
}
async function cancel(){if(!task.value)return;await run(async()=>{task.value=await api(`/jobs/${task.value.task_id}/cancel`,{method:'POST'});stopStream();partialSegments.value=[];});}
async function deleteSelectedMedia(){
  if(!selected.value)return;
  const mediaId=selected.value.media_id;
  await run(async()=>{
    await api(`/media/${mediaId}`,{method:'DELETE'});
    if(selected.value?.media_id!==mediaId)return;
    stopTaskPoll();stopStream();
    playerRef.value?.pause();
    sessionStorage.removeItem('pf_media');sessionStorage.removeItem('pf_task');
    selected.value=null;task.value=null;transcript.value=null;draft.value=[];versionChoice.value='';deleteConfirmationOpen.value=false;
    partialSegments.value=[];failedIntervals.value=[];playedMs.value=0;
    await loadMedia();await go({name:'workbench'},{replace:true});
    notice.value='私有媒体及关联历史正文已删除。';
  });
}
async function save(){
  if(!transcript.value||!selected.value)return;
  if(reviewActive.value&&!window.confirm(RUNNING_SAVE_CONFIRM))return;
  transcriptSaveStatus.value=null;
  let savedText='';
  await run(async()=>{
    if(transcript.value.revision!==transcript.value.current_revision)throw new Error('历史修订只读；先查看最新版本。');
    const mediaId=selected.value.media_id;
    const binding=outlineBinding.value;
    const saved=await api(`/media/${mediaId}/transcript`,{method:'PUT',headers:{'Content-Type':'application/json'},body:JSON.stringify({expectedRevision:transcript.value.revision,segments:draft.value})});
    if(selected.value?.media_id!==mediaId)return;
    transcriptRead++;
    transcript.value=saved;versionChoice.value=String(transcript.value.revision);
    draft.value=transcript.value.segments.map(segment=>({...segment}));
    savedText=`转写修订 ${transcript.value.revision} 已保存。${staleOutlineAfterSave(binding,transcript.value.current_revision)}`;
    notice.value=savedText;
    transcriptSaveStatus.value={tone:'ok',text:savedText};
  });
  if(!savedText&&error.value)transcriptSaveStatus.value={tone:'error',text:error.value};
}
function seek(item){if(!item)return;playerRef.value?.seek(Number(item.startMs)||0);}
function applySpeakers(map){draft.value=applySpeakerMap(draft.value,map);error.value='';notice.value='已按说话人更新草稿角色，尚未保存；核对后点“保存为新修订”。';}
async function exportText(){
  if(!selected.value)return;
  await run(async()=>{
    const {signal}=workspace;
    const revision=transcript.value.revision;
    const response=await request(`/media/${selected.value.media_id}/transcript/export?revision=${revision}`,{},signal);
    const blob=await response.blob();
    signal.throwIfAborted();
    const url=URL.createObjectURL(blob),link=document.createElement('a');
    link.href=url;link.download=`transcript-r${revision}.txt`;link.click();setTimeout(()=>URL.revokeObjectURL(url),1000);
  });
}
function isTypingTarget(target){const tag=target?.tagName;return tag==='INPUT'||tag==='TEXTAREA'||tag==='SELECT'||target?.isContentEditable===true;}
async function onKeydown(event){
  if(demoMode.value||event.defaultPrevented||event.isComposing)return;
  const meta=event.ctrlKey||event.metaKey;
  if(meta&&!event.altKey&&String(event.key).toLowerCase()==='s'){
    if(!isWorkbenchSession.value||!transcript.value)return;
    event.preventDefault();await save();return;
  }
  if(isTypingTarget(event.target))return;
  if(event.code==='Space'||event.key===' '){
    if(!isWorkbenchSession.value)return;
    event.preventDefault();playerRef.value?.toggle();return;
  }
  if(event.altKey&&(event.key==='ArrowDown'||event.key==='ArrowUp')){
    if(!isWorkbenchSession.value)return;
    event.preventDefault();reviewRef.value?.moveQuestion(event.key==='ArrowDown'?1:-1);
  }
}
const watchIssue=ref('');
const watchRetryable=ref(false);
let routeRead=0;
let watchController=null;
function cancelWatchRead(){
  watchController?.abort();
  watchController=null;
}
async function readWatchDetail(id){
  const initial=takeWatchRead(token.value?null:id);
  watchController=initial?.controller||new AbortController();
  const {signal}=watchController;
  if(!initial)return api((token.value?'/videos/':'/public/videos/')+encodeURIComponent(id),{signal});
  const {response,error}=await initial.result;
  if(error)throw error;
  return (await checked(response,signal)).json();
}
async function syncRoute(target=route.value){
  cancelWatchRead();
  const generation=++routeRead;
  watchIssue.value='';
  watchRetryable.value=false;
  if(!['watch','workbench'].includes(target.name)){
    playedMs.value=0;
  }
  if(target.name==='community'&&query.value?.q!==undefined){
    globalSearchInput.value=query.value.q;
    communitySearchQuery.value=query.value.q;
  }
  if(target.name==='watch'&&target.params?.videoId){
    const vid=target.params.videoId;
    const tSec=Number(query.value?.t);
    const resumeMs=Number.isFinite(tSec)&&tSec>0?Math.round(tSec*1000):0;
    if(workbenchVideo.value?.video_id!==vid){
      workbenchVideo.value=null;
      const current=()=>routeRead===generation&&route.value.params?.videoId===vid;
      try {
        const detail=demoMode.value
          ?import('./features/demo/demoData.js').then(mod=>mod.findDemoVideo(vid))
          :readWatchDetail(vid);
        // Warm only the UI chunk. The versioned media URL still requires a successful detail read.
        void loadWorkbench().catch(()=>{ /* lazyPanel owns the visible error and reload action. */ });
        const loaded=await detail;
        if(!current())return;
        if(loaded?.video_id===vid){
          workbenchVideo.value={...loaded,resume_ms:resumeMs};
          workbenchMode.value='dual';
        }else{
          watchIssue.value='找不到这条视频，或作品已停止公开。';
        }
      }catch(failure){
        if(!current())return;
        if(failure?.status===401&&token.value){handleFailure(failure);return;}
        watchRetryable.value=failure?.status!==404;
        watchIssue.value=watchRetryable.value?'视频加载失败，请重试。':'找不到这条视频，或作品已停止公开。';
      }
    }else if(query.value?.t!==undefined){
      workbenchVideo.value={...workbenchVideo.value,resume_ms:resumeMs};
      void nextTick(()=>workbenchRef.value?.seekTo?.(resumeMs));
    }
  }
  if(demoMode.value){
    if(!['community','workbench','watch','creator','space','assistant','traces'].includes(target.name)){
      await go({name:'community'},{replace:true});
    }
    return;
  }
  // 发现广场、课程播放与 UP主个人空间支持未登录匿名浏览；私有工作台、创作中心、个人助手与追踪台需登录。
  if(!token.value){
    if(['community','space','login','watch'].includes(target.name)){
      if(target.name==='login')void loadAuthConfig();
      return;
    }
    pendingRoute={name:target.name,params:{...(target.params||{})},query:{...(query.value||{})}};
    await go({name:'login'},{replace:true});
    void loadAuthConfig();
    return;
  }
  if(target.name==='login'){await go({name:'workbench'},{replace:true});return;}
  denied.value=false;missing.value=false;
  if(['community','videos','run','creator','space','assistant','traces','watch'].includes(target.name)){return;}
  if(target.name==='workbench'){
    if(!mediaLoaded.value)await loadMedia();
    if(target.params?.mediaId){
      let item=media.value.find(entry=>entry.media_id===target.params.mediaId);
      if(!item&&mediaNext.value){
        try{item=await api(`/media/${encodeURIComponent(target.params.mediaId)}`);}
        catch(failure){if(failure?.status!==404){handleFailure(failure);return;}}
      }
      if(!item){
        missing.value=true;selected.value=null;task.value=null;transcript.value=null;draft.value=[];playedMs.value=0;return;
      }
      if(selected.value?.media_id!==item.media_id){
        try{await selectMedia(item,{navigate:false});}
        catch(failure){handleFailure(failure);}
      }
    }
  }
}
watch([demoMode,sessionToken],()=>{
  cancelWatchRead();
  routeRead++;
  workspace.abort();
  mediaSelection++;transcriptRead++;
  workspace=new AbortController();
  loadingMedia.value=false;busy.value=false;
  stopTaskPoll();stopStream();
  reviewTarget.value=null;
  interviewRepracticeContext.value=null;
  workbenchVideo.value=null;
  workbenchContext.value={title:'',videoId:'',mediaId:'',sourceVersion:1};
  playedMs.value=0;
  error.value='';notice.value='';missing.value=false;settingsOpen.value=false;userMenuOpen.value=false;
  taskOverview.reset();
  if(deferredPlayerRegistration&&token.value)connectPlayer();
  tellWorker();
  if(demoMode.value||token.value)void taskOverview.refresh({silent:true});
},{flush:'sync'});
watch(()=>route.value,target=>{void syncRoute(target).catch(handleFailure);});
onMounted(async()=>{
  window.addEventListener('keydown',onKeydown);
  document.addEventListener('click',onGlobalDocClick);
  connectPlayer();
  taskOverview.start({immediate:demoMode.value||Boolean(token.value)});
  const {signal}=workspace;
  // Direct watch links do not depend on login form settings or private library data.
  // syncRoute checks the route generation and account again before publishing the result.
  if(!isWatchRoute.value||demoMode.value)takeWatchRead(null);
  const directWatch=isWatchRoute.value?syncRoute().catch(handleFailure):null;
  if(!token.value&&!directWatch)await loadAuthConfig();
  if(token.value)await run(async()=>{await Promise.all([loadMedia(),loadCurrentUser()]);});
  if(directWatch)await directWatch;
  else if(!signal.aborted)await syncRoute().catch(handleFailure);
});
onErrorCaptured((err)=>{
  if(!demoMode.value&&!error.value){error.value=err?.message?'视图渲染异常：'+String(err.message).slice(0,120):'视图渲染异常，请刷新重试。';}
  return false;
});
onBeforeUnmount(()=>{
  stopUnauthorized();
  routeRead++;
  cancelWatchRead();
  workspace.abort();
  window.removeEventListener('keydown',onKeydown);
  document.removeEventListener('click',onGlobalDocClick);
  stopPrefs();stopStorageSync();stopThemeSub();theme.destroy();taskOverview.stop();
  stopTaskPoll();
  taskPollLifecycle.destroy();
  stopStream();
  navigator.serviceWorker?.removeEventListener('message',answerWorker);
  destroyRouter();
});
</script>

<template>
  <main class="shell" :class="{'is-session':isWorkbenchSession, 'is-watch':isWatchRoute}">
    <!-- 双强调影院式三区吸顶导航栏：左(品牌+4主导航) · 中(胶囊全局搜索) · 右(任务+头像菜单+投稿按钮) -->
    <header class="topbar pf-ui-header">
      <div class="pf-ui-header__left">
        <a class="brand" :href="appHref('/')" aria-label="PitayaFlow 发现首页" @click.prevent="goHome">
          <span class="pf-ui-logo-mark" aria-hidden="true">
            <svg viewBox="0 0 28 28" width="24" height="24" fill="none">
              <rect x="3" y="7" width="22" height="16" rx="4.5" stroke="currentColor" stroke-width="2.2" />
              <path d="M9.5 3.8 L12.5 7 M18.5 3.8 L15.5 7" stroke="currentColor" stroke-width="2" stroke-linecap="round" />
              <polygon points="12,11.5 18.2,15 12,18.5" fill="currentColor" />
            </svg>
          </span>
          <span class="brand-copy"><strong>PitayaFlow</strong></span>
        </a>

        <nav class="topnav pf-ui-nav" :class="{'is-open':menuOpen}" aria-label="主导航">
          <a class="nav-link" :class="{active:isCommunity||isSpace}" :href="appHref('/')" @click.prevent="goHome">发现</a>
          <a class="nav-link" :class="{active:isWorkbench}" :href="appHref('/workbench')" @click.prevent="goWorkbench">工作台</a>
          <a v-if="!demoMode" class="nav-link" :class="{active:isVideos}" :href="appHref('/videos')" title="音视频投稿与学习" @click.prevent="goVideos">投稿</a>
          <a class="nav-link" :class="{active:isCreator}" :href="appHref('/creator')" @click.prevent="goCreator('watch')">创作中心</a>
          <a v-if="hasAccess" class="nav-link pf-ui-mobile-only-nav" :class="{active:isAssistant}" :href="appHref('/assistant')" @click.prevent="goAssistant">个人助手</a>
          <a v-if="hasAccess" class="nav-link pf-ui-mobile-only-nav" :class="{active:isTraces}" :href="appHref('/traces')" @click.prevent="goTraces('')">运行追踪</a>
          <a v-if="hasAccess" class="nav-link pf-ui-mobile-only-nav" href="#settings" @click.prevent="openSettings">外观与模型设置</a>
        </nav>
      </div>

      <GlobalSearchBox
        v-model="globalSearchInput"
        :token="token"
        :demo-mode="demoMode"
        @submit="submitGlobalSearch"
        @open-video="onSearchOpenVideo"
        @open-segment="onSearchOpenSegment"
        @open-interview="onSearchOpenInterview"
      />

      <div class="topbar-right pf-ui-header__right">
        <!-- 现代视频社区经典图标在上+文字在下快捷栏（动态 / 收藏弹层 / 历史弹层 / 追踪） -->
        <div v-if="hasAccess" ref="quickBarRef" class="pf-ui-quick-links" aria-label="快捷入口">
          <button
            type="button"
            class="pf-ui-quick-item"
            :class="{ 'is-active': isCommunity && communityFeedScope === 'following' }"
            data-quick-following
            @click="goFollowing"
          >
            <Icon name="compass" :size="16" /><span>动态</span>
          </button>

          <div class="pf-ui-quick-anchor">
            <button
              type="button"
              class="pf-ui-quick-item"
              :class="{ 'is-active': quickPopover === 'favorites' }"
              :aria-expanded="quickPopover === 'favorites' ? 'true' : 'false'"
              data-quick-favorites
              @click="toggleQuickPopover('favorites')"
            >
              <Icon name="bookmark" :size="16" /><span>收藏</span>
            </button>
            <div v-if="quickPopover === 'favorites'" class="pf-ui-quick-popover" role="dialog" aria-label="我的收藏" data-quick-favorites-popover>
              <header class="pf-ui-quick-popover__head">
                <strong>我的收藏</strong>
                <small class="muted pf-tabular">{{ quickFavItems.length }} 项</small>
              </header>
              <p v-if="quickLoading" class="muted pf-ui-quick-popover__empty">加载中…</p>
              <p v-else-if="!quickFavItems.length" class="muted pf-ui-quick-popover__empty">暂无收藏课程，在发现页点收藏即可同步。</p>
              <ul v-else class="pf-ui-quick-popover__list">
                <li v-for="item in quickFavItems" :key="item.video_id">
                  <button type="button" class="pf-ui-quick-row" @click="openQuickVideo(item)">
                    <strong class="pf-ui-quick-row__title">{{ item.title }}</strong>
                    <small class="muted">{{ item.author_name || '学习社区' }}</small>
                  </button>
                </li>
              </ul>
            </div>
          </div>

          <div class="pf-ui-quick-anchor">
            <button
              type="button"
              class="pf-ui-quick-item"
              :class="{ 'is-active': quickPopover === 'history' }"
              :aria-expanded="quickPopover === 'history' ? 'true' : 'false'"
              data-quick-history
              @click="toggleQuickPopover('history')"
            >
              <Icon name="clock" :size="16" /><span>历史</span>
            </button>
            <div v-if="quickPopover === 'history'" class="pf-ui-quick-popover" role="dialog" aria-label="观看历史" data-quick-history-popover>
              <header class="pf-ui-quick-popover__head">
                <strong>观看历史</strong>
                <button v-if="quickHistoryItems.length" type="button" class="pf-link-btn" data-clear-history-btn @click="clearQuickHistory">清空</button>
              </header>
              <p v-if="quickLoading" class="muted pf-ui-quick-popover__empty">加载中…</p>
              <p v-else-if="!quickHistoryItems.length" class="muted pf-ui-quick-popover__empty">暂无观看记录。</p>
              <ul v-else class="pf-ui-quick-popover__list">
                <li v-for="item in quickHistoryItems" :key="item.video_id" class="pf-ui-quick-row-wrap">
                  <button type="button" class="pf-ui-quick-row" @click="openQuickVideo(item)">
                    <strong class="pf-ui-quick-row__title">{{ item.title }}</strong>
                    <small class="muted pf-tabular">{{ item.completed ? '已学完' : `看到 ${formatStamp(item.position_ms || 0)}` }}</small>
                  </button>
                  <button type="button" class="pf-ui-quick-del" aria-label="删除此条记录" title="删除" @click.stop="deleteQuickHistoryItem(item.video_id)">×</button>
                </li>
              </ul>
            </div>
          </div>

          <button
            type="button"
            class="pf-ui-quick-item"
            :class="{ 'is-active': isTraces }"
            data-quick-traces
            @click="goTraces('')"
          >
            <Icon name="activity" :size="16" /><span>追踪</span>
          </button>
        </div>

        <NotificationBell
          v-if="hasAccess"
          :token="token"
          :demo-mode="demoMode"
          @navigate="onNotificationNavigate"
        />

        <button
          type="button"
          class="btn btn-ghost btn-sm pf-ui-theme-btn"
          :aria-label="resolvedTheme==='dark'?'切换浅色主题':'切换深色主题'"
          :title="resolvedTheme==='dark'?'切换浅色主题':'切换深色主题'"
          data-quick-theme-toggle
          @click="toggleQuickTheme"
        >
          <Icon :name="resolvedTheme==='dark'?'sun':'moon'" :size="16" />
        </button>

        <TaskOverviewBar
          v-if="hasAccess"
          :key="demoMode"
          :demo-mode="demoMode"
          :tasks="taskOverview.tasks.value"
          :active-count="taskOverview.activeCount.value"
          :live-sse-ids="taskOverview.liveSseIds.value"
          :parked-task-ids="taskOverview.parkedTaskIds.value"
          :max-concurrent-sse="taskOverview.maxConcurrentSse.value"
          :recommended-poll-ms="taskOverview.recommendedPollMs.value"
          :offline="taskOverview.offline.value"
          :loading="taskOverview.loading.value"
          @refresh="taskOverview.refresh({silent:false})"
          @focus-task="taskOverview.focusTask($event)"
          @detach-task="taskOverview.detachTask($event)"
          @open-task="openBackgroundTask"
        />

        <button
          v-if="!demoMode && !token && route.name!=='login'"
          type="button"
          class="btn btn-sm pf-demo-trigger"
          data-enter-demo
          @click="enterDemo"
        >
          <Icon name="sparkle" :size="14" />演示
        </button>

        <div ref="accountWrapRef" class="pf-ui-account-wrap">
          <button
            v-if="token"
            type="button"
            class="pf-ui-avatar-btn"
            :aria-expanded="userMenuOpen?'true':'false'"
            aria-label="账号菜单"
            @click="userMenuOpen=!userMenuOpen"
          >
            {{ userInitial }}
          </button>
          <button
            v-else-if="route.name!=='login'"
            type="button"
            class="pf-ui-login-pill"
            @click="goView('login')"
          >
            登录
          </button>

          <div v-if="token && userMenuOpen" class="pf-ui-account-menu" role="menu">
            <div class="pf-ui-account-menu__head">
              <strong>{{ currentUser?.username || '当前账号' }}</strong>
              <small>{{ currentUser?.role || 'USER' }} · 私有工作区</small>
            </div>
            <button v-if="currentUser?.user_id" type="button" role="menuitem" class="pf-ui-account-menu__item" @click="openSpace(currentUser.user_id)">
              <Icon name="users" :size="15" />个人空间
            </button>
            <button type="button" role="menuitem" class="pf-ui-account-menu__item" @click="userMenuOpen=false;toggleQuickPopover('favorites')">
              <Icon name="bookmark" :size="15" />我的收藏
            </button>
            <button type="button" role="menuitem" class="pf-ui-account-menu__item" @click="userMenuOpen=false;toggleQuickPopover('history')">
              <Icon name="clock" :size="15" />观看历史
            </button>
            <button type="button" role="menuitem" class="pf-ui-account-menu__item" data-open-due-cards @click="openDueCards">
              <Icon name="layers" :size="15" />待复习学习卡
            </button>
            <button type="button" role="menuitem" class="pf-ui-account-menu__item" @click="goTraces('')">
              <Icon name="activity" :size="15" />Trace 运行观测
            </button>
            <button type="button" role="menuitem" class="pf-ui-account-menu__item" @click="goWorkbench">
              <Icon name="upload" :size="15" />上传面试复盘
            </button>
            <button type="button" role="menuitem" class="pf-ui-account-menu__item" @click="openSettings">
              <Icon name="settings" :size="15" />账号安全 / 模型密钥 / 外观
            </button>
            <button v-if="!demoMode" type="button" role="menuitem" class="pf-ui-account-menu__item" data-enter-demo @click="enterDemo">
              <Icon name="sparkle" :size="15" />免登录合成演示
            </button>
            <hr class="pf-ui-account-menu__sep" />
            <button type="button" role="menuitem" class="pf-ui-account-menu__item is-danger" @click="logout">
              <Icon name="logout" :size="15" />退出登录
            </button>
          </div>
        </div>

        <button ref="settingsTrigger" type="button" class="btn btn-ghost btn-sm settings-trigger" aria-haspopup="dialog" :aria-expanded="settingsOpen?'true':'false'" aria-label="设置" title="设置" @click="openSettings"><Icon name="settings" :size="17" /></button>

        <button
          type="button"
          class="pf-ui-upload-cta"
          :class="{ 'is-active': isAssistant }"
          aria-label="个人助手"
          title="打开全屏个人助手工作台"
          data-open-assistant-cta
          @click="goAssistant"
        >
          <Icon name="sparkle" :size="15" /><span>个人助手</span>
        </button>

        <button class="menu-toggle" :aria-expanded="menuOpen?'true':'false'" :aria-label="menuOpen ? '收起导航' : '展开导航'" @click="toggleMenu"><Icon :name="menuOpen?'x':'menu'" :size="20" /></button>
      </div>
    </header>

    <SettingsDrawer
      :open="settingsOpen"
      :prefs="prefs"
      :reviewed-count="reviewedIds.size"
      :token="token"
      :demo-mode="demoMode"
      @close="closeSettings"
      @update="savePrefs"
      @cleared="onLocalCleared"
      @logged-out-all="logout"
    />

    <DemoBanner v-if="demoMode" @exit="exitDemo" />

    <p v-if="playerIssue&&token" class="message alert-error" role="alert">{{playerIssue}}</p>
    <p v-if="error&&!demoMode" class="message alert-error" role="alert"><Icon name="alert" /><span>{{error}}</span><button v-if="transcript" class="btn btn-ghost btn-sm" @click="run(()=>loadTranscript())">重新载入当前版本</button></p>
    <p v-if="notice&&!demoMode" class="message alert-success"><Icon name="check" /><span>{{notice}}</span></p>

    <section v-if="route.name==='login' && !demoMode" class="pf-entry">
      <div class="pf-entry-intro">
        <div class="pf-entry-kicker"><Icon name="wave" :size="19" />视频学习与面试复盘工作台</div>
        <h1>回到原话，<br />练好<span>下一次回答。</span></h1>
        <p>在课程广场发现优质技术视频，在双栏工作台回听面试原话、逐题核对依据与追问演练。</p>
        <div class="pf-entry-example" aria-label="合成复盘示例">
          <div class="pf-entry-track" aria-hidden="true">
            <span v-for="n in 72" :key="n" :style="{height: (12 + 75 * Math.abs(Math.cos(n*0.16)*Math.sin(n*2.1))) + '%'}"></span>
          </div>
          <div class="pf-example-turn"><time>02:42</time><strong>单个热点键把网卡打满，怎么办？</strong></div>
          <div class="pf-example-turn"><time>03:02</time><span>“我们当时没有上线自动分片……”</span></div>
          <div class="pf-example-next"><Icon name="target" :size="16" />追问练习 · 如何控制本地副本的数据延迟？</div>
          <small>合成示例</small>
        </div>
      </div>
      <div class="panel auth-card">
        <div class="auth-hero">
          <h2>{{authMode==='register'?'注册工作区':'登录工作区'}}</h2>
          <p class="muted">继续上次的复盘与课程学习</p>
        </div>
        <div v-if="authConfig.registration_mode!=='ADMIN_ONLY'" class="auth-mode" role="group" aria-label="账户操作">
          <button type="button" class="btn btn-sm" :class="{ 'btn-primary':authMode==='login' }" @click="authMode='login'">登录</button>
          <button type="button" class="btn btn-sm" :class="{ 'btn-primary':authMode==='register' }" @click="authMode='register'">注册新账号</button>
        </div>
        <form class="auth-form" @submit.prevent="login">
          <label class="field">用户名<input v-model="username" autocomplete="username" :placeholder="authMode==='register'?'3–32 位字母、数字或下划线':'输入用户名'" /></label>
          <label class="field">密码<input v-model="password" type="password" :autocomplete="authMode==='register'?'new-password':'current-password'" :placeholder="authMode==='register'?'至少 12 位密码':'输入密码'" /></label>
          <label v-if="authMode==='register'" class="field">显示名称<input v-model="displayName" autocomplete="nickname" placeholder="可选" /></label>
          <label v-if="authMode==='register'&&authConfig.invite_required" class="field">邀请码<input v-model="inviteCode" autocomplete="one-time-code" placeholder="输入邀请码" /></label>
          <button class="btn btn-primary btn-block" type="submit" :disabled="busy"><Icon name="sparkle" />{{authMode==='register'?'注册并进入':'进入工作区'}}</button>
        </form>
        <div class="pf-login-demo">
          <button type="button" class="btn btn-sm pf-demo-trigger" data-login-demo-btn @click="enterDemo"><Icon name="sparkle" :size="15" />免登录体验发现广场与工作台</button>
        </div>
        <p class="auth-foot"><Icon name="lock" />面试录音与练习稿默认私有</p>
      </div>
    </section>

    <section v-else-if="denied" class="panel state-block state-denied" role="alert" aria-label="无访问权限">
      <span class="state-icon state-icon-danger"><Icon name="lock" :size="26" /></span>
      <div class="state-copy">
        <h2>没有访问权限</h2>
        <p>当前会话无法访问该场次、转写或复盘内容。它可能属于其他账号，或登录已过期。</p>
        <p class="muted">下一步：重新登录，或回到工作台选择你有权访问的场次。</p>
      </div>
      <div class="state-actions"><button class="btn btn-primary btn-sm" @click="logout"><Icon name="logout" />重新登录</button><button class="btn btn-ghost btn-sm" @click="goWorkbench"><Icon name="grid" />返回工作台</button></div>
    </section>

    <section v-else-if="missing" class="panel state-block state-missing" role="status" aria-label="场次不存在">
      <span class="state-icon"><Icon name="alert" :size="26" /></span>
      <div class="state-copy">
        <h2>找不到这个场次</h2>
        <p>链接中的场次可能已删除，或从未上传到当前工作区。</p>
        <p class="muted">下一步：回到工作台上传录音，或选择其他场次。</p>
      </div>
      <div class="state-actions"><button class="btn btn-primary btn-sm" @click="goWorkbench"><Icon name="grid" />返回工作台</button></div>
    </section>

    <RunTrace v-else-if="isRun&&token" :token="token" :attempt-id="route.params.attemptId" @back="goWorkbench" />

    <AssistantStudioView
      v-else-if="isAssistant"
      :key="'Assistant-' + demoMode"
      :token="token"
      :demo-mode="demoMode"
      :initial-video-id="assistantContext?.videoId || ''"
      :initial-video-title="assistantContext?.title || ''"
      :initial-source-version="assistantContext?.sourceVersion ?? null"
      :initial-playback-ms="assistantContext?.playbackMs || 0"
      :initial-media-id="assistantContext?.mediaId || ''"
      @open-trace="goTraces"
      @open-video="onAssistantOpenVideo"
      @open-workbench="goWorkbench"
      @back-home="goHome"
    />

    <TraceStudioView
      v-else-if="isTraces"
      :key="'Traces-' + demoMode"
      :token="token"
      :demo-mode="demoMode"
      :initial-attempt-id="tracesAttemptParam"
      @open-assistant="goAssistant"
    />

    <CommunityHub
      v-else-if="isCommunity"
      :key="'CommunityHub-' + demoMode"
      :viewer-id="currentUser?.user_id"
      :token="token"
      :demo-mode="demoMode"
      :initial-query="communitySearchQuery"
      :initial-feed-scope="communityFeedScope"
      :resolved-theme="resolvedTheme"
      @open-workbench="openVideoInWorkbench"
      @open-space="openSpace"
      @open-traces="goTraces('')"
      @open-assistant="goAssistant"
      @open-workbench-tab="goWorkbench"
      @open-creator="goCreator('watch')"
      @feed-scope-change="communityFeedScope = $event"
    />

    <CreatorSpaceView
      v-else-if="isSpace"
      :key="'Space-' + route.params.userId + '-' + demoMode"
      :user-id="route.params.userId"
      :token="token"
      :demo-mode="demoMode"
      :current-user="currentUser"
      :resolved-theme="resolvedTheme"
      @open-workbench="openVideoInWorkbench"
      @open-space="openSpace"
      @back="goHome"
    />

    <CreatorStudioView
      v-else-if="isCreator"
      :key="'CreatorStudio-' + demoMode"
      :token="token"
      :demo-mode="demoMode"
      :current-user="currentUser"
      :initial-tab="creatorTab"
      :initial-attempt-id="traceAttempt"
      @open-submission="id=>goView('videos',{query:id?{draft:id}:{upload:'1'}})"
      @open-workbench="openVideoInWorkbench"
      @open-assistant="goAssistant"
      @tab-change="tab=>go({name:'creator',query:{tab}},{replace:true})"
    />

    <VideoLearning
      v-else-if="isVideos&&token"
      :token="token"
      :player-ready="playerReady"
      :initial-due-only="query.due==='1'"
      :initial-draft-id="query.draft||''"
      @open-interview="openInterviewFromLearningCard"
      @open-course="(course,sourceVersion)=>onAssistantOpenVideo({...course,sourceVersion})"
    />

    <!-- 统一工作台：彻底融合私有场次库、单场回听转写与逐题复盘、双栏联动课程精读 -->
    <template v-else-if="isWorkbench">
      <section v-if="isWatchRoute && !workbenchVideo" class="panel" data-watch-status aria-live="polite">
        <p>{{ watchIssue || '正在载入视频…' }}</p>
        <button v-if="watchRetryable" type="button" class="btn" @click="syncRoute()">重试</button>
        <button v-if="watchIssue" type="button" class="btn" @click="goView('community')">回到发现</button>
      </section>
      <DualPaneWorkbench
        v-else-if="showDualPaneWorkbench"
        :viewer-id="currentUser?.user_id"
        ref="workbenchRef"
        :key="'DualPaneWorkbench-' + demoMode"
        :token="token"
        :demo-mode="demoMode"
        :player-ready="playerReady"
        :strict-real="!demoMode&&(isWatchRoute||Boolean(token))"
        :media-list="demoMode||!token?[]:media"
        :selected-media="demoMode||!token?null:selected"
        :selected-video="workbenchVideo"
        :transcript="demoMode?null:transcript"
        :interview-context="interviewRepracticeContext"
        @time-change="playedMs=$event"
        @active-context="onWorkbenchContext"
        @open-session="openMedia"
        @open-course="openCourseFromGap"
        @return-interview="returnToInterviewFromCourse"
        @open-library="workbenchVideo=null;workbenchMode='library'"
        @open-community="goHome"
        @open-space="openSpace"
        @open-assistant="onWorkbenchAssistant"
        @open-trace="goTraces"
        @imported="onImported"
      />

      <div v-else-if="isWorkbenchSession" class="session-shell">
        <div class="session-head">
          <div class="session-title">
            <button type="button" class="btn btn-ghost btn-sm" @click="goWorkbench"><Icon name="chevron" :size="14" />全部场次</button>
            <h1>{{selected?.filename||'单场复盘'}}</h1>
            <Tag v-if="selected" tone="brand" size="sm">{{selected.kind}}</Tag>
            <Tag v-if="transcript" tone="ok" size="sm">转写 r{{transcript.revision}}/{{transcript.current_revision}}</Tag>
            <Tag v-if="task" :tone="task.status==='FAILED'?'danger':(task.status==='SUCCEEDED'?'ok':'info')" size="sm">任务 {{task.status}}</Tag>
          </div>
          <div class="session-meta">
            <span class="result-count">{{draft.length}} 段 · {{draft.filter(part=>part.role==='UNKNOWN').length}} 段待确认角色</span>
            <button type="button" class="btn btn-ghost btn-sm" @click="workbenchMode='dual';go({name:'workbench'})"><Icon name="split" :size="14" />切换双栏精读</button>
          </div>
        </div>

        <div class="workbench" aria-label="单场复盘工作台">
          <aside class="col col-sessions" aria-label="场次">
            <section v-if="transcript" class="overview" aria-label="概览">
              <div class="stat"><div class="stat-top"><span class="stat-label">句段总数</span><span class="stat-icon"><Icon name="layers" /></span></div><div class="stat-value">{{draft.length}}<span class="stat-unit">段</span></div></div>
              <div class="stat"><div class="stat-top"><span class="stat-label">已确认角色</span><span class="stat-icon"><Icon name="users" /></span></div><div class="stat-value">{{draft.filter(part=>part.role!=='UNKNOWN').length}}<span class="stat-unit">/ {{draft.length}}</span></div><div class="stat-bar"><span :style="{width:(draft.length?draft.filter(part=>part.role!=='UNKNOWN').length/draft.length*100:0)+'%'}" /></div></div>
              <div class="stat"><div class="stat-top"><span class="stat-label">待确认角色</span><span class="stat-icon"><Icon name="alert" /></span></div><div class="stat-value">{{draft.filter(part=>part.role==='UNKNOWN').length}}<span class="stat-unit">段</span></div></div>
              <div class="stat"><div class="stat-top"><span class="stat-label">转写版本</span><span class="stat-icon"><Icon name="clock" /></span></div><div class="stat-value">r{{transcript.revision}}<span class="stat-unit">/ 最新 r{{transcript.current_revision}}</span></div></div>
            </section>

            <section class="panel panel-compact">
              <div class="panel-head"><div class="panel-title"><span class="panel-icon"><Icon name="grid" /></span><div><h2>场次</h2><p class="muted">切换私有录音或视频</p></div></div><div class="panel-actions"><label class="btn btn-ghost btn-sm upload-btn"><Icon name="upload" />上传<input type="file" accept="audio/wav,video/mp4,.wav,.mp4" @change="upload" /></label></div></div>
              <div v-if="!media.length" class="media-list"><div class="empty"><span class="empty-icon"><Icon name="upload" /></span><strong>还没有私有媒体</strong><p>上传一段已有录音或视频，即可开始复盘。</p></div></div>
              <div v-else class="media-list">
                <button v-for="item in media" :key="item.media_id" class="media-card" :class="{active:selected?.media_id===item.media_id}" @click="openMedia(item)">
                  <span class="media-type" :class="item.kind.toLowerCase()"><Icon :name="item.kind==='MP4'?'video':'mic'" /></span>
                  <span class="media-info"><strong>{{item.filename}}</strong><small>{{item.kind}} · {{stamp(item.duration_ms||0)}}</small></span>
                  <Icon name="chevron" class="media-arrow" />
                </button>
              </div>
            </section>

            <section v-if="selected" class="panel panel-compact">
              <div class="panel-head"><div class="panel-title"><span class="panel-icon"><Icon :name="selected.kind==='MP4'?'video':'mic'" /></span><div><h3>{{selected.filename}}</h3><p class="muted">{{selected.kind}} · {{stamp(selected.duration_ms||0)}} · 私有存储</p></div></div></div>
              <div class="panel-actions"><button v-if="!deleteConfirmationOpen" class="btn btn-danger-ghost btn-sm" :disabled="busy" @click="deleteConfirmationOpen=true"><Icon name="trash" />删除当前媒体</button></div>
              <div v-if="deleteConfirmationOpen" class="confirm-box" role="alertdialog" aria-label="确认删除媒体"><Icon name="alert" /><div><strong>删除“{{selected.filename}}”？</strong><p>未完成任务将取消，媒体、转写及关联复盘正文会变得不可访问。</p><p v-if="deleteCancelsTask" class="confirm-warn" data-delete-cancels-task>这个媒体有排队中或进行中的任务，确认删除后任务会被取消。</p></div><div class="confirm-actions"><button class="btn btn-danger btn-sm" :disabled="busy" @click="deleteSelectedMedia">确认删除</button><button class="btn btn-ghost btn-sm" :disabled="busy" @click="deleteConfirmationOpen=false">保留媒体</button></div></div>
              <p class="hint"><Icon name="info" />录音是唯一发言来源；视频画面不作为发言证据。</p>
            </section>
          </aside>

          <section class="col col-listen" aria-label="回听与转写">
            <div class="player-dock">
              <div class="player-shell">
                <MediaPlayer ref="playerRef" :src="playback" :kind="selected?.kind||'WAV'" :label="selected?`${selected.filename} 受控回听`:'受控回听'" :default-volume="prefs.volume" :default-muted="prefs.muted" @time="playedMs=$event" />
              </div>
              <div class="player-readout" aria-live="off">
                <span class="readout-time">{{stamp(playedMs)}}</span>
                <span class="readout-meta">{{selected?.kind||'WAV'}} · 受控鉴权播放</span>
                <span class="readout-hint">Space 播放/暂停</span>
              </div>
            </div>

            <section class="panel panel-compact">
              <div class="task-bar"><div class="task-actions"><button class="btn btn-primary" :disabled="busy||task?.status==='RUNNING'||task?.status==='QUEUED'" @click="startTranscript"><Icon name="sparkle" />{{task?.status==='FAILED'?'重试转写':'开始转写'}}</button><button v-if="task&&['QUEUED','RUNNING'].includes(task.status)" class="btn btn-ghost" @click="cancel"><Icon name="stop" />取消任务</button><button class="btn btn-ghost" @click="run(()=>loadTranscript())"><Icon name="refresh" />查询已保存转写</button></div><span v-if="task" class="task-status" :class="task.status.toLowerCase()"><i class="status-dot" />任务 {{task.task_id}} · {{task.status}} <strong v-if="task.failure_code">{{task.failure_code}}</strong></span></div>

              <div v-if="partialSegments.length" class="live-block"><div class="live-head"><span class="pulse" /><h3>实时句段</h3><small>暂存，待人工核对</small></div><div class="segments live-segments"><p v-for="part in partialSegments" :key="part.id"><span class="timecode">{{stamp(part.startMs)}}–{{stamp(part.endMs)}}</span> {{part.text}}</p></div></div>
              <p v-if="failedIntervals.length" class="message alert-error"><Icon name="alert" /><span>失败区间／原因：{{failedIntervals.join('；')}}；可重新提交转写。</span></p>
              <p class="hint"><Icon name="info" />无 ASR 配置会明确失败；本地协议测试产物须标注为 fixture。</p>
            </section>

            <section v-if="transcript" class="panel panel-compact">
              <div class="panel-head"><div class="panel-title"><span class="panel-icon"><Icon name="edit" /></span><div><h2>回听 · 句段修订</h2><p class="muted">版本 {{transcript.revision}} / 最新 {{transcript.current_revision}} · {{transcript.origin}} · {{transcript.provider}} / {{transcript.model}}</p></div></div><div class="panel-actions"><label class="field inline">版本<input v-model="versionChoice" type="number" min="1" class="version" /></label><button class="btn btn-ghost btn-sm" @click="chooseVersion">查看版本</button><button class="btn btn-ghost btn-sm" @click="run(()=>loadTranscript())">查看最新</button><button class="btn btn-ghost btn-sm" @click="exportText"><Icon name="download" />导出逐字稿</button></div></div>
              <p class="hint"><Icon name="shield" />来源哈希 {{transcript.source_sha256}} · 角色修订 {{transcript.speaker_revision}}。未知角色需人工确认；保存冲突时重新载入。</p>
              <SpeakerMapPanel :segments="draft" :editable="transcript.revision===transcript.current_revision" @apply="applySpeakers" @seek="seek" />
              <div class="segments segment-list">
                <article v-for="part in draft" :key="part.id" class="segment" :class="'role-'+String(part.role||'').toLowerCase()">
                  <button class="jump" @click="seek(part)"><Icon name="play" />{{stamp(part.startMs)}}–{{stamp(part.endMs)}}</button>
                  <div class="segment-fields"><label class="field">说话人<input v-model="part.speakerId" aria-label="说话人" /></label><label class="field">角色<select v-model="part.role" aria-label="角色"><option value="UNKNOWN">待确认</option><option value="ME">我</option><option value="INTERVIEWER">面试官</option></select></label><label class="field">开始 ms<input v-model.number="part.startMs" type="number" min="0" /></label><label class="field">结束 ms<input v-model.number="part.endMs" type="number" min="0" /></label></div>
                  <label class="field segment-text">转写文本<textarea v-model="part.text" rows="2" /></label>
                </article>
              </div>
              <div class="panel-footer transcript-save-bar" data-transcript-save-bar><button class="btn btn-primary" :disabled="busy||transcript.revision!==transcript.current_revision" @click="save"><Icon name="check" />保存为新修订</button><span v-if="transcriptSaveStatus" class="save-status" :class="transcriptSaveStatus.tone==='error'?'is-error':'is-ok'" :role="transcriptSaveStatus.tone==='error'?'alert':'status'" data-transcript-save-status>{{transcriptSaveStatus.text}}</span><span class="muted">仅最新版本可保存，历史修订只读。</span></div>
            </section>
          </section>

          <section class="col col-questions" aria-label="题目">
            <ReviewPanel v-if="transcript&&selected" ref="reviewRef" :key="selected.media_id" :initial-target="reviewTarget" @target-consumed="reviewTarget=null" :token="token" :media-id="selected.media_id" :media-name="selected.filename" :transcript="transcript" :transcript-dirty="transcriptDirty" @seek="seek" @trace="openTrace" @review-active="reviewActive=$event" @outline-binding="outlineBinding=$event" @transcript-updated="run(()=>loadTranscript())" @open-course="openCourseFromGap" />
            <p class="hint keyboard-hint"><Icon name="info" />快捷键：Space 播放/暂停 · Alt+↑/↓ 上一题/下一题 · Ctrl/Cmd+S 保存修订 · 引用按钮可 Tab 聚焦后 Enter 跳播</p>
          </section>
        </div>
      </div>

      <!-- 工作台默认总览：私有面试场次库 + 一键切双栏精读 -->
      <template v-else-if="token">
        <div v-if="loadingMedia&&!mediaLoaded" class="panel skeleton-panel" role="status" aria-live="polite" aria-busy="true">
          <span class="sr-only">正在载入工作台场次…</span>
          <div class="skeleton-head"><Skeleton variant="title" /><Skeleton variant="text" /></div>
          <CardGrid>
            <VideoCard v-for="index in 8" :key="index" loading title="正在载入" />
          </CardGrid>
        </div>
        <template v-else>
          <section class="page-head">
            <div>
              <h1>复盘与精读工作台</h1>
              <p>管理你的私有面试录音与视频，点击任意场次进入回听转写与逐题双轨复盘，或切至双栏联动视图。</p>
            </div>
            <div class="page-actions">
              <button type="button" class="btn btn-ghost btn-sm" @click="workbenchMode='dual'"><Icon name="split" :size="15" />双栏精读与分片上传</button>
              <label class="btn btn-primary upload-btn"><Icon name="upload" />上传 WAV / MP4<input type="file" accept="audio/wav,video/mp4,.wav,.mp4" @change="upload" /></label>
              <button class="btn btn-ghost btn-sm" @click="run(loadMedia)"><Icon name="refresh" />刷新</button>
            </div>
          </section>

          <div class="library-toolbar">
            <label class="search-field">
              <Icon name="search" :size="16" />
              <input v-model="libraryQuery" type="search" placeholder="搜索私有场次文件名" aria-label="搜索媒体文件名" />
            </label>
            <SectionTabs v-model="libraryFilter" :items="libraryTabs" aria-label="按转写浏览记录筛选" />
          </div>
          <p class="toolbar-note">
            本机浏览记录只标记打开过的转写，报告状态以场次内服务端结果为准。
            当前显示 <strong>{{filteredMedia.length}}</strong> / {{media.length}} 个场次<template v-if="mediaNext">（已载入最近 {{media.length}} 个，还有更早场次）</template>。
          </p>

          <div class="media-list is-grid">
            <EmptyState v-if="!media.length" title="还没有私有媒体"
              description="上传一段已有面试录音或视频，即可开始转写、回听与逐题双轨复盘。" icon="upload" />
            <EmptyState v-else-if="!filteredMedia.length" title="没有匹配的媒体"
              description="换个关键词，或切回「全部」查看所有场次。" icon="search">
              <button class="btn btn-ghost btn-sm" @click="clearLibraryFilters">清空筛选</button>
            </EmptyState>
            <CardGrid v-else label="媒体列表">
              <VideoCard v-for="item in filteredMedia" :key="item.media_id"
                :title="item.filename" :kind="item.kind"
                :meta="`${item.kind} · ${Math.round(item.size_bytes/1024)} KB · ${formatClock(item.duration_ms||0)}`"
                :duration-ms="item.duration_ms||0"
                :tag="reviewedIds.has(item.media_id)?'已看转写':'未看转写'"
                :tag-tone="reviewedIds.has(item.media_id)?'ok':'neutral'"
                :active="selected?.media_id===item.media_id" :show-counts="false"
                @click="openMedia(item)" />
            </CardGrid>
            <div v-if="mediaNext" class="load-more" data-media-load-more><button class="btn btn-ghost btn-sm" :disabled="busy" @click="loadMoreMedia">加载更多</button></div>
          </div>
        </template>
      </template>
    </template>

    <CompanionAssistant
      v-if="hasAccess && !isAssistant && !isTraces && !(isCreator && creatorTab === 'traces') && !(showDualPaneWorkbench && Boolean(companionVideoId))"
      ref="companionRef"
      :key="'CompanionAssistant-' + demoMode"
      :token="token"
      :demo-mode="demoMode"
      :route-name="route.name"
      :played-ms="playedMs"
      :active-title="companionTitle"
      :active-video-id="companionVideoId"
      :active-media-id="companionMediaId"
      :active-source-version="companionSourceVersion"
      @seek="onCompanionSeek"
      @open-video="onAssistantOpenVideo"
      @open-trace="goTraces"
      @open-full-assistant="goAssistant"
    />
  </main>
</template>
