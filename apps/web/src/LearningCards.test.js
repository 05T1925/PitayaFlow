import {afterEach,beforeEach,expect,test,vi} from 'vitest';
import {createApp,nextTick} from 'vue';
import LearningCards from './LearningCards.vue';

const id='bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbbb';
const video={video_id:id,source_version:1,status:'PUBLISHED'};
const segments=[{segment_id:7,start_ms:100,end_ms:900,source_type:'NARRATION',text:'合成讲解'},{segment_id:8,start_ms:0,end_ms:1000,source_type:'INTERACTION',text:'互动观点'}];
let cards,app,calls;
async function settle(){for(let i=0;i<15;i++){await Promise.resolve();await nextTick();}await new Promise(r=>setTimeout(r,0));}
function mount(){document.body.innerHTML='<div id="root"></div>';app=createApp(LearningCards,{token:'synthetic-session',video,segments,playbackMs:200});app.mount('#root');}
function q(sel){return document.querySelector('.learning-cards '+sel);}
function button(label){const b=[...document.querySelectorAll('.learning-cards button')].find(x=>x.textContent.trim()===label);if(!b)throw new Error('button missing: '+label);return b;}
async function change(el,value){el.value=value;el.dispatchEvent(new Event(el.tagName==='SELECT'?'change':'input',{bubbles:true}));await settle();}

beforeEach(()=>{
  cards=[];calls=[];
  vi.stubGlobal('fetch',vi.fn(async(url,options={})=>{
    calls.push({url:String(url),method:options.method||'GET',body:options.body?JSON.parse(options.body):null});
    let status=200,body={};
    if(url==='/api/v1/learning-cards'&&(options.method||'GET')==='GET'){body=cards;}
    else if(url==='/api/v1/learning-cards?dueOnly=true'){body=cards.filter(card=>card.is_due);}
    else if(url==='/api/v1/learning-cards'&&options.method==='POST'){
      const c={card_id:'c1',video_id:id,source_version:1,segment_id:7,start_ms:100,end_ms:900,question:calls.at(-1).body.question,note:calls.at(-1).body.note,revision:1,source_status:'AVAILABLE'};
      cards.push(c);body={card_id:'c1',source_status:'AVAILABLE',revision:1};status=201;
    }
    else if(String(url).endsWith('/source')){body={card_id:'c1',source_version:1,source_status:'AVAILABLE',play_url:'/api/v1/videos/'+id+'/play?sourceVersion=1',start_ms:100};}
    else if(String(url).endsWith('/c1')&&options.method==='PUT'){body={card_id:'c1',revision:2};cards[0].revision=2;cards[0].note=options.body?JSON.parse(options.body).note:cards[0].note;}
    else if(String(url).endsWith('/c1')&&options.method==='DELETE'){cards=[];status=204;}
    return {ok:status>=200&&status<300,status,json:async()=>structuredClone(body),text:async()=>JSON.stringify(body)};
  }));
});
afterEach(()=>{app?.unmount();app=null;vi.restoreAllMocks();vi.unstubAllGlobals();});

test('only citable segments offered; save sends version+segment, list shows own note',async()=>{
  mount();await settle();
  const options=[...q('select').querySelectorAll('option')].map(o=>o.textContent);
  expect(options.some(t=>t.includes('NARRATION'))).toBe(true);
  expect(options.some(t=>t.includes('INTERACTION'))).toBe(false);
  await change(q('select'),'7');
  await change(q('input[placeholder="写下你自己的问题"]'),'为什么？');
  await change(q('textarea'),'我的笔记');
  button('保存学习卡').click();await settle();
  const post=calls.find(c=>c.method==='POST');
  expect(post.body.videoId).toBe(id);
  expect(post.body.sourceVersion).toBe(1);
  expect(post.body.segmentId).toBe(7);
  expect(document.body.textContent).toContain('我的笔记');
  expect(document.body.textContent).toContain('AVAILABLE');
});

