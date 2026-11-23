<script setup lang="ts">
import { computed } from 'vue';
const props = withDefaults(defineProps<{ percentage?: number | string; status?: string; showText?: boolean; strokeWidth?: number }>(),
  { percentage: 0, showText: true });
const progress = computed(() => Math.min(100, Math.max(0, Number(props.percentage))));
</script>

<template>
  <div class="flex items-center gap-2">
    <UProgress :model-value="progress" :color="status === 'exception' ? 'error' : status === 'success' || status === 'warning' ? status : 'primary'"
      :style="strokeWidth ? { '--compat-progress-height': strokeWidth + 'px' } : undefined"
      :ui="strokeWidth ? { base: 'h-[var(--compat-progress-height)]' } : undefined" />
    <slot v-if="showText" :percentage="progress">{{ progress }}%</slot>
  </div>
</template>
