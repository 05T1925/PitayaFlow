<script setup>
/*
 * PF-UI-04 B: 设置抽屉。
 *
 * 右侧抽屉不打断当前页面；左侧分组、右侧表单。所有控件都直接映射到
 * lib/prefs.js 的已知键，没有装饰性开关。Esc 关闭、Tab 环内循环、
 * 打开时焦点进面板、关闭后由父级把焦点还给触发按钮。
 */
import {computed,nextTick,onBeforeUnmount,onMounted,ref,watch} from 'vue';
import Icon from '../Icon.vue';
import ByokCredentialsPanel from './ByokCredentialsPanel.vue';
import {THEME_OPTIONS} from '../lib/theme.js';
import {reset} from '../lib/prefs.js';

const props = defineProps({
  open: {type: Boolean, default: false},
  prefs: {type: Object, required: true},
  reviewedCount: {type: Number, default: 0},
  token: {type: String, default: ''},
  demoMode: {type: Boolean, default: false},
});
const emit = defineEmits(['close', 'update', 'cleared']);

const groups = computed(() => {
  const base = [
    {id: 'appearance', label: '外观', icon: 'sun'},
    {id: 'playback', label: '播放与弹幕', icon: 'video'},
    {id: 'data', label: '数据与隐私', icon: 'shield'},
  ];
  if (props.token && !props.demoMode) {
    base.push({id: 'credentials', label: '模型凭据', icon: 'sparkle'});
  }
  base.push({id: 'shortcuts', label: '快捷键', icon: 'keyboard'});
  return base;
});

const activeGroup = ref('appearance');
const confirming = ref(false);
const clearedCount = ref(null);
const panel = ref(null);
const closeButton = ref(null);

const FOCUSABLE = 'button:not([disabled]), input:not([disabled]), select:not([disabled]), textarea:not([disabled]), a[href], [tabindex]:not([tabindex="-1"])';

function update(patch) {
  emit('update', patch);
}

function requestClose() {
  emit('close');
}

function setVolume(event) {
  const percent = Number(event.target.value);
  if (!Number.isFinite(percent)) return;
  update({volume: Math.min(1, Math.max(0, percent / 100))});
}

function confirmClear() {
  const result = reset();
  confirming.value = false;
  clearedCount.value = result.removed;
  emit('cleared', result.removed);
}

function focusableItems() {
  return [...(panel.value?.querySelectorAll(FOCUSABLE) || [])];
}

function onTabKeydown(event, index) {
  if (!['ArrowDown', 'ArrowUp', 'Home', 'End'].includes(event.key)) return;
  event.preventDefault();
  const list = groups.value;
  const last = list.length - 1;
  let next = index;
  if (event.key === 'ArrowDown') next = index === last ? 0 : index + 1;
  else if (event.key === 'ArrowUp') next = index === 0 ? last : index - 1;
  else if (event.key === 'Home') next = 0;
  else next = last;
  activeGroup.value = list[next].id;
  nextTick(() => document.getElementById(`settings-tab-${list[next].id}`)?.focus());
}

function onKeydown(event) {
  if (event.key !== 'Tab') return;
  const items = focusableItems();
  if (!items.length) return;
  const first = items[0];
  const last = items[items.length - 1];
  if (event.shiftKey && document.activeElement === first) {
    event.preventDefault();
    last.focus();
  } else if (!event.shiftKey && document.activeElement === last) {
    event.preventDefault();
    first.focus();
  }
}

function onDocumentKeydown(event) {
  if (!props.open || event.key !== 'Escape') return;
  event.preventDefault();
  requestClose();
}

watch(() => props.open, async open => {
  if (!open) {
    confirming.value = false;
    return;
  }
  activeGroup.value = 'appearance';
  clearedCount.value = null;
  await nextTick();
  closeButton.value?.focus();
}, {immediate: true});

onMounted(() => document.addEventListener('keydown', onDocumentKeydown));
onBeforeUnmount(() => document.removeEventListener('keydown', onDocumentKeydown));
</script>

