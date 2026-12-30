<script setup>
import {ref,watch,onBeforeUnmount,computed,nextTick} from 'vue';
import Icon from './Icon.vue';
import TimestampText from './components/TimestampText.vue';
import {questionStatusLabel} from './lib/answer-status.js';
import PracticeCard from './PracticeCard.vue';
import OutlineDigest from './OutlineDigest.vue';
import {formatStamp} from './lib/format.js';
import {stageLabel,elapsedSeconds,isActiveStatus,failureText,explainConflict} from './lib/review-stage.js';
import {proposeOutline,outlineGroupsFrom,outlineGroupsProblem,outlineRoleProblem,outlineRoleMessage,sameOutline} from './lib/outline-proposal.js';
import {practiceFeedbackLines,practiceFeedbackRevisionHint} from './lib/practice-feedback.js';
import {degradationView,DEGRADATION_LABELS} from './lib/review-degradations.js';
import {deriveQuestionView} from './lib/review-ranking.js';
import {exportFileName} from './lib/review-export.js';
import {provenanceLines,disclosureText} from './lib/review-provenance.js';
import {refRoleMarker,legacyRoleNotice,pendingAdviceNotice} from './lib/ref-roles.js';
import {RUNNING_SAVE_CONFIRM,generateBlockers} from './lib/review-readiness.js';
import {httpError} from './lib/http-error.js';
import {notifyUnauthorized} from './lib/apiClient.js';
import {copyText} from './lib/clipboard.js';
import {readPracticeDrafts,writePracticeDrafts} from './lib/practice-drafts.js';
import GapCourseLinksPanel from './features/workbench/GapCourseLinksPanel.vue';
import PracticeDiffPanel from './features/workbench/PracticeDiffPanel.vue';
import {listDemoGapCards} from './features/workbench/workbenchSource.js';
// PF-UI-05 F3: `transcriptDirty` is computed by the page that owns the transcript draft.
const props=defineProps({initialTarget:{type:Object,default:null},token:{type:String,required:true},mediaId:{type:String,required:true},mediaName:{type:String,default:''},transcript:{type:Object,default:null},transcriptDirty:{type:Boolean,default:false},demoMode:{type:Boolean,default:false}});
// PF-UI-05: the page asks before a transcript save while a review runs, and names a stale boundary.
const emit=defineEmits(['target-consumed','seek','trace','review-active','outline-binding','transcript-updated','open-course']);
const relevanceLabels={ON_TOPIC:'切题',PARTIALLY_OFF_TOPIC:'部分偏题',OFF_TOPIC:'明显答偏',UNCERTAIN:'待确认'};
const tierLabels={SOLID:'扎实',NEEDS_DEPTH:'待深入',HIGH_RISK:'高风险',INSUFFICIENT_EVIDENCE:'证据不足'};
function labelOf(map,value){return map[value]||value||'待确认';}
const outline=ref(null),assignments=ref({}),parents=ref({}),reports=ref([]),selectedId=ref(''),selectedReport=ref(null),error=ref(''),notice=ref(''),busy=ref(false);
const incrementalPlan=ref(null),incrementalPlanLoading=ref(false);
const draftOutline=ref(null),draftOutlineBusy=ref(false),saveUnknownDraft=ref(false);
const followUpAnswer=ref({}),followUpResult=ref({}),followUpHistory=ref({}),followUpBusy=ref({});
const repracticeContext=ref({}),repracticeContextBusy=ref({}),repracticeContextError=ref({});
function isReportSourceUsable(item,allowPracticeEditableWithoutSourceStale=true){
  if(!item||item.source_stale===true)return false;
  if(item.source_stale===false)return true;
  if(item.stale===false)return true;
  return allowPracticeEditableWithoutSourceStale&&item.practice_editable===true;
}
function fullOriginalAnswer(question){
  const refs=Array.isArray(question?.answer_refs)?question.answer_refs:[];
  return refs.map(ref=>String(ref?.text||'').trim()).filter(Boolean).join('\n');
}
function normalizeRepracticeCards(raw){
  const list=Array.isArray(raw?.course_cards)?raw.course_cards:Array.isArray(raw?.cards)?raw.cards:Array.isArray(raw?.learning_cards)?raw.learning_cards:Array.isArray(raw?.items)?raw.items:Array.isArray(raw)?raw:[];
  return list.map((card,idx)=>({
    card_id:card.card_id||card.id||`repractice-card-${idx+1}`,
    video_id:card.video_id||'',
    video_title:card.video_title||card.course_title||card.video_id||'公开课依据',
    source_version:Number(card.source_version)||1,
    segment_id:card.segment_id??null,
    start_ms:Number(card.start_ms??card.timestamp_ms??0),
    end_ms:Number(card.end_ms??0),
    source_status:String(card.availability||card.source_status||'AVAILABLE').toUpperCase(),
    snippet:String(card.quote||card.snippet||card.note||''),
    matched_terms:Array.isArray(card.matched_terms)?card.matched_terms:[],
  }));
}
function repracticeCardsFor(questionId){
  if(props.demoMode){
    const stored=listDemoGapCards({mediaId:props.mediaId,questionId});
    const remote=repracticeContext.value[questionId]||[];
    return stored.length?stored:remote;
  }
  return repracticeContext.value[questionId]||[];
}
async function loadRepracticeContext(questionId){
  if(!questionId||repracticeContextBusy.value[questionId])return;
  repracticeContextError.value={...repracticeContextError.value,[questionId]:''};
  if(props.demoMode||!props.token){
    const stored=listDemoGapCards({mediaId:props.mediaId,questionId});
    repracticeContext.value={
      ...repracticeContext.value,
      [questionId]:stored.length?stored:[{
        card_id:`demo-synth-${questionId}`,
        video_id:'demo-course-cache',
        video_title:'公开课合成补课依据（演示）',
        source_version:1,
        segment_id:'demo-seg-1',
        start_ms:12000,
        end_ms:32000,
        source_status:'AVAILABLE',
        snippet:'先设定本地短 TTL 与失效广播，再明确写放大与陈旧窗口上限。',
        matched_terms:['TTL','失效','写放大'],
      }],
    };
    return;
  }
  const choice=choiceSequence;
  repracticeContextBusy.value={...repracticeContextBusy.value,[questionId]:true};
  try{
    const data=await api(`/questions/${encodeURIComponent(questionId)}/repractice-context`);
    if(choice!==choiceSequence)return;
    repracticeContext.value={...repracticeContext.value,[questionId]:normalizeRepracticeCards(data)};
  }catch(failure){
    if(choice===choiceSequence)repracticeContextError.value={...repracticeContextError.value,[questionId]:failureMessage(failure)};
  }finally{
    if(choice===choiceSequence)repracticeContextBusy.value={...repracticeContextBusy.value,[questionId]:false};
  }
}
function onRepracticeCardCreated(questionId,card){
  if(props.demoMode){
    repracticeContext.value={...repracticeContext.value,[questionId]:listDemoGapCards({mediaId:props.mediaId,questionId})};
    return;
  }
  if(card)void loadRepracticeContext(questionId);
}
function openCourseFromRepracticeCard(question,card){
  if(!card?.video_id)return;
  emit('open-course',{
    video_id:card.video_id,
    video_title:card.video_title,
    source_version:card.source_version||1,
    start_ms:Number(card.start_ms)||0,
    end_ms:Number(card.end_ms)||0,
    interviewContext:{
      mediaId:props.mediaId,
      questionId:question.id,
      gapText:(question.gaps||[]).filter(Boolean).join('；').slice(0,500),
    },
  });
}
// PF-UI-05 F1: the outcome of the last boundary save, shown next to its button.
const outlineSaveStatus=ref(null);
const materials=ref([]),selection=ref({revision:0,materials:[]}),selectedMaterialIds=ref([]),pasteName=ref(''),pasteText=ref(''),practiceDraft=ref({}),practiceRevision=ref({});
const resultRef=ref(null),activeQuestion=ref(-1);
// Preparation and verification share original indices, never a rewritten stored status.
const expanded=ref(false);
const practiceConflicts=ref({});
const EMPTY_SUMMARY={preparation:[],preparation_top:[],verification:[],coverage:null,practice_coverage:null,revised_answer_coverage:null,distribution:'',conclusion:''};
const reviewSummary=computed(()=>selectedReport.value?.report?.summary||EMPTY_SUMMARY);
const reuse=computed(()=>selectedReport.value?.report?.incremental_reuse);
const reuseReasons={PRACTICE_CHANGED:'练习稿已修改',MATERIAL_CHANGED:'背景材料已变更',
  SOURCE_CHANGED:'转写或题界已变更',PROTOCOL_CHANGED:'复盘规则或模型已更新',
  CACHE_MISS:'首次生成',DEPENDENCY_CHANGED:'题目依据已变更',FULL_REFRESH:'整场重新生成'};
