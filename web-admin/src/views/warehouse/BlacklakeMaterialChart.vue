<script setup lang="ts">
import { onBeforeUnmount, onMounted, ref, watch } from 'vue';
import type { ECharts } from 'echarts/core';
import echarts from '@/utils/echarts';
import type { ExternalMaterialIssue } from '@/api/smartbi/factoryGold';
import { buildPriceTrendInsight } from '@/utils/chartPageInsights';
import ChartInsight from '@/views/smart-bi/components/ChartInsight.vue';
import { useT } from '@/i18n-pilot/useT';
const props = defineProps<{ name: string; unit: string; points: ExternalMaterialIssue[]; warning: boolean }>();
const { t } = useT();
const container = ref<HTMLDivElement>();
let chart: ECharts | undefined;
let observer: ResizeObserver | undefined;
function render() {
  if (!container.value) return;
  chart ??= echarts.init(container.value, 'cretas');
  chart.setOption({ tooltip: { trigger: 'axis' }, grid: { left: 60, right: 20, top: 20, bottom: 50 },
    xAxis: { type: 'category', data: props.points.map(p => p.issueDate) },
    yAxis: { type: 'value', scale: true },
    series: [{ type: 'line', data: props.points.map(p => p.effectiveUnitPrice), symbolSize: 6 }] });
}
onMounted(() => { render(); if (container.value && typeof ResizeObserver !== 'undefined') { observer = new ResizeObserver(() => chart?.resize()); observer.observe(container.value); } });
watch(() => props.points, render);
onBeforeUnmount(() => { observer?.disconnect(); chart?.dispose(); });
</script>
<template>
  <div>
    <div ref="container" style="height: 260px" role="img" :aria-label="name" />
    <el-alert v-if="warning" type="warning" :closable="false" :title="t('warehouse.blacklakeMaterial.warning')" />
    <ChartInsight v-else :insight="buildPriceTrendInsight(name, points.map(p => ({ date: p.issueDate, price: p.effectiveUnitPrice! })), { unit })" depth="detailed" />
  </div>
</template>
