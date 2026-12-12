<script setup lang="ts">
/**
 * 平台工作区 · 客户驾驶舱（只读）。
 *
 * 平台账号选一个工厂，用自己的登录身份读那个工厂的经营驾驶舱。只有读：没有编辑、上传、AI 写入、
 * 下钻改数的入口；也不进入「工厂只读查看」模式（那个模式按 2026-12-11 的裁定不含驾驶舱）。
 * 采购分区不展示：平台看客户驾驶舱不显示采购金额。
 */
import { computed, onMounted, ref, watch } from 'vue';
import { useT } from '@/i18n-pilot/useT';
import { listPlatformFactories, type PlatformFactory } from '@/api/platformFactoryMenus';
import {
  getCustomerDashboard,
  type CustomerDashboardPayload,
  type CustomerDashboardPeriod,
} from '@/api/platformCustomerDashboard';
import { buildCustomerDashboardView, formatExact, type RankingView, type SectionKey } from './customerDashboardView';
import PlatformDashboardChart from './PlatformDashboardChart.vue';
import CostStructureSection from './CostStructureSection.vue';

const { t } = useT();

const PERIODS: readonly CustomerDashboardPeriod[] = ['month', 'quarter', 'year'];
const RANKING_LABEL_KEYS: Record<string, string> = {
  department: 'smartbi.platformDashboard.ranking.department',
  region: 'smartbi.platformDashboard.ranking.region',
  top_stores: 'smartbi.platformDashboard.ranking.topStores',
  salesperson: 'smartbi.platformDashboard.ranking.salesperson',
  expiring: 'smartbi.platformDashboard.ranking.expiring',
  aging: 'smartbi.platformDashboard.ranking.aging',
  overdue_customers: 'smartbi.platformDashboard.ranking.overdueCustomers',
};

const factories = ref<PlatformFactory[]>([]);
const selectedFactoryId = ref('');
const period = ref<CustomerDashboardPeriod>('month');
const dashboard = ref<CustomerDashboardPayload | null>(null);
const loadingFactories = ref(false);
const loadingDashboard = ref(false);
const factoriesFailed = ref('');
const dashboardFailed = ref('');
let loadSequence = 0;

const view = computed(() => (dashboard.value ? buildCustomerDashboardView(dashboard.value) : null));
const isEmpty = computed(() => !!view.value && view.value.sections.length === 0
  && view.value.rankings.length === 0 && !view.value.costStructure);
const selectedFactory = computed(() => factories.value.find((factory) => factory.id === selectedFactoryId.value) || null);
const rangeText = computed(() => {
  const start = dashboard.value?.startDate;
  const end = dashboard.value?.endDate;
  return start && end ? t('smartbi.platformDashboard.range', { start, end }) : '';
});
const errorText = computed(() => {
  if (factoriesFailed.value) return t('smartbi.platformDashboard.error.factories', { reason: factoriesFailed.value });
  if (dashboardFailed.value) return t('smartbi.platformDashboard.error.dashboard', { reason: dashboardFailed.value });
  return '';
});

function sectionTitle(key: SectionKey): string {
  return t(`smartbi.platformDashboard.section.${key}`);
}

function rankingTitle(ranking: RankingView): string {
  const key = RANKING_LABEL_KEYS[ranking.key];
  return key ? t(key) : ranking.key;
}

function amountText(value: number | null): string {
  return formatExact(value) ?? t('smartbi.platformDashboard.notShown');
}

function reasonOf(error: unknown): string {
  return error instanceof Error && error.message ? error.message : t('smartbi.platformDashboard.error.unknown');
}

async function loadFactories(): Promise<void> {
  loadingFactories.value = true;
  factoriesFailed.value = '';
  try {
    factories.value = await listPlatformFactories();
  } catch (error) {
    factories.value = [];
    factoriesFailed.value = reasonOf(error);
  } finally {
    loadingFactories.value = false;
  }
}

async function loadDashboard(): Promise<void> {
  const sequence = ++loadSequence;
  const factoryId = selectedFactoryId.value;
  dashboard.value = null;
  dashboardFailed.value = '';
  if (!factoryId) {
    loadingDashboard.value = false;
    return;
  }
  loadingDashboard.value = true;
  try {
    const response = await getCustomerDashboard(factoryId, period.value);
    if (sequence !== loadSequence) return;
    if (!response.success || !response.data) {
      throw new Error(response.message || t('smartbi.platformDashboard.error.unknown'));
    }
    dashboard.value = response.data;
  } catch (error) {
    if (sequence !== loadSequence) return;
    // 读失败就显示失败，不拿上一家工厂或空数据顶替。
    dashboard.value = null;
    dashboardFailed.value = reasonOf(error);
  } finally {
    if (sequence === loadSequence) loadingDashboard.value = false;
  }
}

