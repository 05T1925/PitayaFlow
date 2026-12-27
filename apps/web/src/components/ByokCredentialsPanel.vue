<script setup>
import {onMounted, ref, watch} from 'vue';
import {httpError} from '../lib/http-error.js';
import {notifyUnauthorized} from '../lib/apiClient.js';

const props = defineProps({
  token: {type: String, default: ''},
});

const SLOT_META = {
  LLM_PRIMARY: {
    title: '主推理模型（复盘与视频问答）',
    hint: '仅支持 DeepSeek 官方密钥。复盘与视频问答使用服务端固定的 live 适配器和模型。',
    defaultProvider: 'deepseek-official',
  },
  LLM_AUXILIARY: {
    title: '辅助模型（创作者评论值守）',
    hint: '用于评论自动起草和手动重拟。未配置时优先使用本人的主推理密钥。',
    defaultProvider: 'openai-compatible',
    defaultModel: 'deepseek-flash',
    urlPlaceholder: 'https://api.deepseek.com/v1',
  },
  EMBEDDING: {
    title: '语义向量模型（混合召回）',
    hint: '课程语义检索使用服务端配置。',
  },
  ASR: {
    title: '语音转写服务（ASR）',
    hint: '面试与课程转写使用服务端配置。',
  },
};

const loading = ref(false);
const savingScope = ref('');
const encryptionEnabled = ref(true);
const items = ref([]);
const editingScope = ref('');
const formProvider = ref('');
const formBaseUrl = ref('');
const formModel = ref('');
const formApiKey = ref('');
const errorText = ref('');
const statusText = ref('');
const revokeConfirmation = ref('');

async function fetchJson(path, options = {}) {
  const headers = new Headers(options.headers || {});
  if (props.token) headers.set('Authorization', `Bearer ${props.token}`);
  const response = await fetch(`/api/v1${path}`, {...options, headers, cache: 'no-store'});
  if (response.status === 401) notifyUnauthorized();
  if (!response.ok) throw await httpError(response);
  return response.status === 204 ? null : response.json();
}

async function load() {
  if (!props.token) return;
  loading.value = true;
  errorText.value = '';
  try {
    const data = await fetchJson('/credentials');
    encryptionEnabled.value = data?.encryption_enabled !== false;
    items.value = Array.isArray(data?.items) ? data.items : [];
  } catch (err) {
    errorText.value = String(err?.message || err);
  } finally {
    loading.value = false;
  }
}

function isWired(item) {
  return item.runtime_wired !== false && ['LLM_PRIMARY', 'LLM_AUXILIARY'].includes(item.slot_scope);
}

function openEditor(item) {
  if (!isWired(item)) return;
  const meta = SLOT_META[item.slot_scope] || {};
  editingScope.value = item.slot_scope;
  formProvider.value = item.provider_id || meta.defaultProvider || 'openai-compatible';
  formBaseUrl.value = item.base_url || '';
  formModel.value = item.model_name || meta.defaultModel || '';
  formApiKey.value = '';
  errorText.value = '';
  statusText.value = '';
}

function cancelEditor() {
  editingScope.value = '';
  formApiKey.value = '';
}

function requestRevoke(scope) {
  revokeConfirmation.value = scope;
}

function cancelRevoke() {
  revokeConfirmation.value = '';
}

async function saveCredential(scope) {
  const primary = scope === 'LLM_PRIMARY';
  if (!formApiKey.value.trim()) {
    errorText.value = '请输入新的 API Key（仅加密写入，永不回显明文）';
    return;
  }
  savingScope.value = scope;
  errorText.value = '';
  statusText.value = '';
  try {
    const saved = await fetchJson(`/credentials/${encodeURIComponent(scope)}`, {
      method: 'PUT',
      headers: {'Content-Type': 'application/json'},
      body: JSON.stringify({
        provider_id: primary ? SLOT_META.LLM_PRIMARY.defaultProvider : formProvider.value.trim(),
        base_url: primary ? null : formBaseUrl.value.trim() || null,
        model_name: primary ? null : formModel.value.trim() || null,
        api_key: formApiKey.value.trim(),
      }),
    });
    // Immediately clear plaintext input from component state.
    formApiKey.value = '';
    editingScope.value = '';
    statusText.value = `已加密保存 ${scope}（指纹 ${saved?.key_fingerprint || '••••'}，版本 v${saved?.key_version || 1}）`;
    await load();
  } catch (err) {
    errorText.value = String(err?.message || err);
  } finally {
    savingScope.value = '';
  }
}

