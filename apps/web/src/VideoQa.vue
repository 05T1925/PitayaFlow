<script setup>
/*
 * PF-LV-13 E: model-answered questions about one published video version, inside UI-06's 问视频 card.
 *
 * The parent keys this component by video id, source version and video status (Q21), so another video, a
 * new version or a withdraw mounts a fresh one, while refreshing the same version keeps the thread and its
 * poll; whatever an old instance still had in flight is dropped by `alive`. Inside one instance every 提问/追问 moves `seq`: an answer, poll or thread read
 * whose number is no longer current is dropped, so only the last question is ever shown (Q16).
 * Everything the server or the model wrote is rendered as text interpolation, never as HTML (Q17).
 */
import {computed,onBeforeUnmount,ref,watch} from 'vue';
import {formatStamp} from './lib/format.js';
import {originLabel} from './lib/narration.js';
import {MAX_QUESTION_CHARS,QA_POLL_MS,VERDICTS,followUpBlocker,isActiveQaJob,pollDelay,qaFailureText,qaFocus,qaKey,qaRefusalText,selfHealing} from './lib/video-qa.js';
import {notifyUnauthorized} from './lib/apiClient.js';

const props=defineProps({token:{type:String,default:''},video:{type:Object,required:true},
  positionMs:{type:Number,default:0},
  // First poll delay; tests shorten it.
  pollMs:{type:Number,default:QA_POLL_MS}});
const emit=defineEmits(['seek','search']);
const signedIn=computed(()=>Boolean(props.token));
const draft=ref(''),thread=ref(null),pending=ref(null),error=ref(''),sending=ref(false),saving=ref('');
const focused=ref(false),start=ref(''),end=ref('');
const duration=computed(()=>props.video.duration_ms);
const scope=computed(()=>focused.value?qaFocus(start.value,end.value,duration.value):null);
const invalidScope=computed(()=>focused.value&&!scope.value);
const stamp=ms=>formatStamp(ms,{millis:ms%1000!==0});
const blocker=computed(()=>{
  const blocked=followUpBlocker(thread.value,pending.value);
  if(blocked)return blocked;
  const current=thread.value.focus;
  return invalidScope.value||current?.startMs!==scope.value?.startMs||current?.endMs!==scope.value?.endMs
    ?'追问沿用原时段。更换范围后请点“提问”开启新对话。':'';
});
// Snapshot on click. Typing while the player advances must not move an agreed range.
function focusHere(){
  const anchor=Math.max(0,Math.floor(props.positionMs/1000)*1000);
  const from=Math.max(0,Math.min(anchor-30_000,duration.value-60_000));
  start.value=stamp(from);end.value=stamp(Math.min(duration.value,from+60_000));
  focused.value=true;error.value='';
}
function resetScope(){focused.value=false;error.value='';}
let seq=0,alive=true;
onBeforeUnmount(()=>{alive=false;seq++;});
watch(()=>props.token,()=>{
  seq++;thread.value=null;pending.value=null;saving.value='';sending.value=false;draft.value='';resetScope();
},{flush:'sync'});

