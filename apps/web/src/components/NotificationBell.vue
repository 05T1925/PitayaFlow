<script setup>
import {nextTick, onBeforeUnmount, onMounted, ref, watch} from 'vue';
import Icon from '../Icon.vue';
import {apiJson} from '../features/shared/apiClient.js';

const props = defineProps({
  token: { type: String, default: '' },
  demoMode: { type: Boolean, default: false },
});

const emit = defineEmits(['navigate']);

const rootRef = ref(null);
const triggerRef = ref(null);
const open = ref(false);
const loading = ref(false);
const unreadCount = ref(0);
const items = ref([]);
const errorText = ref('');

const DEMO_NOTIFICATIONS = [
  {
    id: 'demo-n1',
    kind: 'COMMENT_REPLY',
    title: '你的课程收到一条高优先提问',
    body: '「请问 InnoDB 锁序里外键隐式 S 锁是如何触发死锁的？」',
    target_url: '/creator',
    read_at: null,
  },
  {
    id: 'demo-n2',
    kind: 'REVIEW_DONE',
    title: '双轨复盘报告已就绪',
    body: '后端系统设计一面已完成 4 题事实核验与轨 B 质量诊断。',
    target_url: '/workbench',
    read_at: null,
  },
];

async function loadNotifications() {
  if (props.demoMode) {
    if (!items.value.length) {
      items.value = DEMO_NOTIFICATIONS.map(n => ({ ...n }));
      unreadCount.value = items.value.filter(n => !n.read_at).length;
    }
    return;
  }
  if (!props.token) {
    items.value = [];
    unreadCount.value = 0;
    return;
  }
  loading.value = true;
  errorText.value = '';
  try {
    const res = await apiJson('/notifications?limit=20', { token: props.token });
    items.value = Array.isArray(res?.items) ? res.items : [];
    unreadCount.value = Number(res?.unread_count) || 0;
  } catch (err) {
    errorText.value = String(err?.message || err);
  } finally {
    loading.value = false;
  }
}

function closePopover() {
  if (!open.value) return;
  open.value = false;
  void nextTick(() => triggerRef.value?.focus?.());
}

async function toggleOpen() {
  if (open.value) {
    closePopover();
    return;
  }
  open.value = true;
  if (open.value) {
    await loadNotifications();
  }
}

async function markRead(item) {
  if (!item?.id) return;
  if (!item.read_at) {
    item.read_at = new Date().toISOString();
    unreadCount.value = Math.max(0, unreadCount.value - 1);
    if (!props.demoMode && props.token) {
      try {
        await apiJson(`/notifications/${encodeURIComponent(item.id)}/read`, {
          token: props.token,
          method: 'POST',
        });
      } catch {
        // best effort
      }
    }
  }
  closePopover();
  if (item.target_url) {
    emit('navigate', item.target_url);
  }
}

async function markAllRead() {
  for (const item of items.value) {
    if (!item.read_at) item.read_at = new Date().toISOString();
  }
  unreadCount.value = 0;
  if (!props.demoMode && props.token) {
    try {
      await apiJson('/notifications/read-all', { token: props.token, method: 'POST' });
    } catch (err) {
      errorText.value = String(err?.message || err);
    }
  }
}

function onDocClick(e) {
  if (!rootRef.value?.contains?.(e.target)) closePopover();
}
function onDocKey(e) {
  if (e.key === 'Escape') {
    e.preventDefault();
    closePopover();
  }
}

watch(() => [props.token, props.demoMode], () => {
  items.value = [];
  unreadCount.value = 0;
  if (props.demoMode) void loadNotifications();
});

onMounted(() => {
  document.addEventListener('click', onDocClick);
  document.addEventListener('keydown', onDocKey);
  if (props.demoMode) void loadNotifications();
});
onBeforeUnmount(() => {
  document.removeEventListener('click', onDocClick);
  document.removeEventListener('keydown', onDocKey);
});
</script>

