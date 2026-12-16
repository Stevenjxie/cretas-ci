<script setup lang="ts">
import { useT } from '@/i18n-pilot/useT';
const { t } = useT();
import { computed, nextTick, onBeforeUnmount, ref, watch } from 'vue';
import { getShipmentSkuMargin, type ShipmentSkuMargin, type ShipmentSkuMarginRow } from '@/api/financeReport';
import { SHIPMENT_COST_SOURCE_INCOMPLETE } from '@/api/financeReportCodes';
import { fmtMoney, fmtPct } from './skuMarginData';
import { useRoute } from 'vue-router';
import { readSourceLocation, shipmentSourceUrl } from './shipmentMarginNavigation';
import { samePeriodIncomeUrl } from '@/utils/financeReportPeriod';
import type { CsTableColumn } from '@/types/csTable';

const props = defineProps<{
  factoryId: string;
  period: [string, string] | null;
  refreshKey: number;
}>();
const data = ref<ShipmentSkuMargin | null>(null);
const error = ref('');
const costIncomplete = ref(false);
const loading = ref(false);
const selected = ref<ShipmentSkuMarginRow | null>(null);
const sourceVisible = ref(false);
const route = useRoute();
const focusedLine = ref<number | null>(null);
const sourceElements = ref<HTMLElement[]>([]);
const sourceNotice = ref('');
let consumedLocation = '';
const sourceLocation = computed(() => readSourceLocation(route.query, props.factoryId));
let sequence = 0;
const period = computed<[string, string]>(() => {
  if (props.period) return props.period;
  const now = new Date();
  const prefix = `${now.getFullYear()}-${String(now.getMonth() + 1).padStart(2, '0')}`;
  return [`${prefix}-01`, `${prefix}-${new Date(now.getFullYear(), now.getMonth() + 1, 0).getDate()}`];
});
const incomeUrl = computed(() => samePeriodIncomeUrl(props.factoryId, period.value));
const hasReturnReconciliation = computed(() => {
  const current = data.value;
  return current?.financialStatement && [current.reconciliationReturnedRevenue, current.reconciliationReturnedCost,
    current.reconciliationNetRevenue, current.reconciliationNetCost, current.reconciliationNetGrossProfit]
    .every(value => typeof value === 'number' && Number.isFinite(value));
});
const reconciliationRoundingDifference = computed(() => {
  const current = data.value;
  if (current?.totalCost == null || current.reconciliationReturnedCost == null || current.reconciliationNetCost == null) return null;
  return (Math.round(current.reconciliationNetCost * 100) - Math.round(current.totalCost * 100)
    + Math.round(current.reconciliationReturnedCost * 100)) / 100;
});
watch(() => [props.factoryId, ...period.value, props.refreshKey], async () => {
  const current = ++sequence;
  selected.value = null;
  sourceVisible.value = false;
  focusedLine.value = null;
  sourceNotice.value = '';
  data.value = null;
  error.value = '';
  costIncomplete.value = false;
  if (!props.factoryId) { loading.value = false; return; }
  loading.value = true;
  try {
    const response = await getShipmentSkuMargin(props.factoryId, ...period.value);
    if (current !== sequence) return;
    if (!response.success || !response.data) throw new Error(response.message || t('smartbi.skuMargin.failedToLoadActualShipmentProfit'));
    data.value = response.data;
  } catch (cause) {
    if (current === sequence) {
      if ((cause as { code?: unknown } | null)?.code === SHIPMENT_COST_SOURCE_INCOMPLETE) costIncomplete.value = true;
      else error.value = cause instanceof Error ? cause.message : t('smartbi.skuMargin.readFailedTryAgainLater');
    }
  } finally {
    if (current === sequence) loading.value = false;
  }
}, { immediate: true });
onBeforeUnmount(() => { sequence++; });
watch([data, sourceLocation], () => {
  const target = sourceLocation.value;
  if (!target) {
    if (consumedLocation) { selected.value = null; sourceVisible.value = false; focusedLine.value = null; sourceNotice.value = ''; }
    consumedLocation = ''; return;
  }
  if (!data.value || data.value.periodStart !== target.period[0] || data.value.periodEnd !== target.period[1]) return;
  const key = JSON.stringify(target);
  if (key === consumedLocation) return;
  consumedLocation = key;
  selected.value = null;
  sourceVisible.value = false;
  focusedLine.value = null;
  const row = data.value.rows.find(row => row.productTypeId === target.productTypeId
    && row.sources?.some(source => source.shipmentLineId === target.lineId));
  if (!row) { sourceNotice.value = t('smartbi.skuMargin.shipmentSourceNotFoundInThis'); return; }
  sourceNotice.value = '';
  showSources(row);
  focusedLine.value = target.lineId;
});
function focusSource() {
  sourceElements.value.find(element => element.dataset.sourceLineId === String(focusedLine.value))?.scrollIntoView?.({ block: 'center' });
}
function sumDisplayed(field: 'cost' | 'revenue'): number | null {
  const sources = selected.value?.sources;
  if (!sources?.length || sources.some(source => source[field] === null || !Number.isFinite(source[field]))) return null;
  return sources.reduce((cents, source) => cents + Math.round(source[field]! * 100), 0) / 100;
}
const sourceRevenue = computed(() => sumDisplayed('revenue'));
const sourceCost = computed(() => sumDisplayed('cost'));
const displayDifference = computed(() => selected.value?.cost == null || sourceCost.value === null ? null
  : (Math.round(selected.value.cost * 100) - Math.round(sourceCost.value * 100)) / 100);
