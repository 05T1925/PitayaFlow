<script setup>
import {computed, ref, watch} from 'vue';
import TimestampText from '../../components/TimestampText.vue';
const props = defineProps({text:{type:String,default:''},maxMs:{type:Number,default:undefined}});
const emit = defineEmits(['seek']);
const expanded = ref(false);
const long = computed(() => [...props.text].length > 280);
const visible = computed(() => long.value && !expanded.value ? [...props.text].slice(0,280).join('') + '…' : props.text);
watch(() => props.text, () => {expanded.value = false;});
</script>
<template>
  <TimestampText :text="visible" :max-ms="maxMs" @seek="emit('seek', $event)" />
  <button v-if="long" type="button" data-comment-expand :aria-expanded="expanded" @click="expanded=!expanded">{{ expanded ? '收起' : '展开全文' }}</button>
</template>
