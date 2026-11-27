<script setup lang="ts">
import { CS_TOKENS } from '@/styles/csTokens';
import {
  enumLabel,
  MATERIAL_BATCH_STATUS_LABELS,
  PRODUCTION_BATCH_STATUS_LABELS,
  PURCHASE_ORDER_STATUS_LABELS,
  SALES_ORDER_STATUS_LABELS,
} from '@/utils/enumDisplay';
import { ref, computed, onMounted, onUnmounted, nextTick, watch } from 'vue';
import { useAuthStore } from '@/store/modules/auth';
import { usePermissionStore } from '@/store/modules/permission';
import { get } from '@/api/request';
import { ElMessage } from 'element-plus';
import { Refresh } from '@element-plus/icons-vue';
import { formatNumber } from '@/utils/format-number';
import { formatDateTimeCell } from '@/utils/tableFormatters';
import { materialReceiptDateText } from './materialBatchReceipt';
import echarts from '@/utils/echarts';
import type { ECharts } from 'echarts/core';
import {
  emptyQuantitySummary,
  summarizeQuantity,
  type QuantitySummary,
} from './quantitySummary';
import ChartInsightProvider from '@/views/smart-bi/components/ChartInsightProvider.vue';
import type { UserPermissions } from '@/views/smart-bi/components/chartInsight';
import { supplyChainInsightChart, type ListSource } from './supplyChainInsight';
import { usePageAiContexts } from '@/views/smart-bi/components/analysis/pageAiChat';
import { buildSupplyChainAiContexts } from './supplyChainAiContexts';

// ---------- auth ----------
const authStore = useAuthStore();
const permissionStore = usePermissionStore();
const factoryId = computed(() => authStore.factoryId);
const canViewPrice = computed(() => permissionStore.canViewPrice);
/** S5-12: 采购金额按配置的采购读权限显示, 与后端采购价口径一致。 */
const canViewPurchasePrice = computed(() => permissionStore.canViewPurchasePrice);
/** 采购单列表只给有采购读权限的角色 (后端 GET /purchase/orders 不带 salesOrderId 时同一口径, 否则 403)。 */
const canReadPurchaseOrders = computed(() => permissionStore.canAccess('procurement'));

// ---------- state ----------
const loading = ref(false);
const activeTab = ref(canReadPurchaseOrders.value ? 'purchase' : 'receive');
const dateRange = ref<[string, string] | null>(null);

// Sankey chart
const sankeyChartRef = ref<HTMLElement | null>(null);
let chartInstance: ECharts | null = null;

// ---------- summary data ----------
const summary = ref({
  /** null = 看不到或有单据金额被隐藏 —— 显示「—」, ⛔ 不当成 0 */
  purchaseTotal: 0 as number | null,
  receivedQuantity: 0,
  consumedQuantity: emptyQuantitySummary(),
  productionBatches: 0,
  finishedGoods: emptyQuantitySummary(),
  salesTotal: 0,
});

// ---------- 一图一分析（问题 40）：各环节取数情况 + FLOW 族现算 ----------
const notLoaded = (): ListSource => ({ ok: false, listed: 0, total: 0 });
const sources = ref<{ purchase: ListSource | null; material: ListSource; batches: ListSource; sales: ListSource }>({
  purchase: null, material: notLoaded(), batches: notLoaded(), sales: notLoaded(),
});
const loaded = ref(false);
const insightPerms = computed<UserPermissions>(() => ({ canViewFinance: canViewPrice.value }));
const sankeyInsight = computed(() => (loaded.value
  ? supplyChainInsightChart({
    ...summary.value,
    sources: sources.value,
    canViewPurchasePrice: canViewPurchasePrice.value,
    canViewPrice: canViewPrice.value,
  })
  : null));
function listSource(res: PromiseSettledResult<{ success: boolean; data?: { content?: unknown[]; totalElements?: number } | null }>): ListSource {
  if (res.status !== 'fulfilled' || !res.value.success || !res.value.data) return notLoaded();
  const listed = res.value.data.content?.length ?? 0;
  return { ok: true, listed, total: res.value.data.totalElements ?? listed };
}

// ---------- detail tab data ----------
const purchaseOrders = ref<PurchaseOrder[]>([]);
const materialBatches = ref<MaterialBatch[]>([]);
const productionBatchList = ref<ProductionBatch[]>([]);
const salesOrders = ref<SalesOrder[]>([]);

