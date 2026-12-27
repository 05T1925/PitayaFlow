import {afterEach,expect,test,vi} from 'vitest';
import {createApp,nextTick} from 'vue';
import ReviewPanel from './ReviewPanel.vue';
import {readFileSync} from 'node:fs';
import {resolve} from 'node:path';

let app;
async function settle(){for(let i=0;i<20;i++){await Promise.resolve();await nextTick();}}
afterEach(()=>{app?.unmount();app=null;vi.unstubAllGlobals();vi.restoreAllMocks();vi.useRealTimers();});
test('selected report shows all questions, stale label and safe original text with seek',async()=>{
  const mediaId='11111111-1111-4111-8111-111111111111',taskId='22222222-2222-4222-8222-222222222222';
  const original='<img src=x onerror=alert(1)>';
  const transcript={revision:2,current_revision:2,segments:[
    {id:'q1',startMs:100,endMs:200,text:'Question 1',role:'INTERVIEWER'},
    {id:'a1',startMs:210,endMs:400,text:original,role:'ME'},
    {id:'q2',startMs:500,endMs:600,text:'Question 2',role:'INTERVIEWER'},
    {id:'a2',startMs:610,endMs:900,text:'Answer 2',role:'ME'}]};
  const reference=(segment)=>({segment_id:segment.id,start_ms:segment.startMs,end_ms:segment.endMs,text:segment.text});
  const report={source_id:'source',source_revision:1,speaker_revision:1,outline_revision:0,synthetic_model:true,
    incremental_reuse:{reusable_question_ids:['q-1'],recompute_question_ids:['q-2'],invalidation_reasons:{'q-2':'PRACTICE_CHANGED'}},
    materials:[{material_id:'33333333-3333-4333-8333-333333333333',revision:1,name:'合成 JD'}],
    questions:[{id:'q-1',question_refs:[reference(transcript.segments[0])],answer_refs:[reference(transcript.segments[1])],
      status:'insufficient_evidence',covered_points:['原回答已记录'],gaps:['缺少量化结果'],reason:'证据不足，无法评价',advice:'核对原话',
      material_background:[{material_id:'33333333-3333-4333-8333-333333333333',revision:1,quote:'合成背景引用'}],
      practice_card:{goal:'清楚表达',evidence_gap:'待核查',next_step:'练习',follow_up:'如何验证结果？',reference_answer:'请补充可核实证据',to_verify:[]},revised_answer:'文字练习'},
      {id:'q-2',question_refs:[reference(transcript.segments[2])],answer_refs:[reference(transcript.segments[3])],
      status:'await_confirmation',covered_points:[],gaps:[],reason:'说话人角色待确认',advice:'核对原话'}],unassigned_refs:[]};
  report.summary={verification:[0,1],preparation:[],preparation_top:[],coverage:{covered:1,gapped:1},
    practice_coverage:{available:0,total:2,text:'有练习建议 0／2 题；本次生成未包含练习建议'},
    revised_answer_coverage:{with_text:1,total:2,text:'文字新版回答 1/2 题'},
    distribution:'2 题：待确认 2',conclusion:'全部题目需先核对原文、角色与题目边界；暂无可推荐的文字准备题。'};
  vi.stubGlobal('fetch',vi.fn(async url=>{
    const path=String(url),body=path.endsWith('/outline')?{revision:0,groups:[]}:
      path.endsWith('/materials')&&path.includes(`/media/${mediaId}/`)?{revision:0,materials:[]}:
      path.endsWith('/materials')||path.endsWith('/practice')?[]:
      path.endsWith(`/${taskId}`)?{task_id:taskId,status:'SUCCEEDED',stale:true,report}:
      [{task_id:taskId,status:'SUCCEEDED',source_revision:1,outline_revision:0,stale:true}];
    return {ok:true,json:async()=>body};
  }));
  const seek=vi.fn();document.body.innerHTML='<div id="review-test"></div>';
  app=createApp(ReviewPanel,{token:'fixture-token',mediaId,transcript,onSeek:seek});app.mount('#review-test');await settle();
  document.querySelector('.review-history button').click();await settle();
  document.querySelector('[data-verification-question="1"]').click();await settle();
  expect(document.querySelectorAll('.review-question')).toHaveLength(2);
  expect(document.body.textContent).toContain('这份报告对应旧输入');
  expect(document.body.textContent).toContain('无法评价');
  expect(document.body.textContent).toContain('待确认');
  expect(document.body.textContent).toContain('缺少量化结果');
  expect(document.body.textContent).toContain('如何验证结果？');
  expect(document.body.textContent).toContain('请补充可核实证据');
  expect(document.body.textContent).toContain('合成背景引用');
  expect(document.querySelector('[data-incremental-reuse]').textContent).toContain('q-2 · 练习稿已修改');
  expect([...document.querySelectorAll('.review-question h5')].filter(item=>item.textContent.includes('材料背景'))).toHaveLength(1);
  expect(document.body.textContent).toContain('本次生成未包含文字新版回答');
  expect(document.querySelector('[data-practice-coverage]').textContent).toContain('本次生成未包含练习建议');
  expect(document.querySelector('[data-revised-coverage]').textContent).toBe('文字新版回答 1/2 题');
  expect(document.body.textContent).toContain(original);expect(document.querySelector('img')).toBeNull();
  document.querySelector('.review-question button').click();expect(seek).toHaveBeenCalledWith({startMs:100});
});
test('incremental plan preview shows reuse and recompute counts and degrades on old mocks',async()=>{
  const mediaId='11111111-1111-4111-8111-111111111111',taskId='22222222-2222-4222-8222-222222222222';
  const transcript={revision:1,current_revision:1,segments:[]};
  const report={source_id:'source',source_revision:1,speaker_revision:1,outline_revision:1,materials:[],questions:[],unassigned_refs:[],summary:{preparation:[],preparation_top:[],verification:[],coverage:null,practice_coverage:null,revised_answer_coverage:null,distribution:'',conclusion:''}};
  const calls=[];
  vi.stubGlobal('fetch',vi.fn(async(url,options={})=>{
    const path=String(url);calls.push({path,method:options.method||'GET'});
    if(path.endsWith('/outline'))return {ok:true,status:200,json:async()=>({revision:1,groups:[]})};
    if(path.endsWith('/media/'+mediaId+'/materials'))return {ok:true,status:200,json:async()=>({revision:0,materials:[]})};
    if(path.endsWith('/materials')||path.endsWith('/practice'))return {ok:true,status:200,json:async()=>[]};
    if(path.endsWith('/incremental-plan'))return {ok:true,status:200,json:async()=>({reusable_question_ids:['q-1'],recompute_question_ids:['q-2'],invalidation_reasons:{'q-2':'SOURCE_CHANGED'}})};
    if(path.endsWith('/'+taskId))return {ok:true,status:200,json:async()=>({task_id:taskId,status:'SUCCEEDED',stale:false,report})};
    return {ok:true,status:200,json:async()=>[{task_id:taskId,status:'SUCCEEDED',source_revision:1,outline_revision:1,stale:false}]};
  }));
  document.body.innerHTML='<div id="review-plan-test"></div>';
  app=createApp(ReviewPanel,{token:'fixture-token',mediaId,transcript});app.mount('#review-plan-test');await settle();
  document.querySelector('.review-history button').click();await settle();
  document.querySelector('[data-incremental-plan-preview]').click();await settle();
  expect(document.querySelector('[data-incremental-plan]').textContent).toContain('预计复用 1 题 / 重算 1 题');
  expect(document.querySelector('[data-incremental-plan]').textContent).toContain('q-2 · 转写或题界已变更');
  expect(calls.some(call=>call.path.endsWith('/incremental-plan')&&call.method==='POST')).toBe(true);
});
test('material selection and practice text are explicit versioned writes',async()=>{
  const mediaId='11111111-1111-4111-8111-111111111111',materialId='33333333-3333-4333-8333-333333333333',taskId='22222222-2222-4222-8222-222222222222';
  const writes=[],exportedText='Synthetic report export';let selection={revision:0,materials:[]};
  const clipboardWrite=vi.fn();vi.stubGlobal('navigator',{clipboard:{writeText:clipboardWrite}});
  const report={materials:[],questions:[{id:'q-1',question_refs:[{segment_id:'q1',start_ms:0,end_ms:100,text:'Question'}],
    answer_refs:[{segment_id:'a1',start_ms:100,end_ms:200,text:'Answer'}],covered_points:[],gaps:[],status:'reviewed',reason:'check',advice:'practice',
    material_background:[],practice_card:{goal:'表达',evidence_gap:'未核查',next_step:'练习',to_verify:['事实']},revised_answer:'建议文字'}],unassigned_refs:[]};
  report.summary={verification:[0],preparation:[],preparation_top:[],coverage:{covered:0,gapped:0},distribution:'',conclusion:''};
  vi.stubGlobal('fetch',vi.fn(async (url,options={})=>{
    const path=String(url);if(path.endsWith('/export'))return {ok:true,status:200,text:async()=>exportedText};
    if(options.method==='PUT'){writes.push({path,body:JSON.parse(options.body)});
      if(path.endsWith('/materials'))selection={revision:1,materials:[{material_id:materialId,revision:1,sha256:'hash'}]};
      return {ok:true,status:200,json:async()=>path.endsWith('/materials')?selection:{question_id:'q-1',revision:1,text:'我的新稿'}};}
    const body=path.endsWith('/outline')?{revision:0,groups:[]}:
      path.endsWith(`/media/${mediaId}/materials`)?selection:
      path.endsWith('/materials')?[{material_id:materialId,name:'合成 JD',kind:'PASTE',revision:1,status:'ACTIVE'}]:
      path.endsWith('/practice')?[]:
      path.endsWith(`/${taskId}`)?{task_id:taskId,status:'SUCCEEDED',stale:false,practice_editable:true,report}:
      [{task_id:taskId,status:'SUCCEEDED',source_revision:1,outline_revision:0,stale:false}];
    return {ok:true,status:200,json:async()=>body};
  }));
  document.body.innerHTML='<div id="review-test"></div>';
  app=createApp(ReviewPanel,{token:'fixture-token',mediaId,transcript:{revision:1,current_revision:1,segments:[
    {id:'q1',startMs:0,endMs:100,text:'Question',role:'INTERVIEWER'},
    {id:'a1',startMs:100,endMs:200,text:'Answer',role:'ME'}]}});app.mount('#review-test');await settle();
  document.querySelector('details').open=true;await settle();
  const check=document.querySelector('input[type=checkbox]');expect(check).not.toBeNull();check.click();await settle();
  [...document.querySelectorAll('button')].find(item=>item.textContent.includes('保存本场选择')).click();await settle();
  expect(writes[0].body).toEqual({expected_revision:0,material_ids:[materialId]});
  document.querySelector('.review-history button').click();await settle();
  document.querySelector('[data-verification-question="1"]').click();await settle();
  const field=document.querySelector('textarea[aria-label="q-1 文字练习稿"]');field.value='我的新稿';field.dispatchEvent(new Event('input',{bubbles:true}));await settle();
  [...document.querySelectorAll('button')].find(item=>item.textContent.includes('保存练习稿修订')).click();await settle();
  expect(writes[1].body).toEqual({expected_revision:0,text:'我的新稿'});
  expect(document.body.textContent).toContain('这份报告对应旧输入');
  [...document.querySelectorAll('button')].find(item=>item.textContent.includes('复制文字报告')).click();await settle();
  expect(clipboardWrite).toHaveBeenCalledWith(exportedText);
  expect(fetch).toHaveBeenCalledWith(`/api/v1/media/${mediaId}/review/${taskId}/export`,
    expect.objectContaining({headers:{Authorization:'Bearer fixture-token'},cache:'no-store'}));
});
test('running review shows the server stage, counts seconds, and keeps the stage when a poll drops',async()=>{
  vi.useFakeTimers({shouldAdvanceTime:true});
  const mediaId='11111111-1111-4111-8111-111111111111',taskId='22222222-2222-4222-8222-222222222222';
  const startedAt=Date.now()-3_000;
  let failDetail=false;
  const transcript={revision:1,current_revision:1,segments:[
    {id:'q1',startMs:0,endMs:100,text:'Question',role:'INTERVIEWER'},
    {id:'a1',startMs:100,endMs:200,text:'Answer',role:'ME'}]};
  vi.stubGlobal('fetch',vi.fn(async url=>{
    const path=String(url);
    if(path.endsWith(`/${taskId}`)&&failDetail)throw new Error('network down');
    const body=path.endsWith('/outline')?{revision:0,groups:[]}:
      path.endsWith('/materials')?[]:
      path.endsWith('/practice')?[]:
      path.endsWith(`/${taskId}`)?{task_id:taskId,status:'RUNNING',stale:false,stage:'working',stage_started_at_ms:startedAt}:
      [{task_id:taskId,status:'RUNNING',source_revision:1,outline_revision:0,stale:false}];
    return {ok:true,json:async()=>body};
  }));
  document.body.innerHTML='<div id="review-test"></div>';
  app=createApp(ReviewPanel,{token:'fixture-token',mediaId,transcript});app.mount('#review-test');await settle();
  document.querySelector('.review-history button').click();await settle();
  expect(document.querySelector('.run-stage').textContent).toContain('读取转写 · 生成中');
  expect(document.querySelector('.run-stage').textContent).toMatch(/已用 \d+ 秒/);
  const before=document.querySelector('.run-stage').textContent;
  failDetail=true;
  await vi.advanceTimersByTimeAsync(1_600);await settle();
  const after=document.querySelector('.run-stage').textContent;
  expect(after).toContain('读取转写 · 生成中');
  expect(after).toContain('连接中断，显示上次状态');
  expect(after).not.toBe(before);
  failDetail=false;
  await vi.advanceTimersByTimeAsync(1_600);await settle();
  expect(document.querySelector('.run-stage').textContent).not.toContain('连接中断');
  app?.unmount();app=null;vi.useRealTimers();
});

