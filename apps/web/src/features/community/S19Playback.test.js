import {afterEach, expect, test, vi} from 'vitest';
import {createDanmuStreamController} from './useDanmuStream.js';
import {clearDemoPosts, rememberDemoPosts, restoreDemoPosts} from '../demo/demoInteractions.js';
import {buildTimestampShareUrl} from '../workbench/caption-utils.js';

const controllers = [];
const source = {videoId: 'v', token: 'test', sourceVersion: 3};
const row = id => ({danmu_id: id, video_id: 'v', source_version: 3, text: '讨论' + id, mode: 'top', playback_ms: 500});
const stub = readWindow => {
  const controller = createDanmuStreamController({readWindow, fetchFn: async () => ({ok: true})});
  controllers.push(controller);
  controller.connect(source);
  return controller;
};

afterEach(() => {
  controllers.splice(0).forEach(c => c.disconnect());
  clearDemoPosts();
});

test('exclusive window cursor, overlapping live event, delayed POST and same-time page', async () => {
  let finish;
  const read = vi.fn().mockReturnValueOnce(new Promise(resolve => { finish = resolve; }))
    .mockResolvedValueOnce({items: [row(2)], has_more: false});
  const c = stub(read);
  c.appendItems([row(1)], {live: true});
  c.injectLocal(row(1));
  finish({items: [row(1)], has_more: true, next_after_ms: 500, next_after_id: 1});
  await vi.waitFor(() => expect(read).toHaveBeenCalledOnce());
  await c.cover(500);
  await c.cover(510);
  expect(read).toHaveBeenCalledTimes(2);
  expect(read.mock.calls[1][1]).toMatchObject({afterMs: 500, afterId: 1});
  expect(c.items.value.map(item => item.danmu_id)).toEqual(['1','2']);
  expect(c.items.value[0]).toMatchObject({mode: 'top', is_self: true});
});

test('seek cancels a stale page, filters foreign rows and denies access on version mismatch', async () => {
  let finish;
  const read = vi.fn().mockReturnValueOnce(new Promise(resolve => { finish = resolve; }))
    .mockResolvedValueOnce({items: [row(3), {...row(4), video_id: 'other'}, {...row(5), source_version: 2}]})
    .mockRejectedValueOnce({status: 409});
  const c = stub(read);
  await c.cover(12000, true);
  expect(read.mock.calls[0][2].aborted).toBe(true);
  expect(read.mock.calls[1][1].afterMs).toBe(5500);
  finish({items: [row(1)]});
  await Promise.resolve();
  expect(c.items.value.map(item => item.danmu_id)).toEqual(['3']);
  await c.cover(50, true);
  expect(c.items.value).toEqual([]);
  expect(c.status.value).toBe('error');
});

test('replacing the source aborts the old subscription and caps the live queue', async () => {
  const read = vi.fn().mockResolvedValue({items: []});
  const c = stub(read);
  await Promise.resolve();
  c.appendItems(Array.from({length: 850}, (_, i) => row(i + 1)), {live: true});
  expect(c.items.value).toHaveLength(600);
  expect(c.liveQueue.value).toHaveLength(32);
  c.connect({...source, videoId: 'other', demoMode: true, seedItems: [{...row(9), video_id: 'other'}]});
  expect(c.items.value.map(item => item.video_id)).toEqual(['other']);
  expect(read).toHaveBeenCalledOnce();
});

test('tab-only simulated posts restore only for the matching demo source and version', () => {
  const video = () => ({video_id: 'demo-video-test', source_version: 1, duration_ms: 1000, danmaku: [], comments: []});
  const data = video();
  data.comments.push({comment_id: 'cm-w-1', author_id: 999, body: '体验', replies: []});
  data.danmaku.push({...row('dm-self-test'), is_self: true}, row(3));
  rememberDemoPosts(data);
  rememberDemoPosts({...data,video_id:'private',comments:[{...data.comments[0],body:'private'}]});
  expect(sessionStorage.getItem('pf-demo-interactions-v1')).not.toContain('private');
  const restored = video();
  restoreDemoPosts(restored);
  expect(restored.comments[0].body).toBe('体验');
  expect(restored.danmaku).toHaveLength(1);
  const changed = {...video(),source_version:2};
  restoreDemoPosts(changed);
  expect(changed.comments).toEqual([]);
  expect(buildTimestampShareUrl('/PitayaFlow/?demo=1', {videoId: 'demo-video-test', basePath: '/PitayaFlow/', startMs: 5000}))
    .toBe('/PitayaFlow/watch/demo-video-test?demo=1&t=5');
});