watch([selectedFactoryId, period], () => { void loadDashboard(); });
onMounted(() => { void loadFactories(); });
</script>

<template>
  <div class="platform-customer-dashboard page-container" data-testid="platform-customer-dashboard">
    <div class="page-header">
      <div>
        <h2>
          {{ t('smartbi.platformDashboard.title') }}
          <el-tag type="info" size="small" class="read-only-tag" data-testid="read-only-tag">
            {{ t('smartbi.platformDashboard.readOnly') }}
          </el-tag>
        </h2>
        <p>{{ t('smartbi.platformDashboard.subtitle') }}</p>
      </div>
    </div>

    <div class="toolbar">
      <el-select
        v-model="selectedFactoryId"
        filterable
        class="factory-picker"
        data-testid="factory-picker"
        :loading="loadingFactories"
        :placeholder="t('smartbi.platformDashboard.factoryPlaceholder')"
        :aria-label="t('smartbi.platformDashboard.factoryPlaceholder')"
        :no-data-text="t('smartbi.platformDashboard.noFactories')"
      >
        <el-option
          v-for="factory in factories"
          :key="factory.id"
          :label="`${factory.name} · ${factory.id}`"
          :value="factory.id"
        />
      </el-select>
      <el-radio-group v-model="period" :aria-label="t('smartbi.platformDashboard.periodLabel')" data-testid="period-picker">
        <el-radio-button v-for="item in PERIODS" :key="item" :value="item">
          {{ t(`smartbi.platformDashboard.period.${item}`) }}
        </el-radio-button>
      </el-radio-group>
      <el-button
        data-testid="reload"
        :disabled="!selectedFactoryId"
        :loading="loadingDashboard"
        @click="loadDashboard"
      >
        {{ t('smartbi.platformDashboard.reload') }}
      </el-button>
    </div>

    <el-alert
      v-if="errorText"
      type="error"
      show-icon
      :closable="false"
      class="state-block"
      data-testid="dashboard-error"
      :title="errorText"
    />
    <el-empty
      v-else-if="!selectedFactoryId"
      class="state-block"
      data-testid="pick-factory"
      :description="t('smartbi.platformDashboard.pickFactory')"
    />
    <el-skeleton v-else-if="loadingDashboard" :rows="8" animated class="state-block" />
    <el-empty
      v-else-if="isEmpty"
      class="state-block"
      data-testid="dashboard-empty"
      :description="t('smartbi.platformDashboard.empty')"
    />

    <template v-else-if="view">
      <div class="context-line" data-testid="dashboard-context">
        <strong>{{ selectedFactory?.name || selectedFactoryId }}</strong>
        <span>{{ selectedFactoryId }}</span>
        <span v-if="rangeText">{{ rangeText }}</span>
        <span class="purchase-note">{{ t('smartbi.platformDashboard.purchaseNote') }}</span>
      </div>

      <section
        v-for="section in view.sections"
        :key="section.key"
        class="dashboard-section"
        :data-testid="`section-${section.key}`"
      >
        <h3>{{ sectionTitle(section.key) }}</h3>

        <div v-if="section.kpis.length" class="kpi-row">
          <div v-for="kpi in section.kpis" :key="kpi.key" class="kpi-card" :data-testid="`kpi-${kpi.key}`">
            <span class="kpi-title">{{ kpi.title }}</span>
            <span class="kpi-value">
              {{ kpi.value ?? t('smartbi.platformDashboard.notShown') }}
              <small v-if="kpi.value !== null && kpi.unit">{{ kpi.unit }}</small>
            </span>
          </div>
        </div>

        <div v-if="section.charts.length" class="chart-grid">
          <el-card
            v-for="chart in section.charts"
            :key="chart.key"
            shadow="never"
            class="chart-card"
            :data-testid="`chart-${chart.key}`"
          >
            <template #header><span class="card-title">{{ chart.title }}</span></template>
            <PlatformDashboardChart :chart="chart" />
            <div class="chart-table-wrap">
              <table class="chart-table">
                <thead>
                  <tr>
                    <th scope="col">{{ t('smartbi.platformDashboard.table.item') }}</th>
                    <th v-for="series in chart.series" :key="series.name" scope="col" class="numeric">{{ series.name }}</th>
                  </tr>
                </thead>
                <tbody>
                  <tr v-for="(label, rowIndex) in chart.labels" :key="`${label}-${rowIndex}`">
                    <th scope="row">{{ label }}</th>
                    <td v-for="series in chart.series" :key="series.name" class="numeric">
                      {{ amountText(series.values[rowIndex] ?? null) }}
                    </td>
                  </tr>
                </tbody>
              </table>
            </div>
          </el-card>
        </div>

        <div v-if="section.rankings.length" class="ranking-grid">
          <el-card
            v-for="ranking in section.rankings"
            :key="ranking.key"
            shadow="never"
            class="ranking-card"
            :data-testid="`ranking-${section.key}-${ranking.key}`"
          >
            <template #header><span class="card-title">{{ rankingTitle(ranking) }}</span></template>
            <ol class="ranking-list">
              <li v-for="row in ranking.rows" :key="`${row.rank}-${row.name}`">
                <span class="ranking-name">{{ row.rank }}. {{ row.name }}</span>
                <span class="numeric">{{ amountText(row.value) }}</span>
              </li>
            </ol>
          </el-card>
        </div>
      </section>

      <CostStructureSection v-if="view.costStructure" :cost="view.costStructure" />

      <section v-if="view.rankings.length" class="dashboard-section" data-testid="section-rankings">
        <h3>{{ t('smartbi.platformDashboard.section.rankings') }}</h3>
        <div class="ranking-grid">
          <el-card
            v-for="ranking in view.rankings"
            :key="ranking.key"
            shadow="never"
            class="ranking-card"
            :data-testid="`ranking-overall-${ranking.key}`"
          >
            <template #header><span class="card-title">{{ rankingTitle(ranking) }}</span></template>
            <ol class="ranking-list">
              <li v-for="row in ranking.rows" :key="`${row.rank}-${row.name}`">
                <span class="ranking-name">{{ row.rank }}. {{ row.name }}</span>
                <span class="numeric">{{ amountText(row.value) }}</span>
              </li>
            </ol>
          </el-card>
        </div>
      </section>
    </template>
  </div>
