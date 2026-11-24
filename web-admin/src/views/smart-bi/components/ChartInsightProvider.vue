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
  <ChartInsight :insight="insight" :loading="loading" :depth="depth" :factory-id="factoryId"
    :progressive="dataVersion !== undefined && chart !== null"
    :status-text="dataVersion !== undefined ? statusText : undefined" />
  <p v-if="emptyPie" role="status">暂无可计算占比的数据。</p>
  <p v-else-if="(dataVersion === undefined || !chart) && statusText && !loading && !insight" role="status">{{ statusText }}</p>
</template>

<script setup lang="ts">
import { computed } from 'vue';
import { getActivePinia } from 'pinia';
import { useAuthStore } from '@/store/modules/auth';
import { usePermissionStore } from '@/store/modules/permission';
import ChartInsight from './ChartInsight.vue';
import { useChartInsight } from '@/composables/useChartInsight';
import { extractPieSlices } from './chartInsight';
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
const emptyPie = computed(() => props.chart?.chartType?.toLowerCase() === 'pie'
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

const unavailableMessages = new Map([
  ['INSUFFICIENT_DATA', '当前只有一条或没有可比较的记录。可扩大日期范围，或放宽图表筛选条件。'],
  ['BUDGET_EXHAUSTED', '工厂的自动分析用量已达上限。可先查看图表数据，需要自动分析时请联系管理员确认用量。'],
  ['RESULT_UNAVAILABLE', '暂时没有可核实的分析结论。可先查看图表的数据和明细。'],
  ['SERVICE_UNAVAILABLE', '当前无法连接图表分析服务。可先查看图表数据，或联系管理员检查服务。'],
  ['UNAUTHORIZED', '登录已失效，请重新登录后查看分析。'],
  ['PERMISSION_DENIED', '当前账号无法查看这张图的分析，请联系工厂管理员核对权限。'],
]);
const statusText = computed(() => {
  const reason = unavailableReason.value;
  if (props.hidePermissionDenied && reason === 'PERMISSION_DENIED') return undefined;
  if (reason) {
    return unavailableMessages.get(reason) ?? unavailableMessages.get('RESULT_UNAVAILABLE');
  }
  if (props.requireTier2 && props.chart && !insight.value) {
    return unavailableMessages.get('RESULT_UNAVAILABLE');
  }
  if (props.dataVersion !== undefined && insight.value) return undefined;
  return props.unavailableText;
});

</script>
