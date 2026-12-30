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
  const portal = ref({ total_videos: 0, total_pending: 0, total_praise_fast: 0, total_blocked: 0, videos: [] });
  const selectedVideoId = ref('');
  const activeLane = ref('ALL');
  const items = ref([]);
  const nextCursor = ref(null);
  const paging = ref(false);
  const selectedIds = ref([]);
  const draftMap = ref({});
  const feedbackReport = ref(null);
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
    if (activeLane.value === 'ALL') return items.value;
    return items.value.filter(item => item.lane === activeLane.value);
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
    toggleAutoClearChatter,
    executeBatch,
    undoPendingBatch,
    clearPendingUndo,
    markManualDraftEdit,
    regenerateDraft,
  };
}
