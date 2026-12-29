import {afterEach, describe, expect, it, vi} from 'vitest';
import {createApp, h, nextTick, reactive} from 'vue';
import AssistantStudioView from './AssistantStudioView.vue';
import CompanionAssistant from './CompanionAssistant.vue';

let app;
const get = selector => document.querySelector(selector);
const settle = () => new Promise(resolve => setTimeout(resolve, 0));
const json = value => ({ok: true, status: 200, json: async () => value});

function mount(component, initial, fetchMock) {
  vi.stubGlobal('fetch', fetchMock);
  const props = reactive({token: 'current-account', ...initial});
  app = createApp({render: () => h(component, {...props})});
  app.mount(document.body.appendChild(document.createElement('div')));
  return props;
}

async function ask(prompt, prefix = 'companion') {
  const input = get('[data-' + prefix + '-input]');
  input.value = prompt;
  input.dispatchEvent(new Event('input', {bubbles: true}));
  await nextTick();
  get('[data-' + prefix + '-send]').click();
  await settle();
}

afterEach(() => {
  app?.unmount();
  document.body.replaceChildren();
  vi.unstubAllGlobals();
});

function studioFetch(frames) {
  return vi.fn(async (url, options) => {
    if (url === '/api/v1/companion/sessions') return json({items: []});
    if (url === '/api/v1/community/feed?limit=24') {
      return json({items: [{video_id: 'v1'}, {video_id: 'v2', source_version: 3}]});
    }
    if (url !== '/api/v1/companion/chat/stream' || options.method !== 'POST') throw new Error('unexpected request');
    return {ok: true, body: new ReadableStream({
      start(controller) {
        controller.enqueue(new TextEncoder().encode(frames));
        controller.close();
      },
    })};
  });
}

describe('assistant context isolation', () => {
  it.each([
    ['activeVideoId', 'v2'],
    ['activeSourceVersion', 2],
    ['activeMediaId', 'interview-2'],
    ['token', 'new-account'],
  ])('discards late results and old history on %s change', async (field, value) => {
    let finish;
    const fetchMock = vi.fn()
      .mockResolvedValueOnce(json({session_id: 'old', reply: '会话旧回答'}))
      .mockImplementationOnce(() => new Promise(resolve => { finish = resolve; }))
      .mockResolvedValueOnce(json({session_id: 'new', reply: '新回答'}));
    const props = mount(CompanionAssistant, {activeVideoId: 'v1'}, fetchMock);
    get('[data-companion-launcher]').click();
    await nextTick();
    await ask('旧问题');
    await ask('追问');
    expect(JSON.parse(fetchMock.mock.calls[1][1].body)).toMatchObject({session_id: 'old', history: []});
    props[field] = value;
    await nextTick();
    expect(fetchMock.mock.calls[1][1].signal.aborted).toBe(true);
    finish(json({session_id: 'old', reply: '已过期的回答'}));
    await settle();
    await ask('新问题');
    expect(JSON.parse(fetchMock.mock.calls[2][1].body)).toMatchObject({session_id: null, history: []});
    expect(get('[data-companion-messages]').textContent).toContain('新回答');
    expect(get('[data-companion-messages]').textContent).not.toMatch(/旧|过期|追问/);
  });

  it('never retries an incomplete stream as a second chat request', async () => {
    const fetchMock = studioFetch('event: delta\ndata: {"text":"未核实片段"}\n\n');
    mount(AssistantStudioView, {}, fetchMock);
    await settle();
    await ask('查证课程', 'assistant-composer');
    expect(fetchMock.mock.calls.filter(([, opts]) => opts.method === 'POST')).toHaveLength(1);
    expect(get('[role="alert"]').textContent).toContain('没有自动重复提交');
    expect(get('[data-assistant-thread]').textContent).not.toContain('未核实片段');
  });

  it('uses a new empty session when switching course in the studio', async () => {
    const fetchMock = studioFetch('event: done\ndata: {"session_id":"prior","reply":"第一次回答"}\n\n');
    mount(AssistantStudioView, {initialVideoId: 'v1'}, fetchMock);
    await settle();
    await ask('第一课', 'assistant-composer');
    expect(get('[data-assistant-thread]').textContent).toContain('第一次回答');
    const select = get('[data-assistant-context-select]');
    select.value = 'v2';
    select.dispatchEvent(new Event('change'));
    await nextTick();
    expect(get('[data-assistant-thread]')).toBeNull();
    await ask('第二课', 'assistant-composer');
    const requests = fetchMock.mock.calls.filter(([, opts]) => opts.method === 'POST');
    expect(JSON.parse(requests[1][1].body)).toMatchObject({
      video_id: 'v2', source_version: 3, session_id: null, history: [],
    });
  });
});

