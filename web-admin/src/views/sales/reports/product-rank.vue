<script setup lang="ts">
import { CompatAlert, CompatDatePicker, CompatInputNumber, CompatTable, CompatTableColumn } from '@/components/compat';
import { useT } from '@/i18n-pilot/useT';
const { t } = useT();

import { computed, ref, onMounted } from 'vue';
import { missingAmount, useReportAmounts, reportErrorText } from './reportFormat';
import { fetchProductRank, type ProductRankRow } from '@/api/salesPreset';

const data = ref<{ amountsHidden?: boolean; rank: ProductRankRow[] } | null>(null);
const rows = computed(() => data.value?.rank ?? []);
const { money, amountsHidden, amountsNote } = useReportAmounts(() => {
  const report = data.value;
  return !!report && (report.amountsHidden === true || report.rank.some(missingAmount));
});
const loading = ref(false);
const error = ref<string | null>(null);
const dateRange = ref<[string, string] | null>(null);
const limit = ref(20);

function averageAmount(row: ProductRankRow, key: 'taxableAmount' | 'totalAmountWithTax'): number | null {
  const amount = row[key];
  return amountsHidden.value || amount == null || !(row.totalQty > 0) ? null : amount / row.totalQty;
}

async function load(): Promise<void> {
  loading.value = true;
  error.value = null;
  try {
    const [start, end] = dateRange.value ?? [undefined, undefined];
    const res = await fetchProductRank(start, end, limit.value);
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
  <div class="product-rank">
    <div class="header">
      <h2>{{ t('sales.reports_product_rank.text_a17fe8174332') }}</h2>
      <div class="filter">
        <CompatDatePicker
          v-model="dateRange"
          type="daterange"
          value-format="YYYY-MM-DD"
          range-separator="至"
          :start-placeholder="t('sales.reports_product_rank.start_placeholder_760506491eef')"
          :end-placeholder="t('sales.reports_product_rank.end_placeholder_895cd52fbbb6')"
        />
        <CompatInputNumber v-model="limit" :min="1" :max="100" controls-position="right" />
        <UButton color="primary" @click="load">{{ t('sales.reports_product_rank.action_bcd6771e08ec') }}</UButton>
      </div>
    </div>

    <CompatAlert v-if="amountsHidden" :title="amountsNote" type="info" :closable="false" show-icon style="margin-bottom: 16px" />
    <CompatAlert v-if="error" :title="error" type="error" :closable="false" show-icon style="margin-bottom: 16px" />

    <CompatTable class="cs-table" v-loading="loading" :data="rows" stripe>
      <CompatTableColumn prop="rank" :label="t('sales.reports_product_rank.label_6570a98f2850')" width="80" />
      <CompatTableColumn prop="productName" :label="t('sales.reports_product_rank.label_aea82737cc01')" min-width="200">
        <template #default="{ row }">{{ row.productName ?? row.productTypeId }}</template>
      </CompatTableColumn>
      <CompatTableColumn :label="t('sales.reports_product_rank.label_e46885514d87')" width="140">
        <template #default="{ row }">{{ row.totalQty.toLocaleString() }} {{ row.unit ?? '' }}</template>
      </CompatTableColumn>
      <CompatTableColumn :label="t('sales.reports_product_rank.label_ac9627ec54b4')" width="140">
        <template #default="{ row }">{{ money(averageAmount(row, 'taxableAmount')) }}</template>
      </CompatTableColumn>
      <CompatTableColumn :label="t('sales.reports_product_rank.label_b1c9b1474367')" width="140">
        <template #default="{ row }">{{ money(averageAmount(row, 'totalAmountWithTax')) }}</template>
      </CompatTableColumn>
      <CompatTableColumn :label="t('sales.reports_product_rank.label_1b0b213a3af2')" width="160">
        <template #default="{ row }">{{ money(row.totalAmountWithTax) }}</template>
      </CompatTableColumn>
      <CompatTableColumn :label="t('sales.reports_product_rank.label_f58a43633141')" width="160">
        <template #default="{ row }">{{ money(row.taxableAmount) }}</template>
      </CompatTableColumn>
      <CompatTableColumn :label="t('sales.reports_product_rank.label_6b7628bb89b8')" width="140">
        <template #default="{ row }">{{ money(row.taxAmount) }}</template>
      </CompatTableColumn>
      <CompatTableColumn prop="orderCount" :label="t('sales.reports_product_rank.label_e56cb275b315')" width="100" />
    </CompatTable>
  </div>
</template>

<style lang="scss" scoped>
.product-rank {
  padding: 16px;
  .header { display: flex; justify-content: space-between; align-items: center; margin-bottom: 24px; h2 { margin: 0; } .filter { display: flex; gap: 12px; } }
}
</style>
