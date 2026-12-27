<script>
import {CHUNK_SESSION_KEY,URL_IMPORTS_SESSION_KEY} from '../../lib/storage-keys.js';
export const CHUNK_SIZE_BYTES = 5 * 1024 * 1024;
export {CHUNK_SESSION_KEY,URL_IMPORTS_SESSION_KEY};
</script>

<script setup>
import {computed, ref, watch} from 'vue';
import Icon from '../../Icon.vue';
import {apiJson, readSessionJson, removeSessionKey, writeSessionJson} from '../shared/apiClient.js';

const props = defineProps({
  token: { type: String, default: '' },
  demoMode: { type: Boolean, default: false },
});

const emit = defineEmits(['imported']);

const STATUS_LABELS = {
  OPEN: '上传中',
  MERGING: '正在合并',
  EXPIRED: '已过期，请清理后重新上传',
  QUEUED: '排队中',
  RUNNING: '处理中',
  COMPLETED: '已完成',
  SUCCEEDED: '已完成',
  FAILED: '失败',
  CANCELLED: '已取消',
  ABORTED: '已中止',
};

const VISIBILITY_LABELS = {
  PRIVATE: '仅本人可见',
  PUBLIC: '已公开',
};

// ---------- 大文件 5MB 分片断点续传 ----------
const uploadSession = ref(null);
const uploadFile = ref(null);
const uploadBusy = ref(false);
const sendingParts = ref(false);
const cancelRequested = ref(false);
const uploadError = ref('');
const uploadMessage = ref('');

const uploadProgressPct = computed(() => {
  const s = uploadSession.value;
  if (!s || !s.total_chunks) return 0;
  return Math.min(100, Math.round(((s.received_count || 0) / s.total_chunks) * 100));
});

function statusLabel(status) {
  return STATUS_LABELS[String(status || '').toUpperCase()] || status || '处理中';
}

function visibilityLabel(visibility) {
  return VISIBILITY_LABELS[String(visibility || 'PRIVATE').toUpperCase()] || '仅本人可见';
}

function persistUploadSession(session) {
  uploadSession.value = session;
  if (props.demoMode || !props.token) return;
  if (session) writeSessionJson(CHUNK_SESSION_KEY, { upload_id: session.upload_id });
  else removeSessionKey(CHUNK_SESSION_KEY);
}

function onFileSelected(event) {
  uploadFile.value = event.target?.files?.[0] || null;
  uploadError.value = '';
  uploadMessage.value = '';
}

async function fileManifest(file, signal) {
  if (!globalThis.crypto?.subtle) throw new Error('需要 HTTPS 或 localhost 才能安全校验文件。');
  const digests = new Uint8Array(Math.ceil(file.size / CHUNK_SIZE_BYTES) * 32);
  for (let offset = 0, i = 0; offset < file.size; offset += CHUNK_SIZE_BYTES, i++) {
    signal.throwIfAborted();
    const part = await file.slice(offset, offset + CHUNK_SIZE_BYTES).arrayBuffer();
    digests.set(new Uint8Array(await crypto.subtle.digest('SHA-256', part)), i * 32);
  }
  const manifest = new Uint8Array(await crypto.subtle.digest('SHA-256', digests));
  return Array.from(manifest, n => n.toString(16).padStart(2, '0')).join('');
}

