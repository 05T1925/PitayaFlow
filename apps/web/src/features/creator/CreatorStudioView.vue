<script setup>
import {computed, defineAsyncComponent, onMounted, ref, watch} from 'vue';
import Icon from '../../Icon.vue';
import {apiJson} from '../shared/apiClient.js';
import {formatCount, formatDuration} from '../../lib/format.js';
import {createDemoState} from '../demo/demoData.js';

const CommentWatchWorkbench = defineAsyncComponent(() => import('../watch/CommentWatchWorkbench.vue'));
const TraceStudioView = defineAsyncComponent(() => import('../trace/TraceStudioView.vue'));

const props = defineProps({
  token: { type: String, default: '' },
  demoMode: { type: Boolean, default: false },
  currentUser: { type: Object, default: null },
  initialTab: { type: String, default: 'watch' },
  initialAttemptId: { type: String, default: '' },
});

const emit = defineEmits(['open-workbench', 'tab-change']);

const isAdmin = computed(() => props.demoMode || String(props.currentUser?.role || '').toUpperCase() === 'ADMIN');

const NAV_ITEMS = computed(() => {
  const base = [
    { id: 'watch', label: '评论值守', icon: 'inbox', desc: '识别高优先问题评论与 AI 建议回复草稿' },
    { id: 'manage', label: '投稿与频道管理', icon: 'video', desc: '管理本人公开视频分区、视觉关键帧与观众反馈导出' },
    { id: 'traces', label: 'Trace 运行观测', icon: 'activity', desc: '审阅 Agent 执行链路、预算与时延剖析' },
  ];
  if (isAdmin.value) {
    base.push({ id: 'admin', label: '用户与权限管理', icon: 'user-check', desc: '多管理员 RBAC 角色授权、账号停用与邀请码签发' });
  }
  return base;
});

const validTabs = computed(() => NAV_ITEMS.value.map(item => item.id));
const activeTab = ref(['watch', 'manage', 'traces', 'admin'].includes(props.initialTab) ? props.initialTab : 'watch');
const channels = ref([]);
const myVideos = ref([]);
const manageLoading = ref(false);
const manageError = ref('');
const manageNotice = ref('');
const savingChannelId = ref('');
const visualBusyId = ref('');

// Multi-admin RBAC state
const adminUsers = ref([]);
const adminLoading = ref(false);
const adminError = ref('');
const adminNotice = ref('');
const inviteMaxUses = ref(5);
const latestInviteCode = ref('');

const currentNav = computed(() => NAV_ITEMS.value.find(item => item.id === activeTab.value) || NAV_ITEMS.value[0]);

function selectTab(id) {
  activeTab.value = id;
  emit('tab-change', id);
  if (id === 'manage') void loadManageData();
  if (id === 'admin') void loadAdminUsers();
}

