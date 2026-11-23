<script setup lang="ts">
import { floatingPosition } from './nuxtValues';
defineProps<{
  content?: string; placement?: string; disabled?: boolean; showAfter?: number; hideAfter?: number;
  effect?: 'light' | 'dark'; teleported?: boolean; showArrow?: boolean;
}>();
</script>

<template>
  <UTooltip :text="content" :disabled="disabled" :content="floatingPosition(placement)"
    :delay-duration="showAfter" :portal="teleported ?? true" :arrow="showArrow ?? true"
    :ui="effect === 'light' ? { content: 'bg-default text-default' } : undefined">
    <slot />
    <template v-if="$slots.content" #content><slot name="content" /></template>
  </UTooltip>
</template>
