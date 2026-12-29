<script setup>
import {computed, ref} from 'vue';
import {apiJson} from '../shared/apiClient.js';

const props = defineProps({
  video: {type: Object, required: true},
  token: {type: String, default: ''},
  demoMode: {type: Boolean, default: false},
});
const emit = defineEmits(['imported']);
const origin = ref('AUTHOR_FILE');
const lang = ref('zh-Hans');
const customLang = ref('');
const text = ref('');
const fileName = ref('');
const busy = ref(false);
const error = ref('');
const result = ref(null);
const notice = ref('');
const input = ref(null);
const origins = [
  ['AUTHOR_FILE', '作者字幕文件'], ['COMMUNITY_SUB', '社区字幕'],
  ['PUBLISHER_ASR', '出版方机转'], ['LOCAL_ASR', '本地离线识别'],
];
const validLang = value => /^[A-Za-z]{2,8}(?:-[A-Za-z0-9]{1,8})*$/.test(String(value || ''));
const selectedLang = computed(() => lang.value === 'custom' ? customLang.value.trim() : lang.value);
const cueCount = computed(() => {
  const body = text.value.replace(/^\uFEFF?\s*WEBVTT[^\n]*(?:\n|$)/i, '');
  return body.split(/\r?\n\s*\r?\n/).filter(block => /\d{2}:\d{2}[:.]\d{2,3}\s+-->\s+/.test(block)).length;
});
const byteCount = computed(() => { try { return new TextEncoder().encode(text.value).length; } catch { return text.value.length; } });
const isDraft = computed(() => String(props.video?.status || '').toUpperCase() === 'DRAFT');
const readonlyReason = computed(() => props.demoMode ? '体验模式仅展示导入流程，不会发起写请求。' : (!isDraft.value ? '已发布稿件只读，不能替换字幕。' : ''));

function readFile(file) {
  if (!file) return;
  fileName.value = file.name || '';
  if (!/\.vtt$/i.test(file.name || '')) { error.value = '只支持 .vtt WebVTT 文件。'; return; }
  const reader = new FileReader();
  reader.onload = () => { text.value = String(reader.result || ''); error.value = ''; result.value = null; };
  reader.onerror = () => { error.value = '字幕文件读取失败，请重试。'; };
  reader.readAsText(file, 'UTF-8');
}
function onDrop(event) { event.preventDefault(); readFile(event.dataTransfer?.files?.[0]); }
function validate() {
  if (!isDraft.value || props.demoMode) return readonlyReason.value;
  if (!text.value.trim()) return '请先选择或粘贴 WebVTT 文本。';
  if (!/^\uFEFF?\s*WEBVTT(?:\s|$)/i.test(text.value)) return '字幕必须包含 WEBVTT 头部。';
  if (byteCount.value > 2 * 1024 * 1024) return '字幕文件超过 2 MiB 限制。';
  if (!validLang(selectedLang.value)) return '语言标签不是有效的 BCP-47 格式。';
  if (cueCount.value < 1) return '没有检测到有效字幕 cue。';
  return '';
}
async function submit() {
  error.value = ''; result.value = null; notice.value = '';
  const invalid = validate();
  if (invalid) { error.value = invalid; return; }
  busy.value = true;
  try {
    const response = await apiJson(`/videos/${encodeURIComponent(props.video.video_id)}/captions/import`, {
      token: props.token, method: 'POST',
      body: {sourceVersion: Number(props.video.source_version) || 1, origin: origin.value, lang: selectedLang.value, format: 'vtt', content: text.value},
    });
    result.value = {imported: Number(response?.imported) || 0, replaced: Number(response?.replaced) || 0, split: Number(response?.split) || 0, rejected: Number(response?.rejected) || 0};
    notice.value = '字幕导入完成。';
    emit('imported', {...result.value, video_id: props.video.video_id, source_version: props.video.source_version});
  } catch (cause) {
    error.value = String(cause?.message || cause);
  } finally { busy.value = false; }
}
</script>

<template>
  <section class="pf-caption-import panel panel-compact" data-caption-import-panel>
    <div class="pf-subcard__head"><h4>导入字幕</h4><span class="muted">WebVTT · 最大 2 MiB</span></div>
    <p v-if="readonlyReason" class="message alert-info" role="status">{{ readonlyReason }}</p>
    <template v-else>
      <div class="pf-caption-import__grid">
        <label>字幕来源<select v-model="origin" aria-label="字幕来源"><option v-for="item in origins" :key="item[0]" :value="item[0]">{{ item[1] }}</option></select></label>
        <label>语言<select v-model="lang" aria-label="字幕语言"><option value="zh-Hans">zh-Hans</option><option value="en">en</option><option value="ja">ja</option><option value="custom">自定义 BCP-47</option></select></label>
        <label v-if="lang === 'custom'">自定义语言<input v-model="customLang" placeholder="如 ko 或 zh-Hant" aria-label="自定义语言" /></label>
      </div>
      <div class="pf-caption-import__drop" @dragover.prevent @drop="onDrop">
        <input ref="input" type="file" accept=".vtt,text/vtt" hidden @change="readFile($event.target.files?.[0])" />
        <button type="button" class="btn btn-ghost btn-sm" @click="input?.click()">选择 .vtt 文件</button><span class="muted">或拖拽到这里</span><small v-if="fileName">{{ fileName }}</small>
      </div>
      <textarea v-model="text" rows="8" class="pf-input" aria-label="WebVTT 文本" placeholder="也可以直接粘贴 WEBVTT 文本"></textarea>
      <div class="pf-caption-import__meta muted">{{ byteCount.toLocaleString() }} / 2,097,152 字节 · 预计 {{ cueCount }} 条 cue</div>
      <p v-if="error" class="message alert-error" role="alert">{{ error }}</p><p v-if="notice" class="message alert-success" role="status">{{ notice }}</p>
      <div class="pf-inline-actions"><button type="button" class="btn btn-primary btn-sm" :disabled="busy" @click="submit">{{ busy ? '导入中…' : '提交字幕' }}</button><span v-if="result" class="pf-tabular">导入 {{ result.imported }} · 替换 {{ result.replaced }} · 拆分 {{ result.split }} · 拒绝 {{ result.rejected }}</span></div>
    </template>
  </section>
</template>
