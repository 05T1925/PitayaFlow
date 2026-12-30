<script setup>
import {computed, defineAsyncComponent, nextTick, onMounted, ref, watch} from 'vue';
import Icon from '../../Icon.vue';
import {downloadFeedbackReport} from '../watch/feedbackReport.js';
import {apiJson} from '../shared/apiClient.js';
import {formatCount, formatDuration} from '../../lib/format.js';
import {loadDemoModule} from '../demo/demoLoader.js';
import CaptionImportPanel from './CaptionImportPanel.vue';

const CommentWatchWorkbench = defineAsyncComponent(() => import('../watch/CommentWatchWorkbench.vue'));
const TraceStudioView = defineAsyncComponent(() => import('../trace/TraceStudioView.vue'));

const props = defineProps({
  token: { type: String, default: '' },
  demoMode: { type: Boolean, default: false },
  currentUser: { type: Object, default: null },
  initialTab: { type: String, default: 'watch' },
  initialAttemptId: { type: String, default: '' },
});

const emit = defineEmits(['open-submission', 'open-workbench', 'open-assistant', 'tab-change']);

const isAdmin = computed(() => props.demoMode || String(props.currentUser?.role || '').toUpperCase() === 'ADMIN');

const NAV_ITEMS = computed(() => {
  const base = [
    { id: 'overview', label: '数据概览', icon: 'bar-chart', desc: '创作者累计播放、点赞、弹幕、粉丝与待值守评论 KPI 总览' },
    { id: 'watch', label: '评论值守', icon: 'inbox', desc: '识别高优先问题评论与 AI 建议回复草稿' },
    { id: 'manage', label: '投稿与频道管理', icon: 'video', desc: '管理音视频投稿分区与观众反馈' },
    { id: 'traces', label: 'Trace 运行观测', icon: 'activity', desc: '审阅 Agent 执行链路、预算与时延剖析' },
  ];
  if (isAdmin.value) {
    base.push({ id: 'admin', label: '用户与权限管理', icon: 'user-check', desc: '多管理员 RBAC 角色授权、账号停用与邀请码签发' });
  }
  return base;
});

const validTabs = computed(() => NAV_ITEMS.value.map(item => item.id));
const activeTab = ref(['overview', 'watch', 'manage', 'traces', 'admin'].includes(props.initialTab) ? props.initialTab : 'watch');
const studioNavRef = ref(null);
const overview = ref(null);
const overviewLoading = ref(false);
const channels = ref([]);
const myVideos = ref([]);
const publishedVideos = computed(() => myVideos.value.filter(video => video.status === 'PUBLISHED'));
const manageLoading = ref(false);
const manageError = ref('');
const manageNotice = ref('');
const trendMetric = ref('plays');
const savingChannelId = ref('');
const visualBusyId = ref('');
const mySeries = ref([]);
const newSeriesTitle = ref('');
const newSeriesDesc = ref('');
const selectedSeriesVideoIds = ref([]);
const seriesBusy = ref(false);
const outboxDead = ref([]);
const outboxLoading = ref(false);
const outboxError = ref('');
const outboxNotice = ref('');
const replayBusyId = ref('');
const expandedCaptionId = ref('');
const indexGapMap = ref({});

const INDEX_REASON_ZH = {
  INDEX_HEALTHY: '索引完整',
  HEALTHY: '索引完整',
  VECTOR_SEGMENTS_MISSING: '存在缺失片段',
  MISSING_SEGMENTS: '存在缺失片段',
  NOT_INDEXED_AFTER_IMPORT_OR_EDIT: '导入或编辑后尚未补建索引',
  ORPHAN_INDEX_ENTRIES: '存在孤儿索引',
  ORPHAN_ENTRIES: '存在孤儿索引',
  ORPHAN_EMBEDDINGS_PRESENT: '存在过期孤儿向量',
  STALE_VERSION_EMBEDDINGS_PRESENT: '存在旧版本残留向量',
  NAMESPACE_MISMATCH: '活跃命名空间漂移',
  EMBEDDING_DISABLED: '未开启向量索引',
  NO_ELIGIBLE_SEGMENTS: '暂无合格片段',
  NON_QUOTABLE_ONLY: '仅含不可引用片段',
  VIDEO_WITHDRAWN: '作品已撤回',
};

function formatIndexReason(code) {
  const key = String(code || '').toUpperCase();
  return INDEX_REASON_ZH[key] ? `${INDEX_REASON_ZH[key]} (${key})` : String(code || '');
}

function normalizeIndexGap(raw, video) {
  if (!raw || typeof raw !== 'object') return null;
  const eligible = Number(raw.eligible_segment_count ?? raw.eligible_segments ?? raw.eligible_count ?? 0);
  const indexed = Number(raw.indexed_segment_count ?? raw.indexed_segments ?? raw.indexed_count ?? 0);
  const missing = Number(raw.missing_segment_count ?? raw.missing_segments ?? raw.missing_count ?? Math.max(0, eligible - indexed));
  const orphan = Number(
    raw.orphan_embeddings ?? raw.orphan_segment_count ?? raw.orphan_segments ?? raw.orphan_count ?? 0,
  ) + Number(raw.stale_version_embeddings || 0);
  const reasons = Array.isArray(raw.gap_reasons)
    ? raw.gap_reasons
    : Array.isArray(raw.reason_codes)
      ? raw.reason_codes
      : raw.reason_code
        ? [raw.reason_code]
        : [];
  return {
    video_id: raw.video_id || video.video_id,
    active_namespace: raw.active_namespace || raw.namespace || 'default',
    eligible_segments: Number.isFinite(eligible) ? eligible : 0,
    indexed_segments: Number.isFinite(indexed) ? indexed : 0,
    missing_segments: Number.isFinite(missing) ? missing : 0,
    orphan_segments: Number.isFinite(orphan) ? orphan : 0,
    needs_repair: raw.needs_repair === true || missing > 0 || orphan > 0,
    reason_codes: reasons,
    is_demo: Boolean(raw.is_demo),
  };
}

