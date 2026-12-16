<script setup lang="ts">
import { computed, inject, onBeforeUnmount, ref, watch, watchEffect } from 'vue';
import { routeLocationKey } from 'vue-router';
import type { ExternalCostData, ExternalCostMetrics, ExternalIssueQuantity, ExternalMaterialIssue, ExternalWorkOrderCost } from '@/api/smartbi/factoryGold';
import echarts from '@/utils/echarts';
import { useT } from '@/i18n-pilot/useT';
import { fmtMoney, fmtPercent, fmtQty } from './costAnalysisFormat';
import BlacklakeUnitCostChart from './BlacklakeUnitCostChart.vue';
import BlacklakeCostOverview from './BlacklakeCostOverview.vue';
import BlacklakeChartAnalysis from './BlacklakeChartAnalysis.vue';
import CostLaborReview from './CostLaborReview.vue';
import { blacklakeInsightChart, sortBlacklakeRows, type BlacklakeSort } from './blacklakeChartData';
import { askAiKey } from '@/views/smart-bi/chartFocus';
import { costRowFilter, isNegative, orderAiQuestion, orderIssues } from './blacklakeCostFilters';

const props = defineProps<{
  data: ExternalCostData;
  canViewPrice: boolean;
  factoryId: string;
  dateRange?: string;
  detailsOnly?: boolean;
  laborReviewDates?: [string, string];
  view?: 'analysis' | 'summary';
}>();
const route = inject(routeLocationKey, null);
const summaryView = computed(() => (props.view ?? (route?.path === '/production-analytics/cost-summary' ? 'summary' : 'analysis')) === 'summary');
const dataVersion = computed(() => JSON.stringify([
  props.data.costCollectedAt, props.data.issueCollectedAt, props.dateRange,
]));
const trend = ref<HTMLDivElement>();
const orderPage = ref(1);
const issuePage = ref(1);
const orderSort = ref<BlacklakeSort>({ prop: null, order: null });
const issueSort = ref<BlacklakeSort>({ prop: null, order: null });
const productSort = ref<BlacklakeSort>({ prop: 'totalCost', order: 'descending' });
const pageSize = 20;
const materialCreditLabel = '含冲销/退料';
let trendChart: echarts.ECharts | undefined;
let resize: ResizeObserver | undefined;

const moneyFields = [
  { key: 'totalCost', label: '总成本', missingKey: 'costMissingOrders', missingLabel: '成本缺失' },
  { key: 'materialCost', label: '材料成本', missingKey: 'materialCostMissingOrders', missingLabel: '材料成本缺失' },
  { key: 'laborCost', label: '人工成本', missingKey: 'laborCostMissingOrders', missingLabel: '人工成本缺失' },
] as const;
const priceSources = { reported: '黑湖成本单价', moving_avg: '移动均价', price_missing: '缺价', invalid_valuation: '计价待核' };
const time = new Intl.DateTimeFormat('zh-CN', {
  dateStyle: 'medium', timeStyle: 'short', timeZone: 'Asia/Shanghai', hourCycle: 'h23',
});

const snapshots = computed(() => {
  const { costCollectedAt, issueCollectedAt } = props.data;
  if (costCollectedAt && costCollectedAt === issueCollectedAt) {
    return [{ label: '最近快照采集', at: costCollectedAt }];
  }
  return [
    { label: '最近工单快照', at: costCollectedAt },
    { label: '最近领料快照', at: issueCollectedAt },
  ].filter((item): item is { label: string; at: string } => item.at !== null);
});
const materialCreditDays = computed(() => props.data.daily.filter(row => row.hasMaterialCredit));
const creditOrdersByDate = computed(() => {
  const groups = new Map<string, string[]>();
  for (const row of props.data.workOrders) {
    if ((row.materialCost ?? 0) < 0) {
      const codes = groups.get(row.costDate) ?? [];
      codes.push(row.workOrderCode);
      groups.set(row.costDate, codes);
    }
  }
  return [...groups].sort(([a], [b]) => a.localeCompare(b));
});
const isBlacklakeTestOrder = (code: string | null) => code === 'GD202611040010';
const isBlacklakeTestIssue = (row: ExternalMaterialIssue) => isBlacklakeTestOrder(row.workOrderCode)
  || row.materialCode.replace(/\s/g, '') === 'YL2026110004';
const testOrdersLast = <T extends { workOrderCode: string | null }>(rows: T[]) =>
  [...rows].sort((a, b) => Number(isBlacklakeTestOrder(a.workOrderCode)) - Number(isBlacklakeTestOrder(b.workOrderCode)));
const basis = '采用黑湖工单汇总，不含制费。缺价和待核行不计入领料金额。有产出的零单价工单按缺失处理，未计入平均单位成本。';
const negativeOrders = computed(() => props.data.workOrders
  .filter(row => (row.materialCost ?? 0) < 0 || (row.totalCost ?? 0) < 0));
