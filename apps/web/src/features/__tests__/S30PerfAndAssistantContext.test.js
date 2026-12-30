// @vitest-environment jsdom
import {readFileSync} from 'node:fs';
import {resolve} from 'node:path';
import {afterEach, beforeEach, describe, expect, test, vi} from 'vitest';
import {createApp, h, nextTick, ref} from 'vue';
import App from '../../App.vue';
import CoverImage from '../../components/CoverImage.vue';
import VideoCard from '../../components/VideoCard.vue';
import AssistantStudioView from '../assistant/AssistantStudioView.vue';
import CompanionAssistant from '../assistant/CompanionAssistant.vue';
import CommunityHub from '../community/CommunityHub.vue';
import CreatorSpaceView from '../community/CreatorSpaceView.vue';
import {DEMO_ASSISTANT_THREADS} from '../demo/demoAssistantThreads.js';
import {DEMO_LONG_VIDEOS, DEMO_VIDEOS, createDemoState, resetSharedDemoState} from '../demo/demoData.js';
import {DEMO_CHANNELS, DEMO_HOT_SEARCHES, buildDemoManifest, toDemoCardSummary} from '../demo/demoManifest.js';
import {LIVE_TRACES_KEY, clearLiveDemoTraces} from '../trace/liveTraceStorage.js';
import DualPaneWorkbench from '../workbench/DualPaneWorkbench.vue';

const json = (data, status = 200) => new Response(JSON.stringify(data), {
  status,
  headers: {'Content-Type': 'application/json'},
});
const tick = async () => {
  await Promise.resolve();
  await new Promise(resolveFn => setTimeout(resolveFn, 0));
  await nextTick();
};
const get = selector => document.querySelector(selector);
const all = selector => [...document.querySelectorAll(selector)];

let app = null;
function mount(component, props = {}) {
  app?.unmount();
  document.body.innerHTML = '<div id="s30-root"></div>';
  app = createApp(component, props);
  app.mount('#s30-root');
  return get('#s30-root');
}

function mountRender(renderFn) {
  app?.unmount();
  document.body.innerHTML = '<div id="s30-root"></div>';
  app = createApp({render: renderFn});
  app.mount('#s30-root');
  return get('#s30-root');
}

beforeEach(() => {
  localStorage.clear();
  sessionStorage.clear();
  window.history.replaceState({}, '', '/');
  vi.spyOn(HTMLMediaElement.prototype, 'pause').mockImplementation(() => {});
  vi.spyOn(HTMLMediaElement.prototype, 'play').mockResolvedValue();
});

afterEach(() => {
  app?.unmount();
  app = null;
  document.body.replaceChildren();
  resetSharedDemoState();
  vi.restoreAllMocks();
  vi.unstubAllGlobals();
  window.history.replaceState({}, '', '/');
});

