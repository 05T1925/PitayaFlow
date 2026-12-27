<script setup>
import {ref, watch} from 'vue';
import {formatDateTime, formatStamp} from './lib/format.js';
import {httpError} from './lib/http-error.js';
import {notifyUnauthorized} from './lib/apiClient.js';

// Cards are private to the viewer. Playback always rechecks the referenced video version.
const props=defineProps({
  token:{type:String,required:true},
  video:{type:Object,default:null},
  segments:{type:Array,default:()=>[]},
  playbackMs:{type:Number,default:0},
  initialDueOnly:{type:Boolean,default:false}
});
const emit=defineEmits(['seek', 'open-interview', 'open-course']);

const cards=ref([]),error=ref(''),notice=ref(''),busy=ref(false),loaded=ref(false);
const selectedSegment=ref(''),question=ref(''),note=ref('');
const editing=ref(''),editText=ref('');
const json={'Content-Type':'application/json'};
async function api(path,options={}){
  const headers=new Headers(options.headers||{});headers.set('Authorization',`Bearer ${props.token}`);
  const response=await fetch(`/api/v1/learning-cards${path}`,{...options,headers,cache:'no-store'});
  if(response.status===401)notifyUnauthorized();
  // PF-LV-M1 B6: Chinese text from the error table; the body is not pasted into the page.
  if(!response.ok)throw await httpError(response);
  if(response.status===204)return null;return response.json();
}
const SOURCE_LABELS = {VIDEO_SEGMENT: '视频片段', COURSE_NOTE: '课程笔记', VIDEO_QA: '视频问答', INTERVIEW_GAP: '面试缺口'};
const dueOnly = ref(Boolean(props.initialDueOnly));
let refreshId = 0;

watch(() => props.initialDueOnly, value => {
  if (Boolean(value) && !dueOnly.value) filterDue(true);
});

async function refresh() {
  const requestId = ++refreshId;
  busy.value = true;
  error.value = '';
  try {
    const rows = await api(dueOnly.value ? '?dueOnly=true' : '');
    if (requestId !== refreshId) return;
    cards.value = rows;
    loaded.value = true;
  } catch (err) {
    if (requestId === refreshId) error.value = String(err.message || err);
  } finally {
    if (requestId === refreshId) busy.value = false;
  }
}
defineExpose({refresh});

watch(() => props.token, token => {
  refreshId++;
  cards.value = [];
  loaded.value = false;
  editing.value = editText.value = question.value = note.value = selectedSegment.value = '';
  notice.value = error.value = '';
  if (token) void refresh();
}, {immediate: true});

function filterDue(value) {
  if (value === dueOnly.value) return;
  dueOnly.value = value;
  cards.value = [];
  loaded.value = false;
  void refresh();
}

const citable=()=>props.segments.filter(s=>s.source_type==='NARRATION'||s.source_type==='VISUAL');
async function save(){
  if(!props.video||!selectedSegment.value||!note.value.trim())return;
  await run(async()=>{
    await api('',{method:'POST',headers:json,body:JSON.stringify({
      videoId:props.video.video_id,sourceVersion:props.video.source_version,
      segmentId:Number(selectedSegment.value),question:question.value.trim()||null,note:note.value.trim()})});
    selectedSegment.value='';question.value='';note.value='';
    notice.value='已保存私有学习卡。';await refresh();
  });
}
async function remove(id){await run(async()=>{await api(`/${encodeURIComponent(id)}`,{method:'DELETE'});await refresh();});}
async function backToSource(card){
  await run(async()=>{
    const src=await api(`/${encodeURIComponent(card.card_id)}/source`);
    if(src.source_status!=='AVAILABLE'){card.source_status='SOURCE_STALE';notice.value='来源已失效：版本已替换或撤回，旧片段不再可播放';return;}
    if (card.video_id !== props.video?.video_id || src.source_version !== props.video.source_version) {
      emit('open-course', {video_id: card.video_id, source_version: src.source_version, start_ms: src.start_ms});
      notice.value = '正在切换至卡片对应的课程版本并定位片段起点…';
      return;
    }
    emit('seek',src.start_ms);
    notice.value=`已回到来源 v${src.source_version} 的片段起点`;
  });
}
function beginEdit(card){editing.value=card.card_id;editText.value=card.note;}
async function saveEdit(card){
  if(!editText.value.trim())return;
  await run(async()=>{
    await api(`/${encodeURIComponent(card.card_id)}`,{method:'PUT',headers:json,
      body:JSON.stringify({expectedRevision:card.revision,question:card.question,note:editText.value.trim()})});
    editing.value='';notice.value='笔记已更新';await refresh();
  });
}
const MASTERY_LABELS=['待巩固','熟悉中','已掌握'];
async function reviewCard(card,verdict){
  await run(async()=>{
    const updated=await api(`/${encodeURIComponent(card.card_id)}/review`,{method:'POST',headers:json,body:JSON.stringify({verdict})});
    notice.value=`已记录复习（当前掌握度：${MASTERY_LABELS[updated.mastery_level??0]||'待巩固'}）`;
    await refresh();
  });
}

