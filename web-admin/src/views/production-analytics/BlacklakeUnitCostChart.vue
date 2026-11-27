<script setup lang="ts">
import { computed, ref } from 'vue';
import type { ExternalCostData, ExternalCostMetrics } from '@/api/smartbi/factoryGold';
import { useT } from '@/i18n-pilot/useT';
import { effectiveLocale } from '@/i18n/preferences';
import BlacklakeBarChart from './BlacklakeBarChart.vue';

const props = defineProps<{ data: ExternalCostData; factoryId: string; dateRange?: string }>();
const { t } = useT();
const dataVersion = computed(() => JSON.stringify([
  props.data.costCollectedAt, props.data.issueCollectedAt, props.dateRange,
]));
const negativeOrders = computed(() => props.data.workOrders
  .filter(row => (row.materialCost ?? 0) < 0 || (row.totalCost ?? 0) < 0));
const isLaborOnly = (item: ExternalCostMetrics['unitCosts'][number]) =>
  item.zeroMaterialCostOrders > 0 && item.zeroMaterialCostOrders === item.workOrderCount;
// 平均单位成本按计量单位分组：不同单位不放进同一条轴
const unitGroups = computed(() => {
  const groups = new Map<string, { unit: string; orders: number; products: number }>();
  for (const row of props.data.products) {
    for (const item of row.unitCosts) {
      const group = groups.get(item.unit) ?? { unit: item.unit, orders: 0, products: 0 };
      group.orders += item.workOrderCount;
      group.products += 1;
      groups.set(item.unit, group);
    }
  }
  return [...groups.values()].sort((a, b) =>
    b.orders - a.orders || b.products - a.products || a.unit.localeCompare(b.unit, undefined, { numeric: true }));
});
const pickedUnit = ref<string | null>(null);
// 数据换了、所选单位不存在时回到工单数最多的单位
const costUnit = computed(() => unitGroups.value.some(group => group.unit === pickedUnit.value)
  ? pickedUnit.value : unitGroups.value[0]?.unit ?? null);
const unitCostMissingProducts = computed(() => props.data.products.filter(row => !row.unitCosts.length).length);
const unitCostTitle = computed(() => t('common.blacklakeCost.unitCostTitle', {
  unit: costUnit.value ?? t('common.blacklakeCost.unitFallback'),
}));
const unitBasis = computed(() => t('common.blacklakeCost.unitBasis', { unit: costUnit.value ?? '' }));
// 标题/口径随语言变，缓存键带上语言，避免不同语言的分析互相命中
const unitDataVersion = computed(() => `${dataVersion.value}|unit-cost|${costUnit.value}|${effectiveLocale.value}`);
const laborOnlyMark = computed(() => t('common.blacklakeCost.laborOnlyMark'));
const productPoints = computed(() => {
  const unit = costUnit.value;
  const points = props.data.products.flatMap(row => {
    const item = row.unitCosts.find(entry => entry.unit === unit);
    if (!item) return [];
    const name = row.productName || row.productCode;
    const labor = isLaborOnly(item);
    const mark = labor ? t('common.blacklakeCost.laborOnlyTag') : '';
    return [{
      label: (row.productName ? `${row.productName} · ${row.productCode}` : row.productCode) + mark,
      name,
      mark,
      value: item.cost,
      code: row.productCode,
      labor,
    }];
  });
  const nameCounts = new Map<string, number>();
  for (const { name } of points) {
    nameCounts.set(name, (nameCounts.get(name) ?? 0) + 1);
  }
  return points.map(point => ({
    ...point,
    axisLabel: nameCounts.get(point.name) === 1 ? point.name + point.mark : point.label,
  })).sort((a, b) => b.value - a.value);
});
// 只含人工的产品留在图上并标明，不进图下分析；负成本工单的产品同样不进分析
const productAnalysisPoints = computed(() => {
  const excluded = new Set(negativeOrders.value.map(row => row.productCode));
  return productPoints.value.filter(row => row.value >= 0 && !row.labor && !excluded.has(row.code));
});
</script>

<template>
  <el-card v-if="data.products.length && !data.permissionMessage" shadow="never">
    <template #header><h3>{{ unitCostTitle }}</h3></template>
    <el-radio-group v-if="unitGroups.length > 1" v-model="pickedUnit" size="small" class="unit-switch"
        :aria-label="t('common.blacklakeCost.unitSwitchLabel')">
      <el-radio-button v-for="group in unitGroups" :key="group.unit" :value="group.unit">{{ group.unit }}</el-radio-button>
    </el-radio-group>
    <p v-if="unitGroups.length > 1" class="basis">{{ t('common.blacklakeCost.unitSwitchHint') }}</p>
    <p v-if="unitCostMissingProducts" class="basis">
      {{ t('common.blacklakeCost.missingUnitCost', { count: unitCostMissingProducts }) }}
    </p>
    <p v-if="productPoints.some(point => point.labor)" class="basis">
      {{ t('common.blacklakeCost.laborOnlyNote', { mark: laborOnlyMark }) }}
    </p>
    <BlacklakeBarChart :points="productPoints" :analysis-points="productAnalysisPoints"
      :title="unitCostTitle" :unit-cost-unit="costUnit ?? undefined"
      :factory-id="factoryId"
      :basis="`${t('common.blacklakeCost.sourceBasis')} ${unitBasis}`"
      :data-version="unitDataVersion" cost />
  </el-card>
</template>

<style scoped>
h3 { margin: 0; }
.basis { margin: 0; font-size: 13px; color: var(--el-text-color-secondary); }
.unit-switch { margin-bottom: 8px; }
</style>
