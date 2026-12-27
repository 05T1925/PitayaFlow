<script setup>
import {computed} from 'vue';
import {parseTimestamps} from '../lib/linkTimestamps.js';

/**
 * TimestampText — renders bracketed or standalone mm:ss / h:mm:ss labels as seek buttons.
 * Emits `seek` with milliseconds; invalid or out-of-range labels stay plain text.
 */
const props = defineProps({
  text: { type: String, default: '' },
  maxMs: { type: Number, default: undefined },
});
const emit = defineEmits(['seek']);
const parts = computed(() => parseTimestamps(props.text, props.maxMs === undefined ? {} : {maxMs: props.maxMs}));
</script>

<template>
  <template v-for="(part, index) in parts" :key="index">
    <button v-if="part.type === 'timestamp'" type="button" class="ts-link" :data-start-ms="part.startMs"
      @click="emit('seek', part.startMs)">{{ part.text }}</button>
    <template v-else>{{ part.text }}</template>
  </template>
</template>
