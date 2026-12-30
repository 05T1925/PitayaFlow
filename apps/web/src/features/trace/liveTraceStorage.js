/**
 * 极简演示态 Trace 会话缓存键与清理入口。
 * 与 liveDemoTraces.js 拆离，确保生产首屏入口不携带完整基线演示 Trace 数据。
 */
export const LIVE_TRACES_KEY = 'pf_demo_live_traces_v1';

export function clearLiveDemoTraces() {
  try {
    if (typeof sessionStorage !== 'undefined') sessionStorage.removeItem(LIVE_TRACES_KEY);
  } catch {
    // ignore storage errors
  }
}
