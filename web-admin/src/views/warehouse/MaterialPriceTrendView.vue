<script setup lang="ts">
import { CompatButton, CompatEmpty, CompatInput } from '@/components/compat';

import { useCompatMessages } from '@/components/compat/messages';
const { ElMessage } = useCompatMessages();
import { useT } from '@/i18n-pilot/useT';
const { t } = useT();

import { ref, computed, onMounted, onBeforeUnmount, nextTick } from 'vue';
import { useAuthStore } from '@/store/modules/auth';
import { usePermissionStore } from '@/store/modules/permission';
import { get } from '@/api/request';

import { Search, Refresh } from '@element-plus/icons-vue';
import echarts from '@/utils/echarts';
import type { ECharts } from 'echarts/core';
import { getExternalCost, type ExternalCostData } from '@/api/smartbi/factoryGold';
import { blacklakeMaterialTrends } from './blacklakeMaterialTrend';
import BlacklakeMaterialChart from './BlacklakeMaterialChart.vue';
import ChartInsight from '@/views/smart-bi/components/ChartInsight.vue';
import { buildPriceTrendInsight, type PricePoint } from '@/utils/chartPageInsights';
import { usePageAiContexts } from '@/views/smart-bi/components/analysis/pageAiChat';
import { buildMaterialPriceTrendAiContexts } from './materialPriceTrendAiContexts';

// ---------- auth ----------
const authStore = useAuthStore();
const permissionStore = usePermissionStore();
const factoryId = computed(() => authStore.factoryId);
const canViewPrice = computed(() => permissionStore.canViewPrice);

// ---------- state ----------
const loading = ref(false);
const tableData = ref<MaterialRow[]>([]);
const external = ref<ExternalCostData | null>(null);
const externalError = ref(false);
/** 本系统物料读取失败的原因 (同时弹错); 交给「问 AI」照实说明, 不当成没有物料。 */
const materialsError = ref('');
const blacklakeRows = computed(() => blacklakeMaterialTrends(external.value?.materialIssues ?? [], external.value?.issueCollectedAt?.slice(0, 7) ?? ''));
const searchKeyword = ref('');

// Chart instances keyed by materialTypeId
const chartInstances = ref<Record<string, ECharts>>({});
const expandLoading = ref<Record<string, boolean>>({});
const expandBatches = ref<Record<string, BatchData[]>>({});

// ---------- types ----------
interface MaterialRow {
  id: string;
  name: string;
  code?: string;
  category?: string;
  unit?: string;
  movingAvgPrice?: number;
  unitPrice?: number;
  currentStock?: number;
  totalStock?: number;
}

interface BatchData {
  id: string;
  batchNumber: string;
  unitPrice: number | null;
  /** 入库日期（后端字段名 receiptDate；旧页面读的 receivedDate 后端并没有，图的横轴是空的） */
  receiptDate: string;
  quantity: number;
}

// ---------- computed ----------
const filteredData = computed(() => {
  if (!searchKeyword.value) return tableData.value;
  const kw = searchKeyword.value.toLowerCase();
  return tableData.value.filter(
    r => (r.name || '').toLowerCase().includes(kw)
      || (r.code || '').toLowerCase().includes(kw)
      || (r.category || '').toLowerCase().includes(kw)
  );
});

// ---------- 问 AI 上下文 (B525): 只交页面上已显示的数, 价格跟页面同一个 canViewPrice ----------
usePageAiContexts(() => t('warehouse.materialpricetrendview.text_1333cd2b5cfc'), computed(() => buildMaterialPriceTrendAiContexts({
  titles: {
    list: t('warehouse.materialpricetrendview.text_1333cd2b5cfc'),
    blacklake: t('warehouse.blacklakeMaterial.heading'),
    batchTrend: t('warehouse.materialpricetrendview.text_e07d8385e8cc'),
  },
  canViewPrice: canViewPrice.value,
  loading: loading.value,
  error: materialsError.value,
  blacklake: external.value ? { month: external.value.issueCollectedAt?.slice(0, 7) ?? '', rows: blacklakeRows.value } : null,
  blacklakeError: externalError.value,
  materials: filteredData.value,
  keyword: searchKeyword.value,
  expandedBatches: expandBatches.value,
})));

// ---------- load ----------
onMounted(() => {
  loadMaterials();
});

