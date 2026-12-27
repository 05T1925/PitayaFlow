<script setup>
/*
 * PF-CONFIRM-02 A: one row per machine speaker, so a 401-segment recording takes two choices instead
 * of 401. It only shows totals and a listen button; it never suggests who the interviewer is, and
 * "应用到草稿" only rewrites the draft — saving stays with the existing "保存为新修订" button.
 */
import {computed,ref,watch} from 'vue';
import Icon from './Icon.vue';
import {formatClock,formatStamp} from './lib/format.js';
import {speakerSummary} from './lib/speaker-map.js';

const props=defineProps({segments:{type:Array,default:()=>[]},editable:{type:Boolean,default:true}});
const emit=defineEmits(['apply','seek']);
const ROLE_LABELS={ME:'我',INTERVIEWER:'面试官',UNKNOWN:'待确认'};
const summary=computed(()=>speakerSummary(props.segments));
// Only a change in who-has-which-role resets the choices; editing text must not.
const signature=computed(()=>summary.value.map(item=>`${item.speakerId}:${item.roles.ME}/${item.roles.INTERVIEWER}/${item.roles.UNKNOWN}`).join('|'));
const choices=ref({});
function currentRole(item){
  const roles=Object.entries(item.roles).filter(([,count])=>count>0);
  return roles.length===1?roles[0][0]:'';
}
watch(signature,()=>{choices.value=Object.fromEntries(summary.value.map(item=>[item.speakerId,currentRole(item)]));},{immediate:true});
const pending=computed(()=>Object.fromEntries(Object.entries(choices.value).filter(([,role])=>role)));
const changed=computed(()=>summary.value.some(item=>choices.value[item.speakerId]&&choices.value[item.speakerId]!==currentRole(item)));
function label(item){return item.speakerId||'未标注说话人';}
function current(item){
  return Object.entries(item.roles).filter(([,count])=>count>0).map(([role,count])=>`${ROLE_LABELS[role]} ${count}`).join(' · ');
}
function listen(item){
  const segment=props.segments.find(entry=>entry.id===item.longestIds[0]);
  if(segment)emit('seek',segment);
}
function apply(){emit('apply',{...pending.value});}
</script>

<template>
  <section class="speaker-map" aria-label="按说话人批量映射角色" data-speaker-map>
    <div class="speaker-map-head">
      <h3><Icon name="users" />按说话人设定角色</h3>
      <p class="muted">机器只区分说话人编号；谁是面试官由你试听后决定。应用后只改下方草稿，仍需“保存为新修订”。</p>
    </div>
    <div v-for="item in summary" :key="item.speakerId" class="speaker-row" :data-speaker="item.speakerId">
      <div class="speaker-facts">
        <strong>{{label(item)}}</strong>
        <span>{{item.count}} 段 · 共 {{formatClock(item.durationMs)}} · 首次 {{formatStamp(item.firstStartMs)}}</span>
        <small class="muted">当前：{{current(item)}}</small>
      </div>
      <button type="button" class="btn btn-ghost btn-sm" :disabled="!item.longestIds.length" :aria-label="`试听 ${label(item)} 最长一段`" @click="listen(item)"><Icon name="play" />试听</button>
      <label class="field inline">角色<select v-model="choices[item.speakerId]" :aria-label="`${label(item)} 的角色`" :disabled="!editable">
        <option value="">保持现状</option><option value="INTERVIEWER">面试官</option><option value="ME">我</option><option value="UNKNOWN">待确认</option>
      </select></label>
    </div>
    <div class="speaker-map-foot">
      <button type="button" class="btn btn-ghost btn-sm" :disabled="!editable||!changed" data-apply-speaker-map @click="apply"><Icon name="check" />应用到草稿</button>
    </div>
  </section>
</template>

<style scoped>
.speaker-map { display: grid; gap: 8px; padding: 12px 0 14px; border-bottom: 1px solid var(--line); margin-bottom: 10px; }
.speaker-map-head h3 { display: flex; align-items: center; gap: 6px; font-size: 13.5px; margin: 0; }
.speaker-map-head p { margin: 4px 0 0; font-size: 12px; }
.speaker-row { display: grid; grid-template-columns: minmax(0, 1fr) auto auto; gap: 8px 12px; align-items: center; padding: 8px 0; border-top: 1px solid var(--line); font-size: 12.5px; }
.speaker-facts { display: grid; gap: 2px; min-width: 0; }
.speaker-row .field { white-space: nowrap; }
.speaker-row select { padding: 6px 8px; border: 1px solid var(--line-strong); border-radius: var(--radius-xs); background: var(--surface); font-size: 12px; }
.speaker-map-foot { display: flex; align-items: center; gap: 10px; }
</style>
