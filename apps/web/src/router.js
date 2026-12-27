/*
 * 轻量 history 路由：支持深链、刷新恢复、前进后退与 ?demo 免登录体验模式。
 * 既有 5 条深链路径与返回结构严格保持不变：
 *   /login            登录
 *   /library          媒体库
 *   /videos           公开视频学习
 *   /sessions/:mediaId 单场复盘
 *   /runs/:attemptId   只读运行追踪
 * 新增 4 条一级工作台路由：
 *   /community        学习社区广场
 *   /workbench        左右双栏联动工作台
 *   /creator/watch    创作者评论值守门户与工作台
 *   /traces           Trace Studio 可视化诊断台
 */
import {ref} from 'vue';

const SESSION_PATTERN = /^\/sessions\/([A-Za-z0-9_-]{1,64})$/;
const RUN_PATTERN = /^\/runs\/([A-Za-z0-9_-]{1,64})$/;
const BASE_PREFIX = String(import.meta?.env?.BASE_URL || '/').replace(/\/+$/, '');

function stripBasePrefix(pathname) {
  const clean = String(pathname || '/').split('?')[0].split('#')[0];
  if (BASE_PREFIX && (clean === BASE_PREFIX || clean.startsWith(`${BASE_PREFIX}/`))) {
    return clean.slice(BASE_PREFIX.length) || '/';
  }
  return clean;
}

/** 判断 URL 查询串是否开启免登录交互体验（?demo / ?demo=1 / ?demo=true）。 */
export function isDemoSearch(search) {
  const raw = typeof search === 'string' ? search : String(globalThis.location?.search || '');
  if (!raw) return false;
  const params = new URLSearchParams(raw.startsWith('?') ? raw.slice(1) : raw);
  if (!params.has('demo')) return false;
  const value = String(params.get('demo') ?? '').trim().toLowerCase();
  return value === '' || value === '1' || value === 'true';
}

/** 构造携带或移除 demo 查询参数的相对 URL。 */
export function buildPathWithDemo(path, demoEnabled, currentSearch = '') {
  const params = new URLSearchParams(
    typeof currentSearch === 'string' && currentSearch.startsWith('?')
      ? currentSearch.slice(1)
      : String(currentSearch || ''),
  );
  if (demoEnabled) params.set('demo', '1');
  else params.delete('demo');
  const query = params.toString();
  return query ? `${path}?${query}` : path;
}

export function parseRoute(pathname) {
  const clean = stripBasePrefix(pathname);
  const path = clean.replace(/\/+$/, '') || '/';
  if (path === '/login') return { name: 'login', params: {} };
  if (path === '/library') return { name: 'library', params: {} };
  if (path === '/videos') return { name: 'videos', params: {} };
  if (path === '/community') return { name: 'community', params: {} };
  if (path === '/workbench') return { name: 'workbench', params: {} };
  if (path === '/creator/watch') return { name: 'creator-watch', params: {} };
  if (path === '/traces') return { name: 'traces', params: {} };
  const matched = path.match(SESSION_PATTERN);
  if (matched) return { name: 'session', params: { mediaId: matched[1] } };
  const run = path.match(RUN_PATTERN);
  if (run) return { name: 'run', params: { attemptId: run[1] } };
  return { name: 'library', params: {} };
}

export function routePath(route) {
  if (!route || route.name === 'library') return '/library';
  if (route.name === 'login') return '/login';
  if (route.name === 'videos') return '/videos';
  if (route.name === 'community') return '/community';
  if (route.name === 'workbench') return '/workbench';
  if (route.name === 'creator-watch') return '/creator/watch';
  if (route.name === 'traces') return '/traces';
  if (route.name === 'session' && route.params?.mediaId) return `/sessions/${encodeURIComponent(route.params.mediaId)}`;
  if (route.name === 'run' && route.params?.attemptId) return `/runs/${encodeURIComponent(route.params.attemptId)}`;
  return '/library';
}

export function parseQuery(search = '') {
  const raw = String(search || '').replace(/^\?/, '')
  const result = {}
  for (const [key, value] of new URLSearchParams(raw)) result[key] = value
  return result
}

function serializeQuery(query) {
  const params = new URLSearchParams()
  for (const [key, value] of Object.entries(query || {})) {
    if (value !== undefined && value !== null && String(value) !== '') params.set(key, String(value))
  }
  const text = params.toString()
  return text ? `?${text}` : ''
}

export function createRouter(initial) {
  const route = ref(initial || parseRoute(globalThis.location?.pathname));
  const query = ref(parseQuery(globalThis.location?.search));
  const demo = ref(isDemoSearch(globalThis.location?.search));
  const watchers = new Set();

  const notify = next => {
    for (const watcher of watchers) watcher(next);
  };

  const onPopState = () => {
    demo.value = isDemoSearch(globalThis.location?.search);
    route.value = parseRoute(globalThis.location?.pathname);
    query.value = parseQuery(globalThis.location?.search);
    notify(route.value);
  };
  globalThis.addEventListener?.('popstate', onPopState);

  function go(target, options = {}) {
    const next = { name: target.name, params: { ...(target.params || {}) } };
    const inheritedQuery = next.name === route.value.name ? query.value : {};
    const nextQuery = { ...(options.query ?? target.query ?? inheritedQuery) };
    const nextDemo = typeof options.demo === 'boolean' ? options.demo : demo.value;
    demo.value = nextDemo;
    const basePath = `${BASE_PREFIX}${routePath(next)}`;
    if (nextDemo) nextQuery.demo = '1'; else delete nextQuery.demo;
    const fullUrl = basePath + serializeQuery(nextQuery);
    const currentUrl = `${globalThis.location?.pathname || ''}${globalThis.location?.search || ''}`;
    if (currentUrl !== fullUrl) {
      if (options.replace) globalThis.history?.replaceState({ route: next.name }, '', fullUrl);
      else globalThis.history?.pushState({ route: next.name }, '', fullUrl);
    }
    route.value = next;
    query.value = nextQuery;
    notify(next);
  }

  function setDemo(enabled, targetRoute = null) {
    const flag = Boolean(enabled);
    const target = targetRoute || (flag && route.value.name === 'login' ? { name: 'workbench', params: {} } : route.value);
    go(target, { demo: flag, replace: true });
  }

  function destroy() {
    globalThis.removeEventListener?.('popstate', onPopState);
    watchers.clear();
  }

  function onChange(watcher) {
    watchers.add(watcher);
    return () => watchers.delete(watcher);
  }

  return { route, query, demo, go, setDemo, destroy, onChange };
}