describe('S30 1.2 & 1.3: CoverImage 5-state machine, retry cache-bust, srcset/sizes & no-sprite takeover', () => {
  test('CoverImage handles idle/MISSING_URL, loading -> loaded, error -> retrying with ?pf_retry=N up to 2 retries and src reset', async () => {
    const src = ref('');
    const states = [];
    mountRender(() => h(CoverImage, {
      src: src.value,
      srcset: '/img-480.jpg 480w, /img-960.jpg 960w',
      sizes: '(max-width: 768px) 94vw, 280px',
      alt: '测试封面',
      loading: 'eager',
      fetchpriority: 'high',
      fallbackLabel: '系统设计',
      onStateChange: payload => states.push(payload),
    }));

    const root = get('.pf-cover-image');
    expect(root.dataset.coverState).toBe('idle');
    expect(root.dataset.coverErrorReason).toBe('MISSING_URL');
    expect(get('img')).toBeNull();
    expect(get('[data-cover-retry]')).toBeNull();
    expect(root.textContent).toContain('系统设计');

    src.value = '/api/v1/videos/v1/cover?sourceVersion=2';
    await nextTick();
    expect(root.dataset.coverState).toBe('loading');
    let img = get('img');
    expect(img).not.toBeNull();
    expect(img.getAttribute('src')).toBe('/api/v1/videos/v1/cover?sourceVersion=2');
    expect(img.getAttribute('srcset')).toBe('/img-480.jpg 480w, /img-960.jpg 960w');
    expect(img.getAttribute('sizes')).toBe('(max-width: 768px) 94vw, 280px');
    expect(img.getAttribute('width')).toBe('960');
    expect(img.getAttribute('height')).toBe('540');
    expect(img.getAttribute('loading')).toBe('eager');
    expect(img.getAttribute('fetchpriority')).toBe('high');

    // Load succeeds -> loaded
    img.dispatchEvent(new Event('load'));
    await nextTick();
    expect(root.dataset.coverState).toBe('loaded');
    expect(root.dataset.coverErrorReason).toBeUndefined();

    // Error -> error + explicit retry button (0/2)
    img.dispatchEvent(new Event('error'));
    await nextTick();
    expect(root.dataset.coverState).toBe('error');
    expect(root.dataset.coverErrorReason).toBe('NETWORK_OR_DECODE');
    expect(get('img')).toBeNull();
    const retryBtn1 = get('[data-cover-retry]');
    expect(retryBtn1).not.toBeNull();
    expect(retryBtn1.disabled).toBe(false);
    expect(retryBtn1.textContent.trim()).toBe('重试封面 (0/2)');

    // Retry #1 -> retrying + &pf_retry=1
    retryBtn1.click();
    await nextTick();
    expect(root.dataset.coverState).toBe('retrying');
    expect(root.dataset.coverRetries).toBe('1');
    img = get('img');
    expect(img.getAttribute('src')).toBe('/api/v1/videos/v1/cover?sourceVersion=2&pf_retry=1');
    expect(img.getAttribute('srcset')).toContain('/img-480.jpg?pf_retry=1 480w');

    // Error again -> retry button (1/2)
    img.dispatchEvent(new Event('error'));
    await nextTick();
    const retryBtn2 = get('[data-cover-retry]');
    expect(retryBtn2.textContent.trim()).toBe('重试封面 (1/2)');

    // Retry #2 -> retrying + &pf_retry=2
    retryBtn2.click();
    await nextTick();
    expect(root.dataset.coverRetries).toBe('2');
    img = get('img');
    expect(img.getAttribute('src')).toBe('/api/v1/videos/v1/cover?sourceVersion=2&pf_retry=2');

    // Error 3rd time -> exhausted (2/2) and disabled
    img.dispatchEvent(new Event('error'));
    await nextTick();
    const retryBtn3 = get('[data-cover-retry]');
    expect(retryBtn3.disabled).toBe(true);
    expect(retryBtn3.textContent.trim()).toBe('已重试 (2/2)');

    // Src change resets state machine
    src.value = '/covers/fresh.jpg';
    await nextTick();
    expect(root.dataset.coverState).toBe('loading');
    expect(root.dataset.coverRetries).toBe('0');
    expect(get('img').getAttribute('src')).toBe('/covers/fresh.jpg');
    expect(states.length).toBeGreaterThanOrEqual(6);
  });

  test('CommunityHub hero side 6 cards use 2 eager + 4 lazy, sizes attrs, and failed card never substitutes low-res sprite', async () => {
    const entries = Array.from({length: 12}, (_, i) => ({
      video_id: `v-${i}`,
      title: `课程 ${i}`,
      source_version: 1,
      duration_ms: 120_000,
      status: 'PUBLISHED',
      cover_url: `/covers/v-${i}.jpg`,
      cover_srcset: `/covers/v-${i}-480.jpg 480w, /covers/v-${i}-960.jpg 960w`,
      cover_sprite: {sprite_url: `/sprites/v-${i}.jpg`, sprite_cols: 5, sprite_rows: 5, sprite_col: 1, sprite_row: 1},
      owner_id: 100 + i,
      channel_name: '后端工程',
    }));
    vi.stubGlobal('fetch', vi.fn(async url => json({items: url.includes('/feed') ? entries : []})));
    const open = vi.fn();
    mount(CommunityHub, {onOpenWorkbench: open});
    await vi.waitFor(() => expect(all('.pf-ui-hero-cards .pf-comm-card__img')).toHaveLength(6));

    // Hero sizes & fetchpriority
    const heroImg = get('.pf-ui-hero-carousel__img');
    expect(heroImg.getAttribute('loading')).toBe('eager');
    expect(heroImg.getAttribute('fetchpriority')).toBe('high');
    expect(heroImg.getAttribute('sizes')).toBe('(max-width: 768px) 94vw, 560px');
    expect(heroImg.getAttribute('srcset')).toContain('480w');

    // Hero side 6 cards: first 2 eager, remaining 4 lazy
    const sideImgs = all('.pf-ui-hero-cards .pf-comm-card__img');
    expect(sideImgs.map(img => img.getAttribute('loading'))).toEqual(['eager', 'eager', 'lazy', 'lazy', 'lazy', 'lazy']);
    expect(sideImgs[0].getAttribute('sizes')).toBe('(max-width: 768px) 94vw, (max-width: 1200px) 32vw, 280px');

    // Failing side card shows explicit retry button with ?pf_retry=1 and does NOT render cover_sprite fallback
    const firstSideCard = get('.pf-ui-hero-cards .pf-comm-card');
    sideImgs[0].dispatchEvent(new Event('error'));
    await nextTick();
    expect(firstSideCard.querySelector('.pf-comm-card__sprite')).toBeNull();
    const retryBtn = firstSideCard.querySelector('[data-cover-retry]');
    expect(retryBtn).not.toBeNull();
    expect(retryBtn.textContent.trim()).toBe('重试封面 (0/2)');
    retryBtn.click();
    await nextTick();
    expect(open).not.toHaveBeenCalled();
    expect(firstSideCard.querySelector('img.pf-comm-card__img').getAttribute('src')).toBe('/covers/v-1.jpg?pf_retry=1');
  });

  test('CreatorSpaceView & VideoCard use CoverImage without silently substituting cover_sprite', async () => {
    vi.stubGlobal('fetch', vi.fn(async url => {
      if (url.includes('/space')) {
        return json({
          user_id: 42,
          username: '架构师甲',
          public_video_count: 1,
          follower_count: 120,
          videos: [{
            video_id: 'sp-1',
            title: '空间作品',
            duration_ms: 60_000,
            cover_url: '/covers/sp-1.jpg',
            cover_srcset: '/covers/sp-1-480.jpg 480w',
            cover_sprite: {sprite_url: '/sprites/lowres.jpg', sprite_cols: 4, sprite_rows: 4, sprite_col: 0, sprite_row: 0},
          }],
        });
      }
      return json({items: []});
    }));
    mount(CreatorSpaceView, {userId: 42});
    await vi.waitFor(() => expect(get('.pf-ui-card__cover img')).not.toBeNull());
    expect(get('.pf-ui-card__cover .pf-comm-card__sprite')).toBeNull();
    expect(get('.pf-ui-card__cover img').getAttribute('srcset')).toBe('/covers/sp-1-480.jpg 480w');

    mountRender(() => h(VideoCard, {
      title: '响应式卡片',
      coverUrl: '/covers/vc-1.jpg',
      coverSrcset: '/covers/vc-1-480.jpg 480w, /covers/vc-1-960.jpg 960w',
      coverSizes: '320px',
    }));
    const vcImg = get('img.video-card__cover-img');
    expect(vcImg.getAttribute('srcset')).toBe('/covers/vc-1-480.jpg 480w, /covers/vc-1-960.jpg 960w');
    expect(vcImg.getAttribute('sizes')).toBe('320px');
  });
});