test('degradations expand into per-question reasons with the server wording',async()=>{
  const mediaId='11111111-1111-4111-8111-111111111111',taskId='22222222-2222-4222-8222-222222222222';
  const transcript={revision:1,current_revision:1,segments:[
    {id:'q1',startMs:0,endMs:100,text:'Question 1',role:'INTERVIEWER'},
    {id:'a1',startMs:110,endMs:300,text:'Answer 1',role:'ME'}]};
  const ref=segment=>({segment_id:segment.id,start_ms:segment.startMs,end_ms:segment.endMs,text:segment.text});
  const report={source_id:'source',source_revision:1,speaker_revision:1,outline_revision:1,report_schema:2,synthetic_model:true,
    materials:[],refs_dropped:3,points_dropped:1,uncovered_segments:2,
    questions:[{id:'q-1',question_refs:[ref(transcript.segments[0])],answer_refs:[ref(transcript.segments[1])],
      status:'insufficient_evidence',covered_points:[],gaps:[],reason:'证据不足',advice:'核对原话'}],
    degradations:[
      {question_id:'q-1',status:'insufficient_evidence',dropped_question_refs:0,dropped_answer_refs:2,dropped_points:1,
        reasons:['coverage_ungrounded','no_grounded_coverage']},
      {question_id:'unassigned',status:'',dropped_question_refs:1,dropped_answer_refs:0,dropped_points:0,reasons:['segment_unknown']}],
    unassigned_refs:[]};
  vi.stubGlobal('fetch',vi.fn(async url=>{
    const path=String(url),body=path.endsWith('/outline')?{revision:1,groups:[]}:
      path.endsWith('/materials')||path.endsWith('/practice')?[]:
      path.endsWith(`/${taskId}`)?{task_id:taskId,status:'SUCCEEDED',stale:false,report}:
      [{task_id:taskId,status:'SUCCEEDED',source_revision:1,outline_revision:1,stale:false}];
    return {ok:true,json:async()=>body};
  }));
  document.body.innerHTML='<div id="review-degradation-test"></div>';
  app=createApp(ReviewPanel,{token:'fixture-token',mediaId,transcript,onSeek:vi.fn()});app.mount('#review-degradation-test');await settle();
  document.querySelector('.review-history button').click();await settle();
  const details=document.querySelector('.degradation-details');
  expect(details).not.toBeNull();
  expect(details.open).toBe(false);
  expect(details.querySelector('summary').textContent).toContain('有降级：3 条引用未通过校验，1 条覆盖点无原话锚点，2 段未归入题目，2 个题组有降级');
  const text=details.textContent;
  expect(text).toContain('Q1');
  expect(text).toContain('覆盖点没有原话锚点，已丢弃该条');
  expect(text).toContain('覆盖点全部未通过原话锚定，覆盖为空');
  expect(text).toContain('丢弃引用 2 条');
  expect(text).toContain('丢弃覆盖点 1 条');
  expect(text).toContain('未分配段落');
  expect(text).toContain('引用了转写里不存在的段落');
});