function unitName(unit: string): string {
  const units: Record<string, string> = {
    kg: t('smartbi.skuMargin.kg'), g: t('smartbi.skuMargin.g'),
    box: t('smartbi.skuMargin.box'), case: t('smartbi.skuMargin.case'), bag: t('smartbi.skuMargin.bag'),
  };
  return units[unit.toLowerCase()] || unit;
}
function showSources(row: ShipmentSkuMarginRow) {
  focusedLine.value = null;
  selected.value = row;
  sourceVisible.value = true;
}
type Row = ShipmentSkuMarginRow;
type Batch = NonNullable<ShipmentSkuMarginRow['sources']>[number]['batches'][number];
const R = { class: { th: 'text-right', td: 'text-right' } };
const productColumns = computed<CsTableColumn<Row>[]>(() => [
  { id: 'productName', accessorKey: 'productName', header: t('smartbi.skuMargin.finishedProduct') },
  { id: 'quantity', header: t('smartbi.skuMargin.quantityShipped'), meta: R },
  { id: 'revenue', header: t('smartbi.skuMargin.shipmentRevenue'), meta: R },
  { id: 'cost', header: t('smartbi.skuMargin.actualCostOfSales'), meta: R },
  { id: 'grossProfit', header: t('smartbi.skuMargin.grossProfit'), meta: R },
  { id: 'marginRate', header: t('smartbi.skuMargin.grossMargin'), meta: R },
  { id: 'sources', header: t('smartbi.skuMargin.shipmentSources') },
]);
const batchColumns = computed<CsTableColumn<Batch>[]>(() => [
  { id: 'batchNumber', header: t('smartbi.skuMargin.shippedBatch') },
  { id: 'quantity', header: t('smartbi.skuMargin.stockDeducted'), meta: R },
  { id: 'unitCost', header: t('smartbi.skuMargin.approvedUnitCost'), meta: R },
  { id: 'cost', header: t('smartbi.skuMargin.batchCostOfSales'), meta: R },
]);
// 来源弹窗打开后把被链接定位的那一行滚到视野中央
watch([sourceVisible, focusedLine], async ([visible]) => {
  if (!visible) return;
  await nextTick();
  focusSource();
});
function onSourceOpenChange(next: boolean) { sourceVisible.value = next; }
function traceUrl(batchNumber: string): string {
  return `/production/traceability?batchNumber=${encodeURIComponent(batchNumber)}`;
}
</script>