describe('S30 3.6: Comment timestamp and immersive chapter resume_ms are not overwritten by history', () => {
  test('explicit resume_ms from comment seek or immersive chapter wins over watch history while card click still resumes history', async () => {
    const video = {
      video_id: 'v-jump',
      title: '时间戳跳转验证课',
      source_version: 2,
      duration_ms: 180_000,
      status: 'PUBLISHED',
      cover_url: '/covers/jump.jpg',
      chapters: [
        {id: 'ch-1', title: '开场', start_ms: 0, summary: '概览'},
        {id: 'ch-2', title: '核心机制', start_ms: 95_000, summary: '深入剖析'},
      ],
    };
    const historyEntry = {...video, position_ms: 45_000, completed: false, available: true};
    const comment = {
      comment_id: 'cm-ts-1',
      video_id: 'v-jump',
      author_id: 7,
      author_name: '学员甲',
      body: '推荐直接听 00:12 的核心结论',
      like_count: 3,
      status: 'ACTIVE',
      created_at: '2026-12-29T10:00:00Z',
      replies: [],
    };
    vi.stubGlobal('fetch', vi.fn(async url => {
      if (url.endsWith('/history')) return json({items: [historyEntry]});
      if (url.includes('/feed')) return json({items: [video]});
      if (url.includes('/comments')) return json({items: [comment], source_version: 2, total_active: 1});
      return json({items: []});
    }));

    const opened = [];
    mount(CommunityHub, {token: 'tok-jump', onOpenWorkbench: payload => opened.push(payload)});
    await vi.waitFor(() => expect(get('[data-study-video="v-jump"]')).not.toBeNull());
    await vi.waitFor(() => expect(get('.pf-timestamp-link, .ts-link')).not.toBeNull());

    // 1. Plain card click still resumes watch history (45_000 ms)
    get('[data-study-video="v-jump"]').click();
    expect(opened.at(-1).resume_ms).toBe(45_000);

    // 2. Comment timestamp click (00:12 = 12_000 ms) preserves explicit resume_ms=12_000
    const tsBtn = get('.pf-timestamp-link, .ts-link');
    tsBtn.click();
    await nextTick();
    expect(opened.at(-1).resume_ms).toBe(12_000);

    // 3. Switch to immersive mode and click chapter buttons (00:00 and 01:35 = 95_000 ms)
    get('[data-view-mode="immersive"]').click();
    await vi.waitFor(() => expect(all('.pf-immersive-chapter-jump')).toHaveLength(2));
    all('.pf-immersive-chapter-jump')[1].click();
    expect(opened.at(-1).resume_ms).toBe(95_000);
    all('.pf-immersive-chapter-jump')[0].click();
    expect(opened.at(-1).resume_ms).toBe(0);
  });
});

