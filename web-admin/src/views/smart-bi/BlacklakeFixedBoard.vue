<script setup lang="ts">
import { computed, defineAsyncComponent, ref, shallowRef, watch } from 'vue';
import { getExternalCost, getExternalProduction, type ExternalProductionOverview } from '@/api/smartbi/factoryGold';
import { getReportComparison } from '@/api/externalIntegrations';
import { recentCalendarRange } from '@/utils/dateFormat';
import { localeDate } from '@/i18n/format';
import { useT } from '@/i18n-pilot/useT';
import BlacklakeFixedChart from './BlacklakeFixedChart.vue';
import BlacklakeCostAnalysis from '@/views/production-analytics/BlacklakeCostAnalysis.vue';
import CostLaborReview from '@/views/production-analytics/CostLaborReview.vue';
import BlacklakeUnitCostChart from '@/views/production-analytics/BlacklakeUnitCostChart.vue';
import { BLACKLAKE_MODULES, fixedBiSnapshot, type FixedBiModule, type Period, type Snapshot } from './blacklakeFixedBi';

const props = defineProps<{ factoryId: string; module: FixedBiModule; defaultPeriod: Period | null; overview: ExternalProductionOverview | null }>();
const { t } = useT();
const FactoryAnalysisChat = defineAsyncComponent(() => import('./FactoryAnalysisChat.vue'));
const aiPanelOpen = ref(false);
const costDetailsOpen = ref(false);
const costTab = ref<'summary' | 'labor'>('summary');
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
const needsProduction = computed(() => metrics.value.some(metric => !costMetrics.includes(metric)));
const needsCost = computed(() => metrics.value.some(metric => costMetrics.includes(metric)));
const snapshot = computed(() => fixedBiSnapshot(props.module, current.value, prior.value));
const hasUnitCostChart = computed(() => props.module === 'cost' && !current.value.cost?.permissionMessage
  && current.value.cost?.products.some(product => product.unitCosts.length > 0));
const comparisonPeriod = computed<Period | null>(() => {
  if (!selection.value) return null;
  const start = new Date(`${selection.value[0]}T12:00:00`);
  const end = new Date(`${selection.value[1]}T12:00:00`);
  const days = Math.round((end.getTime() - start.getTime()) / 86400000) + 1;
  start.setDate(start.getDate() - 1);
  return recentCalendarRange(days, start);
});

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

    const [now, previous] = await Promise.all([
      load(period, 'common.blacklakeFixed.board.current'), load(before, 'common.blacklakeFixed.board.previous'),
    ]);
    if (!active) return;
    current.value = now;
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
    <el-tabs v-if="props.module === 'cost'" v-model="costTab">
      <el-tab-pane name="summary" :label="t('production.costLaborReview.summaryTab')" />
      <el-tab-pane name="labor" :label="t('production.costLaborReview.title')" />
    </el-tabs>
    <template v-if="props.module === 'cost' && costTab === 'labor'">
      <BlacklakeCostAnalysis v-if="current.cost" :data="current.cost" :factory-id="factoryId"
        :can-view-price="!current.cost.permissionMessage" :labor-review-dates="selection ?? initialReviewPeriod" />
      <CostLaborReview v-else :factory-id="factoryId" :dates="selection ?? initialReviewPeriod" />
    </template>
    <div v-show="props.module !== 'cost' || costTab === 'summary'" class="board-summary">
    <header class="scope">
      <div><h2>{{ t(module.titleKey) }}</h2><p>{{ t('common.blacklakeFixed.board.snapshot', { time: collectedAt }) }}</p></div>
      <div class="filters">
        <el-date-picker :model-value="selection" :aria-label="t('common.blacklakeFixed.board.periodLabel')" type="daterange" value-format="YYYY-MM-DD"
          :start-placeholder="t('common.blacklakeFixed.board.start')" :end-placeholder="t('common.blacklakeFixed.board.end')" @update:model-value="dateRange = $event" />
        <el-button @click="useComparisonPeriod">{{ t('common.blacklakeFixed.board.matchPeriod') }}</el-button>
      </div>
      <p v-if="compareError" role="alert">{{ t('common.blacklakeFixed.board.comparisonFailed') }}</p>
    </header>
    <div v-if="!loaded" role="status">{{ t('common.blacklakeFixed.board.loading') }}</div>
    <template v-else>
      <section class="synthesis" data-testid="blacklake-synthesis" :aria-label="t('common.blacklakeFixed.board.summary')">
        <h3>{{ t('common.blacklakeFixed.board.summary') }}</h3>
        <p v-if="selection && comparisonPeriod">{{ t('common.blacklakeFixed.board.periodSummary', {
          start: selection[0], end: selection[1], previousStart: comparisonPeriod[0], previousEnd: comparisonPeriod[1],
        }) }}</p>
        <p v-else>{{ t('common.blacklakeFixed.board.noSnapshot') }}</p>
        <ul v-if="snapshot.charts.length">
          <li v-for="chart in snapshot.charts" :key="chart.key">{{ chart.finding }}</li>
        </ul>
        <h4>{{ t('common.blacklakeFixed.board.warnings') }}</h4>
        <ul v-if="overview?.stale || current.cost?.stale || snapshot.notices.length || errors.length">
          <li v-if="overview?.stale || current.cost?.stale">{{ t('common.blacklakeFixed.board.stale') }}</li>
          <li v-for="notice in snapshot.notices" :key="notice">{{ notice }}</li>
          <li v-for="error in errors" :key="error.key + error.period">{{ t(error.key, { period: t(error.period) }) }}</li>
        </ul>
        <p v-else>{{ t('common.blacklakeFixed.board.noWarnings') }}</p>
        <el-button v-if="errors.length" @click="revision++">{{ t('common.blacklakeFixed.board.retry') }}</el-button>
      </section>
      <div v-if="snapshot.charts.length" class="charts">
        <BlacklakeFixedChart v-for="chart in snapshot.charts" :key="chart.key" :chart="chart" :compact="props.module === 'cost'" />
      </div>
      <el-empty v-else-if="!hasUnitCostChart" :description="t('common.blacklakeFixed.board.noCharts')" />
      <section v-if="props.module === 'cost' && current.cost && !current.cost.permissionMessage">
        <BlacklakeUnitCostChart :data="current.cost" :factory-id="factoryId" :date-range="selection?.join('/')" />
        <el-button class="cost-details-toggle" @click="costDetailsOpen = !costDetailsOpen">{{ t(costDetailsOpen ? 'common.blacklakeFixed.board.hideDetails' : 'common.blacklakeFixed.board.showDetails') }}</el-button>
        <BlacklakeCostAnalysis v-if="costDetailsOpen" :data="current.cost" :factory-id="factoryId" can-view-price details-only
          :date-range="selection?.join('/')" />
      </section>
    </template>
    </div>
    <div class="related">
      <router-link to="/external-software">{{ t('common.blacklakeFixed.board.verifyExternal') }}</router-link>
      <el-button link type="primary" @click="aiPanelOpen = true">{{ t('common.blacklakeFixed.board.ask') }}</el-button>
    </div>
    <el-drawer v-model="aiPanelOpen" :title="t('common.blacklakeFixed.board.askTitle')" destroy-on-close size="min(860px, 100%)">
      <FactoryAnalysisChat blacklake />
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
.related { display: flex; flex-wrap: wrap; gap: 14px; font-size: 13px; }
</style>
