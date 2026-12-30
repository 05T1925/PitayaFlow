import {readFileSync} from 'node:fs';
import {resolve} from 'node:path';
import {afterEach, beforeEach, describe, expect, test, vi} from 'vitest';
import {createApp, nextTick} from 'vue';
import longIndex from '../../../public/demo-media-long/index.json';
import VideoLearning from '../../VideoLearning.vue';
import {NARRATION_ORIGINS, QUOTABLE_SOURCE_TYPES, VISUAL_QUOTABLE_ORIGINS, isQuotableSegment} from '../../lib/narration.js';
import {DEMO_LONG_VIDEOS, DEMO_VIDEOS, resetSharedDemoState} from '../demo/demoData.js';
import {mapLongVideo, validateLongIndex} from '../demo/longDemo.js';
import longExtraCatalog from '../demo/longExtraCatalog.json';
import TraceStudioView from '../trace/TraceStudioView.vue';
import {DEMO_BASELINE_TRACES, DEMO_LONG_COURSE_TRACE, clearLiveDemoTraces, recordLiveDemoTrace} from '../trace/liveDemoTraces.js';
import EvidenceDiagnostics from '../workbench/EvidenceDiagnostics.vue';

const json = (data, status = 200) => new Response(JSON.stringify(data), {
  status,
  headers: {'Content-Type': 'application/json'},
});
const tick = async () => {
  for (let i = 0; i < 6; i += 1) {
    await Promise.resolve();
    await nextTick();
  }
  await new Promise(resolve => setTimeout(resolve, 0));
  await nextTick();
};

let app;
function mount(component, props = {}) {
  app?.unmount();
  document.body.innerHTML = '<div id="s30-root"></div>';
  app = createApp(component, props);
  app.mount('#s30-root');
  return document.getElementById('s30-root');
}

beforeEach(() => {
  localStorage.clear();
  sessionStorage.clear();
  clearLiveDemoTraces();
  window.history.replaceState({}, '', '/');
  vi.spyOn(HTMLMediaElement.prototype, 'pause').mockImplementation(() => {});
  vi.spyOn(HTMLMediaElement.prototype, 'play').mockResolvedValue();
  vi.spyOn(HTMLMediaElement.prototype, 'load').mockImplementation(() => {});
});

afterEach(() => {
  app?.unmount();
  app = null;
  document.body.replaceChildren();
  clearLiveDemoTraces();
  resetSharedDemoState();
  vi.restoreAllMocks();
  vi.unstubAllGlobals();
  window.history.replaceState({}, '', '/');
});

describe('S30 长片高清海报与 cover_srcset 映射', () => {
  test('全部 26 部视频长片均声明高清 poster，4 部音频保持无视频海报，且 cover_srcset 正确生成', () => {
    const coreVideos = longIndex.items.filter(item => item.kind === 'video');
    const coreAudios = longIndex.items.filter(item => item.kind === 'audio');
    expect(coreVideos).toHaveLength(22);
    expect(coreAudios).toHaveLength(4);
    for (const item of coreVideos) {
      const mapped = DEMO_LONG_VIDEOS.find(video => video.video_id === item.id);
      expect(mapped?.cover_url).toBe(`/demo-media-long/posters/${item.id}-poster.jpg`);
    }
    for (const item of coreAudios) {
      const mapped = DEMO_LONG_VIDEOS.find(video => video.video_id === item.id);
      expect(mapped?.cover_url).toBeNull();
    }

    expect(longExtraCatalog.items).toHaveLength(4);
    for (const item of longExtraCatalog.items) {
      expect(item.poster).toBe(`long/storyboard/${item.id}-poster.jpg`);
    }

    const legacyById = new Map(DEMO_VIDEOS.map(video => [video.video_id, video]));
    const techTalk = DEMO_LONG_VIDEOS.find(video => video.video_id === 'lc-zgc-onramp');
    expect(techTalk.cover_url).toBe('/demo-media-long/posters/lc-zgc-onramp-poster.jpg');
    expect(techTalk.cover_srcset).toBe(
      `${legacyById.get('demo-video-zgc-onramp').cover_url} 512w, /demo-media-long/posters/lc-zgc-onramp-poster.jpg 960w`,
    );

    const animIds = ['lc-sintel', 'lc-tears-of-steel', 'lc-elephants-dream', 'lc-big-buck-bunny'];
    for (const id of animIds) {
      const anim = DEMO_LONG_VIDEOS.find(video => video.video_id === id);
      expect(anim.cover_url).toBe(`/demo-media-long/posters/${id}-poster.jpg`);
      expect(anim.cover_srcset).toBe(`/demo-media-long/posters/${id}-poster.jpg 960w`);
    }

    const extraVideo = DEMO_LONG_VIDEOS.find(video => video.video_id === 'lc-otel-zero-code');
    expect(extraVideo.cover_url).toBe('/demo-media-long/storyboard/lc-otel-zero-code-poster.jpg');
    expect(extraVideo.cover_srcset).toBe('/demo-media-long/storyboard/lc-otel-zero-code-poster.jpg 960w');

    const audio = DEMO_LONG_VIDEOS.find(video => video.video_id === 'lc-fsfe-sfp028');
    expect(audio.cover_url).toBeNull();
    expect(audio.cover_srcset).toBeNull();
  });

  test('validateLongIndex 允许合法本地 poster 并拒绝外部地址或路径穿越', () => {
    expect(validateLongIndex(longIndex).items).toHaveLength(26);
    const sample = longIndex.items[0];
    expect(() => validateLongIndex({
      schema: 'pitayaflow.long-demo-index.v1',
      items: [{...sample, poster: 'https://evil.example/poster.jpg'}],
    })).toThrow('海报路径无效');
    expect(() => validateLongIndex({
      schema: 'pitayaflow.long-demo-index.v1',
      items: [{...sample, poster: 'posters/../secret.jpg'}],
    })).toThrow('海报路径无效');
    const mappedLegacyOnly = mapLongVideo({...sample, poster: null}, {cover_url: '/demo-media/fosdem-zgc-onramp.jpg'});
    expect(mappedLegacyOnly.cover_url).toBe('/demo-media/fosdem-zgc-onramp.jpg');
    expect(mappedLegacyOnly.cover_srcset).toBeNull();
  });
});

