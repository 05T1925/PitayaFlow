<script setup>
import {computed, nextTick, onBeforeUnmount, ref} from 'vue';
import Icon from '../../Icon.vue';
import {summarizeWindowStages} from '../../lib/narration.js';

const props = defineProps({
  demoMode: { type: Boolean, default: false },
  tasks: { type: Array, default: () => [] },
  activeCount: { type: Number, default: 0 },
  liveSseIds: { type: Array, default: () => [] },
  parkedTaskIds: { type: Array, default: () => [] },
  maxConcurrentSse: { type: Number, default: 3 },
  recommendedPollMs: { type: Number, default: 15000 },
  offline: { type: Boolean, default: false },
  loading: { type: Boolean, default: false },
});

const emit = defineEmits(['refresh', 'open-task', 'focus-task', 'detach-task']);

const open = ref(false);
const triggerRef = ref(null);
const panelRef = ref(null);
const previouslyFocused = ref(null);
const liveSet = computed(() => new Set(props.liveSseIds));
const parkedSet = computed(() => new Set(props.parkedTaskIds));

const OPERATION_LABELS = {
  TRANSCRIBE: '音频转写',
  REVIEW: '逐题复盘',
  NARRATION: '视频精讲',
  VIDEO_QA: '视频问答',
  VIDEO_ASR: '视频讲解转写',
  PROBE: '媒体探测',
  AGENT: '智能分析',
  LINK_IMPORT: 'URL 私有导入',
};

const STATUS_LABELS = {
  QUEUED: '排队中',
  RUNNING: '进行中',
  SUCCEEDED: '已完成',
  COMPLETED: '已完成',
  FAILED: '失败',
  CANCELLED: '已取消',
};

function panelFocusableElements() {
  const panel = panelRef.value;
  if (!panel) return [];
  return [...panel.querySelectorAll(
    'button:not([disabled]), [href], input:not([disabled]), select:not([disabled]), textarea:not([disabled]), [tabindex]:not([tabindex="-1"])',
  )].filter(element => element.getAttribute('aria-hidden') !== 'true');
}

function restoreTriggerFocus() {
  void nextTick(() => {
    if (triggerRef.value?.isConnected) {
      triggerRef.value.focus();
      return;
    }
    previouslyFocused.value?.focus?.();
  });
}

function closePanel({restoreFocus = true} = {}) {
  if (!open.value) return;
  open.value = false;
  document.removeEventListener('keydown', onPanelKeydown);
  document.removeEventListener('click', onOutsideClick);
  if (restoreFocus) restoreTriggerFocus();
}

function onPanelKeydown(event) {
  if (!open.value) return;
  if (event.key === 'Escape') {
    event.preventDefault();
    closePanel();
    return;
  }
  if (event.key !== 'Tab') return;
  const focusable = panelFocusableElements();
  if (!focusable.length) {
    event.preventDefault();
    panelRef.value?.focus?.();
    return;
  }
  const first = focusable[0];
  const last = focusable[focusable.length - 1];
  if (!panelRef.value?.contains(document.activeElement)) {
    event.preventDefault();
    (event.shiftKey ? last : first).focus();
  } else if (event.shiftKey && document.activeElement === first) {
    event.preventDefault();
    last.focus();
  } else if (!event.shiftKey && document.activeElement === last) {
    event.preventDefault();
    first.focus();
  }
}

function onOutsideClick(event) {
  if (!event.target || event.target.closest?.('[data-task-overview]')) return;
  closePanel();
}

function openPanel() {
  previouslyFocused.value = document.activeElement;
  open.value = true;
  emit('refresh');
  document.addEventListener('keydown', onPanelKeydown);
  document.addEventListener('click', onOutsideClick);
  void nextTick(() => {
    const first = panelFocusableElements()[0];
    (first || panelRef.value)?.focus?.();
  });
}

function togglePanel() {
  if (open.value) closePanel();
  else openPanel();
}

function labelForOp(operation) {
  return OPERATION_LABELS[operation] || operation || '后台任务';
}

function labelForStatus(status) {
  return STATUS_LABELS[String(status || '').toUpperCase()] || status || '处理中';
}

function isActive(status) {
  const s = String(status || '').toUpperCase();
  return s === 'QUEUED' || s === 'RUNNING';
}

function windowSummary(task) {
  return summarizeWindowStages(task);
}

function openTask(task) {
  emit('focus-task', task.task_id);
  emit('open-task', task);
  closePanel();
}

onBeforeUnmount(() => {
  document.removeEventListener('keydown', onPanelKeydown);
  document.removeEventListener('click', onOutsideClick);
});
</script>