async function call(path,options={}){
  const headers=new Headers(options.headers||{});headers.set('Authorization',`Bearer ${props.token}`);
  const response=await fetch(path,{...options,headers,cache:'no-store'});
  if(response.status===401)notifyUnauthorized();
  if(!response.ok){
    let code=null;try{code=(await response.json())?.code??null;}catch{/* the body only explains the refusal */}
    const failure=new Error(`问答请求 ${response.status}`);failure.status=response.status;failure.code=code;throw failure;
  }
  return response.json();
}
const videoPath=()=>`/api/v1/videos/${encodeURIComponent(props.video.video_id)}`;
async function readThread(threadId,current){
  const view=await call(`${videoPath()}/qa/threads/${encodeURIComponent(threadId)}`);
  if(current())thread.value=view;
}
/** Polls one job with back-off until it ends, then reads the thread once; stops silently when not current. */
async function follow(jobId,threadId,current){
  for(let attempt=0;current();attempt++){
    await new Promise(resolve=>setTimeout(resolve,pollDelay(attempt,props.pollMs)));
    if(!current())return;
    let job;
    try {job=await call(`/api/v1/jobs/${encodeURIComponent(jobId)}`);}
    catch(failure){
      if(!current())return;
      if(selfHealing(failure.status))continue;
      pending.value=null;error.value=`没有拿到回答进度：${qaRefusalText(failure.status,failure.code)}`;return;
    }
    if(!current())return;
    if(isActiveQaJob(job))continue;
    pending.value=null;
    try {await readThread(threadId,current);}
    catch(failure){if(current())error.value=qaRefusalText(failure.status,failure.code);}
    return;
  }
}
async function send(followUp){
  const question=draft.value.trim();
  if(!signedIn.value||!question||sending.value||invalidScope.value||(followUp&&blocker.value))return;
  const mine=++seq,current=()=>alive&&mine===seq;
  const threadId=followUp?thread.value.thread_id:null;
  const focus=scope.value;
  error.value='';sending.value=true;
  if(!followUp){thread.value=null;pending.value=null;}
  try {
    const accepted=await call(`${videoPath()}/qa`,{method:'POST',headers:{'Content-Type':'application/json'},
      body:JSON.stringify({sourceVersion:props.video.source_version,question,threadId,idempotencyKey:qaKey(),...(!followUp&&focus?{focus}:{})})});
    if(!current())return;
    draft.value='';pending.value={jobId:accepted.job_id,turnId:accepted.turn_id};
    await readThread(accepted.thread_id,current);
    if(current())void follow(accepted.job_id,accepted.thread_id,current);
  } catch(failure) {
    if(!current())return;
    if(!focus&&failure.code==='QA_FOCUS_TOO_DENSE')error.value='全片文字过多，请改用“指定时段”提问。';
    else if(focus&&failure.code==='QA_NO_TEXT_EVIDENCE')error.value='这一段没有讲解或画面文字，请调整时段或改问全片。';
    else error.value=qaRefusalText(failure.status,failure.code);
  } finally {
    if(current())sending.value=false;
  }
}
/** PUT semantics: one verdict per answer, changeable; the answer itself is never reloaded or altered. */
async function rate(turn,verdict){
  if(saving.value||thread.value?.read_only)return;
  const mine=seq,current=()=>alive&&mine===seq;
  saving.value=turn.turn_id;error.value='';
  try {
    await call(`${videoPath()}/qa/turns/${encodeURIComponent(turn.turn_id)}/feedback`,{method:'PUT',headers:{'Content-Type':'application/json'},body:JSON.stringify({verdict})});
    if(current()){const target=thread.value?.turns?.find(item=>item.turn_id===turn.turn_id);if(target)target.feedback=verdict;}
  } catch(failure) {
    if(current()&&failure.code==='THREAD_STALE'){
      thread.value.read_only=true;
      thread.value.notice='课程或证据已更新，请重新提问';
      error.value='当前问答已只读，反馈没有保存。';
    }else if(current())error.value=failure.status===409?'这一轮还没有回答，暂时不能评价':`反馈没有保存（${failure.status??'网络错误'}）`;
  } finally {
    if(alive)saving.value='';
  }
}
function citeLabel(cite){return `跳到 ${formatStamp(cite.start_ms)}（${originLabel(cite)}）`;}
</script>

