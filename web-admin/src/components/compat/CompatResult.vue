<script setup lang="ts">
import { computed } from 'vue';
const props = defineProps<{ title?: string; subTitle?: string; icon?: 'success' | 'warning' | 'error' | 'info' }>();
const iconName = computed(() => ({ success: 'circle-check', warning: 'triangle-alert', error: 'circle-x', info: 'info' })[props.icon ?? 'info']);
</script>
<template>
  <UEmpty :title="title" :description="subTitle" :icon="'i-lucide-' + iconName"
    :ui="{ icon: icon === 'success' ? 'text-success' : icon === 'warning' ? 'text-warning' : icon === 'error' ? 'text-error' : 'text-info' }">
    <template v-if="$slots.icon" #leading><slot name="icon" /></template>
    <template v-if="$slots.title" #title><slot name="title" /></template>
    <template v-if="$slots['sub-title']" #description><slot name="sub-title" /></template>
    <template v-if="$slots.extra" #actions><slot name="extra" /></template>
  </UEmpty>
</template>