describe('S30 3.5: Assistant context isolation, media:<id> option, Companion -> Full handoff & DualPaneWorkbench whitelist', () => {
  test('AssistantStudioView renders media:<id> option for private interview and unconditionally clears session/media on switch to global', async () => {
    const requests = [];
    vi.stubGlobal('fetch', vi.fn(async (url, opts = {}) => {
      if (url === '/api/v1/companion/sessions') {
        return json({
          items: [{
            session_id: 'sess-iv-1',
            title: '分布式缓存二面追问',
            media_id: 'media-priv-1',
            source_available: true,
            message_count: 2,
            updated_at: '2026-12-29T10:00:00Z',
          }],
        });
      }
      if (url === '/api/v1/companion/sessions/sess-iv-1') {
        return json({
          session_id: 'sess-iv-1',
          title: '分布式缓存二面追问',
          media_id: 'media-priv-1',
          source_available: true,
          messages: [{id: 'm1', role: 'assistant', content: '私有面试历史回答', citations: []}],
        });
      }
      if (url.includes('/community/feed')) {
        return json({items: [{video_id: 'pub-v1', title: '公开课一', source_version: 2}]});
      }
      if (url === '/api/v1/companion/chat/stream' && opts.method === 'POST') {
        requests.push(JSON.parse(opts.body));
        return new Response('event: done\ndata: {"session_id":"sess-global-new","reply":"全新全局回答"}\n\n');
      }
      return json({items: []});
    }));

    mount(AssistantStudioView, {token: 'tok-ctx'});
    await vi.waitFor(() => expect(get('[data-assistant-thread]')?.textContent).toContain('私有面试历史回答'));

    const select = get('[data-assistant-context-select]');
    expect(select.value).toBe('media:media-priv-1');
    expect(select.dataset.contextKind).toBe('media');
    const mediaOpt = [...select.options].find(opt => opt.value === 'media:media-priv-1');
    expect(mediaOpt).toBeTruthy();
    expect(mediaOpt.textContent).toContain('私有面试');

    // Switch back to global (""): must unconditionally call startNewSession() and clear session_id + media_id!
    select.value = '';
    select.dispatchEvent(new Event('change', {bubbles: true}));
    await nextTick();
    expect(select.value).toBe('');
    expect(select.dataset.contextKind).toBe('global');
    expect(get('[data-assistant-thread]')).toBeNull();

    const input = get('[data-assistant-composer-input]');
    input.value = '总结我的学习记忆';
    input.dispatchEvent(new Event('input', {bubbles: true}));
    await nextTick();
    get('[data-assistant-composer-send]').click();
    await tick();

    expect(requests).toHaveLength(1);
    expect(requests[0]).toMatchObject({
      session_id: null,
      video_id: null,
      media_id: null,
      played_ms: 0,
    });
  });

  test('CompanionAssistant passes video/media context on open-full-assistant and App preserves interview mediaId into AssistantStudioView', async () => {
    const emitted = [];
    mount(CompanionAssistant, {
      token: 'tok-comp',
      activeMediaId: 'media-77',
      activeTitle: '系统设计二面.wav',
      playedMs: 65_400,
      onOpenFullAssistant: payload => emitted.push(payload),
    });
    get('[data-companion-launcher]').click();
    await nextTick();
    get('[data-companion-open-full-assistant]').click();
    await nextTick();
    expect(emitted).toEqual([{
      videoId: '',
      mediaId: 'media-77',
      sourceVersion: null,
      playbackMs: 65_400,
      title: '系统设计二面.wav',
    }]);

    // End-to-end App.vue handoff: interview mode in DualPaneWorkbench -> open full assistant -> AssistantStudioView keeps media:demo-session-cache-01
    vi.stubGlobal('fetch', vi.fn());
    window.history.replaceState({}, '', '/workbench?demo=1');
    mount(App);
    await vi.waitFor(() => expect(get('[data-interview-open-full-assistant]')).not.toBeNull());
    get('[data-interview-open-full-assistant]').click();
    await vi.waitFor(() => expect(get('[data-assistant-context-select]')?.value).toBe('media:demo-session-cache-01'));
    expect(get('[data-assistant-context-select]').dataset.contextKind).toBe('media');
    expect(get('[data-assistant-thread]')).toBeNull();
  });

  test('DualPaneWorkbench supports interview openFullAssistant, positive QUOTABLE_TYPES whitelist and S27 originLabel', async () => {
    const openCalls = [];
    const rows = [
      {segment_id: 's-ok-1', start_ms: 0, end_ms: 4000, source_type: 'NARRATION', origin: 'PUBLISHER_ASR', text: '出版方字幕正文。'},
      {segment_id: 's-ok-2', start_ms: 4000, end_ms: 8000, source_type: 'NARRATION', origin: 'AUTHOR_FILE', text: '作者导入字幕正文。'},
      {segment_id: 's-drop-1', start_ms: 8000, end_ms: 12000, source_type: 'COMMENT', origin: 'ASR', text: '评论区噪声绝不可进字幕。'},
      {segment_id: 's-drop-2', start_ms: 12000, end_ms: 16000, source_type: 'UNKNOWN_CUSTOM', origin: 'ASR', text: '未知类型绝不可进字幕。'},
    ];
    vi.stubGlobal('fetch', vi.fn(async url => json(
      url.includes('/segments?') ? rows : url.includes('/learning-cards') ? [] : {items: []},
    )));

    mount(DualPaneWorkbench, {
      strictReal: true,
      token: 'tok-wb',
      selectedVideo: {video_id: 'v-wl', title: '白名单课程', duration_ms: 30_000, source_version: 2, resume_ms: 1000},
      onOpenAssistant: (...args) => openCalls.push(args),
    });
    await vi.waitFor(() => expect(get('.pf-cc-btn')?.disabled).toBe(false));
    get('.pf-cc-btn').click();
    await nextTick();
    expect(get('[data-caption-overlay]').textContent).toContain('出版方字幕正文');
    expect(get('[data-caption-overlay]').textContent).toContain('出版方字幕');
    expect(document.body.textContent).not.toContain('评论区噪声绝不可进字幕');
    expect(document.body.textContent).not.toContain('未知类型绝不可进字幕');

    // Interview mode openFullAssistant emits mediaId + title + playbackMs
    mount(DualPaneWorkbench, {
      demoMode: true,
      onOpenAssistant: (...args) => openCalls.push(args),
    });
    await vi.waitFor(() => expect(get('[data-interview-open-full-assistant]')).not.toBeNull());
    get('[data-interview-open-full-assistant]').click();
    expect(openCalls.at(-1)[0]).toBe('__FULL__');
    expect(openCalls.at(-1)[1]).toMatchObject({
      mediaId: 'demo-session-cache-01',
      title: expect.stringContaining('高并发分布式缓存'),
    });
    expect(Number.isFinite(openCalls.at(-1)[1].playbackMs)).toBe(true);
  });
});

