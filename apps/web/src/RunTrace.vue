<script setup>
import {computed,onBeforeUnmount,onMounted,ref,watch} from 'vue';
import Icon from './Icon.vue';
import {formatStamp} from './lib/format.js';
import {httpError} from './lib/http-error.js';
import {notifyUnauthorized} from './lib/apiClient.js';

const props=defineProps({token:{type:String,required:true},attemptId:{type:String,required:true}});
const emit=defineEmits(['back']);
const state=ref('loading'),meta=ref(null),spans=ref([]),errorText=ref(''),compact=ref(false);
let query=null;

const errorCount=computed(()=>meta.value?.error_count??spans.value.filter(span=>span.status==='error').length);
const hasError=computed(()=>errorCount.value>0);

function syncCompact(){compact.value=!!query?.matches;}

async function load(){
  state.value='loading';errorText.value='';meta.value=null;spans.value=[];
  const attemptId=props.attemptId;
  try{
    const response=await fetch(`/api/v1/attempts/${encodeURIComponent(attemptId)}/trace`,{
      headers:{Authorization:`Bearer ${props.token}`},cache:'no-store',
    });
    if(response.status===401)notifyUnauthorized();
    if(attemptId!==props.attemptId)return;
    if(response.status===404){
      // A 404 is the documented "no trace" answer; it is not an error state and never an empty
      // array pretending success.
      state.value='empty';
      return;
    }
    if(!response.ok){
      // PF-LV-M1 B6: Chinese text plus code; the body is not pasted into the page.
      const failure=await httpError(response);
      if(attemptId!==props.attemptId)return;
      errorText.value=failure.message;
      state.value='error';
      return;
    }
    const data=await response.json();
    meta.value=data.meta||null;
    spans.value=Array.isArray(data.spans)?data.spans:[];
    state.value=spans.value.length?'ready':'empty';
  }catch(error){
    if(attemptId!==props.attemptId)return;
    errorText.value=String(error.message||error);
    state.value='error';
  }
}

watch(()=>[props.token,props.attemptId],load,{immediate:true});
onMounted(()=>{
  query=globalThis.matchMedia?.('(max-width: 600px)')??null;
  syncCompact();
  query?.addEventListener?.('change',syncCompact);
});
onBeforeUnmount(()=>query?.removeEventListener?.('change',syncCompact));

function durationOf(span){return Number.isFinite(span.duration_ms)?`${span.duration_ms} ms`:'—';}
</script>

<template>
  <section class="trace-shell" :class="{'is-compact':compact}" aria-labelledby="trace-title">
    <header class="trace-head">
      <button type="button" class="btn btn-ghost btn-sm" @click="emit('back')"><Icon name="arrow" />返回</button>
      <div class="trace-heading">
        <h1 id="trace-title">运行追踪</h1>
        <p class="muted">只读 · attempt {{attemptId.slice(0,8)}} · 只含结构与计数，不含任何正文</p>
      </div>
    </header>

    <p v-if="state==='loading'" class="message" role="status"><Icon name="loader" />正在读取追踪…</p>

    <section v-else-if="state==='error'" class="panel state-block" role="alert">
      <span class="state-icon state-icon-danger"><Icon name="alert" :size="24" /></span>
      <div class="state-copy">
        <h2>追踪读取失败</h2>
        <p>{{errorText}}</p>
        <p class="muted">这不代表该 attempt 没有运行，只表示追踪暂时读不到；可以重试。</p>
      </div>
      <div class="state-actions"><button class="btn btn-primary btn-sm" @click="load"><Icon name="refresh" />重试</button></div>
    </section>

    <section v-else-if="state==='empty'" class="panel state-block" role="status">
      <span class="state-icon"><Icon name="clock" :size="24" /></span>
      <div class="state-copy">
        <h2>该 attempt 未记录追踪</h2>
        <p>可能原因：运行时未开启 <code>PF_TRACE_FILE</code>，或该 attempt 早于追踪上线。</p>
        <p class="muted">追踪只记录步骤名称、耗时与状态；没有追踪不代表复盘内容不存在。</p>
      </div>
    </section>

    <template v-else>
      <section class="trace-summary" aria-label="attempt 摘要">
        <div class="trace-stat"><span>步骤</span><strong>{{meta?.span_count??spans.length}}</strong></div>
        <div class="trace-stat"><span>工具</span><strong>{{meta?.tool_count??0}}</strong></div>
        <div class="trace-stat"><span>模型调用</span><strong>{{meta?.model_count??0}}</strong></div>
        <div class="trace-stat"><span>总耗时</span><strong>{{meta?.total_ms??0}} ms</strong></div>
        <div class="trace-stat" :class="{'is-error':hasError}"><span>错误</span><strong>{{errorCount}}</strong></div>
      </section>

      <ol class="trace-list" aria-label="运行时间线">
        <li v-for="span in spans" :key="span.seq" class="trace-row" :class="{'is-error':span.status==='error'}">
          <span class="trace-time">{{formatStamp(span.at_ms||0,{millis:true})}}</span>
          <span class="trace-type">{{span.type}}</span>
          <span class="trace-name">{{span.name}}</span>
          <span class="trace-duration">{{durationOf(span)}}</span>
          <span class="trace-status">{{span.status}}</span>
          <span v-if="span.error_code" class="trace-code">{{span.error_code}}</span>
        </li>
      </ol>
      <p class="trace-foot muted">仅显示 type · name · duration · status；提示词、转写、工具入参与返回正文均未写入追踪。</p>
    </template>
  </section>
</template>
