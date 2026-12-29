import {afterEach, beforeEach, describe, expect, test, vi} from 'vitest';
import {createApp, h, nextTick, ref} from 'vue';
import '../demo/demoData.js';
import {DEMO_LONG_VIDEOS, DEMO_VIDEOS, resetSharedDemoState} from '../demo/demoData.js';
import {rememberDemoPosts, restoreDemoPosts} from '../demo/demoInteractions.js';
import CommunityHub from '../community/CommunityHub.vue';
import CommentThread from '../community/CommentThread.vue';
import DualPaneWorkbench from '../workbench/DualPaneWorkbench.vue';
import LiveDanmuStage from '../workbench/LiveDanmuStage.vue';

let app;
async function settle() {
  for (let i = 0; i < 12; i += 1) {
    await Promise.resolve();
    await nextTick();
  }
}
function mount(Component, props = {}) {
  document.body.innerHTML = '<div id="s23-root"></div>';
  app = createApp({ render: () => h(Component, props) });
  app.mount('#s23-root');
  return document.getElementById('s23-root');
}

beforeEach(() => {
  sessionStorage.clear();
  localStorage.clear();
  resetSharedDemoState();
  HTMLElement.prototype.scrollTo = vi.fn();
  vi.spyOn(HTMLMediaElement.prototype, 'pause').mockImplementation(() => {});
  vi.spyOn(HTMLMediaElement.prototype, 'play').mockResolvedValue();
  vi.spyOn(HTMLMediaElement.prototype, 'load').mockImplementation(() => {});
});

afterEach(() => {
  app?.unmount();
  app = null;
  delete HTMLElement.prototype.scrollTo;
  vi.restoreAllMocks();
  vi.unstubAllGlobals();
  document.body.innerHTML = '';
});

