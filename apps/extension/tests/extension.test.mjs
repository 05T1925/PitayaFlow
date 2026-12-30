import test from 'node:test';
import assert from 'node:assert/strict';
import { readFileSync, existsSync } from 'node:fs';
import path from 'node:path';
import { fileURLToPath } from 'node:url';

import {
  SUPPORTED_HOSTS,
  parseVideoUrl,
  buildTimestampUrl,
  buildTimestampUrlFromMs,
  formatSeconds,
  normalizeServerOrigin,
} from '../lib/url-parser.js';
import {
  DEFAULT_SSE_BASE_MS,
  DEFAULT_SSE_CAP_MS,
  parseRetryAfterMs,
  computeSseRetryDelay,
  waitForOnline,
  createSseBackoffController,
  createSseParser,
  connectSseStream,
} from '../lib/sse-client.js';
import {
  buildLearningCardPayload,
  extractTimedCitations,
  formatCourseNoteSummary,
} from '../lib/study-client.js';
import { collectVideosDeep, deleteNote, enqueueOfflineCard, flushOfflineCards, listNotes, normalizePageUrl, offlineCardQueueKey, pickPrimaryVideoDescriptor, readVideoContext, saveNote, seekVideoInTab, NOTES_KEY } from '../lib/video-companion.js';
import { createStreamLifecycle } from '../lib/stream-lifecycle.js';
import { clearExtensionTokens, EXTENSION_STATE_KEY, loadExtensionState, saveExtensionState } from '../lib/token-storage.js';

const __dirname = path.dirname(fileURLToPath(import.meta.url));
const extRoot = path.resolve(__dirname, '..');

test('manifest.json declares MV3 sidePanel/activeTab/storage/scripting with explicit optional_host_permissions and no blanket host_permissions', () => {
  const manifest = JSON.parse(readFileSync(path.join(extRoot, 'manifest.json'), 'utf8'));
  assert.equal(manifest.manifest_version, 3);
  for (const perm of ['sidePanel', 'activeTab', 'storage', 'scripting']) {
    assert.ok(manifest.permissions.includes(perm), `missing required permission: ${perm}`);
  }
  assert.equal(manifest.host_permissions, undefined);
  assert.deepEqual(manifest.optional_host_permissions, [
    'http://127.0.0.1/*',
    'http://localhost/*',
    'https://*/*',
  ]);
  assert.equal(manifest.background?.type, 'module');
  assert.ok(existsSync(path.join(extRoot, manifest.background.service_worker)));
  assert.ok(existsSync(path.join(extRoot, manifest.side_panel.default_path)));
  for (const size of ['16', '48', '128']) {
    assert.ok(manifest.icons?.[size], `missing manifest icon size ${size}`);
    assert.ok(existsSync(path.join(extRoot, manifest.icons[size])), `missing icon file ${manifest.icons[size]}`);
  }
  const sidepanelSource = readFileSync(path.join(extRoot, 'sidepanel.js'), 'utf8');
  assert.ok(
    sidepanelSource.includes("DEFAULT_SERVER_ORIGIN = 'http://127.0.0.1:18080'"),
    'sidepanel default origin must match backend port 18080',
  );
});

