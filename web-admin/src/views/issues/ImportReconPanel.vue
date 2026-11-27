<script setup lang="ts">
import { ref, watch } from 'vue';
import { useT } from '@/i18n-pilot/useT';
import { readImportReconSummary, type ImportReconSummary } from '@/api/importRecon';

const props = defineProps<{ factoryId: string; refreshKey: number }>();
const { t } = useT();
const summary = ref<ImportReconSummary>();
const busy = ref(false);
const failed = ref(false);

watch(() => [props.factoryId, props.refreshKey] as const, async ([factoryId], _previous, onCleanup) => {
  let current = true;
  onCleanup(() => { current = false; });
  summary.value = undefined;
  failed.value = false;
  busy.value = true;
  try {
    const response = await readImportReconSummary(factoryId);
    if (!current) return;
    if (response.success && response.data) summary.value = response.data;
    else failed.value = true;
  } catch {
    if (current) failed.value = true;
  } finally {
    if (current) busy.value = false;
  }
}, { immediate: true });
</script>

<template>
  <el-card shadow="never" data-testid="import-recon-panel">
    <p v-if="busy" role="status">{{ t('importRecon.loading') }}</p>
    <p v-else-if="failed" role="alert">{{ t('importRecon.readError') }}</p>
    <template v-else-if="summary">
      <p data-testid="import-recon-status" role="status">{{ t(`importRecon.status.${summary.status}`) }}</p>
      <template v-if="summary.run && !['FAILED', 'PENDING'].includes(summary.status)">
        <p v-if="summary.run.checkedDays > 0">
          {{ t('importRecon.checked', { days: summary.run.checkedDays, differences: summary.run.differences }) }}
        </p>
        <p v-if="summary.run.omitted > 0" role="alert" data-testid="import-recon-truncated">
          {{ t('importRecon.truncated', { count: summary.run.omitted }) }}
        </p>
        <ul v-if="summary.run.unchecked.length">
          <li v-for="(item, index) in summary.run.unchecked.slice(0, 10)" :key="index">
            <span v-if="item.date">{{ item.date }} · </span>
            <span v-if="item.source">{{ t(`importRecon.source.${item.source}`) }} · </span>
            {{ t(`importRecon.reason.${item.reason}`) }}
          </li>
          <li v-if="summary.run.unchecked.length > 10">
            {{ t('importRecon.moreDays', { count: summary.run.unchecked.length - 10 }) }}
          </li>
        </ul>
      </template>
      <p v-if="summary.openCount > 0">{{ t('importRecon.open', { count: summary.openCount }) }}</p>
      <p v-if="summary.openCount > summary.differences.length">
        {{ t('importRecon.firstRows', { count: summary.differences.length }) }}
      </p>
      <article v-for="diff in summary.differences" :key="`${diff.date}/${diff.code}`" class="difference">
        <strong>{{ t('importRecon.difference', {
          date: diff.date, code: diff.code, quantity: diff.difference, unit: t(`importRecon.unit.${diff.unit}`),
        }) }}</strong>
        <div v-for="(side, index) in [diff.day, diff.lot]" :key="index">
          {{ side.file }}<template v-if="side.sheets.length"> · {{ side.sheets.join(', ') }}</template> ·
          {{ side.quantity === null ? t('importRecon.noRecord') : `${side.quantity} ${t(`importRecon.unit.${diff.unit}`)}` }}
          <span v-if="side.lots.length"> · {{ t('importRecon.lots', { lots: side.lots.join(', ') }) }}</span>
        </div>
      </article>
    </template>
  </el-card>
</template>

<style scoped>
.difference { padding: 12px 0; border-top: 1px solid var(--el-border-color-lighter); overflow-wrap: anywhere; }
</style>
