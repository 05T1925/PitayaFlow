/*
 * 轻量 history 路由（S13 完整工作台版）：
 *   / | /community           发现广场（双强调影院式全景头图 + 2×2 轮播 + 5 列高密度发现墙）
 *   /watch/:videoId          公开课程影院精读深链（支持 ?t=秒数 直达与链接分享）
 *   /workbench               统一工作台（私有场次库 + 音视频回听转写 + 逐题双轨复盘 + 双栏影院精读）
 *   /workbench/:mediaId      单场私有面试工作台深链
 *   /videos                  公开课程与间隔复习学习卡
 *   /assistant               个人助手独立全页工作台（流式输出 + 多会话持久化 + 弹幕统计 + 个人记忆 + 追踪深链）
 *   /traces                  Trace Studio 可视化诊断台（交互式 DAG + 同步甘特 + 双 SVG 环图 + 日志导入）
 *   /traces/:attemptId       指定运行追踪深链
 *   /creator                 创作中心（数据概览 / 评论值守 / 投稿与频道管理 / Trace 运行观测 / 多管理员 RBAC）
 *   /space/:userId           UP主个人空间（投稿 / 合集 / 收藏 / 点赞 / 关注 / 个人简介）
 *   /runs/:attemptId         只读运行追踪
 *   /login                   登录 / 注册
 */
import {ref} from 'vue';

import {WATCH_VIDEO_PATTERN} from './lib/watch-entry.js';
const WORKBENCH_MEDIA_PATTERN = /^\/workbench\/([A-Za-z0-9_-]{1,64})$/;
const SPACE_PATTERN = /^\/space\/([0-9]{1,20})$/;
const RUN_PATTERN = /^\/runs\/([A-Za-z0-9_-]{1,64})$/;
const TRACE_PATTERN = /^\/traces\/([A-Za-z0-9_-]{1,64})$/;
const BASE_PREFIX = String(import.meta?.env?.BASE_URL || '/').replace(/\/+$/, '');
const STATIC_DEMO_BUILD = String(import.meta?.env?.VITE_STATIC_DEMO || '') === '1';

export function getBasePrefix() {
  return BASE_PREFIX;
}

export function isStaticDemoBuild() {
  return STATIC_DEMO_BUILD;
}

function stripBasePrefix(pathname) {
  const clean = String(pathname || '/').split('?')[0].split('#')[0];
  if (BASE_PREFIX && (clean === BASE_PREFIX || clean.startsWith(`${BASE_PREFIX}/`))) {
    return clean.slice(BASE_PREFIX.length) || '/';
  }
  return clean;
}

function normalizeBasePrefix(prefix = BASE_PREFIX) {
  const value = String(prefix || '').trim();
  if (!value || value === '/') return '';
  return '/' + value.replace(/^\/+|\/+$/g, '');
}

function splitTarget(target) {
  if (typeof target !== 'string') return {path: routePath(target), search: '', hash: ''};
  const raw = target || '/';
  const hashIndex = raw.indexOf('#');
  const withoutHash = hashIndex >= 0 ? raw.slice(0, hashIndex) : raw;
  const queryIndex = withoutHash.indexOf('?');
  const path = queryIndex >= 0 ? withoutHash.slice(0, queryIndex) : withoutHash;
  return {
    path: path || '/',
    search: queryIndex >= 0 ? withoutHash.slice(queryIndex + 1) : '',
    hash: hashIndex >= 0 ? raw.slice(hashIndex) : '',
  };
}

function joinBasePath(path, prefix = BASE_PREFIX) {
  const base = normalizeBasePrefix(prefix);
  const clean = String(path || '/').startsWith('/') ? String(path || '/') : '/' + path;
  return base + clean;
}

