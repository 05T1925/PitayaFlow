/*
 * 创作者评论值守工作台状态管理：
 * - 多视频值守门户 + 全通道筛选 + 批量通过（支持多条 reply_overrides）/忽略 + 实时计数同步；
 * - 10 秒跨刷新悬浮批量撤销（sessionStorage 持久化 + 实时倒计时 + 一键回滚）；
 * - 创作者观众反馈报告（醒目标注观众观点不代表原片事实）。
 */
import {computed, onBeforeUnmount, ref} from 'vue';
import {apiJson, readSessionJson, removeSessionKey, writeSessionJson} from '../shared/apiClient.js';
import {AUDIENCE_OPINION_DISCLAIMER} from '../shared/disclaimers.js';
import {loadDemoModule} from '../demo/demoLoader.js';
import {WATCH_UNDO_STORAGE_KEY} from '../../lib/storage-keys.js';
import {downloadFeedbackReport} from './feedbackReport.js';
import {parseTimestamps} from '../../lib/linkTimestamps.js';
import {formatStamp} from '../../lib/format.js';

export {WATCH_UNDO_STORAGE_KEY};

export const DEMO_WATCH_UNDO_STORAGE_KEY = 'pf_demo_watch_pending_undo';

export function readValidPendingUndo(nowMs = Date.now(), storageKey = WATCH_UNDO_STORAGE_KEY) {
  const stored = readSessionJson(storageKey, null);
  if (!stored || !stored.batch_key || !stored.undo_expires_at) return null;
  const expiresMs = Date.parse(stored.undo_expires_at);
  if (!Number.isFinite(expiresMs) || expiresMs <= nowMs) {
    removeSessionKey(storageKey);
    return null;
  }
  return { ...stored, expires_ms: expiresMs };
}

