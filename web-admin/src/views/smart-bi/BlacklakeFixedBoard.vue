<script setup lang="ts">
import { computed, defineAsyncComponent, inject, provide, ref, shallowRef, watch } from 'vue';
import { getExternalCost, getExternalProduction, type ExternalProductionOverview } from '@/api/smartbi/factoryGold';
import type { FactoryAnalysisPointFocus } from '@/api/smartbi/factory-analysis';
import { getReportComparison } from '@/api/externalIntegrations';
import { recentCalendarRange, toUtcDateString } from '@/utils/dateFormat';
import { localeDate } from '@/i18n/format';
import { useT } from '@/i18n-pilot/useT';
import BlacklakeFixedChart from './BlacklakeFixedChart.vue';
import BlacklakeCostAnalysis from '@/views/production-analytics/BlacklakeCostAnalysis.vue';
import CostLaborReview from '@/views/production-analytics/CostLaborReview.vue';
import {
  BLACKLAKE_MODULES, costAlertText, costAlerts, fixedBiSnapshot, formatBiValue, type FixedBiModule, type Period, type Snapshot,
} from './blacklakeFixedBi';
import { askAiKey, type AskAiRequest } from './chartFocus';
import { askAiSeed, synthesisItems } from './blacklakeBoardAi';
import { pageAiRegistryKey, usePageAiContexts } from './components/analysis/pageAiChat';
import AnalysisSummaryList from './components/analysis/AnalysisSummaryList.vue';
import { blacklakeSynthesis } from './blacklakeSynthesis';
import { chartGroup, chartGroups, chartsForModule, featuredCharts, issueValueChart } from './blacklakeChartGroups';

const props = defineProps<{ factoryId: string; module: FixedBiModule; defaultPeriod: Period | null; overview: ExternalProductionOverview | null }>();
const { t } = useT();
const FactoryAnalysisChat = defineAsyncComponent(() => import('./FactoryAnalysisChat.vue'));
const aiPanelOpen = ref(false);
const aiSeed = ref('');
const aiAutoSend = ref(false);
const aiPointFocus = shallowRef<FactoryAnalysisPointFocus>();
const aiSeedRevision = ref(0);
// Under PageAiChatHost the page's unified 「问 AI」 button opens this same drawer (B525); the header
// button is then a duplicate entry and is shown only where no host wraps the board.
const hasPageAiHost = inject(pageAiRegistryKey, null) !== null;
const expanded = ref<string[]>([]);
const history = shallowRef<NonNullable<Snapshot['production']>['rows']>([]);
const historyAvailable = ref(true);
const costTab = ref<'summary' | 'labor'>('summary');
const showingLabor = computed(() => props.module === 'cost' && costTab.value === 'labor');
const initialReviewPeriod = recentCalendarRange(30);
const dateRange = ref<Period | null>(null);
const current = shallowRef<Snapshot>({ production: null, cost: null });
const prior = shallowRef<Snapshot>({ production: null, cost: null });
const loaded = ref(false);
const errors = ref<Array<{ key: string; period: string }>>([]);
const compareError = ref(false);
const revision = ref(0);
const module = computed(() => BLACKLAKE_MODULES[props.module]);
const selection = computed(() => dateRange.value?.[0] && dateRange.value?.[1] ? dateRange.value : props.defaultPeriod);
const metrics = computed<readonly string[]>(() => module.value.metrics);
const costMetrics = ['cost', 'materials', 'issuePrice'];
const needsProduction = computed(() => metrics.value.some(metric => !costMetrics.includes(metric)) ||
  ['finance', 'cost', 'costVariance', 'costExceptions'].includes(props.module));
const needsCost = computed(() => metrics.value.some(metric => costMetrics.includes(metric)) || ['kpi', 'indicator', 'trend'].includes(props.module));
const snapshot = computed(() => fixedBiSnapshot(props.module === 'dashboard' ? 'factory' : props.module, current.value,
  conciseSynthesis.value.incomplete ? { production: null, cost: null } : prior.value));
