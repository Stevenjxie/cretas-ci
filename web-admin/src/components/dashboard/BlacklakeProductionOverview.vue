<script setup lang="ts">
import type { ExternalCostData, ExternalProductionOverview } from '@/api/smartbi/factoryGold';
import { i18n } from '@/i18n';
import { localeDate, localeNumber } from '@/i18n/format';

defineProps<{
  data: ExternalProductionOverview | null;
  cost: ExternalCostData | null;
  error: string;
  costError: string;
  costLoading: boolean;
}>();

const { t } = i18n.global;
const dateTime = (value: string) => localeDate(new Date(value), {
  dateStyle: 'medium', timeStyle: 'short', timeZone: 'Asia/Shanghai', hourCycle: 'h23',
});
const quantity = (value: number | string) => localeNumber(Number(value), { maximumFractionDigits: 6 });

function displayOutput(rows: ExternalProductionOverview['latestOutput']) {
  return rows.map(row => `${quantity(row.quantity)} ${row.unit}`).join(t('common.dashboard.blacklake.unitSeparator'));
}
</script>

<template>
  <UCard v-if="data || error" class="blacklake-overview" data-testid="blacklake-production-overview">
    <template #header>
      <div class="overview-header">
        <div>
          <h2>{{ t('common.dashboard.blacklake.title') }}</h2>
          <p v-if="data">{{ t('common.dashboard.blacklake.source') }}</p>
        </div>
        <nav v-if="data" :aria-label="t('common.dashboard.blacklake.navigation')">
          <UButton to="/production/analysis-query?tab=data-analysis" variant="soft">{{ t('common.dashboard.blacklake.productionLink') }}</UButton>
          <UButton to="/production-analytics/cost" variant="outline">{{ t('common.dashboard.blacklake.costLink') }}</UButton>
        </nav>
      </div>
    </template>
    <p v-if="error" role="alert">{{ error }}</p>
    <template v-else-if="data">
      <p v-if="data.snapshotCollectedAt" class="snapshot" :class="{ stale: data.stale }">
        <span v-if="data.stale">{{ t('common.dashboard.blacklake.stale') }} · </span>{{ t('common.dashboard.blacklake.collectedAt') }}
        <time :datetime="data.snapshotCollectedAt">{{ dateTime(data.snapshotCollectedAt) }}</time> {{ t('common.dashboard.blacklake.timezone') }}
      </p>
      <p v-else class="snapshot">{{ t('common.dashboard.blacklake.notSynced') }}</p>
      <p v-if="!data.latestReportDate" class="report-note">
        {{ t('common.dashboard.blacklake.noFinishedGoodsReports') }}
      </p>
      <p v-else-if="data.latestReportDate < data.weekStart && data.weekOutput.length === 0" class="report-note">
        {{ t('common.dashboard.blacklake.noFinishedGoodsReportsThisWeek', { date: data.latestReportDate }) }}
      </p>
      <dl class="production-metrics">
        <div>
          <dt>{{ t('common.dashboard.blacklake.latestOutput') }}<span v-if="data.latestReportDate"> · {{ data.latestReportDate }}</span></dt>
          <dd>{{ displayOutput(data.latestOutput) || t('common.dashboard.blacklake.emptyOutput') }}</dd>
        </div>
        <div>
          <dt>{{ t('common.dashboard.blacklake.weekOutput', { start: data.weekStart, end: data.weekEnd }) }}</dt>
          <dd>{{ displayOutput(data.weekOutput) || t('common.dashboard.blacklake.emptyOutput') }}</dd>
        </div>
        <div>
          <dt>{{ t('common.dashboard.blacklake.weekOrders') }}</dt>
          <dd v-if="costLoading">{{ t('common.dashboard.blacklake.loading') }}</dd>
          <dd v-else-if="costError || cost?.permissionMessage">{{ costError || cost?.permissionMessage }}</dd>
          <dd v-else-if="cost?.summary?.workOrderCount">{{ t('common.dashboard.blacklake.orderCount', { count: quantity(cost.summary.workOrderCount) }) }}</dd>
          <dd v-else>{{ t('common.dashboard.blacklake.emptyOrders') }}</dd>
          <dd v-if="cost?.costCollectedAt && !cost.permissionMessage" class="snapshot" :class="{ stale: cost.stale }">
            <span v-if="cost.stale">{{ t('common.dashboard.blacklake.stale') }} · </span>{{ t('common.dashboard.blacklake.collectedAt') }}
            <time :datetime="cost.costCollectedAt">{{ dateTime(cost.costCollectedAt) }}</time> {{ t('common.dashboard.blacklake.timezone') }}
          </dd>
        </div>
      </dl>
    </template>
  </UCard>
</template>

<style scoped>
.blacklake-overview { margin-bottom: 16px; }
.overview-header, .overview-header nav { display: flex; align-items: center; flex-wrap: wrap; gap: 8px; }
.overview-header { justify-content: space-between; }
.overview-header h2 { font-size: 16px; font-weight: 600; }
.overview-header p, .snapshot, .report-note { color: var(--ui-text-muted); font-size: 13px; }
.snapshot.stale { color: var(--ui-warning); }
.production-metrics { display: grid; grid-template-columns: repeat(auto-fit, minmax(min(100%, 215px), 1fr)); gap: 16px; margin-top: 12px; }
.production-metrics dt { color: var(--ui-text-muted); }
.production-metrics dd { margin: 4px 0; font-size: 16px; font-weight: 600; }
.production-metrics dd.snapshot { font-size: 13px; font-weight: 400; }
</style>