function buildDemoIndexGap(video) {
  const segCount = (Array.isArray(video.segments) && video.segments.length)
    || (Array.isArray(video.captions) && video.captions.length)
    || (Array.isArray(video.chapters) && video.chapters.length)
    || 8;
  const eligible = Math.max(4, segCount);
  const isFirst = myVideos.value[0]?.video_id === video.video_id;
  const missing = isFirst ? Math.min(2, eligible) : 0;
  const indexed = eligible - missing;
  return {
    video_id: video.video_id,
    active_namespace: 'demo-hybrid-v1',
    eligible_segments: eligible,
    indexed_segments: indexed,
    missing_segments: missing,
    orphan_segments: 0,
    needs_repair: missing > 0,
    reason_codes: missing > 0 ? ['VECTOR_SEGMENTS_MISSING'] : ['INDEX_HEALTHY'],
    is_demo: true,
  };
}

async function checkIndexGap(video) {
  if (!video?.video_id) return;
  const vid = video.video_id;
  const prev = indexGapMap.value[vid];
  if (prev?.open && !prev.loading && !prev.error) {
    indexGapMap.value = { ...indexGapMap.value, [vid]: { ...prev, open: false } };
    return;
  }
  if (props.demoMode || !props.token) {
    indexGapMap.value = {
      ...indexGapMap.value,
      [vid]: {
        open: true,
        loading: false,
        error: '',
        data: buildDemoIndexGap(video),
        repairing: false,
        repairError: '',
        repairResult: null,
      },
    };
    return;
  }
  indexGapMap.value = {
    ...indexGapMap.value,
    [vid]: {
      open: true,
      loading: true,
      error: '',
      data: prev?.data || null,
      repairing: false,
      repairError: '',
      repairResult: prev?.repairResult || null,
    },
  };
  try {
    const res = await apiJson(`/retrieval/videos/${encodeURIComponent(vid)}/index-gap`, { token: props.token });
    indexGapMap.value = {
      ...indexGapMap.value,
      [vid]: {
        ...(indexGapMap.value[vid] || {}),
        open: true,
        loading: false,
        error: '',
        data: normalizeIndexGap(res, video),
      },
    };
  } catch (err) {
    indexGapMap.value = {
      ...indexGapMap.value,
      [vid]: {
        ...(indexGapMap.value[vid] || {}),
        open: true,
        loading: false,
        error: String(err?.message || err),
      },
    };
  }
}

async function triggerIndexRepair(video) {
  if (!video?.video_id) return;
  const vid = video.video_id;
  const current = indexGapMap.value[vid];
  if (!current || current.repairing) return;
  if (props.demoMode || !props.token) {
    indexGapMap.value = {
      ...indexGapMap.value,
      [vid]: {
        ...current,
        repairError: '',
        repairResult: {
          job_id: '',
          demo_only: true,
          message: '演示态仅展示模拟体检，真实补建由自部署 Worker 幂等执行。',
        },
      },
    };
    return;
  }
  indexGapMap.value = {
    ...indexGapMap.value,
    [vid]: { ...current, repairing: true, repairError: '' },
  };
  try {
    const res = await apiJson(`/retrieval/videos/${encodeURIComponent(vid)}/index-repair`, {
      token: props.token,
      method: 'POST',
      body: { async: true },
    });
    const jobId = res?.job_id || res?.task_id || res?.repair_job_id || 'accepted';
    indexGapMap.value = {
      ...indexGapMap.value,
      [vid]: {
        ...(indexGapMap.value[vid] || {}),
        repairing: false,
        repairError: '',
        repairResult: {
          job_id: jobId,
          status: res?.status || 'QUEUED',
          idempotent: res?.idempotent !== false,
          message: `已提交异步补建任务（${jobId}），相同内容版本重复提交保持幂等。`,
        },
      },
    };
  } catch (err) {
    indexGapMap.value = {
      ...indexGapMap.value,
      [vid]: {
        ...(indexGapMap.value[vid] || {}),
        repairing: false,
        repairError: String(err?.message || err),
      },
    };
  }
}

const trendBars = computed(() => {
  const rows = Array.isArray(overview.value?.daily_trend) ? overview.value.daily_trend : [];
  const maxValue = Math.max(1, ...rows.map(r => Number(r[trendMetric.value] || 0)));
  return rows.map(r => ({
    ...r,
    shortDate: String(r.date || '').slice(5),
    metricValue: Number(r[trendMetric.value] || 0),
    heightPct: Math.max(6, Math.round((Number(r[trendMetric.value] || 0) / maxValue) * 100)),
  }));
});

// Multi-admin RBAC state
const adminUsers = ref([]);
const adminLoading = ref(false);
const adminError = ref('');
const adminNotice = ref('');
const inviteMaxUses = ref(5);
const latestInviteCode = ref('');
const inviteCopied = ref(false);
const confirmActionKey = ref('');

const currentNav = computed(() => NAV_ITEMS.value.find(item => item.id === activeTab.value) || NAV_ITEMS.value[0]);

function selectTab(id) {
  activeTab.value = id;
  emit('tab-change', id);
  if (id === 'overview') void loadOverview();
  if (id === 'manage') void loadManageData();
  if (id === 'admin') void loadAdminUsers();
  if (id === 'admin') void loadOutboxDead();
}

function scrollActiveTabIntoView() {
  void nextTick(() => {
    studioNavRef.value?.querySelector('.pf-ui-studio__tab.is-active')?.scrollIntoView?.({
      inline: 'center',
      block: 'nearest',
    });
  });
}

async function loadOverview() {
  overviewLoading.value = true;
  try {
    if (props.demoMode) {
      const {getSharedDemoState} = await loadDemoModule();
      const demo = getSharedDemoState();
      const longList = Array.isArray(demo.longVideos) ? demo.longVideos : [];
      const vids = longList.length ? longList.slice(0, 8) : demo.videos.slice(0, 6);
      const today = new Date();
      const curve = [210, 268, 245, 342, 418, 365, 492];
      const demoTrend = curve.map((base, i) => {
        const d = new Date(today.getTime() - (6 - i) * 86_400_000);
        return { date: d.toISOString().slice(0, 10), plays: base, danmu: Math.round(base / 7.5), comments: Math.round(base / 22) };
      });
      overview.value = {
        published_videos: vids.length,
        total_plays: vids.reduce((s, v) => s + (v.play_count || 0), 0),
        total_danmu: vids.reduce((s, v) => s + (v.danmu_count || 0), 0),
        total_likes: vids.reduce((s, v) => s + (v.like_count || 0), 0),
        total_favorites: vids.reduce((s, v) => s + (v.favorite_count || 0), 0),
        total_comments: vids.reduce((s, v) => s + (v.comment_count || 0), 0),
        follower_count: 18_640,
        pending_watch_comments: demo.watchPortal?.total_pending || 4,
        daily_trend: demoTrend,
        top_videos: [...vids].sort((a, b) => (b.play_count || 0) - (a.play_count || 0)).slice(0, 6),
      };
      return;
    }
    overview.value = await apiJson('/community/creator/overview', { token: props.token });
  } catch (err) {
    manageError.value = String(err?.message || err);
  } finally {
    overviewLoading.value = false;
  }
}