test('the five derived statuses get Chinese labels and never claim the answer was good',async()=>{
  const mediaId='11111111-1111-4111-8111-111111111111',taskId='22222222-2222-4222-8222-222222222222';
  const transcript={revision:1,current_revision:1,segments:[
    {id:'q1',startMs:0,endMs:100,text:'Question 1',role:'INTERVIEWER'},
    {id:'a1',startMs:110,endMs:300,text:'Answer 1',role:'ME'}]};
  const ref={segment_id:'a1',start_ms:110,end_ms:300,text:'Answer 1'};
  const statuses=['no_answer','uncertain','declined','too_brief','answered'];
  const report={source_id:'source',source_revision:1,speaker_revision:1,outline_revision:1,report_schema:3,synthetic_model:true,
    materials:[],questions:statuses.map((status,index)=>({id:`q-${index+1}`,question_refs:[],answer_refs:[ref],
      status,covered_points:[],gaps:['缺少量化结果'],reason:'状态来自转写',advice:'补一个具体例子'})),unassigned_refs:[]};
  report.summary={verification:[1],preparation:[0,2,3,4],preparation_top:[0,2,3],coverage:{covered:0,gapped:5},distribution:'',conclusion:''};
  vi.stubGlobal('fetch',vi.fn(async url=>{
    const path=String(url),body=path.endsWith('/outline')?{revision:1,groups:[]}:
      path.endsWith('/materials')||path.endsWith('/practice')?[]:
      path.endsWith(`/${taskId}`)?{task_id:taskId,status:'SUCCEEDED',stale:false,report}:
      [{task_id:taskId,status:'SUCCEEDED',source_revision:1,outline_revision:1,stale:false}];
    return {ok:true,json:async()=>body};
  }));
  document.body.innerHTML='<div id="review-status-test"></div>';
  app=createApp(ReviewPanel,{token:'fixture-token',mediaId,transcript,onSeek:vi.fn()});app.mount('#review-status-test');await settle();
  document.querySelector('.review-history button').click();await settle();
  // Only preparation candidates occupy the first three; uncertain has its own entry.
  expect(document.querySelectorAll('.review-question')).toHaveLength(3);
  expect([...document.querySelectorAll('.review-question')].map(item=>item.dataset.qIndex)).toEqual(['1','3','4']);
  const first=document.body.textContent;
  expect(first).toContain('未作答');
  expect(first).toContain('待确认');
  expect(first).toContain('明确表示未接触');
  expect(first).toContain('展开全部（5 题）');
  document.querySelector('[data-toggle-all]').click();await settle();
  expect(document.querySelectorAll('.review-question')).toHaveLength(5);
  const text=document.body.textContent;
  for(const label of ['未作答','待确认','明确表示未接触','回答过短','有作答']) expect(text).toContain(label);
  expect(document.querySelector('.status-note').textContent).toBe('轨 A 作答状态仅描述录音中的事实作答情况，由服务端按转写与题界确定性派生；轨 B 的 AI 质量诊断、追问教练与准备建议均标为 AI_SUGGESTION，供回听核对与练习参考，不代表客观事实或评分。');
  expect(text).not.toContain('是否答到点上请看');
  expect(text).not.toContain('是否答到点上，看每题');
  expect(text).toContain('不代表客观事实或评分');
  expect(text).not.toContain('通过');
  // the answered question exists in the full list (it is just not on the first screen)
  expect(document.querySelectorAll('.status-badge.answered')).toHaveLength(1);
  document.querySelector('[data-toggle-all]').click();await settle();
  expect(document.querySelectorAll('.review-question')).toHaveLength(3);
  expect(document.querySelectorAll('.status-badge.answered')).toHaveLength(0);
});
test('a review needs a confirmed outline before the button works',async()=>{
  const mediaId='11111111-1111-4111-8111-111111111111';
  const transcript={revision:1,current_revision:1,segments:[
    {id:'q1',startMs:0,endMs:100,text:'Question',role:'INTERVIEWER'},
    {id:'a1',startMs:100,endMs:200,text:'Answer',role:'ME'}]};
  const outlineRevisions=[0,1];
  for(const revision of outlineRevisions){
    const posted=[];
    vi.stubGlobal('fetch',vi.fn(async (url,options={})=>{
      const path=String(url);
      if(options.method==='POST'){posted.push(path);return {ok:true,status:202,json:async()=>({task_id:'x',status:'QUEUED'})};}
      const body=path.endsWith('/outline')?{revision,groups:[]}:
        path.endsWith('/materials')||path.endsWith('/practice')?[]:[];
      return {ok:true,status:200,json:async()=>body};
    }));
    document.body.innerHTML='<div id="review-outline-test"></div>';
    app=createApp(ReviewPanel,{token:'fixture-token',mediaId,transcript});app.mount('#review-outline-test');await settle();
    const generate=[...document.querySelectorAll('button')].find(item=>item.textContent.includes('生成新报告'));
    expect(generate.disabled).toBe(revision===0);
    if(revision===0){
      expect(document.querySelector('[data-outline-required]').textContent).toContain('还没确认题目边界');
      expect(generate.title).toContain('请先确认题目边界再生成复盘');
      generate.click();await settle();
      expect(posted).toHaveLength(0);
    }else{
      expect(document.querySelector('[data-outline-required]')).toBeNull();
      generate.click();await settle();
      expect(posted[0]).toContain(`/media/${mediaId}/review`);
    }
    app?.unmount();app=null;
  }
});
test('provenance is shown from the report, and an old report says it was not recorded',async()=>{
  const mediaId='11111111-1111-4111-8111-111111111111',taskId='22222222-2222-4222-8222-222222222222';
  const transcript={revision:1,current_revision:1,segments:[
    {id:'q1',startMs:0,endMs:100,text:'Question',role:'INTERVIEWER'},
    {id:'a1',startMs:100,endMs:200,text:'Answer',role:'ME'}]};
  const ref={segment_id:'a1',start_ms:100,end_ms:200,text:'Answer'};
  const question={id:'q-1',question_refs:[],answer_refs:[ref],status:'answered',covered_points:[],gaps:[],reason:'',advice:''};
  const reports=[
    {task_id:taskId,status:'SUCCEEDED',stale:false,generated_by:{rule_version:'question-review-2',model_version:'pf-scripted-s2-2',tool_version:'read-review-transcript-2',current:false},
      report:{source_id:'source',source_revision:1,speaker_revision:1,outline_revision:1,report_schema:3,synthetic_model:true,
        materials:[],questions:[question],unassigned_refs:[]}},
    {task_id:'33333333-3333-4333-8333-333333333333',status:'SUCCEEDED',stale:false,
      generated_by:{rule_version:'question-review-3',model_version:'pf-scripted-s2-2',tool_version:'read-review-transcript-3',current:true},
      report:{source_id:'source',source_revision:1,speaker_revision:1,outline_revision:1,report_schema:4,synthetic_model:false,
        provider_observed:'deepseek-official',model_observed:'deepseek-chat',status_source:'server_rule',model_calls:7,
        materials:[],questions:[question],unassigned_refs:[]}}
  ];
  const readSummary={verification:[],preparation:[0],preparation_top:[0],
    coverage:{covered:0,gapped:0},distribution:'1 题：有作答 1',conclusion:'全部题目都有作答，不代表全部答对；可按缺口与准备建议写文字准备稿；文字准备优先 Q1。'};
  expect(reports[0].report).not.toHaveProperty('summary'); // Stored legacy report; read endpoint adds it.
  let selected=reports[0];
  vi.stubGlobal('fetch',vi.fn(async url=>{
    const path=String(url),body=path.endsWith('/outline')?{revision:1,groups:[]}:
      path.endsWith('/materials')||path.endsWith('/practice')?[]:
      path.endsWith('/'+selected.task_id)?{...selected,report:{...selected.report,summary:readSummary}}:
      reports.map(item=>({...item,report:undefined}));
    return {ok:true,json:async()=>body};
  }));
  document.body.innerHTML='<div id="review-provenance-test"></div>';
  app=createApp(ReviewPanel,{token:'fixture-token',mediaId,transcript});app.mount('#review-provenance-test');await settle();
  // an old report: neutral labels only, never the red banner, and nothing is guessed
  document.querySelector('.review-history button').click();await settle();
  expect(document.querySelector('[data-report-source]').textContent).toContain('未记录');
  expect(document.querySelector('[data-status-source]').textContent).toContain('状态来源未记录');
  expect(document.body.textContent).toContain('旧版本生成（rule question-review-2）');
  expect(document.querySelector('[data-review-conclusion]').textContent).toContain('文字准备优先 Q1');
  expect(document.body.textContent).not.toContain('这份报告对应旧输入');
  // Schema 4 stored request configuration as observed: retain the identifiers with a correction.
  selected=reports[1];
  await [...document.querySelectorAll('.review-history button')][1].click();await settle();
  const source=document.querySelector('[data-report-source]').textContent;
  expect(source).toContain('旧版标识，非响应观测');
  expect(document.body.textContent).toContain('旧版披露纠正');
  expect(source).toContain('provider deepseek-official');
  expect(source).toContain('model deepseek-chat');
  expect(document.querySelector('[data-status-source]').textContent).toContain('状态由服务端按录音转写与题目边界派生');
  expect(document.querySelector('[data-version-note]')).toBeNull();
  expect(document.body.textContent).not.toContain('这份报告对应旧输入');
});

