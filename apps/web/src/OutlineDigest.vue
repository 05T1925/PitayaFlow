<script setup>
/*
 * PF-CONFIRM-02 B: an index into the per-segment boundary editor, not a second editor. One row per
 * group, flagged groups first, and a click jumps the player to the group's first segment so the
 * user can listen where a boundary is most likely wrong.
 */
import {computed} from 'vue';
import Icon from './Icon.vue';
import {formatClock,formatStamp} from './lib/format.js';
import {FLAG_LABELS,flaggedFirst,outlineDigest,pendingUnassignedCount} from './lib/outline-proposal.js';

const props=defineProps({segments:{type:Array,default:()=>[]},assignments:{type:Object,default:()=>({})},
  confirmed:{type:Boolean,default:false},revision:{type:Number,default:0},
  // PF-MR2-05 C: the editor differs from the saved boundary.
  dirty:{type:Boolean,default:false}});
const emit=defineEmits(['seek']);
const rows=computed(()=>flaggedFirst(outlineDigest(props.segments,props.assignments)));
const flagged=computed(()=>rows.value.filter(row=>row.flags.length).length);
const unassigned=computed(()=>props.segments.filter(segment=>(props.assignments[segment.id]?.kind||'unassigned')==='unassigned').length);
const pendingOutside=computed(()=>pendingUnassignedCount(props.segments,props.assignments));
function jump(row){emit('seek',{startMs:row.startMs});}
</script>

<template>
  <section class="outline-digest" aria-label="题目边界概览" data-outline-digest>
    <h3 data-outline-digest-title><Icon name="layers" />{{confirmed?`题目边界：已保存修订 ${revision}`:'题目边界：建议（尚未确认）'}}<span v-if="confirmed&&dirty" class="digest-dirty" data-outline-dirty> · 有未保存的修改</span></h3>
    <p class="muted">{{rows.length}} 组 · 未分配 {{unassigned}} 段 · 有标记 {{flagged}} 组（排在前面，点击跳播该组第一段）。概览只读，修改请在下方“调整题目边界”。</p>
    <p v-if="pendingOutside" class="digest-pending" data-outline-pending-outside>另有 {{pendingOutside}} 段待确认未归组，可手动归入：放进题组后该题会标为“待确认”，不会被判“未作答”。</p>
    <ol class="digest-list">
      <li v-for="row in rows" :key="row.id">
        <button type="button" class="digest-row" :class="{flagged:row.flags.length}" :data-digest-group="row.id" @click="jump(row)">
          <span class="digest-id">{{row.id}}</span>
          <span class="digest-time">{{formatStamp(row.startMs)}}–{{formatStamp(row.endMs)}}</span>
          <span class="digest-counts">问 {{row.questionCount}} 段 · 答 {{row.answerCount}} 段 · 回答 {{formatClock(row.answerMs)}}</span>
          <span v-for="flag in row.flags" :key="flag" class="digest-flag" :data-flag="flag">{{FLAG_LABELS[flag]}}</span>
        </button>
      </li>
    </ol>
  </section>
</template>

<style scoped>
.outline-digest { display: grid; gap: 6px; margin: 6px 0 10px; }
.outline-digest h3 { display: flex; align-items: center; gap: 6px; font-size: 13.5px; margin: 0; }
.outline-digest p { margin: 0; font-size: 12px; }
.digest-list { list-style: none; margin: 0; padding: 0; display: grid; gap: 4px; max-height: 320px; overflow: auto; }
.digest-row { display: flex; flex-wrap: wrap; align-items: center; gap: 6px 10px; width: 100%; padding: 7px 10px; border: 1px solid var(--line); border-radius: var(--radius-xs); background: var(--surface); text-align: left; font-size: 12px; cursor: pointer; }
.digest-row.flagged { border-color: var(--warn-600); }
.digest-id { font-weight: 650; }
.digest-dirty { color: var(--warn-600); font-weight: 650; }
.digest-pending { color: var(--warn-600); }
.digest-flag { padding: 2px 8px; border-radius: 99px; background: var(--warn-100); color: var(--warn-600); font-size: 11px; font-weight: 650; }
</style>
