<script setup>
import {computed, onMounted, ref} from 'vue';
import Icon from '../../Icon.vue';
import {apiJson} from '../shared/apiClient.js';
import {loadDemoModule} from '../demo/demoLoader.js';

const props = defineProps({
  token: { type: String, default: '' },
  demoMode: { type: Boolean, default: false },
});

const CATEGORIES = [
  { id: '', label: '全部' },
  { id: 'GOAL', label: '求职目标' },
  { id: 'PREFERENCE', label: '复盘偏好' },
  { id: 'WEAKNESS', label: '薄弱项' },
  { id: 'BACKGROUND', label: '技术背景' },
];

const CATEGORY_LABELS = {
  GOAL: '求职目标',
  PREFERENCE: '复盘偏好',
  WEAKNESS: '薄弱项',
  BACKGROUND: '技术背景',
};

const FRIENDLY_KEY_LABELS = {
  target_role_2026: '目标岗位方向',
  redis_split_brain: '高并发易错点',
  feedback_style: '复盘输出偏好',
  project_stack: '常用技术栈',
  role_goal: '求职目标定位',
};

async function loadDemoState() {
  const mod = await loadDemoModule();
  return mod.getSharedDemoState();
}

const activeCategory = ref('');
const composerOpen = ref(false);
const items = ref([]);
const memoryEnabled = ref(true);
const toggleBusy = ref(false);
const weaknessSuggestions = ref([]);
const loadingSuggestions = ref(false);
const loading = ref(false);
const busy = ref(false);
const errorText = ref('');
const statusText = ref('');

const newCategory = ref('GOAL');
const newFactKey = ref('');
const newContent = ref('');
const newPriority = ref('ON_DEMAND');
const editingId = ref(null);
const editingContent = ref('');

const filteredItems = computed(() => {
  if (!activeCategory.value) return items.value;
  return items.value.filter(item => item.category === activeCategory.value);
});

function titleForMemory(item) {
  const key = String(item?.fact_key || '').trim();
  if (FRIENDLY_KEY_LABELS[key]) return FRIENDLY_KEY_LABELS[key];
  return CATEGORY_LABELS[item?.category] || '个人记录';
}

function slugifyKey(category, raw) {
  const cleaned = String(raw || '').trim();
  if (cleaned) return cleaned;
  return `${String(category || 'note').toLowerCase()}_${Date.now().toString(36)}`;
}

async function loadMemories() {
  loading.value = true;
  errorText.value = '';
  try {
    if (props.demoMode && !props.token) {
      const demo = await loadDemoState();
      items.value = [...(demo.memories || [])];
      if (typeof demo.memoryEnabled === 'boolean') memoryEnabled.value = demo.memoryEnabled;
      return;
    }
    const qs = activeCategory.value ? `?category=${encodeURIComponent(activeCategory.value)}` : '';
    const [res, settings] = await Promise.all([
      apiJson(`/memory${qs}`, { token: props.token }),
      apiJson('/memory/settings', { token: props.token }).catch(() => null),
    ]);
    items.value = Array.isArray(res?.items) ? res.items : [];
    if (settings && typeof settings.memory_enabled === 'boolean') {
      memoryEnabled.value = settings.memory_enabled;
    }
  } catch (err) {
    errorText.value = String(err?.message || err);
  } finally {
    loading.value = false;
  }
}

async function toggleMemoryGlobal() {
  if (toggleBusy.value) return;
  const next = !memoryEnabled.value;
  toggleBusy.value = true;
  errorText.value = '';
  try {
    if (props.demoMode && !props.token) {
      const demo = await loadDemoState();
      demo.memoryEnabled = next;
      memoryEnabled.value = next;
      statusText.value = next ? '已开启个人记忆自动召回。' : '已全局暂停个人记忆召回（所有会话不注入个人记忆）。';
      return;
    }
    const res = await apiJson('/memory/settings', {
      token: props.token,
      method: 'PATCH',
      body: { memory_enabled: next },
    });
    memoryEnabled.value = Boolean(res?.memory_enabled ?? next);
    statusText.value = memoryEnabled.value ? '已开启个人记忆自动召回。' : '已全局暂停个人记忆召回（零注入）。';
  } catch (err) {
    errorText.value = String(err?.message || err);
  } finally {
    toggleBusy.value = false;
  }
}