// ---------- types ----------
interface PurchaseOrder {
  id: string;
  orderNumber: string;
  supplierName: string;
  totalAmount: number | null;  // S5-12: 无采购读权限时后端剥成 null
  status: string;
  createdAt: string;
}

interface MaterialBatch {
  id: string;
  batchNumber: string;
  materialName: string | null;
  receiptQuantity: number | null;
  unit: string | null;
  status: string;
  receiptDate?: string | null;
  inboundDate?: string | null;
}

interface ProductionBatch {
  id: string;
  batchNumber: string;
  productTypeName: string;
  plannedQuantity: number;
  actualQuantity: number | null;
  unit?: string | null;
  status: string;
  createdAt: string;
}

interface SalesOrder {
  id: string;
  orderNumber: string;
  customerName: string;
  totalAmount: number;
  status: string;
  createdAt: string;
}

// ---------- 问 AI 上下文 (B525): 金额跟页面同一组权限开关 ----------
usePageAiContexts('进销存闭环总览', computed(() => buildSupplyChainAiContexts({
  loaded: loaded.value,
  loading: loading.value,
  dateRange: dateRange.value,
  canViewPrice: canViewPrice.value,
  canViewPurchasePrice: canViewPurchasePrice.value,
  summary: summary.value,
  sources: sources.value,
  purchaseOrders: purchaseOrders.value,
  materialBatches: materialBatches.value,
  productionBatches: productionBatchList.value,
  salesOrders: salesOrders.value,
  statusText: {
    purchase: purchaseStatusText,
    material: materialBatchStatusText,
    production: productionBatchStatusText,
    sales: salesStatusText,
  },
})));

// ---------- load data ----------
onMounted(() => {
  loadAllData();
});

onUnmounted(() => {
  if (chartInstance) {
    chartInstance.dispose();
    chartInstance = null;
  }
});

async function loadAllData() {
  if (!factoryId.value) return;
  loading.value = true;
  try {
    const params: Record<string, unknown> = { page: 1, size: 20 };
    if (dateRange.value && dateRange.value[0]) {
      params.startDate = dateRange.value[0];
      params.endDate = dateRange.value[1];
    }

    // Suppress global error toast — RESTAURANT factories don't have purchase-orders
    // or processing/batches, so those endpoints return 500. We handle errors locally
    // via allSettled + status === 'fulfilled' checks below.
    const silentCfg = { params: { ...params, size: 10 }, _silent: true };

    const [purchaseRes, materialRes, batchRes, salesRes] = await Promise.allSettled([
      canReadPurchaseOrders.value
        ? get<{ content: PurchaseOrder[]; totalElements: number }>(
          `/${factoryId.value}/purchase/orders`, silentCfg
        )
        : Promise.reject(new Error('no procurement read')),
      get<{ content: MaterialBatch[]; totalElements: number }>(
        `/${factoryId.value}/material-batches`, silentCfg
      ),
      get<{ content: ProductionBatch[]; totalElements: number }>(
        `/${factoryId.value}/processing/batches`, silentCfg
      ),
      get<{ content: SalesOrder[]; totalElements: number }>(
        `/${factoryId.value}/sales/orders`, silentCfg
      ),
    ]);

    sources.value = {
      purchase: canReadPurchaseOrders.value ? listSource(purchaseRes) : null,
      material: listSource(materialRes),
      batches: listSource(batchRes),
      sales: listSource(salesRes),
    };
    loaded.value = true;

    // Purchase
    if (purchaseRes.status === 'fulfilled' && purchaseRes.value.success && purchaseRes.value.data) {
      const data = purchaseRes.value.data;
      purchaseOrders.value = data.content || [];
      // 后端按权限把金额剥成 null; 任一张单子的金额读不到, 合计就不成立
      summary.value.purchaseTotal = canViewPurchasePrice.value
        && purchaseOrders.value.every((o) => o.totalAmount !== null && o.totalAmount !== undefined)
        ? purchaseOrders.value.reduce((sum, o) => sum + Number(o.totalAmount), 0)
        : null;
    }

    // Material receipts
    if (materialRes.status === 'fulfilled' && materialRes.value.success && materialRes.value.data) {
      const data = materialRes.value.data;
      materialBatches.value = data.content || [];
      summary.value.receivedQuantity = data.totalElements || materialBatches.value.length;
    }

    // Production
    if (batchRes.status === 'fulfilled' && batchRes.value.success && batchRes.value.data) {
      const data = batchRes.value.data;
      productionBatchList.value = data.content || [];
      summary.value.productionBatches = data.totalElements || productionBatchList.value.length;
      // ProductionBatch.unit is the backend quantity truth. Never add unlike units
      // or hard-code kg; the helper fails closed until the API provides a canonical
      // aggregate. The detail table below keeps each batch's original value + unit.
      summary.value.consumedQuantity = summarizeQuantity(
        productionBatchList.value,
        (batch) => batch.plannedQuantity,
      );
      summary.value.finishedGoods = summarizeQuantity(
        productionBatchList.value,
        (batch) => batch.actualQuantity,
      );
    }

    // Sales
    if (salesRes.status === 'fulfilled' && salesRes.value.success && salesRes.value.data) {
      const data = salesRes.value.data;
      salesOrders.value = data.content || [];
      summary.value.salesTotal = salesOrders.value.reduce(
        (sum, o) => sum + (o.totalAmount || 0), 0
      );
    }

    // Render chart after data ready
    await nextTick();
    renderSankeyChart();
  } catch (error) {
    console.error('加载进销存数据失败:', error);
    ElMessage.error('加载数据失败，请稍后重试');
  } finally {
    loading.value = false;
  }
}

