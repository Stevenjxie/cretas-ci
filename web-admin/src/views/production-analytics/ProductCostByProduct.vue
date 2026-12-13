<template>
  <div class="page">
    <div class="header">
      <h2>{{ t('production.productCost.title') }}</h2>
      <div class="controls">
        <el-date-picker v-model="range" type="daterange" value-format="YYYY-MM-DD" :clearable="false" />
        <el-button type="primary" :loading="loading" @click="load">{{ t('production.productCost.refresh') }}</el-button>
      </div>
    </div>
    <el-alert v-if="error" :title="error" type="error" :closable="false" show-icon />
    <template v-else-if="result">
      <p>{{ result.basisLabel }} · {{ t('production.productCost.orderCount', { count: result.totalOrders }) }}</p>
      <el-alert v-if="result.truncated" :title="t('production.productCost.truncated', { count: result.includedOrders })" type="warning" :closable="false" show-icon />
      <el-alert v-if="pageWarning" :title="pageWarning" type="warning" :closable="false" show-icon />
      <el-table v-if="result.groups.length" :data="result.groups" border stripe scrollbar-always-on>
        <el-table-column type="expand">
          <template #default="{ row }">
            <el-table :data="row.orders" border>
              <el-table-column prop="orderNumber" :label="t('production.productCost.order')" min-width="150" />
              <el-table-column :label="t('production.productCost.material')" min-width="130"><template #default="scope">{{ cell(scope.row.materialCost, row) }}</template></el-table-column>
              <el-table-column :label="t('production.productCost.labor')" min-width="130"><template #default="scope">{{ cell(scope.row.laborCost, row) }}</template></el-table-column>
              <el-table-column prop="outputQuantity" :label="t('production.productCost.output')" min-width="120" />
              <el-table-column :label="t('production.productCost.unitCost')" min-width="140"><template #default="scope">{{ cell(scope.row.unitCost, row, true) }}</template></el-table-column>
              <el-table-column :label="t('production.productCost.exclusionReason')" min-width="180"><template #default="scope">{{ codeLabel('reason', scope.row.ineligibleReason) }}</template></el-table-column>
            </el-table>
            <p v-for="(signal, i) in row.signals" :key="i">{{ codeLabel('signal', signal.code) }} · {{ signal.orderNumber || '' }} {{ signal.value == null ? '' : `${(signal.value * 100).toFixed(1)}%` }} {{ signal.detail || '' }}</p>
          </template>
        </el-table-column>
        <el-table-column prop="productName" :label="t('production.productCost.product')" min-width="180">
          <template #default="{ row }">
            {{ row.productName }}
            <div v-if="groupWarning(row)" class="cost-warning">{{ groupWarning(row) }}</div>
          </template>
        </el-table-column>
        <el-table-column prop="unit" :label="t('production.productCost.unit')" min-width="100" />
        <el-table-column :label="t('production.productCost.material')" min-width="140"><template #default="{ row }">{{ cell(row.sumMaterialCost, row) }}</template></el-table-column>
        <el-table-column :label="t('production.productCost.labor')" min-width="140"><template #default="{ row }">{{ cell(row.sumLaborCost, row) }}</template></el-table-column>
        <el-table-column prop="sumOutputQuantity" :label="t('production.productCost.output')" min-width="140" />
        <el-table-column :label="t('production.productCost.unitCost')" min-width="150"><template #default="{ row }">{{ cell(row.weightedUnitCost, row) }}</template></el-table-column>
        <el-table-column prop="eligibleCount" :label="t('production.productCost.eligible')" min-width="130" />
      </el-table>
      <el-empty v-else :description="t('production.productCost.empty')" />
    </template>
  </div>
</template>

<script setup lang="ts">
import { computed, onMounted, ref } from 'vue';
import { useT } from '@/i18n-pilot/useT';
import { get } from '@/api/request';
import { useAuthStore } from '@/store/modules/auth';
import { toDateString } from '@/utils/dateFormat';
import { usePageAiContexts } from '@/views/smart-bi/components/analysis/pageAiChat';
import { costReasons, incompleteCost, type CostStatus } from './costSummaryTotal';
import { productCostCell, type CostMask } from './productCost';

