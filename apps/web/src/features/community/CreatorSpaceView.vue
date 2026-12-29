<script setup>
import {computed, onMounted, ref, watch} from 'vue';
import Icon from '../../Icon.vue';
import AudioCover from './AudioCover.vue';
import {formatCount, formatDuration} from '../../lib/format.js';
import {apiJson} from '../shared/apiClient.js';
import {BANNER_DARK, BANNER_LIGHT} from '../demo/demoCovers.js';
import {loadDemoModule} from '../demo/demoLoader.js';

const props = defineProps({
  userId: { type: [String, Number], required: true },
  token: { type: String, default: '' },
  demoMode: { type: Boolean, default: false },
  currentUser: { type: Object, default: null },
  resolvedTheme: { type: String, default: 'light' },
});

const emit = defineEmits(['open-workbench', 'open-space', 'back']);
const bannerTexture = computed(() => (props.resolvedTheme === 'dark' ? BANNER_DARK : BANNER_LIGHT));

const loading = ref(false);
const errorText = ref('');
const profileNotice = ref('');
const space = ref(null);
const followBusy = ref(false);
const activeTab = ref('uploads'); // 'uploads' | 'popular' | 'series' | 'favorites' | 'likes' | 'following' | 'about'
const activeChannel = ref('');
const creatorSeries = ref([]);
const selfFavorites = ref([]);
const selfFolders = ref([]);
const activeFolderId = ref('');
const folderVideos = ref([]);
const folderItemsById = ref({});
const newFolderName = ref('');
const creatingFolder = ref(false);
const selfLikes = ref([]);
const selfFollowing = ref([]);
const editingBio = ref(false);
const bioDraft = ref('');
const savingBio = ref(false);

const isSelfSpace = computed(() => {
  if (space.value?.is_self) return true;
  if (props.currentUser?.user_id && Number(props.currentUser.user_id) === Number(props.userId)) return true;
  return props.demoMode && Number(props.userId) === 201;
});

