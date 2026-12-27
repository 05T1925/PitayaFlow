import {afterEach, expect, test, vi} from 'vitest';
import {createApp, nextTick} from 'vue';
import EvidenceDiagnostics from '../workbench/EvidenceDiagnostics.vue';

let app;
function mount(demoMode = false) {
  const segments = [{segment_id: 's', source_type: 'NARRATION', text: '本章介绍索引。'}];
  app = createApp(EvidenceDiagnostics, {segments, demoMode, token: 'test'});
  app.mount(document.body.appendChild(document.createElement('div')));
}

afterEach(() => {
  app.unmount();
  document.body.replaceChildren();
  vi.unstubAllGlobals();
});

async function submit() {
  const input = document.querySelector('textarea');
  input.value = '所有查询都会加速。';
  input.dispatchEvent(new Event('input'));
  document.querySelector('[data-run-verify]').click();
  await nextTick();
  await vi.waitFor(() => expect(document.querySelector('[data-run-verify]').disabled).toBe(false));
}

test('switches verification mode and renders the returned stage and rationale as plain text', async () => {
  const fetchMock = vi.fn(async (_, options) => {
    const {mode, claims} = JSON.parse(options.body);
    const hybrid = mode === 'HYBRID';
    return new Response(JSON.stringify({
      verifier_mode: hybrid ? 'HYBRID_SEMANTIC_VERIFIED' : 'DETERMINISTIC_ONLY',
      verdicts: claims.map(({claim_id}) => ({
        claim_id, status: 'INSUFFICIENT', verifier_stage: hybrid ? 'L2' : 'L1',
        l2_rationale: hybrid ? '<b>缺少依据</b>' : null,
      })),
    }));
  });
  vi.stubGlobal('fetch', fetchMock);
  mount();
  await submit();
  expect(JSON.parse(fetchMock.mock.calls[0][1].body).mode).toBe('DETERMINISTIC_ONLY');
  expect(document.body.textContent).toContain('L1 规则');
  document.querySelector('[value="HYBRID"]').click();
  await submit();
  expect(JSON.parse(fetchMock.mock.calls[1][1].body).mode).toBe('HYBRID');
  expect(JSON.parse(fetchMock.mock.calls[1][1].body).segments[0].source_type).toBe('ASR');
  expect(document.body.textContent).toContain('L1+L2 语义核验已生效');
  expect(document.body.textContent).toContain('L2 语义');
  expect(document.body.textContent).toContain('<b>缺少依据</b>');
  expect(document.querySelector('.pf-verdict-card b')).toBeNull();
});

test('shows the server fallback reason even when hybrid was selected', async () => {
  vi.stubGlobal('fetch', vi.fn(async () => new Response(JSON.stringify({
    verifier_mode: 'HYBRID_FALLBACK_DETERMINISTIC', fallback_reason: 'HYBRID_DISABLED',
  }))));
  mount();
  document.querySelector('[value="HYBRID"]').click();
  await submit();
  expect(document.body.textContent).toContain('混合核验已回退至确定性规则');
  expect(document.body.textContent).toContain('服务端未开启混合核验');
});

test('demo verification and routing stay local even with hybrid selected', async () => {
  const network = vi.fn();
  vi.stubGlobal('fetch', network);
  mount(true);
  document.querySelector('[value="HYBRID"]').click();
  await submit();
  document.querySelector('[data-run-route]').click();
  await nextTick();
  expect(document.querySelector('.pf-evidence-summary').textContent).toContain('本地模拟');
  expect(document.body.textContent).not.toContain('语义核验已生效');
  expect(network).not.toHaveBeenCalled();
});
