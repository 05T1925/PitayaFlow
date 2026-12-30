<script setup>
import {computed, onBeforeUnmount, onMounted, ref, watch} from 'vue';
import Icon from '../../Icon.vue';
import {formatDateTime} from '../../lib/format.js';
import FeedbackCounts from './FeedbackCounts.vue';
import {useCommentWatch} from './useCommentWatch.js';
import {AUDIENCE_OPINION_DISCLAIMER} from '../shared/disclaimers.js';

const props = defineProps({
  token: { type: String, default: '' },
  demoMode: { type: Boolean, default: false },
});

const watchState = useCommentWatch({
  getToken: () => props.token,
  isDemo: () => props.demoMode,
});

const LANES = [
  { id: 'ALL', label: '全部队列' },
  { id: 'NEEDS_REPLY', label: '需回复' },
  { id: 'PRAISE_FAST', label: '夸奖快通道' },
  { id: 'CHATTER', label: '闲聊清理' },
  { id: 'GUARD_BLOCKED', label: '安全拦截' },
  { id: 'AUTO_IGNORED', label: '已自动清理' },
];

const LANE_ZH = {
  NEEDS_REPLY: '需回复',
  PRAISE_FAST: '夸奖快通道',
  CHATTER: '闲聊清理',
  GUARD_BLOCKED: '安全拦截',
  AUTO_IGNORED: '已自动清理',
};

const STATUS_ZH = {
  PENDING: '待处理',
  APPROVED: '已通过',
  IGNORED: '已忽略',
  BLOCKED: '已拦截',
  UNDONE: '已撤销',
};

const DRAFT_SOURCE_META = {
  MODEL_GENERATED: { label: '模型拟稿', tone: 'pf-badge--brand' },
  TEMPLATE_FALLBACK: { label: '模板草稿', tone: 'pf-badge--warn' },
  MANUAL_EDITED: { label: '人工修订', tone: 'pf-badge--ok' },
};

const REASON_ZH = {
  AUDIENCE_QUESTION: '观众技术提问',
  TECHNICAL_OR_LEARNING_INQUIRY: '学习细节追问',
  CORRECTION_FEEDBACK: '勘误/纠错反馈',
  NEEDS_CREATOR_VERIFICATION: '需创作者核实',
  NEGATIVE_SENTIMENT: '负向体验反馈',
  QUALITY_OR_EXPERIENCE_CONCERN: '画质或体验反馈',
  MIXED_WITH_PRAISE: '含表扬的复合意见',
  CONSTRUCTIVE_CAVEAT: '建设性改进建议',
  CREATOR_REVIEW_RECOMMENDED: '建议创作者审阅',
  GENERAL_SUBSTANTIVE_COMMENT: '常规实质评论',
  PURE_PRAISE_OR_BOOKMARK: '纯表扬/三连收藏',
  TEMPLATE_REPLY_READY: '模板快通就绪',
  LOW_SIGNAL_CHATTER: '低信号闲聊',
  CANDIDATE_FOR_BATCH_IGNORE: '建议批量忽略',
  AUTO_CLEARED_CHATTER: '已自动清理闲聊',
  PROMPT_INJECTION: '疑似提示注入',
  PROMPT_INJECTION_DETECTED: '检测到提示词注入',
  SHORT_LINK_DETECTED: '检测到短链引流',
  OBFUSCATED_URL_DETECTED: '检测到混淆外链',
  EXTERNAL_URL_DETECTED: '检测到外部引流链接',
  EXTERNAL_SPAM_LINK: '异常外链引流',
  TRAFFIC_DIVERSION_DETECTED: '检测到私域引流广告',
  AUTO_BLOCKED_BY_GUARD: '安全守卫自动拦截',
  GUARD_POLICY_MATCH: '触发安全守卫策略',
};

const GUARD_FLAG_ZH = {
  PROMPT_INJECTION: '疑似提示注入',
  SHORT_LINK: '短链引流',
  OBFUSCATED_URL: '混淆外链',
  URL_LINK: '外部引流链接',
  SUSPICIOUS_URL: '可疑外链',
  TRAFFIC_DIVERSION: '私域引流',
};