const trendInsight = computed(() => {
  const excluded = new Set(negativeOrders.value.map(row => row.costDate));
  return blacklakeInsightChart('每日工单总成本', 'line', 'cost',
    props.data.daily.flatMap(row => row.totalCost !== null && row.totalCost >= 0
      && (row.materialCost ?? 0) >= 0 && !row.hasMaterialCredit && !excluded.has(row.costDate)
      ? [{ label: row.costDate, value: row.totalCost }] : []));
});
const { t } = useT();
const askAi = inject(askAiKey, null);
/** B532: product search (name / code / work order); customer filter has no Blacklake work-order → customer link yet. */
const productQuery = ref('');
const matches = computed(() => costRowFilter(productQuery.value));
const filteredProducts = computed(() => props.data.products.filter(matches.value));
const filteredOrders = computed(() => props.data.workOrders.filter(matches.value));
const filteredIssues = computed(() => {
  if (!productQuery.value.trim()) return props.data.materialIssues;
  const codes = new Set(filteredOrders.value.map(row => row.workOrderCode));
  return props.data.materialIssues.filter(row => (row.workOrderCode !== null && codes.has(row.workOrderCode)) || matches.value({
    productCode: row.materialCode, productName: row.materialName, workOrderCode: row.workOrderCode,
  }));
});
const selectedOrder = ref<ExternalWorkOrderCost | null>(null);
const selectedIssues = computed(() => selectedOrder.value ? orderIssues(props.data.materialIssues, selectedOrder.value.workOrderCode) : []);
const orderDrawerOpen = computed({ get: () => selectedOrder.value !== null, set: open => { if (!open) selectedOrder.value = null; } });
/** Row click opens the detail drawer; the expand column keeps its own job (per-process labor, #2381). */
function openOrder(row: ExternalWorkOrderCost, column?: { type?: string }) {
  if (column?.type === 'expand') return;
  selectedOrder.value = row;
}
function openIssueOrder(row: ExternalMaterialIssue) {
  const order = props.data.workOrders.find(item => item.workOrderCode === row.workOrderCode);
  if (order) selectedOrder.value = order;
}
function askOrder() {
  const order = selectedOrder.value;
  if (!order || !askAi) return;
  askAi({ question: orderAiQuestion(order, selectedIssues.value, t) });
}

const money = (value: number | null, digits = 2) => fmtMoney(value, digits);
const quantity = (value: number | null, unit: string | null) =>
  value == null ? '—' : `${fmtQty(value, 3)} ${unit || `（${t('common.blacklakeCost.detail.unitMissing')}）`}`;
const quantities = (items: ExternalIssueQuantity[]) =>
  items.map(item => quantity(item.quantity, item.unit)).join(' / ') || '—';
const laborOnlyLabel = '黑湖未计材料成本，仅含人工';
const isLaborOnly = (item: ExternalCostMetrics['unitCosts'][number]) =>
  item.zeroMaterialCostOrders > 0 && item.zeroMaterialCostOrders === item.workOrderCount;
const orderYield = (order: ExternalWorkOrderCost) => order.yieldUnavailableReason
  ? t(`common.blacklakeCost.detail.yieldReason.${order.yieldUnavailableReason}`) : fmtPercent(order.yieldRate);
const orderUnitCost = (order: ExternalWorkOrderCost) => order.unitCost === null
  ? t('common.blacklakeCost.detail.missing') : money(order.unitCost, 4);
// 黑湖没记工时（缺失或 0 秒）显示「—」，⛔ 不显示 0。
const processDuration = (seconds: number | null) =>
  seconds == null || !(seconds > 0) ? '—' : `${fmtQty(seconds / 3600, 2)} h`;
const processLabor = (order: ExternalWorkOrderCost) => order.processLabor ?? [];

const costKeys = {
  totalCost: (row: ExternalCostMetrics | ExternalWorkOrderCost) => row.totalCost,
  materialCost: (row: ExternalCostMetrics | ExternalWorkOrderCost) => row.materialCost,
  laborCost: (row: ExternalCostMetrics | ExternalWorkOrderCost) => row.laborCost,
  inputByUnit: (row: ExternalCostMetrics | ExternalWorkOrderCost) =>
    row.inputByUnit.length ? row.inputByUnit.flatMap(item => [item.unit ?? '未提供单位', item.quantity]) : null,
  yieldRate: (row: ExternalCostMetrics | ExternalWorkOrderCost) => row.yieldRate,
};
const products = computed(() => sortBlacklakeRows(filteredProducts.value, productSort.value, {
  ...costKeys,
  productName: row => row.productName || row.productCode,
  unitCosts: row => row.unitCosts.length ? row.unitCosts.flatMap(item => [item.unit, item.cost]) : null,
}));
const orders = computed(() => testOrdersLast(sortBlacklakeRows(filteredOrders.value, orderSort.value, {
  ...costKeys,
  costDate: row => row.costDate,
  workOrderCode: row => row.workOrderCode,
  productName: row => row.productName || row.productCode,
  outputQty: row => row.outputQty === null ? null : [row.outputUnit ?? '未提供单位', row.outputQty],
  unitCost: row => row.unitCost === null ? null : [row.outputUnit ?? '未提供单位', row.unitCost],
})).slice((orderPage.value - 1) * pageSize, orderPage.value * pageSize));
const orderCards = computed(() => orders.value.map(row => ({
  code: row.workOrderCode, name: row.productName || row.productCode, row,
  fields: [
    { label: t('common.blacklakeCost.detail.date'), value: row.costDate },
    { label: t('common.blacklakeCost.detail.output'), value: quantity(row.outputQty, row.outputUnit) },
    { label: t('common.blacklakeCost.detail.unitCost'), value: orderUnitCost(row) },
    ...moneyFields.map(({ key }) => ({ label: t(`common.blacklakeCost.detail.${key}`), value: money(row[key]), negative: isNegative(row[key]) })),
    { label: t('common.blacklakeCost.detail.input'), value: quantities(row.inputByUnit) },
    { label: t('common.blacklakeCost.detail.yield'), value: orderYield(row) },
  ],
})));
const issueUnitKey = (row: ExternalMaterialIssue, value: number | null) =>
  value === null ? null : [row.unit ?? '未提供单位', value];