const visibleCharts = computed(() => {
  const charts = chartsForModule(snapshot.value.charts, props.module);
  if (!['dashboard', 'factory', 'trend'].includes(props.module)) return charts;
  const daily = props.module === 'trend';
  const issues = (current.value.cost?.materialIssues ?? []).filter(row => !selection.value ||
    (row.issueDate >= selection.value[0] && row.issueDate <= selection.value[1]));
  const issue = issueValueChart(issues, daily,
    t(daily ? 'common.blacklakeFixed.synthesis.issueDaily' : 'common.blacklakeFixed.synthesis.issueTop'),
    t('common.blacklakeFixed.synthesis.issueBasis'), ({ total, peak, highest, missing }) => {
      const yuan = t('common.blacklakeFixed.chart.yuan');
      const text = t('common.blacklakeFixed.synthesis.issueFinding', { total: formatBiValue(total, yuan), peak, highest: formatBiValue(highest, yuan) });
      return missing > 0 ? text + t('common.blacklakeFixed.synthesis.issueMissing', { count: missing }) : text;
    });
  return issue ? [...(props.module === 'dashboard' ? charts.filter(c => chartGroup(c.key) !== 'issues') : charts), issue] : charts;
});
const featured = computed(() => featuredCharts(visibleCharts.value, props.module));
const isKpi = computed(() => ['kpi', 'indicator'].includes(props.module));
const isCost = computed(() => ['cost', 'costVariance', 'costExceptions'].includes(props.module));
const cards = computed(() => {
  const rows = current.value.production?.rows ?? [];
  const perUnit = (input: typeof rows, field: 'goodQty' | 'defectQty') => {
    const totals = new Map<string, number>();
    input.forEach(r => totals.set(r.unit, (totals.get(r.unit) ?? 0) + r[field]));
    return [...totals].map(([unit, value]) => `${value.toLocaleString(undefined, { maximumFractionDigits: 1 })} ${unit}`).join(' / ') || '—';
  };
  const finished = rows.filter(r => r.processName === '成品入库');
  const defectSteps = new Set(rows.filter(r => r.defectQty > 0).map(r => `${r.processName}\u0000${r.unit}`));
  const rates = [...new Set(rows.map(r => r.unit))].filter(Boolean).map(unit => {
    const same = rows.filter(r => r.unit === unit && defectSteps.has(`${r.processName}\u0000${r.unit}`));
    const good = same.reduce((n, r) => n + r.goodQty, 0), defect = same.reduce((n, r) => n + r.defectQty, 0);
    return good + defect ? `${unit}: ${(100 * defect / (good + defect)).toFixed(1)}%` : '';
  }).filter(Boolean).join(' / ');
  const summary = current.value.cost?.permissionMessage ? null : current.value.cost?.summary;
  return [
    ['finished', perUnit(finished, 'goodQty')], ['good', perUnit(rows, 'goodQty')],
    ['defect', rates || '—'],
    ['totalCost', summary?.totalCost == null ? '—' : formatBiValue(summary.totalCost, t('common.blacklakeFixed.chart.yuan'))],
    ['unitCost', summary?.unitCosts?.map(c => formatBiValue(c.cost, t('common.blacklakeFixed.chart.yuanPerUnit', { unit: c.unit }))).join(' / ') || '—'],
    ['issued', summary?.issuedMaterialCost == null ? '—' : formatBiValue(summary.issuedMaterialCost, t('common.blacklakeFixed.chart.yuan'))],
    ...['revenue', 'margin', 'oee', 'yield'].map(key => [key, t('common.blacklakeFixed.synthesis.notProvided')]),
  ];
});
const comparisonPeriod = computed<Period | null>(() => {
  if (!selection.value) return null;
  const start = new Date(`${selection.value[0]}T12:00:00`);
  const end = new Date(`${selection.value[1]}T12:00:00`);
  const days = Math.round((end.getTime() - start.getTime()) / 86400000) + 1;
  start.setDate(start.getDate() - 1);
  return recentCalendarRange(days, start);
});
const conciseSynthesis = computed(() => blacklakeSynthesis(current.value, props.overview, comparisonPeriod.value, t, history.value, historyAvailable.value));
const displayedFindings = computed(() => {
  const { findings, warning } = conciseSynthesis.value;
  if (!isCost.value || !warning) return isCost.value ? findings.slice(0, 2) : findings;
  return [...findings.filter(finding => finding !== warning).slice(0, 1), warning];
});
/** 综合分析 (B530): findings first, then notices and per-chart totals — one de-duplicated top-5 list. */
const summaryItems = computed(() => synthesisItems(displayedFindings.value, snapshot.value.notices, snapshot.value.charts));
const entryAlerts = computed(() => costAlerts(current.value.cost).map(costAlertText));

/** One 「问 AI」 drawer per page; a chart point or cost row opens it with its focus (B529). */
function openAi(request?: AskAiRequest) {
  aiSeed.value = request ? askAiSeed(request, t) : '';
  aiAutoSend.value = !!request;
  aiPointFocus.value = request?.pointFocus;
  const point = aiPointFocus.value;
  if (point && selection.value) {
    const [start, end] = selection.value;
    if (start <= point.date && point.date <= end && Date.parse(end) - Date.parse(start) < 366 * 86_400_000) {
      aiPointFocus.value = { ...point, comparisonStart: start, comparisonEnd: end };
    }
  }
  aiSeedRevision.value++;
  aiPanelOpen.value = true;
}
provide(askAiKey, openAi);

