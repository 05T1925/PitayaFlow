import {afterEach,expect,test,vi} from 'vitest';
import {parseRoute,routePath,createRouter} from './router.js';

afterEach(()=>{vi.restoreAllMocks();});

test('three routes parse and serialize without losing the media id',()=>{
  expect(parseRoute('/login')).toEqual({name:'login',params:{}});
  expect(parseRoute('/library')).toEqual({name:'library',params:{}});
  expect(parseRoute('/videos')).toEqual({name:'videos',params:{}});
  expect(parseRoute('/sessions/11111111-1111-4111-8111-111111111111'))
    .toEqual({name:'session',params:{mediaId:'11111111-1111-4111-8111-111111111111'}});
  expect(parseRoute('/sessions/11111111-1111-4111-8111-111111111111/')).toEqual({name:'session',params:{mediaId:'11111111-1111-4111-8111-111111111111'}});
  expect(parseRoute('/runs/aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa')).toEqual({name:'run',params:{attemptId:'aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa'}});
  expect(parseRoute('/runs/')).toEqual({name:'library',params:{}});
  expect(routePath({name:'login'})).toBe('/login');
  expect(routePath({name:'library'})).toBe('/library');
  expect(routePath({name:'videos'})).toBe('/videos');
  expect(routePath({name:'session',params:{mediaId:'abc-1'}})).toBe('/sessions/abc-1');
  expect(routePath({name:'run',params:{attemptId:'abc-2'}})).toBe('/runs/abc-2');
  expect(parseRoute('/unknown/deep/link')).toEqual({name:'library',params:{}});
  expect(parseRoute('/sessions/')).toEqual({name:'library',params:{}});
});

test('push/replace update the URL and popstate restores the previous route',()=>{
  window.history.replaceState({}, '', '/library');
  const router=createRouter();
  const seen=[];
  router.onChange(route=>seen.push(route.name));
  router.go({name:'session',params:{mediaId:'media-1'}});
  expect(window.location.pathname).toBe('/sessions/media-1');
  expect(router.route.value).toEqual({name:'session',params:{mediaId:'media-1'}});
  router.go({name:'login'});
  expect(window.location.pathname).toBe('/login');
  // 浏览器后退：URL 回退后派发 popstate，路由重新解析
  window.history.replaceState({}, '', '/sessions/media-1');
  window.dispatchEvent(new PopStateEvent('popstate'));
  expect(router.route.value).toEqual({name:'session',params:{mediaId:'media-1'}});
  expect(seen).toEqual(['session','login','session']);
  router.destroy();
});

test('query parameters are preserved on same-route updates and cleared across unrelated routes',()=>{
  window.history.replaceState({}, '', '/traces?attempt=att-42');
  const router=createRouter();
  expect(router.route.value).toEqual({name:'traces',params:{}});
  expect(router.query.value).toEqual({attempt:'att-42'});
  router.go({name:'library'});
  expect(window.location.pathname).toBe('/library');
  expect(window.location.search).toBe('');
  expect(router.query.value).toEqual({});
  router.go({name:'videos',query:{due:'1'}});
  expect(window.location.pathname).toBe('/videos');
  expect(window.location.search).toBe('?due=1');
  expect(router.query.value).toEqual({due:'1'});
  router.destroy();
});
