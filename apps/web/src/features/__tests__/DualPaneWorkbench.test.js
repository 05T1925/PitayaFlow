import {afterEach, beforeEach, describe, expect, test, vi} from 'vitest';
import {createApp, nextTick} from 'vue';
import {DEMO_VIDEOS} from '../demo/demoData.js';
import DualPaneWorkbench from '../workbench/DualPaneWorkbench.vue';
import {CHUNK_SESSION_KEY, URL_IMPORTS_SESSION_KEY} from '../workbench/UploadAndImportPanel.vue';
import {createHash, webcrypto} from 'node:crypto';
import {readFileSync} from 'node:fs';
import {resolve} from 'node:path';

let app;

function jsonResponse(body, status = 200) {
  return {
    ok: status >= 200 && status < 300,
    status,
    json: async () => structuredClone(body),
    text: async () => JSON.stringify(body),
  };
}

async function settle() {
  for (let i = 0; i < 12; i += 1) {
    await Promise.resolve();
    await nextTick();
  }
  await new Promise(resolve => setTimeout(resolve, 0));
}

function mountWorkbench(props = {}) {
  document.body.innerHTML = '<div id="wb-root"></div>';
  app = createApp(DualPaneWorkbench, { demoMode: true, token: '', ...props });
  app.mount('#wb-root');
}

beforeEach(() => {
  sessionStorage.clear();
  HTMLElement.prototype.scrollTo = vi.fn();
  vi.spyOn(HTMLMediaElement.prototype, 'pause').mockImplementation(() => {});
  vi.spyOn(HTMLMediaElement.prototype, 'play').mockResolvedValue();
});

afterEach(() => {
  app?.unmount();
  app = null;
  delete HTMLElement.prototype.scrollTo;
  vi.restoreAllMocks();
  vi.unstubAllGlobals();
});

