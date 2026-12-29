import {createApp, nextTick, reactive, h} from 'vue';
import {afterEach, expect, test, vi} from 'vitest';
import {createHash, webcrypto} from 'node:crypto';
import VideoLearning from './VideoLearning.vue';
import VideoDraftUpload from './VideoDraftUpload.vue';
import EvidenceDiagnostics from './features/workbench/EvidenceDiagnostics.vue';
import {CHUNK_SIZE_BYTES, DEFAULT_UPLOAD_LIMITS} from './lib/chunk-upload.js';
import UploadAndImportPanel, {CHUNK_SESSION_KEY} from './features/workbench/UploadAndImportPanel.vue';
import {originLabel} from './lib/narration.js';

const ok = (body, status = 200) => new Response(JSON.stringify(body), {status});
const find = selector => document.querySelector(selector);
const button = label => [...document.querySelectorAll('button')].find(node => node.textContent.trim() === label);
const wait = condition => vi.waitFor(() => expect(condition()).toBeTruthy(), {timeout: 2500});
let app;
function mount(component, props) {
  const state = reactive(props);
  app = createApp({render: () => h(component, state)});
  app.mount(document.body.appendChild(document.createElement('div')));
  return state;
}
afterEach(() => {
  app?.unmount();
  document.body.replaceChildren();
  sessionStorage.clear();
  vi.restoreAllMocks();
  vi.unstubAllGlobals();
});
function input(node, value, event = 'input') {
  node.value = value;
  node.dispatchEvent(new Event(event, {bubbles: true}));
}

test.each([['MP4', false], ['MP4', true], ['MP3', true]])('publish %s with no segments, audio=%s, no enhancement requests', async (kind, hasAudio) => {
  const audioOnly = kind === 'MP3';
  let mine = [];
  const writes = [];
  const video = {video_id:'vid', source_version:1, status:'DRAFT', title:'生活记录', duration_ms:2400001,
    media_kind:kind, media_streams:{has_audio:hasAudio, av_duration_diff_ms:null}};
  vi.spyOn(HTMLMediaElement.prototype,'pause').mockImplementation(()=>{});
  vi.spyOn(HTMLMediaElement.prototype,'load').mockImplementation(()=>{});
  vi.stubGlobal('fetch', vi.fn(async (path, options = {}) => {
    if (options.method && options.method !== 'GET') writes.push(path);
    if (path.endsWith('/uploads/capabilities')) return ok(DEFAULT_UPLOAD_LIMITS);
    if (path.endsWith('/community/channels')) return ok({items:[{slug:'life-notes', name:'生活思考'}]});
    if (path.endsWith('/channel')) return ok({channel_slug:'life-notes'});
    if (path === '/api/v1/videos' && options.method === 'POST') {
      expect(options.body.get('rightsConfirmed')).toBe('true');
      mine = [video];
      return ok(video,201);
    }
    if (path === '/api/v1/videos/mine') return ok(mine);
    if (path === '/api/v1/videos') return ok(mine.filter(v => v.status === 'PUBLISHED'));
    if (path.includes('segments?')) return ok([]);
    if (path.includes('mine/units')) return ok({units:[], asr_max_duration_ms:7200000, asr_configured:true});
    if (path.endsWith('/publish')) {
      mine = [{...video, status:'PUBLISHED'}];
      return ok(mine[0]);
    }
    if (path.includes('danmu/window')) return ok({items:[]});
    if (path.includes('author-feedback')) return ok({groups:[]});
    if (path.includes('learning-cards')) return ok([]);
    throw new Error(path);
  }));
  mount(VideoLearning, {token:'author', playerReady:true});
  button('上传音视频').click();
  await wait(() => find('#vl-upload select'));
  const file = find('#vl-upload input[type=file]');
  vi.spyOn(URL,'createObjectURL').mockReturnValue('blob:local');
  const media = audioOnly ? new File(['test'], 'notes.mp3', {type:'audio/mpeg'}) : new File(['test'], 'source.mp4', {type:'video/mp4'});
  Object.defineProperty(file, 'files', {value:[media]});
  file.dispatchEvent(new Event('change'));
  input(find('#vl-upload input[maxlength]'), '生活记录');
  input(find('#vl-upload select'), 'life-notes', 'change');
  await nextTick();
  expect(button('上传为草稿').disabled).toBe(true);
  expect(find(audioOnly ? '#vl-upload audio' : '#vl-upload video')).toBeTruthy();
  find('#vl-upload input[type=checkbox]').click();
  await nextTick();
  button('上传为草稿').click();
  await wait(() => button('显式发布') && !button('显式发布').disabled);
  expect(find('.vd-info').textContent).toContain(audioOnly ? 'MP3 音频' : hasAudio ? '原声音轨' : '无声视频');
  if (audioOnly) {
    expect(find('.vd-stage audio').getAttribute('src')).toContain('preview=true');
    expect(find('.vd-stage video')).toBeNull();
    expect(find('option[value="VISUAL"]')).toBeNull();
    expect(find('.vd-author').textContent).not.toContain('画面文字');
    expect(find('.vd-info').textContent).not.toContain('音画时长差');
  }
  expect(button('生成讲解文字（自动转写）').disabled).toBe(!hasAudio);
  button('显式发布').click();
  await wait(() => find('.vd-actions a'));
  expect(find('.vd-actions a').href).toContain('/watch/vid');
  expect(button(audioOnly ? '问音频' : '问视频').disabled).toBe(true);
  if (audioOnly) expect(find('.vd-stage audio').getAttribute('src')).toBe('/api/v1/videos/vid/play?sourceVersion=1');
  expect(writes).toEqual(['/api/v1/videos', '/api/v1/community/videos/vid/channel', '/api/v1/videos/vid/publish']);
});