test('the summary is a distribution plus a conclusion, and the export has a readable name',async()=>{
  const mediaId='11111111-1111-4111-8111-111111111111',taskId='22222222-2222-4222-8222-222222222222';
  const transcript={revision:1,current_revision:1,segments:[
    {id:'q1',startMs:0,endMs:100,text:'Question',role:'INTERVIEWER'},
    {id:'a1',startMs:100,endMs:200,text:'Answer',role:'ME'}]};
  const ref={segment_id:'a1',start_ms:100,end_ms:200,text:'Answer'};
  const question=(index,status)=>({id:`q-${index}`,question_refs:[],answer_refs:[ref],status,covered_points:[],gaps:[],reason:'',advice:''});
  const report={source_id:'source',source_revision:1,speaker_revision:1,outline_revision:1,report_schema:4,synthetic_model:true,
    provider_observed:'pf-scripted',model_observed:'pf-scripted',status_source:'server_rule',model_calls:4,disclosure:'合成夹具声明',
    materials:[],questions:[question(1,'too_brief'),question(2,'no_answer'),question(3,'too_brief')],unassigned_refs:[]};
  report.summary={verification:[],preparation:[0,1,2],preparation_top:[0,1,2],coverage:{covered:0,gapped:0},
    distribution:'3 题：未作答 1 · 过短 2',conclusion:'3 题里 1 题未作答、2 题过短；文字准备优先 Q1、Q2、Q3。'};
  const downloads=[];
  const anchor=globalThis.HTMLAnchorElement;
  const click=anchor.prototype.click;
  anchor.prototype.click=function(){downloads.push(this.download);};
  URL.createObjectURL=()=>'blob:fixture';
  URL.revokeObjectURL=()=>{};
  vi.stubGlobal('fetch',vi.fn(async url=>{
    const path=String(url);
    if(path.endsWith('/export'))return {ok:true,blob:async()=>new Blob(['report text']),text:async()=>'report text'};
    const body=path.endsWith('/outline')?{revision:1,groups:[]}:
      path.endsWith('/materials')||path.endsWith('/practice')?[]:
      path.endsWith(`/${taskId}`)?{task_id:taskId,status:'SUCCEEDED',stale:false,created_at:'2026-11-12T02:00:00Z',
        generated_by:{rule_version:'question-review-3',model_version:'pf-scripted-s2-2',tool_version:'read-review-transcript-3',current:true},report}:
      [{task_id:taskId,status:'SUCCEEDED',source_revision:1,outline_revision:1,stale:false}];
    return {ok:true,json:async()=>body};
  }));
  document.body.innerHTML='<div id="review-summary-test"></div>';
  app=createApp(ReviewPanel,{token:'fixture-token',mediaId,mediaName:'字节跳动二面.m4a',transcript});app.mount('#review-summary-test');await settle();
  document.querySelector('.review-history button').click();await settle();
  // one number per meaning: the states are the questions, coverage is a separate line
  expect(document.querySelector('[data-status-distribution]').textContent).toBe('3 题：未作答 1 · 过短 2');
  expect(document.querySelector('[data-coverage]').textContent).toBe('已覆盖 0 题 · 存在缺口 0 题');
  expect(document.querySelector('[data-review-conclusion]').textContent).toContain('3 题里 1 题未作答、2 题过短；文字准备优先 Q1、Q2、Q3。');
  expect(document.querySelector('.review-summary').textContent).not.toContain('有作答 0');
  await [...document.querySelectorAll('button')].find(item=>item.textContent.includes('导出所选版本文字报告')).click();
  await settle();
  expect(downloads).toEqual(['字节跳动二面-复盘-20261112.txt']);
  anchor.prototype.click=click;
});