<template>
  <div class="vd-qa" aria-label="让模型回答">
    <h5>让模型回答</h5>
    <p v-if="!signedIn" class="muted">登录后提问：模型回答的每一句都带可跳播的引用。上面的“查找依据”和侧栏的视频内搜索不调用模型。</p>
    <template v-else>
      <div class="row">
        <label class="vd-ask"><span class="sr-only">向视频提问</span><input v-model="draft" :disabled="sending" :maxlength="MAX_QUESTION_CHARS" placeholder="每句回答都带可跳播的引用" @keydown.enter.prevent="send(false)"></label>
        <button type="button" class="btn btn-primary btn-sm" :disabled="sending||invalidScope||!draft.trim()" @click="send(false)">提问</button>
        <button v-if="thread" type="button" class="btn btn-sm" :disabled="sending||!!blocker||!draft.trim()" @click="send(true)">追问</button>
      </div>
      <section v-if="duration>0" class="vd-qa-focus" aria-label="提问范围">
        <div class="vd-qa-focus__row">
          <button type="button" class="btn btn-sm" :aria-pressed="!focused" :disabled="sending" @click="resetScope">全片</button>
          <button type="button" class="btn btn-sm" :aria-pressed="focused" :disabled="sending" @click="focusHere">
            {{focused?'重新定位到当前进度':'指定时段'}}
          </button>
          <small v-if="!focused" class="muted">从播放位置选取附近一分钟</small>
        </div>
        <template v-if="focused">
          <div class="vd-qa-focus__row">
            <label>从 <input v-model="start" :disabled="sending" maxlength="11" aria-label="提问起点" :aria-invalid="invalidScope" placeholder="00:00"></label>
            <label>到 <input v-model="end" :disabled="sending" maxlength="11" aria-label="提问终点" :aria-invalid="invalidScope" placeholder="01:00"></label>
            <button type="button" class="btn btn-ghost btn-sm" :disabled="invalidScope" @click="emit('seek',scope.startMs)">回听起点</button>
          </div>
          <small v-if="invalidScope" role="alert">按“分:秒”填写，终点晚于起点且不超过 {{stamp(duration)}}，最多 5 分钟。</small>
          <small v-else class="muted">检索与时段相交的讲解和时段内采样的画面文字，引用保留原时间。最长 5 分钟。</small>
        </template>
      </section>
      <p v-if="thread?.focus" class="muted">本次对话 · {{stamp(thread.focus.startMs)}}–{{stamp(thread.focus.endMs)}}</p>
      <p v-if="thread&&blocker" class="muted">{{blocker}}</p>
      <p v-if="sending" class="muted" role="status">提交中…</p>
      <p v-if="error" class="message bad" role="alert">{{error}}</p>
      <p v-if="thread?.read_only" class="message">{{thread.notice||'视频已更新'}}：这是旧版本上的问答，只读。</p>
      <ol v-if="thread" class="vd-qa__turns">
        <li v-for="turn in thread.turns" :key="turn.turn_id" class="vd-qa__turn" :data-status="turn.status">
          <p class="vd-qa__question">问：{{turn.question}}</p>
          <template v-if="turn.status==='PENDING'">
            <p v-if="pending" class="muted" role="status">回答生成中…</p>
            <p v-else class="muted">没有拿到这一轮的结果，请稍后刷新再看。</p>
          </template>
          <ul v-else-if="turn.status==='ANSWERED'" class="vd-list vd-qa__answer">
            <li v-for="(sentence,index) in turn.answer?.sentences??[]" :key="index">
              <span>{{sentence.text}}</span>
              <button v-for="cite in sentence.citations" :key="cite.unit_id" type="button" class="vd-time" :disabled="thread.read_only" :title="cite.text" :aria-label="citeLabel(cite)" @click="emit('seek',cite.start_ms)">▶ {{formatStamp(cite.start_ms)}}–{{formatStamp(cite.end_ms)}} · {{originLabel(cite)}}</button>
            </li>
          </ul>
          <div v-else-if="turn.status==='NO_EVIDENCE'" class="message">
            <p v-if="turn.answer?.unsupported_sentence_dropped">无法回答／待核查。检索到的引用无法支撑本轮回答，请回看原文或调整提问范围。</p>
            <p v-else>无法回答／待核查。讲解与画面文字里没有找到能支撑回答的内容。</p>
            <button type="button" class="btn btn-ghost btn-sm" @click="emit('search',turn.question)">到视频内搜索</button>
          </div>
          <p v-else-if="turn.status==='FAILED'" class="message bad">没有答出：{{qaFailureText(turn.failure_code)}}</p>
          <p v-if="turn.answer?.uncited_sentence_dropped" class="muted">另有 {{turn.answer.uncited_sentence_dropped}} 句没有合法引用，已删去。</p>
          <p v-if="turn.answer?.unsupported_sentence_dropped" class="muted">已删去 {{turn.answer.unsupported_sentence_dropped}} 句与引用不符或缺少数字、实体依据的内容。</p>
          <div v-if="turn.status==='ANSWERED'||turn.status==='NO_EVIDENCE'" class="vd-qa__verdicts" role="group" aria-label="这条回答怎么样">
            <button v-for="item in VERDICTS" :key="item.value" type="button" class="btn btn-ghost btn-sm vd-qa__verdict" :aria-pressed="turn.feedback===item.value?'true':'false'" :disabled="thread.read_only||saving===turn.turn_id" @click="rate(turn,item.value)">{{item.label}}</button>
          </div>
        </li>
      </ol>
    </template>
  </div>
</template>

<style scoped>
.vd-qa-focus { margin-block: var(--sp-2); display: grid; gap: var(--sp-2); }
.vd-qa-focus__row { display: flex; flex-wrap: wrap; align-items: center; gap: var(--sp-2); }
.vd-qa-focus__row [aria-pressed="true"] { color: var(--text-strong); background: var(--surface-3); }
.vd-qa-focus__row label { display: inline-flex; align-items: center; gap: var(--sp-1); }
.vd-qa-focus__row input { width: 12ch; min-width: 0; font-variant-numeric: tabular-nums; }
</style>