describe('S30 前端字幕正向白名单与 INTERACTION 隔离', () => {
  test('narration.js 正向白名单常量与 isQuotableSegment 完整匹配后端 VideoSegmentOrigin 语义', () => {
    expect([...QUOTABLE_SOURCE_TYPES]).toEqual(['NARRATION', 'VISUAL']);
    for (const origin of ['PUBLISHER_ASR', 'COMMUNITY_SUB', 'AUTHOR_FILE', 'LOCAL_ASR', 'ASR', 'SUBTITLE', 'CAPTION', 'MANUAL', 'SYNTHETIC_SCRIPT']) {
      expect(NARRATION_ORIGINS.has(origin)).toBe(true);
      expect(isQuotableSegment({source_type: 'NARRATION', origin, text: '合法字幕原文'})).toBe(true);
    }
    expect(VISUAL_QUOTABLE_ORIGINS.has('OCR')).toBe(true);
    expect(isQuotableSegment({source_type: 'VISUAL', origin: 'OCR', text: '架构图文字'})).toBe(true);
    expect(isQuotableSegment({source_type: 'VISUAL', origin: 'MANUAL', text: '手工画面说明'})).toBe(true);

    // 严格拒绝非白名单类型与非可引用来源
    for (const bad of [
      {source_type: 'INTERACTION', origin: 'ASR', text: '观众互动不能伪装成 ASR'},
      {source_type: 'INTERACTION', origin: 'MANUAL', text: '互动备注'},
      {source_type: 'DANMU', origin: 'PRE_AUTHORED_DEMO', text: '弹幕'},
      {source_type: 'COMMENT', origin: 'PRE_AUTHORED_DEMO', text: '评论'},
      {source_type: 'FUTURE_UNKNOWN_TYPE', origin: 'ASR', text: '未来新增类型默认拒绝'},
      {source_type: 'NARRATION', origin: 'UNKNOWN', text: '未知出处拒绝'},
      {source_type: 'NARRATION', origin: 'DANMU', text: '弹幕出处拒绝'},
      {source_type: 'VISUAL', origin: 'KEYFRAME', text: '仅关键帧'},
      {source_type: 'VISUAL', origin: 'OCR_FAILED', text: '识别失败'},
      {source_type: 'VISUAL', origin: 'OCR_EMPTY', text: '识别为空'},
      {source_type: 'VISUAL', text: '缺省 origin 的画面段'},
      {source_type: 'NARRATION', origin: 'ASR', text: '   '},
      null,
    ]) {
      expect(isQuotableSegment(bad)).toBe(false);
    }
  });

  test('VideoLearning 使用正向白名单隔离 INTERACTION 段，不混入可核对来源且独立展示互动备注', async () => {
    const vid = 'cccccccc-cccc-4ccc-8ccc-cccccccccccc';
    const mixedVideo = {video_id: vid, title: '混合片段课程', duration_ms: 20_000, source_version: 1, status: 'PUBLISHED', owner_id: 2};
    const onlyInteractionId = 'dddddddd-dddd-4ddd-8ddd-dddddddddddd';
    const interactionOnlyVideo = {video_id: onlyInteractionId, title: '仅互动视频', duration_ms: 10_000, source_version: 1, status: 'PUBLISHED', owner_id: 2};

    vi.stubGlobal('fetch', vi.fn(async url => {
      const target = String(url);
      if (target === '/api/v1/videos') return json([mixedVideo, interactionOnlyVideo]);
      if (target === '/api/v1/videos/mine') return json([]);
      if (target === '/api/v1/learning-cards') return json([]);
      if (target.includes(`/videos/${vid}/segments`)) {
        return json([
          {segment_id: 1, start_ms: 0, end_ms: 3000, source_type: 'NARRATION', origin: 'PUBLISHER_ASR', text: '出版方字幕原文'},
          {segment_id: 2, start_ms: 3000, end_ms: 6000, source_type: 'VISUAL', origin: 'OCR', text: 'PPT 关键公式'},
          {segment_id: 3, start_ms: 6000, end_ms: 9000, source_type: 'VISUAL', origin: 'KEYFRAME', text: '纯关键帧占位'},
          {segment_id: 4, start_ms: 9000, end_ms: 12000, source_type: 'INTERACTION', origin: 'MANUAL', text: '观众热议这条弹幕'},
        ]);
      }
      if (target.includes(`/videos/${onlyInteractionId}/segments`)) {
        return json([
          {segment_id: 10, start_ms: 0, end_ms: 2000, source_type: 'INTERACTION', origin: 'MANUAL', text: '只有互动标注'},
        ]);
      }
      if (target.includes('/danmu/window')) {
        return json({items: [], has_more: false, next_after_ms: 0, next_after_id: 0, revision: 0});
      }
      return json([]);
    }));

    const root = mount(VideoLearning, {token: 'test-token', playerReady: true});
    await tick();
    const cards = [...root.querySelectorAll('.media-list button')];
    cards[0].click();
    await tick();

    const quotableItems = [...root.querySelectorAll('.source-list li')];
    expect(quotableItems).toHaveLength(2);
    expect(quotableItems.map(li => li.textContent).join('\n')).toContain('出版方字幕原文');
    expect(quotableItems.map(li => li.textContent).join('\n')).toContain('PPT 关键公式');
    expect(quotableItems.map(li => li.textContent).join('\n')).not.toContain('观众热议这条弹幕');
    expect(quotableItems.map(li => li.textContent).join('\n')).not.toContain('纯关键帧占位');

    const interactionBox = root.querySelector('[data-interaction-segments]');
    expect(interactionBox).not.toBeNull();
    expect(interactionBox.textContent).toContain('互动备注');
    expect(interactionBox.textContent).toContain('观众热议这条弹幕');

    // 切换到仅有 INTERACTION 段的视频：不可提问、可核对来源列表为空
    cards[1].click();
    await tick();
    expect(root.querySelectorAll('.source-list li')).toHaveLength(0);
    expect(root.querySelector('[data-interaction-segments]').textContent).toContain('只有互动标注');
    const askBtn = [...root.querySelectorAll('button')].find(btn => btn.textContent.includes('问视频'));
    expect(askBtn.disabled).toBe(true);
  });

  test('EvidenceDiagnostics 使用正向白名单过滤核验下拉与本地模式报告，并显式提示已隔离互动段', async () => {
    const segments = [
      {segment_id: 'seg-pub', start_ms: 0, end_ms: 2000, source_type: 'NARRATION', origin: 'PUBLISHER_ASR', text: '延迟控制在 1 毫秒以内。'},
      {segment_id: 'seg-kf', start_ms: 2000, end_ms: 4000, source_type: 'VISUAL', origin: 'KEYFRAME', text: '无文字关键帧'},
      {segment_id: 'seg-int', start_ms: 4000, end_ms: 6000, source_type: 'INTERACTION', origin: 'ASR', text: '互动评论不得混入核验'},
    ];
    const root = mount(EvidenceDiagnostics, {
      demoMode: true,
      videoId: 'lc-zgc-onramp',
      segments,
    });
    await tick();

    const options = [...root.querySelectorAll('select option')].filter(opt => ['seg-pub', 'seg-kf', 'seg-int'].includes(opt.value));
    expect(options.map(opt => opt.value)).toEqual(['seg-pub']);
    expect(root.querySelector('[data-interaction-excluded-notice]').textContent).toContain('1 条互动片段');

    // 切换到四模式洞察报告，生成的通用报告只含白名单原文，不含 INTERACTION
    [...root.querySelectorAll('[data-evidence-subtabs] button')].find(b => b.textContent.includes('四模式')).click();
    await tick();
    root.querySelector('[data-generate-mode="GENERAL"]').click();
    await tick();
    const reportEl = root.querySelector('[data-mode-report]');
    expect(reportEl.textContent).toContain('延迟控制在 1 毫秒以内');
    expect(reportEl.textContent).not.toContain('互动评论不得混入核验');

    // 仅有 INTERACTION 和未知来源时禁止生成与核验
    const blockedRoot = mount(EvidenceDiagnostics, {
      demoMode: true,
      videoId: 'lc-empty',
      segments: [
        {segment_id: 'only-int', start_ms: 0, end_ms: 1000, source_type: 'INTERACTION', origin: 'MANUAL', text: '仅互动'},
        {segment_id: 'only-unknown', start_ms: 1000, end_ms: 2000, source_type: 'SOMETHING_NEW', origin: 'ASR', text: '未知类型'},
      ],
    });
    await tick();
    expect(blockedRoot.querySelector('[data-run-verify]').disabled).toBe(true);
    expect(blockedRoot.querySelector('[data-run-agent-loop]').disabled).toBe(true);
  });
});

