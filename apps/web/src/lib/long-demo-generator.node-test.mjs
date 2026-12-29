import {test} from 'node:test';
import assert from 'node:assert/strict';
import {mkdtemp, mkdir, writeFile, readFile, rm} from 'node:fs/promises';
import {tmpdir} from 'node:os';
import {resolve} from 'node:path';
import {buildLongDemoIndex, parseVtt, captionLabel} from '../../../../scripts/build_long_demo_index.mjs';

export async function fixture() {
  const root = await mkdtemp(resolve(tmpdir(), 'pf-long-demo-'));
  for (const dir of ['evals/media-corpus/interactions', '.local/media-corpus/captions', '.local/media-corpus/derived']) await mkdir(resolve(root,dir),{recursive:true});
  const item = {id:'lc-fixture',kind:'video',title_zh:'完整测试片',publisher:'测试出版方',media:{stream_sources:[{url:'https://example.org/movie.mp4',type:'video/mp4'}]},captions:[{lang:'en',origin:'PUBLISHER_MACHINE_TRANSCRIPT'}]};
  await writeFile(resolve(root,'evals/media-corpus/corpus.json'), JSON.stringify({items:[item,{...item,id:'lc-missing'},{...item,id:'lc-invalid'},{...item,id:'lc-no-duration'}]}));
  const interactions = {id:item.id,label:'PRE_AUTHORED_DEMO',summary_zh:'摘要',tags:[],chapters:[{start_ms:0,title:'开头'}],danmaku:[{t_ms:1000,text:'测试'}],comments:[]};
  for(const id of ['lc-fixture','lc-invalid','lc-no-duration']) await writeFile(resolve(root,'evals/media-corpus/interactions/'+id+'.json'),JSON.stringify({...interactions,id}));
  await writeFile(resolve(root,'.local/media-corpus/captions/lc-fixture.en.vtt'),'WEBVTT\n\n1\n00:00:00.000 --> 00:00:03.500\nAn original caption\n');
  await writeFile(resolve(root,'.local/media-corpus/captions/lc-fixture.zh.whisper.vtt'),'WEBVTT\n\n00:00:00.000 --> 00:00:03.500\n本机识别原话\n');
  await writeFile(resolve(root,'.local/media-corpus/derived/frame.jpg'),globalThis.Buffer.alloc(4000));
  await writeFile(resolve(root,'.local/media-corpus/build.json'),JSON.stringify({items:{'lc-fixture':{probe_raw:{streams:{duration_s:2700}},derived:{storyboard:{interval_s:10,tile:[160,90],columns:10,pages:[{path:'.local/media-corpus/derived/frame.jpg',frames:1,start_s:0}]}}}}}));
  return {root,output:resolve(root,'output'),validate:(_root,id)=>id==='lc-invalid'?['字幕锚点错误']:[],log:()=>{}};
}
test('VTT milliseconds and machine disclosure',()=>{
  assert.deepEqual(parseVtt('WEBVTT\n\n00:40:00.020 --> 00:40:02.500\n<b>原话</b>'),[{start_ms:2400020,end_ms:2402500,text:'原话'}]);
  assert.match(captionLabel('LOCAL_ASR'),/未经人工校对/);
});
test('index copies same-origin captions, skips invalid/missing data and drops sprites first',async()=>{
  const options=await fixture();
  try {
    const full=await buildLongDemoIndex(options);
    assert.equal(full.index.items.length,1);
    assert.equal(full.index.items[0].duration_ms,2700000);
    assert.equal(full.index.items[0].storyboard.pages.length,1);
    assert.equal(full.index.items[0].captions.find(c=>c.lang==='zh').src,'long/captions/lc-fixture.zh.vtt');
    assert.equal(full.index.items[0].captions.find(c=>c.lang==='zh').origin,'LOCAL_WHISPER_ASR');
    assert.equal(full.index.skipped.length,3);
    assert.match(await readFile(resolve(options.output,'captions/lc-fixture.en.vtt'),'utf8'),/An original caption/);
    const small=await buildLongDemoIndex({...options,budget:3000});
    assert.equal(small.index.items[0].storyboard,null);
    assert.equal(small.index.items[0].captions[0].cues.length,1);
    assert.ok(small.bytes<full.bytes);
    assert.deepEqual(JSON.parse(await readFile(resolve(options.output,'index.json'),'utf8')),small.index);
  } finally { await rm(options.root,{recursive:true,force:true}); }
});