/**
 * 统一「问 AI」按钮 (PageAiChatHost, B525)：黑湖页不另起对话，按钮唤起上面同一个问数抽屉，
 * 只把当前页面 / 数据源 / 日期筛选作为问题开头预填 (不自动发送，数据范围不变、不加金额出口)。
 */
function pageSeed() {
  const [start, end] = selection.value ?? ['', ''];
  return t('common.blacklakeFixed.board.pageSeed', { page: t(module.value.titleKey), start: start || '—', end: end || '—' }).slice(0, 1000);
}
function openPageAi() {
  aiSeed.value = pageSeed();
  aiAutoSend.value = false;
  aiPointFocus.value = undefined;
  aiSeedRevision.value++;
  aiPanelOpen.value = true;
}
usePageAiContexts(() => t(module.value.titleKey), () => [{
  key: props.module,
  title: t(module.value.titleKey),
  dataSummary: '',
  dataScope: `${t('common.blacklakeFixed.source.blacklake')} ${selection.value?.join(' ~ ') ?? ''}`.trim(),
}], { onAsk: openPageAi });

watch(() => props.factoryId, () => {
  dateRange.value = null;
  compareError.value = false;
  costTab.value = 'summary';
}, { flush: 'sync' });
watch(() => props.module, () => { costTab.value = 'summary'; });
watch([() => props.factoryId, selection, comparisonPeriod, needsProduction, needsCost, revision],
  async ([factoryId, period, before, production, cost], _, onCleanup) => {
    let active = true;
    onCleanup(() => { active = false; });
    current.value = { production: null, cost: null };
    history.value = [];
    historyAvailable.value = true;
    prior.value = { production: null, cost: null };
    errors.value = [];
    loaded.value = !period || !before || (!production && !cost);
    if (loaded.value || !period || !before || !factoryId) return;

    async function load(window: Period, period: string) {
      const query = { factoryId, startDate: window[0], endDate: window[1] };
      const [p, c] = await Promise.allSettled([
        production ? getExternalProduction(query, false, true) : null,
        cost ? getExternalCost(query, true) : null,
      ]);
      const failed = (result: typeof p | typeof c) => result.status === 'rejected' || result.value?.success === false;
      const errors = [];
      if (failed(p)) errors.push({ key: 'common.blacklakeFixed.board.productionFailed', period });
      if (failed(c)) errors.push({ key: 'common.blacklakeFixed.board.costFailed', period });
      return {
        period: window,
        production: p.status === 'fulfilled' && p.value?.success ? p.value.data : null,
        cost: c.status === 'fulfilled' && c.value?.success ? c.value.data : null,
        errors,
      };
    }

    const historyStart = new Date(`${period[0]}T12:00:00Z`);
    historyStart.setUTCDate(historyStart.getUTCDate() - 90);
    const [now, previous, historical] = await Promise.all([
      load(period, 'common.blacklakeFixed.board.current'), load(before, 'common.blacklakeFixed.board.previous'),
      production ? getExternalProduction({ factoryId, startDate: toUtcDateString(historyStart), endDate: period[1] }, false, true).catch((): null => null) : null,
    ]);
    if (!active) return;
    current.value = now;
    history.value = historical?.success && historical.data ? historical.data.rows : now.production?.rows ?? [];
    historyAvailable.value = !production || !!(historical?.success && historical.data);
    prior.value = previous;
    errors.value = [...now.errors, ...previous.errors];
    loaded.value = true;
  }, { immediate: true, flush: 'sync' });

async function useComparisonPeriod() {
  compareError.value = false;
  const factory = props.factoryId;
  try {
    const response = await getReportComparison(factory, 'blacklake');
    if (factory !== props.factoryId) return;
    const comparison = response.data;
    if (!response.success || !comparison?.available || !comparison.from || !comparison.to) throw new Error();
    dateRange.value = [comparison.from, comparison.to];
  } catch {
    if (factory === props.factoryId) compareError.value = true;
  }
}

const collectedAt = computed(() => {
  const value = props.overview?.snapshotCollectedAt;
  return value ? localeDate(new Date(value), {
    dateStyle: 'medium', timeStyle: 'short', timeZone: 'Asia/Shanghai', hourCycle: 'h23',
  }) : t('common.blacklakeFixed.board.notSynced');
});
</script>