test('back-to-source emits seek with start_ms',async()=>{
  let sought=null;
  document.body.innerHTML='<div id="root"></div>';
  const Host={components:{LearningCards},setup(){return {token:'synthetic-session',video,segments,onSeek:(ms)=>{sought=ms;}};},template:'<LearningCards :token="token" :video="video" :segments="segments" @seek="onSeek" />'};
  app=createApp(Host);
  app.mount('#root');await settle();
  await change(q('select'),'7');await change(q('textarea'),'note');button('保存学习卡').click();await settle();
  button('回到来源').click();await settle();
  expect(sought).toBe(100);
  expect(calls.some(c=>c.url.endsWith('/c1/source'))).toBe(true);
});

test('filters by database due flag, labels note sources and avoids seeking a different course', async () => {
  const other = {card_id:'c1', video_id:'other', source_version:1, source_status:'AVAILABLE', source_kind:'COURSE_NOTE', note:'另一门课', is_due:true};
  cards = [other, {...other, card_id:'c2', video_id:id, source_kind:'VIDEO_QA', note:'已复习', is_due:false, next_review_at:'2027-01-01T00:00:00Z'}];
  const onSeek = vi.fn();
  document.body.innerHTML='<div id="root"></div>';
  app = createApp(LearningCards,{token:'synthetic-session', video, segments, onSeek});
  const panel = app.mount('#root');
  await settle();
  expect(q('article').textContent).toContain('课程笔记');
  expect(document.body.textContent).toContain('视频问答');
  expect(document.body.textContent).toContain('下次复习');
  button('今日待复习').click();
  await settle();
  expect(calls.at(-1).url).toBe('/api/v1/learning-cards?dueOnly=true');
  expect(document.querySelectorAll('.learning-cards article')).toHaveLength(1);
  button('回到来源').click();
  await settle();
  expect(onSeek).not.toHaveBeenCalled();
  cards = [];
  await panel.refresh();
  expect(q('article')).toBeNull();
  button('全部').click();
  await settle();
  expect(calls.at(-1).url).toBe('/api/v1/learning-cards');
});

test('renders interview-gap provenance and emits a return-to-interview event', async () => {
  cards = [{
    card_id: 'gap-1', video_id: 'course-1', source_version: 2, segment_id: 7, start_ms: 100, end_ms: 900,
    source_status: 'AVAILABLE', source_kind: 'INTERVIEW_GAP', note: '补充课程摘录', revision: 1,
    review_count: 0, is_due: true, interview_media_id: 'media-1', interview_question_id: 'q-2',
    interview_gap_text: '缺少本地缓存一致性失效策略',
  }];
  let opened = null;
  document.body.innerHTML = '<div id="root"></div>';
  const Host = {
    components: {LearningCards},
    setup() { return {token: 'synthetic-session', video, segments, onOpen: card => { opened = card; }}; },
    template: '<LearningCards :token="token" :video="video" :segments="segments" @open-interview="onOpen" />',
  };
  app = createApp(Host);
  app.mount('#root');
  await settle();

  expect(document.body.textContent).toContain('面试缺口');
  expect(document.body.textContent).toContain('缺少本地缓存一致性失效策略');
  button('回到面试原题').click();
  await settle();
  expect(opened.interview_media_id).toBe('media-1');
  expect(opened.interview_question_id).toBe('q-2');
});

test('edit uses expectedRevision conflict token; delete hits DELETE',async()=>{
  mount();await settle();
  await change(q('select'),'7');await change(q('textarea'),'first');button('保存学习卡').click();await settle();
  button('编辑笔记').click();await settle();
  await change(q('article textarea'),'updated');
  button('保存修订').click();await settle();
  const put=calls.find(c=>c.method==='PUT');
  expect(put.body.expectedRevision).toBe(1);
  expect(put.body.note).toBe('updated');
  button('删除').click();await settle();
  expect(calls.some(c=>c.method==='DELETE'&&c.url.endsWith('/c1'))).toBe(true);
});
