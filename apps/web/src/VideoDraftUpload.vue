<script setup>
import {computed, onBeforeUnmount, ref, watch} from 'vue';
import Icon from './Icon.vue';
import {apiJson, readSessionJson, removeSessionKey, writeSessionJson} from './features/shared/apiClient.js';
import {CHUNK_SIZE_BYTES, DEFAULT_UPLOAD_LIMITS, fileManifest, transferChunks, uploadLimits} from './lib/chunk-upload.js';

const props = defineProps({
  token: {type: String, required: true},
  open: Boolean,
  replaceTarget: {type: Object, default: null},
});
const emit = defineEmits(['uploaded']);
const sessionKey = 'pf_public_draft_upload';
const limits = ref(DEFAULT_UPLOAD_LIMITS);
const channel = ref('');
const channels = ref([]);
const file = ref(null);
const picker = ref(null);
const preview = ref('');
const title = ref('');
const rights = ref(false);
const busy = ref(false);
const progress = ref('');
const warning = ref('');
const error = ref('');
const pending = ref(null);
const maxBytes = computed(() => Math.max(limits.value.direct_bytes, limits.value.chunked_bytes));
const isMp3 = name => /\.mp3$/i.test(name);
const audio = computed(() => isMp3(file.value?.name));
const supported = name => isMp3(name) || /\.mp4$/i.test(name);
const large = computed(() => file.value?.size > limits.value.direct_bytes);
const valid = computed(() => !busy.value && rights.value && title.value.trim() && file.value?.size > 0
  && file.value.size <= maxBytes.value && supported(file.value.name));
const lifetime = new AbortController();
const {signal} = lifetime;
const options = () => ({token: props.token, signal});
function resetFile() {
  if (preview.value) URL.revokeObjectURL(preview.value);
  preview.value = '';
  rights.value = false;
  file.value = null;
}
onBeforeUnmount(() => { lifetime.abort(); resetFile(); });
function choose(event) {
  resetFile();
  error.value = '';
  const next = event.target.files?.[0];
  if (!next) return;
  if (!next.size || !supported(next.name) || next.size > maxBytes.value) {
    error.value = '请选用不超过 ' + maxBytes.value / 1024 ** 2 + ' MiB 的非空 MP4 视频或 MP3 音频。';
    return;
  }
  file.value = next;
  if (typeof URL.createObjectURL === 'function') preview.value = URL.createObjectURL(next);
}

watch(() => props.open, async active => {
  if (!active || busy.value) return;
  busy.value = true;
  warning.value = '';
  const cached = readSessionJson(sessionKey);
  try {
    const [caps, topics] = await Promise.allSettled([
      uploadLimits(props.token, signal), apiJson('/community/channels', options()),
    ]);
    if (signal.aborted) return;
    if (caps.status === 'fulfilled') limits.value = caps.value;
    else warning.value = '暂时无法读取上传配置，显示默认上限，实际以服务端校验为准。';
    if (topics.status === 'fulfilled') channels.value = topics.value.items || [];
    else warning.value += '分区暂不可用，可以先保存草稿。';
    if (!cached?.upload_id) return;
    const session = await apiJson('/uploads/sessions/' + encodeURIComponent(cached.upload_id), options());
    if (!session.public_title || !['OPEN', 'MERGING', 'COMPLETED'].includes(session.status)) {
      removeSessionKey(sessionKey);
      pending.value = null;
      return;
    }
    if (session.status === 'COMPLETED' && session.video_id) {
      removeSessionKey(sessionKey);
      pending.value = null;
      emit('uploaded', {id: session.video_id, message: '已找回上次上传的作品，请核对当前发布状态。'});
      return;
    }
    pending.value = session;
    title.value = session.public_title;
  } catch (failure) {
    if (failure.status === 404) removeSessionKey(sessionKey);
    else if (!signal.aborted) error.value = '暂时无法恢复投稿进度，请重新打开投稿面板。';
  } finally {
    busy.value = false;
  }
}, {immediate: true});

function remember(session) {
  pending.value = session;
  writeSessionJson(sessionKey, {upload_id: session.upload_id});
  progress.value = '已上传 ' + (session.received_count || 0) + ' / ' + session.total_chunks + ' 片';
}