async function copyInviteCode() {
  if (!latestInviteCode.value) return;
  try {
    await navigator.clipboard?.writeText?.(latestInviteCode.value);
    inviteCopied.value = true;
    setTimeout(() => { inviteCopied.value = false; }, 1600);
  } catch {
    inviteCopied.value = false;
  }
}

async function loadManageData() {
  manageLoading.value = true;
  manageError.value = '';
  try {
    if (props.demoMode) {
      const {DEMO_SERIES, getSharedDemoState} = await loadDemoModule();
      const demo = getSharedDemoState();
      const longList = Array.isArray(demo.longVideos) ? demo.longVideos : [];
      const replaced = new Set(longList.map(v => v.legacy_demo_id).filter(Boolean));
      const allDemo = [...longList, ...(demo.videos || []).filter(v => !replaced.has(v.video_id) && v.video_id !== 'demo-video-blender-sintel')];
      channels.value = demo.channels;
      const filterId = props.currentUser?.user_id;
      const sourceList = filterId
        ? allDemo.filter(v => Number(v.author_id ?? v.owner_id) === Number(filterId))
        : allDemo.slice(0, 12);
      myVideos.value = (sourceList.length ? sourceList : allDemo.slice(0, 10)).map(v => ({ ...v, status: 'PUBLISHED' }));
      mySeries.value = DEMO_SERIES.map(s => ({
        ...s,
        video_count: s.video_ids.length,
        items: s.video_ids.map(id => allDemo.find(v => v.video_id === id || v.legacy_demo_id === id) || demo.videos.find(v => v.video_id === id)).filter(Boolean),
      }));
      return;
    }
    const ownerQuery = props.currentUser?.user_id ? `?ownerId=${encodeURIComponent(props.currentUser.user_id)}` : '';
    const [chRes, mineRes, seriesRes] = await Promise.all([
      apiJson('/community/channels', { token: props.token }),
      apiJson('/community/my-videos?limit=50', { token: props.token }),
      ownerQuery ? apiJson(`/community/series${ownerQuery}`, { token: props.token }).catch(() => null) : Promise.resolve(null),
    ]);
    channels.value = Array.isArray(chRes?.items) ? chRes.items : [];
    myVideos.value = Array.isArray(mineRes?.items) ? mineRes.items : [];
    mySeries.value = Array.isArray(seriesRes?.items) ? seriesRes.items : [];
  } catch (err) {
    manageError.value = String(err?.message || err);
  } finally {
    manageLoading.value = false;
  }
}

function toggleSeriesVideo(videoId) {
  if (selectedSeriesVideoIds.value.includes(videoId)) {
    selectedSeriesVideoIds.value = selectedSeriesVideoIds.value.filter(id => id !== videoId);
  } else {
    selectedSeriesVideoIds.value = [...selectedSeriesVideoIds.value, videoId];
  }
}

async function createCreatorSeries() {
  const title = newSeriesTitle.value.trim();
  if (!title || seriesBusy.value) return;
  seriesBusy.value = true;
  manageError.value = '';
  manageNotice.value = '';
  try {
    if (props.demoMode || !props.token) {
      const items = myVideos.value.filter(v => selectedSeriesVideoIds.value.includes(v.video_id));
      mySeries.value = [{
        series_id: `demo-series-${Date.now()}`,
        title,
        description: newSeriesDesc.value.trim(),
        video_count: items.length,
        items,
      }, ...mySeries.value];
      newSeriesTitle.value = '';
      newSeriesDesc.value = '';
      selectedSeriesVideoIds.value = [];
      manageNotice.value = `已创建课程多 P 合集「${title}」（体验态）`;
      return;
    }
    await apiJson('/community/series', {
      token: props.token,
      method: 'POST',
      body: { title, description: newSeriesDesc.value.trim(), video_ids: selectedSeriesVideoIds.value },
    });
    newSeriesTitle.value = '';
    newSeriesDesc.value = '';
    selectedSeriesVideoIds.value = [];
    manageNotice.value = `已创建多 P 合集「${title}」`;
    await loadManageData();
  } catch (err) {
    manageError.value = String(err?.message || err);
  } finally {
    seriesBusy.value = false;
  }
}

async function deleteCreatorSeries(series) {
  if (!series?.series_id || seriesBusy.value) return;
  seriesBusy.value = true;
  manageError.value = '';
  try {
    if (props.demoMode || !props.token) {
      mySeries.value = mySeries.value.filter(s => s.series_id !== series.series_id);
      manageNotice.value = `已删除合集「${series.title}」（体验态）`;
      return;
    }
    await apiJson(`/community/series/${encodeURIComponent(series.series_id)}`, {
      token: props.token,
      method: 'DELETE',
    });
    mySeries.value = mySeries.value.filter(s => s.series_id !== series.series_id);
    manageNotice.value = `已删除合集「${series.title}」`;
  } catch (err) {
    manageError.value = String(err?.message || err);
  } finally {
    seriesBusy.value = false;
  }
}

async function bindChannel(video, channelSlug) {
  if (!video?.video_id || !channelSlug) return;
  savingChannelId.value = video.video_id;
  manageError.value = '';
  manageNotice.value = '';
  try {
    if (props.demoMode) {
      const ch = channels.value.find(c => c.slug === channelSlug);
      video.channel_slug = channelSlug;
      video.channel_name = ch?.name || channelSlug;
      manageNotice.value = `已将「${video.title}」分区更新为 ${video.channel_name}（体验模拟）`;
      return;
    }
    const res = await apiJson(`/community/videos/${encodeURIComponent(video.video_id)}/channel`, {
      token: props.token,
      method: 'PUT',
      body: { channel_slug: channelSlug },
    });
    video.channel_slug = res?.channel_slug || channelSlug;
    video.channel_name = res?.channel_name || channelSlug;
    manageNotice.value = `已将「${video.title}」分区更新为 ${video.channel_name}`;
  } catch (err) {
    manageError.value = String(err?.message || err);
  } finally {
    savingChannelId.value = '';
  }
}

