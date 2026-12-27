/*
 * PF-OPS-JOURNEY-01 J1: Chromium launch arguments for scripts/journey.mjs.
 *
 * Without PF_JOURNEY_CHROME_ARGS the list is exactly ['--no-sandbox'] (CI and every existing caller
 * are unchanged). PF_JOURNEY_CHROME_ARGS is a whitespace-separated list appended after it, each flag
 * at most once. This machine (Windows) needs
 *   PF_JOURNEY_CHROME_ARGS="--disable-gpu --disable-features=RendererCodeIntegrity"
 * otherwise the headless renderer can hang on the first page (see PF-LV-12 report §6).
 */
export const BASE_CHROME_ARGS = Object.freeze(['--no-sandbox']);

/**
 * @param {Record<string, string | undefined>} [env]
 * @returns {string[]} a new array; callers may modify it
 */
export function journeyChromeArgs(env = process.env) {
  const extra = String(env.PF_JOURNEY_CHROME_ARGS ?? '').split(/\s+/).filter(Boolean);
  return [...new Set([...BASE_CHROME_ARGS, ...extra])];
}