test.each([true, false])('draft links resolve exclusively against /mine, belongs to author = %s', async mine => {
  vi.spyOn(HTMLMediaElement.prototype, 'pause').mockImplementation(() => {});
  vi.spyOn(HTMLMediaElement.prototype, 'load').mockImplementation(() => {});
  const draft = {video_id: 'draft1', source_version: 3, duration_ms: 4000, status: 'DRAFT', media_kind: 'MP3', title:'录音笔记'};
  const read = vi.fn(async path => {
    if (path === '/api/v1/videos/mine') return ok(mine ? [draft] : []);
    if (path === '/api/v1/videos' || path.includes('/learning-cards')) return ok([]);
    if (path.includes('/mine/segments')) return ok([]);
    if (path.includes('/mine/units')) return ok({units: []});
    throw new Error(path);
  });
  vi.stubGlobal('fetch', read);
  mount(VideoLearning, {token: 'author', playerReady: true, initialDraftId: 'draft1'});
  if (mine) {
    await wait(() => find('.vd-stage audio'));
    expect(find('.vd-stage audio').getAttribute('src')).toBe('/api/v1/videos/draft1/play?sourceVersion=3&preview=true');
  } else {
    await wait(() => document.body.textContent.includes('草稿不可用'));
    expect(find('.vd-stage audio')).toBeNull();
    expect(read.mock.calls.some(([path]) => path.includes('/videos/draft1'))).toBe(false);
  }
});

test.each(['mp4', 'mp3'])('public %s chunk retries recover a lost receipt without opening a private session', async kind => {
  vi.stubGlobal('crypto', webcrypto);
  let session;
  const uploaded = vi.fn();
  const calls = [];
  vi.stubGlobal('fetch',vi.fn(async (path, options = {}) => {
    if (path.endsWith('/uploads/capabilities')) return ok({...DEFAULT_UPLOAD_LIMITS, direct_bytes:3});
    if (path.endsWith('/community/channels')) return ok({items:[]});
    calls.push(path);
    if (path.endsWith('/sessions/public-video')) {
      const body = JSON.parse(options.body);
      expect(body.content_type).toBe(kind === 'mp3' ? 'audio/mpeg' : 'video/mp4');
      session = {...body, public_title:body.title, status:'OPEN', upload_id:'pub', total_chunks:1};
      return ok(session);
    }
    if (path.endsWith('/chunks/0')) return ok({...session, fence_token:2, received_count:1});
    if (path.endsWith('/pub/public-video')) {
      session.status='COMPLETED';
      session.video_id='done';
      throw new Error('receipt lost');
    }
    if (path.endsWith('/pub')) return ok(session);
    throw new Error(path);
  }));
  mount(VideoDraftUpload,{token:'owner',open:true,onUploaded:uploaded});
  await wait(() => !find('input[type=file]').disabled);
  const file=new File([new Uint8Array(4)], 'v.' + kind);
  Object.defineProperty(file,'slice',{value:()=>({arrayBuffer:async()=>new Uint8Array(4).buffer})});
  vi.spyOn(URL,'createObjectURL').mockReturnValue('blob:sample');
  Object.defineProperty(find('input[type=file]'),'files',{value:[file]});
  find('input[type=file]').dispatchEvent(new Event('change'));
  input(find('input[maxlength]'),'长课');
  find('input[type=checkbox]').click();
  await nextTick();
  button('上传为草稿').click();
  await wait(() => document.body.textContent.includes('receipt lost'));
  button('继续投稿').click();
  await wait(() => uploaded.mock.calls.length === 1);
  expect(uploaded.mock.calls[0][0].id).toBe('done');
  expect(calls.map(path=>path.split('/sessions/')[1])).toEqual(['public-video','pub/chunks/0','pub/public-video','pub']);
});