const issues = computed(() => [...sortBlacklakeRows(filteredIssues.value, issueSort.value, {
  issueDate: row => row.issueDate,
  workOrderCode: row => row.workOrderCode,
  materialName: row => row.materialName || row.materialCode,
  quantity: row => issueUnitKey(row, row.quantity),
  effectiveUnitPrice: row => issueUnitKey(row, row.effectiveUnitPrice),
  issueCost: row => row.issueCost,
  priceSource: row => priceSources[row.priceSource],
})].sort((a, b) => Number(isBlacklakeTestIssue(a)) - Number(isBlacklakeTestIssue(b)))
  .slice((issuePage.value - 1) * pageSize, issuePage.value * pageSize));

function sortOrders(sort: BlacklakeSort) {
  orderSort.value = sort;
  orderPage.value = 1;
}
function sortIssues(sort: BlacklakeSort) {
  issueSort.value = sort;
  issuePage.value = 1;
}

watch([() => props.data, productQuery], () => {
  orderPage.value = 1;
  issuePage.value = 1;
});

watchEffect(() => {
  const element = trend.value;
  if (!element) {
    resize?.disconnect();
    trendChart?.dispose();
    trendChart = undefined;
    return;
  }
  if (!trendChart) {
    trendChart = echarts.init(element, 'cretas');
    if (typeof ResizeObserver !== 'undefined') {
      resize = new ResizeObserver(() => trendChart?.resize());
      resize.observe(element);
    }
  }
  trendChart.setOption({
    tooltip: { trigger: 'axis', confine: true, renderMode: 'richText' },
    legend: { bottom: 0 },
    grid: { top: 36, right: 24, bottom: 54, left: 24, containLabel: true },
    xAxis: { type: 'category', boundaryGap: false, data: props.data.daily.map(row => row.costDate) },
    yAxis: { type: 'value', name: '金额' },
    series: moneyFields.map(({ key, label }) => ({
      name: label, type: 'line', symbolSize: 7, data: props.data.daily.map(row => row[key]),
      ...(key === 'materialCost' && {
        markPoint: {
          symbol: 'circle', symbolSize: 12, itemStyle: { color: '#b45309' },
          label: { show: true, position: 'top', formatter: materialCreditLabel, color: '#92400e' },
          data: materialCreditDays.value.map(row => ({
            name: materialCreditLabel, coord: [row.costDate, row.materialCost],
          })),
        },
      }),
    })),
  });
}, { flush: 'post' });

onBeforeUnmount(() => {
  resize?.disconnect();
  trendChart?.dispose();
});
</script>