let lifetime;
async function startOrResumeChunkUpload() {
  if (uploadBusy.value) return;
  const {signal} = lifetime;
  uploadError.value = '';
  uploadMessage.value = '';
  const file = uploadFile.value;
  if (!file) {
    uploadError.value = '请先选择一个本地音视频文件（WAV / MP4）。';
    return;
  }
  if (!/\.(wav|mp4)$/i.test(file.name)) {
    uploadError.value = '请选择 WAV 或 MP4 文件。';
    return;
  }
  if (file.size < 1 || file.size > 32 * 1024 ** 2) {
    uploadError.value = '请选择非空且不超过 32 MiB 的文件。';
    return;
  }
  uploadBusy.value = true;
  try {
    let session = uploadSession.value;
    if (props.demoMode && !props.token) {
      const totalChunks = Math.max(1, Math.ceil(file.size / CHUNK_SIZE_BYTES));
      const received = Array.from({ length: totalChunks }, (_, i) => i);
      persistUploadSession({
        upload_id: `demo-upload-${Date.now()}`,
        filename: file.name,
        content_type: file.type || 'audio/wav',
        total_size: file.size,
        chunk_size: CHUNK_SIZE_BYTES,
        total_chunks: totalChunks,
        received_chunks: received,
        received_count: received.length,
        fence_token: totalChunks + 2,
        status: 'COMPLETED',
        demo: true,
      });
      uploadMessage.value = `体验模式模拟了 ${totalChunks} 个分片的上传流程，未上传或保存文件。`;
      return;
    }

    if (!props.token || props.demoMode) throw new Error('请先登录。');
    uploadMessage.value = '正在逐片校验文件内容…';
    const manifest = await fileManifest(file, signal);
    signal.throwIfAborted();
    uploadMessage.value = '';
    if (session?.status === 'OPEN') {
      session = await apiJson(`/uploads/sessions/${encodeURIComponent(session.upload_id)}`, { token: props.token, signal });
      signal.throwIfAborted();
      persistUploadSession(session);
      if (session.manifest_sha256 !== manifest || session.total_size !== file.size || session.chunk_size !== CHUNK_SIZE_BYTES) {
        throw new Error('文件内容与暂存分片不一致，或旧会话缺少校验信息。请重新选择原文件，或取消旧会话后重新上传。');
      }
      if (session.status === 'COMPLETED') {
        uploadMessage.value = '已找回上次完成的私有上传。';
        emit('imported', { kind: 'chunk', session });
        return;
      }
      if (session.status !== 'OPEN') throw new Error('上传会话状态已变化，请刷新查看。');
    } else {
      session = await apiJson('/uploads/sessions', {
        token: props.token, signal,
        method: 'POST',
        body: {
          manifest_sha256: manifest,
          filename: file.name,
          content_type: file.type || 'application/octet-stream',
          total_size: file.size,
          chunk_size: CHUNK_SIZE_BYTES,
        },
      });
      signal.throwIfAborted();
      persistUploadSession(session);
      if (session.manifest_sha256 !== manifest) throw new Error('服务端未确认文件摘要，请取消旧会话后重试。');
    }

    const receivedSet = new Set(session.received_chunks || []);
    const chunkSize = Number(session.chunk_size) || CHUNK_SIZE_BYTES;
    const totalChunks = Number(session.total_chunks) || 1;
    sendingParts.value = true;
    for (let index = 0; index < totalChunks; index += 1) {
      if (receivedSet.has(index)) continue;
      const slice = file.slice(index * chunkSize, Math.min(file.size, (index + 1) * chunkSize));
      const buffer = await slice.arrayBuffer();
      signal.throwIfAborted();
      if (cancelRequested.value) break;
      session = await apiJson(`/uploads/sessions/${encodeURIComponent(session.upload_id)}/chunks/${index}`, {
        token: props.token, signal,
        method: 'PUT',
        headers: { 'Content-Type': 'application/octet-stream' },
        body: buffer,
      });
      signal.throwIfAborted();
      persistUploadSession(session);
      if (cancelRequested.value) break;
    }
    sendingParts.value = false;
    if (cancelRequested.value) {
      await discardSession(session, signal);
      return;
    }

    const completed = await apiJson(`/uploads/sessions/${encodeURIComponent(session.upload_id)}/complete`, {
      token: props.token, signal,
      method: 'POST',
      body: { fence_token: session.fence_token },
    });
    signal.throwIfAborted();
    persistUploadSession(completed);
    if (completed.status !== 'COMPLETED' || completed.manifest_sha256 !== manifest || !completed.media_id) {
      throw new Error('服务端未确认私有媒体保存成功，请刷新后核对。');
    }
    uploadMessage.value = `大文件分片上传已完成并通过完整性校验（共 ${completed.total_chunks} 片）。`;
    emit('imported', { kind: 'chunk', session: completed });
  } catch (err) {
    if (signal.aborted) return;
    uploadMessage.value = '';
    uploadError.value = String(err?.message || err);
  } finally {
    if (!signal.aborted) {
      uploadBusy.value = sendingParts.value = cancelRequested.value = false;
    }
  }
}

