import { defineConfig } from 'vite';
import vue from '@vitejs/plugin-vue';
import {existsSync, readdirSync, rmSync, statSync} from 'node:fs';
import {isAbsolute, resolve} from 'node:path';

function stripDemoMediaForProdPlugin() {
  let outputDir = '';
  const strip = () => {
    if (process.env.VITE_STATIC_DEMO === '1' || process.env.PF_INCLUDE_DEMO_MEDIA === '1') return;
    const configured = process.env.PF_WEB_OUT_DIR || '../../dist/web';
    const resolved = outputDir || (isAbsolute(configured) ? configured : resolve(process.cwd(), 'apps/web', configured));
    rmSync(resolved + '/demo-media', {recursive: true, force: true});
  };
  return {
    name: 'strip-demo-media-for-prod',
    apply: 'build',
    configResolved(config) {
      outputDir = config.outDir;
    },
    closeBundle() {
      strip();
      if (process.env.VITE_STATIC_DEMO === '1' || process.env.PF_INCLUDE_DEMO_MEDIA === '1') return;
      const demoMediaDir = resolve(outputDir || resolve(process.cwd(), 'dist/web'), 'demo-media');
      if (existsSync(demoMediaDir)) throw new Error('生产构建预算失败：dist/web/demo-media 仍然存在');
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
    writeBundle() {
      strip();
    },
  };
}

function manualChunks(id) {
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
