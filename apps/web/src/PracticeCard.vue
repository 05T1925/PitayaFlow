<script setup>
import {computed} from 'vue';
import Icon from './Icon.vue';
import {formatStamp} from './lib/format.js';
import {degradationLabel} from './lib/review-degradations.js';
import contract from '../../../packages/contracts/s2-review-protocol.json';

const props=defineProps({question:{type:Object,required:true},degradations:{type:Array,default:()=>[]}});
const emit=defineEmits(['seek']);
const card=computed(()=>props.question.practice_card);
const kind=computed(()=>{
  const kinds=contract.review_draft.practice_kinds,value=card.value?.practice_kind;
  return Object.hasOwn(kinds,value)?kinds[value]:'类型未记录';
});
const source=computed(()=>(props.question.question_refs||[]).find(ref=>
  card.value?.not_repeat_of&&ref.segment_id===card.value.not_repeat_of));
const targets=computed(()=>{
  const indexes=card.value?.practice_targets,gaps=props.question.gaps||[];
  if(!Array.isArray(indexes)||indexes.length===0)return '未指向具体缺口';
  const labels=indexes.filter(index=>Number.isInteger(index)&&index>=0&&index<gaps.length)
    .map(index=>`缺口 ${index+1}「${gaps[index]}」`);
  return labels.length?labels.join('；'):'未指向具体缺口';
});
const reasons=computed(()=>props.degradations.filter(note=>note.question_id===props.question.id)
  .flatMap(note=>note.reasons||[]).filter(code=>code.startsWith('PRACTICE_')||code==='NO_ANSWER_NO_PRACTICE'||code==='INTERNAL_REFERENCE_IN_TEXT'||code==='FIELD_LABEL_IN_TEXT').map(degradationLabel));
</script>

<template>
  <div class="practice-card">
    <h5><Icon name="target" />练习卡（准备建议）</h5>
    <p><span>练习类型：</span>{{kind}}</p>
    <p><span>原题定位：</span><template v-if="source"><button class="quote-btn" @click="emit('seek',{startMs:source.start_ms})"><Icon name="play" /><span class="practice-source">{{formatStamp(source.start_ms)}} · {{source.text}}</span></button></template><template v-else>原题未记录</template></p>
    <p v-for="reason in reasons" :key="reason" class="hint"><Icon name="alert" />练习降级原因：{{reason}}</p>
    <p><span>目标：</span>{{card?.goal||'历史版本无练习卡'}}</p>
    <p><span>证据缺口：</span>{{card?.evidence_gap||'待核查'}}</p>
    <p v-if="card?.practice_targets"><span>针对缺口：</span>{{targets}}</p>
    <p><span>下一步：</span>{{card?.next_step||'待核查'}}</p>
    <p><span>准备性追问：</span>{{card?.follow_up||'待核查'}}</p>
    <p v-if="card?.follow_up_deeper"><span>答不出就问自己这条：</span>{{card.follow_up_deeper}}</p>
    <p><span>参考表达（待核查）：</span>{{card?.reference_answer||'待核查'}}</p>
    <p><span>待核查：</span>{{card?.to_verify?.join('；')||'无'}}</p>
  </div>
</template>

<style scoped>
.practice-source { min-width: 0; overflow-wrap: anywhere; }
</style>
