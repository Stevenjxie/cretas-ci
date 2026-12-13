<script setup lang="ts">
import { CompatAlert, CompatButton, CompatCol, CompatDatePicker, CompatDescriptions, CompatDescriptionsItem, CompatDrawer, CompatForm, CompatFormItem, CompatOption, CompatRow, CompatSelect, CompatTable, CompatTableColumn, CompatTag } from '@/components/compat';
import { useCompatMessages } from '@/components/compat/messages';
const { ElMessage } = useCompatMessages();
import { useT } from '@/i18n-pilot/useT';
const { t } = useT();

/**
 * SP9-M5: 人效看板 — 达成率趋势 + 工序对比图表
 *
 * 后端:
 *   GET /{factoryId}/labor-efficiency/achievement-summary?startDate=&endDate=&productTypeId=
 *
 * @PriceSensitive: 达成率 % 与工时(分钟/人次) 是工作量指标，不脱敏。
 * 成本绝对值不在本页展示。
 */
import { ref, computed, onMounted, watch, nextTick } from 'vue';
import { useAuthStore } from '@/store/modules/auth';

import DateWindowFallbackNotice from '@/components/common/DateWindowFallbackNotice.vue';
import { resolveWindowWithFallback, type DateWindow } from '@/utils/dateWindowFallback';
import { Search } from '@element-plus/icons-vue';
import {
  getLaborAchievementSummary,
  getLaborStepBreakdown,
  type LaborAchievementSummaryDTO,
  type LaborStepBreakdownDTO,
  type LaborAchievementAlert,
} from '@/api/laborEfficiency';
import { get } from '@/api/request';
import ChartInsight from '@/views/smart-bi/components/ChartInsight.vue';
import {
  buildLaborProductInsight,
  buildLaborBatchInsight,
  buildLaborStepInsight,
} from '@/utils/chartPageInsights';

// Lazy-load ECharts to keep bundle small
let echarts: typeof import('echarts') | null = null;
async function loadECharts() {
  if (!echarts) {
    echarts = await import('echarts');
  }
  return echarts;
}

const authStore = useAuthStore();
const factoryId = computed(() => authStore.factoryId);

// ============================================================================
// 产品类型选项
// ============================================================================

interface ProductTypeOption {
  id: string;
  name: string;
}
const productTypes = ref<ProductTypeOption[]>([]);

async function loadProductTypes() {
  if (!factoryId.value) return;
  try {
    const res = await get<ProductTypeOption[]>(`/${factoryId.value}/product-types/active`);
    if (res.success && res.data) productTypes.value = res.data;
  } catch {
    // non-blocking
  }
}

// ============================================================================
// 查询条件
// ============================================================================

// 默认近30天 — 用 sv-SE locale 得到本地时区的 YYYY-MM-DD，避免 UTC 偏移在 UTC+8 凌晨给出昨天的日期
function defaultDateRange(): [string, string] {
  const end = new Date();
  const start = new Date();
  start.setDate(start.getDate() - 30);
  const fmt = (d: Date) => d.toLocaleDateString('sv-SE'); // YYYY-MM-DD in local timezone
  return [fmt(start), fmt(end)];
}

const [defaultStart, defaultEnd] = defaultDateRange();
const dateRange = ref<[string, string]>([defaultStart, defaultEnd]);
const selectedProductTypeId = ref<string | null>(null);

// ============================================================================
// 数据
// ============================================================================

const summaryList = ref<LaborAchievementSummaryDTO[]>([]);
const loading = ref(false);
// 默认「近30天」没数据时回退到最近有数据的 30 天窗口并明示；用户可一键切回原窗口。
const windowNotice = ref('');
const windowFellBack = ref(false);
let originalWindow: DateWindow | null = null;

async function fetchSummary(w: DateWindow): Promise<LaborAchievementSummaryDTO[]> {
  const res = await getLaborAchievementSummary(factoryId.value, w.start, w.end, selectedProductTypeId.value || null);
  if (!res.success || !res.data) throw new Error(res.message || t('production.labor_efficiency_dashboard.text_d1d044826a45'));
  return res.data;
}

