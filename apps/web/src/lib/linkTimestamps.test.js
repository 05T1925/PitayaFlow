import {afterEach,expect,test,vi} from 'vitest';
import {parseTimestampLabel,parseTimestamps,linkifyElement} from './linkTimestamps.js';

afterEach(()=>{document.body.innerHTML='';});

test('parses [mm:ss] and [h:mm:ss] into safe millisecond offsets',()=>{
  expect(parseTimestampLabel('[01:30]')).toEqual({startMs:90000,label:'[01:30]'});
  expect(parseTimestampLabel('[1:02:03]')).toEqual({startMs:3723000,label:'[1:02:03]'});
  expect(parseTimestamps('先说结论 [00:05]，再看细节 [1:00:00]。')).toEqual([
    {type:'text',text:'先说结论 '},
    {type:'timestamp',text:'[00:05]',startMs:5000},
    {type:'text',text:'，再看细节 '},
    {type:'timestamp',text:'[1:00:00]',startMs:3600000},
    {type:'text',text:'。'},
  ]);
  expect(parseTimestamps('没有时间戳的正文')).toEqual([{type:'text',text:'没有时间戳的正文'}]);
});

test('rejects out-of-range hours/minutes/seconds and keeps them as plain text',()=>{
  for(const label of ['[00:60]','[60:00]','[1:60:00]','[24:00:00]','[99:99]','[1:99:00]']){
    expect(parseTimestampLabel(label)).toBeNull();
    expect(parseTimestamps(`引用 ${label} 结束`)).toEqual([{type:'text',text:`引用 ${label} 结束`}]);
  }
  expect(parseTimestampLabel('[00:59]')).toEqual({startMs:59000,label:'[00:59]'});
  // The max boundary is caller-controlled; beyond it the label stays text.
  expect(parseTimestamps('[02:00]',{maxMs:60000})).toEqual([{type:'text',text:'[02:00]'}]);
});

test('linkifyElement skips code/pre/link/image and wires a safe seek callback',()=>{
  document.body.innerHTML='<p id="root">见 [01:30] 与 <code>[00:10]</code> <a href="#">[00:20]</a> <pre>[00:40]</pre> <img alt="[00:30]"></p>';
  const root=document.querySelector('#root');
  const seek=vi.fn();
  const created=linkifyElement(root,seek);
  expect(created).toBe(1);
  expect(root.querySelectorAll('.ts-link')).toHaveLength(1);
  const link=root.querySelector('.ts-link');
  expect(link.dataset.startMs).toBe('90000');
  expect(root.querySelector('code').textContent).toBe('[00:10]');
  expect(root.querySelector('a').textContent).toBe('[00:20]');
  link.click();
  expect(seek).toHaveBeenCalledWith(90000);
});