// ---------- Sankey chart ----------
function renderSankeyChart() {
  if (!sankeyChartRef.value) return;

  if (chartInstance) {
    chartInstance.dispose();
  }
  chartInstance = echarts.init(sankeyChartRef.value, 'cretas');

  // Use summary values for links; ensure no zero values to keep chart visible
  const purchaseVal = summary.value.purchaseTotal || 1;
  const receivedVal = summary.value.receivedQuantity || 1;
  const consumedVal = summary.value.consumedQuantity.value ?? 0;
  const batchVal = summary.value.productionBatches || 1;
  const finishedVal = summary.value.finishedGoods.value ?? 0;
  const salesVal = summary.value.salesTotal || 1;

  // Normalize values for Sankey so they are visually comparable
  const maxVal = Math.max(purchaseVal, receivedVal, consumedVal, batchVal, finishedVal, salesVal);
  const normalize = (v: number) => Math.max(Math.round((v / maxVal) * 100), 5);

  const option = {
    tooltip: {
      trigger: 'item' as const,
      triggerOn: 'mousemove' as const,
      // 连线宽度是各环节自身归一化后的示意值（单位不同，不可互比）；提示框显示目标环节的真实读数
      formatter: (p: { dataType?: string; name?: string; data?: { target?: string } }) => {
        const node = p.dataType === 'edge' ? p.data?.target : p.name;
        return `${node ?? ''}：${stageReading(node)}`;
      },
    },
    series: [{
      type: 'sankey' as const,
      layout: 'none',
      left: 40,
      right: 40,
      top: 20,
      bottom: 20,
      nodeWidth: 20,
      nodeGap: 16,
      emphasis: {
        focus: 'adjacency' as const,
      },
      data: [
        { name: '采购', itemStyle: { color: CS_TOKENS.primary } },
        { name: '入库', itemStyle: { color: '#67C23A' } },
        { name: '领用', itemStyle: { color: '#E6A23C' } },
        { name: '生产', itemStyle: { color: '#F56C6C' } },
        { name: '成品', itemStyle: { color: '#9B59B6' } },
        { name: '出库', itemStyle: { color: '#2D8B57' } },
      ],
      links: [
        { source: '采购', target: '入库', value: normalize(purchaseVal) },
        { source: '入库', target: '领用', value: normalize(receivedVal) },
        { source: '领用', target: '生产', value: normalize(consumedVal) },
        { source: '生产', target: '成品', value: normalize(finishedVal) },
        { source: '成品', target: '出库', value: normalize(salesVal) },
      ],
      label: {
        position: 'top' as const,
        fontSize: 13,
        fontWeight: 600,
        color: '#303133',
      },
      lineStyle: {
        color: 'gradient' as const,
        curveness: 0.5,
        opacity: 0.4,
      },
    }],
  };

  chartInstance.setOption(option);
}