async function loadData(opts: { fallback?: boolean } = {}) {
  if (!factoryId.value) return;
  if (!dateRange.value?.[0] || !dateRange.value?.[1]) {
    ElMessage({ message: t('production.labor_efficiency_dashboard.message_4942666cbc6f'), type: 'warning', duration: 3000 });
    return;
  }
  loading.value = true;
  windowNotice.value = '';
  windowFellBack.value = false;
  try {
    const original: DateWindow = { start: dateRange.value[0], end: dateRange.value[1] };
    if (opts.fallback) {
      const outcome = await resolveWindowWithFallback({
        original, windowLabel: t('production.labor_efficiency_dashboard.text_c5f1c28c0d5f'), fetchWindow: fetchSummary,
        hasData: (rows) => rows.some((r) => (r.batchCount ?? 0) > 0),
      });
      summaryList.value = outcome.data;
      windowNotice.value = outcome.notice;
      windowFellBack.value = outcome.fellBack;
      if (outcome.fellBack) {
        originalWindow = outcome.originalWindow;
        dateRange.value = [outcome.window.start, outcome.window.end];
      }
    } else {
      summaryList.value = await fetchSummary(original);
    }
    await nextTick();
    renderCharts();
  } catch (e) {
    summaryList.value = [];
    ElMessage({ message: e instanceof Error && e.message ? e.message : t('production.labor_efficiency_dashboard.text_d1d044826a45'), type: 'error', duration: 0, showClose: true });
  } finally {
    loading.value = false;
  }
}

function restoreOriginalWindow() {
  if (!originalWindow) return;
  dateRange.value = [originalWindow.start, originalWindow.end];
  void loadData();
}

// ============================================================================
// ECharts 渲染
// ============================================================================

const achievementChartRef = ref<HTMLElement | null>(null);
const batchTrendChartRef = ref<HTMLElement | null>(null);

// Product summary rows (exclude the "全部产品" overall row for per-product chart)
const perProductRows = computed(() =>
  summaryList.value.filter(r => r.productTypeId !== null),
);

// 批次趋势图的数据源与上限（画图和分析共用）
const BATCH_CHART_CAP = 30;
const trendSourceRow = computed(() => summaryList.value.find(r => r.productTypeId === null) ?? summaryList.value[0]);

// 一图一分析（问题 40）：和各图同一份数据现算
const productInsight = computed(() => buildLaborProductInsight(
  perProductRows.value.map(r => ({ name: r.productName, rate: r.achievementRatePct ?? null, alert: r.achievementAlert })),
));
const batchInsight = computed(() => {
  const src = trendSourceRow.value;
  if (!src?.batchItems?.length) return null;
  return buildLaborBatchInsight(
    src.batchItems.slice(0, BATCH_CHART_CAP).map(b => ({ name: b.batchNumber, rate: b.achievementRatePct ?? null, alert: b.achievementAlert })),
    { shownCap: BATCH_CHART_CAP, totalBatches: src.batchItems.length, productName: src.productName },
  );
});
const stepInsight = computed(() => buildLaborStepInsight(
  (currentStepBreakdown.value?.steps ?? []).map(s => ({ name: s.processName, actual: s.actualWorkMinutes ?? null, planned: s.plannedWorkMinutes ?? null })),
));

