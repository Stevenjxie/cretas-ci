<script setup lang="ts">
import { computed, ref } from 'vue';
import { elementColor } from './nuxtValues';

const props = withDefaults(defineProps<{
  title?: string; description?: string; color?: 'primary' | 'success' | 'warning' | 'error' | 'info';
  variant?: 'subtle' | 'solid'; close?: boolean;
  type?: string; effect?: string; closable?: boolean; showIcon?: boolean; center?: boolean; closeText?: string;
}>(), { close: undefined, closable: undefined });
const emit = defineEmits<{ close: [event: MouseEvent] }>();
const color = computed(() => props.color ?? elementColor(props.type, 'info'));
const icon = computed(() => ({ primary: 'info', info: 'info', neutral: 'info', success: 'circle-check', warning: 'triangle-alert', error: 'circle-x' })[color.value]);
const visible = ref(true);
function closeAlert(event: MouseEvent) {
  visible.value = false;
  emit('close', event);
}
</script>

<template>
  <UAlert v-if="visible" :title="title" :description="description" :color="color"
    :variant="variant ?? (effect === 'dark' ? 'solid' : 'subtle')" :class="{ 'text-center': center }"
    :icon="showIcon ? 'i-lucide-' + icon : undefined" :close="close ?? closable ?? true" @close="closeAlert">
    <template v-if="$slots.title" #title><slot name="title" /></template>
    <template v-if="$slots.default" #description><slot /></template>
    <template v-if="closeText && (close || closable)" #close><button type="button" @click="closeAlert">{{ closeText }}</button></template>
  </UAlert>
</template>