<template>
  <section class="blacklake-board" data-testid="blacklake-fixed-board" :aria-label="t(module.titleKey)">
    <header class="scope" data-tour="dashboard.kpi" data-tour-data="empty">
      <div data-tour="supply.overview"><h2 data-tour="supply.flow">{{ t(module.titleKey) }}</h2><p>{{ t('common.blacklakeFixed.board.snapshot', { time: collectedAt }) }}</p></div>
      <div class="filters" data-tour="supply.price">
        <el-button v-if="!hasPageAiHost" type="primary" plain data-testid="blacklake-board-ask"
          aria-haspopup="dialog" @click="openAi()">{{ t('common.blacklakeFixed.board.ask') }}</el-button>
        <template v-if="!showingLabor">
          <el-date-picker data-tour="supply.price-filter" :model-value="selection" :aria-label="t('common.blacklakeFixed.board.periodLabel')" type="daterange" value-format="YYYY-MM-DD"
            :start-placeholder="t('common.blacklakeFixed.board.start')" :end-placeholder="t('common.blacklakeFixed.board.end')" @update:model-value="dateRange = $event" />
          <el-button data-tour="dashboard.period" data-tour-action="click"
            :title="t('common.blacklakeFixed.board.matchPeriodHelp')"
            :data-tour-data="!loaded ? 'loading' : snapshot.charts.length ? 'ready' : 'empty'"
            @click="useComparisonPeriod">{{ t('common.blacklakeFixed.board.matchPeriod') }}</el-button>
        </template>
      </div>
      <p v-if="compareError && !showingLabor" role="alert">{{ t('common.blacklakeFixed.board.comparisonFailed') }}</p>
    </header>
    <el-tabs v-if="props.module === 'cost'" v-model="costTab">
      <el-tab-pane name="summary" :label="t('production.costLaborReview.summaryTab')" />
      <el-tab-pane name="labor" :label="t('production.costLaborReview.title')" />
    </el-tabs>
    <template v-if="showingLabor">
      <BlacklakeCostAnalysis v-if="current.cost" :data="current.cost" :factory-id="factoryId"
        :can-view-price="!current.cost.permissionMessage" :labor-review-dates="selection ?? initialReviewPeriod" />
      <CostLaborReview v-else :factory-id="factoryId" :dates="selection ?? initialReviewPeriod" />
    </template>
    <div v-show="!showingLabor" class="board-summary">
    <div v-if="!loaded" role="status">{{ t('common.blacklakeFixed.board.loading') }}</div>
    <template v-else>
      <section class="synthesis" data-tour="dashboard.insight" :data-tour-data="snapshot.charts.length ? 'ready' : 'empty'" data-testid="blacklake-synthesis" :aria-label="t('common.blacklakeFixed.board.summary')">
        <h3>{{ t('common.blacklakeFixed.board.summary') }}</h3>
          <p v-if="selection">{{ selection[0] }} – {{ selection[1] }}</p>
          <div v-if="summaryItems.length" data-tour="dashboard.finding"><AnalysisSummaryList :items="summaryItems" :title="t('common.blacklakeFixed.board.summary')" /></div>
          <p v-if="!conciseSynthesis.findings.length">{{ t('common.blacklakeFixed.board.noSnapshot') }}</p>
          <ul v-if="errors.length"><li v-for="error in errors" :key="error.key + error.period">{{ t(error.key, { period: t(error.period) }) }}</li></ul>
          <el-button v-if="errors.length" @click="revision++">{{ t('common.blacklakeFixed.board.retry') }}</el-button>
      </section>
      <section v-if="entryAlerts.length" class="entry-alerts" role="alert" data-testid="blacklake-entry-alerts">
        <h3>{{ t('common.blacklakeFixed.alert.title') }}</h3>
        <ul><li v-for="alert in entryAlerts" :key="alert" data-testid="blacklake-entry-alert">{{ alert }}</li></ul>
        <p>{{ t('common.blacklakeFixed.alert.action') }}</p>
      </section>
      <p v-if="props.module === 'finance'">{{ t('common.blacklakeFixed.synthesis.noRevenue') }}</p>
      <div v-if="isKpi" class="cards" data-testid="blacklake-kpis">
        <article v-for="card in cards" :key="card[0]"><strong>{{ t(`common.blacklakeFixed.synthesis.kpi.${card[0]}`) }}</strong><p>{{ card[1] }}</p></article>
      </div>
      <BlacklakeCostAnalysis v-else-if="isCost && current.cost" :data="current.cost" :factory-id="factoryId"
        :can-view-price="!current.cost.permissionMessage" :date-range="selection?.join('/')" />
      <section v-else-if="visibleCharts.length">
        <nav v-if="props.module !== 'report'" class="group-nav"><a v-for="group in chartGroups.filter(g => visibleCharts.some(c => chartGroup(c.key) === g))" :key="group" :href="`#blacklake-${group}`">{{ t(`common.blacklakeFixed.synthesis.group.${group}`) }}</a></nav>
        <div class="charts"><BlacklakeFixedChart v-for="chart in featured" :key="chart.key" :chart="chart" /></div>
        <section v-for="group in (props.module === 'report' ? [] : chartGroups.filter(g => visibleCharts.some(c => chartGroup(c.key) === g)))" :id="`blacklake-${group}`" :key="group" class="group">
          <h3>{{ t(`common.blacklakeFixed.synthesis.group.${group}`) }}</h3>
          <p>{{ t('common.blacklakeFixed.synthesis.groupSummary', { count: visibleCharts.filter(c => chartGroup(c.key) === group).length }) }}</p>
          <router-link v-if="props.module === 'dashboard'" :to="`/smart-bi/analysis-hub?tab=factory#blacklake-${group}`">{{ t('common.blacklakeFixed.synthesis.viewAll') }}</router-link>
          <template v-else><el-button @click="expanded = expanded.includes(group) ? expanded.filter(g => g !== group) : [...expanded, group]">{{ t(expanded.includes(group) ? 'common.blacklakeFixed.synthesis.collapse' : 'common.blacklakeFixed.synthesis.expandGroup', { count: visibleCharts.filter(c => chartGroup(c.key) === group).length }) }}</el-button>
            <div v-if="expanded.includes(group)" class="charts"><BlacklakeFixedChart v-for="chart in visibleCharts.filter(c => chartGroup(c.key) === group && !featured.includes(c))" :key="chart.key" :chart="chart" /></div>
          </template>
        </section>
      </section>
      <el-empty v-else-if="!isKpi && !isCost" :description="t('common.blacklakeFixed.board.noCharts')" />
    </template>
    </div>
    <div class="related">
      <router-link to="/external-software">{{ t('common.blacklakeFixed.board.verifyExternal') }}</router-link>
    </div>
    <el-drawer v-model="aiPanelOpen" :title="t('common.blacklakeFixed.board.askTitle')" destroy-on-close size="min(860px, 100%)">
      <FactoryAnalysisChat :key="aiSeedRevision" blacklake :seed-question="aiSeed" :seed-point-focus="aiPointFocus" :auto-send="aiAutoSend" />
    </el-drawer>
  </section>
