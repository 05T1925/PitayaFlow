import {afterEach,describe,expect,test,vi} from 'vitest';
import {createApp,h,nextTick} from 'vue';
import RunTrace from './RunTrace.vue';

let app;

function response(status, body) {
  return {
    ok: status >= 200 && status < 300,
    status,
    json: async () => body,
    text: async () => (typeof body === 'string' ? body : JSON.stringify(body)),
  };
}

async function settle() {
  for (let index = 0; index < 8; index += 1) await nextTick();
  await new Promise(resolve => setTimeout(resolve, 0));
  for (let index = 0; index < 4; index += 1) await nextTick();
}

function mount({attemptId = 'attempt-1'} = {}) {
  document.body.innerHTML = '<div id="root"></div>';
  const backs = [];
  app = createApp({
    setup() {
      return () => h(RunTrace, {token: 'synthetic-token', attemptId, onBack: () => backs.push(true)});
    },
  });
  app.mount('#root');
  return {backs};
}

const payload = {
  meta: {attempt_id: 'attempt-1', span_count: 3, tool_count: 1, model_count: 1, error_count: 1, total_ms: 260},
  spans: [
    {seq: 1, type: 'model', name: 'pf-scripted', at_ms: 0, status: 'ok', bytes: 128},
    {seq: 2, type: 'tool', name: 'read_review_transcript', at_ms: 10, duration_ms: 120, status: 'error', error_code: 'TOOL_SCOPE_DENIED'},
    {seq: 3, type: 'turn', name: 'turn', at_ms: 250, status: 'ok'},
  ],
};

afterEach(() => {
  app?.unmount();
  app = null;
  document.body.innerHTML = '';
  vi.unstubAllGlobals();
  vi.restoreAllMocks();
});

describe('RunTrace', () => {
  test('renders the timeline with type, name, duration and status', async () => {
    vi.stubGlobal('fetch', vi.fn(async () => response(200, payload)));
    mount();
    await settle();
    const text = document.body.textContent;
    expect(text).toContain('运行追踪');
    expect(text).toContain('pf-scripted');
    expect(text).toContain('read_review_transcript');
    expect(text).toContain('120 ms');
    expect(text).toContain('—');
    expect(document.querySelectorAll('.trace-row').length).toBe(3);
    expect(document.querySelector('.trace-summary').textContent).toContain('260');
    const headers = [...document.querySelectorAll('.trace-row .trace-type')].map(node => node.textContent);
    expect(headers).toEqual(['model', 'tool', 'turn']);
  });

  test('marks an error span with the danger class and shows only the code', async () => {
    vi.stubGlobal('fetch', vi.fn(async () => response(200, payload)));
    mount();
    await settle();
    const row = document.querySelector('.trace-row.is-error');
    expect(row).not.toBeNull();
    expect(row.textContent).toContain('TOOL_SCOPE_DENIED');
    expect(row.querySelector('.trace-status').textContent).toBe('error');
    expect(document.querySelector('.trace-stat.is-error')).not.toBeNull();
  });

  test('a 404 is an explicit "not recorded" empty state, not an empty table', async () => {
    vi.stubGlobal('fetch', vi.fn(async () => response(404, '该 attempt 未记录追踪')));
    mount();
    await settle();
    const text = document.body.textContent;
    expect(text).toContain('该 attempt 未记录追踪');
    expect(text).toContain('PF_TRACE_FILE');
    expect(document.querySelector('.trace-list')).toBeNull();
    expect(document.querySelector('[role="alert"]')).toBeNull();
  });

  test('a 500 shows an error state and retry loads the trace', async () => {
    const fetchMock = vi.fn()
      .mockResolvedValueOnce(response(500, 'storage unavailable'))
      .mockResolvedValueOnce(response(200, payload));
    vi.stubGlobal('fetch', fetchMock);
    mount();
    await settle();
    expect(document.querySelector('[role="alert"]').textContent).toContain('500');
    document.querySelector('.state-actions button').click();
    await settle();
    expect(fetchMock).toHaveBeenCalledTimes(2);
    expect(document.querySelectorAll('.trace-row').length).toBe(3);
  });

  test('390px puts the timeline into the compact single-column layout', async () => {
    vi.stubGlobal('matchMedia', vi.fn(() => ({matches: true, addEventListener() {}, removeEventListener() {}})));
    vi.stubGlobal('fetch', vi.fn(async () => response(200, payload)));
    mount();
    await settle();
    const shell = document.querySelector('.trace-shell');
    expect(shell.classList.contains('is-compact')).toBe(true);
    expect(document.querySelectorAll('.trace-row').length).toBe(3);
  });

  test('never renders a body field even if the payload wrongly carries one', async () => {
    const leaky = {
      meta: {...payload.meta, transcript: 'SECRET-META-TRANSCRIPT'},
      spans: payload.spans.map(span => ({...span, text: 'SECRET-SPAN-TEXT', content: 'SECRET-SPAN-CONTENT', prompt: 'SECRET-PROMPT'})),
    };
    vi.stubGlobal('fetch', vi.fn(async () => response(200, leaky)));
    mount();
    await settle();
    const text = document.body.textContent;
    for (const marker of ['SECRET-SPAN-TEXT', 'SECRET-SPAN-CONTENT', 'SECRET-PROMPT', 'SECRET-META-TRANSCRIPT']) {
      expect(text).not.toContain(marker);
    }
    expect(document.querySelectorAll('.trace-row').length).toBe(3);
  });

  test('the back button emits back instead of navigating away silently', async () => {
    vi.stubGlobal('fetch', vi.fn(async () => response(200, payload)));
    const {backs} = mount();
    await settle();
    document.querySelector('.trace-head button').click();
    await settle();
    expect(backs.length).toBe(1);
  });
});