function openSubmission(video) {
  if (video.status === 'DRAFT') emit('open-submission', video.video_id);
  else emit('open-workbench', video);
}

function toggleCaptionImport(video) {
  if (video?.status !== 'DRAFT') return;
  expandedCaptionId.value = expandedCaptionId.value === video.video_id ? '' : video.video_id;
}

async function extractVisualKeyframes(video) {
  if (!video?.video_id || video.media_kind === 'MP3') return;
  visualBusyId.value = video.video_id;
  manageError.value = '';
  manageNotice.value = '';
  try {
    if (props.demoMode) {
      const frameCount = Array.isArray(video.keyframes) ? video.keyframes.length : 0;
      manageNotice.value = '「' + video.title + '」视觉关键帧体验预览：目录提供 ' + frameCount + ' 帧真实关键帧，已按原片时间码展示。';
      return;
    }
    const res = await apiJson(
      `/videos/${encodeURIComponent(video.video_id)}/visual-index?sourceVersion=${video.source_version || 1}&maxFrames=48`,
      { token: props.token, method: 'POST' },
    );
    const pct = Math.round((Number(res?.dedup_ratio) || 0) * 100);
    manageNotice.value = `已完成视觉关键帧索引：扫描 ${res?.frames_scanned ?? 0} 帧，64 位 dHash 去重后保留 ${res?.frames_kept_after_dhash ?? 0} 帧（去重 ${pct}%），已入库 ${res?.visual_units_persisted ?? 0} 条视觉单元。`;
  } catch (err) {
    manageError.value = String(err?.message || err);
  } finally {
    visualBusyId.value = '';
  }
}

