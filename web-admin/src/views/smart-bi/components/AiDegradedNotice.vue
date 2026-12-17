<script setup lang="ts">
defineProps<{ notice?: string }>();
</script>

<template>
  <div v-if="notice" role="status" data-testid="ai-degraded-notice" class="degraded-notice">{{ notice }}</div>
</template>

<style scoped>
.degraded-notice {
  color: var(--el-text-color-regular);
  font-size: 14px;
  font-weight: 500;
  line-height: 1.5;
  margin-bottom: 4px;
}
</style>