async function loadWeaknessSuggestions() {
  loadingSuggestions.value = true;
  errorText.value = '';
  try {
    if (props.demoMode && !props.token) {
      weaknessSuggestions.value = [
        { category: 'WEAKNESS', fact_key: 'weakness_outbox_dlq', content: '高频面试缺口：分布式事务 Outbox 死信重试与幂等退避策略', occurrences: 3 },
        { category: 'WEAKNESS', fact_key: 'weakness_mysql_gap_lock', content: '高频面试缺口：MySQL RR 隔离级别临键锁与间隙锁死锁排查', occurrences: 2 },
      ];
      return;
    }
    const res = await apiJson('/memory/suggestions/from-weakness', { token: props.token });
    weaknessSuggestions.value = Array.isArray(res?.items) ? res.items : [];
    if (!weaknessSuggestions.value.length) {
      statusText.value = '暂未发现尚未入库的重复面试薄弱项。';
    }
  } catch (err) {
    errorText.value = String(err?.message || err);
  } finally {
    loadingSuggestions.value = false;
  }
}

async function adoptWeaknessSuggestion(sug) {
  newCategory.value = sug.category || 'WEAKNESS';
  newFactKey.value = sug.fact_key || '';
  newContent.value = sug.content || '';
  newPriority.value = 'PINNED';
  await createMemory();
  weaknessSuggestions.value = weaknessSuggestions.value.filter(item => item.fact_key !== sug.fact_key);
}

async function createMemory() {
  errorText.value = '';
  statusText.value = '';
  if (!newContent.value.trim()) {
    errorText.value = '请填写想让助手记住的内容。';
    return;
  }
  const key = slugifyKey(newCategory.value, newFactKey.value);
  busy.value = true;
  try {
    if (props.demoMode && !props.token) {
      const demo = await loadDemoState();
      const existing = items.value.find(item => item.fact_key === key);
      if (existing) {
        existing.category = newCategory.value;
        existing.content = newContent.value.trim();
        existing.priority = newPriority.value;
        existing.version = (Number(existing.version) || 1) + 1;
        existing.status = 'ACTIVE';
        statusText.value = `已更新记忆「${titleForMemory(existing)}」（v${existing.version}）。`;
      } else {
        const created = {
          id: `mem-demo-${Date.now()}`,
          category: newCategory.value,
          fact_key: key,
          content: newContent.value.trim(),
          priority: newPriority.value,
          recall_count: 0,
          source_kind: 'USER_MANUAL',
          version: 1,
          status: 'ACTIVE',
          updated_at: new Date().toISOString(),
        };
        items.value = [created, ...items.value];
        demo.memories = [...items.value];
        statusText.value = '已记录新记忆（v1），立即生效。';
      }
      newFactKey.value = '';
      newContent.value = '';
      newPriority.value = 'ON_DEMAND';
      composerOpen.value = false;
      return;
    }

    const saved = await apiJson('/memory', {
      token: props.token,
      method: 'POST',
      body: {
        category: newCategory.value,
        fact_key: key,
        content: newContent.value.trim(),
        priority: newPriority.value,
        source_kind: 'USER_MANUAL',
      },
    });
    newFactKey.value = '';
    newContent.value = '';
    newPriority.value = 'ON_DEMAND';
    composerOpen.value = false;
    statusText.value = `已保存个人记忆（v${saved.version}），立即生效。`;
    await loadMemories();
  } catch (err) {
    errorText.value = String(err?.message || err);
  } finally {
    busy.value = false;
  }
}

function startEdit(item) {
  editingId.value = item.id;
  editingContent.value = item.content;
}

async function saveEdit(item) {
  const text = editingContent.value.trim();
  if (!text) return;
  busy.value = true;
  errorText.value = '';
  try {
    if (props.demoMode && !props.token) {
      const demo = await loadDemoState();
      item.content = text;
      item.version = (Number(item.version) || 1) + 1;
      demo.memories = [...items.value];
      editingId.value = null;
      statusText.value = `已更新「${titleForMemory(item)}」至 v${item.version}，立即生效。`;
      return;
    }
    const updated = await apiJson(`/memory/${encodeURIComponent(item.id)}`, {
      token: props.token,
      method: 'PUT',
      body: { content: text, category: item.category },
    });
    items.value = items.value.map(entry => (entry.id === item.id ? { ...entry, ...updated } : entry));
    editingId.value = null;
    statusText.value = `已更新「${titleForMemory(item)}」至 v${updated.version}，立即生效。`;
  } catch (err) {
    errorText.value = String(err?.message || err);
  } finally {
    busy.value = false;
  }
}