async function renderCharts() {
  const ec = await loadECharts();

  // Chart 1: Per-product achievement rate bar chart
  if (achievementChartRef.value && perProductRows.value.length > 0) {
    const chart = ec.getInstanceByDom(achievementChartRef.value) ?? ec.init(achievementChartRef.value);
    const names = perProductRows.value.map(r => r.productName);
    const rates = perProductRows.value.map(r => r.achievementRatePct ?? null);
    const colors = perProductRows.value.map(r => alertColor(r.achievementAlert));

    chart.setOption({
      title: { text: t('production.labor_efficiency_dashboard.text_6062f12de596'), left: 0, textStyle: { fontSize: 14, color: '#303133' } },
      tooltip: {
        trigger: 'axis',
        formatter: (params: any) => {
          const p = params[0];
          return t('production.labor_efficiency_dashboard.text_09c16d550163', [p.name, p.value != null ? p.value.toFixed(2) + '%' : t('production.labor_efficiency_dashboard.text_80a57e03f071')]);
        },
      },
      grid: { left: 40, right: 20, bottom: 40, top: 50, containLabel: true },
      xAxis: { type: 'category', data: names, axisLabel: { rotate: 30, fontSize: 12 } },
      yAxis: {
        type: 'value',
        name: t('production.labor_efficiency_dashboard.text_1ce454155cd1'),
        axisLabel: { formatter: '{value}%' },
        splitLine: { lineStyle: { type: 'dashed' } },
      },
      series: [
        {
          type: 'bar',
          data: rates.map((v, i) => ({
            value: v,
            itemStyle: { color: colors[i] },
          })),
          label: {
            show: true,
            position: 'top',
            formatter: (p: any) => (p.value != null ? p.value.toFixed(1) + '%' : '—'),
          },
          barMaxWidth: 60,
        },
      ],
      // Reference lines: 75% (BELOW threshold) and 150% (ABOVE threshold)
      markLine: {
        data: [{ yAxis: 75, name: t('production.labor_efficiency_dashboard.text_e3828cbe5091') }, { yAxis: 150, name: t('production.labor_efficiency_dashboard.text_c105ec73842d') }],
      },
    });
  }

  // Chart 2: Batch-level trend for the first summary row (or overall row)
  const trendSource = trendSourceRow.value;
  if (batchTrendChartRef.value && trendSource?.batchItems?.length) {
    const chart = ec.getInstanceByDom(batchTrendChartRef.value) ?? ec.init(batchTrendChartRef.value);
    const items = trendSource.batchItems.slice(0, BATCH_CHART_CAP); // cap display at 30 batches
    const batchNums = items.map(b => b.batchNumber);
    const rates = items.map(b => b.achievementRatePct ?? null);

    chart.setOption({
      title: {
        text: t('production.labor_efficiency_dashboard.text_aabdf3ba4488', [trendSource.productName]),
        left: 0,
        textStyle: { fontSize: 14, color: '#303133' },
      },
      tooltip: {
        trigger: 'axis',
        formatter: (params: any) => {
          const p = params[0];
          return t('production.labor_efficiency_dashboard.text_09c16d550163', [p.name, p.value != null ? p.value.toFixed(2) + '%' : t('production.labor_efficiency_dashboard.text_80a57e03f071')]);
        },
      },
      grid: { left: 40, right: 20, bottom: 50, top: 50, containLabel: true },
      xAxis: {
        type: 'category',
        data: batchNums,
        axisLabel: { rotate: 45, fontSize: 10 },
      },
      yAxis: {
        type: 'value',
        name: t('production.labor_efficiency_dashboard.text_1ce454155cd1'),
        axisLabel: { formatter: '{value}%' },
        splitLine: { lineStyle: { type: 'dashed' } },
      },
      series: [
        {
          type: 'line',
          data: rates,
          smooth: false,
          lineStyle: { color: '#5470c6' },
          itemStyle: { color: '#5470c6' },
          symbol: 'circle',
          symbolSize: 6,
          label: {
            show: rates.length <= 10,
            formatter: (p: any) => (p.value != null ? p.value.toFixed(1) + '%' : ''),
          },
          markLine: {
            data: [
              { yAxis: 75, lineStyle: { color: '#e6a23c', type: 'dashed' } },
              { yAxis: 150, lineStyle: { color: '#f56c6c', type: 'dashed' } },
            ],
            label: { formatter: (p: any) => p.yAxis + '%' },
          },
        },
      ],
    });
  }
}

// ============================================================================
// Step-breakdown 抽屉
// ============================================================================

const stepDrawerVisible = ref(false);
const stepBreakdownLoading = ref(false);
const currentStepBreakdown = ref<LaborStepBreakdownDTO | null>(null);
const stepChartRef = ref<HTMLElement | null>(null);

async function openStepBreakdown(batchId: number, batchNumber: string) {
  if (!factoryId.value) return;
  stepDrawerVisible.value = true;
  stepBreakdownLoading.value = true;
  currentStepBreakdown.value = null;
  try {
    const res = await getLaborStepBreakdown(factoryId.value, batchId);
    if (res.success && res.data) {
      currentStepBreakdown.value = res.data;
      await nextTick();
      renderStepChart();
    } else {
      ElMessage({ message: res.message || t('production.labor_efficiency_dashboard.text_d1d044826a45'), type: 'error', duration: 0, showClose: true });
    }
  } catch {
    ElMessage({ message: t('production.labor_efficiency_dashboard.message_88c035ff99b6'), type: 'error', duration: 0, showClose: true });
  } finally {
    stepBreakdownLoading.value = false;
  }
}