const coverageText=computed(()=>{
  const coverage=reviewSummary.value?.coverage;
  return coverage?`已覆盖 ${coverage.covered} 题 · 存在缺口 ${coverage.gapped} 题`:'';
});
const ranking=computed(()=>deriveQuestionView(selectedReport.value?.report?.questions||[],reviewSummary.value));
const shownQuestions=computed(()=>expanded.value?ranking.value.ranked:ranking.value.top);
const practiceEditable=computed(()=>selectedReport.value?.practice_editable===true);
// PF-HARNESS-02 F: the stage comes from the server; only the seconds tick locally.
const clock=ref(Date.now()),pollWarning=ref(false);
let poll=null,clockTimer=null;
// A session owns its requests. Within it, a later choice (including A → B → A)
// supersedes the earlier detail, even when both requests have the same task ID.
let session=new AbortController(),loadSequence=0,choiceSequence=0;
// PF-JUDGE-01 D: one expandable block, no layout rework.
const degradation=computed(()=>degradationView(selectedReport.value?.report));
// PF-PROVENANCE-01 B/C: a report either records who ran it and which rule derived the status, or it
// says that it does not. Nothing is inferred for a report that predates report_schema 4.
const reportSource=computed(()=>{
  const report=selectedReport.value?.report;
  if(!report)return {recorded:false,label:'来源未记录'};
  if(Number(report.report_schema||0)<4||!report.status_source)return {recorded:false,label:'模型与来源：未记录（旧版本报告）'};
  return {recorded:true,label:provenanceLines(report)[2]};
});
const statusSourceText=computed(()=>{
  const report=selectedReport.value?.report;
  if(!report)return '';
  if(Number(report.report_schema||0)<4||!report.status_source)return '状态来源未记录：这份报告生成于旧版本，说不出状态是谁判的。';
  return report.status_source==='server_rule'
    ? '状态由服务端按录音转写与题目边界派生，不是模型判断。'
    : `状态来源：${report.status_source}（不是服务端规则，结论需人工核对）。`;
});
// Compatibility rendering corrects old assertions without changing their stored report body.
const reportDisclosure=computed(()=>{
  return disclosureText(selectedReport.value?.report);
});
const sourceLines=computed(()=>provenanceLines(selectedReport.value?.report));
// PF-PROVENANCE-01 C: which rules produced the selected report, and whether they are still current.
const generatedBy=computed(()=>selectedReport.value?.generated_by||null);
function toggleExpanded(){
  expanded.value=!expanded.value;
  // Collapsing while scrolled deep would leave the reader looking at the footer.
  if(!expanded.value)resultRef.value?.querySelector('.review-question')?.scrollIntoView?.({block:'nearest'});
}
function generatedByLabel(item){
  if(!item||item.current!==false)return '';
  return `旧版本生成（rule ${item.rule_version}）`;
}
async function previewIncrementalPlan(){
  if(!selectedReport.value?.report||blockers.value.length||incrementalPlanLoading.value)return;
  incrementalPlanLoading.value=true;
  try{
    const planned=await api('/incremental-plan',{method:'POST'});
    if(planned&&Array.isArray(planned.reusable_question_ids)&&Array.isArray(planned.recompute_question_ids)) incrementalPlan.value=planned;
  }catch{
    // Older mock servers and pre-incremental deployments do not expose this read-only preview.
    incrementalPlan.value=null;
  }finally{incrementalPlanLoading.value=false;}
}
const runStage=computed(()=>selectedReport.value?.stage||'');
const running=computed(()=>isActiveStatus(selectedReport.value?.status));
const stageText=computed(()=>stageLabel(runStage.value));
const elapsed=computed(()=>elapsedSeconds(selectedReport.value?.stage_started_at_ms,clock.value));
function startClock(){if(clockTimer)return;clock.value=Date.now();clockTimer=setInterval(()=>{clock.value=Date.now();},1000);}
function stopClock(){if(clockTimer)clearInterval(clockTimer);clockTimer=null;}
const current=computed(()=>props.transcript&&props.transcript.revision===props.transcript.current_revision);
// PF-CONSISTENCY-01 B: the server refuses a review without a confirmed outline, because the status
// is derived from the boundary. The button says so instead of letting the user wait for a 409.
const hasOutline=computed(()=>Number(outline.value?.revision)>0);
// PF-CONFIRM-02 C: `transcript_revision` is the current one; the boundary may be bound to an older
// revision. Say so before the 409 does. A response without the field (older server) is not stale.
const boundRevision=computed(()=>outline.value?.bound_transcript_revision);
const outlineStale=computed(()=>hasOutline.value&&Number.isSafeInteger(boundRevision.value)&&
  boundRevision.value!==props.transcript?.current_revision);
// PF-MR2-05 C: the editor differs from the saved boundary (any reassignment, regrouping or parent).
const outlineDirty=computed(()=>hasOutline.value&&!sameOutline(
  outlineGroupsFrom(props.transcript?.segments,assignments.value,parents.value),outline.value?.groups));
const groupIds=computed(()=>[...new Set((props.transcript?.segments||[]).map(segment=>assignments.value[segment.id])
  .filter(item=>item?.kind==='question'&&item.group).map(item=>item.group))]);
// PF-UI-05 F3: a queued or running review of this session; any save now would make it fail.
const reviewActive=computed(()=>reports.value.some(item=>isActiveStatus(item.status))||isActiveStatus(selectedReport.value?.status));
const blockers=computed(()=>generateBlockers({current:current.value,transcriptDirty:props.transcriptDirty,outlineDirty:outlineDirty.value,
  hasOutline:hasOutline.value,outlineStale:outlineStale.value,reviewActive:reviewActive.value}));