async function discardSession(session, signal) {
  if (!props.demoMode && props.token && ['OPEN', 'EXPIRED'].includes(session.status)) {
    await apiJson(`/uploads/sessions/${encodeURIComponent(session.upload_id)}`, {
      token: props.token, signal, method: 'DELETE',
    });
  }
  signal.throwIfAborted();
  persistUploadSession(null);
  uploadMessage.value = session.status === 'OPEN' ? '已取消分片上传。' : '已清除本页记录。';
}

async function abortUpload() {
  const s = uploadSession.value;
  if (sendingParts.value) {
    cancelRequested.value = true;
    uploadMessage.value = '当前分片结束后将取消上传。';
    return;
  }
  if (!s || uploadBusy.value) return;
  const {signal} = lifetime;
  uploadBusy.value = true;
  uploadError.value = '';
  try {
    await discardSession(s, signal);
  } catch (err) {
    if (!signal.aborted) uploadError.value = String(err?.message || err);
  } finally {
    if (!signal.aborted) uploadBusy.value = false;
  }
}

// ---------- 私有学习链接导入（刷新恢复 + 重复复用提示） ----------
const importUrl = ref('');
const importTitle = ref('');
const importBusy = ref(false);
const importError = ref('');
const importNotice = ref('');
const imports = ref([]);

const importEnabled = ref(false);
const importConfirmed = ref(false);
const importAvailability = ref('');

function saveImportsToSession(list) {
  imports.value = list;
  if (!props.demoMode && props.token) {
    writeSessionJson(URL_IMPORTS_SESSION_KEY, list.slice(0, 20).map(item => ({ id: item.id })));
  }
}

async function refreshImports(signal) {
  try {
    const results = await apiJson('/imports/url', { token: props.token, signal });
    if (!signal.aborted && Array.isArray(results)) saveImportsToSession(results);
  } catch {
    if (!signal.aborted) importError.value = '导入历史加载失败。';
  }
}

async function fetchCapabilities(signal) {
  try {
    const capability = await apiJson('/imports/url/capabilities', { token: props.token, signal });
    if (signal.aborted) return;
    importEnabled.value = capability?.enabled === true;
    importAvailability.value = importEnabled.value ? '' : '当前服务未配置隔离抓取器，无法提交链接导入。';
  } catch {
    if (!signal.aborted) importAvailability.value = '无法确认导入服务是否可用，暂时无法提交。';
  }
}

function isApprovedCourseUrl(url) {
  try {
    const parsed = new URL(url);
    return parsed.protocol === 'https:' && !parsed.port && !parsed.username && !parsed.password
      && ['ocw.aca.ntu.edu.tw', 'ocw.mit.edu'].includes(parsed.hostname);
  } catch {
    return false;
  }
}

