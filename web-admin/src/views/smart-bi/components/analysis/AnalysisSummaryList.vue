<script setup lang="ts">
/**
 * 综合分析块统一列表 (B530)：不折叠，直接列前 5 条，其余放「查看全部」对话框；
 * 重复要点去重；每条按 Markdown 渲染（加粗、表格），经 DOMPurify 清洗。
 */
import { computed, ref } from 'vue';
import { renderAiMarkdown } from '@/utils/aiMarkdown';
import { useT } from '@/i18n-pilot/useT';
import { SUMMARY_TOP, dedupeSummaryItems } from './analysisSummary';

const props = withDefaults(defineProps<{ items: readonly (string | null | undefined)[]; title?: string; limit?: number }>(), {
  title: '', limit: SUMMARY_TOP,
});
const { t } = useT();
const open = ref(false);
const unique = computed(() => dedupeSummaryItems(props.items));
const top = computed(() => unique.value.slice(0, props.limit));
const html = (text: string) => renderAiMarkdown(text);
</script>

<template>
  <div class="analysis-summary-list" data-testid="analysis-summary-list">
    <ol class="summary-items">
      <li v-for="item in top" :key="item" data-testid="analysis-summary-item" v-html="html(item)" />
    </ol>
    <el-button v-if="unique.length > top.length" link type="primary" data-testid="analysis-summary-all" @click="open = true">
      {{ t('common.analysisSummary.viewAll', { count: unique.length }) }}
    </el-button>
    <el-dialog v-model="open" :title="title || t('common.analysisSummary.allTitle')" width="min(760px, 94vw)" append-to-body>
      <ol class="summary-items">
        <li v-for="item in unique" :key="item" data-testid="analysis-summary-dialog-item" v-html="html(item)" />
      </ol>
    </el-dialog>
  </div>
</template>

<style scoped>
.summary-items { margin: 7px 0 6px; padding-inline-start: 22px; }
.summary-items li { line-height: 1.65; margin-bottom: 4px; }
.summary-items :deep(p) { margin: 0; }
.summary-items :deep(table) { border-collapse: collapse; margin: 6px 0; font-size: 13px; }
.summary-items :deep(th), .summary-items :deep(td) { border: 1px solid var(--el-border-color-light); padding: 4px 8px; text-align: left; }
.summary-items :deep(strong) { color: var(--el-text-color-primary); }
</style>