describe('S30 Trace URL 边界与 GitHub Pages 静态深链预生成', () => {
  test('演示模式下 /traces 保持内置 9 条干净深链、live-trace-* 改走 query、LOCAL_LOG 不写入 /traces/<id>', async () => {
    window.history.replaceState({}, '', '/traces');
    const liveRun = recordLiveDemoTrace({title: '实时检索', scenario: 'VIDEO_QA'});
    expect(liveRun.attempt_id.startsWith('live-trace-')).toBe(true);

    const root = mount(TraceStudioView, {demoMode: true});
    await tick();

    // 默认选中列表第一条 live-trace-*：应回落为 /traces?attempt=live-trace-*
    expect(window.location.pathname).toBe('/traces');
    expect(window.location.search).toBe(`?attempt=${encodeURIComponent(liveRun.attempt_id)}`);

    // 选中内置演示 Trace：保留干净路径 /traces/<attemptId>
    root.querySelector('[data-trace-run="demo-trace-review-01"]').click();
    await tick();
    expect(window.location.pathname).toBe('/traces/demo-trace-review-01');
    expect(window.location.search).toBe('');

    // 在演示模式下离线导入 LOCAL_LOG：绝不把离线 ID 写入 /traces/<id> 或 ?attempt=
    const fileInput = root.querySelector('input[type="file"]');
    const importedLog = {
      attempt_id: 'offline-secret-run-99',
      scenario: 'VIDEO_QA',
      status: 'SUCCEEDED',
      timeline: [{seq: 1, status: 'ok', name: 'security_guard'}],
    };
    Object.defineProperty(fileInput, 'files', {
      configurable: true,
      value: [{size: 256, text: async () => JSON.stringify(importedLog)}],
    });
    fileInput.dispatchEvent(new Event('change'));
    await tick();

    expect(root.textContent).toContain('已离线载入日志');
    expect(window.location.pathname).toBe('/traces');
    expect(window.location.search).toBe('');
    expect(window.history.state?.localTraceId).toBe('offline-secret-run-99');
  });

  test('全部 9 条内置演示 Trace ID 与 vite.config.js / pages.yml 预生成深链保持一致', () => {
    const expectedIds = [
      ...DEMO_BASELINE_TRACES.map(item => item.attempt_id),
      DEMO_LONG_COURSE_TRACE.attempt_id,
    ];
    expect(expectedIds).toHaveLength(9);
    expect(new Set(expectedIds)).toEqual(new Set([
      'demo-trace-review-01',
      'demo-trace-audit-02',
      'demo-trace-companion-03',
      'demo-trace-videoqa-04',
      'demo-trace-guard-05',
      'demo-trace-watch-06',
      'demo-trace-compact-07',
      'demo-trace-fast-08',
      'demo-trace-longasr-09',
    ]));

    const viteConfig = readFileSync(resolve(import.meta.dirname, '../../../vite.config.js'), 'utf8');
    expect(viteConfig).toContain('liveDemoTraces.js');
    expect(viteConfig).toContain("resolve(outputDir, 'traces')");

    const pagesYml = readFileSync(resolve(import.meta.dirname, '../../../../../.github/workflows/pages.yml'), 'utf8');
    for (const id of expectedIds) {
      expect(pagesYml).toContain(`traces/${id}`);
    }
  });
});