<template>
  <CostLaborReview v-if="laborReviewDates" :factory-id="factoryId" :dates="laborReviewDates" />
  <section v-else aria-label="黑湖生产成本分析" class="blacklake-cost">
    <div class="source-details">
      <strong>数据来源　{{ data.sourceLabel }}</strong>
      <span v-for="{ label, at } in snapshots" :key="label">
        {{ label }}　<time :datetime="at">{{ time.format(new Date(at)) }}</time>（北京时间）
      </span>
      <RouterLink v-if="canViewPrice && !data.permissionMessage"
        :to="{ path: '/smart-bi/analysis', query: { tab: 'query', mode: 'factory', source: 'business' } }">自由问数出图</RouterLink>
      <el-tag v-if="data.stale" type="warning" effect="plain">数据未更新</el-tag>
    </div>
    <BlacklakeCostOverview v-if="!data.permissionMessage" :factory-id="factoryId" :can-view-price="canViewPrice" :show-unit-costs="summaryView" />
    <el-alert v-if="data.permissionMessage || !canViewPrice"
      :title="data.permissionMessage || '当前身份没有成本查看权限'" type="warning" :closable="false" show-icon />
    <el-empty v-else-if="!data.summary" :description="data.costCollectedAt || data.issueCollectedAt
      ? '所选期间暂无黑湖工单成本和生产领料' : '尚未收到黑湖工单成本或生产领料快照'" />
    <template v-else-if="!summaryView">
      <div class="kpis">
        <el-card v-for="{ key, label, missingKey, missingLabel } in moneyFields" :key="key" shadow="never">
          <div class="metric-label">{{ label }}</div>
          <strong>{{ money(data.summary[key]) }}</strong>
          <p v-if="key === 'totalCost' && data.summary.costUnreliableOrders"
            class="basis cost-unreliable-note" data-testid="excluded-order-total">
            {{ t('common.blacklakeCost.unreliable.excluded', {
              count: data.summary.costUnreliableOrders, amount: money(data.summary.excludedTotalCost ?? null),
            }) }}
          </p>
          <p v-if="data.summary[missingKey]" class="basis">
            {{ missingLabel }} {{ data.summary[missingKey] }} 单，未计入合计
          </p>
        </el-card>
        <el-card shadow="never">
          <div class="metric-label">平均单位成本</div>
          <p v-if="data.summary.unitCosts.length" class="basis">黑湖单价按同单位的实际产出量加权</p>
          <div v-for="item in data.summary.unitCosts" :key="item.unit" class="unit-cost">
            <strong>{{ money(item.cost, 4) }}</strong> / {{ item.unit }}
            <div v-if="item.workOrderCount" class="basis">
              {{ item.workOrderCount }} 单<template v-if="isLaborOnly(item)"> · {{ laborOnlyLabel }}</template>
            </div>
          </div>
          <strong v-if="!data.summary.unitCosts.length">—</strong>
          <p v-if="data.summary.unitCostMissingOrders" class="basis">
            单位成本缺失 {{ data.summary.unitCostMissingOrders }} 单，未计入平均
          </p>
        </el-card>
      </div>
      <p class="basis">
        总成本取黑湖工单汇总 · 不含制费（黑湖未提供） ·
        <template v-if="data.summary.priceMissingCount === null">尚未收到生产领料快照。</template>
        <template v-else>
          缺价 {{ data.summary.priceMissingCount }} 行
          <template v-if="data.summary.valuationIssueCount"> · 计价待核 {{ data.summary.valuationIssueCount }} 行</template>
          <template v-if="data.summary.priceMissingCount || data.summary.valuationIssueCount"> · 相应金额未计入领料金额。</template>
        </template>
      </p>
      <p class="basis">
        工单 {{ data.summary.workOrderCount }} 单 · 领料投入 {{ quantities(data.summary.inputByUnit) }}
        · 领料金额 {{ money(data.summary.issuedMaterialCost) }} · 出成率 {{ fmtPercent(data.summary.yieldRate) }}
        （{{ data.summary.yieldComparableOrders }} / {{ data.summary.workOrderCount }} 单重量单位可比且有有效数据）
      </p>
      <p v-if="data.summary.priceMissingCount !== null" class="basis">
        材料成本按工单成本日期汇总。领料金额按明细计价，包括期间内领料（含未纳入成本汇总或未关联工单的记录）及所选工单的跨期领料。
      </p>

      <el-card v-if="!detailsOnly && data.daily.length" shadow="never">
        <template #header><h3>每日成本趋势</h3></template>
        <div ref="trend" class="cost-chart" role="img" aria-label="每日总成本、材料成本与人工成本趋势" />
        <p v-if="materialCreditDays.length" class="basis">
          {{ materialCreditLabel }}：{{ materialCreditDays.map(row => row.costDate).join('、') }}。
          这些日期的工单含黑湖材料负账，趋势按原始金额汇总。
        </p>
        <p v-for="[date, codes] in creditOrdersByDate" :key="date" class="basis">
          {{ t('common.blacklakeCost.creditOrders', { date, codes: codes.join('、') }) }}
        </p>
        <BlacklakeChartAnalysis :chart="trendInsight" :factory-id="factoryId" metric="每日工单总成本"
          :basis="`${basis} 含冲销或负成本工单的日期保留在图上，未纳入分析。`"
          :data-version="dataVersion" can-view-finance />
      </el-card>

      <BlacklakeUnitCostChart v-if="!detailsOnly" :data="data" :factory-id="factoryId" :date-range="dateRange" />
      <div class="cost-filters" data-testid="blacklake-cost-filters">
        <el-input v-model="productQuery" clearable :placeholder="t('common.blacklakeCost.filter.productPlaceholder')"
          :aria-label="t('common.blacklakeCost.filter.product')" data-testid="blacklake-cost-product-search" />
        <el-tooltip :content="t('common.blacklakeCost.filter.customerUnavailable')" placement="top">
          <el-select model-value="" disabled :placeholder="t('common.blacklakeCost.filter.customer')"
            :aria-label="t('common.blacklakeCost.filter.customer')" data-testid="blacklake-cost-customer-filter" />
        </el-tooltip>
        <span class="basis">{{ t('common.blacklakeCost.filter.customerUnavailable') }}</span>
        <span v-if="productQuery.trim()" class="basis" data-testid="blacklake-cost-filter-count">
          {{ t('common.blacklakeCost.filter.count', { orders: filteredOrders.length, total: data.workOrders.length }) }}
        </span>
      </div>
      <el-card v-if="products.length" shadow="never">
        <template #header><h3>{{ t('common.blacklakeCost.productDetails') }}</h3></template>
        <ul class="mobile-cost-details mobile-product-costs" data-testid="blacklake-mobile-product-costs">
          <li v-for="row in products" :key="row.productCode" class="cost-detail">
            <strong>{{ row.productName || row.productCode }}</strong>
            <div class="basis">{{ row.productCode }}</div>
            <dl>
              <div v-for="{ key, missingKey } in moneyFields" :key="key">
                <dt>{{ t(`common.blacklakeCost.detail.${key}`) }}</dt>
                <dd :class="{ 'cost-negative': isNegative(row[key]) }">{{ money(row[key]) }}
                  <div v-if="row[missingKey]" class="basis">{{ t('common.blacklakeCost.detail.missingCostOrders', { count: row[missingKey] }) }}</div>
                </dd>
              </div>
              <div>
                <dt>{{ t('common.blacklakeCost.detail.avgUnitCost') }}</dt>
                <dd v-for="item in row.unitCosts" :key="item.unit">
                  {{ money(item.cost, 4) }}/{{ item.unit }}
                  <div v-if="isLaborOnly(item)" class="basis">{{ t('common.blacklakeCost.detail.laborOnly') }}</div>
                </dd>
                <dd v-if="!row.unitCosts.length">{{ t('common.blacklakeCost.detail.missing') }}</dd>
                <dd v-if="row.unitCostMissingOrders" class="basis">
                  {{ t('common.blacklakeCost.detail.missingUnitOrders', { count: row.unitCostMissingOrders }) }}
                </dd>
              </div>
              <div>
                <dt>{{ t('common.blacklakeCost.detail.input') }}</dt><dd>{{ quantities(row.inputByUnit) }}</dd>
              </div>
              <div>
                <dt>{{ t('common.blacklakeCost.detail.yield') }}</dt>
                <dd>{{ fmtPercent(row.yieldRate) }}
                  <div class="basis">{{ t('common.blacklakeCost.detail.comparableOrders', { count: row.yieldComparableOrders, total: row.workOrderCount }) }}</div>
                </dd>
              </div>
            </dl>
          </li>
        </ul>
        <el-table class="desktop-cost-details" :data="products" row-key="productCode" max-height="340" stripe
          :default-sort="{ prop: 'totalCost', order: 'descending' }" @sort-change="productSort = $event">
          <el-table-column prop="productName" label="产品" min-width="190" sortable="custom">
            <template #default="{ row }">{{ row.productName || row.productCode }}<br><small>{{ row.productCode }}</small></template>
          </el-table-column>
          <el-table-column v-for="{ key, label, missingKey, missingLabel } in moneyFields" :key="key"
            :label="label" align="right" min-width="128" sortable="custom" :prop="key">
            <template #default="{ row }">
              <span :class="{ 'cost-negative': isNegative(row[key]) }">{{ money(row[key]) }}</span>
              <div v-if="row[missingKey]" class="basis">{{ missingLabel }} {{ row[missingKey] }} 单</div>
              <div v-if="key === 'totalCost' && row.costUnreliableOrders" class="basis cost-unreliable-note">
                {{ t('common.blacklakeCost.unreliable.productNote', { count: row.costUnreliableOrders }) }}
              </div>
            </template>
          </el-table-column>
          <el-table-column prop="unitCosts" label="平均单位成本" min-width="150" sortable="custom">
            <template #default="{ row }">
              <div v-for="item in row.unitCosts" :key="item.unit">
                {{ money(item.cost, 4) }}/{{ item.unit }}
                <div v-if="isLaborOnly(item)" class="basis">{{ laborOnlyLabel }}</div>
              </div>
              <template v-if="!row.unitCosts.length">—</template>
              <div v-if="row.unitCostMissingOrders" class="basis">单位成本缺失 {{ row.unitCostMissingOrders }} 单</div>
            </template>
          </el-table-column>
          <el-table-column prop="inputByUnit" label="领料投入" min-width="150" sortable="custom">
            <template #default="{ row }">{{ quantities(row.inputByUnit) }}</template>
          </el-table-column>
          <el-table-column prop="yieldRate" label="出成率" align="right" min-width="112" sortable="custom">
            <template #default="{ row }">
              {{ fmtPercent(row.yieldRate) }}
              <div class="basis" title="可比工单的实际产出重量合计 ÷ 对应工单领料重量合计">
                {{ row.yieldComparableOrders }} / {{ row.workOrderCount }} 单可比
              </div>
            </template>
          </el-table-column>
        </el-table>
      </el-card>

      <el-card shadow="never">
        <template #header><h3>{{ t('common.blacklakeCost.detail.heading') }}</h3></template>
        <ul v-if="orderCards.length" class="mobile-cost-details" data-testid="blacklake-mobile-work-orders">
          <li v-for="order in orderCards" :key="order.code" class="cost-detail clickable" @click="openOrder(order.row)">
            <strong>{{ order.name }}</strong>
            <div class="basis">{{ order.code }} <el-tag v-if="isBlacklakeTestOrder(order.code)" type="warning">{{ t('common.blacklakeCost.testOrderTag') }}</el-tag>
              <el-tag v-if="order.row.costUnreliable" type="danger" effect="plain">{{ t('common.blacklakeCost.unreliable.tag') }}</el-tag></div>
            <dl>
              <div v-for="field in order.fields" :key="field.label">
                <dt>{{ field.label }}</dt>
                <dd :class="{ 'cost-negative': 'negative' in field && field.negative }">{{ field.value }}</dd>
              </div>
            </dl>
            <section class="process-labor" data-testid="blacklake-mobile-process-labor">
              <h4>{{ t('common.blacklakeCost.detail.processLabor.heading') }}</h4>
              <p v-if="!processLabor(order.row).length" class="basis">{{ t('common.blacklakeCost.detail.processLabor.none') }}</p>
              <ul v-else>
                <li v-for="process in processLabor(order.row)" :key="process.processName">
                  <span>{{ process.processName }}</span>
                  <span>{{ money(process.laborCost) }}</span>
                  <span>{{ t('common.blacklakeCost.detail.processLabor.duration') }} {{ processDuration(process.durationSeconds) }}</span>
                </li>
              </ul>
              <p v-if="order.row.processLaborMatchesOrder === false" class="basis mismatch">{{ t('common.blacklakeCost.detail.processLabor.mismatch') }}</p>
            </section>
          </li>
        </ul>
        <p class="basis">{{ t('common.blacklakeCost.detail.rowHint') }}</p>
        <el-table :data="orders" row-key="workOrderCode" max-height="460" stripe class="clickable-rows"
          :class="{ 'desktop-cost-details': orderCards.length }" data-testid="blacklake-cost-orders"
          :empty-text="t('common.blacklakeCost.detail.empty')" @sort-change="sortOrders" @row-click="openOrder">
          <el-table-column type="expand" width="36">
            <template #default="{ row }">
              <div class="process-labor" data-testid="blacklake-process-labor">
                <h4>{{ t('common.blacklakeCost.detail.processLabor.heading') }} · {{ row.workOrderCode }}</h4>
                <p v-if="!processLabor(row).length" class="basis">{{ t('common.blacklakeCost.detail.processLabor.none') }}</p>
                <table v-else>
                  <thead>
                    <tr>
                      <th>{{ t('common.blacklakeCost.detail.processLabor.process') }}</th>
                      <th class="num">{{ t('common.blacklakeCost.detail.processLabor.laborCost') }}</th>
                      <th class="num">{{ t('common.blacklakeCost.detail.processLabor.duration') }}</th>
                    </tr>
                  </thead>
                  <tbody>
                    <tr v-for="process in processLabor(row)" :key="process.processName">
                      <td>{{ process.processName }}</td>
                      <td class="num">{{ money(process.laborCost) }}</td>
                      <td class="num">{{ processDuration(process.durationSeconds) }}</td>
                    </tr>
                  </tbody>
                </table>
                <p v-if="row.processLaborMatchesOrder === false" class="basis mismatch">{{ t('common.blacklakeCost.detail.processLabor.mismatch') }}</p>
                <p v-if="processLabor(row).length" class="basis">{{ t('common.blacklakeCost.detail.processLabor.basis') }}</p>
              </div>
            </template>
          </el-table-column>
          <el-table-column prop="costDate" label="日期" width="105" sortable="custom" />
          <el-table-column prop="workOrderCode" label="工单号" min-width="132" sortable="custom">
            <template #default="{ row }">{{ row.workOrderCode }} <el-tag v-if="isBlacklakeTestOrder(row.workOrderCode)" type="warning">{{ t('common.blacklakeCost.testOrderTag') }}</el-tag>
              <el-tag v-if="row.costUnreliable" type="danger" effect="plain" data-testid="blacklake-cost-unreliable-tag">{{ t('common.blacklakeCost.unreliable.tag') }}</el-tag></template>
          </el-table-column>
          <el-table-column prop="productName" label="产品" min-width="154" sortable="custom">
            <template #default="{ row }">{{ row.productName || row.productCode }}<br><small>{{ row.productCode }}</small></template>
          </el-table-column>
          <el-table-column prop="outputQty" label="产出" min-width="86" sortable="custom">
            <template #default="{ row }">{{ quantity(row.outputQty, row.outputUnit) }}</template>
          </el-table-column>
          <el-table-column v-for="{ key, label } in moneyFields" :key="key" :prop="key" :label="label"
            align="right" min-width="98" sortable="custom">
            <template #default="{ row }">
              <span :class="{ 'cost-negative': isNegative(row[key]) }">{{ money(row[key]) }}</span>
              <div v-if="row.costUnreliable && key !== 'laborCost'" class="basis cost-negative" data-testid="blacklake-cost-raw-value">
                {{ t('common.blacklakeCost.unreliable.raw', { value: money(key === 'totalCost' ? row.rawTotalCost : row.rawMaterialCost) }) }}
              </div>
              <div v-if="key === 'totalCost' && row.componentMismatch" class="basis cost-unreliable-note">
                {{ t('common.blacklakeCost.unreliable.mismatch') }}
              </div>
            </template>
          </el-table-column>
          <el-table-column prop="unitCost" :label="t('common.blacklakeCost.detail.unitCost')" align="right" min-width="100" sortable="custom">
            <template #default="{ row }"><span :class="{ 'cost-negative': isNegative(row.unitCost) }">{{ orderUnitCost(row) }}</span></template>
          </el-table-column>
          <el-table-column prop="inputByUnit" label="领料投入" min-width="124" sortable="custom">
            <template #default="{ row }">{{ quantities(row.inputByUnit) }}</template>
          </el-table-column>
          <el-table-column prop="yieldRate" label="出成率" align="right" min-width="114" sortable="custom">
            <template #default="{ row }">{{ orderYield(row) }}</template>
          </el-table-column>
        </el-table>
        <el-pagination v-if="filteredOrders.length > pageSize" v-model:current-page="orderPage"
          :page-size="pageSize" :total="filteredOrders.length" :pager-count="5" layout="total, prev, pager, next" size="small" />
      </el-card>

      <el-card shadow="never">
        <template #header><h3>生产领料投入</h3></template>
        <el-table :data="issues" row-key="lineId" max-height="460" stripe class="clickable-rows" data-testid="blacklake-cost-issues"
          empty-text="所选期间及相关工单暂无生产领料" @sort-change="sortIssues" @row-click="openIssueOrder">
          <el-table-column prop="issueDate" label="领料日" width="112" sortable="custom" />
          <el-table-column prop="workOrderCode" label="工单号" min-width="140" sortable="custom">
            <template #default="{ row }">{{ row.workOrderCode || '未关联' }} <el-tag v-if="isBlacklakeTestIssue(row)" type="warning">{{ t('common.blacklakeCost.testOrderTag') }}</el-tag></template>
          </el-table-column>
          <el-table-column prop="materialName" label="物料" min-width="195" sortable="custom">
            <template #default="{ row }">{{ row.materialName || row.materialCode }}<br><small>{{ row.materialCode }}</small></template>
          </el-table-column>
          <el-table-column prop="quantity" label="数量" min-width="108" sortable="custom">
            <template #default="{ row }">{{ quantity(row.quantity, row.unit) }}</template>
          </el-table-column>
          <el-table-column prop="effectiveUnitPrice" label="成本单价" align="right" min-width="116" sortable="custom">
            <template #default="{ row }">
              <span v-if="row.negativeUnitPrice != null" class="cost-negative" data-testid="blacklake-issue-negative-price">{{ money(row.negativeUnitPrice, 4) }}</span>
              <template v-else>{{ money(row.effectiveUnitPrice, 4) }}</template>
            </template>
          </el-table-column>
          <el-table-column prop="issueCost" label="计入金额" align="right" min-width="116" sortable="custom">
            <template #default="{ row }"><span :class="{ 'cost-negative': isNegative(row.issueCost) }">{{ money(row.issueCost) }}</span></template>
          </el-table-column>
          <el-table-column prop="priceSource" label="单价来源" min-width="122" sortable="custom">
            <template #default="{ row }">{{ priceSources[row.priceSource as keyof typeof priceSources] }}</template>
          </el-table-column>
        </el-table>
        <el-pagination v-if="filteredIssues.length > pageSize" v-model:current-page="issuePage"
          :page-size="pageSize" :total="filteredIssues.length" layout="total, prev, pager, next" size="small" />
      </el-card>
    </template>
    <el-drawer v-model="orderDrawerOpen" size="min(720px, 96vw)" append-to-body data-testid="blacklake-cost-order-drawer"
      :title="selectedOrder ? t('common.blacklakeCost.drawer.title', { code: selectedOrder.workOrderCode }) : ''">
      <template v-if="selectedOrder">
        <p><strong>{{ selectedOrder.productName || selectedOrder.productCode }}</strong> · {{ selectedOrder.productCode }} · {{ selectedOrder.costDate }}</p>
        <el-alert v-if="selectedOrder.costUnreliable" type="error" :closable="false" show-icon data-testid="blacklake-cost-drawer-unreliable"
          :title="t('common.blacklakeCost.unreliable.drawer', { value: money(selectedOrder.rawTotalCost ?? null) })" />
        <dl class="drawer-fields">
          <div v-for="{ key } in moneyFields" :key="key">
            <dt>{{ t(`common.blacklakeCost.detail.${key}`) }}</dt>
            <dd :class="{ 'cost-negative': isNegative(selectedOrder[key]) }">{{ money(selectedOrder[key]) }}</dd>
          </div>
          <div><dt>{{ t('common.blacklakeCost.detail.output') }}</dt><dd>{{ quantity(selectedOrder.outputQty, selectedOrder.outputUnit) }}</dd></div>
          <div><dt>{{ t('common.blacklakeCost.detail.unitCost') }}</dt><dd>{{ orderUnitCost(selectedOrder) }}</dd></div>
          <div><dt>{{ t('common.blacklakeCost.detail.yield') }}</dt><dd>{{ orderYield(selectedOrder) }}</dd></div>
        </dl>
        <el-button v-if="askAi" type="primary" data-testid="blacklake-cost-drawer-ask" @click="askOrder">{{ t('common.blacklakeCost.drawer.ask') }}</el-button>
        <h4>{{ t('common.blacklakeCost.drawer.issues', { count: selectedIssues.length }) }}</h4>
        <table class="drawer-issues">
          <thead><tr>
            <th>{{ t('common.blacklakeCost.drawer.line') }}</th><th>{{ t('common.blacklakeCost.drawer.material') }}</th>
            <th>{{ t('common.blacklakeCost.drawer.quantity') }}</th><th>{{ t('common.blacklakeCost.drawer.price') }}</th>
            <th>{{ t('common.blacklakeCost.drawer.amount') }}</th>
          </tr></thead>
          <tbody><tr v-for="row in selectedIssues" :key="row.lineId" data-testid="blacklake-cost-drawer-issue">
            <td>{{ row.lineId }}</td><td>{{ row.materialName || row.materialCode }}</td><td>{{ quantity(row.quantity, row.unit) }}</td>
            <td :class="{ 'cost-negative': row.negativeUnitPrice != null }">{{ money(row.negativeUnitPrice ?? row.effectiveUnitPrice, 4) }}</td>
            <td>{{ money(row.issueCost) }}</td>
          </tr></tbody>
        </table>
      </template>
    </el-drawer>
  </section>
