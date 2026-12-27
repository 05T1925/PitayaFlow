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
import {computed,onBeforeUnmount,ref} from 'vue';
import {formatStamp} from './lib/format.js';
import {originLabel} from './lib/narration.js';
import {MAX_QUESTION_CHARS,QA_POLL_MS,VERDICTS,followUpBlocker,isActiveQaJob,pollDelay,qaFailureText,qaKey,qaRefusalText,selfHealing} from './lib/video-qa.js';
import {notifyUnauthorized} from './lib/apiClient.js';

const props=defineProps({token:{type:String,default:''},video:{type:Object,required:true},
  // First poll delay; tests shorten it.
  pollMs:{type:Number,default:QA_POLL_MS}});
const emit=defineEmits(['seek','search']);
const signedIn=computed(()=>Boolean(props.token));
const draft=ref(''),thread=ref(null),pending=ref(null),error=ref(''),sending=ref(false),saving=ref('');
const blocker=computed(()=>followUpBlocker(thread.value,pending.value));
let seq=0,alive=true;
onBeforeUnmount(()=>{alive=false;seq++;});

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
  if(!signedIn.value||!question||sending.value||(followUp&&blocker.value))return;
  const mine=++seq,current=()=>alive&&mine===seq;
  const threadId=followUp?thread.value.thread_id:null;
  error.value='';sending.value=true;
  if(!followUp){thread.value=null;pending.value=null;}
  try {
    const accepted=await call(`${videoPath()}/qa`,{method:'POST',headers:{'Content-Type':'application/json'},
      body:JSON.stringify({sourceVersion:props.video.source_version,question,threadId,idempotencyKey:qaKey()})});
    if(!current())return;
    draft.value='';pending.value={jobId:accepted.job_id,turnId:accepted.turn_id};
    await readThread(accepted.thread_id,current);
    if(current())void follow(accepted.job_id,accepted.thread_id,current);
  } catch(failure) {
    if(current())error.value=qaRefusalText(failure.status,failure.code);
  } finally {
    if(alive)sending.value=false;
  }
}
/** PUT semantics: one verdict per answer, changeable; the answer itself is never reloaded or altered. */
async function rate(turn,verdict){
  if(saving.value)return;
  const mine=seq,current=()=>alive&&mine===seq;
  saving.value=turn.turn_id;error.value='';
  try {
    await call(`${videoPath()}/qa/turns/${encodeURIComponent(turn.turn_id)}/feedback`,{method:'PUT',headers:{'Content-Type':'application/json'},body:JSON.stringify({verdict})});
    if(current()){const target=thread.value?.turns?.find(item=>item.turn_id===turn.turn_id);if(target)target.feedback=verdict;}
  } catch(failure) {
    if(current())error.value=failure.status===409?'这一轮还没有回答，暂时不能评价':`反馈没有保存（${failure.status??'网络错误'}）`;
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
        <label class="vd-ask"><span class="sr-only">向视频提问</span><input v-model="draft" :maxlength="MAX_QUESTION_CHARS" placeholder="每句回答都带可跳播的引用" @keydown.enter.prevent="send(false)"></label>
        <button type="button" class="btn btn-primary btn-sm" :disabled="sending||!draft.trim()" @click="send(false)">提问</button>
        <button v-if="thread" type="button" class="btn btn-sm" :disabled="sending||!!blocker||!draft.trim()" @click="send(true)">追问</button>
      </div>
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
              <button v-for="cite in sentence.citations" :key="cite.unit_id" type="button" class="vd-time" :title="cite.text" :aria-label="citeLabel(cite)" @click="emit('seek',cite.start_ms)">▶ {{formatStamp(cite.start_ms)}}–{{formatStamp(cite.end_ms)}}</button>
            </li>
          </ul>
          <div v-else-if="turn.status==='NO_EVIDENCE'" class="message">
            <p>无法回答／待核查：视频讲解里没有找到能支撑回答的内容。</p>
            <button type="button" class="btn btn-ghost btn-sm" @click="emit('search',turn.question)">到视频内搜索</button>
          </div>
          <p v-else-if="turn.status==='FAILED'" class="message bad">没有答出：{{qaFailureText(turn.failure_code)}}</p>
          <p v-if="turn.answer?.uncited_sentence_dropped" class="muted">另有 {{turn.answer.uncited_sentence_dropped}} 句没有合法引用，已删去。</p>
          <div v-if="turn.status==='ANSWERED'||turn.status==='NO_EVIDENCE'" class="vd-qa__verdicts" role="group" aria-label="这条回答怎么样">
            <button v-for="item in VERDICTS" :key="item.value" type="button" class="btn btn-ghost btn-sm vd-qa__verdict" :aria-pressed="turn.feedback===item.value?'true':'false'" :disabled="saving===turn.turn_id" @click="rate(turn,item.value)">{{item.label}}</button>
          </div>
        </li>
      </ol>
    </template>
  </div>
</template>