const DATE_CASES=JSON.parse(readFileSync(resolve('packages/contracts/review-date-cases.json'),'utf8'));

async function mountR3(statuses,{createdAt,listCreatedAt,status='SUCCEEDED',stage,stageStartedAtMs,
  preparation=[],verification=[],conclusion=''}={}){
  const taskId='r3-report',mediaId='r3-media',seek=vi.fn();
  const questions=statuses.map((status,index)=>({
    id:`q-${index+1}`,status,gaps:Array(index).fill('合成缺口'),covered_points:[],reason:'合成原因',advice:'合成准备建议',
    question_refs:[{segment_id:`s-${index}`,text:`合成问题 ${index+1}`,start_ms:index*1000,end_ms:index*1000+100}],
    answer_refs:[],
  }));
  vi.stubGlobal('fetch',vi.fn(async url=>{
    const path=String(url);
    if(path.endsWith('/export'))return {ok:true,blob:async()=>new Blob(['synthetic API mock export'])};
    const body=path.endsWith('/outline')?{revision:1,groups:[]}:
      path.endsWith(`/media/${mediaId}/materials`)?{revision:0,materials:[]}:
      path.endsWith('/materials')||path.endsWith('/practice')?[]:
      path.endsWith(`/${taskId}`)?{task_id:taskId,status,created_at:createdAt,stage,stage_started_at_ms:stageStartedAtMs,
        report:status==='SUCCEEDED'?{questions,materials:[],unassigned_refs:[],summary:{preparation,verification,
          preparation_top:preparation.slice(0,3),coverage:{covered:0,gapped:0},distribution:'',conclusion}}:null}:
      [{task_id:taskId,status,created_at:listCreatedAt}];
    return {ok:true,json:async()=>body};
  }));
  document.body.innerHTML='<div id="report-r3"></div>';
  app=createApp(ReviewPanel,{token:'synthetic-only',mediaId,mediaName:'合成录音.wav',
    transcript:{revision:1,current_revision:1,segments:[]},onSeek:seek});
  const vm=app.mount('#report-r3');await settle();
  document.querySelector('.review-history button').click();await settle();
  return {vm,seek};
}