const videoProps={token:'viewer', videoId:'v', segments:[{segment_id:1, source_type:'VISUAL', origin:'OCR', text:'板书'}]};
const sample=(mode='STUDY', status='PARTIAL')=>{
  const group = {STUDY:'quiz', GENERAL:'chapters', AUDIT:'conflicts', CREATOR:'hook'}[mode];
  const content = {
    STUDY:{question:'复述这个概念',reference_points:'分片有序提交'},
    GENERAL:'章节有序', AUDIT:{risk:'核对数字',evidence:'十次'}, CREATOR:{script:'开场摘录'},
  }[mode];
  return {mode, status, title:'课程', visibility:'PRIVATE', requester_id:12, video_id:'v', summary:'摘录',
    source_version:1, evidence_revision:3, report_id:'r', revision_no:1, sections:{
      [group]:[{label:group,content,evidence:{source_kind:'OCR',unit_id:'ocr-1',start_ms:1200,end_ms:3400}}],
    }};
};

test('four nested report kinds use true OCR anchors, export text, and retain feedback as a revision goal',async()=>{
  const seek=vi.fn(), copy=vi.fn();
  vi.stubGlobal('navigator',{clipboard:{writeText:copy}});
  const revise=vi.fn();
  vi.stubGlobal('fetch',vi.fn(async (path,options)=>{
    if (path.endsWith('/revise')) {
      revise(JSON.parse(options.body));
      return ok({...sample(), revision_no:2, report_id:'r2', parent_report_id:'r', feedback:'有序'});
    }
    if (options.method==='GET') return ok([]);
    return ok(sample(JSON.parse(options.body).mode));
  }));
  mount(EvidenceDiagnostics,{...videoProps,onSeek:seek});
  button('四模式洞察报告').click();
  await nextTick();
  for (const [mode,text] of Object.entries({GENERAL:'章节有序', AUDIT:'核对数字', CREATOR:'开场摘录', STUDY:'复述这个概念'})) {
    find('[data-generate-mode='+mode+']').click();
    await wait(()=>find('[data-mode-report]').textContent.includes(text));
    expect(find('.pf-mode-report__card').textContent).toContain('画面文字识别');
    find('.pf-mode-report__card .pf-time-pill').click();
    expect(seek).toHaveBeenLastCalledWith(1200);
  }
  expect(find('[data-mode-report]').textContent).toContain('部分完成');
  button('展开自测答案').click();
  await nextTick();
  expect(document.body.textContent).toContain('分片有序提交');
  button('复制 Markdown').click();
  await wait(()=>copy.mock.calls.length);
  expect(copy.mock.calls[0][0]).toContain('分片有序提交');
  expect(copy.mock.calls[0][0]).toContain('ocr-1');
  input(find('[data-revision-goal]'),'有序');
  await nextTick();
  button('生成修订版').click();
  await wait(()=>document.body.textContent.includes('第 2 版'));
  expect(revise).toHaveBeenCalledWith({feedback:'有序'});
});