describe('S30 5.1: First-screen slimming, demoManifest, demoAssistantThreads slimming & Copy-on-Write demoData', () => {
  test('liveTraceStorage clears sessionStorage key cleanly without loading trace baselines', () => {
    sessionStorage.setItem(LIVE_TRACES_KEY, JSON.stringify([{attempt_id: 'live-1'}]));
    expect(sessionStorage.getItem(LIVE_TRACES_KEY)).toBeTruthy();
    clearLiveDemoTraces();
    expect(sessionStorage.getItem(LIVE_TRACES_KEY)).toBeNull();
  });

  test('demoManifest provides lightweight cards without heavy captions/comments/danmaku and demoAssistantThreads keeps 14 valid replays', () => {
    expect(DEMO_CHANNELS.length).toBeGreaterThanOrEqual(8);
    expect(DEMO_HOT_SEARCHES.length).toBeGreaterThanOrEqual(5);
    const summary = toDemoCardSummary(DEMO_VIDEOS[0]);
    expect(summary.video_id).toBe(DEMO_VIDEOS[0].video_id);
    expect(summary.cover_url).toBe(DEMO_VIDEOS[0].cover_url);
    expect('captions' in summary).toBe(false);
    expect('comments' in summary).toBe(false);
    expect('danmaku' in summary).toBe(false);
    expect('evidence_report' in summary).toBe(false);

    const manifest = buildDemoManifest({videos: DEMO_VIDEOS, longVideos: DEMO_LONG_VIDEOS});
    expect(manifest.stats.total).toBe(manifest.cards.length);
    expect(manifest.stats.longCount).toBe(DEMO_LONG_VIDEOS.length);
    expect(DEMO_ASSISTANT_THREADS).toHaveLength(14);
    expect(DEMO_ASSISTANT_THREADS[7].media_id).toBe('demo-session-cache-01');
  });

  test('createDemoState shares immutable static fields via Copy-on-Write and isolates mutable collections without structuredClone', () => {
    const a = createDemoState();
    const b = createDemoState();

    // Immutable static fields share references on both short and long videos
    expect(a.videos[0].captions).toBe(DEMO_VIDEOS[0].captions);
    expect(a.videos[0].chapters).toBe(DEMO_VIDEOS[0].chapters);
    expect(a.videos[0].keyframes).toBe(DEMO_VIDEOS[0].keyframes);
    expect(a.videos[0].evidence_report).toBe(DEMO_VIDEOS[0].evidence_report);
    expect(a.longVideos[0].captions).toBe(DEMO_LONG_VIDEOS[0].captions);
    expect(a.longVideos[0].chapters).toBe(DEMO_LONG_VIDEOS[0].chapters);

    // Mutable collections and interaction flags are isolated per state instance
    expect(a.videos[0].comments).not.toBe(b.videos[0].comments);
    expect(a.videos[0].danmaku).not.toBe(b.videos[0].danmaku);
    expect(a.longVideos[0].comments).not.toBe(b.longVideos[0].comments);
    expect(a.longVideos[0].danmaku).not.toBe(b.longVideos[0].danmaku);
    const origCommentCount = DEMO_VIDEOS[0].comments.length;
    a.videos[0].comments.push({comment_id: 'cm-cow-test', body: '隔离写入'});
    a.videos[0].liked = !a.videos[0].liked;
    expect(b.videos[0].comments).toHaveLength(origCommentCount);
    expect(DEMO_VIDEOS[0].comments).toHaveLength(origCommentCount);
    expect(a.videos[0].liked).not.toBe(b.videos[0].liked);

    // Source contracts: App.vue does not statically import liveDemoTraces.js; demoData.js has zero structuredClone; demoAssistantThreads.js has zero catalog.json
    const webSrc = resolve(process.cwd(), 'apps/web/src');
    const appSrc = readFileSync(resolve(webSrc, 'App.vue'), 'utf8');
    const demoDataSrc = readFileSync(resolve(webSrc, 'features/demo/demoData.js'), 'utf8');
    const threadsSrc = readFileSync(resolve(webSrc, 'features/demo/demoAssistantThreads.js'), 'utf8');
    expect(appSrc).not.toMatch(/from\s+['"][^'"]*liveDemoTraces\.js['"]/);
    expect(appSrc).toMatch(/from\s+['"][^'"]*liveTraceStorage\.js['"]/);
    expect(demoDataSrc).not.toMatch(/\bstructuredClone\s*\(/);
    expect(threadsSrc).not.toMatch(/from\s+['"][^'"]*catalog\.json['"]/);
  });
});