test('verification stays separate and navigation opens a hidden original index smaller than the top count',async()=>{
  const {vm,seek}=await mountR3(['uncertain','answered','declined','no_answer','too_brief'],
    {preparation:[4,3,2,1],verification:[0]});
  const visible=()=>[...document.querySelectorAll('.review-question')].map(item=>Number(item.dataset.qIndex));
  expect(visible()).toEqual([5,4,3]);
  expect(document.querySelector('[data-verification]').textContent).toContain('先核对（1 题）');
  expect(document.querySelector('[data-verification-question="1"]')).not.toBeNull();
  vm.focusFirstQuestion();await settle();
  expect(visible()).toHaveLength(5);
  expect(document.querySelector('.is-active-question').dataset.qIndex).toBe('1');
  document.querySelector('[data-toggle-all]').click();await settle();
  expect(visible()).toEqual([5,4,3]);
  vm.moveQuestion(1);await settle();
  expect(document.querySelector('.is-active-question').dataset.qIndex).toBe('2');
  expect(visible()).toHaveLength(5);
  vm.moveQuestion(-1);await settle();
  expect(document.querySelector('.is-active-question').dataset.qIndex).toBe('1');
  for(let index=0;index<5;index++){
    document.querySelector(`[data-q-index="${index+1}"] .quote-btn`).click();
    expect(seek).toHaveBeenLastCalledWith({startMs:index*1000});
    vm.moveQuestion(1);await settle();
  }
  document.querySelector('[data-toggle-all]').click();await settle();
  document.querySelector('[data-verification-question="1"]').click();await settle();
  expect(visible()).toHaveLength(5);
  expect(seek).toHaveBeenLastCalledWith({startMs:0});
});

