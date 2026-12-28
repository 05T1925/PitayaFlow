import {afterEach, beforeEach, describe, expect, test, vi} from 'vitest';
import {createApp, nextTick} from 'vue';
import GapCourseLinksPanel from './GapCourseLinksPanel.vue';

let app;
const props = {mediaId: 'media-a', questionId: 'q-2', questionText: '热 Key 实时探测', gaps: ['缺少本地缓存一致性失效策略']};

async function settle() {
  for (let i = 0; i < 8; i += 1) await nextTick();
  await new Promise(resolve => setTimeout(resolve, 0));
}

function mount(extra = {}) {
  document.body.innerHTML = '<div id="root"></div>';
  app = createApp(GapCourseLinksPanel, {...props, ...extra});
  return app.mount('#root');
}

beforeEach(() => { vi.stubGlobal('fetch', vi.fn()); });
afterEach(() => { app?.unmount(); app = null; vi.restoreAllMocks(); vi.unstubAllGlobals(); });

describe('GapCourseLinksPanel', () => {
  test('demo mode matches local synthetic courses and never requests or writes', async () => {
    mount({demoMode: true});
    document.querySelector('button').click();
    await settle();
    await vi.waitFor(() => expect(document.querySelectorAll('.gap-course-links__item').length).toBeGreaterThan(0));
    expect(document.querySelectorAll('.gap-course-links__item').length).toBeGreaterThan(0);
    expect(document.body.textContent).toContain('体验模式');
    expect(fetch).not.toHaveBeenCalled();
    expect(document.querySelector('.btn-primary').disabled).toBe(true);
  });

  test('real mode posts private query and saves linkage with the interview owner fields', async () => {
    const calls = [];
    vi.stubGlobal('fetch', vi.fn(async (url, options = {}) => {
      calls.push({url, options});
      if (String(url).endsWith('/gap-course-links')) {
        return {ok: true, status: 200, json: async () => ({items: [{video_id: 'v-1', video_title: '课程', source_version: 2, segment_id: 7, start_ms: 1000, end_ms: 3000, snippet: '讲解', matched_terms: ['缓存'], source_type: 'NARRATION'}]})};
      }
      return {ok: true, status: 201, json: async () => ({card_id: 'c-1'})};
    }));
    mount({demoMode: false, isReal: true, token: 'token'});
    document.querySelector('button').click();
    await settle();
    document.querySelector('.btn-primary').click();
    await settle();
    const save = calls.find(call => String(call.url).endsWith('/learning-cards'));
    const body = JSON.parse(save.options.body);
    expect(body.source_kind).toBe('INTERVIEW_GAP');
    expect(body.interview_media_id).toBe('media-a');
    expect(body.interview_question_id).toBe('q-2');
    expect(body.interview_gap_text).toContain('本地缓存');
    expect(body.note).toContain('\n课程摘录：');
    expect(body.note).not.toContain('\\n');

    // Clicking the expanded button refreshes instead of silently no-oping
    const linkCallsBefore = calls.filter(call => String(call.url).endsWith('/gap-course-links')).length;
    document.querySelector('button').click();
    await settle();
    const linkCallsAfter = calls.filter(call => String(call.url).endsWith('/gap-course-links')).length;
    expect(linkCallsAfter).toBe(linkCallsBefore + 1);
  });
});
