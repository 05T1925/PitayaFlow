<script setup>
import {computed, onMounted, ref, watch} from 'vue';
import Icon from '../../Icon.vue';
import {formatCount, formatDuration} from '../../lib/format.js';
import {apiJson} from '../shared/apiClient.js';
import {createDemoState} from '../demo/demoData.js';
import {BANNER_DARK, BANNER_LIGHT} from '../demo/demoCovers.js';

const props = defineProps({
  userId: { type: [String, Number], required: true },
  token: { type: String, default: '' },
  demoMode: { type: Boolean, default: false },
  resolvedTheme: { type: String, default: 'light' },
});

const emit = defineEmits(['open-workbench', 'back']);
const bannerTexture = computed(() => (props.resolvedTheme === 'dark' ? BANNER_DARK : BANNER_LIGHT));

const loading = ref(false);
const errorText = ref('');
const space = ref(null);
const followBusy = ref(false);
const activeTab = ref('uploads'); // 'uploads' | 'popular' | 'about'
const activeChannel = ref('');

const avatarInitial = computed(() => {
  const name = String(space.value?.username || 'UP').trim();
  return name ? [...name][0].toUpperCase() : 'U';
});

/** Locally aggregates 5-dimension Cinema UI UP stats without issuing extra network requests. */
const totalPlays = computed(() =>
  (space.value?.videos || []).reduce((acc, v) => acc + (Number(v.play_count) || 0), 0),
);
const totalLikes = computed(() =>
  (space.value?.videos || []).reduce((acc, v) => acc + (Number(v.like_count) || 0), 0),
);
const channelList = computed(() => {
  const seen = new Map();
  for (const v of space.value?.videos || []) {
    if (v.channel_slug && !seen.has(v.channel_slug)) {
      seen.set(v.channel_slug, v.channel_name || v.channel_slug);
    }
  }
  return [...seen.entries()].map(([slug, name]) => ({ slug, name }));
});
const displayVideos = computed(() => {
  const raw = [...(space.value?.videos || [])];
  const filtered = activeChannel.value ? raw.filter(v => v.channel_slug === activeChannel.value) : raw;
  if (activeTab.value === 'popular') {
    filtered.sort((a, b) => ((Number(b.play_count) || 0) + (Number(b.like_count) || 0) * 4)
      - ((Number(a.play_count) || 0) + (Number(a.like_count) || 0) * 4));
  }
  return filtered;
});

async function loadSpace() {
  loading.value = true;
  errorText.value = '';
  activeChannel.value = '';
  try {
    if (props.demoMode) {
      const demo = createDemoState();
      const targetId = Number(props.userId);
      const matched = demo.videos.filter(v => Number(v.owner_id) === targetId);
      const rawList = matched.length ? matched : demo.videos.slice(0, 3);
      const author = rawList[0]?.author_name || `创作者 #${props.userId}`;
      const list = rawList.map(v => ({ ...v, author_name: author }));
      space.value = {
        user_id: Number.isFinite(targetId) ? targetId : 1,
        username: author,
        public_video_count: list.length,
        follower_count: 1280 + list.length * 42,
        following_count: 36,
        viewer_following: Boolean(list[0]?.following),
        videos: list,
      };
      return;
    }
    space.value = await apiJson(`/community/users/${encodeURIComponent(props.userId)}/space`, {
      token: props.token,
    });
  } catch (err) {
    space.value = null;
    errorText.value = String(err?.message || err);
  } finally {
    loading.value = false;
  }
}

async function toggleFollow() {
  if (!space.value || followBusy.value) return;
  if (props.demoMode) {
    const next = !space.value.viewer_following;
    space.value = {
      ...space.value,
      viewer_following: next,
      follower_count: Math.max(0, (Number(space.value.follower_count) || 0) + (next ? 1 : -1)),
    };
    return;
  }
  if (!props.token) {
    errorText.value = '请先登录后再关注创作者。';
    return;
  }
  followBusy.value = true;
  errorText.value = '';
  try {
    const res = await apiJson(`/community/users/${encodeURIComponent(space.value.user_id)}/follow`, {
      token: props.token,
      method: space.value.viewer_following ? 'DELETE' : 'POST',
    });
    space.value = {
      ...space.value,
      viewer_following: Boolean(res?.following),
      follower_count: Number(res?.follower_count ?? space.value.follower_count),
    };
  } catch (err) {
    errorText.value = String(err?.message || err);
  } finally {
    followBusy.value = false;
  }
}

watch(() => [props.userId, props.demoMode, props.token], () => { void loadSpace(); });
onMounted(() => { void loadSpace(); });
</script>

