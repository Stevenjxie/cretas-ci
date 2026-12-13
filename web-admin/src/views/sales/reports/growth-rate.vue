<script setup lang="ts">
import { CompatAlert, CompatDatePicker, CompatOption, CompatSelect, CompatTable, CompatTableColumn } from '@/components/compat';
import { useT } from '@/i18n-pilot/useT';
const { t } = useT();

import { ref, onMounted } from 'vue';
import { fetchGrowthRate, type GrowthReport } from '@/api/salesPreset';
import { missingAmount, useReportAmounts, reportErrorText, currentYearMonth } from './reportFormat';

const data = ref<GrowthReport | null>(null);
const { money, signedPct, rateClass, amountsHidden, amountsNote } = useReportAmounts(() => {
  const report = data.value;
  return !!report && (report.amountsHidden === true || report.months.some(missingAmount));
});
const loading = ref(false);
const errorText = ref('');
const endMonth = ref<string>(currentYearMonth());
const months = ref(12);

async function load(): Promise<void> {
  loading.value = true;
  errorText.value = '';
  try {
    const res = await fetchGrowthRate(endMonth.value, months.value);
    data.value = res?.data ?? null;
  } catch (e) {
    data.value = null;
    errorText.value = reportErrorText(e);
  } finally {
    loading.value = false;
  }
}

onMounted(load);
</script>

<template>
  <div class="growth-report">
    <div class="header">
      <h2>{{ t('sales.reports_growth_rate.text_832f2d56517d') }}</h2>
      <div class="filter">
        <span class="filter-label">{{ t('sales.reports_growth_rate.text_d95362e3aac3') }}</span>
        <CompatDatePicker v-model="endMonth" type="month" value-format="YYYY-MM" :clearable="false" />
        <span class="filter-label">{{ t('sales.reports_growth_rate.text_997a5e6e513f') }}</span>
        <CompatSelect v-model="months" style="width: 110px">
          <CompatOption :value="6" :label="t('sales.reports_growth_rate.label_a992567cf5f3')" />
          <CompatOption :value="12" :label="t('sales.reports_growth_rate.label_9643c59ea8ac')" />
          <CompatOption :value="24" :label="t('sales.reports_growth_rate.label_00fcd0b1c6c5')" />
        </CompatSelect>
        <UButton color="primary" :loading="loading" @click="load">{{ t('sales.reports_growth_rate.action_bcd6771e08ec') }}</UButton>
      </div>
    </div>

    <p class="hint">
      {{ t('sales.reports_growth_rate.text_16f98b286502') }}
    </p>

    <CompatAlert v-if="amountsHidden" :title="amountsNote" type="info" :closable="false" show-icon style="margin-bottom: 16px" />
    <CompatAlert v-if="errorText" :title="errorText" type="error" show-icon :closable="false" class="block" />

    <CompatTable class="cs-table" v-if="data" v-loading="loading" :data="[...data.months].reverse()" stripe>
      <CompatTableColumn :label="t('sales.reports_growth_rate.label_a27822d13506')" width="140">
        <template #default="{ row }">
          {{ row.yearMonth }}
          <UBadge variant="soft" v-if="row.isPartial" size="sm" color="info">{{ t('sales.reports_growth_rate.text_dc9591e56d50') }}</UBadge>
        </template>
      </CompatTableColumn>
      <CompatTableColumn prop="orderCount" :label="t('sales.reports_growth_rate.label_e56cb275b315')" width="90" />
      <CompatTableColumn :label="t('sales.reports_growth_rate.label_1b0b213a3af2')" width="160">
        <template #default="{ row }">{{ money(row.totalAmountWithTax) }}</template>
      </CompatTableColumn>
      <CompatTableColumn :label="t('sales.reports_growth_rate.label_692c48b73e2d')" width="150">
        <template #default="{ row }">{{ money(row.prevMonthAmountWithTax) }}</template>
      </CompatTableColumn>
      <CompatTableColumn :label="t('sales.reports_growth_rate.label_4139f37f26d1')" width="120">
        <template #default="{ row }">
          <span :class="rateClass(row.momRate)">{{ signedPct(row.momRate) }}</span>
        </template>
      </CompatTableColumn>
      <CompatTableColumn :label="t('sales.reports_growth_rate.label_68ad0af8fab4')" width="150">
        <template #default="{ row }">{{ money(row.lastYearAmountWithTax) }}</template>
      </CompatTableColumn>
      <CompatTableColumn :label="t('sales.reports_growth_rate.label_1caf9f92cdaa')" width="120">
        <template #default="{ row }">
          <span :class="rateClass(row.yoyRate)">{{ signedPct(row.yoyRate) }}</span>
        </template>
      </CompatTableColumn>
    </CompatTable>
  </div>
</template>

<style lang="scss" scoped>
.growth-report {
  padding: 16px;
  .header { display: flex; justify-content: space-between; align-items: center; flex-wrap: wrap; gap: 12px; margin-bottom: 8px; h2 { margin: 0; } .filter { display: flex; gap: 8px; align-items: center; } }
  .filter-label { font-size: 13px; color: #606266; }
  .hint { color: #909399; font-size: 12px; margin: 0 0 16px; }
  .block { margin-bottom: 16px; }
  .rate-up { color: var(--el-color-success); }
  .rate-down { color: var(--el-color-danger); }
}
</style>
