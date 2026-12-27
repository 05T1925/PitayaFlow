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
  initialTab: { type: String, default: 'watch' },
  initialAttemptId: { type: String, default: '' },
});

const emit = defineEmits(['open-workbench', 'tab-change']);

const activeTab = ref(['watch', 'manage', 'traces'].includes(props.initialTab) ? props.initialTab : 'watch');
const channels = ref([]);
const myVideos = ref([]);
const manageLoading = ref(false);
const manageError = ref('');
const manageNotice = ref('');
const savingChannelId = ref('');

const NAV_ITEMS = [
  { id: 'watch', label: '评论值守', icon: 'inbox', desc: '识别高优先问题评论与 AI 建议回复草稿' },
  { id: 'manage', label: '投稿与频道管理', icon: 'video', desc: '管理公开视频分区绑定与播放数据' },
  { id: 'traces', label: 'Trace 运行观测', icon: 'activity', desc: '审阅 Agent 执行链路、预算与时延剖析' },
];

const currentNav = computed(() => NAV_ITEMS.find(item => item.id === activeTab.value) || NAV_ITEMS[0]);

function selectTab(id) {
  activeTab.value = id;
  emit('tab-change', id);
  if (id === 'manage') void loadManageData();
}

async function loadManageData() {
  manageLoading.value = true;
  manageError.value = '';
  try {
    if (props.demoMode) {
      const demo = createDemoState();
      channels.value = demo.channels;
      myVideos.value = demo.videos.map(v => ({ ...v }));
      return;
    }
    const [chRes, feedRes] = await Promise.all([
      apiJson('/community/channels', { token: props.token }),
      apiJson('/community/feed?limit=50', { token: props.token }),
    ]);
    channels.value = Array.isArray(chRes?.items) ? chRes.items : [];
    myVideos.value = Array.isArray(feedRes?.items) ? feedRes.items : [];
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

watch(() => props.initialTab, next => {
  if (['watch', 'manage', 'traces'].includes(next) && next !== activeTab.value) {
    activeTab.value = next;
    if (next === 'manage') void loadManageData();
  }
});

onMounted(() => {
  if (activeTab.value === 'manage') void loadManageData();
});
</script>

<template>
  <section class="bili-studio" aria-label="创作中心" data-creator-studio>
    <aside class="bili-studio__rail" aria-label="创作中心导航">
      <div class="bili-studio__brand">
        <span class="bili-studio__badge"><Icon name="sparkle" :size="16" /></span>
        <div>
          <strong>创作中心</strong>
          <small>Creator Studio</small>
        </div>
      </div>
      <nav class="bili-studio__nav">
        <button
          v-for="item in NAV_ITEMS"
          :key="item.id"
          type="button"
          class="bili-studio__tab"
          :class="{ 'is-active': activeTab === item.id }"
          :data-studio-tab="item.id"
          @click="selectTab(item.id)"
        >
          <Icon :name="item.icon" :size="16" />
          <span>{{ item.label }}</span>
        </button>
      </nav>
      <p class="bili-studio__tip muted">{{ currentNav.desc }}</p>
    </aside>

    <div class="bili-studio__main">
      <CommentWatchWorkbench
        v-if="activeTab === 'watch'"
        :key="'studio-watch-' + demoMode"
        :token="token"
        :demo-mode="demoMode"
      />

      <section v-else-if="activeTab === 'manage'" class="bili-studio__manage" data-creator-manage>
        <header class="pf-page-bar">
          <div>
            <h1>投稿与频道管理</h1>
            <p class="muted">将已发布的公开课程视频归类到准确的技术频道，提升广场检索与面试补课命中率。</p>
          </div>
          <button type="button" class="btn btn-ghost btn-sm" :disabled="manageLoading" @click="loadManageData">
            <Icon name="refresh" :size="14" />刷新列表
          </button>
        </header>

        <p v-if="manageError" class="message alert-error" role="alert"><Icon name="alert" /><span>{{ manageError }}</span></p>
        <p v-if="manageNotice" class="message alert-success" role="status"><Icon name="check" /><span>{{ manageNotice }}</span></p>

        <div v-if="manageLoading" class="panel muted">正在加载公开视频列表…</div>
        <div v-else-if="!myVideos.length" class="panel muted">暂无已发布的公开视频。前往「课程」页面发布或上传公开视频后即可在此管理。</div>
        <div v-else class="bili-manage-list">
          <article v-for="video in myVideos" :key="video.video_id" class="bili-manage-row">
            <div class="bili-manage-row__info">
              <strong class="bili-manage-row__title" @click="emit('open-workbench', video)">{{ video.title }}</strong>
              <span class="muted pf-tabular">
                {{ formatDuration(video.duration_ms || 0) }} · 播放 {{ formatCount(video.play_count || 0) }} · 弹幕 {{ formatCount(video.danmu_count || 0) }} · 评论 {{ formatCount(video.comment_count || 0) }}
              </span>
            </div>
            <div class="bili-manage-row__actions">
              <label class="bili-manage-select">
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
              <button type="button" class="btn btn-ghost btn-sm" @click="emit('open-workbench', video)">打开精读</button>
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
