<script setup lang="ts">
defineProps<{ gutter?: number; justify?: string; align?: string; tag?: string }>();
</script>
<template>
  <component :is="tag || 'div'" class="flex flex-wrap"
    :style="{ '--compat-gutter': (gutter ?? 0) + 'px', marginInline: 'calc(var(--compat-gutter) / -2)', justifyContent: justify, alignItems: align === 'middle' ? 'center' : align === 'top' ? 'start' : align === 'bottom' ? 'end' : align }"><slot /></component>
</template>