/** 判断 URL 查询串是否开启免登录交互体验（?demo / ?demo=1 / ?demo=true，或静态演示构建默认开启）。 */
export function isDemoSearch(search) {
  const raw = typeof search === 'string' ? search : String(globalThis.location?.search || '');
  if (raw) {
    const params = new URLSearchParams(raw.startsWith('?') ? raw.slice(1) : raw);
    if (params.has('demo')) {
      const value = String(params.get('demo') ?? '').trim().toLowerCase();
      return value === '' || value === '1' || value === 'true';
    }
  }
  return STATIC_DEMO_BUILD;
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
  if (path === '/' || path === '/community') return { name: 'community', params: {} };
  if (path === '/login') return { name: 'login', params: {} };
  if (path === '/videos') return { name: 'videos', params: {} };
  if (path === '/workbench') return { name: 'workbench', params: {} };
  if (path === '/assistant') return { name: 'assistant', params: {} };
  if (path === '/traces') return { name: 'traces', params: {} };
  if (path === '/creator') return { name: 'creator', params: {} };
  const watchMatch = path.match(WATCH_VIDEO_PATTERN);
  if (watchMatch) return { name: 'watch', params: { videoId: watchMatch[1] } };
  const traceMatch = path.match(TRACE_PATTERN);
  if (traceMatch) return { name: 'traces', params: { attemptId: traceMatch[1] } };
  const wbMedia = path.match(WORKBENCH_MEDIA_PATTERN);
  if (wbMedia) return { name: 'workbench', params: { mediaId: wbMedia[1] } };
  const space = path.match(SPACE_PATTERN);
  if (space) return { name: 'space', params: { userId: space[1] } };
  const run = path.match(RUN_PATTERN);
  if (run) return { name: 'run', params: { attemptId: run[1] } };
  return { name: 'community', params: {} };
}

export function routePath(route) {
  if (!route || route.name === 'community') return '/';
  if (route.name === 'login') return '/login';
  if (route.name === 'videos') return '/videos';
  if (route.name === 'watch' && route.params?.videoId) return `/watch/${encodeURIComponent(route.params.videoId)}`;
  if (route.name === 'workbench') {
    if (route.params?.mediaId) return `/workbench/${encodeURIComponent(route.params.mediaId)}`;
    return '/workbench';
  }
  if (route.name === 'assistant') return '/assistant';
  if (route.name === 'traces') {
    if (route.params?.attemptId) return `/traces/${encodeURIComponent(route.params.attemptId)}`;
    return '/traces';
  }
  if (route.name === 'creator') return '/creator';
  if (route.name === 'space' && route.params?.userId) return `/space/${encodeURIComponent(route.params.userId)}`;
  if (route.name === 'run' && route.params?.attemptId) return `/runs/${encodeURIComponent(route.params.attemptId)}`;
  return '/';
}

function buildAppUrl(target, options = {}) {
  const {path, search, hash} = splitTarget(target);
  const params = new URLSearchParams(search);
  const query = options.query ?? (typeof target === 'object' ? target?.query : undefined);
  for (const [key, value] of Object.entries(query || {})) {
    if (value !== undefined && value !== null && String(value) !== '') params.set(key, String(value));
  }
  if (options.demo === true && !STATIC_DEMO_BUILD) params.set('demo', '1');
  else if (options.demo === false) params.delete('demo');
  const encodedQuery = params.toString();
  return joinBasePath(path, options.basePrefix) + (encodedQuery ? '?' + encodedQuery : '') + hash;
}

/** 构造可直接用于原生 href 的部署前缀 URL。 */
export function appHref(target, options = {}) {
  return buildAppUrl(target, options);
}

export function parseQuery(search = '') {
  const raw = String(search || '').replace(/^\?/, '');
  const result = {};
  for (const [key, value] of new URLSearchParams(raw)) result[key] = value;
  return result;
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
    const fullUrl = buildAppUrl(next, {query: nextQuery, demo: nextDemo});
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
    const target = targetRoute || (flag && route.value.name === 'login' ? { name: 'community', params: {} } : route.value);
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
