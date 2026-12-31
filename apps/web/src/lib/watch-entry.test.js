import {expect, test, vi} from 'vitest';
import {startWatchRead} from './watch-entry.js';

function page(url, token = null) {
  return {
    location: new URL(url, 'https://example.test'),
    sessionStorage: {getItem: vi.fn(() => token)},
    fetch: vi.fn(async () => new Response('{}')),
  };
}

test.each([
  ['/community'], ['/watch/'], ['/watch/a/b'], ['/watch/bad%20id'], ['/watch/' + 'a'.repeat(65)],
  ['/watch/course?demo'], ['/watch/course?demo=1'], ['/watch/course?demo=0'],
  ['/watch/course', 'signed'], ['/workbench/course'], ['/prefix/watch/course'],
])('does not start an anonymous request for %s under a different scope', async (url, token) => {
  const browser = page(url, token);
  expect(startWatchRead(browser)).toBeNull();
  expect(browser.fetch).not.toHaveBeenCalled();
});

test('a blocked session store disables early reads', () => {
  const browser = page('/watch/course');
  browser.sessionStorage.getItem.mockImplementation(() => { throw new Error('storage denied'); });
  expect(startWatchRead(browser)).toBeNull();
  expect(browser.fetch).not.toHaveBeenCalled();
});

test('public metadata uses the base path only for routing and never forwards query, cookies or authorization', async () => {
  const browser = page('/app/watch/talk_123-ABC/?t=420&unused=test');
  const early = startWatchRead(browser, '/app/');
  expect(early.id).toBe('talk_123-ABC');
  expect(browser.fetch).toHaveBeenCalledExactlyOnceWith('/api/v1/public/videos/talk_123-ABC', {
    cache: 'no-store', credentials: 'omit', signal: early.controller.signal,
  });
  expect((await early.result).response.status).toBe(200);
});

test('a fast rejection is carried to the page without an unhandled rejection or a hidden retry', async () => {
  const browser = page('/watch/course');
  const failure = new Error('offline');
  browser.fetch.mockRejectedValue(failure);
  const early = startWatchRead(browser);
  expect(await early.result).toEqual({error: failure});
  expect(browser.fetch).toHaveBeenCalledTimes(1);
});
