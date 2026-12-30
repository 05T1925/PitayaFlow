import {readFile, writeFile, mkdir, readdir, copyFile, stat, rm} from 'node:fs/promises';
import {resolve, dirname, basename, relative} from 'node:path';
import {fileURLToPath} from 'node:url';
import {spawnSync} from 'node:child_process';

export function parseVtt(text) {
  const clock = value => value.split(':').reduce((n, part) => n * 60 + Number(part), 0) * 1000;
  return text.replace(/\r/g, '').split(/\n\s*\n/).flatMap(block => {
    const lines = block.trim().split('\n');
    const at = lines.findIndex(line => line.includes('-->'));
    if (at < 0) return [];
    const [start, end] = lines[at].split('-->').map(s => s.trim().split(/\s/)[0]);
    const start_ms = Math.round(clock(start)), end_ms = Math.round(clock(end));
    if (!Number.isFinite(start_ms) || end_ms <= start_ms) return [];
    return [{start_ms, end_ms, text: lines.slice(at + 1).join(' ').replace(/<[^>]+>/g, '')}];
  });
}
export function captionLabel(origin) {
  return ({PUBLISHER_MACHINE_TRANSCRIPT: '出版方机器转写 · 未经人工校对', COMMUNITY_SUBTITLE: '社区字幕', LOCAL_ASR: '本机识别 · 未经人工校对', LOCAL_WHISPER_ASR: '本机识别 · 未经人工校对', PUBLISHER_TRANSCRIPT: '出版方逐字稿'})[origin]
    || (/MACHINE|ASR/.test(origin) ? '机器转写 · 未经人工校对' : /COMMUNITY/.test(origin) ? '社区字幕' : '来源未标注');
}
const readJson = async path => JSON.parse(await readFile(path, 'utf8'));
const optionalJson = async path => { try { return await readJson(path); } catch (e) { if (e.code === 'ENOENT') return null; throw e; } };
export function validateInteractions(root, id) {
  const result = spawnSync('python3', ['-B', 'scripts/check_corpus_interactions.py', '--only', id], {cwd: root, encoding: 'utf8'});
  return result.status === 0 ? [] : (result.stdout || result.stderr || '校验进程失败').replaceAll(root, '.').trim().split('\n');
}
export async function buildLongDemoIndex({root = resolve(dirname(fileURLToPath(import.meta.url)), '..'), output, validate = validateInteractions, budget = Math.round(7.85 * 1024 * 1024), log = console.log} = {}) {
  output ||= resolve(root, 'apps/web/public/demo-media-long');
  const corpus = await readJson(resolve(root, 'evals/media-corpus/corpus.json'));
  const build = await optionalJson(resolve(root, '.local/media-corpus/build.json'));
  const personas = await optionalJson(resolve(root, 'evals/media-corpus/personas.json'));
  const persona_names = Object.fromEntries([personas?.creator, ...(personas?.viewers || [])].filter(Boolean).map(p => [p.key, p.display_name]));
  const items = [], skipped = [], files = [];
  let existingPosterBytes = 0;
  const capdir = resolve(root, '.local/media-corpus/captions');
  const available = await readdir(capdir).catch(e => { if (e.code === 'ENOENT') return []; throw e; });
  for (const item of corpus.items) {
    const skip = reason => { skipped.push({id: item.id, reason}); log('SKIP ' + item.id + ': ' + reason); };
    if (!/^[a-z0-9-]+$/.test(item.id)) { skip('非法 id'); continue; }
    let interaction;
    try { interaction = await optionalJson(resolve(root, 'evals/media-corpus/interactions/' + item.id + '.json')); }
    catch (error) { if (!(error instanceof SyntaxError)) throw error; skip('互动 JSON 格式无效'); continue; }
    if (!interaction) { skip('缺少 interactions'); continue; }
    if (interaction.id !== item.id || interaction.label !== 'PRE_AUTHORED_DEMO' || !['chapters','danmaku','comments'].every(key => Array.isArray(interaction[key]))) { skip('互动结构无效'); continue; }
    const errors = validate(root, item.id);
    if (errors.length) { skip(errors.join(' | ')); continue; }
    const record = build?.items?.[item.id] || {};
    const captions = [], captionFiles = [];
    let lastMs = 0;
    for (const name of available.sort().filter(name => name.startsWith(item.id + '.') && name.endsWith('.vtt'))) {
      const rawLang = name.slice(item.id.length + 1, -4);
      const lang = rawLang.replace(/\.whisper$/, '');
      if (captions.some(c => c.lang === lang)) continue;
      if (!/^[a-z0-9-]+$/.test(lang)) continue;
      const cues = parseVtt(await readFile(resolve(capdir, name), 'utf8'));
      if (!cues.length) continue;
      lastMs = Math.max(lastMs, ...cues.map(c => c.end_ms));
      const origin = record.captions?.find(c => c.lang === lang)?.origin || item.captions?.find(c => c.lang === lang)?.origin || (rawLang.endsWith('.whisper') || record.asr?.[lang] ? 'LOCAL_WHISPER_ASR' : 'UNKNOWN');
      captions.push({lang, origin, label: captionLabel(origin), src: 'long/captions/' + item.id + '.' + lang + '.vtt', cues});
      captionFiles.push({src: resolve(capdir, name), dest: 'captions/' + item.id + '.' + lang + '.vtt'});
    }
    const probe = record.probe_out?.streams || record.probe_raw?.streams || record.out?.streams;
    // raw.seconds is download elapsed time, never media duration.
    const exactDuration = Number(probe?.duration_s) * 1000 || Number(item.duration_ms) || 0;
    const duration_ms = Math.round(exactDuration || (lastMs ? lastMs + 30000 : 0));
    if (!duration_ms) { skip('缺少时长和可用字幕'); continue; }
    if (lastMs > duration_ms) { skip('字幕超出探测时长'); continue; }
    if (!item.media?.stream_sources?.length) { skip('缺少原片播放地址'); continue; }
    files.push(...captionFiles);
    let storyboard = null;
    const board = record.derived?.storyboard || record.storyboard;
    if (board?.pages?.length) {
      const pages = [];
      for (const page of board.pages) {
        const path = page.path || page.src;
        if (!path || path.startsWith('http') || !/\.(jpe?g|webp|png)$/i.test(path)) continue;
        const src = resolve(root, path);
        if (relative(resolve(root, '.local/media-corpus'), src).startsWith('..')) continue;
        try {
          await stat(src);
          const dest = 'storyboard/' + item.id + '-' + basename(src);
          files.push({src, dest, storyboard: true});
          pages.push({src: 'long/' + dest, frames: page.frames, start_s: page.start_s});
        } catch (e) { if (e.code !== 'ENOENT') throw e; }
      }
      if (pages.length) storyboard = {interval_s: board.interval_s, tile: board.tile, columns: board.columns, pages};
    }
    let poster = null;
    const rawPoster = record.derived?.poster || record.poster;
    if (typeof rawPoster === 'string' && !rawPoster.startsWith('http') && /\.(jpe?g|webp|png)$/i.test(rawPoster)) {
      const src = resolve(root, rawPoster);
      if (!relative(resolve(root, '.local/media-corpus'), src).startsWith('..')) {
        try {
          await stat(src);
          const dest = 'posters/' + item.id + '-poster.jpg';
          files.push({src, dest, poster: true});
          poster = dest;
        } catch (e) { if (e.code !== 'ENOENT') throw e; }
      }
    }
    if (!poster && item.kind === 'video') {
      const existingDest = 'posters/' + item.id + '-poster.jpg';
      try {
        const info = await stat(resolve(output, existingDest));
        if (info.isFile()) {
          poster = existingDest;
          existingPosterBytes += info.size;
        }
      } catch (e) { if (e.code !== 'ENOENT') throw e; }
    }
    const {summary_zh, tags, chapters, danmaku, comments} = interaction;
    items.push({...Object.fromEntries(['id','kind','category','title_zh','original_title','creator','publisher','license','license_url','source_page','legacy_demo_id'].map(key => [key, item[key] ?? null])), duration_ms,
      persona_names, duration_origin: exactDuration ? 'MEDIA_METADATA' : 'TRANSCRIPT_ESTIMATE', media_streams: probe ? Object.fromEntries(Object.entries(probe).filter(([key]) => !/path|file/i.test(key))) : null,
      stream_sources: item.media.stream_sources, captions, storyboard, summary_zh, tags, chapters, danmaku, comments,
      counts: {danmaku: danmaku.length, comments: comments.length, replies: comments.reduce((n,c) => n + (c.replies?.length || 0), 0)}});
  }
  const index = {schema: 'pitayaflow.long-demo-index.v1', items, skipped};
  const encode = () => JSON.stringify(index);
  let bytes = Buffer.byteLength(encode()) + existingPosterBytes;
  for (const file of files) bytes += (await stat(file.src)).size;
  if (bytes > budget) {
    log('WARN long/ 超过预算，优先舍弃 storyboard 页');
    for (let i = files.length - 1; i >= 0 && bytes > budget; i--) {
      const file = files[i];
      if (!file.storyboard) continue;
      bytes -= (await stat(file.src)).size;
      files.splice(i, 1);
      for (const item of items) if (item.storyboard) {
        item.storyboard.pages = item.storyboard.pages.filter(p => p.src !== 'long/' + file.dest);
        if (!item.storyboard.pages.length) item.storyboard = null;
      }
    }
  }
  await mkdir(output, {recursive: true});
  for (const name of ['captions', 'storyboard']) await rm(resolve(output, name), {recursive: true, force: true});
  for (const file of files) { const dest = resolve(output, file.dest); await mkdir(dirname(dest), {recursive: true}); await copyFile(file.src, dest); }
  await writeFile(resolve(output, 'index.json'), encode() + '\n');
  bytes = Buffer.byteLength(encode() + '\n') + existingPosterBytes;
  for (const file of files) bytes += (await stat(file.src)).size;
  log('long/: ' + items.length + ' 项，' + bytes + ' bytes；跳过 ' + skipped.length + ' 项' + (bytes > budget ? '；WARN 仍超预算（保留全部字幕）' : ''));
  return {index, bytes};
}
if (process.argv[1] && resolve(process.argv[1]) === fileURLToPath(import.meta.url)) await buildLongDemoIndex();