async function revokeCredential(scope) {
  revokeConfirmation.value = '';
  savingScope.value = scope;
  errorText.value = '';
  statusText.value = '';
  try {
    await fetchJson(`/credentials/${encodeURIComponent(scope)}`, {method: 'DELETE'});
    statusText.value = `已撤销并清除 ${scope} 的密文凭据。`;
    if (editingScope.value === scope) cancelEditor();
    await load();
  } catch (err) {
    errorText.value = String(err?.message || err);
  } finally {
    savingScope.value = '';
  }
}

onMounted(load);
watch(() => props.token, next => { if (next) load(); });
</script>

<template>
  <section class="settings-panel byok-panel">
    <h3>模型凭据（BYOK）</h3>
    <p class="settings-hint">
      为当前账号配置个人模型密钥。密钥在服务端使用 AES-256-GCM 绑定账号范围加密存储，接口只写不回显明文，仅在本人任务执行时内存解密注入。
    </p>

    <p v-if="!encryptionEnabled" class="byok-banner byok-warn" role="status">
      当前服务端未配置 BYOK 加密主密钥（<code>PF_BYOK_MASTER_KEY</code>），暂不可保存新密钥；系统仍可使用服务端默认配置。
    </p>
    <p v-if="errorText" class="byok-banner byok-error" role="alert">{{ errorText }}</p>
    <p v-if="statusText" class="byok-banner byok-ok" role="status">{{ statusText }}</p>
    <p v-if="loading" class="settings-hint">正在读取凭据状态…</p>

    <div v-else class="byok-list">
      <article v-for="item in items" :key="item.slot_scope" class="byok-card" :data-byok-scope="item.slot_scope">
        <div class="byok-card-head">
          <div>
            <strong>{{ SLOT_META[item.slot_scope]?.title || item.slot_scope }}</strong>
            <p class="byok-card-hint">{{ SLOT_META[item.slot_scope]?.hint }}</p>
          </div>
          <span v-if="!isWired(item)" class="byok-badge">暂未接入运行时</span>
          <span v-else-if="item.status === 'ROTATION_REQUIRED'" class="byok-badge">旧密钥需重新录入</span>
          <span v-else class="byok-badge" :class="item.configured ? 'is-active' : 'is-empty'">
            {{ item.configured ? '已配置' : '未配置' }}
          </span>
        </div>

        <dl v-if="isWired(item) && item.configured" class="byok-meta">
          <div><dt>脱敏指纹</dt><dd class="pf-tabular">{{ item.key_fingerprint }}</dd></div>
          <div><dt>服务商 / 模型</dt><dd>{{ item.provider_id }}<span v-if="item.model_name"> · {{ item.model_name }}</span></dd></div>
          <div v-if="item.base_url"><dt>接口地址</dt><dd>{{ item.base_url }}</dd></div>
        </dl>

        <div class="byok-actions">
          <button
            type="button"
            class="byok-btn"
            :disabled="!isWired(item) || !encryptionEnabled || !!savingScope"
            @click="openEditor(item)"
          >
            {{ isWired(item) && item.configured ? '轮换密钥' : '配置密钥' }}
          </button>
          <button
            v-if="item.configured || item.status === 'ROTATION_REQUIRED' || item.status === 'ACTIVE'"
            type="button"
            class="byok-btn byok-btn-danger"
            :disabled="savingScope === item.slot_scope"
            @click="requestRevoke(item.slot_scope)"
          >
            撤销并清除
          </button>
          <div v-if="revokeConfirmation === item.slot_scope" class="byok-revoke-confirm" role="group" aria-label="确认撤销凭据">
            <span>确定撤销并清除当前密钥？</span>
            <button type="button" class="byok-btn byok-btn-danger" :disabled="savingScope === item.slot_scope" @click="revokeCredential(item.slot_scope)">确认撤销</button>
            <button type="button" class="byok-btn" :disabled="Boolean(savingScope)" @click="cancelRevoke">取消</button>
          </div>
        </div>

        <form v-if="isWired(item) && editingScope === item.slot_scope" class="byok-form" @submit.prevent="saveCredential(item.slot_scope)">
          <label v-if="item.slot_scope === 'LLM_AUXILIARY'" class="byok-field">
            <span>服务商标识</span>
            <input v-model="formProvider" type="text" required autocomplete="off" />
          </label>
          <label v-if="item.slot_scope === 'LLM_AUXILIARY'" class="byok-field">
            <span>接口地址（HTTPS）</span>
            <input v-model="formBaseUrl" type="url" :required="formProvider.trim() !== 'deepseek-official'" :placeholder="SLOT_META[item.slot_scope]?.urlPlaceholder" autocomplete="off" />
          </label>
          <label v-if="item.slot_scope === 'LLM_AUXILIARY'" class="byok-field">
            <span>模型名（可选）</span>
            <input v-model="formModel" type="text" autocomplete="off" />
          </label>
          <label class="byok-field">
            <span>API Key（仅密文保存，保存后清空）</span>
            <input v-model="formApiKey" type="password" required autocomplete="new-password" placeholder="粘贴你的 API Key" />
          </label>
          <div class="byok-form-actions">
            <button type="button" class="byok-btn" @click="cancelEditor">取消</button>
            <button type="submit" class="byok-btn byok-btn-primary" :disabled="savingScope === item.slot_scope">
              {{ savingScope === item.slot_scope ? '加密保存中…' : '加密保存' }}
            </button>
          </div>
        </form>
      </article>
    </div>
  </section>