const avatarInitial = computed(() => {
  const name = String(space.value?.username || 'UP').trim();
  return name ? [...name][0].toUpperCase() : 'U';
});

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
  profileNotice.value = '';
  activeChannel.value = '';
  editingBio.value = false;
  try {
    if (props.demoMode) {
      const {DEMO_SERIES, getSharedDemoState} = await loadDemoModule();
      const demo = getSharedDemoState();
      const longList = Array.isArray(demo.longVideos) ? demo.longVideos : [];
      const replaced = new Set(longList.map(v => v.legacy_demo_id).filter(Boolean));
      const allDemoVideos = [
        ...longList,
        ...(demo.videos || []).filter(v => !replaced.has(v.video_id) && v.video_id !== 'demo-video-blender-sintel'),
      ];
      const targetId = Number(props.userId);
      const matched = allDemoVideos.filter(v => Number(v.author_id ?? v.owner_id) === targetId);
      const fallbackMatched = matched.length ? matched : (demo.videos || []).filter(v => Number(v.author_id ?? v.owner_id) === targetId);
      const rawList = fallbackMatched;
      const author = rawList[0]?.author_name || `创作者 #${props.userId}`;
      const list = rawList.map(v => ({ ...v, author_name: author }));
      space.value = {
        user_id: Number.isFinite(targetId) ? targetId : 1,
        username: author,
        bio: rawList[0]?.author_bio || (rawList.length ? '技术课程与面试实战分享，专注系统架构与可追溯证据复盘。' : '该创作者暂无公开作品。'),
        public_video_count: list.length,
        follower_count: rawList[0]?.follower_count || (1280 + list.length * 42),
        following_count: 36,
        viewer_following: Boolean(list[0]?.following),
        is_self: targetId === 201,
        videos: list,
      };
      bioDraft.value = space.value.bio || '';
      creatorSeries.value = DEMO_SERIES
        .filter(s => s.owner_id === targetId)
        .map(s => ({
          ...s,
          video_count: s.video_ids.length,
          items: s.video_ids.map(id => allDemoVideos.find(v => v.video_id === id || v.legacy_demo_id === id) || demo.videos.find(v => v.video_id === id)).filter(Boolean),
        }));
      selfFavorites.value = allDemoVideos.filter(v => v.favorited);
      selfFolders.value = [
        { folder_id: 'demo-folder-all', name: '秋招冲刺清单', description: '高频系统设计与分布式课程', item_count: selfFavorites.value.length },
      ];
      folderItemsById.value = { 'demo-folder-all': selfFavorites.value.map(v => v.video_id) };
      activeFolderId.value = '';
      folderVideos.value = [];
      selfLikes.value = allDemoVideos.filter(v => v.liked);
      const seenAuthors = new Map();
      for (const v of allDemoVideos) {
        const oid = v.author_id ?? v.owner_id;
        if (v.following && oid && !seenAuthors.has(oid)) {
          seenAuthors.set(oid, { user_id: oid, username: v.author_name, public_video_count: allDemoVideos.filter(x => (x.author_id ?? x.owner_id) === oid).length, follower_count: v.follower_count || 1200 });
        }
      }
      selfFollowing.value = [...seenAuthors.values()];
      return;
    }

    const [spaceRes, seriesRes] = await Promise.all([
      apiJson(`/community/users/${encodeURIComponent(props.userId)}/space`, { token: props.token }),
      apiJson(`/community/series?ownerId=${encodeURIComponent(props.userId)}`, { token: props.token }).catch(() => null),
    ]);
    space.value = spaceRes;
    bioDraft.value = spaceRes?.bio || '';
    creatorSeries.value = Array.isArray(seriesRes?.items) ? seriesRes.items : [];

    if (props.token && (spaceRes?.is_self || (props.currentUser?.user_id && Number(props.currentUser.user_id) === Number(props.userId)))) {
      const [favRes, likeRes, folRes, foldersRes] = await Promise.all([
        apiJson('/community/me/reactions?kind=FAVORITE&limit=24', { token: props.token }).catch(() => null),
        apiJson('/community/me/reactions?kind=LIKE&limit=24', { token: props.token }).catch(() => null),
        apiJson('/community/me/following?limit=30', { token: props.token }).catch(() => null),
        apiJson('/community/me/folders', { token: props.token }).catch(() => null),
      ]);
      selfFavorites.value = Array.isArray(favRes?.items) ? favRes.items : [];
      selfLikes.value = Array.isArray(likeRes?.items) ? likeRes.items : [];
      selfFollowing.value = Array.isArray(folRes?.items) ? folRes.items : [];
      selfFolders.value = Array.isArray(foldersRes?.items) ? foldersRes.items : [];
      activeFolderId.value = '';
      folderVideos.value = [];
      folderItemsById.value = {};
    }
  } catch (err) {
    space.value = null;
    errorText.value = String(err?.message || err);
  } finally {
    loading.value = false;
  }
}

async function selectFavoriteFolder(folderId) {
  activeFolderId.value = folderId;
  if (!folderId) {
    folderVideos.value = [];
    return;
  }
  if (props.demoMode || !props.token) {
    const ids = folderItemsById.value[folderId] || [];
    folderVideos.value = selfFavorites.value.filter(video => ids.includes(video.video_id));
    return;
  }
  try {
    const res = await apiJson(`/community/me/folders/${encodeURIComponent(folderId)}/videos`, { token: props.token });
    folderVideos.value = Array.isArray(res?.items) ? res.items : [];
    folderItemsById.value = {
      ...folderItemsById.value,
      [folderId]: folderVideos.value.map(video => video.video_id),
    };
  } catch (err) {
    errorText.value = String(err?.message || err);
  }
}

function isVideoInFolder(video, folderId) {
  if (!video || !folderId) return false;
  return (folderItemsById.value[folderId] || []).includes(video.video_id);
}

