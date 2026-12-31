import { defineConfig } from 'vite';
import vue from '@vitejs/plugin-vue';
import {existsSync, writeFileSync, mkdirSync, readFileSync, readdirSync, rmSync, statSync} from 'node:fs';
import {isAbsolute, resolve} from 'node:path';
import process from 'node:process';
import console from 'node:console';

// Preload the player for direct visits, adding the catalog only on static demos.
// Use Rollup's final filenames to share the browser's module cache.
function watchAssets(bundle, base, includeDemo) {
  const initial = new Set();
  const needed = new Set();
  function collect(fileName, files) {
    const chunk = bundle[fileName];
    if (chunk?.type !== 'chunk' || files.has(fileName)) return;
    files.add(fileName);
    for (const child of chunk.imports) collect(child, files);
  }
  for (const chunk of Object.values(bundle)) {
    if (chunk.type !== 'chunk') continue;
    if (chunk.isEntry) collect(chunk.fileName, initial);
    if (/\/workbench\/DualPaneWorkbench\.vue$/.test(chunk.facadeModuleId)
      || (includeDemo && /\/demo\/demoData\.js$/.test(chunk.facadeModuleId))) {
      collect(chunk.fileName, needed);
    }
  }
  return [...needed].filter(name => !initial.has(name)).map(name => base + name);
}

function staticWatchHtml(bundle, base, html) {
  const links = watchAssets(bundle, base, true)
    .map(url => `<link rel="modulepreload" crossorigin href="${url}">`)
    .join('\n    ');
  return html.replace('</head>', `  ${links}\n  </head>`);
}