test('extension auth defaults to session Token storage, persists only when remembered, and clears both areas on logout', async () => {
  const areas = {local: {}, session: {}};
  const makeArea = area => ({
    get: async key => ({[key]: areas[area][key]}),
    set: async value => Object.assign(areas[area], value),
    remove: async key => { delete areas[area][key]; },
  });
  const chromeApi = {storage: {local: makeArea('local'), session: makeArea('session')}};
  const base = {serverOrigin: 'http://127.0.0.1:18080', username: 'alice', userId: 'u-1', theme: 'light'};

  await saveExtensionState({...base, token: 'session-token', rememberToken: false}, {chromeApi});
  assert.equal(areas.local[EXTENSION_STATE_KEY].token, undefined, 'default login must not write a persistent Token');
  assert.equal(areas.session[EXTENSION_STATE_KEY].token, 'session-token');

  await saveExtensionState({...base, token: 'persistent-token', rememberToken: true}, {chromeApi});
  assert.equal(areas.local[EXTENSION_STATE_KEY].token, 'persistent-token', 'remembered login must use local storage');
  assert.equal(areas.session[EXTENSION_STATE_KEY], undefined, 'remembered login must not leave a session copy');
  assert.equal((await loadExtensionState({chromeApi})).token, 'persistent-token');

  await saveExtensionState({...base, token: 'session-token-2', rememberToken: false}, {chromeApi});
  assert.equal(areas.local[EXTENSION_STATE_KEY].token, undefined, 'unchecking remember must remove the old local Token');
  assert.equal(areas.session[EXTENSION_STATE_KEY].token, 'session-token-2');
  assert.equal((await loadExtensionState({chromeApi})).token, 'session-token-2');

  await clearExtensionTokens({chromeApi});
  assert.equal(areas.local[EXTENSION_STATE_KEY].token, undefined, 'logout must clear local Token');
  assert.equal(areas.session[EXTENSION_STATE_KEY], undefined, 'logout must clear session Token');

  const makeWebStore = () => {
    const values = new Map();
    return {
      getItem: key => values.get(key) || null,
      setItem: (key, value) => values.set(key, value),
      removeItem: key => values.delete(key),
    };
  };
  const localStore = makeWebStore();
  const sessionStore = makeWebStore();
  await saveExtensionState({...base, token: 'fallback-session-token', rememberToken: false}, {chromeApi: {}, localStore, sessionStore});
  assert.equal(JSON.parse(sessionStore.getItem(EXTENSION_STATE_KEY)).token, 'fallback-session-token');
  assert.equal(JSON.parse(localStore.getItem(EXTENSION_STATE_KEY)).token, undefined);
});