async function renderStepChart() {
  if (!stepChartRef.value || !currentStepBreakdown.value?.steps?.length) return;
  const ec = await loadECharts();
  const chart = ec.getInstanceByDom(stepChartRef.value) ?? ec.init(stepChartRef.value);
  const steps = currentStepBreakdown.value.steps;
  const names = steps.map(s => s.processName);
  const actual = steps.map(s => s.actualWorkMinutes ?? null);
  const planned = steps.map(s => s.plannedWorkMinutes ?? null);

  chart.setOption({
    title: { text: t('production.labor_efficiency_dashboard.text_9915ace9eb59'), left: 0, textStyle: { fontSize: 13 } },
    legend: { right: 0, top: 0 },
    tooltip: { trigger: 'axis' },
    grid: { left: 40, right: 20, bottom: 40, top: 50, containLabel: true },
    xAxis: { type: 'category', data: names },
    yAxis: { type: 'value', name: t('production.labor_efficiency_dashboard.text_79dd8662d4e2'), axisLabel: { formatter: '{value}min' } },
    series: [
      {
        name: t('production.labor_efficiency_dashboard.text_fc0846a50434'),
        type: 'bar',
        data: actual,
        itemStyle: { color: '#5470c6' },
        label: { show: true, position: 'top', formatter: (p: any) => p.value != null ? p.value + 'm' : '—' },
        barMaxWidth: 40,
      },
      {
        name: t('production.labor_efficiency_dashboard.text_4a3042cbe3d0'),
        type: 'bar',
        data: planned,
        itemStyle: { color: '#91cc75' },
        label: { show: true, position: 'top', formatter: (p: any) => p.value != null ? p.value + 'm' : '—' },
        barMaxWidth: 40,
      },
    ],
  });
}

// ============================================================================
// 格式化工具
// ============================================================================

function fmtMin(minutes: number | null | undefined): string {
  if (minutes == null) return '—';
  if (minutes < 60) return t('production.labor_efficiency_dashboard.text_90b42904a41d', [minutes]);
  const h = Math.floor(minutes / 60);
  const m = minutes % 60;
  return m > 0 ? `${h}h${m}m` : `${h}h`;
}

function fmtPct(v: number | null | undefined): string {
  if (v == null) return '—';
  return `${v.toFixed(2)}%`;
}

function alertTagType(alert: LaborAchievementAlert | null): string {
  if (alert === 'ABOVE_ALERT') return 'danger';
  if (alert === 'BELOW_ALERT') return 'warning';
  if (alert === 'OK') return 'success';
  return 'info';
}

function alertLabel(alert: LaborAchievementAlert | null): string {
  if (alert === 'ABOVE_ALERT') return t('production.labor_efficiency_dashboard.text_788e8e3c20f1');
  if (alert === 'BELOW_ALERT') return t('production.labor_efficiency_dashboard.text_8fccd12bc511');
  if (alert === 'OK') return t('production.labor_efficiency_dashboard.text_296de0e31f8c');
  return '—';
}

function alertColor(alert: LaborAchievementAlert | null | undefined): string {
  if (alert === 'ABOVE_ALERT') return '#f56c6c';
  if (alert === 'BELOW_ALERT') return '#e6a23c';
  return '#67c23a';
}

function achievementRateClass(rate: number | null, alert: LaborAchievementAlert | null): string {
  if (rate == null) return 'text-muted';
  if (alert === 'ABOVE_ALERT') return 'text-critical';
  if (alert === 'BELOW_ALERT') return 'text-warning';
  return 'text-normal';
}

// ============================================================================
// 初始化
// ============================================================================

watch(() => t('production.labor_efficiency_dashboard.text_6062f12de596'), () => {
  if (summaryList.value.length) void renderCharts();
  if (stepChartRef.value) void renderStepChart();
});

onMounted(async () => {
  await loadProductTypes();
  await loadData({ fallback: true });
});
</script>

