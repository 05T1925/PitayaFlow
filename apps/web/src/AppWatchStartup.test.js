import {afterEach, beforeEach, expect, test, vi} from 'vitest';
import {createApp, nextTick} from 'vue';
import App from './App.vue';

const course = {video_id: 'course', title: '公开课程', status: 'PUBLISHED', duration_ms: 90000, source_version: 3};
const json = (body, status = 200) => new Response(JSON.stringify(body), {status});
const request = path => fetch.mock.calls.find(([url]) => url === '/api/v1' + path)?.[1];
const player = () => document.querySelector('.pf-stage-video');
let app;
let restoreWorker;

function mount(serve) {
  vi.stubGlobal('fetch', vi.fn(async (url, init) => {
    const result = serve(url.replace('/api/v1', ''), init);
    if (result) return result;
    if (url.includes('/segments')) return json([]);
    if (url.includes('/danmu/stream')) return new Response(null);
    return json({items: []});
  }));
  app = createApp(App);
  app.mount(document.body.appendChild(document.createElement('div')));
}

beforeEach(() => {
  sessionStorage.clear();
  localStorage.clear();
  vi.spyOn(HTMLMediaElement.prototype, 'pause').mockImplementation(() => {});
  vi.spyOn(HTMLMediaElement.prototype, 'play').mockResolvedValue();
  window.history.replaceState(null, '', '/watch/course?t=24');
});
afterEach(() => {
  app.unmount();
  restoreWorker?.();
  restoreWorker = undefined;
  sessionStorage.clear();
  document.body.replaceChildren();
  window.history.replaceState(null, '', '/');
  vi.restoreAllMocks();
  vi.unstubAllGlobals();
});

test('anonymous deep link uses only public detail and preserves explicit position without autoplay', async () => {
  mount(path => path === '/public/videos/course' && json(course));
  await vi.waitFor(() => expect(player()?.getAttribute('src')).toBe('/api/v1/videos/course/play?sourceVersion=3'), {timeout: 4000});
  expect(request('/public/videos/course').headers.has('Authorization')).toBe(false);
  expect(request('/auth/config')).toBeUndefined();
  expect(request('/auth/me')).toBeUndefined();
  expect(request('/media')).toBeUndefined();
  Object.defineProperty(player(), 'readyState', {value: 1});
  Object.defineProperty(player(), 'duration', {value: 90});
  player().dispatchEvent(new Event('loadedmetadata'));
  await nextTick();
  expect(player().currentTime).toBe(24);
  expect(HTMLMediaElement.prototype.play).not.toHaveBeenCalled();
  document.querySelector('a[href="/workbench"]').click();
  await vi.waitFor(() => expect(request('/auth/config')).toBeDefined());
  expect(window.location.pathname).toBe('/login');
});

test('authenticated detail does not wait for account and library, or remount after they settle', async () => {
  sessionStorage.setItem('pf_token', 'test-token');
  const account = Promise.withResolvers();
  const library = Promise.withResolvers();
  mount(path => {
    if (path === '/media') return library.promise;
    if (path === '/auth/me') return account.promise;
    if (path === '/videos/course') return json(course);
  });
  await vi.waitFor(() => expect(player()).toBeTruthy());
  const initial = player();
  expect(request('/videos/course').headers.get('Authorization')).toBe('Bearer test-token');
  expect(request('/public/videos/course')).toBeUndefined();
  expect(request('/media')).toBeDefined();
  expect(request('/auth/me')).toBeDefined();
  account.resolve(json({user_id: 1, username: 'test'}));
  library.resolve(json([{media_id: 'private', filename: 'private.mp3', duration_ms: 5000}]));
  await new Promise(resolve => setTimeout(resolve, 0));
  expect(player()).toBe(initial);
  expect(document.querySelector('audio')).toBeNull();
  expect(HTMLMediaElement.prototype.play).not.toHaveBeenCalled();
});

test('a denied detail during account bootstrap never mounts a media source or falls back to anonymous', async () => {
  sessionStorage.setItem('pf_token', 'expired');
  mount(path => {
    if (path === '/media') return json([]);
    if (path === '/videos/course') return json({}, 401);
  });
  await vi.waitFor(() => expect(window.location.pathname).toBe('/login'));
  expect(sessionStorage.getItem('pf_token')).toBeNull();
  expect(request('/public/videos/course')).toBeUndefined();
  expect(player()).toBeNull();
});

test('late detail cannot reopen the player after leaving watch', async () => {
  const detail = Promise.withResolvers();
  mount(path => path === '/public/videos/course' && detail.promise);
  expect(request('/public/videos/course')).toBeDefined();
  document.querySelector('a[href="/"]').click();
  await nextTick();
  expect(request('/public/videos/course').signal.aborted).toBe(true);
  detail.resolve(json(course));
  await new Promise(resolve => setTimeout(resolve, 0));
  expect(window.location.pathname).toBe('/');
  expect(player()).toBeNull();
  expect(fetch.mock.calls.some(([url]) => url.includes('/course/segments'))).toBe(false);
});

function mockWorker(controlled) {
  const worker = new window.EventTarget();
  const controller = {postMessage: vi.fn()};
  worker.controller = controlled ? controller : null;
  worker.ready = Promise.resolve();
  worker.register = vi.fn(async () => { worker.controller = controller; });
  const original = Object.getOwnPropertyDescriptor(navigator, 'serviceWorker');
  Object.defineProperty(navigator, 'serviceWorker', {configurable: true, value: worker});
  restoreWorker = () => {
    if (original) Object.defineProperty(navigator, 'serviceWorker', original);
    else delete navigator.serviceWorker;
  };
  return {worker, controller};
}

test('fresh guest playback skips worker installation until this tab signs in', async () => {
  const {worker, controller} = mockWorker(false);
  mount(path => {
    if (path === '/public/videos/course') return json(course);
    if (path === '/login') return json({token: 'after-login'});
    if (path === '/auth/me') return json({user_id: 4, username: 'viewer'});
    if (path === '/media') return json([]);
  });
  await vi.waitFor(() => expect(player()).toBeTruthy(), {timeout: 4000});
  expect(worker.register).not.toHaveBeenCalled();
  // A different tab can activate a controller before sign-in.
  const reply = vi.fn();
  worker.dispatchEvent(Object.assign(new Event('message'), {data: {type: 'PF_TOKEN_REQUEST'}, ports: [{postMessage: reply}]}));
  expect(reply).toHaveBeenCalledWith({token: ''});
  document.querySelector('a[href="/workbench"]').click();
  await vi.waitFor(() => expect(document.querySelector('form.auth-form')).toBeTruthy());
  document.querySelector('form.auth-form').dispatchEvent(new Event('submit', {cancelable: true}));
  await vi.waitFor(() => expect(controller.postMessage).toHaveBeenCalledWith({type: 'PF_TOKEN', token: 'after-login'}));
  expect(worker.register).toHaveBeenCalledTimes(1);
  expect(worker.register).toHaveBeenCalledWith('/media-auth-sw.js', {scope: '/'});
});

test('guest clears an existing worker credential and still answers a restarted controller', async () => {
  const {worker, controller} = mockWorker(true);
  mount(path => path === '/public/videos/course' && json(course));
  await vi.waitFor(() => expect(controller.postMessage).toHaveBeenCalledWith({type: 'PF_TOKEN', token: ''}));
  const reply = vi.fn();
  const event = new Event('message');
  Object.assign(event, {data: {type: 'PF_TOKEN_REQUEST'}, ports: [{postMessage: reply}]});
  worker.dispatchEvent(event);
  expect(reply).toHaveBeenCalledWith({token: ''});
});