<template>
  <section class="shipment-margin" :aria-label="t('smartbi.skuMargin.actualShipmentGrossProfit')" data-testid="shipment-margin">
    <h3>{{ t('smartbi.skuMargin.actualShipmentGrossProfit') }}</h3>
    <p class="basis">
      {{ t('smartbi.skuMargin.periodToOnlyShippedOrDelivered', { v0: period[0], v1: period[1] }) }}
    </p>
    <p v-if="loading" class="basis" data-testid="shipment-margin-loading">{{ t('smartbi.skuMargin.loading') }}</p>
    <UAlert v-if="sourceNotice" :title="sourceNotice" color="warning" variant="soft" icon="i-lucide-triangle-alert" class="mb-3" data-type="warning" />
    <UAlert v-if="costIncomplete" color="warning" variant="soft" icon="i-lucide-triangle-alert" class="mb-3"
      data-type="warning" data-testid="shipment-margin-cost-incomplete"
      :title="t('smartbi.skuMargin.cannotCalculateSKUProfitBecauseSome')">
      <template #description>
        {{ t('smartbi.skuMargin.goTo') }}<a href="/warehouse/shipments" data-testid="shipment-margin-fix-link">{{ t('smartbi.skuMargin.shipmentManagement') }}</a>{{ t('smartbi.skuMargin.toFillInTheMissingBatches') }}
      </template>
    </UAlert>
    <UAlert v-else-if="error" :title="error" color="error" variant="soft" icon="i-lucide-circle-alert" class="mb-3" data-type="error" />
    <template v-else-if="data">
      <dl class="totals">
        <div><dt>{{ t('smartbi.skuMargin.shipmentRevenue') }}</dt><dd>{{ fmtMoney(data.totalRevenue) }}</dd></div>
        <div><dt>{{ t('smartbi.skuMargin.costOfSales') }}</dt><dd>{{ fmtMoney(data.totalCost) }}</dd></div>
        <div><dt>{{ t('smartbi.skuMargin.shipmentGrossProfit') }}</dt><dd>{{ fmtMoney(data.grossProfit) }}</dd></div>
        <div><dt>{{ t('smartbi.skuMargin.overallGrossMargin') }}</dt><dd>{{ fmtPct(data.marginRate) }}</dd></div>
      </dl>
      <UTable :data="data.rows" :columns="productColumns" class="cs-table" data-testid="shipment-margin-table">
        <template #empty>{{ t('smartbi.skuMargin.noShipmentsInThisPeriod') }}</template>
        <template #quantity-cell="{ row }">{{ row.original.quantity }} {{ unitName(row.original.unit) }}</template>
        <template #revenue-cell="{ row }">{{ fmtMoney(row.original.revenue) }}</template>
        <template #cost-cell="{ row }">
          {{ fmtMoney(row.original.cost) }}
          <div v-if="row.original.unavailableReason" class="basis cost-reason">{{ row.original.unavailableReason }}</div>
        </template>
        <template #grossProfit-cell="{ row }">{{ fmtMoney(row.original.grossProfit) }}</template>
        <template #marginRate-cell="{ row }">{{ fmtPct(row.original.marginRate) }}</template>
        <template #sources-cell="{ row }">
          {{ t('smartbi.skuMargin.shipmentLinesBatches', { v0: row.original.shipmentLineCount, v1: row.original.batchCount }) }}
          <UButton v-if="row.original.sources?.length" variant="link" size="xs" @click="showSources(row.original)">{{ t('smartbi.skuMargin.viewShipmentSources') }}</UButton>
        </template>
      </UTable>
      <p v-if="data.roundingAdjustment !== null && data.roundingAdjustment !== 0" class="basis">
        {{ t('smartbi.skuMargin.roundingDifferenceBetweenDisplayedProductAmounts', { v0: fmtMoney(data.roundingAdjustment) }) }}
      </p>
      <section v-if="hasReturnReconciliation" :aria-label="t('smartbi.skuMargin.monthlyReturnsAndIncomeStatementReconciliation')">
        <h4>{{ t('smartbi.skuMargin.monthlyReturnsAndIncomeStatementReconciliation') }}</h4>
        <p class="basis">{{ t('smartbi.skuMargin.originalShipmentsAreShownAboveBelow') }}</p>
        <dl class="totals three">
          <div><dt>{{ t('smartbi.skuMargin.revenueReversedForReturns') }}</dt><dd>{{ fmtMoney(data.reconciliationReturnedRevenue) }}</dd></div>
          <div><dt>{{ t('smartbi.skuMargin.costRestoredForPhysicalReturns') }}</dt><dd>{{ fmtMoney(data.reconciliationReturnedCost) }}</dd></div>
          <div><dt>{{ t('smartbi.skuMargin.revenueNetOfReturns') }}</dt><dd>{{ fmtMoney(data.reconciliationNetRevenue) }}</dd></div>
          <div><dt>{{ t('smartbi.skuMargin.netCostOfSales') }}</dt><dd>{{ fmtMoney(data.reconciliationNetCost) }}</dd></div>
          <div><dt>{{ t('smartbi.skuMargin.grossProfitAfterReturns') }}</dt><dd>{{ fmtMoney(data.reconciliationNetGrossProfit) }}</dd></div>
        </dl>
        <p v-if="reconciliationRoundingDifference !== null && reconciliationRoundingDifference !== 0" class="basis">
          {{ t('smartbi.skuMargin.costsAreSubtractedBeforeRoundingTo', { v0: fmtMoney(reconciliationRoundingDifference) }) }}
        </p>
      </section>
      <UAlert :title="data.reconciliationStatus === 'COST_PENDING' || data.reconciliationStatus === 'COST_INCOMPLETE'
        ? data.pendingProductionCostMessage || data.reconciliationMessage : data.reconciliationMessage" :color="data.reconciliationStatus === 'MATCH' ? 'success' : 'warning'" variant="soft"
        :icon="data.reconciliationStatus === 'MATCH' ? 'i-lucide-circle-check' : 'i-lucide-triangle-alert'"
        :data-type="data.reconciliationStatus === 'MATCH' ? 'success' : 'warning'" class="reconciliation" />
      <p v-if="data.financialStatement" class="financial-values">
        {{ t('smartbi.skuMargin.postedIncomeStatementForThisPeriod', { v0: fmtMoney(data.financialStatement.totalRevenue), v1: fmtMoney(data.financialStatement.totalCost), v2: fmtMoney(data.financialStatement.grossProfit), v3: fmtMoney(data.financialStatement.netProfit) }) }}
      </p>
      <p class="basis"><a v-if="incomeUrl" :href="incomeUrl">{{ t('smartbi.skuMargin.viewIncomeStatementForThisPeriod') }}</a><span v-else>{{ t('smartbi.skuMargin.selectAFullAccountingMonthTo') }}</span></p>
      <p class="basis">{{ t('smartbi.skuMargin.checkReturnsAllowancesPeriodExpensesAnd') }}</p>
    </template>

    <UModal
      v-if="selected"
      :open="sourceVisible"
      :title="t('smartbi.skuMargin.actualShipmentSources', { v0: selected.productName })"
      :description="t('smartbi.skuMargin.shipmentLinesAndStockDeductionBatches')"
      :ui="{ content: 'max-w-[960px]', description: 'sr-only' }"
      @update:open="onSourceOpenChange"
    >
      <template #body>
        <div data-testid="shipment-margin-sources">
          <p>{{ t('smartbi.skuMargin.periodToRevenueCostGrossProfit', { v0: period[0], v1: period[1], v2: fmtMoney(selected.revenue), v3: fmtMoney(selected.cost), v4: fmtMoney(selected.grossProfit) }) }}</p>
          <p class="basis">{{ t('smartbi.skuMargin.revenueCountsOncePerShipmentLine') }}</p>
          <p v-if="sourceRevenue !== null">{{ t('smartbi.skuMargin.lineRevenueTotalsProductRevenueIs', { v0: fmtMoney(sourceRevenue), v1: fmtMoney(selected.revenue) }) }}</p>
          <p v-if="sourceCost !== null">{{ t('smartbi.skuMargin.displayedLineCostsTotalProductCost', { v0: fmtMoney(sourceCost), v1: fmtMoney(selected.cost) }) }}</p>
          <p v-if="displayDifference !== null && displayDifference !== 0" class="basis">{{ t('smartbi.skuMargin.roundingEachLineInsteadOfThe', { v0: fmtMoney(displayDifference) }) }}</p>
          <div v-for="source in selected.sources" :key="source.shipmentLineId" ref="sourceElements" class="source-line"
            :class="{ 'focused-line': source.shipmentLineId === focusedLine }" :data-source-line-id="source.shipmentLineId">
            <h4>{{ source.deliveryNumber || t('smartbi.skuMargin.shipmentNumberNotSaved') }} · {{ t('smartbi.skuMargin.line', { line: source.shipmentLineId }) }}</h4>
            <a :href="shipmentSourceUrl(factoryId, period, selected.productTypeId, source.shipmentLineId)">{{ t('smartbi.skuMargin.openThisLine') }}</a>
            <p>{{ t('smartbi.skuMargin.shippedRevenueCost', { v0: source.deliveryDate, v1: source.quantity, v2: unitName(source.unit), v3: fmtMoney(source.revenue), v4: fmtMoney(source.cost) }) }}</p>
            <p v-if="source.unavailableReason" class="basis">{{ source.unavailableReason }}</p>
            <UTable :data="source.batches" :columns="batchColumns" class="cs-table">
              <template #batchNumber-cell="{ row }">
                <div>{{ row.original.batchNumber || t('smartbi.skuMargin.batchNumberNotSaved') }}</div>
                <a v-if="row.original.batchNumber" :href="traceUrl(row.original.batchNumber)">{{ t('smartbi.skuMargin.traceBatch') }}</a>
              </template>
              <template #quantity-cell="{ row }">{{ row.original.quantity }} {{ unitName(row.original.unit) }}</template>
              <template #unitCost-cell="{ row }">{{ row.original.unitCost === null ? '—' : t('smartbi.skuMargin.cny', { v0: row.original.unitCost, v1: unitName(row.original.unit) }) }}</template>
              <template #cost-cell="{ row }">{{ fmtMoney(row.original.cost) }}</template>
            </UTable>
          </div>
          <p class="basis">{{ t('smartbi.skuMargin.linesShowCentsSKUTotalsAre') }}</p>
        </div>
      </template>
    </UModal>
  </section>
