import { defineConfig } from 'vite';
import vue from '@vitejs/plugin-vue';
import {rmSync} from 'node:fs';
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