test('all verification questions have a count, original-number entries and accessible cards, not fake preparation',async()=>{
  const {seek}=await mountR3(['uncertain',undefined,'reviewed'],
    {preparation:[],verification:[0,1,2],conclusion:'全部题目需先核对原文、角色与题目边界；暂无可推荐的文字准备题。'});
  expect(document.querySelector('[data-review-conclusion]').textContent).toContain('暂无可推荐的文字准备题');
  expect(document.querySelector('[data-verification]').textContent).toContain('先核对（3 题）');
  expect(document.querySelectorAll('.review-question')).toHaveLength(0);
  document.querySelector('[data-verification-question="2"]').click();await settle();
  expect(document.querySelectorAll('.review-question')).toHaveLength(3);
  expect(document.querySelector('.is-active-question').dataset.qIndex).toBe('2');
  expect(seek).toHaveBeenLastCalledWith({startMs:1000});
});

test('the actual page note explicitly does not judge answer quality',async()=>{
  await mountR3(['answered']);
  expect(document.querySelector('.status-note').textContent).toBe('轨 A 作答状态仅描述录音中的事实作答情况，由服务端按转写与题界确定性派生；轨 B 的 AI 质量诊断、追问教练与准备建议均标为 AI_SUGGESTION，供回听核对与练习参考，不代表客观事实或评分。');
  expect(document.body.textContent).not.toMatch(/是否答到点上[，请]/);
});