const focusedItemId = ref('');

const laneCounts = computed(() => {
  const counts = {
    ALL: watchState.items.value.length,
    NEEDS_REPLY: 0,
    PRAISE_FAST: 0,
    CHATTER: 0,
    GUARD_BLOCKED: 0,
    AUTO_IGNORED: 0,
  };
  for (const item of watchState.items.value) {
    if (Object.prototype.hasOwnProperty.call(counts, item.lane)) {
      counts[item.lane] += 1;
    }
  }
  return counts;
});

const undoProgressPct = computed(() => {
  const left = Number(watchState.undoRemainingMs.value) || 0;
  return Math.min(100, Math.max(0, (left / 10_000) * 100));
});

const selectablePendingIds = computed(() =>
  watchState.filteredItems.value
    .filter(item => !item.needs_review && item.status === 'PENDING' && item.lane !== 'GUARD_BLOCKED')
    .slice(0, 100)
    .map(item => item.item_id),
);

const focusedItem = computed(() => {
  const list = watchState.filteredItems.value;
  if (!list.length) return null;
  return list.find(item => item.item_id === focusedItemId.value) || list[0];
});

function draftSourceMeta(item) {
  const source = item?.draft_source;
  if (!source || !Object.prototype.hasOwnProperty.call(DRAFT_SOURCE_META, source)) return null;
  return { code: source, ...DRAFT_SOURCE_META[source] };
}

function switchLane(lane) {
  watchState.activeLane.value = lane;
  watchState.selectedIds.value = [];
}

function toggleSelectAll() {
  if (watchState.selectedIds.value.length === selectablePendingIds.value.length && selectablePendingIds.value.length > 0) {
    watchState.selectedIds.value = [];
  } else {
    watchState.selectedIds.value = [...selectablePendingIds.value];
  }
}

function toggleSelect(itemId) {
  if (watchState.selectedIds.value.includes(itemId)) {
    watchState.selectedIds.value = watchState.selectedIds.value.filter(id => id !== itemId);
  } else {
    watchState.selectedIds.value = [...watchState.selectedIds.value, itemId];
  }
}

function selectVideo(videoId) {
  if (watchState.busy.value) return;
  void watchState.loadItems(videoId);
  void watchState.loadFeedbackReport(videoId);
}

function moveFocus(delta) {
  const list = watchState.filteredItems.value;
  if (!list.length) return;
  const currentIdx = Math.max(0, list.findIndex(item => item.item_id === focusedItemId.value));
  const nextIdx = Math.max(0, Math.min(list.length - 1, currentIdx + delta));
  focusedItemId.value = list[nextIdx].item_id;
}

function isTypingTarget(target) {
  const tag = target?.tagName;
  return tag === 'INPUT' || tag === 'TEXTAREA' || tag === 'SELECT' || target?.isContentEditable === true;
}

function onKeydown(event) {
  if (event.defaultPrevented || event.isComposing) return;
  if (event.ctrlKey || event.metaKey || event.altKey || isTypingTarget(event.target)) return;
  const key = String(event.key || '').toLowerCase();
  if (key === 'j') {
    event.preventDefault();
    moveFocus(1);
    return;
  }
  if (key === 'k') {
    event.preventDefault();
    moveFocus(-1);
    return;
  }
  if (key === 'z') {
    if (watchState.pendingUndo.value && !watchState.busy.value) {
      event.preventDefault();
      void watchState.undoPendingBatch();
    }
    return;
  }
  const active = focusedItem.value;
  if (!active || watchState.busy.value) return;
  if (key === 'a') {
    if (active.needs_review || active.status !== 'PENDING' || active.lane === 'GUARD_BLOCKED') return;
    const reply = watchState.draftMap.value[active.item_id];
    if (!reply?.trim()) return;
    event.preventDefault();
    void watchState.executeBatch('APPROVE', [active.item_id], reply);
  } else if (key === 'i') {
    if (active.status !== 'PENDING' || active.lane === 'GUARD_BLOCKED') return;
    event.preventDefault();
    void watchState.executeBatch('IGNORE', [active.item_id]);
  }
}

