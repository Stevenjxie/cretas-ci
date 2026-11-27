<script setup lang="ts">
import { ElButton } from 'element-plus';
import { i18n } from '@/i18n';
import type { WriteNotAllowed } from '@/api/smartbi/intent-chat';

withDefaults(defineProps<{
  message: string;
  result: WriteNotAllowed;
  canNavigate?: boolean;
  inQuery?: boolean;
}>(), { canNavigate: true });
defineEmits<{ operate: [] }>();
const { t } = i18n.global;
</script>

<template>
  <div class="ai-read-only-write-notice" data-testid="ai-read-only-write-notice">
    <div>{{ message }}</div>
    <template v-if="canNavigate && result.destination === 'WEB_AI_OPERATE'">
      <el-button v-if="inQuery" type="primary" plain @click="$emit('operate')">
        {{ t('common.ask.goOperate') }}
      </el-button>
      <a v-else class="el-button el-button--primary is-plain" href="/smart-bi/query?operate=1">
        {{ t('common.ask.goOperate') }}
      </a>
    </template>
  </div>
</template>

<style scoped>
.ai-read-only-write-notice {
  display: flex;
  flex-direction: column;
  align-items: flex-start;
  gap: 8px;
  font-size: 16px;
  line-height: 1.5;
}
.ai-read-only-write-notice :deep(.el-button) {
  min-height: 44px;
}
</style>