async function togglePause(item) {
  busy.value = true;
  errorText.value = '';
  const pausing = item.status === 'ACTIVE';
  try {
    if (props.demoMode && !props.token) {
      const demo = await loadDemoState();
      item.status = pausing ? 'PAUSED' : 'ACTIVE';
      item.version = (Number(item.version) || 1) + 1;
      demo.memories = [...items.value];
      statusText.value = pausing
        ? `已暂停「${titleForMemory(item)}」（v${item.version}），助手暂不参考该项。`
        : `已恢复「${titleForMemory(item)}」（v${item.version}）。`;
      return;
    }
    const action = pausing ? 'pause' : 'resume';
    const updated = await apiJson(`/memory/${encodeURIComponent(item.id)}/${action}`, {
      token: props.token,
      method: 'POST',
    });
    items.value = items.value.map(entry => (entry.id === item.id ? { ...entry, ...updated } : entry));
    statusText.value = pausing
      ? `已暂停「${titleForMemory(item)}」（v${updated.version}）。`
      : `已恢复「${titleForMemory(item)}」（v${updated.version}）。`;
  } catch (err) {
    errorText.value = String(err?.message || err);
  } finally {
    busy.value = false;
  }
}

async function revokeMemory(item) {
  busy.value = true;
  errorText.value = '';
  try {
    if (props.demoMode && !props.token) {
      const demo = await loadDemoState();
      items.value = items.value.filter(entry => entry.id !== item.id);
      demo.memories = [...items.value];
      statusText.value = `已遗忘「${titleForMemory(item)}」，修改已立即生效。`;
      return;
    }
    await apiJson(`/memory/${encodeURIComponent(item.id)}`, {
      token: props.token,
      method: 'DELETE',
    });
    items.value = items.value.filter(entry => entry.id !== item.id);
    statusText.value = `已遗忘「${titleForMemory(item)}」，修改已立即生效。`;
  } catch (err) {
    errorText.value = String(err?.message || err);
  } finally {
    busy.value = false;
  }
}

function selectCategory(cat) {
  activeCategory.value = cat;
  if (!props.demoMode && props.token) void loadMemories();
}

onMounted(() => {
  void loadMemories();
});
</script>