watch(watchState.selectedVideoId, () => {
  focusedItemId.value = '';
});

watch(watchState.filteredItems, list => {
  if (!list.length) return;
  if (!list.some(item => item.item_id === focusedItemId.value)) {
    focusedItemId.value = list[0].item_id;
  }
}, { immediate: true });

onMounted(() => {
  window.addEventListener('keydown', onKeydown);
  watchState.restorePendingUndo();
  void watchState.loadPortal();
});

onBeforeUnmount(() => {
  window.removeEventListener('keydown', onKeydown);
});
</script>

<template>
  <section class="pf-watch" aria-label="创作者评论值守工作台" data-comment-watch>
    <header class="pf-page-bar">
      <div>
        <h1>创作者评论值守</h1>
        <p class="muted">先看观众的问题，再处理表扬和闲聊。发布或忽略后，10 秒内可撤销。</p>
      </div>
      <div class="pf-watch-head-right">
        <div class="pf-watch-shortcuts" data-watch-shortcuts-hint aria-label="快捷键操作提示">
          <Icon name="keyboard" :size="13" />
          <span><kbd>J</kbd>/<kbd>K</kbd> 切换</span>
          <span><kbd>A</kbd> 通过</span>
          <span><kbd>I</kbd> 忽略</span>
          <span><kbd>Z</kbd> 撤销</span>
        </div>
        <div class="pf-watch-kpis pf-tabular">
          <span class="pf-badge pf-badge--neutral" data-kpi-videos>值守视频 {{ watchState.portal.value.total_videos }}</span>
          <span class="pf-badge pf-badge--brand" data-kpi-pending>待处理 {{ watchState.portal.value.total_pending }}</span>
          <span class="pf-badge pf-badge--ok" data-kpi-praise>夸奖快通 {{ watchState.portal.value.total_praise_fast }}</span>
          <span
            class="pf-badge"
            :class="watchState.portal.value.total_blocked > 0 ? 'pf-badge--conflict' : 'pf-badge--neutral'"
            data-kpi-blocked
          >
            安全拦截 {{ watchState.portal.value.total_blocked }}
          </span>
        </div>
      </div>
    </header>

    <p v-if="watchState.errorText.value" class="message alert-error" role="alert">
      <Icon name="alert" /><span>{{ watchState.errorText.value }}</span>
    </p>
    <p v-if="watchState.noticeText.value" class="message alert-success" role="status">
      <Icon name="check" /><span>{{ watchState.noticeText.value }}</span>
    </p>

    <!-- 多视频门户概览卡片 -->
    <div class="pf-portal-grid" aria-label="值守视频概览">
      <article
        v-for="video in watchState.portal.value.videos"
        :key="video.video_id"
        class="pf-portal-card"
        :class="{ 'is-active': watchState.selectedVideoId.value === video.video_id }"
        :data-portal-video="video.video_id"
        @click="selectVideo(video.video_id)"
      >
        <div class="pf-portal-card__top">
          <button type="button" class="pf-link-btn watch-title" :disabled="watchState.busy.value" @click.stop="selectVideo(video.video_id)">
            {{ video.title }}
          </button>
          <span class="pf-badge pf-badge--neutral pf-tabular">v{{ video.source_version }}</span>
        </div>
        <div class="pf-portal-card__counts pf-tabular">
          <span>待处理 {{ video.pending_count ?? 0 }}</span>
          <span>需回复 {{ video.needs_reply_count ?? 0 }}</span>
          <span>夸奖快通 {{ video.praise_fast_count ?? 0 }}</span>
          <span>闲聊 {{ video.chatter_count ?? 0 }}</span>
          <span :class="(video.blocked_count || 0) > 0 ? 'pf-text-conflict' : 'pf-text-neutral'" :data-portal-blocked="video.video_id">
            拦截 {{ video.blocked_count ?? 0 }}
          </span>
        </div>
        <div class="pf-portal-card__foot" @click.stop>
          <label class="pf-toggle-inline">
            <input
              type="checkbox"
              :checked="video.auto_clear_chatter"
              @change="watchState.toggleAutoClearChatter(video)"
            />
            <span>自动清理低信号闲聊</span>
          </label>
        </div>
      </article>
    </div>

    <!-- 单视频值守队列 + 观众反馈报告 -->
    <p v-if="watchState.loading.value" role="status" class="muted">正在载入评论…</p>
    <div v-else-if="!watchState.portal.value.videos.length && !watchState.errorText.value" class="panel pf-empty-inline">
      <strong>还没有已发布的视频</strong>
      <p class="muted">发布作品后，观众的新评论会出现在这里。私有资料不会进入值守列表。</p>
    </div>
    <div v-if="watchState.selectedVideoId.value" class="pf-watch-layout">
      <section class="panel pf-watch-inbox" aria-label="评论分流审核队列">
        <div class="pf-lane-tabs" role="tablist" aria-label="评论通道筛选">
          <button
            v-for="lane in LANES"
            :key="lane.id"
            type="button"
            role="tab"
            class="pf-chip-btn pf-tabular"
            :class="{ 'is-active': watchState.activeLane.value === lane.id }"
            :aria-selected="watchState.activeLane.value === lane.id ? 'true' : 'false'"
            :data-watch-lane="lane.id"
            @click="switchLane(lane.id)"
          >
            {{ lane.label }} ({{ laneCounts[lane.id] ?? 0 }})
          </button>
        </div>

        <div
          v-if="Array.isArray(watchState.focusFilterItemIds.value)"
          class="pf-focus-queue-bar"
          role="status"
          data-focus-queue-filter
        >
          <span>
            已按聚焦问题「<strong>{{ watchState.focusFilterQuery.value }}</strong>」筛选左侧值守队列（当前匹配
            <strong class="pf-tabular">{{ watchState.filteredItems.value.length }}</strong> 条）
          </span>
          <button
            type="button"
            class="btn btn-ghost btn-sm"
            data-clear-focus-filter
            @click="watchState.clearFocusQueueFilter()"
          >
            清除聚焦筛选
          </button>
        </div>

        <p v-if="watchState.items.value.length >= 200" class="muted">本页显示最近 200 条，优先列出待处理评论。处理后会补入更早的评论。</p>
        <div class="pf-batch-bar">
          <label class="pf-toggle-inline">
            <input
              type="checkbox"
              :checked="selectablePendingIds.length > 0 && watchState.selectedIds.value.length === selectablePendingIds.length"
              :disabled="!selectablePendingIds.length"
              data-select-all-watch
              @change="toggleSelectAll"
            />
            <span>选择本页待处理，最多 100 条（已选 <strong class="pf-tabular">{{ watchState.selectedIds.value.length }}</strong> 条）</span>
          </label>
          <div class="pf-inline-actions">
            <button
              type="button"
              class="btn btn-primary btn-sm"
              :disabled="watchState.busy.value || !watchState.selectedIds.value.length"
              data-batch-approve
              @click="watchState.executeBatch('APPROVE')"
            >
              <Icon name="check" :size="14" />批量通过并发布回复
            </button>
            <button
              type="button"
              class="btn btn-sm"
              :disabled="watchState.busy.value || !watchState.selectedIds.value.length"
              data-batch-ignore
              @click="watchState.executeBatch('IGNORE')"
            >
              批量忽略
            </button>
          </div>
        </div>

        <div v-if="!watchState.filteredItems.value.length" class="pf-empty-inline">
          <p class="muted">当前通道下暂无评论条目。</p>
        </div>

        <div v-else class="pf-watch-items">
          <article
            v-for="item in watchState.filteredItems.value"
            :key="item.item_id"
            class="pf-watch-card"
            :class="[
              `is-lane-${String(item.lane || '').toLowerCase()}`,
              `is-status-${String(item.status || '').toLowerCase()}`,
              { 'is-focused': focusedItem?.item_id === item.item_id },
            ]"
            :data-watch-item="item.item_id"
            :data-watch-focused="focusedItem?.item_id === item.item_id ? 'true' : 'false'"
            @click="focusedItemId = item.item_id"
          >
            <div class="pf-watch-card__head">
              <input
                type="checkbox"
                :checked="watchState.selectedIds.value.includes(item.item_id)"
                :disabled="item.needs_review || item.status !== 'PENDING' || item.lane === 'GUARD_BLOCKED' || (watchState.selectedIds.value.length >= 100 && !watchState.selectedIds.value.includes(item.item_id))"
                :aria-label="`勾选评论 ${item.item_id}`"
                @change="toggleSelect(item.item_id)"
              />
              <strong>{{ item.comment_author_name || '观众' }}</strong>
              <span
                v-if="typeof item.priority_score === 'number'"
                class="pf-badge pf-tabular"
                :class="item.priority_score >= 80 ? 'pf-badge--conflict' : item.priority_score >= 60 ? 'pf-badge--brand' : 'pf-badge--muted'"
                data-priority-score
              >
                {{ item.priority_score >= 80 ? 'P0 急' : item.priority_score >= 60 ? 'P1 高' : '常规' }} {{ item.priority_score }}
              </span>
              <span
                v-if="item.risk_reason && item.risk_reason !== 'NONE'"
                class="pf-badge pf-badge--conflict"
                data-risk-reason
              >
                风险：{{ REASON_ZH[item.risk_reason] || GUARD_FLAG_ZH[item.risk_reason] || item.risk_reason }}
              </span>
              <span class="pf-badge pf-badge--neutral">{{ LANE_ZH[item.lane] || item.lane }}</span>
              <span class="pf-badge" :class="`pf-badge--status-${String(item.status || '').toLowerCase()}`">
                {{ STATUS_ZH[item.status] || item.status }}
              </span>
              <span
                v-if="!item.needs_review && draftSourceMeta(item)"
                class="pf-badge"
                :class="draftSourceMeta(item).tone"
                :data-draft-source="draftSourceMeta(item).code"
              >
                {{ draftSourceMeta(item).label }}
              </span>
            </div>

            <div class="pf-reason-row">
              <span v-if="item.primary_reason" class="pf-badge pf-badge--brand" data-primary-reason>
                主理由：{{ REASON_ZH[item.primary_reason] || item.primary_reason }}
              </span>
              <span v-if="item.secondary_reason" class="pf-badge pf-badge--accent" data-secondary-reason>
                次理由：{{ REASON_ZH[item.secondary_reason] || item.secondary_reason }}
              </span>
              <span
                v-for="flag in item.guard_flags || []"
                :key="flag"
                class="pf-badge pf-badge--conflict"
                data-guard-flag
              >
                <Icon name="shield" :size="11" />守卫拦截 · {{ GUARD_FLAG_ZH[flag] || flag }}<span class="sr-only"> ({{ flag }})</span>
              </span>
            </div>

            <p class="pf-watch-card__body">{{ item.comment_body }}</p>
            <small v-if="item.comment_revision" class="muted pf-tabular">原评论 v{{ item.comment_revision }}</small>
            <p v-if="item.needs_review && item.status === 'PENDING'" class="message" role="status" data-review-required>
              草稿无法对应当前原文。请先重新拟稿，再核对回复。
            </p>

            <div v-if="item.lane !== 'GUARD_BLOCKED'" class="pf-watch-card__draft">
              <label class="field">
                {{ item.status === 'APPROVED' ? '已发布回复' : item.lane === 'PRAISE_FAST' ? '表扬回复模板，可编辑' : '填写回复' }}
                <textarea
                  v-model="watchState.draftMap.value[item.item_id]"
                  rows="2"
                  maxlength="1000"
                  :disabled="item.needs_review || item.status !== 'PENDING' || watchState.regeneratingId.value === item.item_id"
                  placeholder="输入或修改回复内容…"
                  @input="watchState.markManualDraftEdit(item.item_id)"
                ></textarea>
              </label>
              <div v-if="item.status === 'PENDING'" class="pf-inline-actions">
                <button
                  type="button"
                  class="btn btn-primary btn-sm"
                  :disabled="item.needs_review || watchState.busy.value || !!watchState.regeneratingId.value || !watchState.draftMap.value[item.item_id]?.trim()"
                  @click="watchState.executeBatch('APPROVE', [item.item_id], watchState.draftMap.value[item.item_id])"
                >
                  发布此条回复
                </button>
                <button
                  v-if="item.needs_review || item.lane === 'NEEDS_REPLY'"
                  type="button"
                  class="btn btn-sm"
                  :disabled="watchState.busy.value || watchState.regeneratingId.value === item.item_id"
                  :data-regenerate-draft="item.item_id"
                  @click.stop="watchState.regenerateDraft(item.item_id)"
                >
                  <Icon name="refresh" :size="13" />{{ watchState.regeneratingId.value === item.item_id ? '拟稿中…' : '重新拟稿' }}
                </button>
                <button
                  type="button"
                  class="btn btn-ghost btn-sm"
                  :disabled="watchState.busy.value"
                  @click="watchState.executeBatch('IGNORE', [item.item_id])"
                >
                  忽略
                </button>
              </div>
            </div>
            <p v-else class="pf-guard-note">
              <Icon name="lock" :size="14" />该评论命中安全守卫策略，已禁止批量通过与自动回复。
            </p>
          </article>
        </div>
        <button v-if="watchState.nextCursor.value" class="btn btn-ghost btn-sm" type="button"
                :disabled="watchState.paging.value || watchState.busy.value" data-load-watch-items
                @click="watchState.loadMoreItems()">加载更多值守记录</button>
      </section>

      <!-- 创作者观众反馈报告面板 -->
      <aside class="panel pf-feedback-panel" aria-label="创作者观众反馈报告" data-feedback-report>
        <div class="panel-head">
          <div>
            <h3>创作者观众反馈报告</h3>
            <p class="muted">排除作者本人和已删除的内容。发言超出预算时，按主题选取代表样本。</p>
          </div>
          <div class="pf-inline-actions">
            <button
              v-if="watchState.feedbackReport.value || demoMode"
              type="button"
              class="btn btn-ghost btn-sm"
              :disabled="watchState.busy.value"
              data-export-feedback-html
              @click="watchState.exportFeedbackReportHtml()"
            >
              <Icon name="download" :size="14" />导出 HTML
            </button>
            <button
              type="button"
              class="btn btn-sm"
              :disabled="watchState.busy.value"
              @click="watchState.generateFeedbackReport()"
            >
              <Icon name="refresh" :size="14" />生成最新报告
            </button>
          </div>
        </div>

        <!-- 能力 5：按问题聚焦观众反馈 -->
        <section class="pf-focus-panel" aria-label="按问题聚焦观众反馈" data-feedback-focus-panel>
          <form class="pf-focus-form" @submit.prevent="watchState.runFeedbackFocus()">
            <input
              v-model="watchState.focusQuery.value"
              type="search"
              maxlength="120"
              placeholder="按问题关键词聚焦原评与弹幕（如：延迟 / 索引 / 脑裂）…"
              aria-label="按问题聚焦观众反馈"
              data-feedback-focus-input
            />
            <button
              type="submit"
              class="btn btn-primary btn-sm"
              :disabled="watchState.focusLoading.value || !watchState.focusQuery.value.trim()"
              data-feedback-focus-submit
            >
              {{ watchState.focusLoading.value ? '聚焦中…' : '聚焦追问' }}
            </button>
            <button
              v-if="watchState.focusQuery.value || watchState.focusResult.value"
              type="button"
              class="btn btn-ghost btn-sm"
              data-feedback-focus-clear
              @click="watchState.clearFeedbackFocus()"
            >
              清空聚焦
            </button>
          </form>
          <p v-if="watchState.focusError.value" class="message alert-error" role="alert">{{ watchState.focusError.value }}</p>

          <div v-if="watchState.focusResult.value" class="pf-focus-result" data-feedback-focus-result>
            <div class="pf-focus-result__head">
              <div class="pf-focus-counts pf-tabular" data-focus-counts>
                <span class="pf-badge pf-badge--neutral">原始 {{ watchState.focusResult.value.counts.raw }}</span>
                <span class="pf-badge pf-badge--neutral">合格 {{ watchState.focusResult.value.counts.eligible }}</span>
                <span class="pf-badge pf-badge--brand">入选 {{ watchState.focusResult.value.counts.selected }}</span>
                <span class="pf-badge pf-badge--warn">缺时间码 {{ watchState.focusResult.value.counts.missing_timecode }}</span>
              </div>
              <small class="muted">观众观点不构成课程事实</small>
            </div>

            <div class="pf-inline-actions">
              <button
                type="button"
                class="btn btn-sm"
                :disabled="!watchState.focusResult.value.matched_watch_item_ids.length"
                data-focus-filter-queue
                @click="watchState.applyFocusToQueue()"
              >
                在左侧值守审稿 ({{ watchState.focusResult.value.matched_watch_item_ids.length }})
              </button>
            </div>

            <div v-if="watchState.focusResult.value.threads.length" class="pf-focus-threads">
              <article
                v-for="thread in watchState.focusResult.value.threads"
                :key="thread.thread_id"
                class="pf-focus-thread"
                :data-focus-thread="thread.comment_id"
              >
                <header class="pf-focus-thread__head">
                  <strong>{{ thread.author_name }}</strong>
                  <span v-if="thread.timestamp_label" class="pf-time-pill pf-tabular">{{ thread.timestamp_label }}</span>
                  <span v-else class="pf-badge pf-badge--warn">缺时间码</span>
                  <span
                    class="pf-badge"
                    :class="thread.alignment_mode === 'TIMECODE_ALIGNED' ? 'pf-badge--ok' : 'pf-badge--warn'"
                    :data-focus-alignment="thread.alignment_mode"
                  >
                    {{ thread.alignment_mode === 'TIMECODE_ALIGNED' ? '时间轴对齐' : '关键词候选 · 需确认' }}
                  </span>
                </header>
                <p class="pf-focus-thread__body">{{ thread.body }}</p>
                <div v-if="thread.matched_terms.length" class="pf-focus-terms">
                  <span v-for="term in thread.matched_terms" :key="term" class="pf-badge pf-badge--accent">命中：{{ term }}</span>
                </div>
                <ul v-if="thread.replies.length" class="pf-focus-replies">
                  <li v-for="rep in thread.replies" :key="rep.comment_id">
                    <strong>{{ rep.author_name }}</strong>
                    <code v-if="rep.timestamp_label" class="pf-tabular">[{{ rep.timestamp_label }}]</code>
                    <span>{{ rep.body }}</span>
                  </li>
                </ul>
                <div v-if="thread.authoritative_segment" class="pf-focus-segment" data-focus-auth-segment>
                  <small class="muted">
                    关联权威课程片段（{{ thread.alignment_mode === 'TIMECODE_ALIGNED' ? '时间轴对齐' : '关键词候选 · 需确认' }}）
                  </small>
                  <p>{{ thread.authoritative_segment.text }}</p>
                </div>
              </article>
            </div>
            <p v-else-if="!watchState.focusResult.value.danmu_hits.length" class="muted">
              当前作品下未检出匹配「{{ watchState.focusResult.value.focus_query }}」的观众评论或弹幕。
            </p>

            <ul v-if="watchState.focusResult.value.danmu_hits.length" class="pf-plain-list pf-focus-danmu-list" data-focus-danmu-hits>
              <li v-for="dm in watchState.focusResult.value.danmu_hits.slice(0, 6)" :key="dm.danmu_id">
                <code class="pf-tabular">[{{ dm.timestamp_label }}]</code>
                <span>{{ dm.text }}</span>
              </li>
            </ul>
          </div>
        </section>

        <div class="pf-opinion-disclaimer" role="note" data-opinion-disclaimer>
          <Icon name="alert" :size="16" />
          <div>
            <strong>观众观点，不代表原片事实</strong>
            <p>{{ watchState.feedbackReport.value?.disclaimer || AUDIENCE_OPINION_DISCLAIMER }}</p>
          </div>
        </div>

        <p v-if="watchState.feedbackReport.value?.status === 'CORRUPT'" role="alert">报告快照校验失败，请重新生成。</p>
        <div v-else-if="watchState.feedbackReport.value" class="pf-feedback-body">
          <FeedbackCounts :report="watchState.feedbackReport.value" />
          <div class="pf-feedback-stats pf-tabular">
            <span>作品 v{{ watchState.feedbackReport.value.source_version }}</span>
            <span v-if="watchState.feedbackReport.value.created_at">{{ formatDateTime(watchState.feedbackReport.value.created_at) }} 生成</span>
            <span>疑问聚类 {{ watchState.feedbackReport.value.question_clusters?.length || 0 }} 组</span>
          </div>

          <ul class="pf-cluster-list">
            <li
              v-for="(cluster, idx) in watchState.feedbackReport.value.question_clusters || []"
              :key="idx"
              class="pf-cluster-card"
            >
              <div class="pf-cluster-card__head">
                <span class="pf-badge" :class="cluster.source === 'DANMU' ? 'pf-badge--accent' : 'pf-badge--neutral'">
                  {{ cluster.source === 'DANMU' ? `弹幕热点 ${cluster.timestamp_label}` : '评论区疑问' }}
                </span>
                <strong v-if="cluster.topic">{{ cluster.topic }}</strong>
                <span class="muted pf-tabular">{{ cluster.question_count }} 条疑问 · {{ cluster.participant_count }} 位观众</span>
              </div>
              <ul class="pf-plain-list">
                <li v-for="(q, qIdx) in cluster.quotes || []" :key="qIdx">
                  <code v-if="cluster.source === 'DANMU' && q.timestamp_label" class="pf-tabular">[{{ q.timestamp_label }}]</code>
                  <small v-else-if="q.sent_at" class="muted">发布于 {{ formatDateTime(q.sent_at) }}</small>
                  「{{ q.text }}」
                  <small v-if="typeof q.reply_count === 'number'" class="muted">楼内回复 {{ q.reply_count }}</small>
                </li>
              </ul>
            </li>
          </ul>
        </div>
        <p v-else class="muted">暂无有效报告。换源、修改或删除评论后，请重新生成。</p>
      </aside>
    </div>

    <!-- 10 秒跨刷新悬浮撤销 Toast（向左微错开避开右下角 AI 悬浮球，零垂直跳动） -->
    <div
      v-if="watchState.pendingUndo.value"
      class="pf-undo-toast"
      role="status"
      aria-live="polite"
      data-watch-undo-bar
    >
      <div class="pf-undo-toast__row">
        <div class="pf-undo-toast__copy">
          <Icon name="undo" :size="16" />
          <span>
            已{{ watchState.pendingUndo.value.action === 'APPROVE' ? '批量通过' : '批量忽略' }}
            <strong class="pf-tabular">{{ watchState.pendingUndo.value.affected_count }}</strong> 条评论，剩余
            <strong class="pf-tabular" data-undo-countdown>{{ watchState.undoRemainingSec.value.toFixed(1) }}s</strong> 可撤销
          </span>
        </div>
        <button
          type="button"
          class="btn btn-primary btn-sm"
          :disabled="watchState.busy.value"
          data-undo-batch-btn
          @click="watchState.undoPendingBatch()"
        >
          <Icon name="undo" :size="14" />撤销
        </button>
      </div>
      <div class="pf-undo-toast__track" aria-hidden="true">
        <span class="pf-undo-toast__bar" :style="{ width: `${undoProgressPct.toFixed(1)}%` }"></span>
      </div>
    </div>
  </section>
</template>

<style scoped>
.watch-title {
  font-size: inherit;
  font-weight: 650;
  text-align: left;
  overflow-wrap: anywhere;
}
.pf-watch-card__body,
.pf-plain-list li {
  overflow-wrap: anywhere;
  line-height: 1.65;
}
.pf-plain-list small {
  display: block;
  margin-block-start: 0.4rem;
}
</style>
