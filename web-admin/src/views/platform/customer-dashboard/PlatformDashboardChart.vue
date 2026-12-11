<script setup lang="ts">
/**
 * 平台客户驾驶舱的一张图：只画图，不带下钻 / 编辑 / 问数入口。
 * 没有数的点（null）留空，不补 0。
 */
import { onBeforeUnmount, onMounted, ref, watch } from 'vue';
import echarts from '@/utils/echarts';
import { CHART_COLORS } from '@/constants/chart-colors';
import { formatAxisValue } from '@/utils/format-number';
import { formatExact, type ChartView } from './customerDashboardView';

const props = defineProps<{ chart: ChartView }>();

const host = ref<HTMLDivElement | null>(null);
let instance: echarts.ECharts | null = null;
let observer: ResizeObserver | null = null;

function option(chart: ChartView): echarts.EChartsOption {
  const exact = (value: unknown) => (typeof value === 'number' ? formatExact(value) ?? '-' : '-');
  if (chart.kind === 'pie') {
    const first = chart.series[0];
    return {
      color: [...CHART_COLORS],
      tooltip: { trigger: 'item', valueFormatter: exact },
      legend: { bottom: 0, type: 'scroll' },
      series: [{
        type: 'pie',
        radius: ['40%', '68%'],
        center: ['50%', '45%'],
        data: chart.labels
          .map((name, index) => ({ name, value: first?.values[index] ?? null }))
          .filter((point): point is { name: string; value: number } => point.value !== null),
      }],
    };
  }
  return {
    color: [...CHART_COLORS],
    tooltip: { trigger: 'axis', valueFormatter: exact },
    legend: { bottom: 0, type: chart.series.length > 5 ? 'scroll' : 'plain' },
    grid: { left: '3%', right: '4%', top: 24, bottom: 48, containLabel: true },
    xAxis: { type: 'category', data: chart.labels, axisLabel: { hideOverlap: true } },
    yAxis: { type: 'value', axisLabel: { formatter: (value: number) => formatAxisValue(value) } },
    series: chart.series.map((series) => ({
      name: series.name,
      type: chart.kind === 'bar' ? 'bar' as const : 'line' as const,
      smooth: true,
      connectNulls: false,
      data: series.values,
    })),
  };
}

function render(): void {
  if (!host.value) return;
  if (!instance) instance = echarts.init(host.value);
  instance.setOption(option(props.chart), true);
}

onMounted(() => {
  render();
  if (host.value && typeof ResizeObserver !== 'undefined') {
    observer = new ResizeObserver(() => instance?.resize());
    observer.observe(host.value);
  }
});

watch(() => props.chart, render, { deep: true });

onBeforeUnmount(() => {
  observer?.disconnect();
  instance?.dispose();
  instance = null;
});
</script>

<template>
  <div ref="host" class="platform-dashboard-chart" role="img" :aria-label="chart.title" />
</template>

<style scoped>
.platform-dashboard-chart {
  width: 100%;
  height: 280px;
}
</style>