onBeforeUnmount(() => {
  // Dispose all chart instances
  Object.values(chartInstances.value).forEach(c => {
    if (c && !c.isDisposed?.()) c.dispose();
  });
  chartInstances.value = {};
});

async function loadMaterials() {
  if (!factoryId.value) return;
  loading.value = true;
  externalError.value = false;
  materialsError.value = '';
  if (canViewPrice.value) {
    try {
      const result = await getExternalCost({ factoryId: factoryId.value });
      if (!result.success) throw new Error(result.message);
      if (result.data) {
        external.value = result.data;
        loading.value = false;
        return;
      }
    } catch (error) {
      // 没有经营分析权限（403）= 本账号看不到黑湖数据，按普通物料页显示；其它失败要明确报出，并继续显示本系统物料
      if ((error as { status?: number }).status !== 403) {
        externalError.value = true;
        console.error('Failed to load Blacklake material issues:', error);
      }
    }
  }
  try {
    const response = await get<MaterialRow[]>(
      `/${factoryId.value}/raw-material-types/active`
    );
    if (response.success && response.data) {
      tableData.value = Array.isArray(response.data) ? response.data : [];
    } else if (!response.success) {
      materialsError.value = response.message || t('warehouse.materialpricetrendview.message_920e3fe31a20');
    }
  } catch (error) {
    console.error('Failed to load materials:', error);
    materialsError.value = t('warehouse.materialpricetrendview.message_920e3fe31a20');
    ElMessage.error(t('warehouse.materialpricetrendview.message_920e3fe31a20'));
  } finally {
    loading.value = false;
  }
}

// ---------- expand & chart ----------
async function handleExpandChange(row: MaterialRow, expandedRows: MaterialRow[]) {
  const isExpanded = expandedRows.some(r => r.id === row.id);
  if (!isExpanded) {
    // Dispose chart when collapsing
    const chart = chartInstances.value[row.id];
    if (chart && !chart.isDisposed?.()) chart.dispose();
    delete chartInstances.value[row.id];
    return;
  }

  if (expandBatches.value[row.id]) {
    // Already loaded, just re-init chart
    await nextTick();
    initChart(row.id);
    return;
  }

  expandLoading.value[row.id] = true;
  try {
    // 按物料类型取批次：/material-batches 列表接口没有 materialTypeId 过滤，
    // 旧写法每个物料展开后画的是全部物料的批次混在一起
    const res = await get<{ content: BatchData[] } | BatchData[]>(
      `/${factoryId.value}/material-batches/material-type/${row.id}`
    );
    if (res.success && res.data) {
      const batches = Array.isArray(res.data)
        ? res.data
        : (res.data as { content: BatchData[] }).content || [];
      expandBatches.value[row.id] = [...batches].sort((a, b) => (a.receiptDate || '').localeCompare(b.receiptDate || ''));
    } else {
      expandBatches.value[row.id] = [];
    }
  } catch {
    expandBatches.value[row.id] = [];
  } finally {
    expandLoading.value[row.id] = false;
  }

  await nextTick();
  initChart(row.id);
}

/** 图上画的那几批（有单价且 > 0）：画图和分析共用 */
function batchesWithPrice(materialId: string): BatchData[] {
  return (expandBatches.value[materialId] || []).filter(b => b.unitPrice != null && b.unitPrice > 0);
}

function priceInsight(row: MaterialRow) {
  const points: PricePoint[] = batchesWithPrice(row.id).map(b => ({
    date: (b.receiptDate || '').substring(0, 10),
    price: b.unitPrice as number,
  }));
  return buildPriceTrendInsight(row.name, points, { unit: row.unit });
}

