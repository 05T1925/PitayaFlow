<script setup>
/*
 * PF-UI-03 B: overlay only. The timeline math lives in lib/danmaku.js; this
 * component decides what is visible, assigns lanes and renders CSS animation.
 * It never captures pointer events and never polls with setInterval.
 */
import {computed,onBeforeUnmount,onMounted,ref,watch} from 'vue';
import {assignLanes,densityCap,visibleAt,DANMAKU_TRAIL_MS} from '../lib/danmaku.js';

const props=defineProps({
  items:{type:Array,default:()=>[]},
  currentMs:{type:Number,default:0},
  density:{type:String,default:'medium'}, // low | medium | high
  paused:{type:Boolean,default:false},
  // PF-UI-04 C: 用户偏好“始终减少动效”优先于系统设置，单独作为显式 prop。
  forceReducedMotion:{type:Boolean,default:false},
});
const emit=defineEmits(['stats']);
const root=ref(null);
const compact=ref(false);
const prefersReduced=ref(false);
const stageWidth=ref(640);
const limits={low:5,medium:10,high:18};
const limit=computed(()=>limits[props.density]??limits.medium);
const reduced=computed(()=>prefersReduced.value||props.forceReducedMotion);
// 密度同时决定轨道数：少 3 / 中 6 / 多 8（窄屏减半取整）。
const laneCount=computed(()=>{
  const map=compact.value?{low:2,medium:3,high:4}:{low:3,medium:6,high:8};
  return map[props.density]??map.medium;
});
// PF-S3-02: items arrive as /danmu/window pages; the loader keeps [currentMs - trail, currentMs]
// loaded with the same constant, so what is shown is always inside what was fetched.
const visible=computed(()=>visibleAt(props.items,props.currentMs,{lead:0,trail:DANMAKU_TRAIL_MS}));
const capped=computed(()=>densityCap(visible.value,limit.value));
const layout=computed(()=>assignLanes(capped.value,{
  lanes:laneCount.value,
  widthPx:stageWidth.value,
  speedPxPerMs:compact.value?0.09:0.12,
  charWidthPx:compact.value?12:14,
}));
const staticItems=computed(()=>capped.value.slice(-6));

let compactQuery=null,reducedQuery=null,resizeObserver=null;
function syncCompact(){compact.value=!!compactQuery?.matches;}
function syncReduced(){prefersReduced.value=!!reducedQuery?.matches;}
function measure(){
  const width=root.value?.clientWidth||root.value?.parentElement?.clientWidth;
  if(Number.isFinite(width)&&width>0)stageWidth.value=width;
}
onMounted(()=>{
  if(typeof window==='undefined')return;
  compactQuery=window.matchMedia?.('(max-width: 768px)')||null;
  reducedQuery=window.matchMedia?.('(prefers-reduced-motion: reduce)')||null;
  syncCompact();syncReduced();
  compactQuery?.addEventListener?.('change',syncCompact);
  reducedQuery?.addEventListener?.('change',syncReduced);
  if(typeof ResizeObserver!=='undefined'&&root.value){
    resizeObserver=new ResizeObserver(()=>measure());
    resizeObserver.observe(root.value);
  }
  measure();
});
onBeforeUnmount(()=>{
  compactQuery?.removeEventListener?.('change',syncCompact);
  reducedQuery?.removeEventListener?.('change',syncReduced);
  resizeObserver?.disconnect();
});
watch(layout,value=>{
  emit('stats',{
    visible:visible.value.length,
    capped:capped.value.length,
    placed:value.placed.length,
    overflow:value.overflow.length,
    lanes:value.lanes.length,
  });
},{immediate:true});
function laneTop(index){return `${index*(compact.value?22:30)}px`;}
</script>

<template>
  <div ref="root" class="danmaku-overlay" :class="{'is-compact':compact,'is-static':reduced,'is-paused':paused}" aria-hidden="true">
    <ul v-if="reduced" class="danmaku-static">
      <li v-for="entry in staticItems" :key="entry.danmu_id">{{entry.text}}</li>
    </ul>
    <template v-else>
      <div v-for="(lane,index) in layout.lanes" :key="`lane-${index}`" class="danmaku-lane" :style="{top:laneTop(index)}">
        <span v-for="entry in lane" :key="entry.danmu_id" class="danmaku-item" :style="{animationDuration:`${entry.durationMs}ms`}">{{entry.text}}</span>
      </div>
    </template>
  </div>
</template>
