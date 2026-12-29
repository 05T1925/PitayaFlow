// @vitest-environment jsdom
import {createApp, nextTick} from 'vue';
import {afterEach, describe, expect, test, vi} from 'vitest';
import TraceStudioView from '../trace/TraceStudioView.vue';
import CommentThread from '../community/CommentThread.vue';
import {
  DEMO_ASSISTANT_THREADS,
  DEMO_INTERVIEW_SESSION,
  DEMO_TRACES,
  DEMO_VIDEOS,
  createDemoState,
} from '../demo/demoData.js';
import {buildTimestampShareUrl, formatCaptionMarkdown, formatWebVtt} from './caption-utils.js';

let app = null;

async function settle(rounds = 10) {
  for (let index = 0; index < rounds; index += 1) {
    await Promise.resolve();
    await nextTick();
  }
}

afterEach(() => {
  app?.unmount();
  app = null;
  document.body.innerHTML = '';
  vi.restoreAllMocks();
});

describe('S18 authentic media catalog contract', () => {
  test('has 27 independent original-sound works, exact durations, aligned captions, and three-frame sprites', () => {
    expect(DEMO_VIDEOS).toHaveLength(27);
    expect(new Set(DEMO_VIDEOS.map(video => video.video_id)).size).toBe(27);
    expect(new Set(DEMO_VIDEOS.map(video => video.playback_url)).size).toBe(27);

    const danmakuTexts = [];
    let captionCount = 0;
    for (const video of DEMO_VIDEOS) {
      const soundOnly = video.media_kind === 'MP3';
      expect(video.playback_url).toMatch(soundOnly ? /\.mp3$/ : /\.mp4$/);
      expect(video.duration_ms).toBeGreaterThan(0);
      const portrait = ['demo-video-sawmill', 'demo-video-cat-lesson'].includes(video.video_id);
      expect(video.media_streams.has_audio).toBe(true);
      if (!soundOnly) {
        expect([video.media_streams.video_width, video.media_streams.video_height])
          .toEqual(portrait ? [360, 640] : [640, 360]);
      }
      captionCount += video.captions.length;
      for (const caption of video.captions) {
        expect(caption.start_ms).toBeGreaterThanOrEqual(0);
        expect(caption.end_ms).toBeLessThanOrEqual(video.duration_ms);
        expect(caption.end_ms).toBeGreaterThan(caption.start_ms);
        expect(caption.original_text).toBeTruthy();
      }
      expect(video.keyframes.map(frame => frame.sprite_index)).toEqual(soundOnly ? [] : [0, 1, 2]);
      for (const frame of video.keyframes) {
        expect(frame.sprite_url).toMatch(/-kf\.jpg$/);
        expect(frame.sprite_count).toBe(3);
        expect(frame.source_version).toBe(1);
        expect(frame.start_ms).toBeLessThanOrEqual(video.duration_ms);
      }
      for (const entry of video.danmaku) {
        expect(entry.playback_ms).toBeGreaterThanOrEqual(0);
        expect(entry.playback_ms).toBeLessThanOrEqual(video.duration_ms);
        danmakuTexts.push(entry.text);
      }
    }
    expect(captionCount).toBe(108);
    expect(danmakuTexts).toHaveLength(137);
    expect(new Set(danmakuTexts).size).toBe(danmakuTexts.length);
  });

  test('keeps interview question boundaries and evidence summary aligned', () => {
    const questions = new Map(DEMO_INTERVIEW_SESSION.questions.map(question => [question.id, question]));
    expect(questions.get('q-2')).toMatchObject({start_ms: 28966, end_ms: 40467});
    expect(questions.get('q-2').covered_points[0].start_ms).toBe(32612);
    expect(questions.get('q-4')).toMatchObject({start_ms: 53384, end_ms: 63638});
    expect(questions.get('q-5')).toMatchObject({start_ms: 64238, end_ms: 72469});
    const report = DEMO_INTERVIEW_SESSION.evidence_report;
    expect(report.supported_count + report.contradicted_count + report.insufficient_count).toBe(DEMO_INTERVIEW_SESSION.questions.length);
    expect(report.verdicts).toHaveLength(DEMO_INTERVIEW_SESSION.questions.length);
    expect(report.supported_count).toBe(1);
    expect(report.insufficient_count).toBe(4);
  });

  test('keeps all 14 assistant replays within source durations and separates public/video jumps from interview jumps', () => {
    expect(DEMO_ASSISTANT_THREADS).toHaveLength(14);
    const durations = new Map(DEMO_VIDEOS.map(video => [video.video_id, video.duration_ms]));
    durations.set(DEMO_INTERVIEW_SESSION.media_id, DEMO_INTERVIEW_SESSION.duration_ms);
    const mediaKinds = new Set();
    for (const thread of DEMO_ASSISTANT_THREADS) {
      for (const message of thread.messages || []) {
        for (const citation of message.citations || []) {
          const target = citation.media_id || citation.video_id;
          expect(durations.has(target)).toBe(true);
          expect(citation.start_ms).toBeGreaterThanOrEqual(0);
          expect(citation.end_ms).toBeLessThanOrEqual(durations.get(target));
          mediaKinds.add(citation.media_id ? 'interview' : 'video');
        }
      }
    }
    expect(mediaKinds).toEqual(new Set(['video', 'interview']));
    expect(DEMO_TRACES).toHaveLength(8);
    expect(DEMO_TRACES.some(trace => trace.detail.not_executed_tool_calls?.length)).toBe(true);
  });

  test('exports bilingual WebVTT and markdown citations and removes stale share timestamps', () => {
    const captions = DEMO_VIDEOS[0].captions.slice(0, 2);
    const vtt = formatWebVtt(captions);
    expect(vtt.startsWith('WEBVTT\n')).toBe(true);
    expect(vtt).toContain('-->');
    expect(vtt).toContain(captions[0].text);
    expect(vtt).toContain(captions[0].original_text);
    const markdown = formatCaptionMarkdown(captions, '原声引用');
    expect(markdown).toContain('# 原声引用');
    expect(markdown).toContain(captions[0].origin);
    expect(buildTimestampShareUrl('/watch/old-video?t=99', {videoId: DEMO_VIDEOS[0].video_id, startMs: 0}))
      .toBe(`/watch/${DEMO_VIDEOS[0].video_id}`);
    expect(buildTimestampShareUrl('/watch/old-video?t=99', {mediaId: DEMO_INTERVIEW_SESSION.media_id, startMs: 64238}))
      .toBe(`/workbench/${DEMO_INTERVIEW_SESSION.media_id}?t=64`);
  });

  test('round-trips an indented Trace JSON export without changing the structured detail', async () => {
    document.body.innerHTML = '<div id="s18-trace"></div>';
    app = createApp(TraceStudioView, {demoMode: true, token: ''});
    app.mount('#s18-trace');
    await vi.waitFor(() => expect(document.querySelector('[data-trace-studio]')).not.toBeNull());
    await settle(16);
    const source = createDemoState().traces[0].detail;
    const file = new File([JSON.stringify(source, null, 2)], 'trace.json', {type: 'application/json'});
    const input = document.querySelector('input[type="file"][accept*=".json"]');
    Object.defineProperty(input, 'files', {configurable: true, value: [file]});
    input.dispatchEvent(new Event('change', {bubbles: true}));
    await vi.waitFor(() => expect(document.body.textContent).toContain('已离线载入日志 trace.json'));
    expect(document.querySelector('[data-span-inspector]').textContent).toContain(source.dag.nodes[0].node_id);
    expect(document.querySelector('[data-trace-call-ledger]')).not.toBeNull();
  });

  test('keeps a comment draft until the parent confirms a successful publish', async () => {
    let submission = null;
    document.body.innerHTML = '<div id="s18-comment"></div>';
    app = createApp(CommentThread, {
      comments: [],
      canPost: true,
      onSubmit: payload => { submission = payload; },
    });
    app.mount('#s18-comment');
    const input = document.querySelector('[data-comment-input]');
    input.value = '保留失败时的技术问题草稿';
    input.dispatchEvent(new Event('input', {bubbles: true}));
    await settle();
    document.querySelector('[data-comment-submit]').click();
    await settle();
    expect(submission).toBeTruthy();
    expect(input.value).toBe('保留失败时的技术问题草稿');
    submission.onSuccess();
    await nextTick();
    expect(input.value).toBe('');
  });
});