async function discard() {
  const session = pending.value;
  if (!session || busy.value) return;
  busy.value = true;
  try {
    if (session.status === 'OPEN') {
      await apiJson('/uploads/sessions/' + encodeURIComponent(session.upload_id), {...options(), method: 'DELETE'});
    }
    removeSessionKey(sessionKey);
    pending.value = null;
    progress.value = error.value = '';
  } catch (failure) {
    error.value = failure.message;
  } finally { busy.value = false; }
}

async function uploadChunks(source) {
  progress.value = '正在校验文件…';
  const manifest = await fileManifest(source, signal);
  signal.throwIfAborted();
  let session = pending.value;
  if (session) {
    session = await apiJson('/uploads/sessions/' + encodeURIComponent(session.upload_id), options());
  } else {
    session = await apiJson('/uploads/sessions/public-video', {...options(), method: 'POST', body: {
      filename: source.name, content_type: isMp3(source.name) ? 'audio/mpeg' : 'video/mp4', total_size: source.size,
      chunk_size: CHUNK_SIZE_BYTES, manifest_sha256: manifest, title: title.value.trim(), rightsConfirmed: true,
    }});
  }
  if (session.manifest_sha256 !== manifest || session.public_title !== title.value.trim()
      || isMp3(session.filename) !== isMp3(source.name)
      || session.total_size !== source.size || session.chunk_size !== CHUNK_SIZE_BYTES) {
    throw new Error('文件或标题与上次投稿不一致。请重新选择原文件或取消旧会话。');
  }
  if (session.status === 'COMPLETED' && session.video_id) return session.video_id;
  remember(session);
  if (session.status === 'OPEN') {
    session = await transferChunks({token: props.token, signal, file: source, session,
      onProgress: remember, cancelled: () => false});
  } else if (session.status !== 'MERGING') {
    throw new Error('会话已失效，请清除记录后重新上传。');
  }
  progress.value = '正在合并分片并检查作品…';
  const result = await apiJson('/uploads/sessions/' + encodeURIComponent(session.upload_id) + '/public-video',
    {...options(), method: 'POST', body: {fence_token: session.fence_token}});
  if (result.status !== 'COMPLETED' || result.manifest_sha256 !== manifest || !result.video_id) {
    throw new Error('未收到草稿确认，请刷新后核对。');
  }
  return result.video_id;
}

async function submit(replace) {
  if (!valid.value || (replace && (large.value || !props.replaceTarget || pending.value))) return;
  busy.value = true;
  error.value = '';
  try {
    let id;
    const source = file.value;
    if (large.value || pending.value) {
      id = await uploadChunks(source);
      pending.value = null;
      removeSessionKey(sessionKey);
    } else {
      progress.value = '正在上传并检查作品…';
      const form = new FormData();
      form.append('file', source);
      form.append('title', title.value.trim());
      form.append('rightsConfirmed', 'true');
      if (replace) form.append('expectedVersion', String(props.replaceTarget.source_version));
      const path = replace ? '/videos/' + encodeURIComponent(props.replaceTarget.video_id) + '/revisions' : '/videos';
      const created = await apiJson(path, {...options(), method: 'POST', body: form});
      id = created.video_id;
    }
    signal.throwIfAborted();
    let message = replace ? '新版本已保存为草稿，原版本已停止公开。' : '已保存草稿，仅你可见。检查原片后即可发布。';
    if (channel.value) {
      try {
        await apiJson('/community/videos/' + encodeURIComponent(id) + '/channel', {
          ...options(), method: 'PUT', body: {channelSlug: channel.value},
        });
      } catch {
        message += '分区未能确认，请在创作中心核对。';
      }
    }
    signal.throwIfAborted();
    resetFile();
    picker.value.value = title.value = channel.value = '';
    emit('uploaded', {id, message});
  } catch (failure) {
    if (!signal.aborted) error.value = failure.message;
  } finally {
    busy.value = false;
    progress.value = '';
  }
}
</script>

