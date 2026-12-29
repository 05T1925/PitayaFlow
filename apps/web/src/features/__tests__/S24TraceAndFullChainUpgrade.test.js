import {afterEach, beforeEach, describe, expect, it, vi} from 'vitest';
import {createApp, nextTick} from 'vue';
import TraceStudioView from '../trace/TraceStudioView.vue';
import GlobalSearchBox from '../../components/GlobalSearchBox.vue';
import CreatorSpaceView from '../community/CreatorSpaceView.vue';
import {clearLiveDemoTraces, DEMO_BASELINE_TRACES, recordLiveDemoTrace} from '../trace/liveDemoTraces.js';
import {DEMO_LONG_VIDEOS} from '../demo/demoData.js';

let app = null;

async function settle(ticks = 8) {
  for (let i = 0; i < ticks; i += 1) {
    await Promise.resolve();
    await nextTick();
  }
  await new Promise(resolve => setTimeout(resolve, 0));
}

function mount(Component, props = {}) {
  document.body.innerHTML = '<div id="s24-root"></div>';
  app = createApp(Component, props);
  app.mount('#s24-root');
  return document.getElementById('s24-root');
}

beforeEach(() => {
  sessionStorage.clear();
  localStorage.clear();
  clearLiveDemoTraces();
});

afterEach(() => {
  app?.unmount();
  app = null;
  vi.restoreAllMocks();
  vi.unstubAllGlobals();
  clearLiveDemoTraces();
  document.body.innerHTML = '';
});

describe('S24 Trace Studio 2.0 & full-chain experience upgrade', () => {
  it('provides 8 distinct multi-scenario traces with non-zero varied metrics, full context breakdown, and consistent stage sums', () => {
    expect(DEMO_BASELINE_TRACES).toHaveLength(8);
    const durations = new Set(DEMO_BASELINE_TRACES.map(t => t.total_ms));
    expect(durations.size).toBeGreaterThanOrEqual(7);
    expect(DEMO_BASELINE_TRACES.some(t => t.status === 'BLOCKED')).toBe(true);
    expect(DEMO_BASELINE_TRACES.some(t => t.status === 'FAILED')).toBe(true);

    for (const run of DEMO_BASELINE_TRACES) {
      const ctx = run.detail.context_breakdown;
      expect(ctx.segments.length).toBeGreaterThanOrEqual(2);
      const sumBytes = ctx.segments.reduce((s, seg) => s + seg.bytes, 0);
      expect(sumBytes).toBe(ctx.estimated_total_bytes);

      const stages = Object.values(run.detail.stage_breakdown || {}).filter(v => Number.isFinite(v));
      const stageSum = stages.reduce((a, b) => a + b, 0);
      expect(stageSum).toBe(run.total_ms);
    }
  });

  it('renders unified-axis 30-day P50/P95 chart (P50 < P95), rich A/B comparison table, and live-captured session traces', async () => {
    const live = recordLiveDemoTrace({
      scenario: 'VIDEO_QA',
      intent: 'COURSE_QA',
      title: '测试实时链路',
      elapsedMs: 128,
      promptBytes: 96,
      evidenceBytes: 1840,
      citationCount: 2,
    });

    const root = mount(TraceStudioView, { demoMode: true, token: '' });
    await settle();

    // Live-captured trace appears first alongside 8 baselines
    const runCards = root.querySelectorAll('[data-trace-run]');
    expect(runCards).toHaveLength(9);
    expect(runCards[0].getAttribute('data-trace-run')).toBe(live.attempt_id);
    expect(runCards[0].textContent).toContain('实时采集');

    // Context donut must have real populated segments, never empty
    expect(root.querySelectorAll('[data-context-donut] [data-donut-segment]').length).toBeGreaterThanOrEqual(3);
    expect(root.querySelector('[data-context-donut]').textContent).not.toContain('暂无上下文分布记录');

    // 30-day chart uses shared axis: P50 bar height is strictly lower than P95 bar height on every day
    const dayCols = [...root.querySelectorAll('.pf-trace-analytics__day')];
    expect(dayCols).toHaveLength(30);
    for (const day of dayCols) {
      const p50H = parseFloat(day.querySelector('.is-p50').style.height);
      const p95H = parseFloat(day.querySelector('.is-p95').style.height);
      expect(p50H).toBeLessThan(p95H);
    }

    // Blocked filter shows the security-blocked trace rather than an empty list
    root.querySelector('[data-trace-filter-blocked]').click();
    await settle();
    expect(root.querySelectorAll('[data-trace-run]').length).toBeGreaterThanOrEqual(1);
    root.querySelector('[data-trace-filters] button').click();
    await settle();

    // A/B compare defaults to two distinct traces with non-zero delta and full comparison table
    root.querySelector('[data-trace-view="compare"]').click();
    await settle();
    const cmpText = root.querySelector('[data-trace-compare-result]').textContent;
    expect(cmpText).not.toContain('性能相近');
    expect(root.querySelector('[data-trace-compare-table]')).not.toBeNull();
  });

  it('indexes full-length videos and interview sessions in GlobalSearchBox demo mode', async () => {
    const root = mount(GlobalSearchBox, { demoMode: true, token: '' });
    await settle();

    const input = root.querySelector('[data-global-search-input]');
    input.dispatchEvent(new Event('focus'));
    input.value = 'PostgreSQL';
    input.dispatchEvent(new Event('input', { bubbles: true }));
    await new Promise(resolve => setTimeout(resolve, 260));
    await settle();

    const dropdown = root.querySelector('[data-global-search-dropdown]');
    expect(dropdown).not.toBeNull();
    expect(dropdown.textContent).toContain('PostgreSQL');
    expect(dropdown.textContent).toContain('完整演讲');
  });

  it('resolves full-length creator uploads in CreatorSpaceView demo mode', async () => {
    const longSample = DEMO_LONG_VIDEOS.find(v => v.owner_id);
    expect(longSample).toBeTruthy();

    const root = mount(CreatorSpaceView, {
      userId: longSample.owner_id,
      demoMode: true,
      token: '',
    });
    await settle();

    expect(root.textContent).toContain(longSample.author_name);
    expect(root.textContent).toContain(longSample.title);
    expect(root.textContent).not.toContain('该创作者暂未发布公开作品');
  });
});