describe('DualPaneWorkbench', () => {
  test('MP3 keeps the public playback and discussion URLs, with no video-only actions or frame requests', async () => {
    const fetchMock = vi.fn(async url => jsonResponse(url.includes('segments?') || url.includes('/learning-cards') ? [] : {items: []}));
    vi.stubGlobal('fetch', fetchMock);
    mountWorkbench({demoMode: false, strictReal: true, token: 'viewer', playerReady: true,
      selectedVideo: {video_id: 'sound', media_kind: 'MP3', title: '乡野录音', source_version: 3, duration_ms: 90_000, resume_ms: 4100}});
    await settle();
    const audio = document.querySelector('audio');
    expect(audio.getAttribute('src')).toBe('/api/v1/videos/sound/play?sourceVersion=3');
    expect(document.querySelector('video')).toBeNull();
    expect(document.querySelector('[data-public-audio]').textContent).toContain('乡野录音');
    expect(document.querySelector('[data-workbench-snapshot]')).toBeNull();
    expect(document.querySelector('[aria-label="画中画"]')).toBeNull();
    expect(document.querySelector('[data-workbench-tab="keyframes"]')).toBeNull();
    expect(document.querySelector('[data-study-fusion-tab]')).toBeNull();
    expect(document.querySelector('[data-workbench-tab="danmu"]')).not.toBeNull();
    audio.dispatchEvent(new Event('loadedmetadata'));
    expect(audio.currentTime).toBe(4.1);
    document.querySelector('[data-public-audio] button').click();
    expect(audio.play).toHaveBeenCalled();
    const urls = fetchMock.mock.calls.map(([url]) => url);
    expect(urls.some(url => url.includes('/videos/sound/comments'))).toBe(true);
    expect(urls.some(url => url.includes('/media/') || url.includes('/context') || url.includes('/keyframes'))).toBe(false);
  });

  test('the independent keyboard recording is not a synthetic movie or private interview', async () => {
    const sample = DEMO_VIDEOS.find(item => item.video_id === 'demo-video-model-f');
    expect(sample?.media_kind).toBe('MP3');
    mountWorkbench({selectedVideo: {...sample, resume_ms: 3000}});
    await settle();
    const audio = document.querySelector('[data-workbench-player] audio');
    expect(audio.getAttribute('src')).toBe(sample.playback_url);
    audio.dispatchEvent(new Event('loadedmetadata'));
    expect(audio.currentTime).toBe(3);
    expect(document.querySelector('[data-public-audio]')).not.toBeNull();
    expect(document.querySelector('[data-jump-comments]')).not.toBeNull();
    expect(document.querySelector('[data-workbench-tab="keyframes"]')).toBeNull();
    expect(document.querySelector('video')).toBeNull();
  });

  test('S6 card and interview navigation events remain wired through the parent views', () => {
    const workbench = readFileSync(resolve(import.meta.dirname, '../workbench/DualPaneWorkbench.vue'), 'utf8');
    const learning = readFileSync(resolve(import.meta.dirname, '../../VideoLearning.vue'), 'utf8');
    const appSource = readFileSync(resolve(import.meta.dirname, '../../App.vue'), 'utf8');
    expect(workbench).toContain('@card-created="onGapCardCreated(q.id)"');
    expect(workbench).toContain('@open-interview="openInterviewFromCard"');
    expect(learning).toContain('@open-interview="emit(\'open-interview\', $event)"');
    expect(appSource).toContain('@open-interview="openInterviewFromLearningCard"');
  });
  test('course notes refresh the visible card queue and allow review and source playback', async () => {
    const cards = [];
    const segment = {segment_id: 7, start_ms: 4500, end_ms: 5000, source_type: 'NARRATION', text: '课程片段'};
    const reviews = [];
    vi.stubGlobal('fetch', vi.fn(async (url, options = {}) => {
      if (url.includes('/videos/v/segments')) return jsonResponse([segment]);
      if (url.endsWith('/videos/v/course-notes')) return jsonResponse({
        exists: true, source_version: 3, notes_id: 'note', chapters: [{
          chapter_no: 1, start_ms: 0, end_ms: 30000,
          key_points: [{text: '要点摘录', citations: [{...segment, unit_id: 'u7'}]}], self_test: [], mistakes: [],
        }],
      });
      if (url.endsWith('/learning-cards') && options.method === 'POST') {
        const data = JSON.parse(options.body);
        cards.push({card_id: 'c', ...segment, video_id: data.videoId, source_version: data.sourceVersion,
          note: data.note, source_kind: data.source_kind, source_status: 'AVAILABLE', is_due: true});
        return jsonResponse(cards[0], 201);
      }
      if (url.endsWith('/learning-cards')) return jsonResponse(cards);
      if (url.endsWith('/learning-cards/c/source')) return jsonResponse(cards[0]);
      if (url.endsWith('/learning-cards/c/review')) {
        reviews.push(JSON.parse(options.body));
        Object.assign(cards[0], {mastery_level: 1, review_count: 1, is_due: false});
        return jsonResponse(cards[0]);
      }
      return jsonResponse({});
    }));
    mountWorkbench({demoMode: false, strictReal: true, token: 'tok', selectedVideo: {video_id: 'v', source_version: 3, duration_ms: 30000}});
    await settle();
    document.querySelector('.cn-card-btn').click();
    await settle();
    const article = document.querySelector('.learning-cards article');
    expect(article?.textContent).toContain('要点摘录');
    expect(article.textContent).toContain('课程笔记');
    const cardButton = label => [...article.querySelectorAll('button')].find(b => b.textContent.trim() === label);
    cardButton('回到来源').click();
    await settle();
    expect(document.querySelector('video').currentTime).toBe(4.5);
    cardButton('记住了').click();
    await settle();
    expect(reviews).toEqual([{verdict: 'GOOD'}]);
    expect(article.textContent).toContain('已复习 1 次');
  });

  test('clicking a report timestamp jumps playback, highlights the matching chapter, and scrolls only the track container', async () => {
    const scrollIntoViewSpy = vi.fn();
    HTMLElement.prototype.scrollIntoView = scrollIntoViewSpy;
    mountWorkbench();
    await settle();

    // Jump to Q3 at the real MP3 boundary 41_067ms (00:41)
    const jumpBtn = document.querySelector('[data-report-jump="q-3"]');
    expect(jumpBtn).not.toBeNull();
    jumpBtn.click();
    await settle();

    expect(document.querySelector('[data-workbench-time]').textContent).toBe('00:41');
    const activeChapter = document.querySelector('[data-chapter-id="q-3"]');
    expect(activeChapter.classList.contains('is-active')).toBe(true);
    expect(HTMLElement.prototype.scrollTo).toHaveBeenCalled();
    expect(scrollIntoViewSpy).not.toHaveBeenCalled();
    delete HTMLElement.prototype.scrollIntoView;
  });

  test('evidence tab renders three core metrics, conflict badges, and calls verify/route APIs', async () => {
    const fetchMock = vi.fn(async (url, options = {}) => {
      const path = String(url);
      if (path.endsWith('/api/v1/evidence/verify') && options.method === 'POST') {
        return jsonResponse({
          citation_match_rate: 1.0,
          claim_binding_rate: 1.0,
          claim_evidence_support_rate: 0.5,
          supported_count: 1,
          contradicted_count: 1,
          insufficient_count: 0,
          verdicts: [
            { claim_id: 'claim-live-1', status: 'CONTRADICTED', reason_code: 'NUMERIC_MISMATCH', boundary: 'COMPLETE_SENTENCE', timestamp_ms: 30000, source_type: 'ASR' },
          ],
        });
      }
      if (path.endsWith('/api/v1/evidence/route') && options.method === 'POST') {
        return jsonResponse({
          mode: 'AUDIT',
          matched_by: 'KEYWORD_INTENT',
          matched_keywords: ['核查'],
          confidence: 0.92,
          allowed_fact_sources: ['ASR', 'OCR', 'ASR+OCR', 'MATERIAL'],
          advisory_sources: [],
          outline: [{ id: 'claims', title: '待核验论断清单', focus: '逐条拆解可证伪事实' }],
        });
      }
      throw new Error(`unexpected ${path}`);
    });
    vi.stubGlobal('fetch', fetchMock);

    mountWorkbench({ demoMode: false, token: 'tok-wb' });
    await settle();

    document.querySelector('[data-workbench-tab="evidence"]').click();
    await settle();

    await vi.waitFor(() => expect(document.querySelector('[data-metric="citationMatchRate"]')?.textContent).toContain('100%'));
    expect(document.querySelector('[data-metric="claimBindingRate"]').textContent).toContain('100%');
    expect(document.querySelector('[data-metric="claimEvidenceSupportRate"]').textContent).toContain('20%');
    expect(document.querySelector('[data-reason-code="PLANNING_ONLY"]')).not.toBeNull();
    expect(document.querySelector('[data-reason-code="NO_EXPLANATION"]')).not.toBeNull();
    expect(document.querySelector('[data-reason-code="ROLE_PENDING"]')).not.toBeNull();

    const textarea = document.querySelector('[data-evidence-panel] textarea');
    textarea.value = '峰值达到 99999 QPS';
    textarea.dispatchEvent(new Event('input', { bubbles: true }));
    await settle();

    document.querySelector('[data-run-verify]').click();
    await settle();
    expect(fetchMock).toHaveBeenCalledWith('/api/v1/evidence/verify', expect.objectContaining({ method: 'POST' }));

    document.querySelector('[data-run-route]').click();
    await settle();
    expect(fetchMock).toHaveBeenCalledWith('/api/v1/evidence/route', expect.objectContaining({ method: 'POST' }));
    expect(document.querySelector('[data-route-result]').textContent).toContain('事实核查 (AUDIT)');
  });

  test('URL import reloads private history from the server and highlights duplicate reuse', async () => {
    let callCount = 0;
    const fetchMock = vi.fn(async (url, options = {}) => {
      const path = String(url);
      if (path.endsWith('/api/v1/imports/url/capabilities')) return jsonResponse({enabled:true});
      if (path.endsWith('/api/v1/imports/url') && (!options.method || options.method === 'GET')) {
        return jsonResponse(callCount ? [{id:'imp-100', title:'MIT 共识公开课', visibility:'PRIVATE', status:'QUEUED'}] : []);
      }
      if (path.endsWith('/api/v1/imports/url') && options.method === 'POST') {
        expect(JSON.parse(options.body).private_study_confirmed).toBe(true);
        callCount += 1;
        return jsonResponse({
          id: 'imp-100',
          source_url: 'https://ocw.mit.edu/courses/lecture-6',
          normalized_url: 'https://ocw.mit.edu/courses/lecture-6',
          title: 'MIT 共识公开课',
          status: 'QUEUED',
          visibility: 'PRIVATE',
          reused: callCount > 1,
        }, callCount > 1 ? 200 : 202);
      }
      throw new Error(`unexpected ${path}`);
    });
    vi.stubGlobal('fetch', fetchMock);

    mountWorkbench({ demoMode: false, token: 'tok-wb' });
    await settle();
    document.querySelector('[data-workbench-tab="import"]').click();
    await settle();

    const urlInput = document.querySelector('[data-import-url-input]');
    urlInput.value = 'https://ocw.mit.edu/courses/lecture-6';
    urlInput.dispatchEvent(new Event('input', { bubbles: true }));
    expect(document.querySelector('[data-submit-url-import]').disabled).toBe(true);
    document.querySelector('[data-import-confirm]').click();
    await nextTick();
    document.querySelector('[data-submit-url-import]').click();
    await settle();

    expect(document.querySelector('[data-import-id="imp-100"]')).not.toBeNull();
    expect(JSON.parse(sessionStorage.getItem(URL_IMPORTS_SESSION_KEY))).toHaveLength(1);

    // Submit the same URL again -> duplicate reuse notice
    urlInput.value = 'https://ocw.mit.edu/courses/lecture-6';
    urlInput.dispatchEvent(new Event('input', { bubbles: true }));
    expect(document.querySelector('[data-submit-url-import]').disabled).toBe(true);
    document.querySelector('[data-import-confirm]').click();
    await nextTick();
    document.querySelector('[data-submit-url-import]').click();
    await settle();
    expect(document.querySelector('[data-import-notice]').textContent).toContain('已复用');
    expect(document.querySelector('[data-import-reused]')).not.toBeNull();

    // Only ids are cached. The server determines which entries the current owner sees.
    expect(JSON.parse(sessionStorage.getItem(URL_IMPORTS_SESSION_KEY))).toEqual([{id:'imp-100'}]);
    app.unmount();
    app = null;
    mountWorkbench({ demoMode: false, token: 'tok-wb' });
    await settle();
    document.querySelector('[data-workbench-tab="import"]').click();
    await settle();
    expect(document.querySelector('[data-import-id="imp-100"]')).not.toBeNull();
  });

  test('live upload refuses same-name, same-size resume with different contents and disables unconfigured imports', async () => {
    vi.stubGlobal('crypto', webcrypto);
    sessionStorage.setItem(CHUNK_SESSION_KEY, JSON.stringify({upload_id:'one'}));
    const fetchMock = vi.fn(async path => {
      if (path.endsWith('/imports/url/capabilities')) return jsonResponse({enabled:false});
      if (path.endsWith('/imports/url')) return jsonResponse([]);
      if (path.endsWith('/uploads/sessions/one')) return jsonResponse({
        upload_id:'one', filename:'same.wav', status:'OPEN', total_size:4,
        chunk_size:5 * 1024 * 1024, received_chunks:[0], total_chunks:1, manifest_sha256:'a'.repeat(64),
      });
      throw new Error('unexpected upload ' + path);
    });
    vi.stubGlobal('fetch', fetchMock);
    mountWorkbench({demoMode:false, token:'tok-wb'});
    document.querySelector('[data-workbench-tab="import"]').click();
    await settle();
    expect(document.body.textContent).toContain('未配置隔离抓取器');
    expect(document.querySelector('[data-submit-url-import]')).toBeNull();
    expect(document.body.textContent).toContain('转写限 40 分钟');
    const input = document.querySelector('[data-upload-import-panel] input[type="file"]');
    const file = {name:'same.wav', size:4, slice:() => ({ arrayBuffer:async () => new Uint8Array([0,1,2,3]).buffer })};
    Object.defineProperty(input, 'files', {value:[file]});
    input.dispatchEvent(new Event('change'));
    await settle();
    document.querySelector('[data-upload-import-panel] button.btn-primary').click();
    await vi.waitFor(() => expect(document.body.textContent).toContain('文件内容与暂存分片不一致'));
    expect(fetchMock.mock.calls.every(([, options]) => options.method === 'GET')).toBe(true);
  });

  test('demo import keeps private storage out of the panel and sends nothing', async () => {
    sessionStorage.setItem(CHUNK_SESSION_KEY, JSON.stringify({upload_id:'private', filename:'hidden.wav'}));
    sessionStorage.setItem(URL_IMPORTS_SESSION_KEY, JSON.stringify([{id:'private', title:'hidden-title'}]));
    const fetchMock = vi.fn();
    vi.stubGlobal('fetch', fetchMock);
    mountWorkbench();
    document.querySelector('[data-workbench-tab="import"]').click();
    await settle();
    expect(document.body.textContent).not.toContain('hidden.wav');
    expect(document.body.textContent).not.toContain('hidden-title');
    const input = document.querySelector('[data-import-url-input]');
    input.value = 'https://ocw.mit.edu/courses/1';
    input.dispatchEvent(new Event('input'));
    document.querySelector('[data-submit-url-import]').click();
    await settle();
    expect(document.body.textContent).toContain('未提交或下载');
    expect(JSON.parse(sessionStorage.getItem(URL_IMPORTS_SESSION_KEY))).toEqual([{id:'private', title:'hidden-title'}]);
    expect(fetchMock).not.toHaveBeenCalled();
  });

  test('demo gap-course links stay local and never call the backend', async () => {
    const fetchMock = vi.fn();
    vi.stubGlobal('fetch', fetchMock);
    mountWorkbench();
    await settle();

    const gapPanel = document.querySelector('[data-gap-links="q-2"]');
    expect(gapPanel).not.toBeNull();
    gapPanel.querySelector('button').click();
    await settle();

    expect(gapPanel.textContent).toContain('体验模式');
    expect(gapPanel.querySelectorAll('.gap-course-links__item').length).toBeGreaterThan(0);
    expect(fetchMock).not.toHaveBeenCalled();
  });

  test('returning to an interview question from a course learning card emits the interview media, not the course video', async () => {
    const openedSessions = [];
    const segment = {segment_id: 7, start_ms: 4500, end_ms: 5000, source_type: 'NARRATION', text: '课程片段'};
    const gapCard = {
      card_id: 'c-gap',
      video_id: 'v-course',
      source_version: 3,
      segment_id: 7,
      start_ms: 4500,
      end_ms: 5000,
      source_kind: 'INTERVIEW_GAP',
      source_status: 'AVAILABLE',
      note: '面试缺口：缺少止损边界\n课程摘录：课程片段',
      revision: 1,
      is_due: true,
      interview_media_id: 'media-interview-9',
      interview_question_id: 'q-4',
      interview_gap_text: '缺少止损边界',
    };
    vi.stubGlobal('fetch', vi.fn(async url => {
      if (String(url).includes('/videos/v-course/segments')) return jsonResponse([segment]);
      if (String(url).endsWith('/videos/v-course/course-notes')) return jsonResponse({exists: false, chapters: []});
      if (String(url).endsWith('/learning-cards')) return jsonResponse([gapCard]);
      return jsonResponse({});
    }));
    const mediaItem = {media_id: 'media-interview-9', filename: '终面复盘.wav', kind: 'WAV', duration_ms: 60000};
    mountWorkbench({
      demoMode: false,
      strictReal: true,
      token: 'tok',
      mediaList: [mediaItem],
      selectedVideo: {video_id: 'v-course', source_version: 3, duration_ms: 30000, title: '分布式课'},
      onOpenSession: (item, target) => openedSessions.push({item, target}),
    });
    await settle();
    const backBtn = [...document.querySelectorAll('.learning-cards button')].find(b => b.textContent.trim() === '回到面试原题');
    expect(backBtn).toBeTruthy();
    backBtn.click();
    await settle();
    expect(openedSessions).toEqual([{
      item: mediaItem,
      target: {mediaId: 'media-interview-9', questionId: 'q-4'},
    }]);
  });

  test('5 MiB chunked upload binds a manifest, uploads with a fence token, and completes', async () => {
    vi.stubGlobal('crypto', webcrypto);
    const bytes = new Uint8Array(1024);
    const digest = createHash('sha256').update(bytes).digest();
    const manifest = createHash('sha256').update(digest).digest('hex');
    const calls = [];
    vi.stubGlobal('fetch', vi.fn(async (url, options = {}) => {
      const path = String(url);
      const method = options.method || 'GET';
      calls.push(`${method} ${path}`);
      if (path.endsWith('/api/v1/imports/url') && method === 'GET') return jsonResponse([]);
      if (path.endsWith('/api/v1/uploads/sessions') && method === 'POST') {
        expect(JSON.parse(options.body).manifest_sha256).toBe(manifest);
        return jsonResponse({
          manifest_sha256: manifest,
          upload_id: 'up-5mb-1',
          filename: 'interview-large.wav',
          content_type: 'audio/wav',
          total_size: 1024,
          chunk_size: 5 * 1024 * 1024,
          total_chunks: 1,
          received_chunks: [],
          received_count: 0,
          fence_token: 1,
          status: 'OPEN',
        }, 201);
      }
      if (path.endsWith('/api/v1/uploads/sessions/up-5mb-1/chunks/0') && method === 'PUT') {
        return jsonResponse({
          upload_id: 'up-5mb-1',
          filename: 'interview-large.wav',
          total_size: 1024,
          chunk_size: 5 * 1024 * 1024,
          total_chunks: 1,
          received_chunks: [0],
          received_count: 1,
          fence_token: 2,
          status: 'OPEN',
        });
      }
      if (path.endsWith('/api/v1/uploads/sessions/up-5mb-1/complete') && method === 'POST') {
        const body = JSON.parse(options.body);
        expect(body.fence_token).toBe(2);
        return jsonResponse({
          upload_id: 'up-5mb-1',
          filename: 'interview-large.wav',
          total_size: 1024,
          chunk_size: 5 * 1024 * 1024,
          total_chunks: 1,
          received_chunks: [0],
          received_count: 1,
          fence_token: 3,
          status: 'COMPLETED',
          content_sha256: digest.toString('hex'),
          manifest_sha256: manifest,
          media_id: 'saved-media',
        });
      }
      throw new Error(`unexpected ${method} ${path}`);
    }));

    mountWorkbench({ demoMode: false, token: 'tok-wb' });
    await settle();
    document.querySelector('[data-workbench-tab="import"]').click();
    await settle();

    const fileInput = document.querySelector('[data-upload-import-panel] input[type="file"]');
    const sampleFile = new File([bytes], 'interview-large.wav', { type: 'audio/wav' });
    // Some jsdom versions omit Blob.arrayBuffer.
    vi.spyOn(sampleFile, 'slice').mockImplementation((from, to) => ({
      arrayBuffer: async () => bytes.slice(from, to).buffer,
    }));
    Object.defineProperty(fileInput, 'files', { configurable: true, value: [sampleFile] });
    fileInput.dispatchEvent(new Event('change', { bubbles: true }));
    await settle();

    const startBtn = [...document.querySelectorAll('[data-upload-import-panel] button')]
      .find(btn => btn.textContent.includes('开始分片上传'));
    startBtn.click();
    await settle();

    await vi.waitFor(() => expect(calls).toContain('POST /api/v1/uploads/sessions/up-5mb-1/complete'));
    expect(calls).toContain('POST /api/v1/uploads/sessions');
    expect(calls).toContain('PUT /api/v1/uploads/sessions/up-5mb-1/chunks/0');
    expect(calls).toContain('POST /api/v1/uploads/sessions/up-5mb-1/complete');
    expect(document.querySelector('[data-chunk-session]').textContent).toContain('COMPLETED');
  });

  test('strictReal mode never mixes demo sources and loads real /media/{id}/review data', async () => {
    const fetchMock = vi.fn(async url => {
      const path = String(url);
      if (path.endsWith('/api/v1/media/real-m1/transcript')) {
        return jsonResponse({
          revision: 1,
          segments: [{ id: 's1', startMs: 5000, endMs: 12000, role: 'ME', text: '真实面试原话片段' }],
        });
      }
      if (path.endsWith('/api/v1/media/real-m1/review')) {
        return jsonResponse([{ task_id: 'rev-real-1', status: 'SUCCEEDED', stale: false, source_revision: 1 }]);
      }
      if (path.endsWith('/api/v1/media/real-m1/review/rev-real-1')) {
        return jsonResponse({
          task_id: 'rev-real-1',
          stale: false,
          status: 'SUCCEEDED',
          report: {
            questions: [
              {
                id: 'rq-1',
                status: 'answered',
                question_refs: [{ start_ms: 5000, end_ms: 8000, text: '真实追问：如何保证幂等？' }],
                answer_refs: [{ start_ms: 8500, end_ms: 12000, text: '通过唯一业务票据实现幂等' }],
                covered_points: ['唯一票据防重入'],
                gaps: [],
                advice: '结构清晰',
              },
            ],
          },
        });
      }
      throw new Error(`unexpected ${path}`);
    });
    vi.stubGlobal('fetch', fetchMock);

    mountWorkbench({
      demoMode: false,
      strictReal: true,
      token: 'tok-real',
      mediaList: [{ media_id: 'real-m1', filename: '真实一面录音.wav', kind: 'WAV', duration_ms: 60_000 }],
    });
    await settle();

    const options = [...document.querySelectorAll('[data-workbench-source-select] option')].map(o => o.textContent);
    expect(options).toHaveLength(1);
    expect(options[0]).toContain('真实一面录音.wav');
    expect(options.join(' ')).not.toContain('合成样本');
    expect(document.querySelector('[data-report-question="rq-1"]')).not.toBeNull();
    expect(document.querySelector('[data-workbench-player] audio')?.getAttribute('src')).toBe('/api/v1/media/real-m1/play');
  });
});