</template>

<style lang="scss" scoped>
.page-container { padding: 20px; }
.page-header { margin-bottom: 16px; }
h2 { display: flex; align-items: center; gap: 8px; margin: 0 0 6px; color: #1A2332; }
.page-header p { margin: 0; color: #7A8599; }
.toolbar { display: flex; flex-wrap: wrap; align-items: center; gap: 12px; margin-bottom: 16px; }
.factory-picker { width: 320px; max-width: 100%; }
.state-block { margin-bottom: 16px; }
.context-line { display: flex; flex-wrap: wrap; align-items: baseline; gap: 12px; margin-bottom: 16px; color: #7A8599; font-size: 13px; }
.context-line strong { color: #1A2332; font-size: 16px; }
.purchase-note { margin-left: auto; }
.dashboard-section { margin-bottom: 24px; }
.dashboard-section h3 { margin: 0 0 12px; color: #1A2332; font-size: 16px; }
.kpi-row { display: grid; grid-template-columns: repeat(auto-fit, minmax(180px, 1fr)); gap: 12px; margin-bottom: 12px; }
.kpi-card { display: flex; flex-direction: column; gap: 6px; padding: 14px; border: 1px solid #EDF2F7; border-radius: 10px; background: #fff; }
.kpi-title { color: #7A8599; font-size: 13px; }
.kpi-value { color: #1A2332; font-size: 22px; font-weight: 600; font-variant-numeric: tabular-nums; }
.kpi-value small { margin-left: 4px; color: #7A8599; font-size: 12px; font-weight: 400; }
.chart-grid { display: grid; grid-template-columns: repeat(auto-fit, minmax(420px, 1fr)); gap: 12px; margin-bottom: 12px; }
.chart-card, .ranking-card { border-radius: 10px; }
.card-title { font-weight: 600; }
.chart-table-wrap { max-height: 220px; margin-top: 8px; overflow: auto; }
.chart-table { width: 100%; border-collapse: collapse; font-size: 13px; }
.chart-table th, .chart-table td { padding: 6px 8px; border-bottom: 1px solid #EDF2F7; text-align: left; white-space: nowrap; }
.chart-table thead th { position: sticky; top: 0; background: #F7F9FC; color: #7A8599; font-weight: 500; }
.chart-table tbody th { color: #1A2332; font-weight: 400; }
.numeric { text-align: right !important; font-variant-numeric: tabular-nums; }
.ranking-grid { display: grid; grid-template-columns: repeat(auto-fit, minmax(280px, 1fr)); gap: 12px; }
.ranking-list { display: flex; flex-direction: column; gap: 8px; margin: 0; padding: 0; list-style: none; }
.ranking-list li { display: flex; justify-content: space-between; gap: 12px; font-size: 13px; }
.ranking-name { color: #1A2332; }
@media (max-width: 900px) { .chart-grid { grid-template-columns: 1fr; } .purchase-note { margin-left: 0; } }
</style>
