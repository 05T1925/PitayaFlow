import { defineConfig } from 'vite';
import vue from '@vitejs/plugin-vue';

function manualChunks(id) {
  if (id.includes('node_modules')) {
    if (id.includes('/vue/') || id.includes('/@vue/')) return 'vendor-vue';
    return 'vendor';
  }
  if (id.endsWith('/src/features/demo/demoData.js')) return 'demo-data';
  if (id.includes('/src/features/trace/') || id.includes('/src/features/assistant/')) return 'feature-trace';
  if (id.includes('/src/features/watch/')) return 'feature-watch';
  if (id.includes('/src/features/community/CommunityHub.vue')) return 'feature-community';
  if (id.includes('/src/features/workbench/')) return 'feature-workbench';
  return undefined;
}

export default defineConfig({
  root: 'apps/web',
  plugins: [vue()],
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