<template>
  <form id="vl-upload" class="vl-upload draft" aria-label="公开作品投稿" @submit.prevent="submit(false)">
    <div class="draft-media">
      <audio v-if="preview && audio" :src="preview" controls preload="metadata" aria-label="本地音频试听"></audio>
      <video v-else-if="preview" :src="preview" controls playsinline preload="metadata" aria-label="本地原片预览"></video>
      <div v-else class="draft-placeholder"><Icon name="upload" :size="28" /><strong>选择视频或音频</strong>
        <span>MP4 / MP3 · 最长 {{ limits.duration_ms / 60000 }} 分钟 · 最大 {{ maxBytes / 1024 ** 2 }} MiB</span>
      </div>
      <input ref="picker" type="file" aria-label="选择 MP4 视频或 MP3 音频" accept="video/mp4,.mp4,audio/mpeg,.mp3" :disabled="busy" @change="choose">
      <small v-if="file">{{ file.name }} · {{ (file.size / 1024 ** 2).toFixed(2) }} MiB · {{ large ? '分片续传' : '直接上传' }}</small>
    </div>
    <div class="draft-fields">
      <strong>上传作品 <small>保存后仅你可见</small></strong>
      <label>作品标题<input v-model="title" :disabled="busy || !!pending" placeholder="这次想分享什么？" maxlength="120" required></label>
      <label v-if="channels.length">投稿分区<select v-model="channel" :disabled="busy">
        <option value="">暂不指定</option><option v-for="topic in channels" :key="topic.slug" :value="topic.slug">{{ topic.name }}</option>
      </select></label>
      <label class="consent-line"><input v-model="rights" :disabled="busy" type="checkbox">
        <span>我拥有作品发布权，已确认不含私人面试录音、个人材料或未经授权的内容。</span></label>
      <small v-if="audio">音频将按原文件公开。请先检查录音内容、内嵌封面和作者标签。不会自动转写。</small>
      <small v-else>支持独立 MP3、原声或无声 MP4。默认不转写，也不会发送画面给识别服务。</small>
      <p v-if="warning" class="muted">{{ warning }}</p>
      <p v-if="error" class="message bad" role="alert">{{ error }}</p>
      <p v-if="progress" role="status">{{ progress }}</p>
      <p v-if="pending">已保存 {{ pending.received_count }} / {{ pending.total_chunks }} 片。24 小时内重新选择同一原片即可续传。</p>
      <div class="draft-actions">
        <button class="btn btn-primary" :disabled="!valid" type="submit">{{ pending ? '继续投稿' : '上传为草稿' }}</button>
        <button v-if="pending" class="btn btn-ghost" :disabled="busy" type="button" @click="discard">{{ pending.status === 'OPEN' ? '取消本次投稿' : '清除本页记录' }}</button>
        <button v-else-if="replaceTarget && !large" class="btn btn-ghost" :disabled="!valid" type="button" @click="submit(true)">替换当前作品源</button>
      </div>
      <small v-if="replaceTarget">替换仅支持 {{ limits.direct_bytes / 1024 ** 2 }} MiB 以内，原版本将立即停止公开。</small>
    </div>
  </form>
</template>

<style scoped>
.draft { display: grid; grid-template-columns: minmax(0, 1fr) minmax(0, 1.15fr); gap: var(--sp-6); padding: var(--sp-5); background: var(--surface-1); }
.draft-media, .draft-fields, .draft-fields label:not(.consent-line) { display: grid; gap: var(--sp-3); min-width: 0; align-content: start; overflow-wrap: anywhere; }
audio { width: 100%; min-width: 0; }
.draft-placeholder, video { width: 100%; aspect-ratio: 16 / 9; border-radius: var(--radius-12); }
.draft-placeholder { display: grid; place-items: center; align-content: center; gap: var(--sp-2); color: var(--text-muted); background: var(--surface-2); border: 1px dashed var(--border-strong); text-align: center; }
.draft-fields > strong { font-size: var(--fs-18); color: var(--text-strong); }
.draft small, .draft-placeholder span { font-size: var(--fs-13); font-weight: normal; color: var(--text-muted); }
.draft input:not([type=checkbox]), .draft select { width: 100%; min-width: 0; }
.draft-actions { display: flex; flex-wrap: wrap; gap: var(--sp-2); }
@media (max-width: 760px) { .draft { grid-template-columns: minmax(0, 1fr); gap: var(--sp-4); padding: var(--sp-3); } }
</style>
