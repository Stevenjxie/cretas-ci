<script setup lang="ts">
import { computed, ref, watch } from 'vue';
import { getExternalCost, type ExternalCostData } from '@/api/smartbi/factoryGold';
import { useT } from '@/i18n-pilot/useT';
import { fmtMoney } from './costAnalysisFormat';

const props = withDefaults(defineProps<{ factoryId: string; canViewPrice: boolean; showUnitCosts?: boolean }>(), { showUnitCosts: true });
const { t } = useT();
const data = ref<ExternalCostData | null>(null);
const error = ref(false);
let generation = 0;
watch(() => [props.factoryId, props.canViewPrice] as const, async ([factoryId, allowed]) => {
  const current = ++generation;
  data.value = null;
  error.value = false;
  if (!factoryId || !allowed) return;
  try {
    const result = await getExternalCost({ factoryId }, true);
    if (current !== generation) return;
    if (!result.success || !result.data || result.data.permissionMessage) { error.value = true; return; }
    data.value = result.data;
  } catch {
    if (current === generation) error.value = true;
  }
}, { immediate: true });

const testProductCodes = computed(() => new Set(data.value?.workOrders
  .filter(row => row.workOrderCode === 'GD202611040010').map(row => row.productCode) ?? []));
const products = computed(() => [...(data.value?.products ?? [])].sort((a, b) =>
  Number(testProductCodes.value.has(a.productCode)) - Number(testProductCodes.value.has(b.productCode))));
const month = computed(() => (data.value?.workOrders ?? [])
  .map(row => row.costDate?.slice(0, 7) ?? '').filter(Boolean).sort().at(-1) ?? '');
const unitCosts = computed(() => {
  const groups = new Map<string, { cost: number; output: number }>();
  for (const row of data.value?.workOrders ?? []) {
    if (!row.costDate?.startsWith(month.value) || !row.outputUnit || row.totalCost == null || row.outputQty == null) continue;
    const group = groups.get(row.outputUnit) ?? { cost: 0, output: 0 };
    group.cost += row.totalCost;
    group.output += row.outputQty;
    groups.set(row.outputUnit, group);
  }
  return [...groups].filter(([, group]) => group.output > 0).map(([unit, group]) => ({ unit, cost: group.cost / group.output }));
});
</script>

<template>
  <section v-if="canViewPrice" data-testid="blacklake-overview">
    <el-alert v-if="error" :title="t('common.blacklakeCost.overviewError')" type="warning" :closable="false" />
    <template v-else-if="data && data.summary">
      <h3>{{ t('common.blacklakeCost.overview') }}</h3>
      <p>{{ t('common.blacklakeCost.overviewTotals', { cost: fmtMoney(data.summary.totalCost, 2), orders: data.summary.workOrderCount, products: data.products.length }) }}</p>
      <p v-if="data.summary.costUnreliableOrders">
        {{ t('common.blacklakeCost.unreliable.excluded', {
          count: data.summary.costUnreliableOrders, amount: fmtMoney(data.summary.excludedTotalCost ?? null, 2),
        }) }}
      </p>
      <p>{{ t('common.blacklakeCost.overheadExcluded') }}</p>
      <h3 v-if="showUnitCosts">{{ t('common.blacklakeCost.monthUnits', { month }) }}</h3>
      <el-table v-if="showUnitCosts" :data="unitCosts" data-testid="blacklake-unit-summary">
        <el-table-column prop="unit" :label="t('common.blacklakeCost.unitFallback')" />
        <el-table-column :label="t('common.blacklakeCost.detail.unitCost')">
          <template #default="{ row }">{{ fmtMoney(row.cost, 4) }}</template>
        </el-table-column>
      </el-table>
      <h3>{{ t('common.blacklakeCost.productDetails') }}</h3>
      <el-table :data="products" data-testid="blacklake-overview-products">
        <el-table-column prop="productName" :label="t('common.blacklakeCost.productDetails')">
          <template #default="{ row }">{{ row.productName || row.productCode }} <el-tag v-if="testProductCodes.has(row.productCode)" type="warning">{{ t('common.blacklakeCost.testOrder') }}</el-tag></template>
        </el-table-column>
        <el-table-column :label="t('common.blacklakeCost.detail.totalCost')">
          <template #default="{ row }">{{ fmtMoney(row.totalCost, 2) }}</template>
        </el-table-column>
      </el-table>
    </template>
  </section>
</template>