function quantityReading(q: QuantitySummary): string {
  return q.value !== null ? `${formatNumber(q.value, 2)}${q.unit ?? ''}` : quantitySummaryFallback(q);
}
function stageReading(node?: string): string {
  const s = summary.value;
  switch (node) {
    case '采购': return canViewPurchasePrice.value && s.purchaseTotal !== null ? `¥${formatNumber(s.purchaseTotal)}` : '—';
    case '入库': return `${formatNumber(s.receivedQuantity, 0)}批`;
    case '领用': return quantityReading(s.consumedQuantity);
    case '生产': return `${formatNumber(s.productionBatches, 0)}批`;
    case '成品': return quantityReading(s.finishedGoods);
    case '出库': return canViewPrice.value ? `¥${formatNumber(s.salesTotal)}` : '—';
    default: return '';
  }
}

// Resize chart on window resize
function handleResize() {
  chartInstance?.resize();
}

onMounted(() => {
  window.addEventListener('resize', handleResize);
});

onUnmounted(() => {
  window.removeEventListener('resize', handleResize);
});

// ---------- helpers ----------
function handleDateChange() {
  loadAllData();
}

function handleRefresh() {
  dateRange.value = null;
  loadAllData();
}

function quantitySummaryFallback(metric: QuantitySummary): string {
  if (metric.reason === 'mixed-units') return '多单位';
  if (metric.reason === 'missing-unit') return '单位缺失';
  return '数据异常';
}

function quantitySummaryHint(metric: QuantitySummary): string {
  if (metric.reason === 'mixed-units') return '批次单位不一致，不能直接相加；请查看下方生产批次明细';
  if (metric.reason === 'missing-unit') return '部分批次缺少单位，不能可靠汇总；请先补齐单位配置';
  return '批次数量包含无效值，不能可靠汇总';
}

function getStatusType(status: string): string {
  const map: Record<string, string> = {
    PLANNED: 'info', PENDING: 'info', DRAFT: 'info',
    IN_PROGRESS: 'warning', PROCESSING: 'warning', APPROVED: 'warning',
    PARTIAL_RECEIVED: 'warning', PARTIAL_DELIVERED: 'warning',
    FINANCE_APPROVED: 'warning', PENDING_FINANCE_REVIEW: 'info',
    // 批次状态 (material batches in 入库记录 tab)
    AVAILABLE: 'success', RESERVED: 'warning', DEPLETED: 'info',
    EXPIRED: 'danger', QUARANTINE: 'danger',
    COMPLETED: 'success', DELIVERED: 'success', RECEIVED: 'success',
    CANCELLED: 'danger', REJECTED: 'danger',
  };
  return map[status?.toUpperCase()] || 'info';
}

// 🔴 2026-08-28 逐屏走查: 采购订单 tab 的状态列里 `CLOSED` **原样显示成英文**,
//   而同一列其他行是「已取消」「已完成」「财务已审」。
//
// 原实现是这个文件自己的一份本地表, 它的注释写着:
//
//     backend may emit raw enums for partial-flow states … **真窗 verify 揭示后补**
//
// ▎「揭示一个补一个」正是保证它永远不全的机制, 而 `|| status` 兜底把没登记的码
// ▎原样吐给用户。`utils/enumDisplay.ts` 的头部注释记着同一个客户投诉:
// ▎「单据追踪抽屉里出现『未知状态（IN_PROGRESS）』—— 根因不是漏了一个码,
// ▎  而是兜底会把**任何**没登记的码原样吐出去」。这里是同一件事的第二现场。
//
// ⚠️ 而且这**一个**函数被四个 tab 共用, 按 enumDisplay.ts 自己的分层规则,
//   那在结构上就不可能都对: `FINANCE_APPROVED` 销售单是「财务已批准」、
//   采购单是「财务已审核」; `REJECTED` 采购收货是「已退回」、别处是「已驳回」。
//   ⇒ 拆成**四个按域取表**的函数, 各自接权威分域表。
//
// ⛔ 不要把码加回本地表 —— 那正是让它漂的动作。
function purchaseStatusText(status: unknown): string {
  return enumLabel(status, PURCHASE_ORDER_STATUS_LABELS);
}
function materialBatchStatusText(status: unknown): string {
  return enumLabel(status, MATERIAL_BATCH_STATUS_LABELS);
}
function productionBatchStatusText(status: unknown): string {
  return enumLabel(status, PRODUCTION_BATCH_STATUS_LABELS);
}
function salesStatusText(status: unknown): string {
  return enumLabel(status, SALES_ORDER_STATUS_LABELS);
}
</script>

