<script setup>
import {computed, onMounted, ref, watch} from 'vue';
import Icon from '../../Icon.vue';
import {formatCount, formatDuration} from '../../lib/format.js';
import {apiJson} from '../shared/apiClient.js';
import {createDemoState} from '../demo/demoData.js';

const props = defineProps({
  userId: { type: [String, Number], required: true },
  token: { type: String, default: '' },
  demoMode: { type: Boolean, default: false },
});

const emit = defineEmits(['open-workbench', 'back']);

const loading = ref(false);
const errorText = ref('');
const space = ref(null);
const followBusy = ref(false);

const avatarInitial = computed(() => {
  const name = String(space.value?.username || 'UP').trim();
  return name ? [...name][0].toUpperCase() : 'U';
});

async function loadSpace() {
  loading.value = true;
  errorText.value = '';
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
  <section class="bili-space" aria-label="UP主个人空间" data-creator-space>
    <div class="bili-space__banner">
      <button type="button" class="bili-space__back" @click="emit('back')">
        <Icon name="chevron" :size="15" />返回发现广场
      </button>
      <div v-if="space" class="bili-space__profile">
        <div class="bili-space__avatar" aria-hidden="true">{{ avatarInitial }}</div>
        <div class="bili-space__identity">
          <div class="bili-space__name-row">
            <h1>{{ space.username }}</h1>
            <span class="bili-up-tag">UP</span>
          </div>
          <p class="bili-space__bio">技术课程与面试实战分享 · 共发布 {{ space.public_video_count || 0 }} 个公开视频</p>
        </div>
        <div class="bili-space__stats">
          <div class="bili-space__stat">
            <strong class="pf-tabular">{{ formatCount(space.follower_count || 0) }}</strong>
            <span>粉丝</span>
          </div>
          <div class="bili-space__stat">
            <strong class="pf-tabular">{{ formatCount(space.following_count || 0) }}</strong>
            <span>关注</span>
          </div>
          <div class="bili-space__stat">
            <strong class="pf-tabular">{{ space.public_video_count || 0 }}</strong>
            <span>投稿</span>
          </div>
          <button
            type="button"
            class="btn btn-sm"
            :class="space.viewer_following ? 'btn-ghost bili-btn-following' : 'btn-primary'"
            :disabled="followBusy"
            data-space-follow
            @click="toggleFollow"
          >
            {{ space.viewer_following ? '已关注' : '+ 关注' }}
          </button>
        </div>
      </div>
    </div>

    <p v-if="errorText" class="message alert-error" role="alert"><Icon name="alert" /><span>{{ errorText }}</span></p>
    <div v-if="loading" class="panel muted">正在加载创作者空间…</div>

    <section v-else-if="space" class="bili-space__videos">
      <header class="bili-section-head">
        <h2>TA 的公开投稿</h2>
        <span class="muted">点击任意视频进入双栏精读工作台</span>
      </header>
      <div v-if="!(space.videos || []).length" class="panel muted">该创作者暂未发布公开课程视频。</div>
      <div v-else class="bili-video-grid">
        <article
          v-for="video in space.videos"
          :key="video.video_id"
          class="bili-card"
          @click="emit('open-workbench', video)"
        >
          <div class="bili-card__cover">
            <img v-if="video.cover_url" :src="video.cover_url" :alt="video.title" loading="lazy" />
            <div v-else class="bili-card__cover-fallback">
              <Icon name="video" :size="28" />
              <span>{{ video.channel_name || '精选课程' }}</span>
            </div>
            <div class="bili-card__overlay">
              <span class="bili-card__stat"><Icon name="play" :size="12" />{{ formatCount(video.play_count || 0) }}</span>
              <span class="bili-card__stat"><Icon name="message" :size="12" />{{ formatCount(video.danmu_count || 0) }}</span>
              <span class="bili-card__dur pf-tabular">{{ formatDuration(video.duration_ms || 0) }}</span>
            </div>
          </div>
          <div class="bili-card__info">
            <h3 class="bili-card__title">{{ video.title }}</h3>
            <div class="bili-card__meta">
              <span v-if="video.channel_name" class="bili-channel-pill">{{ video.channel_name }}</span>
              <span>{{ video.author_name || space.username }}</span>
            </div>
          </div>
        </article>
      </div>
    </section>
  </section>
</template>
