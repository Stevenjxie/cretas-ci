<script setup lang="ts">
defineProps<{ direction?: 'horizontal' | 'vertical'; contentPosition?: 'left' | 'center' | 'right'; borderStyle?: string }>();
</script>
<template>
  <USeparator :orientation="direction" :class="{
    '[&>[data-slot=border]:first-child]:flex-none [&>[data-slot=border]:first-child]:w-5': contentPosition === 'left',
    '[&>[data-slot=border]:last-child]:flex-none [&>[data-slot=border]:last-child]:w-5': contentPosition === 'right',
  }" :ui="borderStyle === 'dashed' ? { border: 'border-dashed' } : borderStyle === 'dotted' ? { border: 'border-dotted' } : undefined">
    <template v-if="$slots.default" #default><slot /></template>
  </USeparator>
</template>