</template>

<style scoped>
.shipment-margin { margin-bottom: var(--cs-space-5); }
h3 { margin: 0 0 12px; font-size: var(--cs-type-section); font-weight: 600; color: var(--cs-text); }
.basis { color: var(--cs-muted); font-size: 13px; line-height: 1.7; margin: 10px 0; }
.cost-reason { max-width: 24rem; white-space: normal; overflow-wrap: anywhere; }
.totals { display: grid; grid-template-columns: repeat(4, minmax(0, 1fr)); gap: var(--cs-space-3); margin: 0 0 var(--cs-space-4); }
.totals.three { grid-template-columns: repeat(3, minmax(0, 1fr)); }
.totals > div { padding: var(--cs-space-3) var(--cs-space-4); background: var(--cs-surface-subtle); border: 1px solid var(--cs-border); border-radius: var(--cs-radius-sm); }
.totals dt { font-size: 12px; color: var(--cs-muted); }
.totals dd { margin: 4px 0 0; font-size: 16px; font-weight: 600; font-variant-numeric: tabular-nums; color: var(--cs-text); }
.reconciliation { margin-top: var(--cs-space-4); }
.financial-values { font-size: 14px; line-height: 1.8; }
a { color: var(--cs-primary); }
.source-line { margin: 20px 0; padding: 4px; }
.focused-line { outline: 2px solid var(--cs-primary); outline-offset: 6px; }
h4 { margin-bottom: 8px; font-weight: 600; }
:deep(.cs-table th) { height: 32px; padding-block: 4px; font-size: var(--cs-font-small); font-weight: 500; color: var(--cs-muted); background: var(--cs-surface-subtle); white-space: nowrap; }
:deep(.cs-table td) { font-size: 13px; padding-block: 0; height: var(--cs-row-height); color: var(--cs-text); border-color: var(--cs-border); font-variant-numeric: tabular-nums; }
@media (max-width: 768px) { .totals, .totals.three { grid-template-columns: repeat(2, minmax(0, 1fr)); } }
</style>