function stripDemoMediaForProdPlugin() {
  let configRoot = '';
  let outputDir = '';
  let base = '/';
  const strip = () => {
    if (process.env.VITE_STATIC_DEMO === '1' || process.env.PF_INCLUDE_DEMO_MEDIA === '1') return;
    const configured = process.env.PF_WEB_OUT_DIR || '../../dist/web';
    const resolved = outputDir || (isAbsolute(configured) ? configured : resolve(process.cwd(), 'apps/web', configured));
    rmSync(resolved + '/demo-media', {recursive: true, force: true});
    rmSync(resolved + '/demo-media-long', {recursive: true, force: true});
  };
  return {
    name: 'strip-demo-media-for-prod',
    apply: 'build',
    configResolved(config) {
      configRoot = config.root;
      outputDir = resolve(config.root, config.build.outDir);
      base = config.base;
    },
    writeBundle(_options, bundle) {
      strip();
      if (process.env.VITE_STATIC_DEMO !== '1') {
        // Use the exact module already imported by the app, so a head start cannot
        // produce a second HTTP read. Never inject this into a static Pages build.
        const entry = Object.values(bundle).find(chunk => chunk.type === 'chunk' && chunk.name === 'watch-entry');
        if (!entry || entry.imports.length) throw new Error('The direct watch entry must remain dependency-free');
        const file = resolve(outputDir, 'index.html');
        const html = readFileSync(file, 'utf8');
        const player = watchAssets(bundle, base, false);
        const script = `<script type="module" async crossorigin src="${base}${entry.fileName}" data-watch-modules="${player.join(' ')}"></script>`;
        writeFileSync(file, html.replace('</title>', '</title>\n    ' + script));
        return;
      }
      const catalog = JSON.parse(readFileSync(resolve(outputDir, 'demo-media/catalog.json'), 'utf8'));
      const rawHtml = readFileSync(resolve(outputDir, 'index.html'), 'utf8');
      const html = staticWatchHtml(bundle, base, rawHtml);
      const staticRouteDirs = ['creator', 'assistant', 'traces', 'workbench', 'community', 'videos'];
      for (const route of staticRouteDirs) {
        const dir = resolve(outputDir, route);
        mkdirSync(dir, {recursive: true});
        writeFileSync(resolve(dir, 'index.html'), rawHtml);
      }
      const longPath = resolve(outputDir, 'demo-media-long/index.json');
      const longItems = existsSync(longPath) ? JSON.parse(readFileSync(longPath, 'utf8')).items.map(item => ({video_id: item.id})) : [];
      const fixedWatchIds = ['lc-otel-zero-code', 'lc-f1-postmortem', 'lc-vllm-tool-use', 'lc-java-jfr-ebpf', 'lc-zgc-onramp', 'lc-postgres-20y'];
      const staticWatchIds = [...new Set([...catalog.videos.map(item => item.video_id), ...longItems.map(item => item.video_id), ...fixedWatchIds])];
      for (const id of staticWatchIds) {
        if (!/^(demo-video|lc)-[a-z0-9-]+$/.test(id)) throw new Error('Invalid demo route');
        const dir = resolve(outputDir, 'watch', id);
        mkdirSync(dir, {recursive: true});
        writeFileSync(resolve(dir, 'index.html'), html);
      }
      const tracesRootDir = resolve(outputDir, 'traces');
      mkdirSync(tracesRootDir, {recursive: true});
      const traceSource = readFileSync(resolve(configRoot, 'src/features/trace/liveDemoTraces.js'), 'utf8');
      const demoTraceIds = [...new Set([...traceSource.matchAll(/attempt_id:\s*'(demo-trace-[a-z0-9-]+)'/g)].map(match => match[1]))];
      if (demoTraceIds.length !== 9) {
        throw new Error(`Expected 9 built-in demo traces for static pre-generation, got ${demoTraceIds.length}`);
      }
      for (const attemptId of demoTraceIds) {
        if (!/^demo-trace-[a-z0-9-]+$/.test(attemptId)) throw new Error('Invalid demo trace route: ' + attemptId);
        const dir = resolve(tracesRootDir, attemptId);
        mkdirSync(dir, {recursive: true});
        writeFileSync(resolve(dir, 'index.html'), rawHtml);
      }
    },
    closeBundle() {
      strip();
      if (process.env.VITE_STATIC_DEMO === '1' || process.env.PF_INCLUDE_DEMO_MEDIA === '1') return;
      const demoMediaDir = resolve(outputDir || resolve(process.cwd(), 'dist/web'), 'demo-media');
      if (existsSync(demoMediaDir)) throw new Error('生产构建预算失败：dist/web/demo-media 仍然存在');
      const longDemoMediaDir = resolve(outputDir || resolve(process.cwd(), 'dist/web'), 'demo-media-long');
      if (existsSync(longDemoMediaDir)) throw new Error('生产构建预算失败：dist/web/demo-media-long 仍然存在');
      const outputRoot = outputDir || resolve(process.cwd(), 'dist/web');
      const entryDirs = [outputRoot, resolve(outputRoot, 'assets')].filter(dir => existsSync(dir));
      const entry = entryDirs.flatMap(dir => readdirSync(dir)
        .filter(name => /^index-.*\.js$/.test(name))
        .map(name => ({name, size: statSync(resolve(dir, name)).size})))
        .sort((a, b) => b.size - a.size)[0];
      if (entry && entry.size > 220 * 1024) {
        throw new Error(`生产构建预算失败：${entry.name} 为 ${entry.size} bytes，超过 220 kB`);
      }
      if (entry) console.log(`[web:build] entry budget ${entry.name}: ${(entry.size / 1024).toFixed(2)} kB`);
    },

  };
}

function manualChunks(id) {
  if (process.env.VITE_STATIC_DEMO !== '1' && id.endsWith('/lib/watch-entry.js')) return 'watch-entry';
  if (id.includes('node_modules')) {
    if (id.includes('/vue/') || id.includes('/@vue/')) return 'vendor-vue';
    return 'vendor';
  }
  return undefined;
}

export default defineConfig({
  root: 'apps/web',
  plugins: [vue(), stripDemoMediaForProdPlugin()],
  server: {
    host: '127.0.0.1',
    port: 5173,
    proxy: { '/api': { target: process.env.PF_WEB_API_URL || 'http://127.0.0.1:18080', changeOrigin: false } },
  },
  build: {
    outDir: process.env.PF_WEB_OUT_DIR || '../../dist/web',
    emptyOutDir: true,
    rollupOptions: {
      output: { manualChunks },
    },
  },
  test: {
    environment: 'jsdom',
    include: ['src/**/*.test.js'],
    pool: 'forks',
    maxWorkers: 1,
    fileParallelism: false,
  },
});
