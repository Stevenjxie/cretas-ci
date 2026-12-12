<script setup lang="ts">
/**
 * 客户驾驶舱 · 成本结构（B692）。平台只读页与工厂驾驶舱共用：只吃统一驾驶舱响应里的 costStructure。
 * 四个数：材料成本（只有总额）、人工、制造费用、总成本。按权限不显示时整节写「按权限不显示」，
 * 数据不全时写后端给的原因，都不显示 0。
 */
import { useT } from '@/i18n-pilot/useT';
import { formatExact, type CostStructureView } from './customerDashboardView';

defineProps<{ cost: CostStructureView }>();

const { t } = useT();
</script>

<template>
  <section class="dashboard-section cost-structure" data-testid="section-costStructure" :data-state="cost.state">
    <h3>{{ t('smartbi.platformDashboard.section.costStructure') }}</h3>
    <p v-if="cost.state === 'hidden'" class="cost-note" data-testid="cost-hidden">
      {{ t('smartbi.platformDashboard.cost.hidden') }}
    </p>
    <p v-else-if="cost.state === 'unavailable'" class="cost-note" data-testid="cost-unavailable">
      {{ t('smartbi.platformDashboard.cost.unavailable', {
        reason: cost.reason || t('smartbi.platformDashboard.error.unknown'),
      }) }}
    </p>
    <template v-else>
      <div class="kpi-row">
        <div v-for="row in cost.rows" :key="row.key" class="kpi-card" :data-testid="`cost-${row.key}`">
          <span class="kpi-title">{{ t(`smartbi.platformDashboard.cost.${row.key}`) }}</span>
          <span class="kpi-value">{{ formatExact(row.value) ?? t('smartbi.platformDashboard.notShown') }}</span>
        </div>
      </div>
      <p class="cost-basis" data-testid="cost-basis">
        {{ t('smartbi.platformDashboard.cost.materialNote') }}
        <span v-if="cost.basis">{{ cost.basis }}</span>
      </p>
    </template>
  </section>
</template>

<style lang="scss" scoped>
.dashboard-section { margin-bottom: 24px; }
.dashboard-section h3 { margin: 0 0 12px; color: #1A2332; font-size: 16px; }
.kpi-row { display: grid; grid-template-columns: repeat(auto-fit, minmax(180px, 1fr)); gap: 12px; margin-bottom: 8px; }
.kpi-card { display: flex; flex-direction: column; gap: 6px; padding: 14px; border: 1px solid #EDF2F7; border-radius: 10px; background: #fff; }
.kpi-title { color: #7A8599; font-size: 13px; }
.kpi-value { color: #1A2332; font-size: 22px; font-weight: 600; font-variant-numeric: tabular-nums; }
.cost-note { margin: 0; padding: 12px 14px; border: 1px solid #EDF2F7; border-radius: 10px; background: #F7F9FC; color: #4A5568; font-size: 13px; }
.cost-basis { display: flex; flex-wrap: wrap; gap: 6px; margin: 0; color: #7A8599; font-size: 12px; }
</style>