test('queued and running views keep the shared task or grant stage clock while the result date is null',async()=>{
  vi.useFakeTimers({shouldAdvanceTime:true});
  const states=[
    {status:'QUEUED',stage:'starting',at:DATE_CASES.task_created_at,seconds:DATE_CASES.task_elapsed_seconds},
    {status:'RUNNING',stage:'starting',at:DATE_CASES.task_created_at,seconds:DATE_CASES.task_elapsed_seconds},
    {status:'RUNNING',stage:'working',at:DATE_CASES.grant_created_at,seconds:DATE_CASES.grant_elapsed_seconds},
    {status:'RUNNING',stage:'verifying',at:DATE_CASES.grant_created_at,seconds:DATE_CASES.grant_elapsed_seconds},
  ];
  for(const item of states){
    vi.setSystemTime(new Date(DATE_CASES.download_at));
    await mountR3([],{createdAt:null,status:item.status,stage:item.stage,stageStartedAtMs:Date.parse(item.at)});
    expect(document.querySelector('.run-stage').textContent).toContain(`已用 ${item.seconds} 秒`);
    app.unmount();app=null;
  }
});

test('detail-only result dates, including missing and invalid dates, control downloads across days',async()=>{
  vi.useFakeTimers({shouldAdvanceTime:true});
  vi.stubGlobal('URL',Object.assign(URL,{createObjectURL:()=> 'blob:r3',revokeObjectURL:()=>{}}));
  const downloads=[];
  vi.spyOn(globalThis.HTMLAnchorElement.prototype,'click').mockImplementation(function(){downloads.push(this.download);});
  const zone=Intl.DateTimeFormat().resolvedOptions().timeZone;
  for(const item of DATE_CASES.cases){
    vi.setSystemTime(new Date(DATE_CASES.download_at));
    await mountR3(['answered'],{createdAt:item.result_created_at});
    const download=()=>[...document.querySelectorAll('button')].find(button=>button.textContent.includes('导出所选版本文字报告')).click();
    download();await settle();
    vi.setSystemTime(new Date(Date.parse(DATE_CASES.download_at)+86_400_000));
    download();await settle();
    const localDate=Number.isFinite(Date.parse(item.result_created_at))
      ?new Intl.DateTimeFormat('sv-SE').format(new Date(item.result_created_at)).replaceAll('-',''):'日期未记录';
    expect(downloads.slice(-2),item.name).toEqual(Array(2).fill(`合成录音-复盘-${item.expected[zone]??localDate}.txt`));
    app.unmount();app=null;
  }
  await mountR3(['answered'],{createdAt:null,listCreatedAt:'1990-01-01T00:00:00Z'});
  [...document.querySelectorAll('button')].find(button=>button.textContent.includes('导出所选版本文字报告')).click();await settle();
  expect(downloads.at(-1)).toBe('合成录音-复盘-日期未记录.txt');
});
