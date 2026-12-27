const unknown='unrecorded';
const value=(item,key)=>typeof item?.[key]==='string'&&item[key].trim()?item[key]:unknown;
const display=(item,key)=>value(item,key)===unknown?'未记录':value(item,key);
const originText={HUMAN:'用户提交的修订',MACHINE:'机器转写',FIXTURE:'合成夹具'};
const usageText=usage=>{
  const input=usage?.input,output=usage?.output;
  return Number.isInteger(input)&&input>=0&&Number.isInteger(output)&&output>=0?`输入 ${input} · 输出 ${output}`:'未记录';
};
export const DISCLOSURE='媒体、转写与模型来源分别记录；模型配置或调用不证明真实录音、真实 ASR 或答案质量。转写与角色仍需人工核对。';
export const LEGACY='旧版披露纠正：旧报告未分别记录媒体、转写和模型响应来源；模型模式不能证明真实录音或真实 ASR，旧版真实性断言未经证实。';

export function provenanceLines(report){
  if(Number(report?.report_schema||0)<5||!report?.provenance){
    return ['媒体来源：未记录','转写来源：未记录（旧报告）',
      `模型配置（旧版标识，非响应观测）：provider ${value(report,'provider_observed')}／model ${value(report,'model_observed')}`,'响应模型：未记录'];
  }
  const {media,transcript,model}=report.provenance;
  const origin=originText[transcript?.origin]||'未记录';
  return [`媒体来源：${media?.origin==='synthetic'?'合成媒体':'未记录'}`,
    `转写来源：${origin} · ${display(transcript,'source_id')} r${transcript?.revision||0} · adapter ${display(transcript,'adapter')}／provider ${display(transcript,'provider')}／model ${display(transcript,'model')} · 经用户提交：${typeof transcript?.human_revised==='boolean'?(transcript.human_revised?'是':'否'):'未记录'}`,
    `模型配置：${model?.mode==='scripted'?'脚本模型':'live 模型'} · provider ${display(model,'provider_configured')}／model ${display(model,'model_configured')}`,
    `响应模型：${value(model,'response_model')===unknown?'未记录（当前运行内核未暴露响应侧型号）':value(model,'response_model')} · 请求准入 ${model?.requests_admitted||0} 次（agent/request，含同 step 重试）／用量 ${usageText(model?.usage)}`];
}
export function disclosureText(report){
  if(Number(report?.report_schema||0)>=5&&report?.provenance)return DISCLOSURE;
  return LEGACY+(report?.disclosure?`\n旧版原始披露（未核实，仅作历史回看）：${report.disclosure}`:'');
}