<template>
  <div class="labor-dashboard-page">
    <div class="page-header">
      <h2 class="title">{{ t('production.labor_efficiency_dashboard.text_7f62eb708db7') }}</h2>
      <span class="subtitle">{{ t('production.labor_efficiency_dashboard.text_46bda55f3d44') }}</span>
    </div>

    <CompatAlert
      type="info"
      :closable="false"
      :title="t('production.labor_efficiency_dashboard.title_9264ea380d27')"
      style="margin-bottom: 16px"
    />

    <DateWindowFallbackNotice :notice="windowNotice" :fell-back="windowFellBack" @restore="restoreOriginalWindow" />

    <!-- 查询条件 -->
    <UCard  class="filter-card">
      <CompatForm inline>
        <CompatFormItem :label="t('production.labor_efficiency_dashboard.label_c95ff6b50078')">
          <CompatDatePicker
            v-model="dateRange"
            type="daterange"
            :range-separator="t('production.labor_efficiency_dashboard.text_65edbf9f1c67')"
            :start-placeholder="t('production.labor_efficiency_dashboard.start_placeholder_760506491eef')"
            :end-placeholder="t('production.labor_efficiency_dashboard.end_placeholder_895cd52fbbb6')"
            value-format="YYYY-MM-DD"
            style="width: 260px"
          />
        </CompatFormItem>
        <CompatFormItem :label="t('production.labor_efficiency_dashboard.label_aea82737cc01')">
          <CompatSelect
            v-model="selectedProductTypeId"
            clearable
            :placeholder="t('production.labor_efficiency_dashboard.placeholder_474fdad251a8')"
            style="width: 200px"
          >
            <CompatOption
              v-for="pt in productTypes"
              :key="pt.id"
              :label="pt.name"
              :value="pt.id"
            />
          </CompatSelect>
        </CompatFormItem>
        <CompatFormItem>
          <CompatButton type="primary" :icon="Search" :loading="loading" @click="loadData()">
            {{ t('production.labor_efficiency_dashboard.action_bcd6771e08ec') }}
          </CompatButton>
        </CompatFormItem>
      </CompatForm>
    </UCard>

    <!-- 汇总卡片 -->
    <CompatRow :gutter="12" v-loading="loading" style="margin-bottom: 16px">
      <CompatCol
        v-for="row in summaryList"
        :key="row.productTypeId ?? 'overall'"
        :span="summaryList.length <= 2 ? 12 : summaryList.length <= 3 ? 8 : 6"
        :xs="24"
        :sm="12"
      >
        <UCard
          
          class="summary-card"
          :class="{
            'card-critical': row.achievementAlert === 'ABOVE_ALERT',
            'card-warning': row.achievementAlert === 'BELOW_ALERT',
            'card-ok': row.achievementAlert === 'OK',
          }"
        >
          <div class="card-title">{{ row.productName }}</div>
          <div
            class="card-rate"
            :class="achievementRateClass(row.achievementRatePct, row.achievementAlert)"
          >
            {{ fmtPct(row.achievementRatePct) }}
          </div>
          <div class="card-meta">
            <span>{{ t('production.labor_efficiency_dashboard.text_afd709972aeb') }} {{ fmtMin(row.totalActualWorkMinutes) }}</span>
            <span class="divider">|</span>
            <span>{{ t('production.labor_efficiency_dashboard.text_a6521845d394') }} {{ fmtMin(row.totalPlannedWorkMinutes) }}</span>
            <span class="divider">|</span>
            <span>{{ row.batchCount }} {{ t('production.labor_efficiency_dashboard.text_3c7d528881fd') }}</span>
          </div>
          <div class="card-alert">
            <CompatTag v-if="row.achievementAlert" :type="alertTagType(row.achievementAlert)" size="small">
              {{ alertLabel(row.achievementAlert) }}
            </CompatTag>
            <span v-else class="text-muted" style="font-size: 12px">{{ t('production.labor_efficiency_dashboard.text_cf735b9d9ef6') }}</span>
          </div>
        </UCard>
      </CompatCol>
    </CompatRow>

    <!-- ECharts: 产品达成率对比 + 批次趋势 -->
    <CompatRow :gutter="16" v-if="summaryList.length > 0 && !loading">
      <CompatCol :span="12" :xs="24">
        <UCard  class="chart-card">
          <div ref="achievementChartRef" style="height: 300px" />
          <ChartInsight :insight="productInsight" depth="detailed" data-testid="labor-insight-product" />
        </UCard>
      </CompatCol>
      <CompatCol :span="12" :xs="24">
        <UCard  class="chart-card">
          <div ref="batchTrendChartRef" style="height: 300px" />
          <ChartInsight :insight="batchInsight" depth="detailed" data-testid="labor-insight-batch" />
        </UCard>
      </CompatCol>
    </CompatRow>

    <!-- 批次明细表 -->
    <el-card shadow="never" v-loading="loading" class="data-card">
      <template #header>
        <span>{{ t('production.labor_efficiency_dashboard.text_3c6e65d7fb94') }}</span>
      </template>
      <template v-for="summary in summaryList" :key="summary.productTypeId ?? 'overall'">
        <div v-if="summary.batchItems && summary.batchItems.length > 0">
          <div class="product-group-header">{{ summary.productName }}</div>
          <CompatTable
            :data="summary.batchItems"
            size="small"
            stripe
            style="margin-bottom: 16px"
          >
            <CompatTableColumn prop="batchNumber" :label="t('production.labor_efficiency_dashboard.label_cb5386f1a98a')" min-width="160" />
            <CompatTableColumn prop="productName" :label="t('production.labor_efficiency_dashboard.label_aea82737cc01')" min-width="120" />
            <CompatTableColumn :label="t('production.labor_efficiency_dashboard.label_fc0846a50434')" align="right" min-width="100">
              <template #default="{ row }">{{ fmtMin(row.actualWorkMinutes) }}</template>
            </CompatTableColumn>
            <CompatTableColumn :label="t('production.labor_efficiency_dashboard.label_4a3042cbe3d0')" align="right" min-width="100">
              <template #default="{ row }">{{ fmtMin(row.plannedWorkMinutes) }}</template>
            </CompatTableColumn>
            <CompatTableColumn :label="t('production.labor_efficiency_dashboard.label_49e919c691e4')" align="right" min-width="100">
              <template #default="{ row }">
                <span :class="achievementRateClass(row.achievementRatePct, row.achievementAlert)">
                  {{ fmtPct(row.achievementRatePct) }}
                </span>
              </template>
            </CompatTableColumn>
            <CompatTableColumn :label="t('production.labor_efficiency_dashboard.label_6320b4a8722a')" align="center" min-width="100">
              <template #default="{ row }">
                <CompatTag v-if="row.achievementAlert" :type="alertTagType(row.achievementAlert)" size="small">
                  {{ alertLabel(row.achievementAlert) }}
                </CompatTag>
                <span v-else class="text-muted">—</span>
              </template>
            </CompatTableColumn>
          </CompatTable>
        </div>
      </template>
      <UEmpty
        v-if="!loading && summaryList.length === 0"
        :description="t('production.labor_efficiency_dashboard.description_752af77450f8')"
      />
    </el-card>

    <!-- Step-breakdown 抽屉 -->
    <CompatDrawer
      v-model="stepDrawerVisible"
      :title="t('production.labor_efficiency_dashboard.title_c31a9384ae55')"
      size="640px"
      direction="rtl"
    >
      <div v-loading="stepBreakdownLoading">
        <template v-if="currentStepBreakdown">
          <div class="drawer-subtitle">
            {{ t('production.labor_efficiency_dashboard.text_efa545ae17e8') }} {{ currentStepBreakdown.batchNumber }} — {{ currentStepBreakdown.productName }}
          </div>
          <CompatDescriptions :column="3" size="small" border style="margin-bottom: 16px">
            <CompatDescriptionsItem :label="t('production.labor_efficiency_dashboard.label_c8b47cac9fe2')">
              {{ fmtMin(currentStepBreakdown.totalActualWorkMinutes) }}
            </CompatDescriptionsItem>
            <CompatDescriptionsItem :label="t('production.labor_efficiency_dashboard.label_106ea4b03bbc')">
              {{ fmtMin(currentStepBreakdown.totalPlannedWorkMinutes) }}
            </CompatDescriptionsItem>
            <CompatDescriptionsItem :label="t('production.labor_efficiency_dashboard.label_b912cbb1e29a')">
              <span :class="achievementRateClass(currentStepBreakdown.overallAchievementRatePct, currentStepBreakdown.overallAchievementAlert)">
                {{ fmtPct(currentStepBreakdown.overallAchievementRatePct) }}
              </span>
            </CompatDescriptionsItem>
          </CompatDescriptions>

          <!-- Step 工时对比图 -->
          <div ref="stepChartRef" style="height: 220px; margin-bottom: 8px" />
          <ChartInsight :insight="stepInsight" depth="detailed" style="margin-bottom: 16px" data-testid="labor-insight-step" />

          <!-- Step 明细表 -->
          <CompatTable :data="currentStepBreakdown.steps" size="small" border>
            <CompatTableColumn prop="processName" :label="t('production.labor_efficiency_dashboard.label_648cd106a0b7')" min-width="120" />
            <CompatTableColumn :label="t('production.labor_efficiency_dashboard.label_fc0846a50434')" align="right" min-width="90">
              <template #default="{ row }">{{ fmtMin(row.actualWorkMinutes) }}</template>
            </CompatTableColumn>
            <CompatTableColumn :label="t('production.labor_efficiency_dashboard.label_136784a3efa0')" align="right" min-width="70">
              <template #default="{ row }">{{ row.actualWorkers ?? '—' }}</template>
            </CompatTableColumn>
            <CompatTableColumn :label="t('production.labor_efficiency_dashboard.label_4a3042cbe3d0')" align="right" min-width="90">
              <template #default="{ row }">{{ fmtMin(row.plannedWorkMinutes) }}</template>
            </CompatTableColumn>
            <CompatTableColumn :label="t('production.labor_efficiency_dashboard.label_49e919c691e4')" align="right" min-width="90">
              <template #default="{ row }">
                <span :class="achievementRateClass(row.achievementRatePct, row.achievementAlert)">
                  {{ fmtPct(row.achievementRatePct) }}
                </span>
              </template>
            </CompatTableColumn>
            <CompatTableColumn :label="t('production.labor_efficiency_dashboard.label_6320b4a8722a')" align="center" min-width="90">
              <template #default="{ row }">
                <CompatTag v-if="row.achievementAlert" :type="alertTagType(row.achievementAlert)" size="small">
                  {{ alertLabel(row.achievementAlert) }}
                </CompatTag>
                <span v-else class="text-muted">—</span>
              </template>
            </CompatTableColumn>
            <CompatTableColumn :label="t('production.labor_efficiency_dashboard.label_99e3cc8f800c')" align="right" min-width="120">
              <template #default="{ row }">
                {{ row.laborCost != null ? `¥${row.laborCost.toFixed(2)}` : '—' }}
              </template>
            </CompatTableColumn>
          </CompatTable>
        </template>
      </div>
    </CompatDrawer>
  </div>
