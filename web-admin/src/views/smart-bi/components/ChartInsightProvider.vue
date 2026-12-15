<template>
  <!--
    ChartInsightProvider.vue — Phase B keystone (2026-06-10).

    Problem solved:
      useChartInsight contains a Vue watcher that MUST be called at the top level
      of setup(). It CANNOT be called inside a v-for loop. Many surfaces render
      dynamic arrays of charts (unknown length, runtime types) and need per-chart
      insight state.

    Solution:
      This thin wrapper component calls useChartInsight ONCE in its own setup().
      Because each <ChartInsightProvider> is its own Vue component instance, mounting
      it N times inside a v-for is safe — each instance's watcher runs at that
      instance's setup() top level, never inside a loop.

    Usage in a v-for context (now safe):
      <ChartInsightProvider
        v-for="item in charts"
        :key="item.id"
        :chart="item.chart"
        :perms="userPerms"
        :factory-id="factoryId"
      />

    Props:
      chart      — ChartWithMeta | null (the chart object with .meta + .config).
                   Pass null to skip (renders nothing, no Tier2 call).
      perms      — UserPermissions (canViewFinance gate).
      factoryId  — Optional factory ID string (forwarded to Tier2 request body).
                   Defaults to ''.
      autoTier2  — Whether server-side selection may use the model.
                   Defaults to true.
      depth      — Passed through to <ChartInsight>. 'concise' (default) or 'detailed'.

    Reactive:
      Props are reactive. When the `chart` prop changes, the source getter re-fires
      and the watcher inside useChartInsight re-evaluates insight state.
  -->
  <p v-if="chart?.config?.possibleTotalRow === true" role="status">{{ t('common.chartInsightStatus.possibleTotalRow') }}</p>
  <template v-else>
  <ChartInsight :insight="insight" :loading="loading" :depth="depth" :factory-id="factoryId"
    :progressive="dataVersion !== undefined && chart !== null"
    :status-text="dataVersion !== undefined ? statusText : undefined" />
  <p v-if="emptyPie" role="status">{{ t('common.chartInsightStatus.emptyPie') }}</p>
  <p v-else-if="(dataVersion === undefined || !chart) && statusText && !loading && !insight" role="status">{{ statusText }}</p>
  </template>
</template>

<script setup lang="ts">
import { computed } from 'vue';
import { getActivePinia } from 'pinia';
import { useAuthStore } from '@/store/modules/auth';
import { usePermissionStore } from '@/store/modules/permission';
import ChartInsight from './ChartInsight.vue';
import { useChartInsight } from '@/composables/useChartInsight';
import { extractPieSlices, hiddenChartMetric } from './chartInsight';
import { useT } from '@/i18n-pilot/useT';
import type { ChartWithMeta, UserPermissions } from './chartInsight';

const props = withDefaults(
  defineProps<{
    /**
     * The chart object (ChartWithMeta). Pass null to skip insight (renders nothing).
     * When this prop changes reactively, the composable's watcher re-evaluates.
     */
    chart: ChartWithMeta | null;
    /**
     * Current user's permission context.
     * Gates whether finance absolute ¥ values are visible.
     */
    perms: UserPermissions;
    /**
     * Factory ID forwarded to Tier2 request body.
     * Must match the JWT factoryId. Defaults to ''.
     */
    factoryId?: string;
    /**
     * Whether server-side selection may use the model.
     * Defaults to true.
     */
    autoTier2?: boolean;
    requireTier2?: boolean;
    hidePermissionDenied?: boolean;
    dataVersion?: string;
    unavailableText?: string;
    /**
     * Display depth passed through to <ChartInsight>.
     * 'concise' = finding line only (default).
     * 'detailed' = finding + implication + suggestion.
     */
    depth?: 'concise' | 'detailed';
  }>(),
  {
    factoryId: '',
    autoTier2: true,
    depth: 'concise',
  },
);

/**
 * useChartInsight is called ONCE in this component's setup().
 *
 * v-for safety: each <ChartInsightProvider> instance has its own setup() execution,
 * so this watcher registration always happens at the top level of that instance's
 * setup — never inside a parent's loop body. Vue 3 composition API requires watchers
 * to be registered at setup() call time (not in event handlers or nested scopes).
 * Mounting N instances in a v-for creates N independent watchers, one per instance.
 *
 * Source getter: reads props.chart reactively. When `chart` prop changes (e.g.
 * the parent v-for updates), this getter returns a new value and the composable's
 * deep watcher fires, re-evaluating insight state for this instance.
 */
const { t } = useT();
const emptyPie = computed(() => props.chart?.chartType?.toLowerCase() === 'pie'
  && !hiddenChartMetric(props.chart, props.perms)
  && !extractPieSlices(props.chart.config).some(({ value }) => value > 0));
const auth = getActivePinia() ? useAuthStore() : undefined;
const permission = getActivePinia() ? usePermissionStore() : undefined;

const { insight, loading, unavailableReason } = useChartInsight(
  // source: reactive getter — returns { chart } when chart prop is non-null, null otherwise
  () => (props.chart != null && !emptyPie.value ? { chart: props.chart } : null),
  // perms: reactive getter — re-reads props.perms on each evaluation
  () => props.perms,
  {
    factoryId: () => props.factoryId ?? '',
    autoTier2: props.autoTier2 !== false,
    requireTier2: props.requireTier2,
    preferFacts: true,
    dataVersion: () => props.dataVersion,
    actorKey: () => JSON.stringify([auth?.factoryId, auth?.currentRole, auth?.user?.id,
      permission?.currentRole, permission?.currentUserId]),
  },
);

const statusText = computed(() => {
  const reason = unavailableReason.value;
  if (props.hidePermissionDenied && reason === 'PERMISSION_DENIED') return undefined;
  if (reason) {
    return t(`common.chartInsightStatus.${reason}`);
  }
  if (props.requireTier2 && props.chart && !insight.value) {
    return t('common.chartInsightStatus.RESULT_UNAVAILABLE');
  }
  if (props.dataVersion !== undefined && insight.value) return undefined;
  return props.unavailableText;
});

</script>