function api(path,options){return rootApi(`/media/${props.mediaId}/review${path}`,options);}
async function rootApi(path,options={}){
  const {signal}=session;
  const headers=new Headers(options.headers||{});headers.set('Authorization',`Bearer ${props.token}`);
  const response=await fetch(`/api/v1${path}`,{...options,headers,cache:'no-store',signal});
  if(response.status===401)notifyUnauthorized();
  // PF-LV-M1 B6: the error table's Chinese text and code; the response body is not pasted into the page.
  if(!response.ok)throw await httpError(response);
  const data=response.status===204?null:await response.json();
  signal.throwIfAborted();
  return data;
}
/** An outline conflict or assignment refusal keeps its specific explanation; anything else is the failure's own text. */
function failureMessage(e){
  const named=e?.reason??e?.code;
  if(named){const specific=explainConflict(named);if(specific!==named)return specific;}
  return explainConflict(String(e?.message||e));
}
async function run(action){
  const {signal}=session;
  error.value='';notice.value='';busy.value=true;
  try{await action();}
  catch(e){if(!signal.aborted)error.value=failureMessage(e);}
  finally{if(!signal.aborted)busy.value=false;}
}
// PF-CONFIRM-02 B: one run of consecutive interviewer segments is one question; a saved outline
// still wins in applyOutline().
function defaultAssignments(){return proposeOutline(props.transcript?.segments).assignments;}
function applyOutline(){
  const value=defaultAssignments();
  parents.value={};
  if(outline.value?.revision>0){
    for(const segment of props.transcript?.segments||[])value[segment.id]={group:'',kind:'unassigned'};
    for(const group of outline.value.groups||[]){
      parents.value[group.id]=group.parent_id||'';
      for(const id of group.question_ids)value[id]={group:group.id,kind:'question'};
      for(const id of group.answer_ids)value[id]={group:group.id,kind:'answer'};
    }
  }
  assignments.value=value;
}
async function previewDraftOutline(){
  await run(async()=>{draftOutlineBusy.value=true;draftOutline.value=await api('/draft-outline');});
  draftOutlineBusy.value=false;
}
async function confirmDraftOutline(){
  await run(async()=>{draftOutlineBusy.value=true;await api('/outline/auto-confirm',{method:'POST',headers:{'Content-Type':'application/json'},body:JSON.stringify({save_unknown_as_revision:saveUnknownDraft.value})});if(saveUnknownDraft.value)emit('transcript-updated');notice.value=saveUnknownDraft.value?'已确认题界并将可推断的 UNKNOWN 句段保存为新转写修订。':'已一键确认自动预标题目边界，请核对后生成复盘。';await load();});
  draftOutlineBusy.value=false;
}
async function askFollowUp(question){
  const answer=String(followUpAnswer.value[question.id]||'').trim();
  const taskId=selectedReport.value?.task_id;
  const choice=choiceSequence;
  const currentChoice=()=>choice===choiceSequence&&selectedReport.value?.task_id===taskId;
  if(!taskId||!answer||followUpBusy.value[question.id])return;
  followUpBusy.value[question.id]=true;
  const prior=Array.isArray(followUpHistory.value[question.id])?followUpHistory.value[question.id].slice(-4):[];
  try{
    const reply=await api('/'+taskId+'/questions/'+question.id+'/follow-up',{method:'POST',headers:{'Content-Type':'application/json'},body:JSON.stringify({answer_text:answer,history:prior})});
    if(!currentChoice())return;
    followUpResult.value[question.id]=reply;
    followUpHistory.value[question.id]=[...prior,{answer,follow_up:reply?.next_follow_up||''}].slice(-4);
    if(followUpAnswer.value[question.id]?.trim()===answer)followUpAnswer.value[question.id]='';
  }
  catch(failure){if(currentChoice())error.value=failureMessage(failure);}
  finally{if(currentChoice())followUpBusy.value[question.id]=false;}
}
function seekCoveredPoint(question,point){
  if(typeof point==='string'||!point?.segment_id)return;
  const match=(question.answer_refs||[]).find(ref=>ref.segment_id===point.segment_id);
  if(match&&Number.isFinite(match.start_ms))emit('seek',{startMs:match.start_ms});
}
async function load(){if(!props.token||!props.mediaId||!props.transcript)return;
  const mediaId=props.mediaId,request=++loadSequence,choice=choiceSequence;
  const [nextOutline,nextReports,nextMaterials,nextSelection,nextPractice]=await Promise.all([
    api('/outline'),api(''),rootApi('/materials'),rootApi(`/media/${props.mediaId}/materials`),api('/practice')]);
  if(request!==loadSequence)return;
  stopPoll();
  outline.value=nextOutline;reports.value=nextReports;applyOutline();
  materials.value=nextMaterials;selection.value=nextSelection;selectedMaterialIds.value=nextSelection.materials.map(item=>item.material_id);
  restorePracticeDrafts(nextPractice);
  // PF-UI-05 F3: an unselected review that is still running is followed too, so the disabled
  // button and the save confirmation clear themselves when it ends.
  const active=nextReports.find(item=>isActiveStatus(item.status));
  if(active)beginPoll(active.task_id);
  if(choice!==choiceSequence)return;
  const target=props.initialTarget;
  if(target?.mediaId===mediaId){
    emit('target-consumed');
    const matchesCurrent=item=>item.status==='SUCCEEDED'&&isReportSourceUsable(item,true)&&
      item.source_revision===props.transcript.revision;
    const resolvedTaskId=target.taskId
      ?(nextReports.some(item=>item.task_id===target.taskId&&matchesCurrent(item))?target.taskId:null)
      :nextReports.find(matchesCurrent)?.task_id||null;
    if(current.value&&resolvedTaskId)void choose(resolvedTaskId,{...target,taskId:resolvedTaskId});
    else notice.value='输入已更新，请重新选择报告版本。';
  }else if(selectedId.value){
    if(nextReports.some(item=>item.task_id===selectedId.value))void choose(selectedId.value);
    else resetReport();
  }
}
// 沿用工作台的纯文本草稿格式，修订号单独按媒体和题目保存，旧稿按未知基线处理。
function revisionScope(){return 'practice-revisions:'+props.mediaId;}
function restorePracticeDrafts(rows){
  const stored=readPracticeDrafts(props.mediaId);
  const revisions=readPracticeDrafts(revisionScope());
  const drafts={...stored};
  const conflicts={};
  for(const {question_id:id,text,revision} of rows){
    const local=stored[id];
    const base=Number(revisions[id]);
    if(local===undefined||local===text){
      drafts[id]=text;
    }else if(!Number.isSafeInteger(base)||base!==revision){
      conflicts[id]={local,base:Number.isSafeInteger(base)?base:null};
      drafts[id]=text;
    }
  }
  practiceRevision.value=Object.fromEntries(rows.map(item=>[item.question_id,item.revision]));
  practiceDraft.value=drafts;
  practiceConflicts.value=conflicts;
}
function persistPractice(id,text){
  const stored=readPracticeDrafts(props.mediaId);
  const revisions=readPracticeDrafts(revisionScope());
  if(text===undefined){
    delete stored[id];
    delete revisions[id];
  }else{
    stored[id]=text;
    revisions[id]=String(practiceRevision.value[id]??0);
  }
  writePracticeDrafts(props.mediaId,stored);
  writePracticeDrafts(revisionScope(),revisions);
}
function resolvePractice(id,keepLocal){
  if(keepLocal)practiceDraft.value[id]=practiceConflicts.value[id].local;
  delete practiceConflicts.value[id];
  persistPractice(id,keepLocal?practiceDraft.value[id]:undefined);
}
async function pasteMaterial(){await run(async()=>{const created=await rootApi('/materials/paste',{method:'POST',headers:{'Content-Type':'application/json'},
  body:JSON.stringify({name:pasteName.value,text:pasteText.value})});
  pasteText.value='';notice.value=created.status==='ERROR'?`提取失败：${created.error}`:'私有材料已导入；请明确选择本场材料。';await load();});}
async function uploadMaterial(event){const file=event.target.files?.[0];if(!file)return;await run(async()=>{
  const body=new FormData();body.append('file',file);const created=await rootApi('/materials',{method:'POST',body});event.target.value='';
  notice.value=created.status==='ERROR'?`提取失败：${created.error}`:'私有材料已导入；请明确选择本场材料。';await load();});}
async function deleteMaterial(id){await run(async()=>{await rootApi(`/materials/${id}`,{method:'DELETE'});notice.value='材料已删除；旧报告将标为历史过期。';await load();});}
async function saveSelection(){await run(async()=>{const saved=await rootApi(`/media/${props.mediaId}/materials`,{method:'PUT',
  headers:{'Content-Type':'application/json'},body:JSON.stringify({expected_revision:selection.value.revision,material_ids:selectedMaterialIds.value})});
  selection.value=saved;notice.value='本场材料选择已保存；旧报告需重新生成。';await load();});}
