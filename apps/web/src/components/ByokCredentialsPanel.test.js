import {afterEach, describe, expect, test, vi} from 'vitest';
import {createApp, h, nextTick} from 'vue';
import SettingsDrawer from './SettingsDrawer.vue';
import {DEFAULTS} from '../lib/prefs.js';

let app;

async function settle() {
  for (let i = 0; i < 8; i += 1) {
    await nextTick();
    await Promise.resolve();
  }
}

afterEach(() => {
  app?.unmount();
  app = null;
  vi.restoreAllMocks();
});

describe('SettingsDrawer BYOK Credentials Panel', () => {
  test('shows BYOK tab only when signed in (non-demo), saves encrypted key without echoing plaintext, and supports revoke', async () => {
    const calls = [];
    let active = false;
    vi.stubGlobal('fetch', vi.fn(async (url, init = {}) => {
      const method = (init.method || 'GET').toUpperCase();
      calls.push({url, method, body: init.body ? JSON.parse(init.body) : null, auth: init.headers?.get?.('Authorization')});
      if (url === '/api/v1/credentials' && method === 'GET') {
        return new Response(JSON.stringify({
          encryption_enabled: true,
          items: [
            active
              ? {
                  slot_scope: 'LLM_PRIMARY',
                  configured: true,
                  status: 'ACTIVE',
                  provider_id: 'deepseek-official',
                  model_name: 'deepseek-flash',
                  key_fingerprint: 'sk-••••9988',
                  key_version: 1,
                }
              : {slot_scope: 'LLM_PRIMARY', configured: false, status: 'UNCONFIGURED'},
            {slot_scope: 'LLM_AUXILIARY', configured: false, status: 'UNCONFIGURED'},
            {slot_scope: 'EMBEDDING', runtime_wired: false, configured: true, status: 'ACTIVE'},
            {slot_scope: 'ASR', runtime_wired: false, configured: false, status: 'UNCONFIGURED'},
          ],
        }), {status: 200, headers: {'Content-Type': 'application/json'}});
      }
      if (url === '/api/v1/credentials/LLM_PRIMARY' && method === 'PUT') {
        active = true;
        return new Response(JSON.stringify({
          slot_scope: 'LLM_PRIMARY',
          configured: true,
          status: 'ACTIVE',
          provider_id: 'deepseek-official',
          model_name: 'deepseek-flash',
          key_fingerprint: 'sk-••••9988',
          key_version: 1,
        }), {status: 200, headers: {'Content-Type': 'application/json'}});
      }
      if (url === '/api/v1/credentials/LLM_PRIMARY' && method === 'DELETE') {
        active = false;
        return new Response(JSON.stringify({slot_scope: 'LLM_PRIMARY', configured: false, status: 'REVOKED'}), {
          status: 200,
          headers: {'Content-Type': 'application/json'},
        });
      }
      return new Response('{}', {status: 404});
    }));

    document.body.innerHTML = '<div id="root"></div>';
    app = createApp({
      setup() {
        return () => h(SettingsDrawer, {
          open: true,
          prefs: {...DEFAULTS},
          reviewedCount: 0,
          token: 'test-user-bearer-token-32-chars-minimum',
          demoMode: false,
        });
      },
    });
    app.mount('#root');
    await settle();

    const tabs = [...document.querySelectorAll('[role="tab"]')];
    expect(tabs.map(t => t.textContent.trim())).toContain('模型凭据');

    tabs.find(t => t.textContent.includes('模型凭据')).click();
    await settle();

    const primaryCard = document.querySelector('[data-byok-scope="LLM_PRIMARY"]');
    expect(primaryCard).not.toBeNull();
    expect(primaryCard.textContent).toContain('仅支持 DeepSeek 官方');
    for (const scope of ['EMBEDDING', 'ASR']) {
      const card = document.querySelector(`[data-byok-scope="${scope}"]`);
      expect(card.textContent).toContain('暂未接入运行时');
      expect(card.textContent).not.toContain('已配置');
      expect(card.querySelector('button').disabled).toBe(true);
    }
    primaryCard.querySelector('button').click();
    await settle();

    const pwdInput = primaryCard.querySelector('input[type="password"]');
    expect(primaryCard.querySelector('input[type="url"], input[type="text"]')).toBeNull();
    pwdInput.value = 'sk-secret-user-key-9988';
    pwdInput.dispatchEvent(new Event('input', {bubbles: true}));
    await settle();

    primaryCard.querySelector('form').dispatchEvent(new Event('submit', {bubbles: true, cancelable: true}));
    await settle();

    // Plaintext must never appear in rendered DOM after save; only masked fingerprint shows.
    expect(document.body.textContent).not.toContain('sk-secret-user-key-9988');
    expect(document.body.textContent).toContain('sk-••••9988');
    expect(calls.find(c => c.method === 'PUT').body).toMatchObject({provider_id: 'deepseek-official', base_url: null});

    const refreshedCard = document.querySelector('[data-byok-scope="LLM_PRIMARY"]');
    const revokeBtn = [...refreshedCard.querySelectorAll('button')].find(b => b.textContent.includes('撤销并清除'));
    expect(revokeBtn).not.toBeUndefined();
    revokeBtn.click();
    await settle();

    expect(document.body.textContent).toContain('确认撤销');
    expect(calls.some(c => c.method === 'DELETE')).toBe(false);
    [...refreshedCard.querySelectorAll('button')].find(b => b.textContent.includes('确认撤销')).click();
    await settle();

    expect(calls.some(c => c.method === 'DELETE' && c.url === '/api/v1/credentials/LLM_PRIMARY')).toBe(true);
    expect(document.querySelector('[data-byok-scope="LLM_PRIMARY"]').textContent).toContain('未配置');
  });

});
