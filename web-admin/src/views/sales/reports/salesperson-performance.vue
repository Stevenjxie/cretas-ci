<script setup lang="ts">
import { CompatAlert, CompatDatePicker, CompatTable, CompatTableColumn } from '@/components/compat';
import { useT } from '@/i18n-pilot/useT';
const { t } = useT();

import { ref, onMounted } from 'vue';
import { fetchSalespersonPerformance, type SalespersonReport } from '@/api/salesPreset';
import { missingAmount, useReportAmounts, reportErrorText, monthToDateRange } from './reportFormat';

const data = ref<SalespersonReport | null>(null);
const { money, pct, amountsHidden, amountsNote } = useReportAmounts(() => {
  const report = data.value;
  return !!report && (report.amountsHidden === true || missingAmount(report.summary) || missingAmount(report.unassigned)
    || report.rank.some(missingAmount));
});
const loading = ref(false);
const errorText = ref('');
const dateRange = ref<[string, string]>(monthToDateRange());

async function load(): Promise<void> {
  loading.value = true;
  errorText.value = '';
  try {
    const [start, end] = dateRange.value ?? [undefined, undefined];
    const res = await fetchSalespersonPerformance(start, end);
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
  <div class="salesperson-report">
    <div class="header">
      <h2>{{ t('sales.reports_salesperson_performance.text_d6e68b0afccb') }}</h2>
      <div class="filter">
        <CompatDatePicker
          v-model="dateRange"
          type="daterange"
          value-format="YYYY-MM-DD"
          range-separator="至"
          :start-placeholder="t('sales.reports_salesperson_performance.start_placeholder_760506491eef')"
          :end-placeholder="t('sales.reports_salesperson_performance.end_placeholder_895cd52fbbb6')"
        />
        <UButton color="primary" :loading="loading" @click="load">{{ t('sales.reports_salesperson_performance.action_bcd6771e08ec') }}</UButton>
      </div>
    </div>

    <CompatAlert v-if="amountsHidden" :title="amountsNote" type="info" :closable="false" show-icon style="margin-bottom: 16px" />
    <CompatAlert v-if="errorText" :title="errorText" type="error" show-icon :closable="false" class="block" />

    <template v-if="data">
      <CompatAlert
        v-if="data.unassigned.orderCount > 0"
        type="warning"
        show-icon
        :closable="false"
        class="block"
        :title="`有 ${data.unassigned.orderCount} 张订单没有填写业务员(含税 ${money(data.unassigned.totalAmountWithTax)},占 ${pct(data.unassigned.share)}),未计入下面的排行`"
        :description="t('sales.reports_salesperson_performance.description_2682b61cfb3e')"
      />

      <div class="kpi-grid">
        <UCard><div class="label">{{ t('sales.reports_salesperson_performance.text_e56cb275b315') }}</div><div class="value">{{ data.summary.orderCount }}</div></UCard>
        <UCard><div class="label">{{ t('sales.reports_salesperson_performance.text_97b06c37d420') }}</div><div class="value">{{ data.summary.assignedOrderCount }}</div></UCard>
        <UCard><div class="label">{{ t('sales.reports_salesperson_performance.text_1b0b213a3af2') }}</div><div class="value primary">{{ money(data.summary.totalAmountWithTax) }}</div></UCard>
        <UCard><div class="label">{{ t('sales.reports_salesperson_performance.text_25f879d50e33') }}</div><div class="value">{{ data.rank.length }}</div></UCard>
      </div>

      <CompatTable class="cs-table" v-loading="loading" :data="data.rank" stripe :empty-text="t('sales.reports_salesperson_performance.empty_text_82c0f7c2d1b0')">
        <CompatTableColumn prop="rank" :label="t('sales.reports_salesperson_performance.label_6570a98f2850')" width="70" />
        <CompatTableColumn :label="t('sales.reports_salesperson_performance.label_5403222964c4')" min-width="140">
          <template #default="{ row }">{{ row.salespersonName ?? '—' }}</template>
        </CompatTableColumn>
        <CompatTableColumn prop="orderCount" :label="t('sales.reports_salesperson_performance.label_e56cb275b315')" width="90" />
        <CompatTableColumn prop="customerCount" :label="t('sales.reports_salesperson_performance.label_51e05cb2331b')" width="90" />
        <CompatTableColumn :label="t('sales.reports_salesperson_performance.label_1b0b213a3af2')" width="160">
          <template #default="{ row }">{{ money(row.totalAmountWithTax) }}</template>
        </CompatTableColumn>
        <CompatTableColumn :label="t('sales.reports_salesperson_performance.label_f58a43633141')" width="150">
          <template #default="{ row }">{{ money(row.taxableAmount) }}</template>
        </CompatTableColumn>
        <CompatTableColumn :label="t('sales.reports_salesperson_performance.label_0fe7ac5ab5d6')" width="100">
          <template #default="{ row }">{{ pct(row.share) }}</template>
        </CompatTableColumn>
        <CompatTableColumn :label="t('sales.reports_salesperson_performance.label_47bdb46b0bb1')" width="150">
          <template #default="{ row }">{{ money(row.paid) }}</template>
        </CompatTableColumn>
        <CompatTableColumn :label="t('sales.reports_salesperson_performance.label_a787653501cb')" width="150">
          <template #default="{ row }"><span :class="{ warn: !amountsHidden && row.unpaid > 0 }">{{ money(row.unpaid) }}</span></template>
        </CompatTableColumn>
      </CompatTable>
    </template>
  </div>
</template>

<style lang="scss" scoped>
.salesperson-report {
  padding: 16px;
  .header { display: flex; justify-content: space-between; align-items: center; margin-bottom: 16px; h2 { margin: 0; } .filter { display: flex; gap: 12px; } }
  .block { margin-bottom: 16px; }
  .kpi-grid { display: grid; grid-template-columns: repeat(auto-fill, minmax(180px, 1fr)); gap: 12px; margin-bottom: 16px; }
  .label { font-size: 12px; color: #909399; }
  .value { font-size: 20px; font-weight: 600; margin-top: 4px; &.primary { color: var(--el-color-primary); } }
  .warn { color: var(--el-color-warning); }
}
</style>
