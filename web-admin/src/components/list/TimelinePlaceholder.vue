<script setup lang="ts">
import { useT } from '@/i18n-pilot/useT';
import { Clock } from '@element-plus/icons-vue';

const { t: localize } = useT();

/**
 * U-VIEW-1 — timeline view placeholder. Full impl Sprint 5.
 */
</script>

<template>
  <el-empty :description="localize('common.timelineplaceholder.description_c2ea0ef2a99d')" :image-size="120">
    <template #image>
      <el-icon :size="64" color="var(--el-text-color-placeholder)">
        <Clock />
      </el-icon>
    </template>
  </el-empty>
</template>