<template>
  <div class="page-wrapper">
    <el-card class="page-card" shadow="never">
      <template #header>
        <div class="card-header">
          <div class="header-left" data-tour="supply.overview">
            <span class="page-title" data-tour="supply.flow">进销存闭环总览</span>
            <span class="subtitle">采购 → 入库 → 领用 → 生产 → 成品 → 出库 全流程追踪</span>
          </div>
          <div class="header-right">
            <el-date-picker
              v-model="dateRange"
              type="daterange"
              range-separator="至"
              start-placeholder="开始日期"
              end-placeholder="结束日期"
              value-format="YYYY-MM-DD"
              style="width: 280px"
              @change="handleDateChange"
            />
            <el-button :icon="Refresh" @click="handleRefresh">刷新</el-button>
          </div>
        </div>
      </template>

      <!-- Sankey Flow Diagram -->
      <div class="sankey-section" v-loading="loading">
        <h3 class="section-title">供应链流向</h3>
        <div ref="sankeyChartRef" class="sankey-chart" />
        <ChartInsightProvider
          :chart="sankeyInsight"
          :perms="insightPerms"
          :factory-id="factoryId || ''"
          :auto-tier2="false"
          depth="detailed"
          class="sankey-insight"
        />
      </div>

      <!-- Summary Cards -->
      <el-row :gutter="16" class="summary-cards">
        <el-col v-if="canViewPurchasePrice" :xs="12" :sm="8" :md="4">
          <el-card class="stat-card purchase" shadow="hover">
            <div class="stat-value">{{ summary.purchaseTotal === null ? '—' : formatNumber(summary.purchaseTotal) }}</div>
            <div class="stat-label">采购总额</div>
          </el-card>
        </el-col>
        <el-col :xs="12" :sm="8" :md="4">
          <el-card class="stat-card receive" shadow="hover">
            <div class="stat-value">{{ formatNumber(summary.receivedQuantity, 0) }}</div>
            <div class="stat-label">入库批次</div>
          </el-card>
        </el-col>
        <el-col :xs="12" :sm="8" :md="4">
          <el-card class="stat-card consume" shadow="hover">
            <!--
              保留多单位/缺单位保护，直到后端提供「规范化汇总值 + 单位」契约。
              不能把 piece/box/kg 等批次数量直接相加，更不能统一硬贴 kg。
            -->
            <div class="stat-value">
              <template v-if="summary.consumedQuantity.value !== null">
                {{ formatNumber(summary.consumedQuantity.value, 2) }}<span v-if="summary.consumedQuantity.unit" class="stat-unit">{{ summary.consumedQuantity.unit }}</span>
              </template>
              <span v-else class="stat-unavailable" :title="quantitySummaryHint(summary.consumedQuantity)">{{ quantitySummaryFallback(summary.consumedQuantity) }}</span>
            </div>
            <div class="stat-label">领用数量</div>
          </el-card>
        </el-col>
        <el-col :xs="12" :sm="8" :md="4">
          <el-card class="stat-card production" shadow="hover">
            <div class="stat-value">{{ formatNumber(summary.productionBatches, 0) }}</div>
            <div class="stat-label">生产批次</div>
          </el-card>
        </el-col>
        <el-col :xs="12" :sm="8" :md="4">
          <el-card class="stat-card finished" shadow="hover">
            <div class="stat-value">
              <template v-if="summary.finishedGoods.value !== null">
                {{ formatNumber(summary.finishedGoods.value, 2) }}<span v-if="summary.finishedGoods.unit" class="stat-unit">{{ summary.finishedGoods.unit }}</span>
              </template>
              <span v-else class="stat-unavailable" :title="quantitySummaryHint(summary.finishedGoods)">{{ quantitySummaryFallback(summary.finishedGoods) }}</span>
            </div>
            <div class="stat-label">成品数量</div>
          </el-card>
        </el-col>
        <el-col v-if="canViewPrice" :xs="12" :sm="8" :md="4">
          <el-card class="stat-card sales" shadow="hover">
            <div class="stat-value">{{ formatNumber(summary.salesTotal) }}</div>
            <div class="stat-label">出库/销售额</div>
          </el-card>
        </el-col>
      </el-row>

      <!-- Detail Tabs -->
      <div class="detail-section">
        <el-tabs v-model="activeTab">
          <!-- 采购 -->
          <el-tab-pane v-if="canReadPurchaseOrders" label="采购订单" name="purchase">
            <el-table
              :data="purchaseOrders"
              v-loading="loading"
              empty-text="暂无采购数据"
              stripe
              border
              style="width: 100%"
            >
              <el-table-column prop="orderNumber" label="订单号" min-width="150" show-overflow-tooltip />
              <el-table-column prop="supplierName" label="供应商" min-width="150" show-overflow-tooltip />
              <el-table-column v-if="canViewPurchasePrice" prop="totalAmount" label="总金额" width="120" align="right">
                <template #default="{ row }">
                  {{ row.totalAmount === null || row.totalAmount === undefined ? '—' : formatNumber(row.totalAmount) }}
                </template>
              </el-table-column>
              <el-table-column label="状态" width="100" align="center">
                <template #default="{ row }">
                  <el-tag :type="getStatusType(row.status)" size="small">
                    {{ purchaseStatusText(row.status) }}
                  </el-tag>
                </template>
              </el-table-column>
              <el-table-column prop="createdAt" label="创建时间" width="180" :formatter="formatDateTimeCell" />
            </el-table>
          </el-tab-pane>

          <!-- 入库 -->
          <el-tab-pane label="入库记录" name="receive">
            <el-table
              :data="materialBatches"
              v-loading="loading"
              empty-text="暂无入库数据"
              stripe
              border
              style="width: 100%"
            >
              <el-table-column prop="batchNumber" label="批次号" min-width="150" show-overflow-tooltip />
              <el-table-column prop="materialName" label="物料名称" min-width="150" show-overflow-tooltip />
              <el-table-column prop="receiptQuantity" label="数量" width="120" align="right">
                <template #default="{ row }">
                  {{ formatNumber(row.receiptQuantity, 1) }} {{ row.unit || '' }}
                </template>
              </el-table-column>
              <el-table-column label="状态" width="100" align="center">
                <template #default="{ row }">
                  <el-tag :type="getStatusType(row.status)" size="small">
                    {{ materialBatchStatusText(row.status) }}
                  </el-tag>
                </template>
              </el-table-column>
              <el-table-column label="入库时间" width="180">
                <template #default="{ row }">{{ materialReceiptDateText(row) }}</template>
              </el-table-column>
            </el-table>
          </el-tab-pane>

          <!-- 生产 -->
          <el-tab-pane label="生产批次" name="production">
            <el-table
              :data="productionBatchList"
              v-loading="loading"
              empty-text="暂无生产数据"
              stripe
              border
              style="width: 100%"
            >
              <el-table-column prop="batchNumber" label="批次号" min-width="150" show-overflow-tooltip />
              <el-table-column label="产品名称" min-width="150" show-overflow-tooltip>
                <template #default="{ row }">{{ row.productTypeName || row.productName || row.productTypeId || '-' }}</template>
              </el-table-column>
              <el-table-column label="计划数量" width="130" align="right">
                <template #default="{ row }">{{ row.plannedQuantity ?? '-' }}{{ row.unit ? ` ${row.unit}` : '' }}</template>
              </el-table-column>
              <el-table-column prop="actualQuantity" label="实际数量" width="110" align="right">
                <template #default="{ row }">
                  {{ row.actualQuantity ?? '-' }}{{ row.actualQuantity != null && row.unit ? ` ${row.unit}` : '' }}
                </template>
              </el-table-column>
              <el-table-column label="状态" width="100" align="center">
                <template #default="{ row }">
                  <el-tag :type="getStatusType(row.status)" size="small">
                    {{ productionBatchStatusText(row.status) }}
                  </el-tag>
                </template>
              </el-table-column>
              <el-table-column prop="createdAt" label="创建时间" width="180" :formatter="formatDateTimeCell" />
            </el-table>
          </el-tab-pane>

          <!-- 出库/销售 -->
          <el-tab-pane label="出库/销售" name="sales">
            <el-table
              :data="salesOrders"
              v-loading="loading"
              empty-text="暂无销售数据"
              stripe
              border
              style="width: 100%"
            >
              <el-table-column prop="orderNumber" label="订单号" min-width="150" show-overflow-tooltip />
              <el-table-column prop="customerName" label="客户名称" min-width="150" show-overflow-tooltip />
              <el-table-column v-if="canViewPrice" prop="totalAmount" label="总金额" width="120" align="right">
                <template #default="{ row }">
                  {{ formatNumber(row.totalAmount) }}
                </template>
              </el-table-column>
              <el-table-column label="状态" width="100" align="center">
                <template #default="{ row }">
                  <el-tag :type="getStatusType(row.status)" size="small">
                    {{ salesStatusText(row.status) }}
                  </el-tag>
                </template>
              </el-table-column>
              <el-table-column prop="createdAt" label="创建时间" width="180" :formatter="formatDateTimeCell" />
            </el-table>
          </el-tab-pane>
        </el-tabs>
      </div>
    </el-card>
  </div>
