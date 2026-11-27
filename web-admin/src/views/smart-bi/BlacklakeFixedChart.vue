<script setup lang="ts">
import { computed } from 'vue';
import VChart from 'vue-echarts';
import '@/utils/echarts';
import { formatBiValue, type FixedChart } from './blacklakeFixedBi';
import { useT } from '@/i18n-pilot/useT';

const props = defineProps<{ chart: FixedChart; compact?: boolean }>();
const { t } = useT();
const option = computed(() => {
  const { title, kind, points, unit } = props.chart;
  return {
    animation: false,
    tooltip: { trigger: 'axis', confine: true, renderMode: 'richText' },
    grid: { top: 22, left: 20, right: 25, bottom: points.length > 10 ? 62 : 34, containLabel: true },
    xAxis: { type: 'category', data: points.map(point => point.label), axisLabel: { width: 130, overflow: 'truncate', hideOverlap: false } },
    yAxis: { type: 'value', name: unit, scale: unit === '%' },
    dataZoom: points.length > 10 ? [{ type: 'slider', startValue: 0, endValue: 9 }] : [],
    series: [{ type: kind, name: title, data: points.map(point => point.value), color: '#0f766e', barMaxWidth: 32 }],
    ...(props.compact && { media: [
      { query: { maxWidth: 720 }, option: { xAxis: { axisLabel: { width: 72, hideOverlap: true } } } },
      { option: { xAxis: { axisLabel: { width: 130, hideOverlap: false } } } },
    ] }),
  };
});
</script>

<template>
  <article class="blacklake-fixed-chart" data-testid="blacklake-fixed-chart">
    <h3>{{ chart.title }} <span>· {{ chart.unit }}</span></h3>
    <VChart :option="option" class="plot" autoresize :aria-label="t('common.blacklakeFixed.chart.aria', { title: chart.title, unit: chart.unit })" role="img" />
    <section class="chart-analysis" data-testid="blacklake-chart-analysis" :aria-label="t('common.blacklakeFixed.chart.analysis')">
      <strong>{{ t('common.blacklakeFixed.chart.analysis') }}</strong>
      <p>{{ chart.finding }}</p>
      <p class="basis">{{ chart.basis }}</p>
    </section>
    <details>
      <summary>{{ t('common.blacklakeFixed.chart.verify', { count: chart.points.length }) }}</summary>
      <table>
        <thead><tr><th scope="col">{{ t('common.blacklakeFixed.chart.item') }}</th><th scope="col">{{ t('common.blacklakeFixed.chart.value') }}</th></tr></thead>
        <tbody><tr v-for="point in chart.points" :key="point.label">
          <td>{{ point.label }}</td><td>{{ formatBiValue(point.value, chart.unit) }}</td>
        </tr></tbody>
      </table>
    </details>
  </article>
</template>

<style scoped>
.blacklake-fixed-chart { min-width: 0; padding: 18px; border: 1px solid var(--el-border-color-light); border-radius: 12px; }
h3 { margin: 0; font-size: 15px; }
h3 span, .basis { color: var(--el-text-color-secondary); font-size: 13px; }
.plot { height: 260px; }
.chart-analysis { border-top: 1px solid var(--el-border-color-light); padding-top: 12px; }
p { margin: 6px 0; line-height: 1.6; }
details { margin-top: 10px; font-size: 13px; }
summary { cursor: pointer; color: var(--el-color-primary); }
table { width: 100%; margin-top: 10px; border-collapse: collapse; }
th, td { padding: 5px; border-bottom: 1px solid var(--el-border-color-light); text-align: left; }
th:last-child, td:last-child { text-align: right; }
</style>