async function toggleFolderMembership(video, folderId) {
  if (!video || !folderId) return;
  const currentIds = folderItemsById.value[folderId] || [];
  const exists = currentIds.includes(video.video_id);
  try {
    if (props.demoMode || !props.token) {
      const nextIds = exists ? currentIds.filter(id => id !== video.video_id) : [...currentIds, video.video_id];
      folderItemsById.value = {...folderItemsById.value, [folderId]: nextIds};
      selfFolders.value = selfFolders.value.map(folder => folder.folder_id === folderId
        ? {...folder, item_count: nextIds.length}
        : folder);
      if (activeFolderId.value === folderId) {
        folderVideos.value = selfFavorites.value.filter(item => nextIds.includes(item.video_id));
      }
      profileNotice.value = exists ? '已移出收藏夹（体验态）' : '已加入收藏夹（体验态）';
      return;
    }
    const endpoint = '/community/me/folders/' + encodeURIComponent(folderId) + '/videos';
    await apiJson(endpoint, {
      token: props.token,
      method: exists ? 'DELETE' : 'POST',
      body: {video_id: video.video_id},
    });
    const nextIds = exists ? currentIds.filter(id => id !== video.video_id) : [...currentIds, video.video_id];
    folderItemsById.value = {...folderItemsById.value, [folderId]: nextIds};
    selfFolders.value = selfFolders.value.map(folder => folder.folder_id === folderId
      ? {...folder, item_count: nextIds.length}
      : folder);
    if (activeFolderId.value === folderId) folderVideos.value = folderVideos.value.filter(item => item.video_id !== video.video_id);
  } catch (err) {
    errorText.value = String(err?.message || err);
  }
}

async function createFavoriteFolder() {
  const clean = newFolderName.value.trim();
  if (!clean || creatingFolder.value) return;
  creatingFolder.value = true;
  errorText.value = '';
  try {
    if (props.demoMode || !props.token) {
      const folderId = 'demo-f-' + Date.now();
      selfFolders.value = [...selfFolders.value, { folder_id: folderId, name: clean, item_count: 0 }];
      folderItemsById.value = {...folderItemsById.value, [folderId]: []};
      newFolderName.value = '';
      profileNotice.value = `已新建收藏夹「${clean}」（体验态）`;
      return;
    }
    const created = await apiJson('/community/me/folders', {
      token: props.token,
      method: 'POST',
      body: { name: clean, description: '' },
    });
    selfFolders.value = [created, ...selfFolders.value];
    newFolderName.value = '';
    profileNotice.value = `已新建收藏夹「${clean}」`;
  } catch (err) {
    errorText.value = String(err?.message || err);
  } finally {
    creatingFolder.value = false;
  }
}

async function saveBio() {
  if (!space.value || savingBio.value) return;
  const clean = bioDraft.value.trim();
  savingBio.value = true;
  errorText.value = '';
  profileNotice.value = '';
  try {
    if (props.demoMode || !props.token) {
      space.value = { ...space.value, bio: clean };
      editingBio.value = false;
      profileNotice.value = '个人简介已更新（体验态）';
      return;
    }
    const res = await apiJson('/community/me/profile', {
      token: props.token,
      method: 'PATCH',
      body: { bio: clean },
    });
    space.value = { ...space.value, bio: res?.bio ?? clean };
    editingBio.value = false;
    profileNotice.value = '个人简介已保存。';
  } catch (err) {
    errorText.value = String(err?.message || err);
  } finally {
    savingBio.value = false;
  }
}

