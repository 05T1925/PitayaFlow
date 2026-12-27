import {afterEach,expect,test,vi} from 'vitest';
import {parseRoute,routePath,createRouter} from './router.js';

afterEach(()=>{vi.restoreAllMocks();});

test('consolidated routes parse and serialize without losing deep params',()=>{
  expect(parseRoute('/')).toEqual({name:'community',params:{}});
  expect(parseRoute('/community')).toEqual({name:'community',params:{}});
  expect(parseRoute('/login')).toEqual({name:'login',params:{}});
  expect(parseRoute('/workbench')).toEqual({name:'workbench',params:{}});
  expect(parseRoute('/videos')).toEqual({name:'videos',params:{}});
  expect(parseRoute('/creator')).toEqual({name:'creator',params:{}});
  expect(parseRoute('/workbench/11111111-1111-4111-8111-111111111111'))
    .toEqual({name:'workbench',params:{mediaId:'11111111-1111-4111-8111-111111111111'}});
  expect(parseRoute('/workbench/11111111-1111-4111-8111-111111111111/'))
    .toEqual({name:'workbench',params:{mediaId:'11111111-1111-4111-8111-111111111111'}});
  expect(parseRoute('/space/42')).toEqual({name:'space',params:{userId:'42'}});
  expect(parseRoute('/runs/aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa'))
    .toEqual({name:'run',params:{attemptId:'aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa'}});
  expect(parseRoute('/runs/')).toEqual({name:'community',params:{}});
  expect(routePath({name:'community'})).toBe('/');
  expect(routePath({name:'login'})).toBe('/login');
  expect(routePath({name:'workbench'})).toBe('/workbench');
  expect(routePath({name:'workbench',params:{mediaId:'abc-1'}})).toBe('/workbench/abc-1');
  expect(routePath({name:'videos'})).toBe('/videos');
  expect(routePath({name:'creator'})).toBe('/creator');
  expect(routePath({name:'space',params:{userId:'42'}})).toBe('/space/42');
  expect(routePath({name:'run',params:{attemptId:'abc-2'}})).toBe('/runs/abc-2');
  expect(parseRoute('/unknown/deep/link')).toEqual({name:'community',params:{}});
});

test('push/replace update the URL and popstate restores the previous route',()=>{
  window.history.replaceState({}, '', '/workbench');
  const router=createRouter();
  const seen=[];
  router.onChange(route=>seen.push(route.name));
  router.go({name:'workbench',params:{mediaId:'media-1'}});
  expect(window.location.pathname).toBe('/workbench/media-1');
  expect(router.route.value).toEqual({name:'workbench',params:{mediaId:'media-1'}});
  router.go({name:'login'});
  expect(window.location.pathname).toBe('/login');
  window.history.replaceState({}, '', '/workbench/media-1');
  window.dispatchEvent(new PopStateEvent('popstate'));
  expect(router.route.value).toEqual({name:'workbench',params:{mediaId:'media-1'}});
  expect(seen).toEqual(['workbench','login','workbench']);
  router.destroy();
});

test('query parameters are preserved on same-route updates and cleared across unrelated routes',()=>{
  window.history.replaceState({}, '', '/creator?tab=traces&attempt=att-42');
  const router=createRouter();
  expect(router.route.value).toEqual({name:'creator',params:{}});
  expect(router.query.value).toEqual({tab:'traces',attempt:'att-42'});
  router.go({name:'workbench'});
  expect(window.location.pathname).toBe('/workbench');
  expect(window.location.search).toBe('');
  expect(router.query.value).toEqual({});
  router.go({name:'videos',query:{due:'1'}});
  expect(window.location.pathname).toBe('/videos');
  expect(window.location.search).toBe('?due=1');
  expect(router.query.value).toEqual({due:'1'});
  router.destroy();
});