async function loadManageData() {
  manageLoading.value = true;
  manageError.value = '';
  try {
    if (props.demoMode) {
      const demo = createDemoState();
      channels.value = demo.channels;
      myVideos.value = demo.videos.map(v => ({ ...v, status: 'PUBLISHED' }));
      return;
    }
    const [chRes, mineRes] = await Promise.all([
      apiJson('/community/channels', { token: props.token }),
      apiJson('/community/my-videos?limit=50', { token: props.token }),
    ]);
    channels.value = Array.isArray(chRes?.items) ? chRes.items : [];
    myVideos.value = Array.isArray(mineRes?.items) ? mineRes.items : [];
  } catch (err) {
    manageError.value = String(err?.message || err);
  } finally {
    manageLoading.value = false;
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

async function extractVisualKeyframes(video) {
  if (!video?.video_id) return;
  visualBusyId.value = video.video_id;
  manageError.value = '';
  manageNotice.value = '';
  try {
    if (props.demoMode) {
      manageNotice.value = `「${video.title}」视觉关键帧体验预览：扫描 24 帧 → 64 位 dHash 去重保留 7 个关键帧（去重率 70.8%）。`;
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
  if (!video?.video_id || props.demoMode) {
    manageNotice.value = '体验模式不支持导出真实 HTML 报告，请登录后对已发布课程导出。';
    return;
  }
  try {
    const res = await fetch(
      `/api/v1/videos/${encodeURIComponent(video.video_id)}/author-feedback/export.html?sourceVersion=${video.source_version || 1}`,
      { headers: { Authorization: `Bearer ${props.token}` } },
    );
    if (!res.ok) throw new Error(`HTTP ${res.status}`);
    const html = await res.text();
    const blob = new Blob([html], { type: 'text/html;charset=utf-8' });
    const url = URL.createObjectURL(blob);
    const a = document.createElement('a');
    a.href = url;
    a.download = `feedback-${video.video_id}-v${video.source_version || 1}.html`;
    a.click();
    URL.revokeObjectURL(url);
    manageNotice.value = `已导出「${video.title}」观众疑问反馈 HTML 报告。`;
  } catch (err) {
    manageError.value = `导出失败：${err?.message || err}`;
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
    if (next === 'manage') void loadManageData();
    if (next === 'admin') void loadAdminUsers();
  }
});

onMounted(() => {
  if (activeTab.value === 'manage') void loadManageData();
  if (activeTab.value === 'admin' && isAdmin.value) void loadAdminUsers();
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
      <nav class="pf-ui-studio__nav">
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
      <CommentWatchWorkbench
        v-if="activeTab === 'watch'"
        :key="'studio-watch-' + demoMode"
        :token="token"
        :demo-mode="demoMode"
      />

      <section v-else-if="activeTab === 'manage'" class="pf-ui-studio__manage" data-creator-manage>
        <header class="pf-page-bar">
          <div>
            <h1>投稿与频道管理</h1>
            <p class="muted">仅展示你本人上传的公开课程视频；支持分区绑定、64 位感知哈希视觉关键帧索引及观众反馈 HTML 导出。</p>
          </div>
          <button type="button" class="btn btn-ghost btn-sm" :disabled="manageLoading" @click="loadManageData">
            <Icon name="refresh" :size="14" />刷新列表
          </button>
        </header>

        <p v-if="manageError" class="message alert-error" role="alert"><Icon name="alert" /><span>{{ manageError }}</span></p>
        <p v-if="manageNotice" class="message alert-success" role="status"><Icon name="check" /><span>{{ manageNotice }}</span></p>

        <div v-if="manageLoading" class="panel muted">正在加载你的课程视频列表…</div>
        <div v-else-if="!myVideos.length" class="panel muted">暂无本人上传的公开课程。前往「课程」页面上传后即可在此管理。</div>
        <div v-else class="pf-ui-manage-list">
          <article v-for="video in myVideos" :key="video.video_id" class="pf-ui-manage-row">
            <div class="pf-ui-manage-row__info">
              <div class="pf-ui-manage-row__head">
                <strong class="pf-ui-manage-row__title" @click="emit('open-workbench', video)">{{ video.title }}</strong>
                <span class="pf-badge" :class="video.status === 'PUBLISHED' ? 'pf-badge--ok' : 'pf-badge--muted'">
                  {{ video.status === 'PUBLISHED' ? '已发布' : video.status || '草稿' }}
                </span>
              </div>
              <span class="muted pf-tabular">
                {{ formatDuration(video.duration_ms || 0) }} · 播放 {{ formatCount(video.play_count || 0) }} · 弹幕 {{ formatCount(video.danmu_count || 0) }} · 评论 {{ formatCount(video.comment_count || 0) }}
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
                @click="exportFeedbackHtml(video)"
              >
                <Icon name="download" :size="14" />反馈 HTML
              </button>
              <button type="button" class="btn btn-ghost btn-sm" @click="emit('open-workbench', video)">打开精读</button>
            </div>
          </article>
        </div>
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
                type="button"
                class="btn btn-ghost btn-sm"
                :disabled="u.status !== 'ACTIVE'"
                @click="toggleUserRole(u)"
              >
                {{ u.role === 'ADMIN' ? '降为普通用户' : '升为管理员' }}
              </button>
              <button
                type="button"
                class="btn btn-danger-ghost btn-sm"
                :disabled="u.status !== 'ACTIVE'"
                @click="disableUserAccount(u)"
              >
                停用账号
              </button>
            </div>
          </article>
        </div>
      </section>

      <TraceStudioView
        v-else
        :key="'studio-trace-' + demoMode"
        :token="token"
        :demo-mode="demoMode"
        :initial-attempt-id="initialAttemptId"
      />
    </div>
  </section>
</template>