<template>
  <div ref="rootRef" class="pf-ui-notif-wrap" data-notification-bell>
    <button
      ref="triggerRef"
      type="button"
      class="btn btn-ghost btn-sm pf-ui-notif-btn"
      :aria-expanded="open ? 'true' : 'false'"
      aria-label="消息通知"
      title="消息通知"
      @click="toggleOpen"
    >
      <Icon name="bell" :size="17" />
      <span v-if="unreadCount > 0" class="pf-ui-notif-badge pf-tabular">{{ unreadCount > 99 ? '99+' : unreadCount }}</span>
    </button>

    <div v-if="open" class="pf-ui-notif-popover" role="dialog" aria-modal="true" aria-label="通知收件箱" data-notification-popover>
      <header class="pf-ui-notif-popover__head">
        <strong>消息通知 <small v-if="unreadCount" class="pf-tabular">({{ unreadCount }} 未读)</small></strong>
        <button
          v-if="unreadCount > 0"
          type="button"
          class="pf-link-btn"
          @click="markAllRead"
        >
          全部已读
        </button>
      </header>
      <p v-if="loading" class="muted pf-ui-notif-state">正在同步消息…</p>
      <p v-else-if="errorText" class="pf-ui-notif-state is-err">{{ errorText }}</p>
      <p v-else-if="!items.length" class="muted pf-ui-notif-state">暂无通知消息。</p>
      <ul v-else class="pf-ui-notif-list">
        <li v-for="item in items" :key="item.id">
          <button
            type="button"
            class="pf-ui-notif-item"
            :class="{ 'is-unread': !item.read_at }"
            @click="markRead(item)"
          >
            <div class="pf-ui-notif-item__top">
              <strong>{{ item.title }}</strong>
              <span v-if="!item.read_at" class="pf-ui-notif-dot" aria-label="未读"></span>
            </div>
            <p v-if="item.body">{{ item.body }}</p>
          </button>
        </li>
      </ul>
    </div>
  </div>
</template>

<style scoped>
.pf-ui-notif-wrap {
  position: relative;
}
.pf-ui-notif-btn {
  position: relative;
}
.pf-ui-notif-badge {
  position: absolute;
  top: 2px;
  right: 2px;
  min-width: 16px;
  height: 16px;
  padding: 0 4px;
  border-radius: 999px;
  background: var(--brand-btn-bg);
  color: var(--text-on-brand);
  font-size: 10px;
  font-weight: 700;
  line-height: 16px;
  text-align: center;
}
.pf-ui-notif-popover {
  position: absolute;
  top: calc(100% + 10px);
  right: 0;
  z-index: 70;
  width: 320px;
  max-height: 400px;
  overflow-y: auto;
  padding: 10px;
  border-radius: var(--radius-12);
  border: 1px solid var(--border-1);
  background: var(--surface-elevated);
  box-shadow: var(--shadow-overlay);
  display: flex;
  flex-direction: column;
  gap: 8px;
}
.pf-ui-notif-popover__head {
  display: flex;
  align-items: center;
  justify-content: space-between;
  padding: 2px 4px 8px;
  border-bottom: 1px solid var(--border-1);
  font-size: 13px;
  color: var(--text-strong);
}
.pf-ui-notif-state {
  margin: 8px 4px;
  font-size: 12.5px;
}
.pf-ui-notif-state.is-err {
  color: var(--danger-600);
}
.pf-ui-notif-list {
  list-style: none;
  margin: 0;
  padding: 0;
  display: flex;
  flex-direction: column;
  gap: 4px;
}
.pf-ui-notif-item {
  width: 100%;
  padding: 8px 10px;
  border: 0;
  border-radius: var(--radius-8);
  background: transparent;
  text-align: left;
  cursor: pointer;
  display: flex;
  flex-direction: column;
  gap: 3px;
}
.pf-ui-notif-item.is-unread {
  background: var(--brand-50);
}
.pf-ui-notif-item:hover {
  background: var(--surface-2);
}
.pf-ui-notif-item__top {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 8px;
}
.pf-ui-notif-item__top strong {
  font-size: 12.5px;
  color: var(--text-strong);
}
.pf-ui-notif-item p {
  margin: 0;
  font-size: 12px;
  color: var(--text-muted);
  display: -webkit-box;
  -webkit-line-clamp: 2;
  -webkit-box-orient: vertical;
  overflow: hidden;
}
.pf-ui-notif-dot {
  width: 7px;
  height: 7px;
  border-radius: 50%;
  background: var(--brand-500);
  flex-shrink: 0;
}
</style>