<template>
  <section class="pf-memory-panel" aria-label="个人记忆管理" data-memory-panel>
    <div class="pf-memory-toolbar">
      <div class="pf-category-pills" role="tablist" aria-label="记忆分类筛选">
        <button
          v-for="cat in CATEGORIES"
          :key="cat.id || 'all'"
          type="button"
          role="tab"
          class="pf-chip-btn pf-chip-btn--compact"
          :class="{ 'is-active': activeCategory === cat.id }"
          :aria-selected="activeCategory === cat.id ? 'true' : 'false'"
          @click="selectCategory(cat.id)"
        >
          {{ cat.label }}
        </button>
      </div>
      <div class="pf-inline-actions">
        <button
          type="button"
          class="btn btn-ghost btn-sm"
          :class="{ 'is-active': memoryEnabled }"
          :aria-pressed="memoryEnabled ? 'true' : 'false'"
          :disabled="toggleBusy"
          data-memory-global-toggle
          @click="toggleMemoryGlobal"
        >
          <Icon name="shield" :size="13" />{{ memoryEnabled ? '记忆总开关：已开启' : '记忆总开关：已暂停' }}
        </button>
        <button
          type="button"
          class="btn btn-ghost btn-sm"
          :disabled="loadingSuggestions"
          data-memory-weakness-btn
          @click="loadWeaknessSuggestions"
        >
          <Icon name="target" :size="13" />{{ loadingSuggestions ? '分析中…' : '从面试薄弱点导入' }}
        </button>
        <button
          type="button"
          class="btn btn-primary btn-sm pf-memory-new-btn"
          :aria-expanded="composerOpen ? 'true' : 'false'"
          data-toggle-memory-form
          @click="composerOpen = !composerOpen"
        >
          <Icon :name="composerOpen ? 'x' : 'plus'" :size="13" />{{ composerOpen ? '收起表单' : '记录新记忆' }}
        </button>
      </div>
    </div>

    <div class="pf-guard-banner" data-memory-guard-note>
      <Icon name="shield" :size="14" />
      <span>个人记忆<strong>由你掌控，修改、置顶或总开关关闭后立即生效</strong>；助手绝不擅自写删，未命中关键词的普通条目不注入噪音。<span class="sr-only">（宿主版本守卫）</span></span>
    </div>

    <div v-if="weaknessSuggestions.length" class="pf-memory-suggestions" data-weakness-suggestions>
      <div v-for="sug in weaknessSuggestions" :key="sug.fact_key" class="pf-memory-suggestion-card">
        <div>
          <span class="pf-badge pf-badge--warn">面试高频缺口 ×{{ sug.occurrences || 1 }}</span>
          <span>{{ sug.content }}</span>
        </div>
        <button type="button" class="btn btn-primary btn-sm" :disabled="busy" @click="adoptWeaknessSuggestion(sug)">
          采纳并置顶
        </button>
      </div>
    </div>

    <form v-if="composerOpen" class="pf-memory-form" data-memory-composer @submit.prevent="createMemory">
      <div class="pf-memory-form__row">
        <select v-model="newCategory" aria-label="记忆分类">
          <option value="GOAL">求职目标</option>
          <option value="PREFERENCE">复盘偏好</option>
          <option value="WEAKNESS">薄弱项</option>
          <option value="BACKGROUND">技术背景</option>
        </select>
        <select v-model="newPriority" aria-label="召回优先级">
          <option value="ON_DEMAND">按需匹配召回</option>
          <option value="PINNED">置顶保底召回（每轮注入）</option>
        </select>
        <input v-model="newFactKey" placeholder="简短标识（选填，便于后续更新）" aria-label="记忆标识" data-memory-key-input />
      </div>
      <textarea
        v-model="newContent"
        rows="2"
        placeholder="写下你想让助手长期记住的目标、偏好或薄弱项…"
        aria-label="记忆内容"
        data-memory-content-input
      ></textarea>
      <div class="pf-inline-actions">
        <button type="submit" class="btn btn-primary btn-sm" :disabled="busy" data-memory-add-btn>
          <Icon name="check" :size="14" />保存记忆
        </button>
        <button type="button" class="btn btn-ghost btn-sm" @click="composerOpen = false">取消</button>
      </div>
    </form>

    <p v-if="errorText" class="err-text" role="alert">{{ errorText }}</p>
    <p v-if="statusText" class="pf-status-ok" role="status" data-memory-status>{{ statusText }}</p>

    <div v-if="loading" class="muted">正在载入个人记忆…</div>
    <div v-else-if="!filteredItems.length" class="pf-empty-inline">
      <p class="muted">当前分类暂无记忆条目，点击上方「记录新记忆」即可添加。</p>
    </div>

    <ul v-else class="pf-memory-list">
      <li
        v-for="item in filteredItems"
        :key="item.id"
        class="pf-memory-card"
        :class="{ 'is-paused': item.status === 'PAUSED' }"
        :data-memory-id="item.id"
      >
        <div class="pf-memory-card__head">
          <span class="pf-badge pf-badge--brand">{{ CATEGORY_LABELS[item.category] || item.category }}</span>
          <span v-if="item.priority === 'PINNED'" class="pf-badge pf-badge--accent">置顶</span>
          <strong class="pf-memory-card__title" :title="item.fact_key">{{ titleForMemory(item) }}</strong>
          <span class="pf-badge pf-badge--neutral pf-tabular">v{{ item.version }}</span>
          <span class="pf-badge pf-badge--neutral pf-tabular" title="历史被助手召回次数">已召回 {{ item.recall_count || 0 }} 次</span>
          <span class="pf-badge" :class="item.status === 'ACTIVE' ? 'pf-badge--ok' : 'pf-badge--warn'" data-memory-item-status>
            {{ item.status === 'ACTIVE' ? '生效中' : '已暂停' }}
          </span>
        </div>

        <div v-if="editingId === item.id" class="pf-memory-edit">
          <textarea v-model="editingContent" rows="2" aria-label="编辑记忆内容"></textarea>
          <div class="pf-inline-actions">
            <button type="button" class="btn btn-primary btn-sm" :disabled="busy" @click="saveEdit(item)">保存更新</button>
            <button type="button" class="btn btn-ghost btn-sm" @click="editingId = null">取消</button>
          </div>
        </div>
        <p v-else class="pf-memory-card__body">{{ item.content }}</p>

        <div class="pf-memory-card__actions">
          <button type="button" class="pf-link-btn" :disabled="busy" @click="startEdit(item)">编辑</button>
          <button
            type="button"
            class="pf-link-btn"
            :disabled="busy"
            :data-memory-toggle="item.id"
            @click="togglePause(item)"
          >
            {{ item.status === 'ACTIVE' ? '暂停使用' : '恢复生效' }}
          </button>
          <button
            type="button"
            class="pf-link-btn pf-link-btn--danger"
            :disabled="busy"
            :data-memory-revoke="item.id"
            @click="revokeMemory(item)"
          >
            遗忘
          </button>
        </div>
      </li>
    </ul>
  </section>
</template>
