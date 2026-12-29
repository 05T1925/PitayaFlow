import {describe, expect, it, vi} from 'vitest';
import {copyCaptionCitation, createCaptionReference, findActiveCaption, formatCaptionCitation, sortCaptions} from './caption-utils.js';
import {buildDemoAgentRun, resolveAnalysisMode} from './agent-loop.js';
import {createStreamLifecycle} from '../../lib/stream-lifecycle.js';
import {DEMO_INTERVIEW_SESSION, DEMO_VIDEOS} from '../demo/demoData.js';

describe('S17 captions', () => {
  it('uses binary-search boundaries and keeps empty windows empty', () => {
    const captions = sortCaptions([
      {segment_id: 'b', start_ms: 1000, end_ms: 2000, text: '第二句'},
      {segment_id: 'a', start_ms: 0, end_ms: 1000, text: '第一句'},
    ]);
    expect(findActiveCaption(captions, 0).segment_id).toBe('a');
    expect(findActiveCaption(captions, 999).segment_id).toBe('a');
    expect(findActiveCaption(captions, 1000).segment_id).toBe('b');
    expect(findActiveCaption(captions, 2000)).toBeNull();
  });

  it('builds structured references and gracefully falls back when clipboard rejects', async () => {
    const reference = createCaptionReference({videoId: 'v1', sourceVersion: 3, caption: {segment_id: 's1', start_ms: 65_000, end_ms: 70_000, text: '完整句', source_type: 'MANUAL_NARRATION'}});
    expect(reference).toMatchObject({video_id: 'v1', source_version: 3, segment_id: 's1', source_type: 'MANUAL_NARRATION'});
    expect(formatCaptionCitation(reference)).toBe('[01:05] 完整句');
    expect(await copyCaptionCitation(reference, {writeText: vi.fn().mockRejectedValue(new Error('denied'))})).toBe(false);
  });

  it('contains an independent sentence track for every course and nine interview segments', () => {
    const courses = DEMO_VIDEOS.filter(video => video.audio_source !== 'ORIGINAL_AMBIENT');
    expect(courses).toHaveLength(20);
    const ambient = DEMO_VIDEOS.filter(video => video.audio_source === 'ORIGINAL_AMBIENT');
    expect(ambient).toHaveLength(7);
    for (const video of ambient) {
      expect(video.captions).toEqual([]);
      expect(video.segments).toEqual([]);
    }
    for (const video of courses) {
      expect(video.captions.length).toBeGreaterThanOrEqual(3);
      expect(video.captions.every(item => item.segment_id && item.end_ms > item.start_ms && item.text !== video.chapters[0]?.title)).toBe(true);
    }
    expect(DEMO_INTERVIEW_SESSION.captions).toHaveLength(9);
  });
});

describe('S17 AgentLoop demo contract', () => {
  it('routes freely entered goals and returns Round 0 to Round 1 closure', () => {
    expect(resolveAnalysisMode('核查数字冲突', 'AUTO').resolved_mode).toBe('AUDIT');
    const run = buildDemoAgentRun({goal: '核查数字冲突和缺失时间窗', mode: 'AUTO', segments: [{segment_id: 's', start_ms: 1200, end_ms: 2400, text: '证据句', source_type: 'ASR'}]});
    expect(run.total_rounds).toBe(2);
    expect(run.rounds.some(item => item.role === 'PLANNER')).toBe(true);
    expect(run.rounds.some(item => item.round === 0 && item.role === 'CRITIC')).toBe(true);
    expect(run.rounds.some(item => item.round === 1 && item.role === 'CRITIC' && item.status === 'PASS')).toBe(true);
  });
});

describe('S17 stream lifecycle', () => {
  it('aborts on hidden or offline and reconnects once after visible online', () => {
    const docListeners = new Map();
    const winListeners = new Map();
    const doc = {visibilityState: 'visible', addEventListener: (name, fn) => docListeners.set(name, fn), removeEventListener: () => {}};
    const win = {addEventListener: (name, fn) => winListeners.set(name, fn), removeEventListener: () => {}};
    const nav = {onLine: true};
    const abort = vi.fn();
    const connect = vi.fn();
    const controller = createStreamLifecycle({document: doc, window: win, navigator: nav, onAbort: abort, onConnect: connect, sourceId: 's17'});
    controller.start();
    expect(connect).toHaveBeenCalledTimes(1);
    doc.visibilityState = 'hidden';
    docListeners.get('visibilitychange')();
    expect(abort).toHaveBeenCalledTimes(1);
    expect(controller.state.phase).toBe('hidden');
    doc.visibilityState = 'visible';
    docListeners.get('visibilitychange')();
    expect(connect).toHaveBeenCalledTimes(2);
    nav.onLine = false;
    winListeners.get('offline')();
    expect(controller.state.phase).toBe('offline');
    controller.destroy();
  });

  it('defers a competing visible tab through BroadcastChannel coordination', () => {
    const channels = [];
    class FakeBroadcastChannel {
      constructor() { this.listeners = new Set(); channels.push(this); }
      addEventListener(_type, listener) { this.listeners.add(listener); }
      removeEventListener(_type, listener) { this.listeners.delete(listener); }
      postMessage(data) {
        for (const channel of channels) {
          if (channel === this) continue;
          for (const listener of channel.listeners) listener({data});
        }
      }
      close() {}
    }
    vi.stubGlobal('BroadcastChannel', FakeBroadcastChannel);
    vi.useFakeTimers();
    try {
      const makeDoc = () => ({visibilityState: 'visible', addEventListener() {}, removeEventListener() {}});
      const makeWin = () => ({addEventListener() {}, removeEventListener() {}});
      const first = createStreamLifecycle({document: makeDoc(), window: makeWin(), navigator: {onLine: true}, sourceId: 'a', channelName: 's17-coordination', baseMs: 100});
      const second = createStreamLifecycle({document: makeDoc(), window: makeWin(), navigator: {onLine: true}, sourceId: 'z', channelName: 's17-coordination', baseMs: 100});
      second.start();
      first.start();
      expect(second.state.phase).toBe('waiting');
      first.destroy();
      second.destroy();
    } finally {
      vi.useRealTimers();
      vi.unstubAllGlobals();
    }
  });
});