<template>
  <div v-if="open" class="settings-layer">
    <div class="settings-backdrop" @click.self="requestClose"></div>
    <section
      ref="panel"
      class="settings-drawer"
      role="dialog"
      aria-modal="true"
      aria-labelledby="settings-title"
      @keydown="onKeydown"
    >
      <header class="settings-head">
        <h2 id="settings-title"><Icon name="settings" />设置</h2>
        <button ref="closeButton" type="button" class="settings-close" aria-label="关闭设置" @click="requestClose">
          <Icon name="x" :size="18" />
        </button>
      </header>

      <div class="settings-body">
        <nav class="settings-nav" aria-label="设置分组">
          <div class="settings-tablist" role="tablist" aria-orientation="vertical">
            <button
              v-for="(group, index) in groups"
              :id="`settings-tab-${group.id}`"
              :key="group.id"
              type="button"
              class="settings-tab"
              role="tab"
              :aria-selected="group.id === activeGroup ? 'true' : 'false'"
              :aria-controls="group.id === activeGroup ? 'settings-panel' : undefined"
              :tabindex="group.id === activeGroup ? 0 : -1"
              @click="activeGroup = group.id"
              @keydown="onTabKeydown($event, index)"
            >
              <Icon :name="group.icon" /><span>{{ group.label }}</span>
            </button>
          </div>
        </nav>

        <div id="settings-panel" class="settings-panels" role="tabpanel" :aria-labelledby="`settings-tab-${activeGroup}`">
          <section v-if="activeGroup === 'appearance'" class="settings-panel">
            <h3>外观</h3>
            <p class="settings-hint">选择后将立即应用到当前界面外观；跟随系统时会随系统外观实时切换。</p>
            <div class="settings-theme" role="radiogroup" aria-label="主题">
              <label v-for="option in THEME_OPTIONS" :key="option.value" class="theme-choice" :class="{'is-selected': prefs.theme === option.value}">
                <input
                  type="radio"
                  name="settings-theme"
                  :value="option.value"
                  :checked="prefs.theme === option.value"
                  @change="update({theme: option.value})"
                >
                <Icon :name="option.icon" />
                <span><strong>{{ option.label }}</strong><small>{{ option.hint }}</small></span>
              </label>
            </div>
          </section>

          <section v-else-if="activeGroup === 'playback'" class="settings-panel">
            <h3>播放与弹幕</h3>
            <p class="settings-hint">默认值在播放器挂载时应用；播放中手动调节不会回写偏好。</p>

            <div class="settings-field">
              <label for="settings-volume">默认音量</label>
              <output for="settings-volume">{{ Math.round(prefs.volume * 100) }}%</output>
            </div>
            <input id="settings-volume" class="settings-range" type="range" min="0" max="100" step="1"
              :value="Math.round(prefs.volume * 100)" @input="setVolume">

            <label class="settings-switch">
              <input type="checkbox" :checked="prefs.muted" @change="update({muted: $event.target.checked})">
              <span><strong>默认静音</strong><small>播放器挂载时保持静音，仍可手动取消。</small></span>
            </label>

            <label class="settings-switch">
              <input type="checkbox" :checked="prefs.danmakuEnabled" @change="update({danmakuEnabled: $event.target.checked})">
              <span><strong>弹幕默认开</strong><small>进入公开视频时是否显示弹幕层。</small></span>
            </label>

            <div class="settings-field">
              <label for="settings-density">弹幕密度</label>
            </div>
            <select id="settings-density" class="settings-select" :value="prefs.danmakuDensity"
              @change="update({danmakuDensity: $event.target.value})">
              <option value="low">少（3 轨）</option>
              <option value="medium">中（6 轨）</option>
              <option value="high">多（8 轨）</option>
            </select>

            <label class="settings-switch">
              <input type="checkbox" :checked="prefs.forceReducedMotion" @change="update({forceReducedMotion: $event.target.checked})">
              <span><strong>始终减少动效</strong><small>动画时长归零，弹幕改为不滚动的静态列表；优先于系统设置。</small></span>
            </label>
          </section>

          <section v-else-if="activeGroup === 'data'" class="settings-panel">
            <h3>数据与隐私</h3>
            <p class="settings-hint">这些数据只存在当前浏览器；清空只清本机浏览器的这几项，不影响服务端、录音或已发布的弹幕。</p>
            <dl class="settings-readout">
              <div><dt>本机转写浏览记录</dt><dd>{{ reviewedCount }} 条</dd></div>
              <div><dt>存储位置</dt><dd>本机浏览器（localStorage）</dd></div>
            </dl>
            <button type="button" class="settings-danger" @click="confirming = true">清空本机数据</button>
            <div v-if="confirming" class="settings-confirm" role="group" aria-label="确认清空本机数据">
              <p>只清本机浏览器里以 <code>pf-</code> / <code>pf_</code> 开头的键（偏好与本机转写浏览记录），<strong>不影响服务端数据</strong>。</p>
              <div class="settings-confirm-actions">
                <button type="button" @click="confirming = false">取消</button>
                <button type="button" class="settings-danger" @click="confirmClear">确认清空</button>
              </div>
            </div>
            <p v-if="clearedCount !== null" class="settings-status" role="status">已清空 {{ clearedCount }} 项本机数据。</p>
          </section>

          <ByokCredentialsPanel v-else-if="activeGroup === 'credentials' && token && !demoMode" :token="token" />

          <section v-else class="settings-panel">
            <h3>快捷键</h3>
            <p class="settings-hint">以下为当前真实键位（单场复盘页），不包含计划中的快捷键。</p>
            <ul class="settings-shortcuts">
              <li><kbd>Space</kbd><span>播放 / 暂停</span></li>
              <li><kbd>Alt</kbd><span>+</span><kbd>↑</kbd><span>/</span><kbd>↓</kbd><span>上一题 / 下一题</span></li>
              <li><kbd>Ctrl</kbd><span>/</span><kbd>⌘</kbd><span>+</span><kbd>S</kbd><span>保存修订</span></li>
            </ul>
          </section>
        </div>
      </div>
    </section>
  </div>
</template>