test('bare history lists load stale reports read-only and a late account response is discarded',async()=>{
  const stale=sample('AUDIT','STALE');
  const delayed=Promise.withResolvers();
  vi.stubGlobal('fetch',vi.fn(async (path,opts)=>{
    if (path.endsWith('/runs')) {
      if (opts.headers.get('Authorization')==='Bearer next') return delayed.promise;
      if (opts.headers.get('Authorization')==='Bearer empty') return ok([]);
      return ok([{run_id:'own', goal:'历史限定目标', status:'STALE', report_id:'r',resolved_mode:'AUDIT',
        rounds:[{round_no:0,duration_ms:45,critic_verdict:{accepted:false,new_evidence_count:2}}]}]);
    }
    return path.endsWith('/r')?ok(stale):ok([]);
  }));
  const props=mount(EvidenceDiagnostics,{...videoProps});
  await wait(()=>find('[data-history-run]'));
  find('[data-history-run]').click();
  await wait(()=>find('.pf-mode-report__card .pf-time-pill'));
  expect(document.body.textContent).toContain('证据已过期');
  expect(document.body.textContent).toContain('45 ms');
  expect(find('.pf-mode-report__card .pf-time-pill').disabled).toBe(true);
  expect(find('[data-revision-goal]')).toBeNull();
  input(find('[data-agent-goal]'),'上一个账号的私人目标');
  button('逐条论断核验').click();
  await nextTick();
  find('[value="HYBRID"]').click();
  props.token='next';
  await nextTick();
  expect(find('[data-agent-goal]').value).not.toContain('上一个账号');
  expect(find('[value="HYBRID"]').getAttribute('aria-pressed')).toBe('false');
  props.token='empty';
  await wait(()=>document.body.textContent.includes('本页暂无分析记录'));
  delayed.resolve(ok([{run_id:'last',goal:'之前账号'}]));
  await nextTick();
  expect(document.body.textContent).not.toContain('历史限定目标');
  expect(document.body.textContent).not.toContain('之前账号');
});

test('history read errors and absent evidence cannot masquerade as analyses', async()=>{
  vi.stubGlobal('fetch',vi.fn(async ()=>{throw new Error('network unavailable');}));
  mount(EvidenceDiagnostics,{...videoProps,segments:[{origin:'OCR_FAILED',text:'failure'}]});
  await wait(()=>document.body.textContent.includes('读取失败'));
  expect(document.body.textContent).not.toContain('本页暂无分析记录');
  expect(find('[data-run-agent-loop]').disabled).toBe(true);
  expect(originLabel({origin:'OCR_FAILED'})).not.toBe(originLabel({origin:'OCR_EMPTY'}));
});

test('a private merge resumes against its current fence and never uploads duplicate parts', async () => {
  vi.stubGlobal('crypto', webcrypto);
  const digest = createHash('sha256').update(new Uint8Array(4)).digest();
  const session = {
    upload_id:'merged', filename:'v.mp4', total_size:4, chunk_size:CHUNK_SIZE_BYTES, status:'MERGING',
    total_chunks:1, received_chunks:[0], received_count:1, fence_token:7,
    manifest_sha256:createHash('sha256').update(digest).digest('hex'),
  };
  sessionStorage.setItem(CHUNK_SESSION_KEY,JSON.stringify({upload_id:'merged'}));
  const writes = [];
  const imported = vi.fn();
  vi.stubGlobal('fetch',vi.fn(async (path,opts) => {
    if (opts.method !== 'GET') writes.push(path);
    if (path.endsWith('/uploads/capabilities')) return ok(DEFAULT_UPLOAD_LIMITS);
    if (path.endsWith('/imports/url/capabilities')) return ok({enabled:false});
    if (path.endsWith('/imports/url')) return ok([]);
    if (path.endsWith('/merged')) return ok(session);
    if (path.endsWith('/complete')) {
      expect(JSON.parse(opts.body).fence_token).toBe(7);
      return ok({...session,status:'COMPLETED',media_id:'m'});
    }
    throw new Error(path);
  }));
  mount(UploadAndImportPanel,{token:'owner',onImported:imported});
  await wait(()=>button('重新确认合并'));
  const file={name:'v.mp4',size:4,slice:()=>({arrayBuffer:async()=>new Uint8Array(4).buffer})};
  Object.defineProperty(find('input[type=file]'),'files',{value:[file]});
  find('input[type=file]').dispatchEvent(new Event('change'));
  await nextTick();
  button('重新确认合并').click();
  await wait(()=>imported.mock.calls.length === 1);
  expect(writes).toEqual(['/api/v1/uploads/sessions/merged/complete']);
  expect(sessionStorage.getItem(CHUNK_SESSION_KEY)).toBeNull();
});