</template>

<style lang="scss" scoped>
.page-wrapper {
  height: 100%;
  width: 100%;
  display: flex;
  flex-direction: column;
}

.page-card {
  flex: 1;
  display: flex;
  flex-direction: column;

  :deep(.el-card__header) {
    padding: 16px 20px;
    border-bottom: 1px solid var(--border-color-lighter, #ebeef5);
  }

  :deep(.el-card__body) {
    flex: 1;
    display: flex;
    flex-direction: column;
    padding: 20px;
  }
}

.card-header {
  display: flex;
  justify-content: space-between;
  align-items: center;
  flex-wrap: wrap;
  gap: 12px;

  .header-left {
    display: flex;
    align-items: baseline;
    gap: 12px;

    .page-title {
      font-size: 16px;
      font-weight: 600;
      color: var(--text-color-primary, #303133);
    }

    .subtitle {
      font-size: 13px;
      color: var(--text-color-secondary, #909399);
    }
  }

  .header-right {
    display: flex;
    align-items: center;
    gap: 12px;
  }
}

.section-title {
  font-size: 15px;
  font-weight: 600;
  color: #303133;
  margin: 0 0 12px;
}

.sankey-section {
  margin-bottom: 24px;
}

.sankey-insight {
  margin-top: 8px;
}
.sankey-chart {
  width: 100%;
  height: 260px;
  border: 1px solid #ebeef5;
  border-radius: 8px;
  background: #fafbfc;
}

.summary-cards {
  margin-bottom: 24px;
}

.stat-card {
  text-align: center;
  margin-bottom: 12px;
  border-radius: 10px;
  transition: all 0.2s ease;

  &:hover {
    transform: translateY(-3px);
  }

  :deep(.el-card__body) {
    padding: 16px 12px;
  }

  .stat-value {
    font-size: 24px;
    font-weight: 700;
    line-height: 1.2;
    font-variant-numeric: tabular-nums;
  }

  /* 重量类卡片的单位后缀 —— 比数字小一号, 不抢读数 */
  .stat-unit {
    font-size: 13px;
    font-weight: 500;
    margin-left: 2px;
    opacity: 0.75;
  }

  .stat-unavailable {
    font-size: 15px;
    font-weight: 600;
    cursor: help;
  }

  .stat-label {
    font-size: 12px;
    color: #909399;
    margin-top: 6px;
  }

  &.purchase {
    border-top: 3px solid var(--cs-primary);
    .stat-value { color: var(--cs-primary); }
  }

  &.receive {
    border-top: 3px solid #67C23A;
    .stat-value { color: #67C23A; }
  }

  &.consume {
    border-top: 3px solid #E6A23C;
    .stat-value { color: #E6A23C; }
  }

  &.production {
    border-top: 3px solid #F56C6C;
    .stat-value { color: #F56C6C; }
  }

  &.finished {
    border-top: 3px solid #9B59B6;
    .stat-value { color: #9B59B6; }
  }

  &.sales {
    border-top: 3px solid #2D8B57;
    .stat-value { color: #2D8B57; }
  }
}

.detail-section {
  flex: 1;
}

@media (max-width: 768px) {
  .card-header {
    flex-direction: column;
    align-items: flex-start;
  }

  .sankey-chart {
    height: 200px;
  }
}
</style>
