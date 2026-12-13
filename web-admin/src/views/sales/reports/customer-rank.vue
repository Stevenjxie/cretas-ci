<script setup lang="ts">
import { CompatAlert, CompatDatePicker, CompatInputNumber, CompatTable, CompatTableColumn } from '@/components/compat';
import { useT } from '@/i18n-pilot/useT';
const { t } = useT();

import { computed, ref, onMounted } from 'vue';
import { missingAmount, useReportAmounts, reportErrorText } from './reportFormat';
import { fetchCustomerRank, type CustomerRankRow } from '@/api/salesPreset';

const data = ref<{ amountsHidden?: boolean; rank: CustomerRankRow[] } | null>(null);
const rows = computed(() => data.value?.rank ?? []);
const { money, amountsHidden, amountsNote } = useReportAmounts(() => {
  const report = data.value;
  return !!report && (report.amountsHidden === true || report.rank.some(missingAmount));
});
const loading = ref(false);
const error = ref<string | null>(null);
const dateRange = ref<[string, string] | null>(null);
const limit = ref(20);

async function load(): Promise<void> {
  loading.value = true;
  error.value = null;
  try {
    const [start, end] = dateRange.value ?? [undefined, undefined];
    const res = await fetchCustomerRank(start, end, limit.value);
    data.value = res?.data ?? null;
  } catch (e) {
    error.value = reportErrorText(e);
    data.value = null;
  } finally {
    loading.value = false;
  }
}

onMounted(load);
</script>

<template>
  <div class="customer-rank">
    <div class="header">
      <h2>{{ t('sales.reports_customer_rank.text_2dee7f8ee5e9') }}</h2>
      <div class="filter">
        <CompatDatePicker
          v-model="dateRange"
          type="daterange"
          value-format="YYYY-MM-DD"
          range-separator="至"
          :start-placeholder="t('sales.reports_customer_rank.start_placeholder_760506491eef')"
          :end-placeholder="t('sales.reports_customer_rank.end_placeholder_895cd52fbbb6')"
        />
        <CompatInputNumber v-model="limit" :min="1" :max="100" controls-position="right" />
        <UButton color="primary" @click="load">{{ t('sales.reports_customer_rank.action_bcd6771e08ec') }}</UButton>
      </div>
    </div>

    <CompatAlert v-if="amountsHidden" :title="amountsNote" type="info" :closable="false" show-icon style="margin-bottom: 16px" />
    <CompatAlert v-if="error" :title="error" type="error" :closable="false" show-icon style="margin-bottom: 16px" />

    <CompatTable class="cs-table" v-loading="loading" :data="rows" stripe>
      <CompatTableColumn prop="rank" :label="t('sales.reports_customer_rank.label_6570a98f2850')" width="80" />
      <CompatTableColumn prop="customerName" :label="t('sales.reports_customer_rank.label_ad4af312dbc2')" min-width="200" />
      <CompatTableColumn prop="orderCount" :label="t('sales.reports_customer_rank.label_e56cb275b315')" width="100" />
      <CompatTableColumn :label="t('sales.reports_customer_rank.label_1b0b213a3af2')" width="160">
        <template #default="{ row }">{{ money(row.totalAmountWithTax) }}</template>
      </CompatTableColumn>
      <CompatTableColumn :label="t('sales.reports_customer_rank.label_f58a43633141')" width="160">
        <template #default="{ row }">{{ money(row.taxableAmount) }}</template>
      </CompatTableColumn>
      <CompatTableColumn :label="t('sales.reports_customer_rank.label_6b7628bb89b8')" width="140">
        <template #default="{ row }">{{ money(row.taxAmount) }}</template>
      </CompatTableColumn>
      <CompatTableColumn :label="t('sales.reports_customer_rank.label_47bdb46b0bb1')" width="160">
        <template #default="{ row }">{{ money(row.paid) }}</template>
      </CompatTableColumn>
    </CompatTable>
  </div>
</template>

<style lang="scss" scoped>
.customer-rank {
  padding: 16px;
  .header { display: flex; justify-content: space-between; align-items: center; margin-bottom: 24px; h2 { margin: 0; } .filter { display: flex; gap: 12px; } }
}
</style>