</template>

<style scoped>
.byok-list { display: grid; gap: 12px; margin-top: 12px; }
.byok-card { border: 1px solid var(--border-1); border-radius: 12px; padding: 12px; background: var(--surface-2); display: grid; gap: 10px; }
.byok-card-head { display: flex; justify-content: space-between; align-items: flex-start; gap: 8px; }
.byok-card-hint { margin: 4px 0 0; font-size: 12px; color: var(--text-muted); }
.byok-badge { font-size: 11px; padding: 2px 8px; border-radius: 999px; white-space: nowrap; border: 1px solid var(--border-1); }
.byok-badge.is-active { background: var(--brand-50); color: var(--brand-600); border-color: var(--brand-500); }
.byok-meta { display: grid; gap: 4px; margin: 0; font-size: 12px; }
.byok-meta div { display: flex; justify-content: space-between; gap: 8px; }
.byok-meta dt { color: var(--text-muted); }
.byok-meta dd { margin: 0; font-weight: 500; word-break: break-all; }
.byok-actions, .byok-form-actions { display: flex; gap: 8px; flex-wrap: wrap; }
.byok-revoke-confirm { display: flex; gap: 8px; align-items: center; flex-wrap: wrap; padding: 8px; border: 1px solid var(--danger-200); background: var(--danger-100); color: var(--danger-700); border-radius: 8px; font-size: 12px; }
.byok-form { display: grid; gap: 8px; padding-top: 8px; border-top: 1px dashed var(--border-1); }
.byok-field { display: grid; gap: 4px; font-size: 12px; }
.byok-field input { padding: 7px 10px; border-radius: 8px; border: 1px solid var(--border-1); background: var(--input-bg); color: var(--text-body); }
.byok-btn { padding: 6px 12px; border-radius: 8px; border: 1px solid var(--border-1); background: var(--surface-1); color: var(--text-body); cursor: pointer; font-size: 12px; }
.byok-btn-primary { background: var(--brand-500); color: var(--text-on-brand); border-color: var(--brand-500); }
.byok-btn-danger { color: var(--danger-700); border-color: var(--danger-600); }
.byok-banner { font-size: 12px; padding: 8px 10px; border-radius: 8px; margin: 8px 0; border: 1px solid var(--border-1); }
.byok-error { color: var(--danger-700); border-color: var(--danger-600); }
.byok-ok { color: var(--brand-600); border-color: var(--brand-500); }
</style>
