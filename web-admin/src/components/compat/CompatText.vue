<script setup lang="ts">
defineProps<{ type?: string; size?: string; tag?: string; truncated?: boolean; lineClamp?: string | number }>();
</script>
<template>
  <component :is="tag || 'span'" :class="[
    { 'text-primary': type === 'primary', 'text-success': type === 'success', 'text-warning': type === 'warning',
      'text-error': type === 'danger' || type === 'error', 'text-muted': !type || type === 'info', 'text-sm': size === 'small', 'text-lg': size === 'large',
      'block truncate': truncated, 'line-clamp-[var(--compat-lines)]': lineClamp != null },
  ]" :style="{ '--compat-lines': lineClamp }"><slot /></component>
</template>