<template>
  <div class="pf-task-bar" data-task-overview>
    <button
      type="button"
      class="pf-task-capsule"
      ref="triggerRef"
      :class="{ 'is-active': activeCount > 0, 'is-offline': offline }"
      :aria-expanded="open ? 'true' : 'false'"
      aria-haspopup="dialog"
      data-task-capsule
      @click="togglePanel"
    >
      <span class="pf-task-dot" :class="{ 'is-pulsing': activeCount > 0 && !offline }" aria-hidden="true"></span>
      <span v-if="offline" class="pf-tabular">离线暂停</span>
      <span v-else-if="activeCount > 0" class="pf-tabular pf-task-capsule__label">{{ activeCount }}<span class="sr-only"> 项后台</span><span class="pf-task-capsule__unit">任务</span></span>
      <span v-else>任务</span>
      <span v-if="demoMode && activeCount > 0" class="sr-only">SSE {{ liveSseIds.length }}/{{ maxConcurrentSse }}</span>
    </button>

    <section
      v-if="open"
      class="pf-task-popover"
      role="dialog"
      aria-modal="true"
      aria-label="后台任务总览"
      tabindex="-1"
      ref="panelRef"
      data-task-panel
    >
      <header class="pf-task-popover__head">
        <div>
          <div class="pf-task-popover__title-row">
            <h3>后台任务调度</h3>
            <span v-if="demoMode" class="pf-task-sse-badge pf-tabular">SSE {{ liveSseIds.length }}/{{ maxConcurrentSse }}</span>
          </div>
          <p class="muted pf-tabular">
            {{ demoMode ? "演示任务 · 模拟通道分配" : "任务快照 · 每 " + Math.round(recommendedPollMs / 1000) + " 秒同步" }}
          </p>
        </div>
        <div class="pf-task-popover__actions">
          <button type="button" class="btn btn-ghost btn-sm" :disabled="loading" @click="emit('refresh')">
            <Icon :name="loading ? 'loader' : 'refresh'" :size="15" />刷新
          </button>
          <button type="button" class="btn btn-ghost btn-sm" aria-label="收起任务面板" @click="closePanel()">
            <Icon name="x" :size="15" />
          </button>
        </div>
      </header>

      <p v-if="offline" class="pf-task-notice pf-task-notice--warn" data-task-offline>
        <Icon name="alert" :size="14" />检测到网络断开：快照同步已暂停，联网后自动恢复。
      </p>

      <div v-if="!tasks.length" class="pf-task-empty">
        <p>当前没有进行中或最近 5 分钟内完成的后台任务。</p>
      </div>

      <ul v-else class="pf-task-list">
        <li v-for="task in tasks" :key="task.task_id" class="pf-task-item" :data-task-id="task.task_id">
          <div class="pf-task-item__main">
            <div class="pf-task-item__top">
              <span class="pf-badge pf-badge--neutral">{{ labelForOp(task.operation) }}</span>
              <span class="pf-badge" :class="`pf-badge--status-${String(task.status || '').toLowerCase()}`">{{ labelForStatus(task.status) }}</span>
              <span v-if="task.detached" class="pf-badge pf-badge--accent" data-task-detached>已转后台托管</span>
              <span v-if="demoMode && liveSet.has(task.task_id)" class="pf-badge pf-badge--ok" data-task-channel="sse">模拟 SSE</span>
              <span v-else-if="demoMode && parkedSet.has(task.task_id)" class="pf-badge pf-badge--warn" data-task-channel="parked">已停放 · 快照轮询</span>
              <span v-else-if="isActive(task.status)" class="pf-badge pf-badge--neutral" data-task-channel="snapshot">定时同步</span>
            </div>
            <strong class="pf-task-item__title">{{ task.title || task.target_id || task.task_id }}</strong>
            <small v-if="windowSummary(task)" class="pf-task-item__progress" data-task-window-summary>{{ windowSummary(task) }}</small>
            <small v-if="task.failure_code" class="pf-task-item__err">错误码：{{ task.failure_code }}</small>
          </div>
          <div class="pf-task-item__actions">
            <button
              v-if="isActive(task.status) && !task.detached"
              type="button"
              class="pf-link-btn"
              :data-task-detach="task.task_id"
              @click="emit('detach-task', task.task_id)"
            >
              转托管
            </button>
            <button type="button" class="btn btn-ghost btn-sm" @click="openTask(task)">
              查看<Icon name="chevron" :size="14" />
            </button>
          </div>
        </li>
      </ul>
    </section>
  </div>
</template>
