import {describe, it, expect, vi, afterEach} from 'vitest';
import {createApp, defineComponent, h, nextTick, reactive} from 'vue';
import {readWorkbenchSource} from '../workbench/workbenchSource.js';
import MediaPlayer from '../../MediaPlayer.vue';

afterEach(() => {
  vi.restoreAllMocks();
  document.body.innerHTML = '';
});

describe('S7-01 UI hardening regressions', () => {
  it('readWorkbenchSource normalizes structured q16/q17 covered_points objects instead of [object Object]', async () => {
    vi.stubGlobal('fetch', vi.fn(async url => {
      if (String(url).includes('/transcript')) {
        return {ok: true, status: 200, json: async () => ({revision: 1, segments: [{id: 's1', start_ms: 1000, end_ms: 5000, text: 'Redis 集群命中率 92%', role: 'ME'}]})};
      }
      if (String(url).endsWith('/review')) {
        return {ok: true, status: 200, json: async () => ([{task_id: 'job-1', status: 'SUCCEEDED', stale: false, source_revision: 1}])};
      }
      return {
        ok: true,
        status: 200,
        json: async () => ({
          task_id: 'job-1',
          status: 'SUCCEEDED',
          stale: false,
          report: {
            source_revision: 1,
            questions: [{
              id: 'q1',
              status: 'answered',
              question_refs: [{segment_id: 's0', start_ms: 0, end_ms: 900, text: '缓存怎么设计的？'}],
              answer_refs: [{segment_id: 's1', start_ms: 1000, end_ms: 5000, text: 'Redis 集群命中率 92%'}],
              covered_points: [{summary: '说明了热点缓存命中率', segment_id: 's1', quote: 'Redis 集群命中率 92%'}],
              quality_diagnosis: {ai_label: 'AI_SUGGESTION', question_intent: '核对缓存机制', relevance_flag: 'ON_TOPIC', diagnostic_tier: 'SOLID', technical_risks: [], star_gaps: []},
              gaps: [],
              advice: '补充淘汰策略',
            }],
          },
        }),
      };
    }));

    const loaded = await readWorkbenchSource({id: 'media-1', kind: 'MEDIA'}, 'tok-1');
    expect(loaded.questions).toHaveLength(1);
    const point = loaded.questions[0].covered_points[0];
    expect(point.summary).toBe('说明了热点缓存命中率');
    expect(point.segment_id).toBe('s1');
    expect(point.start_ms).toBe(1000);
    expect(String(point.summary)).not.toContain('[object Object]');
    expect(loaded.questions[0].quality_diagnosis?.ai_label).toBe('AI_SUGGESTION');
  });

  it('MediaPlayer resets failed error state when src changes', async () => {
    const host = document.createElement('div');
    document.body.appendChild(host);
    const props = reactive({src: '/api/v1/media/m1/play', kind: 'WAV'});
    const Wrapper = defineComponent({
      setup() {
        return () => h(MediaPlayer, {src: props.src, kind: props.kind});
      },
    });
    const app = createApp(Wrapper);
    app.mount(host);
    try {
      const audio = host.querySelector('audio');
      audio.dispatchEvent(new Event('error'));
      await nextTick();
      expect(host.querySelector('.player-error')).not.toBeNull();
      props.src = '/api/v1/media/m2/play';
      await nextTick();
      expect(host.querySelector('.player-error')).toBeNull();
    } finally {
      app.unmount();
    }
  });
});
