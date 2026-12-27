import {afterEach,expect,test} from 'vitest';
import {createApp,nextTick} from 'vue';
import PracticeCard from './PracticeCard.vue';

let app;
afterEach(()=>{app?.unmount();app=null;document.body.innerHTML='';});

test('no-answer downgrade explains that the card has no usable evidence',async()=>{
  const question={id:'q-no-answer',question_refs:[],gaps:[],practice_card:{
    practice_kind:'evidence',not_repeat_of:'',goal:'核对原问题后准备文字稿',
    evidence_gap:'本题没有作答，无可用证据',next_step:'先核对题目来源，再基于可核实内容准备',
    to_verify:[],practice_targets:[],follow_up:'练习建议已降级，请先核对原问题与来源。',
    follow_up_deeper:'练习建议已降级，请先核对本题缺口。',reference_answer:'暂无可用参考表达，技术事实仍待核查。'}};
  const degradations=[{question_id:question.id,reasons:['NO_ANSWER_NO_PRACTICE']}];
  document.body.innerHTML='<div id="practice-card-test"></div>';
  app=createApp(PracticeCard,{question,degradations});app.mount('#practice-card-test');await nextTick();
  expect(document.body.textContent).toContain('本题没有作答，无可用证据');
  expect(document.body.textContent).toContain('练习降级原因：本题没有作答，无可用证据');
});
