import {afterEach,expect,test,vi} from 'vitest';
import {createApp,nextTick} from 'vue';
import ReviewPanel from './ReviewPanel.vue';

// PF-LV-M1 C3 (M11): "复制文字报告" writes after an await; when the clipboard refuses, the panel falls back to a
// textarea + execCommand('copy'), and when that also fails it points to the export instead of throwing.

let app;
const mediaId='11111111-1111-4111-8111-111111111111',taskId='22222222-2222-4222-8222-222222222222',exported='Synthetic report export';
async function settle(){for(let i=0;i<20;i++){await Promise.resolve();await nextTick();}}
afterEach(()=>{app?.unmount();app=null;vi.unstubAllGlobals();vi.restoreAllMocks();delete document.execCommand;});
async function mountWithReport(){
  const report={materials:[],questions:[],unassigned_refs:[],summary:{verification:[],preparation:[],preparation_top:[],coverage:{covered:0,gapped:0},distribution:'',conclusion:''}};
  vi.stubGlobal('fetch',vi.fn(async url=>{
    const path=String(url);
    if(path.endsWith('/export'))return {ok:true,status:200,text:async()=>exported};
    const body=path.endsWith('/outline')?{revision:0,groups:[]}:path.endsWith(`/media/${mediaId}/materials`)?{revision:0,materials:[]}:
      path.endsWith('/materials')||path.endsWith('/practice')?[]:
      path.endsWith(`/${taskId}`)?{task_id:taskId,status:'SUCCEEDED',stale:false,report}:
      [{task_id:taskId,status:'SUCCEEDED',source_revision:1,outline_revision:0,stale:false}];
    return {ok:true,status:200,json:async()=>body};
  }));
  document.body.innerHTML='<div id="review-copy"></div>';
  app=createApp(ReviewPanel,{token:'fixture-token',mediaId,transcript:{revision:1,current_revision:1,segments:[
    {id:'q1',startMs:0,endMs:100,text:'Question',role:'INTERVIEWER'},{id:'a1',startMs:100,endMs:200,text:'Answer',role:'ME'}]}});
  app.mount('#review-copy');await settle();
  document.querySelector('.review-history button').click();await settle();
}
const copyButton=()=>[...document.querySelectorAll('button')].find(item=>item.textContent.includes('复制文字报告'));

test('m11 a throwing clipboard.writeText falls back to execCommand and still reports the copy',async()=>{
  const writeText=vi.fn(async()=>{throw new window.DOMException('Document is not focused','NotAllowedError');});
  vi.stubGlobal('navigator',{clipboard:{writeText}});
  const copied=[];document.execCommand=vi.fn(command=>{copied.push([command,document.querySelector('textarea[readonly]')?.value]);return true;});
  await mountWithReport();
  copyButton().click();await settle();
  expect(writeText).toHaveBeenCalledWith(exported);
  expect(copied).toEqual([['copy',exported]]);
  expect(document.body.textContent).toContain('所选版本文字报告已复制。');
  expect(document.querySelector('.review [role="alert"]')).toBeNull();
});

test('m11 when both ways refuse, the panel says the report is ready and offers the export',async()=>{
  vi.stubGlobal('navigator',{clipboard:{writeText:async()=>{throw new Error('denied');}}});
  document.execCommand=vi.fn(()=>false);
  await mountWithReport();
  copyButton().click();await settle();
  expect(document.body.textContent).toContain('可改用“导出所选版本文字报告”下载');
  expect(document.querySelector('.review [role="alert"]')).toBeNull();
});
