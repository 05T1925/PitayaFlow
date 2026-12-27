// PF-STD-02 B: rule lists come from upstream presets, not hand-written lists.
// - JS baseline: @eslint/js `recommended` (no-unused-vars, no-undef, no-empty, ...).
// - Vue baseline: eslint-plugin-vue `flat/essential` (multi-word names, v-for keys,
//   unused components, template correctness).
// Only project-specific deltas are kept: eqeqeq (not in recommended) and the root
// component `App` exception. Globals stay explicit so no `globals` package is added.
import js from '@eslint/js'
import pluginVue from 'eslint-plugin-vue'
import vueParser from 'vue-eslint-parser'

const browserGlobals = {
  window: 'readonly', document: 'readonly', navigator: 'readonly', location: 'readonly',
  localStorage: 'readonly', sessionStorage: 'readonly', console: 'readonly',
  fetch: 'readonly', Headers: 'readonly', Request: 'readonly', Response: 'readonly',
  URL: 'readonly', URLSearchParams: 'readonly', Blob: 'readonly', File: 'readonly',
  FileReader: 'readonly', FormData: 'readonly', AbortController: 'readonly',
  setTimeout: 'readonly', clearTimeout: 'readonly', setInterval: 'readonly', clearInterval: 'readonly',
  queueMicrotask: 'readonly', structuredClone: 'readonly', performance: 'readonly',
  crypto: 'readonly', self: 'readonly', caches: 'readonly', clients: 'readonly',
  CustomEvent: 'readonly', Event: 'readonly', HTMLElement: 'readonly', Node: 'readonly',
  KeyboardEvent: 'readonly', MouseEvent: 'readonly', PopStateEvent: 'readonly',
  HTMLMediaElement: 'readonly', ReadableStream: 'readonly',
  MutationObserver: 'readonly', IntersectionObserver: 'readonly', ResizeObserver: 'readonly', WebSocket: 'readonly',
  TextEncoder: 'readonly', TextDecoder: 'readonly', process: 'readonly',
}

// Vitest runs with globals enabled in this repo (see apps/web/vite.config.js).
const testGlobals = {
  describe: 'readonly', it: 'readonly', test: 'readonly', expect: 'readonly', vi: 'readonly',
  beforeEach: 'readonly', afterEach: 'readonly', beforeAll: 'readonly', afterAll: 'readonly',
}

export default [
  js.configs.recommended,
  ...pluginVue.configs['flat/essential'],
  {
    files: ['apps/web/src/**/*.js'],
    languageOptions: {
      ecmaVersion: 2023,
      sourceType: 'module',
      globals: {...browserGlobals, ...testGlobals},
    },
    rules: {
      eqeqeq: ['error', 'always'],
    },
  },
  {
    files: ['apps/web/src/**/*.vue'],
    languageOptions: {
      parser: vueParser,
      parserOptions: {ecmaVersion: 2023, sourceType: 'module'},
      globals: browserGlobals,
    },
    rules: {
      eqeqeq: ['error', 'always'],
      // `App` is the documented root-component exception; `Icon` is the shared SVG primitive
      // whose name predates this rule and is imported in ~15 files (renaming is out of scope).
      'vue/multi-word-component-names': ['error', {ignores: ['App', 'Icon']}],
    },
  },
]
