import {afterEach, expect, test, vi} from 'vitest';
import {createApp, nextTick} from 'vue';
import CommunityHub from '../community/CommunityHub.vue';

let app;

afterEach(() => {
  app?.unmount();
  vi.unstubAllGlobals();
});

async function mountWithHistory(override) {
  const video = { video_id: 'v1', title: '公开课', source_version: 2, duration_ms: 90_000 };
  const entry = { ...video, position_ms: 42_000, completed: false, available: true, ...override };
  const open = vi.fn();
  const fetchMock = vi.fn(async url => {
    if (url.endsWith('/history')) return Response.json({ items: [entry] });
    if (url.endsWith('/feed')) return Response.json({ items: [video] });
    if (url.endsWith('/channels')) return Response.json({ items: [] });
    if (url.endsWith('/comments')) return Response.json({ items: [], source_version: 2 });
    throw new Error('unexpected URL');
  });
  vi.stubGlobal('fetch', fetchMock);
  document.body.innerHTML = '<div id="root"></div>';
  app = createApp(CommunityHub, { token: 'test', onOpenWorkbench: open });
  app.mount('#root');
  await vi.waitFor(() => expect(document.querySelector('[data-study-video]')).not.toBeNull());
  await nextTick();
  return { open, fetchMock };
}

test('course card and history resume the actual position without writing fabricated progress', async () => {
  const { open, fetchMock } = await mountWithHistory({});
  document.querySelector('[data-study-video]').click();
  document.querySelector('[data-resume-video]').click();
  document.querySelector('[data-open-workbench-btn]').click();
  expect(open).toHaveBeenCalledTimes(3);
  for (const [payload] of open.mock.calls) {
    expect(payload).toMatchObject({ video_id: 'v1', source_version: 2, resume_ms: 42_000 });
  }
  expect(fetchMock.mock.calls.every(([, init]) => init.method === 'GET')).toBe(true);
  expect(document.body.textContent).not.toContain('记进度');
});

test.each([
  { source_version: 1 }, { source_version: null }, { completed: true },
  { available: false }, { duration_ms: 110_000 }, { position_ms: 91_000 },
])('rejects stale or invalid history %j', async override => {
  const { open } = await mountWithHistory(override);
  document.querySelector('[data-study-video]').click();
  expect(open).toHaveBeenCalledWith(expect.objectContaining({ source_version: 2, resume_ms: 0 }));
  if ('source_version' in override || 'duration_ms' in override || override.available === false) {
    expect(document.querySelector('[data-resume-video]')).toBeNull();
  }
});

test('a new comment carries the displayed video version', async () => {
  const { fetchMock } = await mountWithHistory({});
  const input = document.querySelector('[data-comment-input]');
  input.value = '这段可以再举个例子吗？';
  input.dispatchEvent(new Event('input', { bubbles: true }));
  await nextTick();
  document.querySelector('[data-comment-submit]').click();
  await vi.waitFor(() => {
    const post = fetchMock.mock.calls.find(([, init]) => init.method === 'POST');
    expect(post[0]).toMatch(/community\/videos\/v1\/comments$/);
    expect(JSON.parse(post[1].body)).toMatchObject({ source_version: 2, body: '这段可以再举个例子吗？' });
  });
});