async function savePractice(question){await run(async()=>{
  const detail=selectedReport.value;
  if(!detail?.practice_editable||!detail.report?.questions.includes(question))throw new Error('请重新选择报告版本');
  if(practiceConflicts.value[question.id])throw new Error('请先核对本地草稿与服务端新版');
  const submitted=practiceDraft.value[question.id];
  let saved;
  try{saved=await api(`/${detail.task_id}/practice/${question.id}`,{method:'PUT',
    headers:{'Content-Type':'application/json'},body:JSON.stringify({expected_revision:practiceRevision.value[question.id]||0,text:submitted})});
  }catch(failure){
    if(failure.status===409){
      const current=await api('/practice');
      restorePracticeDrafts(current);
      throw new Error('练习稿未覆盖，已刷新练习修订，请核对来源和正文后重试。',{cause:failure});
    }
    throw failure;
  }
  practiceRevision.value[question.id]=saved.revision;
  const currentText=practiceDraft.value[question.id];
  persistPractice(question.id,currentText===submitted?undefined:currentText);
  const entry=reports.value.find(item=>item.task_id===detail.task_id);
  if(entry)entry.stale=true;
  if(detail!==selectedReport.value)return;
  detail.stale=true;
  notice.value='文字练习稿已保存为不可变修订，可继续保存其他题；更新报告需另行生成。';
});}
// PF-MR2-05 C: replace the editor's assignments with a suggestion from the current roles. Nothing
// is saved: "保存边界修订" is still the only write.
function resuggestOutline(){
  if(!current.value){error.value='先切到最新转写修订';return;}
  assignments.value=proposeOutline(props.transcript?.segments).assignments;parents.value={};error.value='';
  notice.value='已按当前角色重新建议题目边界，尚未保存；核对后点“保存边界修订”。';
}
async function saveOutline(){
  // PF-UI-05 F3: saving now changes the input of the review that is running.
  if(reviewActive.value&&!window.confirm(RUNNING_SAVE_CONFIRM))return;
  outlineSaveStatus.value=null;
  let saved=null;
  await run(async()=>{
  if(!current.value)throw new Error('先切到最新转写修订');
  // PF-MR2-05 C: name the first segment whose role no longer fits before the server's 400 does.
  const roleProblem=outlineRoleProblem(props.transcript.segments,assignments.value);
  if(roleProblem)throw new Error(outlineRoleMessage(roleProblem));
  const groups=outlineGroupsFrom(props.transcript.segments,assignments.value,parents.value);
  if(groups.some(group=>!/^[A-Za-z0-9_-]{1,64}$/.test(group.id)))throw new Error('题组 ID 仅允许字母、数字、下划线、连字符');
  // PF-MR2-06: the rest of the server's check (shared outline-role-cases.json); a group needs a question.
  const groupProblem=outlineGroupsProblem(props.transcript.segments,groups);
  if(groupProblem?.code==='no_question')throw new Error(`题组 ${groupProblem.groupId} 没有问题段；请把至少一段面试官或待确认的句段设为它的问题，或把它的回答并入别的题组。`);
  const sentRevision=props.transcript.revision;
  saved=await api('/outline',{method:'PUT',headers:{'Content-Type':'application/json'},body:JSON.stringify({
    expected_revision:outline.value.revision,transcript_revision:sentRevision,groups})});
  const bound=Number.isSafeInteger(saved.bound_transcript_revision)?saved.bound_transcript_revision:sentRevision;
  outlineSaveStatus.value={tone:'ok',text:`题目边界修订 ${saved.revision} 已保存（绑定转写修订 ${bound}）`};
  outline.value=saved;notice.value=`题目边界已保存为修订 ${saved.revision}；请重新生成报告。`;await load();
  });
  // PF-UI-05 F1: the same explanation as the top of the column, next to the button that failed.
  if(!saved&&error.value)outlineSaveStatus.value={tone:'error',text:error.value};
}
async function generate(){await run(async()=>{
  if(!current.value)throw new Error('历史转写只读；先切到最新修订');
  if(!hasOutline.value)throw new Error('请先确认题目边界再生成复盘');
  if(outlineStale.value)throw new Error('题目边界基于旧的转写修订，请先重新保存题目边界');
  // PF-UI-05 F3: the disabled button already says why; a keyboard or stale click is refused alike.
  if(blockers.value.length)throw new Error(blockers.value[0].text);
  const choice=choiceSequence;
  const task=await api('',{method:'POST',headers:{'Idempotency-Key':crypto.randomUUID()}});
  if(choice===choiceSequence)resetReport(task.task_id);
  notice.value='逐题复盘已受理；生成来源将随结果记录，仍需人工核对。';
  beginPoll(task.task_id);
  await load();
});}
function stopPoll(){if(poll)clearInterval(poll);poll=null;pollWarning.value=false;}
function beginPoll(id){
  stopPoll();
  let pending=false;
  const handle=setInterval(async()=>{
    if(pending)return;
    pending=true;
    const choice=choiceSequence;
    try{
      const item=await api(`/${id}`);
      if(poll!==handle||item.task_id!==id)return;
      // Refresh the history even when another report was opened while this one ran.
      if(choice===choiceSequence&&selectedReport.value?.task_id===id&&running.value){
        pollWarning.value=false;selectedReport.value=item;
      }
      if(isActiveStatus(item.status))return;
      const list=await api('');
      if(poll!==handle)return;
      stopPoll();
      reports.value=list;
      const next=list.find(entry=>isActiveStatus(entry.status));
      if(next)beginPoll(next.task_id);
    }catch{
      // A dropped poll must not rewind the stage: keep the last server answer and keep counting.
      if(poll===handle&&choice===choiceSequence&&selectedId.value===id)pollWarning.value=true;
    }finally{pending=false;}
  },1500);
  poll=handle;
}
function resetReport(id=''){
  choiceSequence++;
  selectedId.value=id;selectedReport.value=null;
  incrementalPlan.value=null;
  activeQuestion.value=-1;expanded.value=false;pollWarning.value=false;
  followUpResult.value={};followUpHistory.value={};followUpAnswer.value={};followUpBusy.value={};
  repracticeContext.value={};repracticeContextBusy.value={};repracticeContextError.value={};
}
async function choose(id,target=null){
  resetReport(id);
  const choice=choiceSequence;
  error.value='';notice.value='';
  try{
    const item=await api(`/${id}`);
    if(choice!==choiceSequence)return;
    if(item.task_id!==id)throw new Error('报告版本不匹配，请刷新后重试。');
    const index=target?item.report?.questions?.findIndex(q=>q.id===target.questionId)??-1:-1;
    const allowPracticeOnly=!target?.taskId||target?.allowPracticeStale===true;
    if(target&&(!current.value||item.status!=='SUCCEEDED'||!isReportSourceUsable(item,allowPracticeOnly)||
      item.report?.source_revision!==props.transcript.revision||index<0)){
      resetReport();
      notice.value='报告已变化，请重新核对题目与输入版本。';
      return;
    }
    selectedReport.value=item;
    if(isActiveStatus(item.status))beginPoll(id);
    if(target)openQuestion(index);
  }catch(failure){
    if(choice===choiceSequence)error.value=failureMessage(failure);
  }
}
function copyReport(){return readExport(true);}
function exportReport(){return readExport(false);}
async function readExport(copy){await run(async()=>{
  const detail=selectedReport.value;
  if(!detail?.report)throw new Error('先选择报告版本');
  const response=await fetch(`/api/v1/media/${props.mediaId}/review/${detail.task_id}/export`,{
    headers:{Authorization:`Bearer ${props.token}`},cache:'no-store',signal:session.signal});
  if(detail!==selectedReport.value)return;
  if(!response.ok)throw new Error(`${copy?'复制':'导出'}失败 ${response.status}`);
  if(copy){
    const text=await response.text();
    if(detail!==selectedReport.value)return;
    const copied=await copyText(text);
    if(detail===selectedReport.value)notice.value=copied?'所选版本文字报告已复制。':'文字报告已生成，但浏览器没有允许写入剪贴板；可改用“导出所选版本文字报告”下载。';
    return;
  }
  const blob=await response.blob();
  if(detail!==selectedReport.value)return;
  const url=URL.createObjectURL(blob),link=document.createElement('a');
  link.href=url;link.download=exportFileName({mediaName:props.mediaName,createdAt:detail.created_at});
  link.click();setTimeout(()=>URL.revokeObjectURL(url),1000);
});}
// PF-MR2-05 B (D21): the comparison lines are rendered from report_json exactly as the export prints them.
function feedbackView(question){
  const report=selectedReport.value?.report;
  return {lines:practiceFeedbackLines(report,question.id),hint:practiceFeedbackRevisionHint(report,question.id,practiceRevision.value[question.id])};
}
// PF-MR2-06: the reason line leads with the server's reason for a 待确认 group, like the export.
function pendingRoleReason(question){
  return (selectedReport.value?.report?.degradations||[]).some(note=>note.question_id===question.id&&(note.reasons||[]).includes('unknown_role_in_group'));
}
// PF-MR2-07: the role was written by the server when it published the report; the page only reads it.
function roleMarker(ref){return refRoleMarker(selectedReport.value?.report,ref);}
function openQuestion(index){
  const question=selectedReport.value.report.questions[index];
  activeQuestion.value=index;
  if(!shownQuestions.value.some(entry=>entry.index===index))expanded.value=true;
  nextTick(()=>resultRef.value?.querySelector(`[data-q-index="${index+1}"]`)?.scrollIntoView?.({block:'nearest',behavior:'smooth'}));
  const first=question.question_refs?.[0];
  if(first)emit('seek',{startMs:first.start_ms});
}
function moveQuestion(delta){
  const questions=selectedReport.value?.report?.questions||[];
  if(!questions.length)return false;
  const base=activeQuestion.value<0?(delta>0?0:questions.length-1):activeQuestion.value+delta;
  const next=Math.min(questions.length-1,Math.max(0,base));
  openQuestion(next);
  return true;
}
function focusFirstQuestion(){return moveQuestion(1);}
defineExpose({moveQuestion,focusFirstQuestion});
function clearSession(){
  session.abort();loadSequence++;resetReport();stopPoll();stopClock();
}
watch(()=>[props.mediaId,props.transcript?.revision,props.transcript?.current_revision,props.token],()=>{
  clearSession();session=new AbortController();
  busy.value=false;error.value='';notice.value='';
  materials.value=[];selection.value={revision:0,materials:[]};selectedMaterialIds.value=[];
  pasteName.value='';pasteText.value='';practiceDraft.value={};practiceRevision.value={};practiceConflicts.value={};
  outline.value=null;reports.value=[];assignments.value=defaultAssignments();parents.value={};
  outlineSaveStatus.value=null;if(props.transcript)run(load);
},{immediate:true});
watch(running,value=>{if(value)startClock();else stopClock();},{immediate:true});
// PF-UI-05 F1: "已保存" stops being true as soon as the editor differs from the saved boundary.
watch(outlineDirty,dirty=>{if(dirty&&outlineSaveStatus.value?.tone==='ok')outlineSaveStatus.value=null;});
// PF-UI-05 F2/F3: the transcript column needs both facts and does not load the review itself.
watch(reviewActive,value=>emit('review-active',value),{immediate:true});
watch(()=>outline.value?{revision:Number(outline.value.revision)||0,boundTranscriptRevision:outline.value.bound_transcript_revision}:null,
  value=>emit('outline-binding',value),{immediate:true});
