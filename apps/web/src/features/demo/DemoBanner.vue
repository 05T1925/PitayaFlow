<script setup>
import Icon from '../../Icon.vue';

const emit = defineEmits(['exit']);
</script>

<template>
  <aside class="pf-demo-banner" role="region" aria-label="免登录交互体验模式" data-demo-banner>
    <div class="pf-demo-banner__copy">
      <i class="pf-telemetry-dot" aria-hidden="true"></i>
      <span class="pf-demo-banner__text">体验模式 · 公开作品保留原声，面试为合成样本，互动仅在本页签内可见</span>
    </div>
    <div class="pf-demo-banner__actions">
      <button type="button" class="pf-demo-exit" @click="emit('exit')">
        <Icon name="logout" :size="13" />退出体验
      </button>
    </div>
  </aside>
</template>
