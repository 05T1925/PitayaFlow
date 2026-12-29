import {afterEach, expect, test, vi} from 'vitest';
import {createApp, nextTick} from 'vue';
import CaptionImportPanel from './CaptionImportPanel.vue';

let app;
const video = (status = 'DRAFT') => ({video_id: 'v-caption', source_version: 7, status, title: '字幕测试'});
async function settle() { for (let i = 0; i < 8; i += 1) { await Promise.resolve(); await nextTick(); } }
function mountPanel(props = {}) {
  document.body.innerHTML = '<div id="caption-panel-test"></div>';
  app = createApp(CaptionImportPanel, {video: video(), token: 'token', ...props});
  app.mount('#caption-panel-test');
}
afterEach(() => { app?.unmount(); app = null; vi.restoreAllMocks(); vi.unstubAllGlobals(); });

test('validates WebVTT header and reports cue estimate', async () => {
  mountPanel(); const textarea = document.querySelector('textarea');
  textarea.value = '00:00:00.000 --> 00:00:01.000\n缺少头部'; textarea.dispatchEvent(new Event('input', {bubbles: true})); await settle();
  document.querySelector('button.btn-primary').click(); await settle();
  expect(document.querySelector('[role=alert]').textContent).toContain('WEBVTT');
  textarea.value = 'WEBVTT\n\n00:00:00.000 --> 00:00:01.000\n你好'; textarea.dispatchEvent(new Event('input', {bubbles: true})); await settle();
  expect(document.querySelector('.pf-caption-import__meta').textContent).toContain('预计 1 条 cue');
});

test('blocks WebVTT larger than 2 MiB before POST', async () => {
  const fetchMock = vi.fn(); vi.stubGlobal('fetch', fetchMock); mountPanel();
  const textarea = document.querySelector('textarea'); textarea.value = `WEBVTT\n\n00:00:00.000 --> 00:00:01.000\n${'x'.repeat(2 * 1024 * 1024)}`; textarea.dispatchEvent(new Event('input', {bubbles: true})); await settle();
  document.querySelector('button.btn-primary').click(); await settle();
  expect(document.querySelector('[role=alert]').textContent).toContain('2 MiB'); expect(fetchMock).not.toHaveBeenCalled();
});

test('posts source version, origin and language and renders import counters', async () => {
  const fetchMock = vi.fn(async () => ({ok: true, status: 200, json: async () => ({imported: 3, replaced: 2, split: 1, rejected: 0})}));
  vi.stubGlobal('fetch', fetchMock); mountPanel();
  const textarea = document.querySelector('textarea'); textarea.value = 'WEBVTT\n\n00:00:00.000 --> 00:00:01.000\n你好'; textarea.dispatchEvent(new Event('input', {bubbles: true})); await settle();
  document.querySelector('button.btn-primary').click(); await settle();
  const [url, options] = fetchMock.mock.calls[0]; const body = JSON.parse(options.body);
  expect(url).toBe('/api/v1/videos/v-caption/captions/import'); expect(body).toMatchObject({sourceVersion: 7, origin: 'AUTHOR_FILE', lang: 'zh-Hans', format: 'vtt', content: expect.stringContaining('WEBVTT')});
  expect(document.querySelector('[role=status]').textContent).toContain('导入完成'); expect(document.querySelector('.pf-inline-actions').textContent).toContain('导入 3');
});

test('published and demo panels remain read-only and never write', async () => {
  const fetchMock = vi.fn(); vi.stubGlobal('fetch', fetchMock);
  mountPanel({video: video('PUBLISHED')}); await settle();
  expect(document.querySelector('[role=status]').textContent).toContain('已发布稿件只读'); expect(document.querySelector('button.btn-primary')).toBeNull();
  app.unmount(); mountPanel({demoMode: true}); await settle();
  expect(document.querySelector('[role=status]').textContent).toContain('体验模式'); expect(fetchMock).not.toHaveBeenCalled();
});