onBeforeUnmount(()=>{clearSession();emit('review-active',false);emit('outline-binding',null);});
</script>

<template>
  <section class="panel review">
    <div class="panel-head"><div class="panel-title"><span class="panel-icon"><Icon name="target" /></span><div><h2>逐题复盘</h2><p class="muted">全份转写 · 来源随报告记录 · 材料仅作评价背景</p></div></div><div class="panel-actions"><button class="btn btn-primary btn-sm" :disabled="busy||blockers.length>0" :title="!hasOutline?'请先确认题目边界再生成复盘':outlineStale?'题目边界基于旧的转写修订，请先重新保存题目边界':''" @click="generate"><Icon name="sparkle" />生成新报告</button><button class="btn btn-ghost btn-sm" @click="run(load)"><Icon name="refresh" />刷新</button></div></div>
    <div v-if="blockers.length" class="generate-blockers" role="status" data-generate-blockers><Icon name="info" /><div><strong>“生成新报告”暂不可用：</strong><ul><li v-for="item in blockers" :key="item.key" :data-generate-blocker="item.key">{{item.text}}</li></ul></div></div>
    <p v-if="outlineStale" class="message alert-error" role="status" data-outline-stale><Icon name="alert" /><span>题目边界基于转写修订 {{boundRevision}}，当前为 {{transcript?.current_revision}}。角色或分段改过后需要重新保存一次题目边界。</span></p>
    <p v-if="outline&&!hasOutline" class="hint outline-required" data-outline-required><Icon name="info" />还没确认题目边界：复盘按题发布，状态也从题界派生。请先在下面「调整题目边界」保存一次，再生成新报告。</p>
    <p v-if="error" class="message alert-error" role="alert"><Icon name="alert" /><span>{{error}}</span></p>
    <p v-if="notice" class="message alert-success"><Icon name="check" /><span>{{notice}}</span></p>

    <div class="draft-outline-bar" data-draft-outline>
      <div><strong>自动预标与草稿题界</strong><span v-if="draftOutline"> · {{draftOutline.groups.length}} 个题组，角色建议仅供确认</span></div>
      <div class="panel-actions"><button class="btn btn-ghost btn-sm" :disabled="draftOutlineBusy" @click="previewDraftOutline"><Icon name="sparkle" />预览自动预标</button><button v-if="draftOutline" class="btn btn-primary btn-sm" :disabled="draftOutlineBusy" @click="confirmDraftOutline"><Icon name="check" />一键确认题界</button></div>
      <p v-if="draftOutline" class="hint">AUTO_PRELABEL · 自动建议不会冒充人工确认，保存后仍可调整。</p>
      <label v-if="draftOutline" class="check-line"><input v-model="saveUnknownDraft" type="checkbox" />将可确定的 UNKNOWN 句段按预标保存为新转写修订</label>
    </div>

    <details><summary><Icon name="file" />本场私有背景材料（默认不选择）</summary><div class="details-body">
      <p class="hint"><Icon name="info" />材料不会成为“实际说了什么”的证据。选择、修订或删除后旧报告会过期。</p>
      <div class="material-form"><label class="field">材料名称<input v-model="pasteName" aria-label="材料名称" placeholder="如：岗位 JD" /></label><label class="field">粘贴文字<textarea v-model="pasteText" rows="3" aria-label="粘贴材料文字" placeholder="粘贴岗位描述、简历或项目说明"></textarea></label><button class="btn btn-ghost btn-sm" :disabled="busy||!pasteName.trim()||!pasteText.trim()" @click="pasteMaterial"><Icon name="plus" />导入粘贴材料</button><label class="btn btn-ghost btn-sm upload-btn"><Icon name="upload" />导入 TXT / MD / PDF / DOCX<input type="file" accept=".txt,.md,.pdf,.docx" @change="uploadMaterial" /></label></div>
      <div v-for="item in materials" :key="item.material_id" class="review-edit">
        <label class="check-line"><input type="checkbox" :value="item.material_id" v-model="selectedMaterialIds" :disabled="item.status!=='ACTIVE'" /><span>{{item.name}} · {{item.kind}} · 修订 {{item.revision}} · {{item.status}}</span></label>
        <span v-if="item.extraction_error" class="err-text">{{item.extraction_error}}</span><button class="btn btn-danger-ghost btn-sm" @click="deleteMaterial(item.material_id)"><Icon name="trash" /></button>
      </div>
      <div class="details-foot"><button class="btn btn-primary btn-sm" :disabled="busy" @click="saveSelection"><Icon name="check" />保存本场选择</button><small class="muted">选择修订 {{selection.revision}}</small></div>
    </div></details>

    <p v-if="outline" class="outline-meta"><Icon name="layers" />题目边界{{hasOutline?`修订 ${outline.revision}`:'尚未确认'}} · 转写修订 {{transcript?.revision}} / {{transcript?.current_revision}}<span v-if="!hasOutline" data-outline-unconfirmed> · 尚未确认题目边界，确认后才能生成复盘</span></p>

    <OutlineDigest v-if="transcript?.segments?.length" :segments="transcript.segments" :assignments="assignments" :confirmed="hasOutline" :revision="Number(outline?.revision)||0" :dirty="outlineDirty" @seek="emit('seek',$event)" />

    <details class="outline-editor" data-outline-editor><summary><Icon name="edit" />调整题目边界（同一题组 ID 可合并；另起 ID 可拆分）</summary><div class="details-body">
      <p class="hint"><Icon name="info" />角色请先在句段修订中确认。未分配句段保留在报告末尾。保存边界后需重新生成。</p>
      <div v-for="segment in transcript?.segments||[]" :key="segment.id" class="review-edit">
        <button class="quote-btn" @click="emit('seek',segment)"><Icon name="play" />{{formatStamp(segment.startMs)}} {{segment.text}}</button>
        <span class="role-pill">{{segment.role}}</span><select v-model="assignments[segment.id].kind" :aria-label="`${segment.id} 归属`">
          <option value="question">问题</option><option value="answer">回答</option><option value="unassigned">未分配</option>
        </select><input v-model="assignments[segment.id].group" :aria-label="`${segment.id} 题组`" placeholder="q-1">
      </div>
      <div v-for="group in groupIds" :key="`parent-${group}`" class="review-parent"><span>{{group}} 的追问父题（可留空）</span><input v-model="parents[group]" :aria-label="`${group} 追问父题`" placeholder="如 q-1"></div>
      <!-- PF-UI-05 F1: the footer stays at the bottom of the visible editor, and says what happened. -->
      <div class="details-foot outline-save-bar" data-outline-save-bar>
        <button class="btn btn-ghost btn-sm" :disabled="busy||!current" data-outline-resuggest @click="resuggestOutline"><Icon name="refresh" />按当前角色重新建议</button>
        <button class="btn btn-primary btn-sm" :disabled="busy||!current" @click="saveOutline"><Icon name="check" />保存边界修订</button>
        <span v-if="outlineSaveStatus" class="save-status" :class="outlineSaveStatus.tone==='error'?'is-error':'is-ok'" :role="outlineSaveStatus.tone==='error'?'alert':'status'" data-outline-save-status>{{outlineSaveStatus.text}}</span>
        <small v-else class="muted">重新建议只改上面的分配，不会自动保存</small>
      </div>
    </div></details>

    <div class="review-history"><h3>报告版本</h3><button v-for="item in reports" :key="item.task_id" @click="choose(item.task_id)">
      {{item.task_id.slice(0,8)}} · {{item.status}} · 转写 {{item.source_revision}} / 边界 {{item.outline_revision}} <strong v-if="item.stale">输入已更新</strong><span v-if="generatedByLabel(item.generated_by)" class="version-tag">{{generatedByLabel(item.generated_by)}}</span>
    </button><p v-if="!reports.length" class="muted">还没有报告版本；先确认角色与题目边界，再生成新报告。</p></div>

    <div v-if="selectedReport" ref="resultRef" class="review-result">
      <div class="panel-head"><div class="panel-title"><span class="panel-icon"><Icon name="chart" /></span><div><h3>所选版本 {{selectedId.slice(0,8)}} · {{selectedReport.status}}</h3><p class="muted">录音转写是发言来源；背景材料仅供评价。<span data-report-source>{{reportSource.label}}</span>；练习稿不是录音原话。</p></div></div><div class="panel-actions"><button v-if="selectedReport.attempt_id" class="btn btn-ghost btn-sm" @click="emit('trace',selectedReport.attempt_id)"><Icon name="chart" />查看运行追踪</button><button v-if="selectedReport.report && !blockers.length" class="btn btn-ghost btn-sm" data-incremental-plan-preview @click="previewIncrementalPlan"><Icon name="layers" />{{incrementalPlanLoading?'计算中…':'预览增量重算'}}</button><button v-if="selectedReport.report" class="btn btn-ghost btn-sm" @click="copyReport"><Icon name="copy" />复制文字报告</button><button v-if="selectedReport.report" class="btn btn-ghost btn-sm" @click="exportReport"><Icon name="download" />导出所选版本文字报告</button></div></div>
      <div v-if="selectedReport.report?.questions?.length" class="question-nav" aria-label="题目跳转">
        <button class="btn btn-ghost btn-sm" @click="moveQuestion(-1)"><Icon name="chevron" class="flip" />上一题</button>
        <span class="muted">第 {{activeQuestion<0?1:activeQuestion+1}} / {{selectedReport.report.questions.length}} 题 · Alt+↑/↓</span>
        <button class="btn btn-ghost btn-sm" @click="moveQuestion(1)">下一题<Icon name="chevron" /></button>
      </div>
      <p v-if="running" class="run-stage" role="status"><Icon name="clock" /><span v-if="stageText">{{stageText}}</span><span v-else>运行中</span><span class="run-elapsed" v-if="elapsed!==null"> · 已用 {{elapsed}} 秒</span><span v-if="pollWarning" class="run-stale"> · 连接中断，显示上次状态</span></p>
      <p v-if="selectedReport.stale" class="message alert-error"><Icon name="alert" /><span>这份报告对应旧输入（转写／题界／材料／练习已更新），请以当前修订重新生成。</span></p>
      <p v-if="generatedByLabel(generatedBy)" class="hint version-note" data-version-note><Icon name="info" /><span>{{generatedByLabel(generatedBy)}}：结论仍按当时的规则成立，不会因为规则升级而失效。</span></p>
      <p v-if="selectedReport.failure_code" class="message alert-error"><Icon name="alert" /><span>失败：{{failureText(selectedReport.failure_code)}}（{{selectedReport.failure_code}}）</span></p>
      <template v-if="selectedReport.report">
        <div class="report-provenance" data-provenance><p v-for="line in sourceLines" :key="line" class="hint">{{line}}</p></div>
        <details v-if="reuse" data-incremental-reuse>
          <summary>沿用 {{reuse.reusable_question_ids.length}} 题，重新生成 {{reuse.recompute_question_ids.length}} 题</summary>
          <p v-if="reuse.reusable_question_ids.length" class="hint">沿用原报告 · {{reuse.reusable_question_ids.join('、')}}</p>
          <p v-for="id in reuse.recompute_question_ids" :key="id" class="hint">{{id}} · {{reuseReasons[reuse.invalidation_reasons[id]] || '重新生成'}}</p>
        </details>
        <section v-if="incrementalPlan" class="hint incremental-plan-preview" data-incremental-plan>
          <strong>预计复用 {{incrementalPlan.reusable_question_ids.length}} 题 / 重算 {{incrementalPlan.recompute_question_ids.length}} 题</strong>
          <p v-for="id in incrementalPlan.recompute_question_ids" :key="id">{{id}} · {{reuseReasons[incrementalPlan.invalidation_reasons?.[id]] || '输入依赖已变更'}}</p>
        </section>
        <div class="report-meta"><span><Icon name="file" />来源 {{selectedReport.report.source_id}}</span><span><Icon name="clock" />转写 r{{selectedReport.report.source_revision}}</span><span><Icon name="users" />角色 r{{selectedReport.report.speaker_revision}}</span><span><Icon name="layers" />边界 r{{selectedReport.report.outline_revision}}</span></div>
        <p class="hint"><Icon name="shield" />所选材料版本：<span v-for="item in selectedReport.report.materials||[]" :key="item.material_id">{{item.name||item.material_id.slice(0,8)}} r{{item.revision}}；</span><span v-if="!selectedReport.report.materials?.length">无</span></p>
        <details v-if="degradation.items.length||degradation.summary" class="degradation-details">
          <summary><Icon name="alert" />有降级：{{degradation.summary}}</summary>
          <ul v-if="degradation.items.length">
            <li v-for="item in degradation.items" :key="`${item.questionId}-${item.label}`">
              <strong>{{item.label}}</strong><span v-for="(reason,index) in item.reasons" :key="reason.code">{{reason.text}}<span v-if="index<item.reasons.length-1">；</span></span><span v-if="item.droppedRefs"> · 丢弃引用 {{item.droppedRefs}} 条</span><span v-if="item.droppedPoints"> · 丢弃覆盖点 {{item.droppedPoints}} 条</span>
            </li>
          </ul>
          <p>报告按剩余证据生成；没有列出的题组没有降级。</p>
        </details>
        <p class="review-conclusion" data-review-conclusion><Icon name="target" />{{reviewSummary.conclusion}}</p>
        <div class="review-summary">
          <p class="review-distribution" data-status-distribution>{{reviewSummary.distribution}}</p>
          <p class="review-coverage" data-coverage>{{coverageText}}</p>
          <p v-if="reviewSummary.practice_coverage?.text" class="review-practice-coverage" data-practice-coverage>{{reviewSummary.practice_coverage.text}}</p>
          <p v-if="reviewSummary.revised_answer_coverage?.text" class="review-revised-coverage" data-revised-coverage>{{reviewSummary.revised_answer_coverage.text}}</p>
        </div>
        <p class="hint status-source" :class="{'source-unknown':!reportSource.recorded}" data-status-source><Icon name="shield" />{{statusSourceText}}</p>
        <p class="hint status-note"><Icon name="info" />轨 A 作答状态仅描述录音中的事实作答情况，由服务端按转写与题界确定性派生；轨 B 的 AI 质量诊断、追问教练与准备建议均标为 AI_SUGGESTION，供回听核对与练习参考，不代表客观事实或评分。</p>
        <div v-if="ranking.verification.length" class="review-more" data-verification>
          <strong>先核对（{{ranking.verification.length}} 题）</strong>
          <button v-for="{index} in ranking.verification" :key="index" class="btn btn-ghost btn-sm" :data-verification-question="index+1" :aria-label="`核对 Q${index+1}`" @click="openQuestion(index)"><Icon name="play" />Q{{index+1}}</button>
        </div>
        <article v-for="({question,index}) in shownQuestions" :key="question.id" class="review-question" :class="{'is-active-question':activeQuestion===index}" :data-q-index="index+1">
          <h4><span class="q-index">Q{{index+1}}</span><span class="status-badge" :class="question.status">{{questionStatusLabel(question.status)}}</span><small v-if="question.parent_id">追问 {{question.parent_id}}</small></h4>
          <p v-if="legacyRoleNotice(selectedReport.report,question)" class="hint legacy-role-notice" data-legacy-role-notice>{{legacyRoleNotice(selectedReport.report,question)}}</p>
          <h5><Icon name="message" />原问题</h5><button class="quote-btn" v-for="ref in question.question_refs" :key="ref.segment_id" data-ref-list="question" :data-ref-id="ref.segment_id" @click="emit('seek',{startMs:ref.start_ms})"><Icon name="play" />{{formatStamp(ref.start_ms)}} <span data-ref-text>{{ref.text}}</span><span v-if="roleMarker(ref)" class="role-pending" data-role-pending>{{roleMarker(ref)}}</span></button>
          <h5><Icon name="message" />原回答</h5><button class="quote-btn" v-for="ref in question.answer_refs" :key="ref.segment_id" data-ref-list="answer" :data-ref-id="ref.segment_id" @click="emit('seek',{startMs:ref.start_ms})"><Icon name="play" />{{formatStamp(ref.start_ms)}} <span data-ref-text>{{ref.text}}</span><span v-if="roleMarker(ref)" class="role-pending" data-role-pending>{{roleMarker(ref)}}</span></button>
          <div class="qa-grid"><div class="qa-box covered"><span class="qa-label">已覆盖</span><span v-if="question.covered_points?.length"><template v-for="(point,pointIndex) in question.covered_points" :key="typeof point==='string'?`${pointIndex}:${point}`:`${pointIndex}:${point.segment_id}`"><button v-if="typeof point!=='string'&&point.segment_id" class="quote-btn compact" @click="seekCoveredPoint(question,point)">{{point.summary}} <small>{{point.segment_id}}</small></button><span v-else class="quote-text">{{typeof point==='string'?point:point.summary}}</span></template></span><span v-else>暂无可确认条目</span></div><div class="qa-box gap"><span class="qa-label">缺口</span><span>{{question.gaps.join('；')||'暂无可确认缺口'}}</span></div></div>
          <section v-if="question.quality_diagnosis?.ai_label==='AI_SUGGESTION'" class="quality-diagnosis" data-quality-diagnosis><h5><Icon name="sparkle" />AI 诊断建议（非客观事实评分）</h5><p>考察意图：{{question.quality_diagnosis.question_intent}}</p><p>答偏提示：{{labelOf(relevanceLabels,question.quality_diagnosis.relevance_flag)}} · 分档：{{labelOf(tierLabels,question.quality_diagnosis.diagnostic_tier)}}</p><p>技术风险：{{(Array.isArray(question.quality_diagnosis.technical_risks)?question.quality_diagnosis.technical_risks:[]).join('；')||'无'}}</p><p>STAR 缺口：{{(Array.isArray(question.quality_diagnosis.star_gaps)?question.quality_diagnosis.star_gaps:[]).join('；')||'无'}}</p><small>{{question.quality_diagnosis.disclaimer}}</small></section>
          <p class="reason-line"><Icon name="info" /><span>原因：<strong v-if="pendingRoleReason(question)" data-pending-role-reason>{{DEGRADATION_LABELS.unknown_role_in_group}}；</strong><TimestampText :text="question.reason" @seek="emit('seek',{startMs:$event})" /></span></p><p class="advice-line"><Icon name="sparkle" />准备建议（非原话）：{{question.advice||'本题暂无准备建议'}}</p>
          <template v-if="question.material_background?.length"><h5><Icon name="file" />材料背景（非发言证据）</h5><p class="bg-quote" v-for="source in question.material_background" :key="`${source.material_id}-${source.revision}`">{{source.material_id.slice(0,8)}} r{{source.revision}}：{{source.quote}}</p></template>
          <p v-if="pendingAdviceNotice(question)" class="pending-advice" data-pending-advice>{{pendingAdviceNotice(question)}}</p>
          <PracticeCard :question="question" :degradations="selectedReport.report.degradations" @seek="emit('seek',$event)" />
          <h5><Icon name="edit" />文字新版回答（练习稿，断言待核查）</h5><p class="revised-answer"><TimestampText v-if="question.revised_answer?.trim()" :text="question.revised_answer" @seek="emit('seek',{startMs:$event})" /><span v-else>本次生成未包含文字新版回答</span></p>
          <section class="pf-repractice-workbench" :data-repractice-workbench="question.id" aria-label="补课再练三列工作区">
            <div class="pf-repractice-col" data-repractice-col="fact">
              <header class="pf-repractice-col__head">
                <strong>原始录音（事实）</strong>
                <span class="pf-badge pf-badge--neutral" :data-repractice-status="question.status">{{questionStatusLabel(question.status)}}</span>
              </header>
              <p v-if="fullOriginalAnswer(question)" class="pf-repractice-original" data-repractice-original-answer>{{fullOriginalAnswer(question)}}</p>
              <p v-else class="muted" data-repractice-original-answer>原录音本题暂无考生回答片段</p>
              <ul v-if="question.gaps?.length" class="pf-plain-list">
                <li v-for="(g,gIdx) in question.gaps" :key="gIdx">{{g}}</li>
              </ul>
            </div>

            <div class="pf-repractice-col" data-repractice-col="evidence">
              <header class="pf-repractice-col__head">
                <strong>公开课补课依据</strong>
                <button
                  type="button"
                  class="btn btn-ghost btn-sm"
                  :disabled="repracticeContextBusy[question.id]"
                  :data-load-repractice-context="question.id"
                  @click="loadRepracticeContext(question.id)"
                >
                  {{repracticeContextBusy[question.id]?'加载中…':'加载补课卡'}}
                </button>
              </header>
              <p v-if="repracticeContextError[question.id]" class="message alert-error" role="alert">{{repracticeContextError[question.id]}}</p>
              <ul v-if="repracticeCardsFor(question.id).length" class="pf-repractice-cards" data-repractice-cards>
                <li v-for="card in repracticeCardsFor(question.id)" :key="card.card_id" class="pf-repractice-card" :data-repractice-card-status="card.source_status">
                  <div class="pf-repractice-card__top">
                    <strong>{{card.video_title}}</strong>
                    <span class="pf-badge" :class="card.source_status==='SOURCE_STALE'?'pf-badge--warn':'pf-badge--ok'">
                      {{card.source_status==='SOURCE_STALE'?'来源已变 · SOURCE_STALE':'依据有效 · AVAILABLE'}}
                    </span>
                  </div>
                  <p v-if="card.snippet" class="muted">{{card.snippet}}</p>
                  <button
                    v-if="card.video_id"
                    type="button"
                    class="pf-time-pill pf-tabular"
                    :data-repractice-card-jump="card.card_id"
                    @click="openCourseFromRepracticeCard(question,card)"
                  >
                    ▶ {{formatStamp(card.start_ms||0)}} 去精读该课
                  </button>
                </li>
              </ul>
              <p v-else class="muted">点击「加载补课卡」读取关联公开课复习卡，或在下方原地定位补课片段。</p>
              <GapCourseLinksPanel
                v-if="question.gaps?.length"
                :media-id="mediaId"
                :question-id="question.id"
                :question-text="question.question_refs?.[0]?.text||question.title||''"
                :gaps="question.gaps"
                :token="token"
                :demo-mode="demoMode"
                :is-real="!demoMode"
                :allow-demo-save="true"
                @open-course="emit('open-course',$event)"
                @card-created="onRepracticeCardCreated(question.id,$event)"
              />
            </div>

            <div class="pf-repractice-col" data-repractice-col="practice">
              <header class="pf-repractice-col__head">
                <strong>新版练习与条件核验</strong>
                <small class="muted">不打综合分</small>
              </header>
              <section v-if="practiceConflicts[question.id]" :data-practice-revision-conflict="question.id" role="status">
                <p>服务端新版 r{{practiceRevision[question.id]}} 与本地草稿（{{practiceConflicts[question.id].base===null?'基线未知':'基于 r'+practiceConflicts[question.id].base}}）不同。下方编辑框显示服务端正文。</p>
                <p class="hint">本地草稿：{{practiceConflicts[question.id].local||'（空白）'}}</p>
                <div class="row">
                  <button type="button" class="btn btn-sm" @click="resolvePractice(question.id,true)">保留本地草稿</button>
                  <button type="button" class="btn btn-sm" @click="resolvePractice(question.id,false)">采用服务端新版</button>
                </div>
              </section>
              <label class="field">编辑我的文字练习稿<textarea v-model="practiceDraft[question.id]" :readonly="!!practiceConflicts[question.id]" @input="persistPractice(question.id,$event.target.value)" rows="3" :aria-label="`${question.id} 文字练习稿`" :placeholder="question.revised_answer"></textarea></label>
              <div class="practice-foot"><button class="btn btn-primary btn-sm" :disabled="busy||!practiceEditable||!!practiceConflicts[question.id]||!practiceDraft[question.id]?.trim()" @click="savePractice(question)"><Icon name="check" />保存练习稿修订 {{practiceRevision[question.id]||0}}</button></div>
              <PracticeDiffPanel
                :media-id="mediaId"
                :question-id="question.id"
                :original-answer="fullOriginalAnswer(question)"
                :revised-answer="practiceDraft[question.id]||''"
                :gaps="question.gaps||[]"
                :token="token"
                :demo-mode="demoMode"
                :is-real="!demoMode"
                :show-repractice-check="true"
                :reference-cards="repracticeCardsFor(question.id)"
              />
            </div>
          </section>
          <section class="follow-up-coach" data-follow-up-coach><h5><Icon name="message" />模拟追问教练 <small>AI 建议</small></h5><ol v-if="Array.isArray(followUpHistory[question.id])&&followUpHistory[question.id].length" class="follow-up-history"><li v-for="(turn,turnIndex) in followUpHistory[question.id]" :key="turnIndex"><span>我：{{turn.answer}}</span><em v-if="turn.follow_up">追问：{{turn.follow_up}}</em></li></ol><textarea v-model="followUpAnswer[question.id]" rows="2" placeholder="输入你的练习回答"></textarea><button class="btn btn-ghost btn-sm" :disabled="followUpBusy[question.id]||!followUpAnswer[question.id]?.trim()" @click="askFollowUp(question)">发送练习回答</button><div v-if="followUpResult[question.id]" class="hint"><strong>第 {{followUpResult[question.id].turn_index||1}} 轮 · {{followUpResult[question.id].next_follow_up}}</strong><p>{{(Array.isArray(followUpResult[question.id].coaching_points)?followUpResult[question.id].coaching_points:[]).join('；')}}</p><small>{{followUpResult[question.id].disclaimer}}</small></div></section>
          <div v-if="feedbackView(question).lines.length||feedbackView(question).hint" class="practice-feedback" :data-practice-feedback="question.id">
            <p v-for="(line,lineIndex) in feedbackView(question).lines" :key="lineIndex" :class="lineIndex===0?'practice-feedback-head':'practice-feedback-line'">{{line}}</p>
            <p v-if="feedbackView(question).hint" class="hint" data-practice-feedback-stale><Icon name="info" />{{feedbackView(question).hint}}</p>
          </div>
        </article>
        <div v-if="ranking.rest.length" class="review-more">
          <button class="btn btn-ghost btn-sm" data-toggle-all @click="toggleExpanded"><Icon name="layers" />{{expanded?(ranking.top.length?`只看文字准备前 ${ranking.top.length} 题`:'收起全部题目'):`展开全部（${ranking.total} 题）`}}</button>
        </div>
        <div class="unassigned-block"><h4>未分配／待确认</h4><button class="quote-btn" v-for="ref in selectedReport.report.unassigned_refs" :key="ref.segment_id" data-ref-list="unassigned" :data-ref-id="ref.segment_id" @click="emit('seek',{startMs:ref.start_ms})"><Icon name="play" />{{formatStamp(ref.start_ms)}} <span data-ref-text>{{ref.text}}</span><span v-if="roleMarker(ref)" class="role-pending" data-role-pending>{{roleMarker(ref)}}</span></button></div>
        <p class="hint report-footer" data-report-footer><Icon name="info" />{{reportDisclosure}}</p>
      </template>
    </div>
  </section>
</template>