</template>

<style scoped>
.blacklake-cost { display: grid; grid-template-columns: minmax(0, 1fr); gap: 16px; }
.source-details { display: flex; align-items: center; flex-wrap: wrap; gap: 8px 20px; }
.source-details span, .basis, .metric-label, small { color: var(--el-text-color-secondary); }
.kpis { display: grid; grid-template-columns: repeat(auto-fit, minmax(min(150px, 100%), 1fr)); gap: 12px; }
.kpis strong { font-size: 20px; font-variant-numeric: tabular-nums; }
.metric-label { margin-bottom: 8px; }
.unit-cost strong { font-size: 16px; }
.basis { margin: 0; font-size: 13px; }
h3 { margin: 0; }
.cost-chart { height: 268px; }
.el-pagination { margin-top: 12px; flex-wrap: wrap; }
/* B532: negative cost is an entry anomaly, not a normal number — bold black. */
.cost-negative { font-weight: 700; color: var(--el-text-color-primary); }
.cost-filters { display: flex; flex-wrap: wrap; align-items: center; gap: 8px 12px; }
.cost-filters .el-input { width: min(320px, 100%); }
.cost-filters .el-select { width: 180px; }
.clickable-rows :deep(.el-table__row), .clickable { cursor: pointer; }
.drawer-fields { display: grid; grid-template-columns: repeat(auto-fit, minmax(150px, 1fr)); gap: 10px; }
.drawer-fields dt { color: var(--el-text-color-secondary); font-size: 13px; }
.drawer-fields dd { margin: 2px 0 0; }
.drawer-issues { width: 100%; border-collapse: collapse; font-size: 13px; }
.drawer-issues th, .drawer-issues td { padding: 5px; border-bottom: 1px solid var(--el-border-color-light); text-align: left; }
.mobile-cost-details { display: none; }
.process-labor { padding: 4px 12px 8px; }
.process-labor h4 { margin: 0 0 8px; font-size: 14px; }
.process-labor table { border-collapse: collapse; min-width: min(420px, 100%); }
.process-labor th, .process-labor td { padding: 4px 16px 4px 0; text-align: left; font-variant-numeric: tabular-nums; }
.process-labor th { color: var(--el-text-color-secondary); font-weight: 500; }
.process-labor .num { text-align: right; }
.process-labor .mismatch { color: var(--el-color-warning); }
.process-labor ul { display: grid; gap: 4px; list-style: none; margin: 0; padding: 0; }
.process-labor li { display: flex; flex-wrap: wrap; gap: 4px 12px; font-variant-numeric: tabular-nums; }
@media (max-width: 768px) {
  .blacklake-cost :deep(.desktop-cost-details) { display: none; }
  .mobile-cost-details { display: grid; gap: 12px; list-style: none; margin: 0; padding: 0; }
  .mobile-product-costs { max-height: 460px; overflow-y: auto; }
  .cost-detail { border: 1px solid var(--el-border-color-light); border-radius: 8px; padding: 12px; overflow-wrap: anywhere; }
  .cost-detail dl { display: grid; grid-template-columns: repeat(2, minmax(0, 1fr)); gap: 10px; margin: 12px 0 0; }
  .cost-detail dt { color: var(--el-text-color-secondary); font-size: 13px; }
  .cost-detail dd { margin: 2px 0 0; font-variant-numeric: tabular-nums; }
  .kpis strong { overflow-wrap: anywhere; }
}
</style>
