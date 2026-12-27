import {expect,test} from 'vitest';
import {exportDate,exportFileName,MAX_STEM_CHARS,mediaShortName} from './review-export.js';
import {readFileSync} from 'node:fs';
import {resolve} from 'node:path';
import {spawnSync} from 'node:child_process';
import {pathToFileURL} from 'node:url';

const DATES=JSON.parse(readFileSync(resolve('packages/contracts/review-date-cases.json'),'utf8'));

const NOON = new Date(2026, 10, 12, 12, 0, 0).getTime();

test('a Chinese recording name survives intact', () => {
  expect(exportFileName({mediaName: '字节跳动二面.m4a', createdAt: NOON, now: NOON}))
    .toBe('字节跳动二面-复盘-20261112.txt');
});

test('a long name is cut to a length a file system accepts, without a dangling separator', () => {
  const long = `${'一二三四五六七八九十'.repeat(12)}.wav`;
  const stem = mediaShortName(long);
  expect([...stem]).toHaveLength(MAX_STEM_CHARS);
  expect(stem.endsWith('-')).toBe(false);
  expect(exportFileName({mediaName: long, createdAt: NOON, now: NOON})).toBe(`${stem}-复盘-20261112.txt`);
});

test('separators and reserved characters become dashes, not directories', () => {
  // A name is the last segment of whatever came in: nothing here can create a directory.
  expect(mediaShortName('a/b\\c:d*e?f"g<h>i|j.wav')).toBe('c-d-e-f-g-h-i-j');
  expect(mediaShortName('../../etc/passwd')).toBe('passwd');
  expect(mediaShortName('tab\there.wav')).toBe('tab-here');
});

test('an empty or useless name still produces something a person can read', () => {
  expect(exportFileName({mediaName: '', createdAt: NOON, now: NOON})).toBe('未命名录音-复盘-20261112.txt');
  expect(exportFileName({mediaName: '   ...wav', createdAt: NOON, now: NOON})).toBe('未命名录音-复盘-20261112.txt');
  expect(exportFileName({createdAt: NOON, now: NOON})).toBe('未命名录音-复盘-20261112.txt');
});

test('missing or invalid dates are stable, never the download day', () => {
  expect(exportDate('2026-03-05T09:30:00Z', NOON)).toBe('20260305');
  for(const createdAt of [undefined,null,'','not a date',true,false,[1]]){
    expect(exportDate(createdAt, NOON)).toBe('日期未记录');
    expect(exportFileName({mediaName: 'x.wav',createdAt,now:NOON+86_400_000})).toBe('x-复盘-日期未记录.txt');
  }
});

test('the shared result date contract survives next-day download in UTC and Asia/Shanghai', () => {
  const moduleUrl=pathToFileURL(resolve('apps/web/src/lib/review-export.js')).href;
  for(const zone of ['UTC','Asia/Shanghai']){
    const code=`import {exportFileName} from ${JSON.stringify(moduleUrl)};
      const cases=${JSON.stringify(DATES.cases)},now=${Date.parse(DATES.download_at)};
      console.log(JSON.stringify(cases.map(item=>[now,now+86400000].map(time=>
        exportFileName({mediaName:'合成录音.wav',createdAt:item.result_created_at,now:time})))));`;
    const run=spawnSync(process.execPath,['--input-type=module','-e',code],{encoding:'utf8',env:{...process.env,TZ:zone}});
    expect(run.status,run.stderr).toBe(0);
    expect(JSON.parse(run.stdout),zone).toEqual(DATES.cases.map(item=>Array(2).fill(`合成录音-复盘-${item.expected[zone]}.txt`)));
  }
});

test('the name is never the bare task id', () => {
  const taskId = '22222222-2222-4222-8222-222222222222';
  const name = exportFileName({mediaName: 'synthetic-interview.wav', createdAt: NOON, now: NOON});
  expect(name).toBe('synthetic-interview-复盘-20261112.txt');
  expect(name).not.toContain(taskId);
});