async function exportFeedbackHtml(video) {
  if (!video?.video_id) return;
  manageError.value = '';
  manageNotice.value = '';
  if (props.demoMode) {
    const {getSharedDemoState} = await loadDemoModule();
    const report = getSharedDemoState().feedbackReports?.[video.video_id] || {};
    const escape = value => String(value ?? '').replace(/[&<>"']/g, char => ({ '&': '&amp;', '<': '&lt;', '>': '&gt;', '"': '&quot;', "'": '&#39;' }[char]));
    const clusters = Array.isArray(report.question_clusters) ? report.question_clusters : [];
    const html = '<!doctype html><html lang="zh-CN"><head><meta charset="utf-8"><meta http-equiv="Content-Security-Policy" content="default-src &#39;none&#39;; style-src &#39;unsafe-inline&#39;"><title>观众反馈报告</title></head><body><h1>观众反馈报告</h1><p>观众观点仅作反馈参考，不代表原片事实。</p><p>课程：' + escape(video.title) + '</p>' + clusters.map(cluster => '<article><h2>' + escape(cluster.timestamp_label || '观众反馈主题') + '</h2>' + (cluster.quotes || []).map(quote => '<blockquote>「' + escape(quote.text) + '」</blockquote>').join('') + '</article>').join('') + '</body></html>';
    const blob = new Blob([html], { type: 'text/html;charset=utf-8' });
    const url = URL.createObjectURL(blob);
    const anchor = document.createElement('a');
    anchor.href = url;
    anchor.download = 'feedback-' + video.video_id + '-demo.html';
    anchor.click();
    URL.revokeObjectURL(url);
    manageNotice.value = '已导出「' + video.title + '」观众反馈 HTML 报告。';
    return;
  }
  try {
    if (!props.token) throw new Error('请登录后导出。');
    const report = await apiJson('/creator/watch/videos/' + encodeURIComponent(video.video_id) + '/feedback-report',
      {token: props.token});
    if (report.video_id !== video.video_id || report.source_version !== video.source_version) {
      throw new Error('作品版本已更新，请刷新投稿列表。');
    }
    await downloadFeedbackReport(report, props.token);
    manageNotice.value = '已导出「' + video.title + '」观众反馈报告。';
  } catch (err) {
    manageError.value = err?.status === 404
      ? '当前版本暂无有效报告，请到评论值守生成后再导出。'
      : '导出失败，' + String(err?.message || err);
  }
}

async function loadOutboxDead() {
  outboxLoading.value = true;
  outboxError.value = '';
  try {
    if (props.demoMode || !props.token) {
      outboxDead.value = [
        { id: 'demo-dead-1', event_type: 'COMMENT_NOTIFY', aggregate_id: 'video-demo', failure_count: 3, last_error: '下游暂时不可用', created_at: new Date(Date.now() - 86_400_000).toISOString() },
        { id: 'demo-dead-2', event_type: 'FEEDBACK_INDEX', aggregate_id: 'video-demo', failure_count: 2, last_error: '重试窗口耗尽', created_at: new Date(Date.now() - 172_800_000).toISOString() },
      ];
      return;
    }
    const result = await apiJson('/admin/outbox/dead', { token: props.token });
    outboxDead.value = Array.isArray(result?.items) ? result.items : Array.isArray(result) ? result : [];
  } catch (error) {
    outboxError.value = String(error?.message || error);
  } finally {
    outboxLoading.value = false;
  }
}

async function replayOutboxDead(item) {
  if (!item?.id || replayBusyId.value) return;
  replayBusyId.value = item.id;
  outboxError.value = '';
  outboxNotice.value = '';
  try {
    if (props.demoMode || !props.token) {
      outboxDead.value = outboxDead.value.filter(row => row.id !== item.id);
      outboxNotice.value = '已原子重放体验态死信事件。';
      return;
    }
    await apiJson('/admin/outbox/dead/' + encodeURIComponent(item.id) + '/replay', { token: props.token, method: 'POST' });
    outboxDead.value = outboxDead.value.filter(row => row.id !== item.id);
    outboxNotice.value = '已原子重放死信事件。';
  } catch (error) {
    outboxError.value = String(error?.message || error);
  } finally {
    replayBusyId.value = '';
  }
}

async function loadAdminUsers() {
  adminLoading.value = true;
  adminError.value = '';
  try {
    if (props.demoMode) {
      adminUsers.value = [
        { user_id: 1, username: 'admin_demo', display_name: '平台主管理员', role: 'ADMIN', status: 'ACTIVE' },
        { user_id: 2, username: 'creator_alice', display_name: '架构师 Alice', role: 'USER', status: 'ACTIVE' },
        { user_id: 3, username: 'learner_bob', display_name: '校招冲刺 Bob', role: 'USER', status: 'ACTIVE' },
      ];
      return;
    }
    const res = await apiJson('/admin/users', { token: props.token });
    adminUsers.value = Array.isArray(res?.items) ? res.items : [];
  } catch (err) {
    adminError.value = String(err?.message || err);
  } finally {
    adminLoading.value = false;
  }
}

async function toggleUserRole(user) {
  const nextRole = String(user.role).toUpperCase() === 'ADMIN' ? 'USER' : 'ADMIN';
  adminError.value = '';
  adminNotice.value = '';
  try {
    if (props.demoMode) {
      user.role = nextRole;
      adminNotice.value = `已将 ${user.username} 角色更新为 ${nextRole}（体验模拟）`;
      return;
    }
    await apiJson(`/admin/users/${user.user_id}/role`, {
      token: props.token,
      method: 'POST',
      body: { role: nextRole },
    });
    user.role = nextRole;
    adminNotice.value = `已将 ${user.username} 角色更新为 ${nextRole} 并推进会话版本。`;
  } catch (err) {
    adminError.value = String(err?.message || err);
  }
}

async function disableUserAccount(user) {
  adminError.value = '';
  adminNotice.value = '';
  try {
    if (props.demoMode) {
      user.status = 'DISABLED';
      adminNotice.value = `已停用账号 ${user.username}（体验模拟）`;
      return;
    }
    await apiJson(`/admin/users/${user.user_id}/disable`, {
      token: props.token,
      method: 'POST',
    });
    user.status = 'DISABLED';
    adminNotice.value = `已停用账号 ${user.username} 并立即吊销全部会话。`;
  } catch (err) {
    adminError.value = String(err?.message || err);
  }
}

async function createInviteCode() {
  adminError.value = '';
  adminNotice.value = '';
  try {
    if (props.demoMode) {
      latestInviteCode.value = 'PF-DEMO-2026-INVITE';
      adminNotice.value = '已生成体验邀请码（真实环境由服务端安全随机签发）。';
      return;
    }
    const res = await apiJson('/admin/invites', {
      token: props.token,
      method: 'POST',
      body: { max_uses: Math.max(1, Number(inviteMaxUses.value) || 5) },
    });
    latestInviteCode.value = res?.code || '';
    adminNotice.value = `已签发新邀请码（可用 ${res?.max_uses ?? inviteMaxUses.value} 次）。`;
  } catch (err) {
    adminError.value = String(err?.message || err);
  }
}

watch(() => props.initialTab, next => {
  if (validTabs.value.includes(next) && next !== activeTab.value) {
    activeTab.value = next;
    if (next === 'overview') void loadOverview();
    if (next === 'manage') void loadManageData();
    if (next === 'admin') void loadAdminUsers();
  }
  scrollActiveTabIntoView();
});

watch(activeTab, scrollActiveTabIntoView);

onMounted(() => {
  scrollActiveTabIntoView();
  if (activeTab.value === 'overview') void loadOverview();
  if (activeTab.value === 'manage') void loadManageData();
  if (activeTab.value === 'admin' && isAdmin.value) {
    void loadAdminUsers();
    void loadOutboxDead();
  }
});
</script>

<template>
  <section class="pf-ui-studio" aria-label="创作中心" data-creator-studio>
    <aside class="pf-ui-studio__rail" aria-label="创作中心导航">
      <div class="pf-ui-studio__brand">
        <span class="pf-ui-studio__badge"><Icon name="sparkle" :size="16" /></span>
        <div>
          <strong>创作中心</strong>
          <small>Creator Studio</small>
        </div>
      </div>
      <nav ref="studioNavRef" class="pf-ui-studio__nav">
        <button
          v-for="item in NAV_ITEMS"
          :key="item.id"
          type="button"
          class="pf-ui-studio__tab"
          :class="{ 'is-active': activeTab === item.id }"
          :data-studio-tab="item.id"
          @click="selectTab(item.id)"
        >
          <Icon :name="item.icon" :size="16" />
          <span>{{ item.label }}</span>
        </button>
      </nav>
      <p class="pf-ui-studio__tip muted">{{ currentNav.desc }}</p>
    </aside>

    <div class="pf-ui-studio__main">
      <section v-if="activeTab === 'overview'" class="pf-ui-studio__overview" data-creator-overview>
        <header class="pf-page-bar">
          <div>
            <h1>创作者数据概览</h1>
            <p class="muted">汇总本人公开投稿的播放、点赞、收藏、弹幕、粉丝与待值守评论指标。</p>
          </div>
          <button type="button" class="btn btn-ghost btn-sm" :disabled="overviewLoading" @click="loadOverview">
            <Icon name="refresh" :size="14" />刷新数据
          </button>
        </header>
        <div v-if="overview" class="pf-overview-kpis pf-tabular">
          <div class="panel panel-compact pf-kpi-card"><span>累计播放</span><strong>{{ formatCount(overview.total_plays || 0) }}</strong></div>
          <div class="panel panel-compact pf-kpi-card"><span>累计点赞</span><strong>{{ formatCount(overview.total_likes || 0) }}</strong></div>
          <div class="panel panel-compact pf-kpi-card"><span>累计收藏</span><strong>{{ formatCount(overview.total_favorites || 0) }}</strong></div>
          <div class="panel panel-compact pf-kpi-card"><span>累计弹幕</span><strong>{{ formatCount(overview.total_danmu || 0) }}</strong></div>
          <div class="panel panel-compact pf-kpi-card"><span>粉丝总数</span><strong>{{ formatCount(overview.follower_count || 0) }}</strong></div>
          <button type="button" class="panel panel-compact pf-kpi-card pf-kpi-card--action" data-kpi-jump-watch @click="selectTab('watch')">
            <span>待值守评论 ↗</span>
            <strong>{{ overview.pending_watch_comments ?? overview.pending_watch_items ?? 0 }}</strong>
          </button>
        </div>

        <section v-if="trendBars.length" class="panel panel-compact pf-trend-card" data-creator-daily-trend>
          <div class="pf-subcard__head">
            <h3>近 7 天播放与互动趋势</h3>
            <div class="pf-view-switch" role="group" aria-label="趋势指标">
              <button v-for="item in [{ id: 'plays', label: '播放' }, { id: 'danmu', label: '弹幕' }, { id: 'comments', label: '评论' }]" :key="item.id" type="button" class="pf-view-switch__btn" :class="{ 'is-active': trendMetric === item.id }" @click="trendMetric = item.id">{{ item.label }}</button>
            </div>
          </div>
          <div class="pf-trend-bars pf-tabular" role="list" aria-label="近7天播放趋势">
            <div v-for="bar in trendBars" :key="bar.date" class="pf-trend-col" role="listitem">
              <span class="pf-trend-val">{{ bar.metricValue }}</span>
              <div class="pf-trend-track">
                <span class="pf-trend-fill" :style="{ height: `${bar.heightPct}%` }" :title="`${bar.date}: 播放 ${bar.plays} · 弹幕 ${bar.danmu} · 评论 ${bar.comments}`"></span>
              </div>
              <span class="pf-trend-date muted">{{ bar.shortDate }}</span>
            </div>
          </div>
        </section>
        <section v-if="overview?.top_videos?.length" class="panel panel-compact">
          <h3>热门投稿排行</h3>
          <div class="pf-ui-manage-list">
            <article v-for="(v, idx) in overview.top_videos" :key="v.video_id" class="pf-ui-manage-row">
              <span class="pf-badge pf-badge--brand pf-tabular">#{{ idx + 1 }}</span>
              <div class="pf-ui-manage-row__info">
                <strong class="pf-ui-manage-row__title" @click="emit('open-workbench', v)">{{ v.title }}</strong>
                <span class="muted pf-tabular">播放 {{ formatCount(v.play_count || 0) }} · 弹幕 {{ formatCount(v.danmu_count || 0) }} · 点赞 {{ formatCount(v.like_count || 0) }}</span>
              </div>
              <button type="button" class="btn btn-ghost btn-sm" @click="emit('open-workbench', v)">打开精读</button>
            </article>
          </div>
        </section>
      </section>

      <CommentWatchWorkbench
        v-else-if="activeTab === 'watch'"
        :key="'studio-watch-' + demoMode"
        :token="token"
        :demo-mode="demoMode"
      />

      <section v-else-if="activeTab === 'manage'" class="pf-ui-studio__manage" data-creator-manage>
        <header class="pf-page-bar">
          <div>
            <h1>投稿与频道管理</h1>
            <p class="muted">管理自己的音频和视频。草稿仅自己可见，可以继续编辑或预览。</p>
          </div>
          <button v-if="token && !demoMode" type="button" class="btn btn-primary btn-sm"
            data-create-submission @click="emit('open-submission')"><Icon name="upload" :size="14" />上传音视频</button>
          <button type="button" class="btn btn-ghost btn-sm" :disabled="manageLoading" @click="loadManageData">
            <Icon name="refresh" :size="14" />刷新列表
          </button>
        </header>

        <p v-if="manageError" class="message alert-error" role="alert"><Icon name="alert" /><span>{{ manageError }}</span></p>
        <p v-if="manageNotice" class="message alert-success" role="status"><Icon name="check" /><span>{{ manageNotice }}</span></p>

        <div v-if="manageLoading" class="panel muted">正在加载作品…</div>
        <div v-else-if="!myVideos.length" class="panel muted">还没有投稿。上传 MP3 或 MP4 后，可以在这里管理作品。</div>
        <div v-else class="pf-ui-manage-list">
          <article v-for="video in myVideos" :key="video.video_id" class="pf-ui-manage-row">
            <span
              v-if="video.cover_sprite?.sprite_url"
              class="pf-ui-manage-thumb pf-ui-manage-thumb--sprite"
              :style="{
                backgroundImage: `url(${video.cover_sprite.sprite_url})`,
                backgroundSize: `${(video.cover_sprite.sprite_cols || 1) * 100}% ${(video.cover_sprite.sprite_rows || 1) * 100}%`,
                backgroundPosition: `${(video.cover_sprite.sprite_cols || 1) > 1 ? ((video.cover_sprite.sprite_col || 0) / (video.cover_sprite.sprite_cols - 1)) * 100 : 0}% ${(video.cover_sprite.sprite_rows || 1) > 1 ? ((video.cover_sprite.sprite_row || 0) / (video.cover_sprite.sprite_rows - 1)) * 100 : 0}%`,
              }"
              @click="openSubmission(video)"
            ></span>
            <img v-else-if="video.cover_url" :src="video.cover_url" :alt="video.title" class="pf-ui-manage-thumb" loading="lazy" @click="openSubmission(video)" />
            <div class="pf-ui-manage-row__info">
              <div class="pf-ui-manage-row__head">
                <strong class="pf-ui-manage-row__title" @click="openSubmission(video)">{{ video.title }}</strong>
                <span class="pf-badge" :class="video.status === 'PUBLISHED' ? 'pf-badge--ok' : 'pf-badge--muted'">
                  {{ video.status === 'PUBLISHED' ? '已发布' : '草稿' }}
                </span>
              </div>
              <span class="muted pf-tabular">
                {{ video.media_kind === 'MP3' ? '音频' : '视频' }} · {{ formatDuration(video.duration_ms || 0) }} · 播放 {{ formatCount(video.play_count || 0) }} · 弹幕 {{ formatCount(video.danmu_count || 0) }} · 评论 {{ formatCount(video.comment_count || 0) }}
              </span>
            </div>
            <div class="pf-ui-manage-row__actions">
              <label class="pf-ui-manage-select">
                <span>频道</span>
                <select
                  :value="video.channel_slug || ''"
                  :disabled="savingChannelId === video.video_id"
                  :aria-label="`设置 ${video.title} 的频道`"
                  @change="bindChannel(video, $event.target.value)"
                >
                  <option value="" disabled>选择频道</option>
                  <option v-for="ch in channels" :key="ch.slug" :value="ch.slug">{{ ch.name }}</option>
                </select>
              </label>
              <button
                v-if="video.media_kind !== 'MP3'"
                type="button"
                class="btn btn-ghost btn-sm"
                :disabled="visualBusyId === video.video_id"
                @click="extractVisualKeyframes(video)"
              >
                <Icon name="layers" :size="14" />{{ visualBusyId === video.video_id ? '索引中…' : '关键帧索引' }}
              </button>
              <button
                v-if="video.status === 'PUBLISHED'"
                type="button"
                class="btn btn-ghost btn-sm"
                :data-index-gap-btn="video.video_id"
                :aria-expanded="indexGapMap[video.video_id]?.open ? 'true' : 'false'"
                @click="checkIndexGap(video)"
              >
                <Icon name="shield" :size="14" />{{ indexGapMap[video.video_id]?.loading ? '体检中…' : '检索索引体检' }}
              </button>
              <button
                v-if="video.status === 'PUBLISHED'"
                type="button"
                class="btn btn-ghost btn-sm"
                @click="exportFeedbackHtml(video)"
              >
                <Icon name="download" :size="14" />反馈 HTML
              </button>
              <button v-if="video.status === 'DRAFT'" type="button" class="btn btn-ghost btn-sm" :aria-expanded="expandedCaptionId === video.video_id" @click="toggleCaptionImport(video)">字幕导入</button>
              <button type="button" class="btn btn-ghost btn-sm" @click="openSubmission(video)">{{ video.status === 'DRAFT' ? '继续编辑' : '打开精读' }}</button>
            </div>
            <section
              v-if="indexGapMap[video.video_id]?.open"
              class="pf-index-gap-panel"
              :data-index-gap-panel="video.video_id"
              aria-label="检索索引体检详情"
            >
              <header class="pf-index-gap-panel__head">
                <strong>检索索引体检</strong>
                <span v-if="indexGapMap[video.video_id]?.data" class="pf-badge pf-badge--neutral">
                  命名空间：{{ indexGapMap[video.video_id].data.active_namespace }}
                </span>
                <span
                  v-if="indexGapMap[video.video_id]?.data"
                  class="pf-badge"
                  :class="indexGapMap[video.video_id].data.needs_repair ? 'pf-badge--warn' : 'pf-badge--ok'"
                >
                  {{ indexGapMap[video.video_id].data.needs_repair ? '需要补建' : '索引健康' }}
                </span>
              </header>
              <p v-if="indexGapMap[video.video_id]?.loading" class="muted" role="status">正在核对索引覆盖与孤儿记录…</p>
              <p v-else-if="indexGapMap[video.video_id]?.error" class="message alert-error" role="alert">{{ indexGapMap[video.video_id].error }}</p>
              <template v-else-if="indexGapMap[video.video_id]?.data">
                <div class="pf-index-gap-grid pf-tabular">
                  <span>合格段数 <strong>{{ indexGapMap[video.video_id].data.eligible_segments }}</strong></span>
                  <span>已索引数 <strong>{{ indexGapMap[video.video_id].data.indexed_segments }}</strong></span>
                  <span>缺失数 <strong>{{ indexGapMap[video.video_id].data.missing_segments }}</strong></span>
                  <span>孤儿数 <strong>{{ indexGapMap[video.video_id].data.orphan_segments }}</strong></span>
                </div>
                <div v-if="indexGapMap[video.video_id].data.reason_codes?.length" class="pf-index-gap-reasons">
                  <span
                    v-for="code in indexGapMap[video.video_id].data.reason_codes"
                    :key="code"
                    class="pf-badge pf-badge--neutral"
                  >
                    {{ formatIndexReason(code) }}
                  </span>
                </div>
                <p v-if="demoMode || indexGapMap[video.video_id].data.is_demo" class="muted" data-index-gap-demo-note>
                  演示态仅展示模拟体检，真实补建由自部署 Worker 幂等执行。
                </p>
                <div v-else-if="indexGapMap[video.video_id].data.needs_repair" class="pf-inline-actions">
                  <button
                    type="button"
                    class="btn btn-primary btn-sm"
                    :disabled="indexGapMap[video.video_id].repairing"
                    :data-index-repair-btn="video.video_id"
                    @click="triggerIndexRepair(video)"
                  >
                    {{ indexGapMap[video.video_id].repairing ? '提交补建中…' : '异步补建索引' }}
                  </button>
                  <small class="muted">幂等异步任务，重复触发不会重复写入向量。</small>
                </div>
                <p v-if="indexGapMap[video.video_id].repairError" class="message alert-error" role="alert">
                  {{ indexGapMap[video.video_id].repairError }}
                </p>
                <p v-if="indexGapMap[video.video_id].repairResult" class="message alert-success" role="status" data-index-repair-result>
                  {{ indexGapMap[video.video_id].repairResult.message }}
                </p>
              </template>
            </section>
            <CaptionImportPanel
              v-if="video.status === 'DRAFT' && expandedCaptionId === video.video_id"
              :video="video"
              :token="token"
              :demo-mode="demoMode"
              @imported="loadManageData"
            />
            <p v-else-if="video.status === 'PUBLISHED'" class="muted" data-caption-readonly>已发布稿件字幕只读，请在新草稿中导入替换。</p>
          </article>
        </div>
        <!-- S14: 课程多 P 合集 CRUD 管理 -->
        <section class="panel panel-compact pf-series-manager" data-creator-series-manager>
          <div class="pf-subcard__head">
            <h3>多 P 课程合集管理（{{ mySeries.length }}）</h3>
            <span class="muted">将多节公开课编排为分 P 连续播放合集</span>
          </div>
          <form class="pf-series-create-form" @submit.prevent="createCreatorSeries">
            <div class="pf-series-create-form__inputs">
              <input v-model="newSeriesTitle" type="text" maxlength="120" placeholder="输入新合集名称（如：高并发存储专题）" aria-label="新合集名称" data-series-title-input />
              <input v-model="newSeriesDesc" type="text" maxlength="240" placeholder="合集简介（选填）" aria-label="合集简介" />
              <button type="submit" class="btn btn-primary btn-sm" :disabled="seriesBusy || !newSeriesTitle.trim()" data-series-create-btn>
                <Icon name="plus" :size="14" />新建合集
              </button>
            </div>
            <div v-if="publishedVideos.length" class="pf-series-video-picks">
              <span class="muted">勾选纳入本合集的课程：</span>
              <label v-for="v in publishedVideos" :key="`pick-${v.video_id}`" class="pf-series-pick-chip">
                <input type="checkbox" :checked="selectedSeriesVideoIds.includes(v.video_id)" @change="toggleSeriesVideo(v.video_id)" />
                <span>{{ String(v.title || '').slice(0, 18) }}</span>
              </label>
            </div>
          </form>
          <div v-if="mySeries.length" class="pf-ui-manage-list">
            <article v-for="s in mySeries" :key="s.series_id" class="pf-ui-manage-row">
              <div class="pf-ui-manage-row__info">
                <strong>{{ s.title }}</strong>
                <span class="muted pf-tabular">{{ s.video_count || s.items?.length || 0 }} 集 · {{ s.description || '无简介' }}</span>
              </div>
              <button type="button" class="btn btn-danger-ghost btn-sm" :disabled="seriesBusy" @click="deleteCreatorSeries(s)">删除合集</button>
            </article>
          </div>
        </section>
      </section>

      <section v-else-if="activeTab === 'admin' && isAdmin" class="pf-ui-studio__admin" data-creator-admin>
        <header class="pf-page-bar">
          <div>
            <h1>多管理员 RBAC 与邀请码管理</h1>
            <p class="muted">管理团队角色（含最后一名活跃管理员防降级红线）、即时停用吊销会话，以及按次签发注册邀请码。</p>
          </div>
          <button type="button" class="btn btn-ghost btn-sm" :disabled="adminLoading" @click="loadAdminUsers">
            <Icon name="refresh" :size="14" />刷新账号
          </button>
        </header>

        <p v-if="adminError" class="message alert-error" role="alert"><Icon name="alert" /><span>{{ adminError }}</span></p>
        <p v-if="adminNotice" class="message alert-success" role="status"><Icon name="check" /><span>{{ adminNotice }}</span></p>

        <div class="panel panel-compact pf-ui-invite-box">
          <div class="pf-ui-invite-box__row">
            <label class="pf-ui-manage-select">
              <Icon name="key" :size="15" />
              <span>邀请码可用次数</span>
              <input v-model.number="inviteMaxUses" type="number" min="1" max="100" class="pf-ui-invite-input" />
            </label>
            <button type="button" class="btn btn-primary btn-sm" @click="createInviteCode">签发注册邀请码</button>
            <code v-if="latestInviteCode" class="pf-ui-invite-code">{{ latestInviteCode }}</code>
            <button v-if="latestInviteCode" type="button" class="btn btn-ghost btn-sm" @click="copyInviteCode">
              {{ inviteCopied ? '✓ 已复制' : '复制邀请码' }}
            </button>
          </div>
        </div>

        <div v-if="adminLoading" class="panel muted">正在拉取账号列表…</div>
        <div v-else class="pf-ui-manage-list">
          <article v-for="u in adminUsers" :key="u.user_id" class="pf-ui-manage-row">
            <div class="pf-ui-manage-row__info">
              <div class="pf-ui-manage-row__head">
                <strong>{{ u.display_name || u.username }}</strong>
                <span class="muted">@{{ u.username }}</span>
                <span class="pf-badge" :class="u.role === 'ADMIN' ? 'pf-badge--brand' : 'pf-badge--muted'">{{ u.role }}</span>
                <span class="pf-badge" :class="u.status === 'ACTIVE' ? 'pf-badge--ok' : 'pf-badge--conflict'">{{ u.status }}</span>
              </div>
            </div>
            <div class="pf-ui-manage-row__actions">
              <button
                v-if="confirmActionKey === `role:${u.user_id}`"
                type="button"
                class="btn btn-primary btn-sm"
                @click="confirmActionKey = ''; toggleUserRole(u)"
              >
                确认{{ u.role === 'ADMIN' ? '降级' : '升权' }}
              </button>
              <button
                v-else
                type="button"
                class="btn btn-ghost btn-sm"
                :disabled="u.status !== 'ACTIVE'"
                @click="confirmActionKey = `role:${u.user_id}`"
              >
                {{ u.role === 'ADMIN' ? '降为普通用户' : '升为管理员' }}
              </button>
              <button
                v-if="confirmActionKey === `disable:${u.user_id}`"
                type="button"
                class="btn btn-danger btn-sm"
                @click="confirmActionKey = ''; disableUserAccount(u)"
              >
                确认停用
              </button>
              <button
                v-else
                type="button"
                class="btn btn-danger-ghost btn-sm"
                :disabled="u.status !== 'ACTIVE'"
                @click="confirmActionKey = `disable:${u.user_id}`"
              >
                停用账号
              </button>
            </div>
          </article>
        </div>
        <section class="panel panel-compact pf-outbox-dead" data-outbox-dead-panel>
          <div class="pf-subcard__head">
            <div><h3>Outbox 死信队列</h3><p class="muted">管理员可查看失败事件并执行一次原子重放。</p></div>
            <button type="button" class="btn btn-ghost btn-sm" :disabled="outboxLoading" @click="loadOutboxDead"><Icon name="refresh" :size="14" />刷新</button>
          </div>
          <p v-if="outboxError" class="message alert-error" role="alert">{{ outboxError }}</p>
          <p v-if="outboxNotice" class="message alert-success" role="status">{{ outboxNotice }}</p>
          <p v-if="outboxLoading" class="muted">正在拉取死信队列…</p>
          <p v-else-if="!outboxDead.length" class="muted">当前没有待处理死信。</p>
          <div v-else class="pf-ui-manage-list">
            <article v-for="item in outboxDead" :key="item.id" class="pf-ui-manage-row" data-outbox-dead-item>
              <div class="pf-ui-manage-row__info"><strong>{{ item.event_type || item.type || 'OUTBOX_EVENT' }}</strong><span class="muted pf-tabular">{{ item.aggregate_id || item.id }} · 失败 {{ item.failure_count ?? item.attempts ?? 0 }} 次</span><small class="muted">{{ item.last_error || '未记录错误' }}</small></div>
              <button type="button" class="btn btn-primary btn-sm" :disabled="replayBusyId === item.id" @click="replayOutboxDead(item)">{{ replayBusyId === item.id ? '重放中…' : '原子重放' }}</button>
            </article>
          </div>
        </section>
      </section>

      <TraceStudioView
        v-else
        :key="'studio-trace-' + demoMode"
        :token="token"
        :demo-mode="demoMode"
        :initial-attempt-id="initialAttemptId"
        @open-assistant="emit('open-assistant')"
      />
    </div>
  </section>
</template>