describe('S23 full-chain experience regressions', () => {
  test('all 22 long videos carry real FFmpeg storyboard keyframes, non-empty segments and natural varied metrics', () => {
    expect(DEMO_LONG_VIDEOS).toHaveLength(26);
    const videos = DEMO_LONG_VIDEOS.filter(v => v.kind === 'video');
    expect(videos).toHaveLength(22);
    for (const v of videos) {
      expect(v.keyframes.length, v.video_id).toBeGreaterThanOrEqual(3);
      expect(v.keyframes.every(k => Boolean(k.sprite_url && k.sprite_cols > 0 && k.sprite_rows > 0)), v.video_id).toBe(true);
      expect(v.play_count, v.video_id).toBeGreaterThan(500);
      expect(v.like_count, v.video_id).toBeGreaterThan(20);
      expect(v.favorite_count, v.video_id).toBeGreaterThan(10);
      expect(v.comment_count, v.video_id).toBeGreaterThanOrEqual(15);
    }
    // 评论数呈现自然多样化分布（不再千篇一律相同数字）
    const distinctCommentCounts = new Set(DEMO_LONG_VIDEOS.map(v => v.comment_count));
    expect(distinctCommentCounts.size).toBeGreaterThanOrEqual(8);
    // 所有保留短片也不再出现 0 播放 / 0 点赞 / 0 收藏
    for (const s of DEMO_VIDEOS) {
      expect(s.play_count, s.video_id).toBeGreaterThan(0);
      expect(s.like_count, s.video_id).toBeGreaterThan(0);
      expect(s.favorite_count, s.video_id).toBeGreaterThan(0);
    }
    // 有字幕长片全部打通 segments 与 evidence_report
    const postgres = DEMO_LONG_VIDEOS.find(v => v.video_id === 'lc-postgres-20y');
    expect(postgres.segments.length).toBe(851);
    expect(postgres.evidence_report?.verdicts?.length).toBeGreaterThan(0);
  });

  test('CommunityHub removes oversized banner, surfaces full-length works directly with zero fetch, and filters by format', async () => {
    const fetchMock = vi.fn();
    vi.stubGlobal('fetch', fetchMock);
    const root = mount(CommunityHub, { demoMode: true, token: '' });
    await settle();
    expect(fetchMock).not.toHaveBeenCalled();
    expect(root.querySelector('[aria-label="长片频道入口"]')).toBeNull();
    expect(root.querySelector('[data-format-filter]')).not.toBeNull();
    // 默认信息流首屏应包含完整长片（lc-*）且不含重复的 23s FOSDEM 切片
    const renderedIds = [
      ...[...root.querySelectorAll('[data-hero-pick]')].map(el => el.getAttribute('data-hero-pick')),
      ...[...root.querySelectorAll('[data-community-video]')].map(el => el.getAttribute('data-community-video')),
    ];
    expect(renderedIds.some(id => id.startsWith('lc-'))).toBe(true);
    expect(renderedIds).not.toContain('demo-video-zgc-onramp');
    // 点击「完整原片」筛选仅显示 26 部完整原片
    root.querySelector('[data-long-demo-entry]').click();
    await settle();
    const longOnlyIds = [
      ...[...root.querySelectorAll('[data-hero-pick]')].map(el => el.getAttribute('data-hero-pick')),
      ...[...root.querySelectorAll('[data-community-video]')].map(el => el.getAttribute('data-community-video')),
    ];
    expect(longOnlyIds).toHaveLength(26);
    expect(longOnlyIds.every(id => id.startsWith('lc-'))).toBe(true);
  });

  test('LiveDanmuStage keeps flying bullets alive across playhead ticks until animationend and renders self-sent bullets immediately when paused', async () => {
    const currentMs = ref(1000);
    const paused = ref(false);
    const items = ref([
      { danmu_id: 'dm-flight-1', playback_ms: 1000, text: '全程完整飞越测试弹幕', mode: 'scroll', color: 'white' },
    ]);
    const sent = [];
    document.body.innerHTML = '<div id="s23-dm"></div>';
    app = createApp({
      render: () => h(LiveDanmuStage, {
        videoId: 'lc-postgres-20y',
        sourceVersion: 1,
        items: items.value,
        currentMs: currentMs.value,
        paused: paused.value,
        demoMode: true,
        isReal: false,
        onSent: e => { sent.push(e); items.value = [...items.value, e]; },
      }),
    });
    app.mount('#s23-dm');
    await settle();

    const bullet = document.querySelector('[data-danmu-bullet="dm-flight-1"]');
    expect(bullet).not.toBeNull();
    // 飞行位移变量必须大于舞台宽度，保证完全离开左边界
    const travel = Number(bullet.style.getPropertyValue('--danmu-travel').replace('px', ''));
    expect(travel).toBeLessThan(-700);

    // 播放推进 7.5 秒（超过旧版 6500ms 截断窗）仍在屏幕上完整飞行，绝不半路卸载消失！
    for (let t = 2000; t <= 8500; t += 1000) {
      currentMs.value = t;
      await nextTick();
    }
    expect(document.querySelector('[data-danmu-bullet="dm-flight-1"]')).not.toBeNull();

    // 仅当 animationend 触发后正常回收
    document.querySelector('[data-danmu-bullet="dm-flight-1"]').dispatchEvent(new Event('animationend'));
    await nextTick();
    expect(document.querySelector('[data-danmu-bullet="dm-flight-1"]')).toBeNull();

    // 暂停状态下发送自己的弹幕，立刻以屏内可见预览态渲染（不卡在屏幕外），恢复播放后解除定格
    paused.value = true;
    await nextTick();
    const input = document.querySelector('[data-danmu-input]');
    input.value = '暂停时发弹幕也能立刻看到';
    input.dispatchEvent(new Event('input', { bubbles: true }));
    await nextTick();
    document.querySelector('[data-danmu-send]').click();
    await settle();

    expect(sent).toHaveLength(1);
    const selfBullet = document.querySelector(`[data-danmu-bullet="${sent[0].danmu_id}"]`);
    expect(selfBullet).not.toBeNull();
    expect(selfBullet.classList.contains('is-self')).toBe(true);
    expect(selfBullet.classList.contains('is-paused-preview')).toBe(true);

    paused.value = false;
    await nextTick();
    expect(document.querySelector(`[data-danmu-bullet="${sent[0].danmu_id}"]`).classList.contains('is-paused-preview')).toBe(false);
  });

  test('long-video watch workbench renders real sprite keyframes, non-empty audio-visual fusion cards, unified transcript, and persists lc-* posts', async () => {
    const postgres = DEMO_LONG_VIDEOS.find(v => v.video_id === 'lc-postgres-20y');
    const root = mount(DualPaneWorkbench, { demoMode: true, selectedVideo: postgres });
    await settle();

    // 统一逐字稿已在 CourseStudy 内渲染，外部不再有重复简陋面板
    expect(root.querySelectorAll('[data-transcript-panel]')).toHaveLength(1);
    expect(root.querySelector('[data-transcript-panel]').textContent).toContain('851 条');

    // 音画融合时序卡非空且渲染真实 FFmpeg 雪碧图
    root.querySelector('[data-study-fusion-tab]').click();
    await settle();
    expect(root.querySelectorAll('.pf-fusion-timeline__row').length).toBeGreaterThanOrEqual(6);
    expect(root.querySelector('.pf-fusion-timeline__sprite')).not.toBeNull();

    // 关键帧 Tab 渲染真实 FFmpeg 雪碧图而非假 SVG 占位条
    root.querySelector('[data-workbench-tab="keyframes"]').click();
    await settle();
    const sprites = root.querySelectorAll('.pf-ui-kf-thumb__sprite');
    expect(sprites.length).toBeGreaterThanOrEqual(6);
    expect(sprites[0].style.backgroundImage).toContain('/demo-media-long/storyboard/');

    // 长片评论区展示单个头部披露徽章与可点击时间锚点胶囊
    const seekSpy = vi.fn();
    app.unmount();
    const cmRoot = mount(CommentThread, {
      comments: postgres.comments,
      totalActive: postgres.comment_count,
      maxMs: postgres.duration_ms,
      onSeek: seekSpy,
    });
    await settle();
    expect(cmRoot.querySelectorAll('[data-prewritten-badge]')).toHaveLength(1);
    const anchorBtn = cmRoot.querySelector('[data-comment-time-anchor]');
    expect(anchorBtn).not.toBeNull();
    anchorBtn.click();
    expect(seekSpy).toHaveBeenCalled();

    // 长片 lc-* 的自发评论与自发弹幕持久化可跨刷新恢复
    const copy = structuredClone(postgres);
    copy.comments.unshift({
      comment_id: 'cm-w-9991',
      video_id: copy.video_id,
      author_id: 999,
      author_name: '当前体验用户',
      body: '长片持久化评论验证',
      parent_id: null,
      replies: [],
      created_at: '2026-12-29T12:00:00Z',
    });
    copy.danmaku.push({
      danmu_id: 'dm-self-lc-1',
      video_id: copy.video_id,
      source_version: 1,
      playback_ms: 12000,
      text: '长片持久化弹幕验证',
      color: 'pink',
      mode: 'scroll',
      is_self: true,
    });
    expect(rememberDemoPosts(copy)).toBe(true);
    const fresh = structuredClone(postgres);
    restoreDemoPosts(fresh);
    expect(fresh.comments.some(c => c.comment_id === 'cm-w-9991')).toBe(true);
    expect(fresh.danmaku.some(d => d.danmu_id === 'dm-self-lc-1')).toBe(true);
  });
});