export function useCommentWatch({ getToken, isDemo }) {
  const storageKey = isDemo() && !getToken() ? DEMO_WATCH_UNDO_STORAGE_KEY : WATCH_UNDO_STORAGE_KEY;
  let demo = null;
  async function ensureDemo() {
    if (!demo) {
      const mod = await loadDemoModule();
      demo = mod.createDemoState();
    }
    return demo;
  }
  let disposed = false;
  let itemsRequest = 0;
  let reportRequest = 0;
  let focusRequest = 0;
  const portal = ref({ total_videos: 0, total_pending: 0, total_praise_fast: 0, total_blocked: 0, videos: [] });
  const selectedVideoId = ref('');
  const activeLane = ref('ALL');
  const items = ref([]);
  const nextCursor = ref(null);
  const paging = ref(false);
  const selectedIds = ref([]);
  const draftMap = ref({});
  const feedbackReport = ref(null);
  const focusQuery = ref('');
  const focusResult = ref(null);
  const focusLoading = ref(false);
  const focusError = ref('');
  const focusFilterItemIds = ref(null);
  const focusFilterQuery = ref('');
  const loading = ref(false);
  const busy = ref(false);
  const regeneratingId = ref('');
  const errorText = ref('');
  const noticeText = ref('');

  // 10 秒跨刷新批量撤销状态
  const pendingUndo = ref(null);
  const undoRemainingMs = ref(0);
  let countdownTimer = null;

  const filteredItems = computed(() => {
    let list = items.value;
    if (activeLane.value !== 'ALL') {
      list = list.filter(item => item.lane === activeLane.value);
    }
    if (Array.isArray(focusFilterItemIds.value)) {
      const allowed = new Set(focusFilterItemIds.value);
      list = list.filter(item => allowed.has(item.item_id));
    }
    return list;
  });

  const undoRemainingSec = computed(() => Math.max(0, undoRemainingMs.value / 1000));

  function stopCountdown() {
    if (countdownTimer !== null) {
      clearInterval(countdownTimer);
      countdownTimer = null;
    }
  }

  function clearPendingUndo() {
    stopCountdown();
    pendingUndo.value = null;
    undoRemainingMs.value = 0;
    removeSessionKey(storageKey);
  }

  function startUndoCountdown(record) {
    stopCountdown();
    const expiresMs = Date.parse(record.undo_expires_at);
    if (!Number.isFinite(expiresMs) || expiresMs <= Date.now()) {
      clearPendingUndo();
      return;
    }
    pendingUndo.value = record;
    writeSessionJson(storageKey, record);
    const updateRemaining = () => {
      const left = expiresMs - Date.now();
      if (left <= 0) {
        clearPendingUndo();
      } else {
        undoRemainingMs.value = left;
      }
    };
    updateRemaining();
    countdownTimer = setInterval(updateRemaining, 100);
  }

  function restorePendingUndo() {
    const valid = readValidPendingUndo(Date.now(), storageKey);
    if (valid) {
      startUndoCountdown({
        batch_key: valid.batch_key,
        video_id: valid.video_id,
        undo_expires_at: valid.undo_expires_at,
        affected_count: valid.affected_count,
        action: valid.action,
      });
    } else {
      pendingUndo.value = null;
      undoRemainingMs.value = 0;
    }
  }

  function syncDrafts(list, append = false) {
    const next = append ? { ...draftMap.value } : {};
    for (const item of list) {
      if (next[item.item_id] === undefined) {
        next[item.item_id] = item.draft_reply || '';
      }
    }
    draftMap.value = next;
  }

  /**
   * 根据当前视频的最新条目即时同步该视频卡片与顶部总览 KPI 计数（消除批处理/撤销后的滞后）。
   */
  function syncPortalCountsForVideo(videoId, videoItems) {
    if (!videoId || !Array.isArray(portal.value?.videos)) return;
    let pending = 0;
    let needsReply = 0;
    let praiseFast = 0;
    let chatter = 0;
    let blocked = 0;
    let autoIgnored = 0;

    for (const item of videoItems || []) {
      const isPending = item.status === 'PENDING';
      if (isPending) {
        pending += 1;
        if (item.lane === 'NEEDS_REPLY') needsReply += 1;
        else if (item.lane === 'PRAISE_FAST') praiseFast += 1;
        else if (item.lane === 'CHATTER') chatter += 1;
      }
      if (item.lane === 'GUARD_BLOCKED' || item.status === 'BLOCKED') {
        blocked += 1;
      }
      if (item.lane === 'AUTO_IGNORED') {
        autoIgnored += 1;
      }
    }

    const updatedVideos = portal.value.videos.map(v => {
      if (v.video_id !== videoId) return v;
      return {
        ...v,
        pending_count: pending,
        needs_reply_count: needsReply,
        praise_fast_count: praiseFast,
        chatter_count: chatter,
        blocked_count: blocked,
        auto_ignored_count: autoIgnored,
      };
    });

    const totalPending = updatedVideos.reduce((acc, v) => acc + Number(v.pending_count || 0), 0);
    const totalPraiseFast = updatedVideos.reduce((acc, v) => acc + Number(v.praise_fast_count || 0), 0);
    const totalBlocked = updatedVideos.reduce((acc, v) => acc + Number(v.blocked_count || 0), 0);

    portal.value = {
      ...portal.value,
      total_videos: updatedVideos.length,
      total_pending: totalPending,
      total_praise_fast: totalPraiseFast,
      total_blocked: totalBlocked,
      videos: updatedVideos,
    };
  }

  async function loadPortal() {
    loading.value = true;
    errorText.value = '';
    try {
      if (isDemo() && !getToken()) {
        const d = await ensureDemo();
        portal.value = d.watchPortal;
      } else {
        portal.value = await apiJson('/creator/watch/portal', { token: getToken() });
      }
      if (!selectedVideoId.value && portal.value.videos?.length) {
        selectedVideoId.value = portal.value.videos[0].video_id;
      }
      if (selectedVideoId.value) {
        await Promise.all([loadItems(selectedVideoId.value), loadFeedbackReport(selectedVideoId.value)]);
      }
    } catch (err) {
      errorText.value = String(err?.message || err);
    } finally {
      loading.value = false;
    }
  }

  async function loadItems(videoId = selectedVideoId.value) {
    if (!videoId) return;
    const request = ++itemsRequest;
    focusRequest += 1;
    focusResult.value = null;
    focusError.value = '';
    focusLoading.value = false;
    focusFilterItemIds.value = null;
    focusFilterQuery.value = '';
    items.value = [];
    nextCursor.value = null;
    draftMap.value = {};
    paging.value = false;
    selectedVideoId.value = videoId;
    selectedIds.value = [];
    errorText.value = '';
    try {
      if (isDemo() && !getToken()) {
        const d = await ensureDemo();
        items.value = d.watchItems[videoId] || [];
        syncDrafts(items.value);
        syncPortalCountsForVideo(videoId, items.value);
        return;
      }
      const res = await apiJson(`/creator/watch/videos/${encodeURIComponent(videoId)}/items`, {
        token: getToken(),
      });
      if (disposed || request !== itemsRequest) return;
      if (res.video_id !== videoId || !matchesCurrentSource(res)) {
        throw new Error('课程版本已更新，请刷新值守列表。');
      }
      items.value = Array.isArray(res?.items) ? res.items : [];
      syncDrafts(items.value);
      nextCursor.value = res.next_cursor ?? null;
      if (items.value.length < 200) {
        syncPortalCountsForVideo(videoId, items.value);
      } else {
        const latest = await apiJson('/creator/watch/portal', { token: getToken() });
        if (!disposed && request === itemsRequest) {
          portal.value = latest;
          if (!matchesCurrentSource(res)) {
            items.value = [];
            feedbackReport.value = null;
            throw new Error('课程已更新，请刷新值守列表。');
          }
        }
      }
    } catch (err) {
      errorText.value = String(err?.message || err);
    }
  }

  async function loadMoreItems() {
    if (paging.value || busy.value || !nextCursor.value) return;
    paging.value = true;
    const request = itemsRequest;
    const token = getToken();
    const id = encodeURIComponent(selectedVideoId.value);
    const cursor = encodeURIComponent(nextCursor.value);
    try {
      const result = await apiJson('/creator/watch/videos/' + id + '/items?cursor=' + cursor, {token});
      if (disposed || request !== itemsRequest || token !== getToken()) return;
      if (!matchesCurrentSource(result)) throw new Error('作品版本已更新，请刷新列表。');
      const loaded = new Set(items.value.map(item => item.item_id));
      const added = result.items.filter(item => !loaded.has(item.item_id));
      items.value.push(...added);
      syncDrafts(added, true);
      nextCursor.value = result.next_cursor ?? null;
    } catch (error) {
      if (!disposed && request === itemsRequest) errorText.value = String(error?.message || error);
    } finally {
      if (request === itemsRequest) paging.value = false;
    }
  }

  function matchesCurrentSource(result) {
    const video = portal.value.videos.find(v => v.video_id === selectedVideoId.value);
    return video && result.video_id === video.video_id
      && Number.isSafeInteger(result.source_version) && result.source_version === video.source_version;
  }

  async function loadFeedbackReport(videoId = selectedVideoId.value) {
    if (!videoId) return;
    const request = ++reportRequest;
    feedbackReport.value = null;
    if (isDemo() && !getToken()) {
      const d = await ensureDemo();
      feedbackReport.value = d.feedbackReports[videoId] || null;
      return;
    }
    try {
      const result = await apiJson(`/creator/watch/videos/${encodeURIComponent(videoId)}/feedback-report`, {
        token: getToken(),
      });
      if (disposed || request !== reportRequest) return;
      if (!matchesCurrentSource(result)) throw new Error('课程已更新，请刷新值守列表。');
      feedbackReport.value = result;
    } catch (err) {
      if (disposed || request !== reportRequest) return;
      if (err?.status === 404) {
        feedbackReport.value = null;
      } else {
        errorText.value = String(err?.message || err);
      }
    }
  }

  async function generateFeedbackReport() {
    if (!selectedVideoId.value) return;
    busy.value = true;
    errorText.value = '';
    try {
      if (isDemo() && !getToken()) {
        const d = await ensureDemo();
        feedbackReport.value = {
          ...(d.feedbackReports[selectedVideoId.value] || {
            report_id: `fr-demo-${Date.now()}`,
            video_id: selectedVideoId.value,
            source_version: 1,
            total_danmu: 120,
            total_comments: items.value.length,
            question_clusters: [],
          }),
          disclaimer: AUDIENCE_OPINION_DISCLAIMER,
          created_at: new Date().toISOString(),
        };
        noticeText.value = '已生成最新观众反馈报告（仅作受众参考，不代表原片事实）。';
        return;
      }
      const request = ++reportRequest;
      feedbackReport.value = null;
      const result = await apiJson(`/creator/watch/videos/${encodeURIComponent(selectedVideoId.value)}/feedback-report`, {
        token: getToken(),
        method: 'POST',
      });
      if (disposed || request !== reportRequest) return;
      if (!matchesCurrentSource(result)) throw new Error('课程已更新，请刷新值守列表。');
      feedbackReport.value = result;
      noticeText.value = '已生成最新观众反馈报告（仅作受众参考，不代表原片事实）。';
    } catch (err) {
      errorText.value = String(err?.message || err);
    } finally {
      busy.value = false;
    }
  }

  function extractFocusTerms(rawQuery) {
    const clean = String(rawQuery || '').normalize('NFKC').trim().toLowerCase();
    if (!clean) return [];
    const set = new Set();
    for (const part of clean.split(/[\s,，、；;/?？!！]+/).filter(Boolean)) {
      if (part.length >= 2) set.add(part);
    }
    for (const match of clean.matchAll(/[a-z0-9][a-z0-9_+#.-]{1,31}/g)) {
      set.add(match[0]);
    }
    for (const match of clean.matchAll(/[\u4e00-\u9fff]{2,}/g)) {
      const run = match[0];
      set.add(run);
      if (run.length >= 3) {
        for (let i = 0; i + 2 <= run.length && set.size < 16; i += 1) {
          set.add(run.slice(i, i + 2));
        }
      }
    }
    if (!set.size) set.add(clean);
    return [...set];
  }

  function resolveTimeAnchorMs(entry, maxMs) {
    const direct = entry?.t_ref_ms ?? entry?.anchor_ms ?? entry?.playback_ms ?? entry?.timestamp_ms;
    if (direct !== null && direct !== undefined && direct !== '') {
      const num = Number(direct);
      if (Number.isFinite(num) && num >= 0 && (!maxMs || num <= maxMs)) return Math.round(num);
    }
    const text = String(entry?.body || entry?.text || '');
    const parsed = parseTimestamps(text, maxMs > 0 ? { maxMs } : {});
    const hit = parsed.find(part => part.type === 'timestamp');
    return hit ? hit.startMs : null;
  }

  function matchTerms(text, terms) {
    const hay = String(text || '').normalize('NFKC').toLowerCase();
    if (!hay) return [];
    return terms.filter(term => hay.includes(term));
  }

  function linkAuthoritativeSegment(segments, anchorMs, terms) {
    if (!Array.isArray(segments) || !segments.length) return { mode: anchorMs !== null ? 'TIMECODE_ALIGNED' : 'KEYWORD_CANDIDATE', segment: null };
    if (anchorMs !== null) {
      let best = null;
      let bestDist = Infinity;
      for (const seg of segments) {
        const start = Number(seg.start_ms ?? seg.startMs ?? 0);
        const end = Number(seg.end_ms ?? seg.endMs ?? start);
        const dist = anchorMs >= start && anchorMs <= end ? 0 : Math.min(Math.abs(anchorMs - start), Math.abs(anchorMs - end));
        if (dist < bestDist) {
          bestDist = dist;
          best = seg;
        }
      }
      if (best) {
        return {
          mode: 'TIMECODE_ALIGNED',
          segment: {
            segment_id: best.segment_id || best.id || 'seg-anchor',
            start_ms: Number(best.start_ms ?? best.startMs ?? 0),
            end_ms: Number(best.end_ms ?? best.endMs ?? 0),
            text: best.text || best.summary || best.title || '',
          },
        };
      }
    }
    let bestSeg = null;
    let bestScore = 0;
    for (const seg of segments) {
      const text = String(seg.text || seg.summary || seg.title || '');
      const hits = matchTerms(text, terms);
      if (hits.length > bestScore) {
        bestScore = hits.length;
        bestSeg = seg;
      }
    }
    return {
      mode: 'KEYWORD_CANDIDATE',
      segment: bestSeg
        ? {
            segment_id: bestSeg.segment_id || bestSeg.id || 'seg-candidate',
            start_ms: Number(bestSeg.start_ms ?? bestSeg.startMs ?? 0),
            end_ms: Number(bestSeg.end_ms ?? bestSeg.endMs ?? 0),
            text: bestSeg.text || bestSeg.summary || bestSeg.title || '',
          }
        : null,
    };
  }

  function normalizeFocusPayload(raw, fallbackQuery, videoId) {
    if (!raw || typeof raw !== 'object') return null;
    const itemByCommentId = new Map(items.value.map(item => [String(item.comment_id || ''), item.item_id]));
    const countsRaw = raw.counts || raw.selection_counts || raw.summary || raw;
    const anchoredList = Array.isArray(raw.focused_threads)
      ? raw.focused_threads
      : Array.isArray(raw.threads)
        ? raw.threads
        : Array.isArray(raw.comment_threads)
          ? raw.comment_threads
          : [];
    const unanchoredList = Array.isArray(raw.unanchored_comments)
      ? raw.unanchored_comments.map(entry => ({ ...entry, _forceUnanchored: true }))
      : [];
    const rawThreads = [...anchoredList, ...unanchoredList];
    const threads = rawThreads.map((entry, idx) => {
      const commentId = entry.comment_id || entry.matched_comment_id || entry.root_comment_id || entry.id || `focus-thread-${idx + 1}`;
      const anchorRaw = entry.time_anchor_ms ?? entry.t_ref_ms ?? entry.anchor_ms ?? entry.timestamp_ms ?? null;
      const tRefMs = !entry._forceUnanchored && anchorRaw !== null && anchorRaw !== undefined && Number.isFinite(Number(anchorRaw))
        ? Math.round(Number(anchorRaw))
        : null;
      const rawSeg = entry.authoritative_segment
        || entry.linked_segment
        || (Array.isArray(entry.segment_links) ? entry.segment_links[0] : null)
        || (Array.isArray(entry.keyword_candidate_segments) ? entry.keyword_candidate_segments[0] : null)
        || (Array.isArray(entry.authoritative_segments) ? entry.authoritative_segments[0] : null)
        || (Array.isArray(entry.course_segments) ? entry.course_segments[0] : null)
        || null;
      const rawMode = String(entry.alignment_mode || entry.match_mode || rawSeg?.match_mode || entry.anchor_mode || '').toUpperCase();
      const alignmentMode = !entry._forceUnanchored
        && (rawMode === 'TIMECODE_ALIGNED' || rawMode === 'TIMELINE_ALIGNED' || (rawMode !== 'KEYWORD_CANDIDATE' && tRefMs !== null))
        ? 'TIMECODE_ALIGNED'
        : 'KEYWORD_CANDIDATE';
      const watchItemId = entry.watch_item_id
        || itemByCommentId.get(String(commentId))
        || itemByCommentId.get(String(entry.root_comment_id || ''))
        || null;
      return {
        thread_id: entry.thread_id || entry.root_comment_id || commentId,
        comment_id: commentId,
        watch_item_id: watchItemId,
        author_name: entry.author_name || entry.comment_author_name || '观众',
        body: String(entry.body || entry.root_body || entry.text || entry.comment_body || ''),
        t_ref_ms: tRefMs,
        timestamp_label: tRefMs !== null ? (entry.timestamp_label || formatStamp(tRefMs)) : '',
        matched_terms: Array.isArray(entry.matched_terms) ? entry.matched_terms : [],
        replies: (Array.isArray(entry.replies) ? entry.replies : []).map((rep, rIdx) => {
          const repAnchor = rep.time_anchor_ms ?? rep.t_ref_ms ?? rep.anchor_ms ?? null;
          const repMs = repAnchor !== null && repAnchor !== undefined && Number.isFinite(Number(repAnchor))
            ? Math.round(Number(repAnchor))
            : null;
          return {
            comment_id: rep.comment_id || `${commentId}-r-${rIdx + 1}`,
            watch_item_id: rep.watch_item_id || itemByCommentId.get(String(rep.comment_id || '')) || null,
            author_name: rep.author_name || '观众',
            body: String(rep.body || rep.text || ''),
            t_ref_ms: repMs,
            timestamp_label: repMs !== null ? (rep.timestamp_label || formatStamp(repMs)) : '',
            matched_terms: Array.isArray(rep.matched_terms) ? rep.matched_terms : [],
          };
        }),
        alignment_mode: alignmentMode,
        authoritative_segment: rawSeg
          ? {
              segment_id: rawSeg.segment_id || rawSeg.id || '',
              start_ms: Number(rawSeg.start_ms ?? rawSeg.startMs ?? 0),
              end_ms: Number(rawSeg.end_ms ?? rawSeg.endMs ?? 0),
              text: String(rawSeg.quote || rawSeg.text || rawSeg.text_content || rawSeg.snippet || ''),
            }
          : null,
      };
    });
    const rawDanmu = Array.isArray(raw.focused_danmu)
      ? raw.focused_danmu
      : Array.isArray(raw.danmu_hits)
        ? raw.danmu_hits
        : Array.isArray(raw.danmaku_hits)
          ? raw.danmaku_hits
          : [];
    const danmuHits = rawDanmu.map((hit, idx) => {
      const ms = Number(hit.playback_ms ?? hit.time_anchor_ms ?? hit.t_ref_ms ?? hit.start_ms ?? 0);
      return {
        danmu_id: hit.danmu_id || `dm-hit-${idx + 1}`,
        playback_ms: Number.isFinite(ms) ? ms : 0,
        timestamp_label: hit.timestamp_label || formatStamp(Number.isFinite(ms) ? ms : 0),
        text: String(hit.text_content || hit.text || ''),
        matched_terms: Array.isArray(hit.matched_terms) ? hit.matched_terms : [],
      };
    });
    const watchIds = new Set(Array.isArray(raw.matched_watch_item_ids)
      ? raw.matched_watch_item_ids
      : Array.isArray(raw.watch_item_ids)
        ? raw.watch_item_ids
        : []);
    for (const thread of threads) {
      if (thread.watch_item_id) watchIds.add(thread.watch_item_id);
      for (const rep of thread.replies) {
        if (rep.watch_item_id) watchIds.add(rep.watch_item_id);
      }
    }
    const rawCount = Number(
      countsRaw.raw_count
      ?? ((Number(countsRaw.raw_comments ?? countsRaw.raw_comment_count) || 0) + (Number(countsRaw.raw_danmu ?? countsRaw.raw_danmu_count) || 0)),
    );
    const eligibleCount = Number(
      countsRaw.eligible_count
      ?? ((Number(countsRaw.eligible_comments ?? countsRaw.eligible_comment_count) || 0) + (Number(countsRaw.eligible_danmu ?? countsRaw.eligible_danmu_count) || 0)),
    );
    const selectedFromCounts = (Number(countsRaw.focused_comments ?? countsRaw.selected_comments ?? countsRaw.selected_comment_count) || 0)
      + (Number(countsRaw.focused_danmu ?? countsRaw.selected_danmu ?? countsRaw.selected_danmu_count) || 0);
    const selectedCount = Number(
      countsRaw.selected_count ?? (selectedFromCounts || (threads.length + danmuHits.length)),
    );
    const missingTimecodeCount = Number(
      countsRaw.missing_timecode_count
      ?? countsRaw.missing_timestamp_comments
      ?? countsRaw.unanchored_comment_count
      ?? countsRaw.missing_timecode_comment_count
      ?? threads.filter(t => t.t_ref_ms === null).length,
    );
    return {
      video_id: raw.video_id || videoId,
      source_version: raw.source_version ?? feedbackReport.value?.source_version ?? 1,
      focus_query: raw.focus_query || fallbackQuery,
      snapshot_id: raw.snapshot_id || feedbackReport.value?.snapshot_id || null,
      disclaimer: raw.audience_disclaimer || raw.disclaimer || AUDIENCE_OPINION_DISCLAIMER,
      counts: {
        raw: Number.isFinite(rawCount) ? rawCount : 0,
        eligible: Number.isFinite(eligibleCount) ? eligibleCount : 0,
        selected: Number.isFinite(selectedCount) ? selectedCount : 0,
        missing_timecode: Number.isFinite(missingTimecodeCount) ? missingTimecodeCount : 0,
      },
      threads,
      danmu_hits: danmuHits,
      matched_watch_item_ids: [...watchIds],
    };
  }

  async function runFeedbackFocus(explicitQuery = null) {
    const q = String(explicitQuery ?? focusQuery.value ?? '').trim();
    if (!selectedVideoId.value) return null;
    if (!q) {
      focusError.value = '请输入要聚焦的观众问题关键词。';
      return null;
    }
    focusQuery.value = q;
    focusError.value = '';
    focusLoading.value = true;
    const reqId = ++focusRequest;
    const vid = selectedVideoId.value;
    try {
      if (isDemo() && !getToken()) {
        const d = await ensureDemo();
        if (disposed || reqId !== focusRequest || selectedVideoId.value !== vid) return null;
        const video = (d.videos || []).find(v => v.video_id === vid)
          || (d.longVideos || []).find(v => v.video_id === vid)
          || null;
        const maxMs = Number(video?.duration_ms) || 0;
        const terms = extractFocusTerms(q);
        const rawComments = Array.isArray(video?.comments) ? video.comments : [];
        const rawDanmu = Array.isArray(video?.danmaku) ? video.danmaku : [];
        const segments = (Array.isArray(video?.segments) && video.segments.length)
          ? video.segments
          : (Array.isArray(video?.chapters) ? video.chapters : []);
        const itemByCommentId = new Map(items.value.map(item => [String(item.comment_id || ''), item.item_id]));

        // 兼容当前值守队列中新增/独立评论，保证演示态可完整聚焦并反筛左侧值守队列
        const commentThreads = rawComments.map(c => ({
          comment_id: c.comment_id,
          author_name: c.author_name || '观众',
          body: String(c.body || ''),
          t_ref_ms: resolveTimeAnchorMs(c, maxMs),
          replies: (c.replies || []).map(rep => ({
            comment_id: rep.comment_id,
            author_name: rep.author_name || '观众',
            body: String(rep.body || ''),
            t_ref_ms: resolveTimeAnchorMs(rep, maxMs),
          })),
        }));
        const knownCommentIds = new Set(commentThreads.map(c => c.comment_id));
        for (const row of items.value) {
          if (row.comment_id && !knownCommentIds.has(row.comment_id)) {
            commentThreads.push({
              comment_id: row.comment_id,
              author_name: row.comment_author_name || '观众',
              body: String(row.comment_body || ''),
              t_ref_ms: resolveTimeAnchorMs(row, maxMs),
              replies: [],
            });
          }
        }

        const totalRawComments = commentThreads.reduce((acc, c) => acc + 1 + c.replies.length, 0);
        const eligibleThreads = commentThreads.filter(c => c.body.trim().length > 0);
        const eligibleDanmu = rawDanmu.filter(dm => String(dm?.text || '').trim().length > 0);

        const matchedThreads = [];
        for (const thread of eligibleThreads) {
          const rootHits = matchTerms(thread.body, terms);
          const replyHits = [];
          const mappedReplies = thread.replies.map(rep => {
            const hits = matchTerms(rep.body, terms);
            replyHits.push(...hits);
            return {
              ...rep,
              watch_item_id: itemByCommentId.get(String(rep.comment_id || '')) || null,
              timestamp_label: rep.t_ref_ms !== null ? formatStamp(rep.t_ref_ms) : '',
              matched_terms: hits,
            };
          });
          const allHits = [...new Set([...rootHits, ...replyHits])];
          if (!allHits.length) continue;
          const anchorMs = thread.t_ref_ms ?? mappedReplies.find(r => r.t_ref_ms !== null)?.t_ref_ms ?? null;
          const linked = linkAuthoritativeSegment(segments, anchorMs, terms);
          matchedThreads.push({
            thread_id: thread.comment_id,
            comment_id: thread.comment_id,
            watch_item_id: itemByCommentId.get(String(thread.comment_id || '')) || null,
            author_name: thread.author_name,
            body: thread.body,
            t_ref_ms: anchorMs,
            timestamp_label: anchorMs !== null ? formatStamp(anchorMs) : '',
            matched_terms: allHits,
            replies: mappedReplies,
            alignment_mode: linked.mode,
            authoritative_segment: linked.segment,
          });
        }

        const matchedDanmu = eligibleDanmu
          .map((dm, idx) => {
            const hits = matchTerms(dm.text, terms);
            if (!hits.length) return null;
            const ms = Number(dm.playback_ms) || 0;
            return {
              danmu_id: dm.danmu_id || `demo-dm-${idx + 1}`,
              playback_ms: ms,
              timestamp_label: formatStamp(ms),
              text: dm.text,
              matched_terms: hits,
            };
          })
          .filter(Boolean);

        const missingTimecodeCount = matchedThreads.filter(t => t.t_ref_ms === null).length;
        const normalized = normalizeFocusPayload({
          video_id: vid,
          source_version: video?.source_version || 1,
          focus_query: q,
          snapshot_id: feedbackReport.value?.snapshot_id || feedbackReport.value?.report_id || `demo-snap-${vid}`,
          disclaimer: AUDIENCE_OPINION_DISCLAIMER,
          counts: {
            raw_count: totalRawComments + rawDanmu.length,
            eligible_count: eligibleThreads.length + eligibleDanmu.length,
            selected_count: matchedThreads.length + matchedDanmu.length,
            missing_timecode_count: missingTimecodeCount,
          },
          threads: matchedThreads,
          danmu_hits: matchedDanmu,
        }, q, vid);
        focusResult.value = normalized;
        return normalized;
      }

      const payload = {
        focus_query: q,
        snapshot_id: feedbackReport.value?.snapshot_id || null,
      };
      const res = await apiJson(`/creator/watch/videos/${encodeURIComponent(vid)}/feedback-focus`, {
        token: getToken(),
        method: 'POST',
        body: payload,
      });
      if (disposed || reqId !== focusRequest || selectedVideoId.value !== vid) return null;
      const normalized = normalizeFocusPayload(res, q, vid);
      focusResult.value = normalized;
      return normalized;
    } catch (err) {
      if (!disposed && reqId === focusRequest) {
        focusError.value = String(err?.message || err);
      }
      return null;
    } finally {
      if (!disposed && reqId === focusRequest) {
        focusLoading.value = false;
      }
    }
  }

  function clearFeedbackFocus() {
    focusRequest += 1;
    focusQuery.value = '';
    focusResult.value = null;
    focusError.value = '';
    focusLoading.value = false;
    clearFocusQueueFilter();
  }

  function applyFocusToQueue(explicitIds = null) {
    const ids = Array.isArray(explicitIds)
      ? explicitIds
      : (focusResult.value?.matched_watch_item_ids || []);
    const unique = [...new Set(ids.filter(Boolean))];
    focusFilterItemIds.value = unique;
    focusFilterQuery.value = focusResult.value?.focus_query || focusQuery.value.trim();
    activeLane.value = 'ALL';
    selectedIds.value = [];
  }

  function clearFocusQueueFilter() {
    focusFilterItemIds.value = null;
    focusFilterQuery.value = '';
    selectedIds.value = [];
  }

  async function exportFeedbackReportHtml() {
    if (!selectedVideoId.value) return;
    errorText.value = '';
    noticeText.value = '';
    try {
      if (isDemo() && !getToken()) {
        const escapeHtml = val => String(val ?? '').replace(/[&<>"']/g, ch => ({ '&': '&amp;', '<': '&lt;', '>': '&gt;', '"': '&quot;', "'": '&#39;' }[ch]));
        const video = portal.value.videos.find(v => v.video_id === selectedVideoId.value);
        const clusters = Array.isArray(feedbackReport.value?.question_clusters) ? feedbackReport.value.question_clusters : [];
        const focusSection = focusResult.value
          ? `<section><h2>聚焦问题：${escapeHtml(focusResult.value.focus_query)}</h2>${focusResult.value.threads.map(t => `<blockquote>${escapeHtml(t.body)}</blockquote>`).join('')}</section>`
          : '';
        const html = `<!doctype html><html lang="zh-CN"><head><meta charset="utf-8"><meta http-equiv="Content-Security-Policy" content="default-src 'none'; style-src 'unsafe-inline'; base-uri 'none'"><title>观众反馈报告</title></head><body><h1>观众反馈报告</h1><p>${escapeHtml(AUDIENCE_OPINION_DISCLAIMER)}</p><p>作品：${escapeHtml(video?.title || selectedVideoId.value)}</p>${focusSection}${clusters.map(c => `<section><h2>${escapeHtml(c.topic || c.timestamp_label || '观众疑问')}</h2>${(c.quotes || []).map(q => `<blockquote>${escapeHtml(q.text)}</blockquote>`).join('')}</section>`).join('')}</body></html>`;
        const blob = new Blob([html], { type: 'text/html;charset=utf-8' });
        const url = URL.createObjectURL(blob);
        try {
          const anchor = document.createElement('a');
          anchor.href = url;
          anchor.download = `feedback-${selectedVideoId.value}-demo.html`;
          anchor.click();
        } finally {
          URL.revokeObjectURL(url);
        }
        noticeText.value = '已导出离线观众反馈 HTML 报告（演示态）。';
        return;
      }
      await downloadFeedbackReport(feedbackReport.value, getToken());
      noticeText.value = '已导出观众反馈 HTML 报告。';
    } catch (err) {
      errorText.value = String(err?.message || err);
    }
  }

  async function toggleAutoClearChatter(videoCard) {
    if (!videoCard) return;
    const nextVal = !videoCard.auto_clear_chatter;
    if (isDemo() && !getToken()) {
      videoCard.auto_clear_chatter = nextVal;
      noticeText.value = nextVal ? '已开启低信号闲聊自动清理。' : '已关闭闲聊自动清理，进入人工复核队列。';
      return;
    }
    try {
      await apiJson(`/creator/watch/videos/${encodeURIComponent(videoCard.video_id)}/config`, {
        token: getToken(),
        method: 'PUT',
        body: { auto_clear_chatter: nextVal },
      });
      videoCard.auto_clear_chatter = nextVal;
    } catch (err) {
      errorText.value = String(err?.message || err);
    }
  }

  function updatePendingCounts(videoId, row, previousStatus) {
    const delta = Number(row.status === 'PENDING') - Number(previousStatus === 'PENDING');
    const video = portal.value.videos.find(entry => entry.video_id === videoId);
    if (!video || !delta) return;
    const adjust = (object, key) => { object[key] = Math.max(0, (object[key] || 0) + delta); };
    adjust(video, 'pending_count');
    adjust(portal.value, 'total_pending');
    const laneKey = {NEEDS_REPLY: 'needs_reply_count', PRAISE_FAST: 'praise_fast_count', CHATTER: 'chatter_count'}[row.lane];
    if (laneKey) adjust(video, laneKey);
    if (row.lane === 'PRAISE_FAST') adjust(portal.value, 'total_praise_fast');
  }

  // 响应丢失、版本冲突或撤销后，只合并本批次的权威行，保留其他页与未提交的输入。
  async function reconcileRows(videoId, targets, current) {
    if (!targets.length) return;
    const path = '/creator/watch/videos/' + encodeURIComponent(videoId) + '/items';
    const wanted = new Set(targets.map(row => row.item_id));
    const found = new Map();
    let cursor = '';
    const pages = Math.max(1, Math.ceil(items.value.length / 200));
    for (let page = 0; page < pages; page++) {
      const latest = await apiJson(path + cursor, {token: getToken()});
      if (!current()) return;
      if (!matchesCurrentSource(latest)) throw new Error('课程版本已更新，请刷新值守列表。');
      for (const row of latest.items) {
        if (wanted.has(row.item_id)) found.set(row.item_id, row);
      }
      if (!latest.next_cursor || found.size === wanted.size) break;
      cursor = '?cursor=' + encodeURIComponent(latest.next_cursor);
    }
    for (const row of targets) {
      const fresh = found.get(row.item_id);
      if (!fresh) {
        row.needs_review = true;
        continue;
      }
      const previous = row.status;
      const edited = draftMap.value[row.item_id] !== (row.draft_reply || '');
      if (!edited) draftMap.value[row.item_id] = fresh.draft_reply || '';
      const changed = row.review_revision !== fresh.review_revision;
      Object.assign(row, fresh);
      if (edited && changed && row.status === 'PENDING') row.needs_review = true;
      updatePendingCounts(videoId, row, previous);
    }
  }

  function applyBatchResult(result, action, targets, submitted) {
    const confirmed = result.affected_item_ids ?? result.succeeded_item_ids;
    const failed = result.failed_item_ids;
    const succeeded = row => {
      if (Array.isArray(failed) && failed.includes(row.item_id)) return false;
      if (Array.isArray(confirmed)) return confirmed.includes(row.item_id);
      return Array.isArray(failed) || result.affected_count === targets.length;
    };
    const unresolved = [];
    for (const row of targets) {
      if (!succeeded(row)) {
        unresolved.push(row);
        continue;
      }
      const previous = row.status;
      row.status = action === 'APPROVE' ? 'APPROVED' : 'IGNORED';
      row.batch_key = result.batch_key;
      row.undo_expires_at = result.undo_expires_at;
      if (action === 'APPROVE') {
        row.draft_reply = submitted[row.item_id];
        draftMap.value[row.item_id] = row.draft_reply;
      }
      updatePendingCounts(selectedVideoId.value, row, previous);
    }
    return unresolved;
  }

  async function checkUnconfirmedRows(targets, current, message, batchKey) {
    try {
      await reconcileRows(selectedVideoId.value, targets, current);
      if (!current()) return;
      const conflicts = targets.filter(row => row.needs_review || row.status !== 'PENDING');
      const unresolved = batchKey ? targets.filter(row => row.batch_key !== batchKey)
        : conflicts.length ? conflicts : targets;
      if (unresolved.length) errorText.value = message + '，请核对评论行：' + unresolved.map(row => row.item_id).join('、');
    } catch (failure) {
      if (!current()) return;
      for (const row of targets) row.needs_review = true;
      errorText.value = message + '，核对失败：' + failure.message + ' · ' + targets.map(row => row.item_id).join('、');
    }
  }

  async function executeBatch(action, explicitIds = null, replyOverride = null) {
    if (busy.value || regeneratingId.value) return null;
    const targetIds = [...(explicitIds?.length ? explicitIds : selectedIds.value)];
    if (!selectedVideoId.value || !targetIds.length) {
      errorText.value = '请先勾选至少一条待处理评论。';
      return null;
    }
    if (targetIds.length > 100) {
      errorText.value = '每批最多处理 100 条评论。';
      return null;
    }
    const targets = items.value.filter(item => targetIds.includes(item.item_id));
    const request = itemsRequest;
    const videoId = selectedVideoId.value;
    const token = getToken();
    const submitted = Object.fromEntries(targets.map(row => [row.item_id, (replyOverride ?? draftMap.value[row.item_id] ?? '').trim()]));
    const current = () => !disposed && request === itemsRequest && videoId === selectedVideoId.value && token === getToken();
    if (action === 'APPROVE' && targets.some(item => item.needs_review)) {
      errorText.value = '原评论已变更，请重新拟稿并审核。';
      return null;
    }
    if (action === 'APPROVE' && targetIds.some(id => !(replyOverride ?? draftMap.value[id])?.trim())) {
      errorText.value = '请为所有选中的评论填写回复，或取消勾选。';
      return null;
    }
    busy.value = true;
    errorText.value = '';
    noticeText.value = '';
    try {
      let result;
      if (isDemo() && !getToken()) {
        const eligible = items.value.filter(item => targetIds.includes(item.item_id) && item.status === 'PENDING');
        if (action === 'APPROVE' && items.value.some(item => targetIds.includes(item.item_id) && item.lane === 'GUARD_BLOCKED')) {
          throw new Error('安全拦截通道的评论禁止批量通过');
        }
        const batchKey = `batch-demo-${Date.now()}`;
        const undoExpiresAt = new Date(Date.now() + 10_000).toISOString();
        for (const item of eligible) {
          item.status = action === 'APPROVE' ? 'APPROVED' : 'IGNORED';
          item.batch_key = batchKey;
          item.undo_expires_at = undoExpiresAt;
          if (action === 'APPROVE') {
            item.draft_reply = replyOverride || draftMap.value[item.item_id] || item.draft_reply || '感谢反馈！';
          }
        }
        syncPortalCountsForVideo(selectedVideoId.value, items.value);
        result = {
          batch_key: batchKey,
          video_id: selectedVideoId.value,
          action,
          affected_count: eligible.length,
          undo_expires_at: undoExpiresAt,
          undo_window_seconds: 10,
        };
      } else {
        const replyOverrides = {};
        if (action === 'APPROVE') {
          for (const item of targets) {
            const text = submitted[item.item_id];
            if (text !== (item.draft_reply ?? '').trim()) replyOverrides[item.item_id] = text;
          }
        }
        const payload = {
          action,
          item_ids: targetIds,
          review_revisions: Object.fromEntries(targets.map(item => [item.item_id, item.review_revision])),
        };
        if (Object.keys(replyOverrides).length > 0) {
          payload.reply_overrides = replyOverrides;
        }
        result = await apiJson(`/creator/watch/videos/${encodeURIComponent(selectedVideoId.value)}/batch`, {
          token: getToken(),
          method: 'POST',
          body: payload,
        });
        if (!current()) return result;
        if (result.video_id && result.video_id !== videoId) throw new Error('批次课程不匹配');
        const unresolved = applyBatchResult(result, action, targets, submitted);
        if (unresolved.length) {
          await checkUnconfirmedRows(unresolved, current, '部分评论未确认', result.batch_key);
          if (!current()) return result;
        }
      }

      const handled = new Set(targets.filter(row => row.status !== 'PENDING' || row.needs_review).map(row => row.item_id));
      selectedIds.value = selectedIds.value.filter(id => !handled.has(id));
      if (!result.affected_count) return result;
      startUndoCountdown({
        batch_key: result.batch_key,
        video_id: result.video_id || selectedVideoId.value,
        undo_expires_at: result.undo_expires_at,
        affected_count: result.affected_count,
        action: result.action || action,
      });
      // 批量通过/忽略的反馈统一交由底部悬浮倒计时 Toast 展示，避免内联确认条触发垂直跳动。
      noticeText.value = '';
      return result;
    } catch (err) {
      if (!current()) return null;
      if (token && (err?.status === 409 || !err?.status || err.status >= 500)) {
        selectedIds.value = selectedIds.value.filter(id => !targetIds.includes(id));
        const message = err?.status === 409 ? '原评论、草稿或处理状态冲突' : '未收到批次确认';
        await checkUnconfirmedRows(targets, current, message);
      } else {
        errorText.value = String(err?.message || err);
      }
      return null;
    } finally {
      busy.value = false;
    }
  }

  async function undoPendingBatch() {
    const current = pendingUndo.value;
    if (!current?.batch_key) return null;
    busy.value = true;
    errorText.value = '';
    try {
      let result;
      if (isDemo() && !getToken()) {
        const d = await ensureDemo();
        let restored = 0;
        for (const [vid, list] of Object.entries(d.watchItems)) {
          let touched = false;
          for (const item of list) {
            if (item.batch_key === current.batch_key) {
              item.status = 'PENDING';
              item.batch_key = null;
              item.undo_expires_at = null;
              restored += 1;
              touched = true;
            }
          }
          if (touched) {
            syncPortalCountsForVideo(vid, list);
          }
        }
        result = { batch_key: current.batch_key, restored_count: restored, status: 'PENDING' };
      } else {
        result = await apiJson(`/creator/watch/batches/${encodeURIComponent(current.batch_key)}/undo`, {
          token: getToken(),
          method: 'POST',
        });
        if (disposed) return result;
        const request = itemsRequest;
        const targets = items.value.filter(row => row.batch_key === current.batch_key);
        clearPendingUndo();
        await reconcileRows(current.video_id, targets, () => !disposed && request === itemsRequest && selectedVideoId.value === current.video_id);
      }
      if (disposed) return result;
      clearPendingUndo();
      noticeText.value = `已回滚批次，恢复 ${result.restored_count ?? current.affected_count} 条评论至待处理。`;
      return result;
    } catch (err) {
      errorText.value = String(err?.message || err);
      return null;
    } finally {
      busy.value = false;
    }
  }

  function markManualDraftEdit(itemId) {
    const target = items.value.find(item => item.item_id === itemId);
    if (!target || target.status !== 'PENDING') return;
    if ((draftMap.value[itemId] || '').trim() !== (target.draft_reply || '').trim()) {
      target.draft_source = 'MANUAL_EDITED';
    }
  }

  async function regenerateDraft(itemId) {
    if (!selectedVideoId.value || !itemId || busy.value || regeneratingId.value) return null;
    const target = items.value.find(item => item.item_id === itemId);
    if (!target || target.status !== 'PENDING' || target.lane === 'GUARD_BLOCKED') return null;

    const request = itemsRequest;
    regeneratingId.value = itemId;
    errorText.value = '';
    try {
      if (isDemo() && !getToken()) {
        const refreshed = '感谢提问！可以回到对应时间码核对原声，并补充方案的边界条件、观测指标和可重试路径。';
        target.draft_reply = refreshed;
        target.draft_source = 'MODEL_GENERATED';
        target.model_slot = 'comment-watch-draft';
        draftMap.value = { ...draftMap.value, [itemId]: refreshed };
        return { item_id: itemId, draft_reply: refreshed, draft_source: 'MODEL_GENERATED' };
      }

      const res = await apiJson(
        `/creator/watch/videos/${encodeURIComponent(selectedVideoId.value)}/items/${encodeURIComponent(itemId)}/regenerate-draft`,
        {
          token: getToken(),
          method: 'POST',
        },
      );
      if (disposed || request !== itemsRequest || res.item_id !== itemId) return res;
      Object.assign(target, res);
      selectedIds.value = selectedIds.value.filter(id => id !== itemId);
      draftMap.value = { ...draftMap.value, [itemId]: res.draft_reply ?? '' };
      if (res.status === 'BLOCKED') errorText.value = '当前原文触发安全拦截，无法发布回复。';
      return res;
    } catch (err) {
      errorText.value = String(err?.message || err);
      return null;
    } finally {
      regeneratingId.value = '';
    }
  }

  onBeforeUnmount(() => {
    disposed = true;
    stopCountdown();
  });

  return {
    portal,
    selectedVideoId,
    activeLane,
    items,
    filteredItems,
    selectedIds,
    draftMap,
    feedbackReport,
    focusQuery,
    focusResult,
    focusLoading,
    focusError,
    focusFilterItemIds,
    focusFilterQuery,
    loading,
    busy,
    regeneratingId,
    errorText,
    noticeText,
    pendingUndo,
    undoRemainingMs,
    undoRemainingSec,
    restorePendingUndo,
    loadPortal,
    loadItems,
    nextCursor,
    loadMoreItems,
    paging,
    loadFeedbackReport,
    generateFeedbackReport,
    runFeedbackFocus,
    clearFeedbackFocus,
    applyFocusToQueue,
    clearFocusQueueFilter,
    exportFeedbackReportHtml,
    toggleAutoClearChatter,
    executeBatch,
    undoPendingBatch,
    clearPendingUndo,
    markManualDraftEdit,
    regenerateDraft,
  };
}