<template>
  <section class="pf-ui-space" aria-label="UP主个人空间" data-creator-space>
    <div class="pf-ui-space__card">
      <div class="pf-ui-space__banner" :style="{ backgroundImage: `linear-gradient(125deg, rgba(16,24,48,0.82), rgba(24,38,68,0.72)), url(${bannerTexture})`, backgroundSize: 'cover', backgroundPosition: 'center' }">
        <button type="button" class="pf-ui-space__back" @click="emit('back')">
          <Icon name="chevron" :size="15" />返回发现广场
        </button>
        <div v-if="space" class="pf-ui-space__profile">
          <div class="pf-ui-space__avatar" aria-hidden="true">{{ avatarInitial }}</div>
          <div class="pf-ui-space__identity">
            <div class="pf-ui-space__name-row">
              <h1>{{ space.username }}</h1>
              <span class="pf-ui-up-tag">UP</span>
            </div>
            <p class="pf-ui-space__bio">技术课程与面试实战分享 · 共发布 {{ space.public_video_count || 0 }} 个公开视频</p>
          </div>
          <button
            type="button"
            class="btn btn-sm"
            :class="space.viewer_following ? 'btn-ghost pf-ui-btn-following' : 'btn-primary'"
            :disabled="followBusy"
            data-space-follow
            @click="toggleFollow"
          >
            {{ space.viewer_following ? '已关注' : '+ 关注' }}
          </button>
        </div>
      </div>

      <!-- 现代视频社区第二层：导航 Tabs + 五维数据指标栏（获赞 / 播放 / 关注 / 粉丝 / 投稿） -->
      <div v-if="space" class="pf-ui-space__nav-bar" data-space-nav-bar>
        <nav class="pf-ui-space__tabs" role="tablist" aria-label="个人空间栏目">
          <button type="button" role="tab" class="pf-ui-space__tab" :class="{ 'is-active': activeTab === 'uploads' }" data-space-tab="uploads" @click="activeTab = 'uploads'">
            TA 的投稿 ({{ space.public_video_count || 0 }})
          </button>
          <button type="button" role="tab" class="pf-ui-space__tab" :class="{ 'is-active': activeTab === 'popular' }" data-space-tab="popular" @click="activeTab = 'popular'">
            热门排序
          </button>
          <button type="button" role="tab" class="pf-ui-space__tab" :class="{ 'is-active': activeTab === 'about' }" data-space-tab="about" @click="activeTab = 'about'">
            个人简介
          </button>
        </nav>

        <div class="pf-ui-space__stats" data-space-stats>
          <div class="pf-ui-space__stat"><strong class="pf-tabular">{{ formatCount(totalLikes) }}</strong><span>获赞</span></div>
          <div class="pf-ui-space__stat"><strong class="pf-tabular">{{ formatCount(totalPlays) }}</strong><span>播放</span></div>
          <div class="pf-ui-space__stat"><strong class="pf-tabular">{{ formatCount(space.following_count || 0) }}</strong><span>关注</span></div>
          <div class="pf-ui-space__stat"><strong class="pf-tabular">{{ formatCount(space.follower_count || 0) }}</strong><span>粉丝</span></div>
          <div class="pf-ui-space__stat"><strong class="pf-tabular">{{ space.public_video_count || 0 }}</strong><span>投稿</span></div>
        </div>
      </div>
    </div>

    <p v-if="errorText" class="message alert-error" role="alert"><Icon name="alert" /><span>{{ errorText }}</span></p>
    <div v-if="loading" class="pf-ui-skeleton-grid" role="status" aria-label="正在加载创作者空间">
      <div v-for="n in 4" :key="`sp-sk-${n}`" class="pf-ui-skeleton-card">
        <div class="pf-ui-skeleton-box pf-ui-skeleton-cover"></div>
        <div class="pf-ui-skeleton-box pf-ui-skeleton-line"></div>
        <div class="pf-ui-skeleton-box pf-ui-skeleton-line is-short"></div>
      </div>
    </div>

    <section v-else-if="space && activeTab === 'about'" class="panel" data-space-about>
      <h3>创作者档案</h3>
      <p class="muted">UP 主 {{ space.username }}（UID #{{ space.user_id }}）专注于公开技术课程、系统架构拆解与面试证据复盘示范。所有公开视频均与个人私有面试工作区严格隔离。</p>
    </section>

    <section v-else-if="space" class="pf-ui-space__videos">
      <header class="pf-ui-section-head">
        <h2>{{ activeTab === 'popular' ? '最热公开投稿' : 'TA 的公开投稿' }}</h2>
        <div v-if="channelList.length > 1" class="pf-channel-bar">
          <button type="button" class="pf-chip-btn" :class="{ 'is-active': activeChannel === '' }" @click="activeChannel = ''">全部分区</button>
          <button
            v-for="ch in channelList"
            :key="ch.slug"
            type="button"
            class="pf-chip-btn"
            :class="{ 'is-active': activeChannel === ch.slug }"
            @click="activeChannel = ch.slug"
          >{{ ch.name }}</button>
        </div>
      </header>
      <div v-if="!displayVideos.length" class="panel muted">该创作者暂未发布公开课程视频。</div>
      <div v-else class="pf-ui-video-grid">
        <article
          v-for="video in displayVideos"
          :key="video.video_id"
          class="pf-ui-card"
          @click="emit('open-workbench', video)"
        >
          <div class="pf-ui-card__cover">
            <img v-if="video.cover_url" :src="video.cover_url" :alt="video.title" loading="lazy" />
            <div v-else class="pf-ui-card__cover-fallback">
              <Icon name="video" :size="28" />
              <span>{{ video.channel_name || '精选课程' }}</span>
            </div>
            <div class="pf-ui-card__overlay">
              <span class="pf-ui-card__stat"><Icon name="play" :size="12" />{{ formatCount(video.play_count || 0) }}</span>
              <span class="pf-ui-card__stat"><Icon name="message" :size="12" />{{ formatCount(video.danmu_count || 0) }}</span>
              <span class="pf-ui-card__dur pf-tabular">{{ formatDuration(video.duration_ms || 0) }}</span>
            </div>
          </div>
          <div class="pf-ui-card__info">
            <h3 class="pf-ui-card__title">{{ video.title }}</h3>
            <div class="pf-ui-card__meta">
              <span v-if="video.channel_name" class="pf-ui-channel-pill">{{ video.channel_name }}</span>
              <span>{{ video.author_name || space.username }}</span>
            </div>
          </div>
        </article>
      </div>
    </section>
  </section>
</template>