function initChart(materialId: string) {
  const el = document.getElementById(`price-chart-${materialId}`);
  if (!el) return;

  // Dispose existing if any
  const existing = chartInstances.value[materialId];
  if (existing && !existing.isDisposed?.()) existing.dispose();

  const withPrice = batchesWithPrice(materialId);

  if (withPrice.length === 0) return;

  const chart = echarts.init(el, 'cretas');
  chartInstances.value[materialId] = chart;

  const dates = withPrice.map(b => {
    const d = b.receiptDate || '';
    return d.length >= 10 ? d.substring(0, 10) : d;
  });
  const prices = withPrice.map(b => b.unitPrice);

  chart.setOption({
    tooltip: {
      trigger: 'axis',
      formatter: (params: { name: string; value: number }[]) => {
        if (!Array.isArray(params) || params.length === 0) return '';
        const p = params[0];
        return t('warehouse.materialpricetrendview.message_4bcd3810595b', { value1: String(p.name), value2: String(Number(p.value).toFixed(2)) });
      },
    },
    grid: { left: 60, right: 20, top: 20, bottom: 30 },
    xAxis: {
      type: 'category',
      data: dates,
      axisLabel: { fontSize: 11, rotate: dates.length > 8 ? 30 : 0 },
    },
    yAxis: {
      type: 'value',
      axisLabel: {
        formatter: (v: number) => `¥${v}`,
      },
    },
    series: [
      {
        type: 'line',
        data: prices,
        smooth: true,
        symbol: 'circle',
        symbolSize: 6,
        lineStyle: { width: 3 },
        areaStyle: {
          color: {
            type: 'linear',
            x: 0, y: 0, x2: 0, y2: 1,
            colorStops: [
              { offset: 0, color: 'rgba(45, 139, 87, 0.25)' },
              { offset: 1, color: 'rgba(45, 139, 87, 0.02)' },
            ],
          },
        },
      },
    ],
  });
}

// ---------- helpers ----------
function formatPrice(val: number | null | undefined): string {
  if (val == null) return '-';
  return `¥${Number(val).toFixed(2)}`;
}

function handleSearch() {
  // Client-side filtering via computed, no need to reload
}

function handleReset() {
  searchKeyword.value = '';
}

// ---------- resize ----------
function handleResize() {
  Object.values(chartInstances.value).forEach(c => {
    if (c && !c.isDisposed?.()) c.resize();
  });
}

onMounted(() => {
  window.addEventListener('resize', handleResize);
});
onBeforeUnmount(() => {
  window.removeEventListener('resize', handleResize);
});
</script>