async function run(work){error.value='';notice.value='';busy.value=true;try{await work();}catch(e){error.value=String(e.message||e);}finally{busy.value=false;}}
</script>

<template>
  <section class="panel learning-cards" aria-label="我的私有学习卡" data-learning-cards>
    <div class="row">
      <h3>我的学习卡</h3>
      <button type="button" class="btn btn-sm" :class="{'btn-primary': !dueOnly}" :aria-pressed="!dueOnly" :disabled="busy" @click="filterDue(false)">全部</button>
      <button type="button" class="btn btn-sm" data-due-cards :class="{'btn-primary': dueOnly}" :aria-pressed="dueOnly" :disabled="busy" @click="filterDue(true)">今日待复习</button>
    </div>
    <p v-if="error" class="message bad" role="alert">{{error}}</p>
    <p v-if="notice" class="message">{{notice}}</p>

    <div v-if="video && video.status==='PUBLISHED' && citable().length" class="row">
      <label>选来源片段
        <select v-model="selectedSegment">
          <option value="">— 选择讲解/画面片段 —</option>
          <option v-for="seg in citable()" :key="seg.segment_id" :value="seg.segment_id">
            {{formatStamp(seg.start_ms)}}–{{formatStamp(seg.end_ms)}} · {{seg.source_type}}
          </option>
        </select>
      </label>
      <label>我的问题（可选）<input v-model="question" maxlength="500" placeholder="写下你自己的问题"></label>
    </div>
    <label v-if="video && video.status==='PUBLISHED'">我的笔记<textarea v-model="note" rows="2" maxlength="4000" placeholder="写下你自己的理解或待核实点"></textarea></label>
    <div class="row"><button :disabled="busy||!video||!selectedSegment||!note.trim()" @click="save">保存学习卡</button></div>

    <p v-if="loaded && !cards.length" class="muted">{{ dueOnly ? '今天的卡片已复习完。' : '还没有学习卡。可从课程笔记存卡，或选择片段写下笔记。' }}</p>
    <article v-for="card in cards" :key="card.card_id" class="segment card">
      <strong>{{ SOURCE_LABELS[card.source_kind] || '视频片段' }} · {{ card.video_id === video?.video_id ? '当前课程' : card.video_id }} · v{{card.source_version}} · {{formatStamp(card.start_ms)}}–{{formatStamp(card.end_ms)}}</strong>
      <span class="pill" :class="card.source_status==='AVAILABLE'?'ok':'stale'">{{card.source_status}}</span>
      <span class="pill">{{MASTERY_LABELS[card.mastery_level??0]||'待巩固'}} · 已复习 {{card.review_count??0}} 次</span>
      <small v-if="card.next_review_at">{{ card.is_due ? '已到期' : '下次复习' }} · {{ formatDateTime(card.next_review_at) }}</small>
      <small v-else>待首次复习</small>
      <p v-if="card.question" class="q">问题：{{card.question}}</p>
      <p v-if="card.source_kind==='INTERVIEW_GAP'" class="pf-card-gap"><span class="pf-badge pf-badge--accent">面试缺口</span><span v-if="card.interview_gap_text">{{card.interview_gap_text}}</span></p>
      <p v-if="editing!==card.card_id" class="note">笔记：{{card.note}}</p>
      <div v-else class="row"><textarea v-model="editText" rows="2" maxlength="4000"></textarea></div>
      <div class="row">
        <button :disabled="busy" @click="backToSource(card)">回到来源</button>
        <button v-if="card.interview_media_id" :disabled="busy" @click="emit('open-interview', card)">回到面试原题</button>
        <template v-if="editing===card.card_id">
          <button :disabled="busy||!editText.trim()" @click="saveEdit(card)">保存修订</button>
          <button :disabled="busy" @click="editing=''">取消</button>
        </template>
        <button v-else :disabled="busy" @click="beginEdit(card)">编辑笔记</button>
        <button :disabled="busy" @click="reviewCard(card,'AGAIN')">再练一次</button>
        <button :disabled="busy" @click="reviewCard(card,'GOOD')">记住了</button>
        <button :disabled="busy" @click="reviewCard(card,'EASY')">很熟练</button>
        <button :disabled="busy" @click="remove(card.card_id)">删除</button>
      </div>
      <small>修订 r{{card.revision}} · 来源失效时保留你的笔记</small>
    </article>
  </section>
</template>

<style scoped>
.pf-study .learning-cards { margin-block: 16px; padding: 14px; max-height: 65vh; overflow-y: auto; }
.learning-cards .card { overflow-wrap: anywhere; }
</style>