interface Order { orderNumber: string; materialCost: number | null; laborCost: number | null; outputQuantity: number | null; unitCost: number | null; ineligibleReason: string | null }
interface Signal { code: string; orderNumber: string | null; value: number | null; detail: string | null }
interface Group extends CostMask, CostStatus { productName: string; unit: string; sumMaterialCost: number | null; sumLaborCost: number | null; sumOutputQuantity: number | null; weightedUnitCost: number | null; eligibleCount: number; orders: Order[]; signals: Signal[] }
interface Result extends CostMask, CostStatus { basisLabel: string; totalOrders: number; includedOrders: number; truncated: boolean; groups: Group[] }
const { t } = useT();
const auth = useAuthStore();
const end = new Date();
const range = ref<[string, string]>([toDateString(new Date(end.getTime() - 30 * 86400000)), toDateString(end)]);
const result = ref<Result | null>(null);
const loading = ref(false);
const error = ref('');
const cell = (value: number | null, group: Group, detail = false) => productCostCell(value, { priceMasked: result.value?.priceMasked || group.priceMasked, secretMasked: group.secretMasked }, { price: t('production.productCost.masked'), secret: t('production.productCost.secret') }, detail);
const codeLabel = (kind: string, code: string | null) => {
  if (!code) return '—';
  const key = `production.productCost.${kind}.${code}`;
  const label = t(key);
  return label === key ? code : label;
};
function groupReasons(group: Group) {
  return [...costReasons(group), ...group.orders.filter(o => o.ineligibleReason).map(o => codeLabel('reason', o.ineligibleReason))];
}
function incompleteGroup(group: Group) {
  return !result.value?.priceMasked && !group.priceMasked && !group.secretMasked && group.costComplete === false;
}
function groupWarning(group: Group) {
  return incompleteGroup(group) ? incompleteCost({}, groupReasons(group)) : '';
}
const pageWarning = computed(() => {
  const page = result.value;
  if (!page?.groups.length || page.priceMasked) return '';
  const warnings = page.groups.filter(incompleteGroup);
  if (!warnings.length && (page.costComplete !== false || page.groups.some(g => g.secretMasked || g.priceMasked))) return '';
  return incompleteCost(page, warnings.flatMap(groupReasons));
});
const dataSummary = computed(() => {
  const page = result.value;
  if (!page) return error.value || t('production.productCost.empty');
  const lines = page.groups.map(group => {
    const warning = groupWarning(group);
    return `${group.productName}: ${cell(group.weightedUnitCost, group)}${warning ? ' · costComplete=false · ' + warning : ''}`;
  });
  if (page.truncated) lines.unshift(t('production.productCost.truncated', { count: page.includedOrders }));
  if (pageWarning.value) lines.unshift('costComplete=false · ' + pageWarning.value);
  return lines.join('; ');
});
usePageAiContexts(computed(() => t('production.productCost.title')), computed(() => [{
  key: 'product-cost', title: t('production.productCost.title'), dataScope: range.value.join(' - '), dataSummary: dataSummary.value,
}]));
async function load() {
  if (!auth.factoryId || !range.value) return;
  loading.value = true; error.value = ''; result.value = null;
  try {
    const response = await get<Result>(`/${auth.factoryId}/production/cost-summary/by-product`, { params: { startDate: range.value[0], endDate: range.value[1] } });
    if (response.success && response.data) result.value = response.data;
    else error.value = response.message || t('production.productCost.failed');
  } catch (e: unknown) { error.value = e instanceof Error ? e.message : t('production.productCost.failed'); }
  finally { loading.value = false; }
}
onMounted(load);
</script>

<style scoped>
.cost-warning { color: var(--cs-warning); }
.page { padding: 16px; }
.header { display: flex; justify-content: space-between; align-items: center; flex-wrap: wrap; gap: 12px; }
.controls { display: flex; flex-wrap: wrap; gap: 8px; }
</style>