<template>
  <div class="page-wrapper">
    <UCard v-if="external" class="page-card">
      <template #header>{{ t('warehouse.blacklakeMaterial.heading') }}</template>
      <p>{{ t('warehouse.blacklakeMaterial.basis', { month: external.issueCollectedAt?.slice(0, 7) || '—' }) }}</p>
      <section v-for="row in blacklakeRows.slice(0, 3)" :key="`${row.code}-${row.unit}`">
        <h3>{{ row.name }} · {{ formatPrice(row.amount) }}</h3>
        <BlacklakeMaterialChart :name="row.name" :unit="row.unit" :points="row.points" :warning="row.warning" />
      </section>
      <el-table :data="blacklakeRows" row-key="code">
        <el-table-column prop="name" :label="t('warehouse.materialpricetrendview.label_fa53c33f04aa')" />
        <el-table-column :label="t('warehouse.blacklakeMaterial.amount')">
          <template #default="{ row }">{{ formatPrice(row.amount) }}</template>
        </el-table-column>
        <el-table-column :label="t('warehouse.blacklakeMaterial.trend')">
          <template #default="{ row }">
            <div v-for="point in row.points" :key="point.lineId">{{ point.issueDate }}: {{ point.effectiveUnitPrice }} / {{ row.unit }}</div>
            <el-alert v-if="row.warning" type="warning" :closable="false" :title="t('warehouse.blacklakeMaterial.warning')" />
          </template>
        </el-table-column>
      </el-table>
    </UCard>
    <el-alert v-if="!external && externalError" type="error" :closable="false" :title="t('warehouse.blacklakeMaterial.error')" />
    <UCard v-if="!external" class="page-card" >
      <template #header>
        <div class="card-header">
          <div class="header-left">
            <span class="page-title">{{ t('warehouse.materialpricetrendview.text_1333cd2b5cfc') }}</span>
            <span class="data-count">{{ t('warehouse.materialpricetrendview.text_76e547a8fa54') }} {{ filteredData.length }} {{ t('warehouse.materialpricetrendview.text_daa5fa29876b') }}</span>
          </div>
        </div>
      </template>

      <!-- Search bar -->
      <div class="search-bar" data-tour="supply.price">
        <CompatInput
          data-tour="supply.price-filter"
          v-model="searchKeyword"
          :placeholder="t('warehouse.materialpricetrendview.placeholder_8b475ed78923')"
          :prefix-icon="Search"
          clearable
          style="width: 300px"
          @keyup.enter="handleSearch"
        />
        <CompatButton type="primary" :icon="Search" @click="handleSearch">{{ t('warehouse.materialpricetrendview.action_44ce7ae909bb') }}</CompatButton>
        <CompatButton :icon="Refresh" @click="handleReset">{{ t('warehouse.materialpricetrendview.action_cb5d682bac3d') }}</CompatButton>
      </div>

      <!-- Main Table -->
      <el-table
        :data="filteredData"
        v-loading="loading"
        :empty-text="t('warehouse.materialpricetrendview.empty_text_dc708c82bb4d')"
        stripe
        border
        style="width: 100%"
        row-key="id"
        @expand-change="handleExpandChange"
      >
        <el-table-column v-if="canViewPrice" type="expand">
          <template #default="{ row }">
            <div class="expand-content" v-loading="expandLoading[row.id]">
              <div
                v-if="expandBatches[row.id] && expandBatches[row.id].filter((b: BatchData) => b.unitPrice != null && b.unitPrice > 0).length > 0"
                class="chart-container"
              >
                <div class="chart-title">{{ t('warehouse.materialpricetrendview.text_e07d8385e8cc') }}</div>
                <div :id="`price-chart-${row.id}`" class="chart-box"></div>
                <ChartInsight :insight="priceInsight(row)" depth="detailed" class="price-insight" :data-testid="`price-insight-${row.id}`" />
              </div>
              <CompatEmpty
                v-else-if="!expandLoading[row.id]"
                :description="t('warehouse.materialpricetrendview.description_037eb2b53b27')"
                :image-size="60"
              />
            </div>
          </template>
        </el-table-column>

        <el-table-column prop="name" :label="t('warehouse.materialpricetrendview.label_fa53c33f04aa')" min-width="160" show-overflow-tooltip />
        <el-table-column prop="category" :label="t('warehouse.materialpricetrendview.label_0d12cbd6562b')" width="120" show-overflow-tooltip>
          <template #default="{ row }">
            <UBadge v-if="row.category" size="sm" color="info" variant="outline">
              {{ row.category }}
            </UBadge>
            <span v-else>-</span>
          </template>
        </el-table-column>
        <el-table-column v-if="canViewPrice" :label="t('warehouse.materialpricetrendview.label_61a83fd55d6f')" width="130" align="right">
          <template #default="{ row }">
            <span class="price-value">
              {{ formatPrice(row.movingAvgPrice ?? row.unitPrice) }}
            </span>
          </template>
        </el-table-column>
        <el-table-column v-if="canViewPrice" :label="t('warehouse.materialpricetrendview.label_eaabe18d641f')" width="130" align="right">
          <template #default="{ row }">
            {{ formatPrice(row.unitPrice) }}
          </template>
        </el-table-column>
        <el-table-column :label="t('warehouse.materialpricetrendview.label_5254a4ea9783')" width="120" align="right">
          <template #default="{ row }">
            {{ row.currentStock ?? row.totalStock ?? '-' }}
            <span v-if="row.unit && (row.currentStock ?? row.totalStock) != null" class="unit-text">
              {{ row.unit }}
            </span>
          </template>
        </el-table-column>
      </el-table>
    </UCard>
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
    border-bottom: 1px solid var(--border-color-lighter, var(--cs-border));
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

  .header-left {
    display: flex;
    align-items: baseline;
    gap: 12px;

    .page-title {
      font-size: 16px;
      font-weight: 600;
      color: var(--text-color-primary, var(--cs-text));
    }

    .data-count {
      font-size: 13px;
      color: var(--text-color-secondary, var(--cs-muted));
    }
  }
}

.search-bar {
  display: flex;
  gap: 12px;
  margin-bottom: 16px;
  flex-wrap: wrap;
}

.el-table {
  flex: 1;
}

.price-value {
  font-weight: 600;
  color: var(--text-color-primary, var(--cs-text));
}

.unit-text {
  font-size: 12px;
  color: var(--text-color-secondary, var(--cs-muted));
  margin-left: 2px;
}

.expand-content {
  min-height: 60px;
  padding: 12px 48px;
}

.chart-container {
  .chart-title {
    font-size: 13px;
    font-weight: 500;
    color: var(--text-color-secondary, var(--cs-muted));
    margin-bottom: 8px;
  }

  .chart-box {
    width: 100%;
    height: 260px;
  }
}
</style>
