// @vitest-environment jsdom
import {afterEach, beforeEach, describe, expect, it, vi} from 'vitest';
import {createApp, nextTick} from 'vue';
import CommunityHub from '../community/CommunityHub.vue';
import DualPaneWorkbench from '../workbench/DualPaneWorkbench.vue';
import {
  DEMO_INTERVIEW_SESSION,
  DEMO_VIDEOS,
  demoMediaUrl,
  resetSharedDemoState,
} from '../demo/demoData.js';

let app;

async function settle(rounds = 10) {
  for (let index = 0; index < rounds; index += 1) {
    await Promise.resolve();
    await nextTick();
  }
}

function mount(component, props = {}) {
  document.body.innerHTML = '<div id="s16-root"></div>';
  app = createApp(component, props);
  app.mount('#s16-root');
  return document.getElementById('s16-root');
}

function countCommentNodes(comments) {
  return (comments || []).reduce((total, comment) => total + 1 + (comment.replies?.length || 0), 0);
}

describe('S16 real media playback and interaction', () => {
  beforeEach(() => {
    resetSharedDemoState();
    vi.useRealTimers();
    vi.spyOn(HTMLMediaElement.prototype, 'pause').mockImplementation(() => {});
    vi.spyOn(HTMLMediaElement.prototype, 'load').mockImplementation(() => {});
    vi.spyOn(HTMLMediaElement.prototype, 'play').mockResolvedValue();
  });

  afterEach(() => {
    app?.unmount();
    app = null;
    vi.restoreAllMocks();
    vi.useRealTimers();
  });

  it('uses 26 unique real covers, original MP4 and MP3 sources, dense danmaku, and threaded comments', () => {
    expect(DEMO_VIDEOS).toHaveLength(27);
    expect(DEMO_VIDEOS.filter(item => item.media_kind === 'MP3')).toHaveLength(1);
    const covers = new Set();
    let danmakuTotal = 0;
    let commentTotal = 0;
    for (const video of DEMO_VIDEOS) {
      if (video.media_kind === 'MP3') {
        expect(video.playback_url).toMatch(/\/model-f\.mp3$/);
        expect(video.cover_url).toBe('');
        expect(video.preview_url).toBeNull();
        expect(video.keyframes).toEqual([]);
      } else {
        expect(video.cover_url).toMatch(/\.jpg$/);
        expect(video.cover_url).toBe(demoMediaUrl(video.cover_url.split('/').at(-1)));
        expect(video.cover_url).not.toContain('data:image/svg+xml');
        expect(video.playback_url).toMatch(/\.mp4$/);
        expect(video.preview_url).toBe(video.playback_url);
        expect(video.media_kind).toBe('MP4');
        covers.add(video.cover_url);
      }
      expect(video.has_audio).toBe(true);
      expect(video.license_attribution).toBeTruthy();
      const ambient = video.audio_source === 'ORIGINAL_AMBIENT';
      expect(video.danmaku.length).toBeGreaterThanOrEqual(ambient ? 2 : 4);
      for (const item of video.danmaku) {
        expect(item.playback_ms).toBeGreaterThanOrEqual(0);
        expect(item.playback_ms).toBeLessThanOrEqual(video.duration_ms);
        expect(['scroll', 'top', 'bottom']).toContain(item.mode);
        expect(['white', 'gold', 'cyan', 'pink', 'green']).toContain(item.color);
      }
      danmakuTotal += video.danmaku.length;
      expect(video.comments.length).toBeGreaterThanOrEqual(ambient ? 1 : 3);
      expect(video.comments.every(comment => comment.body && comment.replies?.length)).toBe(true);
      commentTotal += countCommentNodes(video.comments);
      for (const chapter of video.chapters) {
        expect(chapter.start_ms).toBeGreaterThanOrEqual(0);
        expect(chapter.end_ms).toBeLessThanOrEqual(video.duration_ms);
      }
      for (const keyframe of video.keyframes) {
        expect(keyframe.sprite_url).toMatch(/-kf\.jpg$/);
        expect([0, 1, 2]).toContain(keyframe.sprite_index);
        expect(keyframe.sprite_count).toBe(3);
        expect(keyframe.start_ms).toBeLessThanOrEqual(video.duration_ms);
      }
    }
    expect(covers).toHaveLength(26);
    expect(danmakuTotal).toBe(137);
    expect(commentTotal).toBe(194);
  });

  it('keeps the interview MP3 and exact nine segment boundaries', () => {
    expect(DEMO_INTERVIEW_SESSION.kind).toBe('MP3');
    expect(DEMO_INTERVIEW_SESSION.playback_url).toBe(demoMediaUrl('interview-cache-demo.mp3'));
    expect(DEMO_INTERVIEW_SESSION.size_bytes).toBe(439005);
    expect(DEMO_INTERVIEW_SESSION.duration_ms).toBe(73091);
    expect(DEMO_INTERVIEW_SESSION.has_audio).toBe(true);
    expect(DEMO_INTERVIEW_SESSION.segments.map(segment => [segment.segment_id, segment.start_ms, segment.end_ms])).toEqual([
      ['seg-01', 600, 8022],
      ['seg-02', 8622, 28366],
      ['seg-03', 28966, 32012],
      ['seg-04', 32612, 40467],
      ['seg-05', 41067, 46812],
      ['seg-06', 47412, 52784],
      ['seg-07', 53384, 57788],
      ['seg-08', 58388, 63638],
      ['seg-09', 64238, 72469],
    ]);
    expect(DEMO_INTERVIEW_SESSION.questions).toHaveLength(5);
    expect(DEMO_INTERVIEW_SESSION.questions.every(question => question.start_ms >= 0 && question.end_ms <= 73091)).toBe(true);
  });

  it('renders native video and audio sources in demo mode even when playerReady is false', async () => {
    const videoRoot = mount(DualPaneWorkbench, {demoMode: true, playerReady: false, selectedVideo: DEMO_VIDEOS[0]});
    await settle(14);
    const video = videoRoot.querySelector('video');
    expect(video).not.toBeNull();
    expect(video.getAttribute('src')).toBe(DEMO_VIDEOS[0].playback_url);
    expect(video.getAttribute('poster')).toBe(DEMO_VIDEOS[0].cover_url);
    expect(videoRoot.querySelector('[data-workbench-play]').textContent).toContain('播放');
    expect(videoRoot.querySelector('[data-workbench-play]').textContent).not.toContain('模拟播放');
    app.unmount();
    app = null;

    const interviewRoot = mount(DualPaneWorkbench, {demoMode: true, playerReady: false});
    await settle(14);
    const audio = interviewRoot.querySelector('audio');
    expect(audio).not.toBeNull();
    expect(audio.getAttribute('src')).toBe(DEMO_INTERVIEW_SESSION.playback_url);
    expect(interviewRoot.querySelector('[data-media-license]')).not.toBeNull();
    expect(interviewRoot.querySelector('[data-workbench-play]').textContent).toContain('播放');
    expect(interviewRoot.querySelector('[data-workbench-play]').textContent).not.toContain('模拟播放');
    expect(interviewRoot.querySelectorAll('.pf-stage-wave__bar')).toHaveLength(64);
    interviewRoot.querySelector('[data-report-jump="q-3"]').click();
    await settle(3);
    expect(interviewRoot.querySelector('[data-workbench-time]').textContent).toBe('00:41');
    expect(audio.currentTime).toBeCloseTo(41.067, 3);

    app.unmount();
    app = null;
    const fallbackRoot = mount(DualPaneWorkbench, {
      demoMode: true,
      playerReady: false,
      selectedVideo: {video_id: 'no-url-video', title: '无地址演示素材', duration_ms: 1000, chapters: []},
    });
    await settle(18);
    expect(fallbackRoot.querySelector('[data-dual-workbench]')).not.toBeNull();
  });

  it('mounts one muted hover preview after 260ms and removes it on leave', async () => {
    vi.useFakeTimers();
    const root = mount(CommunityHub, {demoMode: true});
    await settle(14);
    // 选取带有本地短片预览地址的卡片验证静音 <video> 悬停挂载与离场卸载
    const previewCard = root.querySelector('[data-community-video="lc-firefox-llm-review"], [data-community-video="demo-video-steam-engine"], [data-community-video^="demo-video-"]');
    const cover = previewCard?.querySelector('.pf-comm-card__cover') || root.querySelector('.pf-comm-card__cover');
    expect(cover).not.toBeNull();
    cover.dispatchEvent(new MouseEvent('mouseenter', {bubbles: true}));
    vi.advanceTimersByTime(300);
    await settle(4);
    expect(root.querySelectorAll('.pf-comm-card__video-preview')).toHaveLength(1);
    expect(root.querySelector('.pf-comm-card__video-preview').muted).toBe(true);
    cover.dispatchEvent(new MouseEvent('mouseleave', {bubbles: true}));
    await settle(4);
    expect(root.querySelectorAll('.pf-comm-card__video-preview')).toHaveLength(0);
  });
});