test('video companion normalizes page URLs and persists timestamp notes without HTML rendering', async () => {
  assert.equal(normalizePageUrl('https://example.test/watch?b=2&a=1#fragment'), 'https://example.test/watch?a=1&b=2');
  const store = {};
  globalThis.chrome = {storage: {local: {get: async key => ({[key]: store[key]}), set: async value => Object.assign(store, value)}}};
  const note = await saveNote('https://example.test/watch#t=10', 12.8, '回听这里', 'course-1');
  assert.equal(note.seconds, 12);
  assert.equal(note.pageUrl, 'https://example.test/watch');
  assert.deepEqual(await listNotes('https://example.test/watch'), [note]);
  assert.deepEqual(await deleteNote('https://example.test/watch', note.createdAt), []);
  assert.equal(
    pickPrimaryVideoDescriptor([
      { index: 0, playing: false, area: 100 },
      { index: 1, playing: true, area: 400 },
      { index: 2, playing: false, area: 900 },
    ]).index,
    1,
    'playing visible video must win over paused larger video',
  );
  assert.ok(store[NOTES_KEY]);
  delete globalThis.chrome;

  const sidepanelSource = readFileSync(path.join(extRoot, 'sidepanel.js'), 'utf8');
  assert.ok(sidepanelSource.includes('normalizePageUrl(active.url) === normalizePageUrl(targetPageUrl)'), 'companion seek must verify active tab URL matches note pageUrl');
  assert.ok(sidepanelSource.includes("apiRequest('/api/v1/community/feed')"), 'course selector must call /api/v1/community/feed');
  assert.ok(sidepanelSource.includes('Array.isArray(feed?.items)'), 'course selector must read backend feed.items payload');
  assert.ok(
    /async function refreshVideoCompanion\(\) \{\s*const active = await chrome\.runtime\.sendMessage\(\{type: 'PF_GET_ACTIVE_TAB'\}\);\s*state\.activeTabId = active\?\.tabId \?\? null;/.test(sidepanelSource),
    'video companion must refresh active tab on every read instead of freezing tabId',
  );
  assert.ok(sidepanelSource.includes("apiRequest('/api/v1/auth/logout'"), 'logout must revoke server session before clearing local credentials');
  assert.ok(!sidepanelSource.includes("apiRequest('/community/feed')"), 'must not omit /api/v1 prefix');
  assert.ok(!sidepanelSource.includes('innerHTML'), 'sidepanel must not use innerHTML');
  assert.ok(!sidepanelSource.includes("startMs + 'ms'"), 'study citations must format seconds, not raw ms');
  assert.ok(sidepanelSource.includes('frozenNoteTime'), 'companion save must preserve frozen timestamp to prevent playback drift');

  // Shadow DOM + same-origin iframe deep video discovery
  const nestedVideo = { tagName: 'VIDEO', currentTime: 42 };
  const iframeVideo = { tagName: 'VIDEO', currentTime: 88 };
  const fakeDoc = {
    querySelectorAll: () => [
      { tagName: 'DIV', shadowRoot: { querySelectorAll: () => [nestedVideo] } },
      { tagName: 'IFRAME', contentDocument: { querySelectorAll: () => [iframeVideo] } },
    ],
  };
  assert.deepEqual(collectVideosDeep(fakeDoc), [nestedVideo, iframeVideo]);
});

test('parseVideoUrl accepts exactly the two approved OCW hosts and strips tracking parameters', () => {
  assert.deepEqual(SUPPORTED_HOSTS, ['ocw.aca.ntu.edu.tw', 'ocw.mit.edu']);

  const cases = [
    {
      raw: 'https://ocw.mit.edu/courses/6-0001-introduction-to-computer-science/resources/lecture-1/?utm_source=test',
      provider: 'mit_ocw',
      videoId: 'lecture-1',
      normalized: 'https://ocw.mit.edu/courses/6-0001-introduction-to-computer-science/resources/lecture-1',
    },
    {
      raw: 'https://ocw.aca.ntu.edu.tw/courses/mit-ocw-sample-lecture/?utm_medium=social',
      provider: 'ntu_ocw',
      videoId: 'mit-ocw-sample-lecture',
      normalized: 'https://ocw.aca.ntu.edu.tw/courses/mit-ocw-sample-lecture',
    },
  ];

  for (const item of cases) {
    const res = parseVideoUrl(item.raw);
    assert.equal(res.ok, true, `expected ok for ${item.raw}`);
    assert.equal(res.provider, item.provider);
    assert.equal(res.videoId, item.videoId);
    assert.equal(res.normalizedUrl, item.normalized);
  }
});

test('parseVideoUrl blocks SSRF, non-HTTPS schemes, userinfo, non-443 ports, and non-whitelisted hosts', () => {
  const blocked = [
    ['', 'EMPTY_URL'],
    ['http://video.example.org/watch/demo123', 'INSECURE_SCHEME'],
    ['javascript:alert(1)', 'INSECURE_SCHEME'],
    ['file:///etc/passwd', 'INSECURE_SCHEME'],
    ['https://user:pass@video.example.org/watch/demo123', 'USERINFO_FORBIDDEN'],
    ['https://video.example.org:8443/watch/demo123', 'PORT_FORBIDDEN'],
    ['https://localhost/video/1', 'SSRF_BLOCKED'],
    ['https://127.0.0.1/video/1', 'SSRF_BLOCKED'],
    ['https://169.254.169.254/latest/meta-data/', 'SSRF_BLOCKED'],
    ['https://10.0.0.8/internal', 'SSRF_BLOCKED'],
    ['https://192.168.1.10/video', 'SSRF_BLOCKED'],
    ['https://[::1]/video', 'SSRF_BLOCKED'],
    ['https://metadata.google.internal/computeMetadata', 'SSRF_BLOCKED'],
    ['https://nas.local/lecture.mp4', 'SSRF_BLOCKED'],
    ['https://video.example.org.evil.example/watch/demo123', 'HOST_NOT_ALLOWED'],
    ['https://example.com/watch?v=123', 'HOST_NOT_ALLOWED'],
    ['https://video.example.org/watch/1', 'HOST_NOT_ALLOWED'],
    ['https://short.example.net/video', 'HOST_NOT_ALLOWED'],
    ['https://video.example.invalid/watch?v=abc', 'HOST_NOT_ALLOWED'],
    ['https://short.example.invalid/abc', 'HOST_NOT_ALLOWED'],
    ['https://archive.example.invalid/details/course', 'HOST_NOT_ALLOWED'],
    ['https://sub.course.example.invalid/1', 'HOST_NOT_ALLOWED'],
    ['https://video.example.org/watch/demo\n123', 'INVALID_URL'],
  ];

  for (const [raw, expectedCode] of blocked) {
    const res = parseVideoUrl(raw);
    assert.equal(res.ok, false, `must reject ${raw}`);
    assert.equal(res.code, expectedCode, `unexpected code for ${raw}: got ${res.code}`);
  }
});

test('buildTimestampUrl restricts timestamp targets to approved OCW hosts', () => {
  for (const url of ['https://video.example.org/watch/1', 'https://short.example.invalid/abc', 'https://archive.example.invalid/test']) {
    assert.throws(() => buildTimestampUrl(url, 125), { code: 'HOST_NOT_ALLOWED' });
  }
  assert.equal(
    buildTimestampUrl('https://ocw.mit.edu/courses/6-0001/resources/lecture-1/', 300),
    'https://ocw.mit.edu/courses/6-0001/resources/lecture-1#t=300',
  );
  assert.equal(
    buildTimestampUrl('https://ocw.aca.ntu.edu.tw/courses/1', 600),
    'https://ocw.aca.ntu.edu.tw/courses/1#t=600',
  );
  assert.equal(
    buildTimestampUrlFromMs('https://ocw.mit.edu/courses/1', 125_800),
    'https://ocw.mit.edu/courses/1#t=125',
  );
  assert.equal(formatSeconds(125), '02:05');
  assert.equal(formatSeconds(3665), '1:01:05');

  assert.throws(() => buildTimestampUrl('https://127.0.0.1/video', 10), { code: 'SSRF_BLOCKED' });
  assert.throws(() => buildTimestampUrl('https://video.example.org/watch/demo123', Number.NaN), RangeError);
});

test('normalizeServerOrigin permits localhost http and https, rejects remote plaintext http', () => {
  assert.equal(normalizeServerOrigin('http://127.0.0.1:18080/api').origin, 'http://127.0.0.1:18080');
  assert.equal(normalizeServerOrigin('http://localhost:18080').origin, 'http://localhost:18080');
  assert.equal(normalizeServerOrigin('https://app.pitayaflow.dev/').origin, 'https://app.pitayaflow.dev');
  assert.equal(normalizeServerOrigin('http://app.pitayaflow.dev').ok, false);
  assert.equal(normalizeServerOrigin('https://user:pass@app.pitayaflow.dev').ok, false);
});

test('course note summary is bounded and includes generation mode', () => {
  assert.equal(formatCourseNoteSummary({title: '课程', chapters: [{}, {}], generation_mode: 'EXTRACTIVE_LOCAL'}), '课程 · 2 章 · 本地抽取');
  assert.ok(formatCourseNoteSummary({title: 'x'.repeat(200), total_chapters: 2}, 40).length <= 40);
});

test('course note citations extract key_points, self_test, and mistakes with timecode and segment identity', () => {
  const citations = extractTimedCitations({
    chapters: [{
      title: '第 1 章 Raft 选主',
      key_points: [{text: 'Pre-Vote 避免分区节点抬高 term', citations: [{segment_id: 12, start_ms: 3400}]}],
      self_test: [{question: '为什么需要 Pre-Vote？', answer: '防止孤立节点反复增加任期', citations: [{segment_id: 13, start_ms: 5600}]}],
      mistakes: [{text: '易错核对：不要跳过任期校验', citations: [{segment_id: 14, start_ms: 7800}]}],
    }],
  });
  assert.deepEqual(citations, [
    {segmentId: 12, startMs: 3400, question: '第 1 章 Raft 选主', note: 'Pre-Vote 避免分区节点抬高 term'},
    {segmentId: 13, startMs: 5600, question: '为什么需要 Pre-Vote？', note: '防止孤立节点反复增加任期'},
    {segmentId: 14, startMs: 7800, question: '第 1 章 Raft 选主', note: '易错核对：不要跳过任期校验'},
  ]);
});

test('learning card payload is private course-note provenance and rejects missing text', () => {
  const payload = buildLearningCardPayload({videoId: 'video-1', sourceVersion: 2, citation: {segmentId: 12, question: 'Q', note: 'A'}});
  assert.deepEqual(payload, {videoId: 'video-1', sourceVersion: 2, segmentId: 12, source_kind: 'COURSE_NOTE', question: 'Q', note: 'A'});
  assert.throws(() => buildLearningCardPayload({videoId: 'video-1', sourceVersion: 2, citation: {segmentId: 12}}), TypeError);
});

test('createSseParser handles fragmented UTF-8 chunks, multi-line data, comments, and CRLF delimiters', () => {
  const frames = [];
  const parser = createSseParser(frame => frames.push(frame));
  const encoder = new TextEncoder();

  const payload1 = encoder.encode(': keepalive\r\n\r\nid: 1\r\nevent: partial_segment\r\ndata: {"seq":1,"text":"分布式缓存架构"}\r\n\r\n');
  // Deliberately split mid-UTF-8 multibyte character (byte offset 44 cuts inside Chinese bytes)
  parser.feed(payload1.slice(0, 44));
  parser.feed(payload1.slice(44));

  parser.feed('id: 2\nevent: message\nretry: 3000\ndata: line one\ndata: line two\n\n');
  parser.feed('event: terminal\ndata: {"status":"SUCCEEDED","after":2}');
  parser.flush();

  assert.equal(frames.length, 3);
  assert.equal(frames[0].id, '1');
  assert.equal(frames[0].event, 'partial_segment');
  assert.deepEqual(frames[0].json, { seq: 1, text: '分布式缓存架构' });
  assert.equal(frames[1].id, '2');
  assert.equal(frames[1].retryMs, 3000);
  assert.equal(frames[1].data, 'line one\nline two');
  assert.equal(frames[1].json, null);
  assert.equal(frames[2].event, 'terminal');
  assert.deepEqual(frames[2].json, { status: 'SUCCEEDED', after: 2 });
});

test('SSE backoff honors Retry-After (seconds and HTTP-date) plus 0-25% jitter and offline pause', async () => {
  const now = Date.UTC(2026, 11, 24, 12, 0, 0);
  assert.equal(parseRetryAfterMs('5', now), 5000);
  assert.equal(parseRetryAfterMs('Thu, 24 Dec 2026 12:00:08 GMT', now), 8000);
  assert.equal(parseRetryAfterMs('invalid', now), null);

  // Exponential backoff + cap + 0..25% jitter
  assert.equal(computeSseRetryDelay({ attempt: 0, random: () => 0 }), DEFAULT_SSE_BASE_MS);
  assert.equal(computeSseRetryDelay({ attempt: 0, random: () => 1 }), Math.round(DEFAULT_SSE_BASE_MS * 1.25));
  assert.equal(computeSseRetryDelay({ attempt: 10, random: () => 0 }), DEFAULT_SSE_CAP_MS);
  assert.equal(computeSseRetryDelay({ attempt: 10, random: () => 1 }), Math.round(DEFAULT_SSE_CAP_MS * 1.25));

  // Retry-After floor + 0..25% jitter
  assert.equal(
    computeSseRetryDelay({ attempt: 0, retryAfter: '12', random: () => 0.5 }),
    12_000 + Math.round(12_000 * 0.25 * 0.5),
  );

  // Offline pause waits for `online` event before sleeping backoff delay
  const listeners = new Map();
  const fakeWin = {
    addEventListener(name, fn) { listeners.set(name, fn); },
    removeEventListener(name, fn) { if (listeners.get(name) === fn) listeners.delete(name); },
  };
  const fakeNav = { onLine: false };
  const sleeps = [];
  const controller = createSseBackoffController({
    win: fakeWin,
    nav: fakeNav,
    random: () => 0.2,
    sleep: async ms => { sleeps.push(ms); },
  });

  let settled = false;
  const waiting = controller.waitBeforeRetry({ attempt: 1, retryAfter: '4' }).then(ms => {
    settled = true;
    return ms;
  });

  await Promise.resolve();
  assert.equal(settled, false, 'must stay paused while navigator.onLine === false');
  assert.ok(listeners.has('online'));

  fakeNav.onLine = true;
  listeners.get('online')();
  const delayMs = await waiting;
  assert.equal(settled, true);
  assert.equal(delayMs, 4200);
  assert.deepEqual(sleeps, [4200]);

  // Abort while offline cleans up listener cleanly
  fakeNav.onLine = false;
  const abortController = new AbortController();
  const abortedPromise = waitForOnline({ signal: abortController.signal, win: fakeWin, nav: fakeNav });
  abortController.abort();
  await assert.rejects(abortedPromise, err => err.name === 'AbortError');
  assert.equal(listeners.size, 0);
});

test('connectSseStream resumes with Last-Event-ID after 503 Retry-After, deduplicates seq, and stops on terminal/401', async () => {
  const encoder = new TextEncoder();
  const requests = [];
  const received = [];
  const sleeps = [];
  let terminalPayload = null;
  let callIndex = 0;

  function makeStream(chunks) {
    let idx = 0;
    return new ReadableStream({
      pull(ctrl) {
        if (idx < chunks.length) {
          ctrl.enqueue(encoder.encode(chunks[idx]));
          idx += 1;
        } else {
          ctrl.close();
        }
      },
    });
  }

  const fetchImpl = async (url, init) => {
    requests.push({ url, headers: init.headers });
    callIndex += 1;
    if (callIndex === 1) {
      return new Response(
        makeStream(['id: 1\nevent: partial_segment\ndata: {"seq":1,"start_ms":1000,"payload":{"text":"第一句"}}\n\n']),
        { status: 200, headers: { 'Content-Type': 'text/event-stream' } },
      );
    }
    if (callIndex === 2) {
      return new Response('busy', { status: 503, headers: { 'Retry-After': '3' } });
    }
    return new Response(
      makeStream([
        // Duplicate seq=1 must be ignored; seq=2 must be delivered; terminal stops loop
        'id: 1\nevent: partial_segment\ndata: {"seq":1,"start_ms":1000,"payload":{"text":"第一句"}}\n\n',
        'id: 2\nevent: partial_segment\ndata: {"seq":2,"start_ms":5000,"payload":{"text":"第二句"}}\n\n',
        'event: terminal\ndata: {"status":"SUCCEEDED","after":2}\n\n',
      ]),
      { status: 200, headers: { 'Content-Type': 'text/event-stream' } },
    );
  };

  const outcome = await connectSseStream({
    buildUrl: cursor => `http://localhost:8080/api/v1/media/m1/transcript/jobs/j1/events?after=${cursor}`,
    getToken: () => 'tok-test-123456789012345678901234567890',
    fetchImpl,
    backoffOptions: {
      nav: { onLine: true },
      random: () => 0,
      sleep: async ms => { sleeps.push(ms); },
    },
    onEvent: ev => received.push(ev),
    onTerminal: payload => { terminalPayload = payload; },
  });

  assert.equal(outcome, 'terminal');
  assert.equal(requests.length, 3);
  assert.equal(requests[0].headers['Last-Event-ID'], undefined);
  assert.equal(requests[1].headers['Last-Event-ID'], '1');
  assert.equal(requests[2].headers['Last-Event-ID'], '1');
  assert.deepEqual(received.map(e => e.seq), [1, 2]);
  assert.deepEqual(terminalPayload, { status: 'SUCCEEDED', after: 2 });
  // First reconnect (clean EOF): base 1000ms; second reconnect (503 Retry-After: 3): 3000ms
  assert.deepEqual(sleeps, [1000, 3000]);

  // 401 terminates immediately without retry
  let unauthorizedCalled = false;
  const unauthOutcome = await connectSseStream({
    buildUrl: () => 'http://localhost:8080/api/v1/media/m1/transcript/jobs/j1/events?after=0',
    fetchImpl: async () => new Response('unauthorized', { status: 401 }),
    onUnauthorized: () => { unauthorizedCalled = true; },
  });
  assert.equal(unauthOutcome, 'unauthorized');
  assert.equal(unauthorizedCalled, true);
});

test('S14 extension: declares commands shortcut, strips tracking query params & flushes offline card queue', async () => {
  const manifest = JSON.parse(readFileSync(path.join(extRoot, 'manifest.json'), 'utf8'));
  assert.ok(manifest.commands?.['capture-timestamp-note']?.suggested_key?.default, 'commands shortcut must be declared');
  assert.equal(
    normalizePageUrl('https://example.test/watch?v=42&utm_source=x&spm_id_from=333&vd_source=abc#sec'),
    'https://example.test/watch?v=42',
  );
  const store = {};
  globalThis.chrome = {storage: {local: {get: async key => ({[key]: store[key]}), set: async value => Object.assign(store, value)}}};
  assert.equal(await enqueueOfflineCard({ videoId: 'v1', note: 'offline note 1' }), 1);
  assert.equal(await enqueueOfflineCard({ videoId: 'v2', note: 'offline note 2' }), 2);
  let calls = 0;
  const res = await flushOfflineCards(async payload => {
    calls += 1;
    if (payload.videoId === 'v2') throw new Error('still offline');
  });
  assert.equal(calls, 2);
  assert.deepEqual(res, { flushed: 1, remaining: 1 });
  delete globalThis.chrome;
});

test('S18 extension: isolates offline learning cards by server origin and account with idempotency IDs', async () => {
  const store = {};
  globalThis.chrome = {storage: {local: {get: async key => ({[key]: store[key]}), set: async value => Object.assign(store, value)}}};
  const accountA = {serverOrigin: 'https://study.example.test', userId: 'user-a'};
  const accountB = {serverOrigin: 'https://study.example.test', userId: 'user-b'};
  await enqueueOfflineCard({videoId: 'v-a', note: 'A'}, accountA);
  await enqueueOfflineCard({videoId: 'v-b', note: 'B'}, accountB);
  const keyA = offlineCardQueueKey(accountA);
  const keyB = offlineCardQueueKey(accountB);
  assert.notEqual(keyA, keyB);
  assert.equal(store[keyA].length, 1);
  assert.equal(store[keyB].length, 1);
  assert.match(store[keyA][0].payload.client_card_id, /^card-|^[0-9a-f-]{36}$/i);

  const submitted = [];
  const flushedA = await flushOfflineCards(async payload => { submitted.push(payload); }, accountA);
  assert.deepEqual(flushedA, {flushed: 1, remaining: 0});
  assert.deepEqual(submitted.map(payload => payload.videoId), ['v-a']);
  assert.equal(store[keyB].length, 1, 'another account queue must remain untouched');
  delete globalThis.chrome;
});

test('S18 extension: reads and seeks audio in the selected frame with media kind and course version', async () => {
  const calls = [];
  globalThis.chrome = {scripting: {
    executeScript: async request => {
      calls.push(request);
      if (request.args) return [{result: true}];
      return [{frameId: 7, result: {currentTime: 18.5, title: '音频页面', url: 'https://example.test/audio', hasMedia: true, hasVideo: false, mediaKind: 'audio', courseVersion: 'v3', playing: true, area: 1}}];
    },
  }};
  const context = await readVideoContext(42);
  assert.deepEqual(context, {
    currentTime: 18.5,
    title: '音频页面',
    url: 'https://example.test/audio',
    hasVideo: false,
    hasMedia: true,
    mediaKind: 'audio',
    frameId: 7,
    courseVersion: 'v3',
  });
  assert.equal(await seekVideoInTab(42, 18, {frameId: 7, mediaKind: 'audio'}), true);
  assert.deepEqual(calls[1].target, {tabId: 42, frameIds: [7]});
  assert.deepEqual(calls[1].args, [18, 'audio']);
  delete globalThis.chrome;
});

test('S17 extension lifecycle pauses hidden sidebars and resumes once when visible again', () => {
  const docListeners = new Map();
  const winListeners = new Map();
  const doc = {visibilityState: 'visible', addEventListener: (name, fn) => docListeners.set(name, fn), removeEventListener: () => {}};
  const win = {addEventListener: (name, fn) => winListeners.set(name, fn), removeEventListener: () => {}};
  const aborts = [];
  const resumes = [];
  const controller = createStreamLifecycle({document: doc, window: win, navigator: {onLine: true}, onAbort: () => aborts.push('abort'), onResume: () => resumes.push('resume')});
  controller.start();
  doc.visibilityState = 'hidden';
  docListeners.get('visibilitychange')();
  assert.equal(controller.state.phase, 'hidden');
  assert.deepEqual(aborts, ['abort']);
  doc.visibilityState = 'visible';
  docListeners.get('visibilitychange')();
  assert.equal(resumes.length, 1);
  controller.destroy();
});

test('S17 extension source declares cross-sidebar BroadcastChannel coordination', () => {
  const source = readFileSync(path.join(extRoot, 'sidepanel.js'), 'utf8');
  assert.ok(source.includes("new BroadcastChannel('pitayaflow-extension-streams')"));
  assert.ok(source.includes('extension-stream-resume'));
  assert.ok(source.includes("visibilityState === 'hidden'"));
});