async function toggleFollow() {
  if (!space.value || followBusy.value || isSelfSpace.value) return;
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
      <div class="pf-ui-space__banner" :style="{ backgroundImage: `var(--space-banner-overlay), url(${bannerTexture})`, backgroundSize: 'cover', backgroundPosition: 'center' }">
        <button type="button" class="pf-ui-space__back" @click="emit('back')">
          <Icon name="chevron" :size="15" />返回发现广场
        </button>
        <div v-if="space" class="pf-ui-space__profile">
          <div class="pf-ui-space__avatar" aria-hidden="true">{{ avatarInitial }}</div>
          <div class="pf-ui-space__identity">
            <div class="pf-ui-space__name-row">
              <h1>{{ space.username }}</h1>
              <span class="pf-ui-up-tag">UP</span>
              <span v-if="isSelfSpace" class="pf-badge pf-badge--accent">我的空间</span>
            </div>
            <p class="pf-ui-space__bio">{{ space.bio || `技术课程与面试实战分享 · 共发布 ${space.public_video_count || 0} 个公开视频` }}</p>
          </div>
          <button
            v-if="isSelfSpace"
            type="button"
            class="btn btn-sm btn-ghost pf-ui-btn-following"
            data-space-edit-bio
            @click="activeTab = 'about'; editingBio = true"
          >
            <Icon name="edit" :size="14" />编辑简介
          </button>
          <button
            v-else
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

      <!-- 二层粘性导航 Tabs + 五维数据指标栏 -->
      <div v-if="space" class="pf-ui-space__nav-bar" data-space-nav-bar>
        <nav class="pf-ui-space__tabs" role="tablist" aria-label="个人空间栏目">
          <button type="button" role="tab" class="pf-ui-space__tab" :class="{ 'is-active': activeTab === 'uploads' }" data-space-tab="uploads" @click="activeTab = 'uploads'">
            投稿 ({{ space.public_video_count || 0 }})
          </button>
          <button type="button" role="tab" class="pf-ui-space__tab" :class="{ 'is-active': activeTab === 'popular' }" data-space-tab="popular" @click="activeTab = 'popular'">
            热门
          </button>
          <button type="button" role="tab" class="pf-ui-space__tab" :class="{ 'is-active': activeTab === 'series' }" data-space-tab="series" @click="activeTab = 'series'">
            合集 ({{ creatorSeries.length }})
          </button>
          <button v-if="isSelfSpace" type="button" role="tab" class="pf-ui-space__tab" :class="{ 'is-active': activeTab === 'favorites' }" data-space-tab="favorites" @click="activeTab = 'favorites'">
            收藏 ({{ selfFavorites.length }})
          </button>
          <button v-if="isSelfSpace" type="button" role="tab" class="pf-ui-space__tab" :class="{ 'is-active': activeTab === 'likes' }" data-space-tab="likes" @click="activeTab = 'likes'">
            点赞 ({{ selfLikes.length }})
          </button>
          <button v-if="isSelfSpace" type="button" role="tab" class="pf-ui-space__tab" :class="{ 'is-active': activeTab === 'following' }" data-space-tab="following" @click="activeTab = 'following'">
            关注 ({{ selfFollowing.length }})
          </button>
          <button type="button" role="tab" class="pf-ui-space__tab" :class="{ 'is-active': activeTab === 'about' }" data-space-tab="about" @click="activeTab = 'about'">
            简介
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
    <p v-if="profileNotice" class="message alert-success" role="status"><Icon name="check" /><span>{{ profileNotice }}</span></p>
    <div v-if="loading" class="pf-ui-skeleton-grid" role="status" aria-label="正在加载创作者空间">
      <div v-for="n in 4" :key="`sp-sk-${n}`" class="pf-ui-skeleton-card">
        <div class="pf-ui-skeleton-box pf-ui-skeleton-cover"></div>
        <div class="pf-ui-skeleton-box pf-ui-skeleton-line"></div>
        <div class="pf-ui-skeleton-box pf-ui-skeleton-line is-short"></div>
      </div>
    </div>

    <!-- 个人简介（本人可编辑） -->
    <section v-else-if="space && activeTab === 'about'" class="panel" data-space-about>
      <div class="pf-ui-section-head">
        <h3>创作者档案</h3>
        <button v-if="isSelfSpace && !editingBio" type="button" class="btn btn-ghost btn-sm" @click="editingBio = true">编辑简介</button>
      </div>
      <form v-if="isSelfSpace && editingBio" class="pf-bio-form" @submit.prevent="saveBio">
        <textarea v-model="bioDraft" rows="3" maxlength="280" placeholder="写一句介绍你的技术方向、代表系列或面试分享主题（最多 280 字）"></textarea>
        <div class="pf-inline-actions">
          <button type="submit" class="btn btn-primary btn-sm" :disabled="savingBio">{{ savingBio ? '保存中…' : '保存简介' }}</button>
          <button type="button" class="btn btn-ghost btn-sm" @click="editingBio = false">取消</button>
        </div>
      </form>
      <p v-else class="muted">{{ space.bio || `UP 主 ${space.username}（UID #${space.user_id}）专注于公开技术课程、系统架构拆解与面试证据复盘示范。所有公开视频均与个人私有面试工作区严格隔离。` }}</p>
    </section>

    <!-- 多 P 课程合集 -->
    <section v-else-if="space && activeTab === 'series'" class="pf-ui-space__videos" data-space-series>
      <h2>课程系列合集</h2>
      <div v-if="!creatorSeries.length" class="panel muted">该创作者暂未整理公开课程合集。</div>
      <div v-else class="pf-series-grid">
        <article v-for="s in creatorSeries" :key="s.series_id" class="panel panel-compact pf-series-card">
          <div class="pf-subcard__head">
            <h3>{{ s.title }}</h3>
            <span class="pf-badge pf-badge--brand pf-tabular">{{ s.video_count || s.items?.length || 0 }} 集</span>
          </div>
          <p class="muted">{{ s.description }}</p>
          <div v-if="s.items?.length" class="pf-ui-series-list">
            <button v-for="(v, idx) in s.items" :key="v.video_id" type="button" class="pf-ui-series-row" @click="emit('open-workbench', {...v, resume_ms: v.start_ms || 0, start_ms: v.start_ms || 0})">
              <span class="pf-badge pf-badge--neutral pf-tabular">P{{ idx + 1 }}</span>
              <span class="pf-ui-series-row__name">{{ v.title }}</span>
              <time class="muted pf-tabular">{{ formatDuration(v.duration_ms || 0) }}</time>
            </button>
          </div>
        </article>
      </div>
    </section>

    <!-- 我的收藏 / 我的点赞 -->
    <section v-else-if="space && (activeTab === 'favorites' || activeTab === 'likes')" class="pf-ui-space__videos" :data-space-list="activeTab">
      <div class="pf-ui-section-head">
        <h2>{{ activeTab === 'favorites' ? '我收藏的课程' : '我点赞的课程' }}</h2>
        <form v-if="activeTab === 'favorites' && isSelfSpace" class="pf-inline-actions" @submit.prevent="createFavoriteFolder">
          <input v-model="newFolderName" type="text" maxlength="64" placeholder="新建自定义收藏夹…" aria-label="新收藏夹名称" data-new-folder-input />
          <button type="submit" class="btn btn-primary btn-sm" :disabled="creatingFolder || !newFolderName.trim()" data-new-folder-submit>新建</button>
        </form>
      </div>
      <div v-if="activeTab === 'favorites' && selfFolders.length" class="pf-channel-bar" data-favorite-folders>
        <button type="button" class="pf-chip-btn" :class="{ 'is-active': !activeFolderId }" @click="selectFavoriteFolder('')">
          全部收藏 ({{ selfFavorites.length }})
        </button>
        <button
          v-for="f in selfFolders"
          :key="f.folder_id"
          type="button"
          class="pf-chip-btn"
          :class="{ 'is-active': activeFolderId === f.folder_id }"
          @click="selectFavoriteFolder(f.folder_id)"
        >
          {{ f.name }} ({{ f.item_count || 0 }})
        </button>
      </div>
      <div v-if="!(activeTab === 'favorites' ? (activeFolderId ? folderVideos : selfFavorites) : selfLikes).length" class="panel muted">
        暂无{{ activeTab === 'favorites' ? '收藏' : '点赞' }}记录。
      </div>
      <div v-else class="pf-ui-video-grid">
        <article
          v-for="video in (activeTab === 'favorites' ? (activeFolderId ? folderVideos : selfFavorites) : selfLikes)"
          :key="video.video_id"
          class="pf-ui-card"
          @click="emit('open-workbench', video)"
        >
          <div class="pf-ui-card__cover">
            <span
              v-if="video.cover_sprite?.sprite_url"
              class="pf-comm-card__sprite"
              :style="{
                backgroundImage: `url(${video.cover_sprite.sprite_url})`,
                backgroundSize: `${(video.cover_sprite.sprite_cols || 1) * 100}% ${(video.cover_sprite.sprite_rows || 1) * 100}%`,
                backgroundPosition: `${(video.cover_sprite.sprite_cols || 1) > 1 ? ((video.cover_sprite.sprite_col || 0) / (video.cover_sprite.sprite_cols - 1)) * 100 : 0}% ${(video.cover_sprite.sprite_rows || 1) > 1 ? ((video.cover_sprite.sprite_row || 0) / (video.cover_sprite.sprite_rows - 1)) * 100 : 0}%`,
              }"
              aria-hidden="true"
            ></span>
            <img v-else-if="video.cover_url" :src="video.cover_url" :alt="video.title" loading="lazy" />
            <AudioCover v-else-if="video.media_kind === 'MP3'" />
            <div v-else class="pf-ui-card__cover-fallback"><Icon name="video" :size="28" /><span>{{ video.channel_name || '精选课程' }}</span></div>
            <div class="pf-ui-card__overlay">
              <span class="pf-ui-card__stat"><Icon name="play" :size="12" />{{ formatCount(video.play_count || 0) }}</span>
              <span class="pf-ui-card__dur pf-tabular">{{ formatDuration(video.duration_ms || 0) }}</span>
            </div>
          </div>
          <div class="pf-ui-card__info">
            <h3 class="pf-ui-card__title">{{ video.title }}</h3>
            <div class="pf-ui-card__meta"><span>{{ video.author_name || '学习社区' }}</span></div>
            <select
              v-if="activeTab === 'favorites' && selfFolders.length"
              class="pf-folder-select"
              aria-label="将视频加入或移出收藏夹"
              @click.stop
              @change.stop="toggleFolderMembership(video, $event.target.value)"
            >
              <option value="">选择收藏夹</option>
              <option v-for="folder in selfFolders" :key="folder.folder_id" :value="folder.folder_id">
                {{ isVideoInFolder(video, folder.folder_id) ? '移出' : '加入' }} · {{ folder.name }}
              </option>
            </select>
          </div>
        </article>
      </div>
    </section>

    <!-- 我的关注 -->
    <section v-else-if="space && activeTab === 'following'" class="pf-ui-space__videos" data-space-following>
      <h2>我关注的 UP 主</h2>
      <div v-if="!selfFollowing.length" class="panel muted">暂未关注任何创作者。</div>
      <div v-else class="pf-following-grid">
        <button
          v-for="u in selfFollowing"
          :key="u.user_id"
          type="button"
          class="panel panel-compact pf-following-card"
          @click="emit('open-space', u.user_id)"
        >
          <span class="pf-ui-up-card__avatar">{{ String(u.username || 'U')[0].toUpperCase() }}</span>
          <div class="pf-following-card__meta">
            <strong>{{ u.username }}</strong>
            <small class="muted pf-tabular">{{ u.public_video_count || 0 }} 投稿 · {{ formatCount(u.follower_count || 0) }} 粉丝</small>
          </div>
        </button>
      </div>
    </section>

    <!-- 投稿 / 热门 -->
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
      <div v-if="!displayVideos.length" class="panel muted">该创作者暂未发布公开作品。</div>
      <div v-else class="pf-ui-video-grid">
        <article
          v-for="video in displayVideos"
          :key="video.video_id"
          class="pf-ui-card"
          @click="emit('open-workbench', video)"
        >
          <div class="pf-ui-card__cover">
            <span
              v-if="video.cover_sprite?.sprite_url"
              class="pf-comm-card__sprite"
              :style="{
                backgroundImage: `url(${video.cover_sprite.sprite_url})`,
                backgroundSize: `${(video.cover_sprite.sprite_cols || 1) * 100}% ${(video.cover_sprite.sprite_rows || 1) * 100}%`,
                backgroundPosition: `${(video.cover_sprite.sprite_cols || 1) > 1 ? ((video.cover_sprite.sprite_col || 0) / (video.cover_sprite.sprite_cols - 1)) * 100 : 0}% ${(video.cover_sprite.sprite_rows || 1) > 1 ? ((video.cover_sprite.sprite_row || 0) / (video.cover_sprite.sprite_rows - 1)) * 100 : 0}%`,
              }"
              aria-hidden="true"
            ></span>
            <img v-else-if="video.cover_url" :src="video.cover_url" :alt="video.title" loading="lazy" />
            <AudioCover v-else-if="video.media_kind === 'MP3'" />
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
