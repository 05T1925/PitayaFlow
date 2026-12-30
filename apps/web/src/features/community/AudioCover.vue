<script setup>
import {computed} from 'vue';
import Icon from '../../Icon.vue';

const props = defineProps({seed: {type: String, default: ''}});
const heights = computed(() => {
  let hash = 2166136261;
  for (const character of props.seed) hash = Math.imul(hash ^ character.codePointAt(0), 16777619);
  return Array.from({length: 24}, () => {
    hash = Math.imul(hash, 1664525) + 1013904223 | 0;
    return 4 + (hash >>> 16) % 24;
  });
});
</script>

<template>
  <span class="pf-listening-art" data-audio-cover>
    <svg viewBox="0 0 200 64" preserveAspectRatio="xMidYMid meet" aria-hidden="true">
      <path d="M2 32h196" stroke="currentColor" opacity=".35" />
      <path v-for="(height, i) in heights"
            :key="i" :d="`M${8 + i * 8} ${32 - height}v${2 * height}`"
            stroke="currentColor" stroke-width="3" stroke-linecap="round" />
    </svg>
    <span class="pf-listening-art__label"><Icon name="wave" :size="16" />音频</span>
  </span>
</template>

<style scoped>
.pf-listening-art {
  position: absolute;
  inset: 0;
  display: grid;
  place-items: center;
  color: #aaf5db;
  background: radial-gradient(ellipse at 80% 130%, #23897b, transparent 75%),
    linear-gradient(135deg, #152336, #244959);
}
.pf-listening-art > svg { width: 78%; max-height: 50%; }
.pf-listening-art__label {
  position: absolute;
  top: 9px;
  left: 10px;
  display: flex;
  align-items: center;
  gap: 4px;
  padding: 2px 7px;
  font-size: 12px;
  color: white;
  border-radius: 5px;
  background: #0d253da8;
}
</style>