</template>

<style scoped>
.labor-dashboard-page {
  padding: 20px;
}
.page-header {
  display: flex;
  align-items: baseline;
  gap: 12px;
  margin-bottom: 16px;
}
.page-header .title {
  font-size: 20px;
  font-weight: 600;
  margin: 0;
  color: var(--cs-text);
}
.page-header .subtitle {
  font-size: 13px;
  color: var(--cs-muted);
}
.filter-card {
  margin-bottom: 16px;
}
.chart-card {
  margin-bottom: 16px;
}
.data-card {
  margin-bottom: 16px;
}
.summary-card {
  margin-bottom: 12px;
}
.card-title {
  font-size: 14px;
  font-weight: 600;
  color: var(--cs-muted);
  margin-bottom: 8px;
}
.card-rate {
  font-size: 28px;
  font-weight: 700;
  margin-bottom: 6px;
}
.card-meta {
  font-size: 12px;
  color: var(--cs-muted);
  margin-bottom: 6px;
}
.card-meta .divider {
  margin: 0 6px;
  color: var(--cs-border);
}
.card-alert {
  min-height: 22px;
}
.product-group-header {
  font-size: 13px;
  font-weight: 600;
  color: var(--cs-muted);
  padding: 4px 0 8px;
  border-bottom: 1px solid var(--cs-border);
  margin-bottom: 8px;
}
.drawer-subtitle {
  font-size: 14px;
  font-weight: 600;
  color: var(--cs-text);
  margin-bottom: 12px;
}
.text-critical {
  color: var(--cs-danger);
  font-weight: 600;
}
.text-warning {
  color: var(--cs-warning);
  font-weight: 600;
}
.text-normal {
  color: var(--cs-success);
}
.text-muted {
  color: #c0c4cc;
}
</style>