describe('assistant source verification', () => {
  const course = {source: 'COURSE_SEGMENT', id: '1', start_ms: 400, end_ms: 550, text: '推荐课程',
    video_id: 'other', source_version: 7, evidence_revision: 3};
  const media = {source: 'INTERVIEW_TRANSCRIPT', id: 'seg', start_ms: 20, end_ms: 50, text: '本人的转写',
    media_id: 'private-1', media_version: 2, transcript_revision: 4};
  const item = {session_id: 'saved', source_available: true, title: '历史会话', video_id: 'bound',
    source_version: 5, evidence_revision: 6, updated_at: '2026-01-02T00:00:00Z'};
  const detail = {...item, messages: [{id: 'answer', role: 'assistant', content: '旧回答 00:12', citations: [course]}]};
  const missing = () => ({ok: false, status: 404, json: async () => ({code: 'NOT_FOUND'})});

  it('keeps the saved source version even outside the first feed page and opens the referenced course', async () => {
    const open = vi.fn();
    const stream = studioFetch('event: done\ndata: {"session_id":"saved","reply":"已回答"}\n\n');
    mount(AssistantStudioView, {onOpenVideo: open}, async (url, opts) => {
      if (url === '/api/v1/companion/sessions') return json({items: [item]});
      if (url === '/api/v1/companion/sessions/saved') return json(detail);
      return stream(url, opts);
    });
    await settle();
    expect(get('.pf-inline-timestamp')).toBeNull();
    get('.pf-cite-jump').click();
    await settle();
    expect(open).toHaveBeenCalledWith({videoId: 'other', sourceVersion: 7, evidenceRevision: 3, startMs: 400});
    await ask('继续讲解', 'assistant-composer');
    const sent = stream.mock.calls.find(([, opts]) => opts.method === 'POST');
    expect(JSON.parse(sent[1].body)).toMatchObject({video_id: 'bound', source_version: 5, session_id: 'saved'});
  });

  it('clears restored content and links when the session has been revoked before clicking', async () => {
    const open = vi.fn();
    let revoked = false;
    mount(AssistantStudioView, {onOpenVideo: open}, async url => {
      if (url === '/api/v1/companion/sessions') return json({items: [item]});
      if (url === '/api/v1/companion/sessions/saved') return revoked ? missing() : json(detail);
      return json({items: []});
    });
    await settle();
    expect(document.body.textContent).toContain('旧回答');
    revoked = true;
    get('.pf-cite-jump').click();
    await settle();
    expect(open).not.toHaveBeenCalled();
    expect(document.body.textContent).not.toContain('旧回答');
    expect(get('.pf-cite-jump')).toBeNull();
    expect(get('[data-assistant-session="saved"]').disabled).toBe(true);
    expect(get('[role="alert"]').textContent).toContain('不可用');
  });

  it('does not open, rename, or auto-select a redacted session and retains its delete action', async () => {
    mount(AssistantStudioView, {}, async url => {
      if (url === '/api/v1/companion/sessions') return json({items: [{session_id: 'expired', source_available: false}]});
      return json({items: []});
    });
    await settle();
    expect(get('[data-assistant-session="expired"]').disabled).toBe(true);
    expect(get('[aria-label="重命名会话"]')).toBeNull();
    expect(get('[aria-label="删除此会话"]')).not.toBeNull();
    expect(get('[data-assistant-thread]')).toBeNull();
  });

  it('routes private transcript jumps to the identified media and disables unbound references', async () => {
    const open = vi.fn();
    const seek = vi.fn();
    const citations = [media, {id: 'unknown', text: '缺少来源', start_ms: 0}];
    mount(CompanionAssistant, {activeVideoId: 'bound', activeMediaId: 'private-1', onOpenVideo: open, onSeek: seek},
      async url => url.endsWith('/chat') ? json({session_id: 'saved', reply: '已查到', citations})
        : json({...item, messages: [{citations}]}));
    get('[data-companion-launcher]').click();
    await nextTick();
    await ask('我的回答哪里不足');
    const buttons = document.querySelectorAll('.pf-cite-jump');
    expect(buttons[1].disabled).toBe(true);
    buttons[0].click();
    await settle();
    expect(open).toHaveBeenCalledWith({mediaId: 'private-1', startMs: 20});
    expect(seek).not.toHaveBeenCalled();
  });
});