</template>

<style scoped>
.blacklake-board { display: grid; grid-template-columns: minmax(0, 1fr); gap: 16px; }
.board-summary { display: grid; grid-template-columns: minmax(0, 1fr); gap: 16px; }
.scope { display: flex; flex-wrap: wrap; align-items: center; justify-content: space-between; gap: 10px; }
.filters { display: flex; flex-wrap: wrap; gap: 8px; min-width: 0; max-width: 100%; }
.filters :deep(.el-date-editor) { max-width: 100%; }
.cost-details-toggle { margin-block: 12px; }
h2, h3, h4 { margin: 0; }
h2 { font-size: 22px; }
.scope p { margin: 4px 0 0; color: var(--el-text-color-secondary); }
.synthesis { background: var(--el-fill-color-light); border: 1px solid var(--el-border-color-light); border-radius: 12px; padding: 16px 20px; }
.synthesis h3 { font-size: 17px; }
.synthesis p, .synthesis ul { margin: 7px 0 10px; }
.synthesis ul { padding-inline-start: 20px; }
.synthesis li { line-height: 1.65; }
.charts { display: grid; gap: 14px; grid-template-columns: repeat(auto-fit, minmax(min(100%, 430px), 1fr)); }
.group-nav { display: flex; flex-wrap: wrap; gap: 16px; margin-bottom: 14px; }
.group { padding: 14px 0; border-bottom: 1px solid var(--el-border-color-light); }
.cards { display: grid; grid-template-columns: repeat(auto-fit, minmax(min(100%, 180px), 1fr)); gap: 12px; }
.cards article { padding: 16px; border: 1px solid var(--el-border-color-light); border-radius: 10px; }
.entry-alerts { border: 1px solid var(--el-color-danger-light-5); background: var(--el-color-danger-light-9); border-radius: 12px; padding: 12px 18px; }
.entry-alerts h3 { color: var(--el-color-danger); font-size: 16px; }
.entry-alerts ul { margin: 6px 0; padding-inline-start: 20px; }
.related { display: flex; flex-wrap: wrap; gap: 14px; font-size: 13px; }
</style>
