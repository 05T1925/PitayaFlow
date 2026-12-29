import {afterEach, beforeEach, expect, test, vi} from 'vitest';
import {createApp, nextTick} from 'vue';
import {createHash, webcrypto} from 'node:crypto';
import UploadAndImportPanel, {CHUNK_SESSION_KEY, CHUNK_SIZE_BYTES} from '../workbench/UploadAndImportPanel.vue';

let app;

beforeEach(() => {
  sessionStorage.clear();
  vi.stubGlobal('crypto', webcrypto);
  document.body.innerHTML = '<div id="root"></div>';
});

afterEach(() => {
  app?.unmount();
  sessionStorage.clear();
  vi.unstubAllGlobals();
});

const digest = bytes => createHash('sha256').update(bytes).digest();
const ok = data => ({ ok:true, status:200, json:async () => data });

function selectAndUpload(size) {
  const input = document.querySelector('input[type=file]');
  const file = {
    name:'lecture.mp4', type:'video/mp4', size,
    slice:(from, to) => ({arrayBuffer:async () => new Uint8Array(Math.min(size, to) - from).buffer}),
  };
  Object.defineProperty(input, 'files', {value:[file]});
  input.dispatchEvent(new Event('change'));
  return nextTick().then(() => document.querySelector('button.btn-primary').click());
}

test('a matching two-part manifest skips only the acknowledged part and recovers a lost completion receipt', async () => {
  const manifest = createHash('sha256')
    .update(digest(new Uint8Array(CHUNK_SIZE_BYTES))).update(digest(new Uint8Array(4))).digest('hex');
  const session = {
    upload_id:'active', filename:'lecture.mp4', status:'OPEN', total_size:CHUNK_SIZE_BYTES + 4,
    chunk_size:CHUNK_SIZE_BYTES, received_chunks:[0], total_chunks:2, manifest_sha256:manifest,
  };
  sessionStorage.setItem(CHUNK_SESSION_KEY, JSON.stringify({upload_id:'active'}));
  const writes = [];
  const imported = vi.fn();
  vi.stubGlobal('fetch', vi.fn(async (path, options) => {
    if (path.endsWith('/uploads/capabilities')) return ok({direct_bytes:33554432,chunked_bytes:167772160,duration_ms:7200000,private_asr_ms:2400000,course_asr_ms:7200000,private_formats:['MP4'],public_formats:['MP4']});
    if (path.endsWith('/imports/url/capabilities')) return ok({enabled:false});
    if (path.endsWith('/imports/url')) return ok([]);
    if (path.endsWith('/active') && options.method === 'GET') return ok({...session});
    writes.push(path);
    if (path.endsWith('/chunks/1')) {
      expect(options.body.byteLength).toBe(4);
      return ok({...session, fence_token:3, received_chunks:[0,1]});
    }
    if (path.endsWith('/complete')) {
      session.status = 'COMPLETED';
      session.media_id = 'm-1';
      throw new Error('receipt lost');
    }
    throw new Error('unexpected upload');
  }));
  app = createApp(UploadAndImportPanel, {token:'user', onImported:imported});
  app.mount('#root');
  await vi.waitFor(() => expect(document.querySelector('[data-chunk-session]')).not.toBeNull());
  await selectAndUpload(session.total_size);
  await vi.waitFor(() => expect(document.body.textContent).toContain('receipt lost'));
  document.querySelector('button.btn-primary').click();
  await vi.waitFor(() => expect(imported).toHaveBeenCalledOnce());
  expect(writes).toEqual(['/api/v1/uploads/sessions/active/chunks/1', '/api/v1/uploads/sessions/active/complete']);
  expect(imported.mock.calls[0][0].session.media_id).toBe('m-1');
});

test('cancellation during final PUT waits for acknowledgement and never requests completion', async () => {
  const pending = Promise.withResolvers();
  let partStarted = false;
  const writes = [];
  const session = {upload_id:'cancel', filename:'lecture.mp4', status:'OPEN', total_chunks:1};
  vi.stubGlobal('fetch', vi.fn(async (path, options) => {
    if (path.endsWith('/uploads/capabilities')) return ok({direct_bytes:33554432,chunked_bytes:167772160,duration_ms:7200000,private_asr_ms:2400000,course_asr_ms:7200000,private_formats:['MP4'],public_formats:['MP4']});
    if (path.endsWith('/imports/url/capabilities')) return ok({enabled:false});
    if (path.endsWith('/imports/url')) return ok([]);
    writes.push(options.method);
    if (path.endsWith('/sessions')) {
      session.manifest_sha256 = JSON.parse(options.body).manifest_sha256;
      return ok(session);
    }
    if (options.method === 'PUT') {
      partStarted = true;
      return pending.promise;
    }
    if (options.method === 'DELETE') return ok({status:'ABORTED'});
    throw new Error('unexpected upload');
  }));
  app = createApp(UploadAndImportPanel, {token:'user'});
  app.mount('#root');
  await selectAndUpload(4);
  await vi.waitFor(() => expect(partStarted).toBe(true));
  document.querySelector('[data-abort-upload]').click();
  pending.resolve(ok({...session, received_chunks:[0], fence_token:2}));
  await vi.waitFor(() => expect(document.body.textContent).toContain('已取消分片上传'));
  expect(writes).toEqual(['POST', 'PUT', 'DELETE']);
  expect(sessionStorage.getItem(CHUNK_SESSION_KEY)).toBeNull();
});
