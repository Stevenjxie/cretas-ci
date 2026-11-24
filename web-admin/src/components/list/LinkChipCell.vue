<script setup lang="ts">
import { useT } from '@/i18n-pilot/useT';
import { computed } from 'vue';
import type { LinkChipCounts } from '@/composables/useLinkChipCounts';
import { factoryViewContext } from '@/store/modules/platformFactoryContext';

const { t: localize } = useT();

/**
 * Sprint 6 W3-A — Inline 3-chip link counter cell (文件 / 图片 / 合同).
 *
 * Reusable across 4 list views (sales / procurement / inventory / voucher)
 * to render the attachment count breakdown. Replaces Sprint 5 PR #58
 * unified `链:N` chip per HJ baseline (Round 12 §B.6 X2 + Round 13 §3).
 *
 * Usage:
 *   <el-table-column label="附件" width="200" align="center">
 *     <template #default="{ row }">
 *       <LinkChipCell :counts="countsFor(row.id)" />
 *     </template>
 *   </el-table-column>
 *
 * Empty state: all 3 counts = 0 renders "-" (column not visually noisy).
 */
const props = defineProps<{
  counts: LinkChipCounts;
}>();

const total = computed(() =>
  props.counts.fileCount + props.counts.imageCount + props.counts.contractCount
);
</script>

<template>
  <span v-if="factoryViewContext" :title="localize('common.linkchipcell.title_6a38d851fc89')" style="color: var(--text-color-secondary, #909399);">{{ localize('common.linkchipcell.text_43523cac435e') }}</span>
  <span v-else-if="total === 0" style="color: var(--text-color-secondary, #909399);">-</span>
  <span v-else class="link-chip-row">
    <el-tooltip placement="top">
      <template #content>
        <div style="line-height: 1.6;">
          <div><b>{{ localize('common.linkchipcell.text_39932f24fe11') }}</b>: {{ counts.fileCount }} (DOCUMENT / OTHER)</div>
          <div><b>{{ localize('common.linkchipcell.text_d24c10d37db0') }}</b>: {{ counts.imageCount }} (PHOTO / VIDEO)</div>
          <div><b>{{ localize('common.linkchipcell.text_06c891807ee3') }}</b>: {{ counts.contractCount }} (CONTRACT)</div>
          <div style="margin-top: 4px; color: var(--text-color-secondary);">{{ localize('common.linkchipcell.text_937588fcf8ac') }}</div>
        </div>
      </template>
      <span class="link-chip-row">
        <el-tag
          v-if="counts.fileCount > 0"
          type="info"
          size="small"
          effect="plain"
          class="link-chip"
        >{{ localize('common.linkchipcell.text_340e39b6f936', { count: counts.fileCount }) }}</el-tag>
        <el-tag
          v-if="counts.imageCount > 0"
          type="primary"
          size="small"
          effect="plain"
          class="link-chip"
        >{{ localize('common.linkchipcell.text_5f281273157f', { count: counts.imageCount }) }}</el-tag>
        <el-tag
          v-if="counts.contractCount > 0"
          type="success"
          size="small"
          effect="plain"
          class="link-chip"
        >{{ localize('common.linkchipcell.text_d82f11e58d03', { count: counts.contractCount }) }}</el-tag>
      </span>
    </el-tooltip>
  </span>
</template>

<style scoped>
.link-chip-row {
  display: inline-flex;
  align-items: center;
  gap: 4px;
  flex-wrap: wrap;
  justify-content: center;
}
.link-chip {
  /* Element Plus default small chip is fine; just tighten horizontal padding
     so 3 chips fit in a ~200px column without wrapping when counts are <=99. */
  padding-left: 6px;
  padding-right: 6px;
}
</style>
