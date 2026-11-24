<!-- web-admin/src/components/common/AiUploadHint.vue -->
<script setup lang="ts">
import { useT } from '@/i18n-pilot/useT';
const { t: localize } = useT();
/**
 * AiUploadHint — 「图片会发给 AI 识别」一句话提示。
 * 放在每个上传后会把图片 / PDF 交给 AI 识别的入口旁边 (图片识别不做名称脱敏, 见官网数据安全说明)。
 */
withDefaults(defineProps<{ kind?: 'image' | 'pdf' }>(), { kind: 'image' });
</script>

<template>
  <span class="ai-upload-hint" data-testid="ai-upload-hint">
    <span aria-hidden="true">ⓘ</span>
    {{ kind === 'pdf' ? localize('common.aiuploadhint.text_79a6b6cf12f8') : localize('common.aiuploadhint.text_404b188e251f') }}
  </span>
</template>

<style scoped>
.ai-upload-hint {
  display: inline-flex; align-items: center; gap: 4px;
  font-size: 13px; line-height: 1.6;
  white-space: nowrap; /* 放进不换行的工具栏 (库位页) 也不被挤成一字一行 */
  /* 对白底 6:1 (#909399 只有 3:1, 不够) */
  color: var(--el-text-color-regular, #606266);
}
</style>