async function submitUrlImport() {
  if (!importEnabled.value || importBusy.value) return;
  const {signal} = lifetime;
  importError.value = '';
  importNotice.value = '';
  const url = importUrl.value.trim();
  if (!isApprovedCourseUrl(url)) {
    importError.value = '请使用 ocw.aca.ntu.edu.tw 或 ocw.mit.edu 的 HTTPS 课程链接。';
    return;
  }
  if (!props.demoMode && !importConfirmed.value) {
    importError.value = '请确认仅供个人学习及相关条款。';
    return;
  }
  importBusy.value = true;
  try {
    let result;
    if (props.demoMode && !props.token) {
      const normalized = url.replace(/[?#].*$/, '');
      const existing = imports.value.find(item => item.normalized_url === normalized && item.status !== 'CANCELLED');
      if (existing) {
        result = { ...existing, reused: true };
      } else {
        result = {
          id: `imp-demo-${Date.now()}`,
          source_url: url,
          normalized_url: normalized,
          title: importTitle.value.trim() || '私有学习链接导入任务',
          status: 'QUEUED',
          visibility: 'PRIVATE',
          reused: false,
          created_at: new Date().toISOString(),
        };
      }
    } else {
      result = await apiJson('/imports/url', {
        token: props.token, signal,
        method: 'POST',
        body: {
          private_study_confirmed: importConfirmed.value,
          url,
          title: importTitle.value.trim() || null,
        },
      });
    }
    signal.throwIfAborted();
    importConfirmed.value = false;
    const nextList = [result, ...imports.value.filter(item => item.id !== result.id)];
    saveImportsToSession(nextList);
    importNotice.value = props.demoMode
      ? '仅模拟私有导入，未提交或下载。'
      : result.reused
      ? '已复用同一链接的既有私有导入任务（自动去重，无需重复排队）。'
      : '私有学习链接导入任务已受理（仅本人学习可见，不会自动公开）。';
    importUrl.value = '';
    importTitle.value = '';
    emit('imported', { kind: 'url', item: result });
  } catch (err) {
    if (!signal.aborted) importError.value = String(err?.message || err);
  } finally {
    if (!signal.aborted) importBusy.value = false;
  }
}

async function cancelUrlImport(item) {
  const {signal} = lifetime;
  importError.value = '';
  try {
    let updated;
    if (props.demoMode && !props.token) {
      updated = { ...item, status: 'CANCELLED' };
    } else {
      updated = await apiJson(`/imports/url/${encodeURIComponent(item.id)}/cancel`, {
        token: props.token, signal,
        method: 'POST',
      });
    }
    signal.throwIfAborted();
    saveImportsToSession(imports.value.map(entry => (entry.id === item.id ? { ...entry, ...updated } : entry)));
  } catch (err) {
    if (!signal.aborted) importError.value = String(err?.message || err);
  }
}

watch([() => props.token, () => props.demoMode], async ([token, demo], _previous, onCleanup) => {
  const controller = new AbortController();
  lifetime = controller;
  const {signal} = controller;
  onCleanup(() => controller.abort());
  uploadSession.value = uploadFile.value = null;
  uploadError.value = uploadMessage.value = importUrl.value = importTitle.value = '';
  importError.value = importNotice.value = '';
  sendingParts.value = cancelRequested.value = false;
  uploadBusy.value = importBusy.value = importConfirmed.value = false;
  imports.value = [];
  importEnabled.value = demo && !token;
  importAvailability.value = demo ? '体验模式仅模拟导入，文件和链接均不会发送。' : '正在检查导入服务…';
  if (demo || !token) return;
  void fetchCapabilities(signal);
  void refreshImports(signal);
  const cachedUpload = readSessionJson(CHUNK_SESSION_KEY, null);
  if (!cachedUpload?.upload_id) return;
  uploadBusy.value = true;
  try {
    const fresh = await apiJson(`/uploads/sessions/${encodeURIComponent(cachedUpload.upload_id)}`, { token, signal });
    if (!signal.aborted) persistUploadSession(fresh);
  } catch (err) {
    if (!signal.aborted && err?.status === 404) persistUploadSession(null);
    else if (!signal.aborted) uploadError.value = '暂时无法恢复分片进度，请刷新后重试。';
  } finally {
    if (!signal.aborted) uploadBusy.value = false;
  }
}, { immediate: true });
</script>

<template>
  <section class="pf-import-stack" aria-label="分片上传与私有链接导入" data-upload-import-panel>
    <article class="pf-subcard">
      <div class="pf-subcard__head">
        <h4><Icon name="upload" :size="15" />私有媒体分片上传（最大 32 MiB）</h4>
        <span class="pf-badge pf-badge--neutral">私有存储 · 自动校验</span>
      </div>
      <p class="muted">仅保存到私有媒体库，不能用于发布课程。支持含音轨的 WAV 和 MP4，最长 60 分钟，转写限 40 分钟。24 小时内重新选择原文件，校验后续传。</p>
      <div class="pf-inline-actions">
        <label class="btn btn-sm upload-btn">
          <Icon name="file" :size="15" />{{ uploadFile ? uploadFile.name : '选择 WAV / MP4 文件' }}
          <input type="file" accept="audio/wav,video/mp4,.wav,.mp4" :disabled="uploadBusy" @change="onFileSelected" />
        </label>
        <button type="button" class="btn btn-primary btn-sm" :disabled="uploadBusy || !uploadFile || ['MERGING', 'EXPIRED'].includes(uploadSession?.status)" @click="startOrResumeChunkUpload">
          <Icon name="upload" :size="15" />{{ uploadSession?.status === 'OPEN' ? '继续断点上传' : '开始分片上传' }}
        </button>
        <button v-if="uploadSession" type="button" class="btn btn-ghost btn-sm" :disabled="(uploadBusy && !sendingParts) || cancelRequested" @click="abortUpload" data-abort-upload>
          {{ uploadSession.status === 'OPEN' ? '取消上传' : '清理记录' }}
        </button>
      </div>

      <div v-if="uploadSession" class="pf-upload-status" data-chunk-session>
        <div class="pf-upload-status__row">
          <strong>{{ uploadSession.filename }}</strong>
          <span class="pf-badge" :class="uploadSession.status === 'COMPLETED' ? 'pf-badge--ok' : 'pf-badge--brand'">
            {{ statusLabel(uploadSession.status) }}<span class="sr-only"> {{ uploadSession.status }}</span>
          </span>
          <span class="pf-tabular muted">已传 {{ uploadSession.received_count ?? 0 }} / {{ uploadSession.total_chunks }} 片（{{ uploadProgressPct }}%）</span>
        </div>
        <div class="pf-bar-track" aria-hidden="true">
          <span class="pf-bar-fill" :style="{ width: `${uploadProgressPct}%` }"></span>
        </div>
      </div>

      <p v-if="uploadMessage" class="pf-status-ok" role="status">{{ uploadMessage }}</p>
      <p v-if="uploadError" class="err-text" role="alert">{{ uploadError }}</p>
    </article>

    <article class="pf-subcard">
      <div class="pf-subcard__head">
        <h4><Icon name="link" :size="15" />私有学习链接导入（仅本人可见，不自动公开）</h4>
        <span class="pf-badge pf-badge--ok">私密学习空间</span>
      </div>
      <p class="muted">仅限 ocw.aca.ntu.edu.tw 和 ocw.mit.edu 的 HTTPS 链接。</p>
      <p v-if="importAvailability" class="muted" role="status">{{ importAvailability }}</p>

      <form v-if="importEnabled" class="pf-form-grid" @submit.prevent="submitUrlImport">
        <label class="field pf-form-grid__full">
          学习视频链接（HTTPS）
          <input v-model="importUrl" type="url" @input="importConfirmed = false" placeholder="https://ocw.mit.edu/courses/..." data-import-url-input />
        </label>
        <label class="field">
          自定义标题（可选）
          <input v-model="importTitle" placeholder="例如：分布式共识第 6 讲" data-import-title-input />
        </label>
        <label v-if="!demoMode" class="pf-form-grid__full">
          <input v-model="importConfirmed" type="checkbox" data-import-confirm />
          我确认仅供个人学习，不公开、不分享，已了解平台条款可能禁止下载。
        </label>
        <div class="pf-inline-actions pf-align-end">
          <button type="submit" class="btn btn-primary btn-sm" :disabled="importBusy || (!demoMode && !importConfirmed)" data-submit-url-import>
            <Icon name="plus" :size="15" />提交私有导入
          </button>
        </div>
      </form>

      <p v-if="importNotice" class="pf-status-ok" role="status" data-import-notice>{{ importNotice }}</p>
      <p v-if="importError" class="err-text" role="alert">{{ importError }}</p>

      <ul v-if="imports.length" class="pf-import-list" data-import-list>
        <li v-for="item in imports" :key="item.id" class="pf-import-item" :data-import-id="item.id">
          <div class="pf-import-item__main">
            <div class="pf-import-item__top">
              <strong>{{ item.title || item.source_url }}</strong>
              <span class="pf-badge" :class="`pf-badge--status-${String(item.status || '').toLowerCase()}`">{{ statusLabel(item.status) }}</span>
              <span class="pf-badge pf-badge--neutral">{{ visibilityLabel(item.visibility) }}</span>
              <span v-if="item.reused" class="pf-badge pf-badge--accent" data-import-reused>已复用既有任务</span>
            </div>
            <small class="muted pf-break-all">{{ item.normalized_url || item.source_url }}</small>
          </div>
          <button
            v-if="['QUEUED', 'RUNNING'].includes(item.status)"
            type="button"
            class="btn btn-ghost btn-sm"
            @click="cancelUrlImport(item)"
          >
            取消
          </button>
        </li>
      </ul>
    </article>

    <details class="pf-tech-details">
      <summary><Icon name="info" :size="14" />查看技术详情</summary>
      <div class="pf-tech-details__body">
        <p class="muted">分片接口：<code>/api/v1/uploads/sessions</code>（5 MiB 分片、SHA-256 摘要与版本校验）· 导入接口：<code>/api/v1/imports/url</code></p>
        <p v-if="uploadSession" class="muted pf-tabular">当前上传会话：<code>{{ uploadSession.upload_id }}</code> · 序号 #{{ uploadSession.fence_token }}</p>
      </div>
    </details>
  </section>
</template>
