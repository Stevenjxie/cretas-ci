<script setup lang="ts">
/**
 * 黑湖固定 BI 单图 (B529 下钻)：点一个点 → 设焦点；「核对数据」只列焦点，或跟随 dataZoom 可见范围；
 * 明细抽屉列该点背后的原始行，「让 AI 解读这个点」经上层 provide 的 askAi 打开同一个问 AI 抽屉。
 */
import { computed, inject, ref, watch } from 'vue';
import VChart from 'vue-echarts';
import '@/utils/echarts';
import { formatBiValue, type FixedChart } from './blacklakeFixedBi';
import { askAiKey, drillEvidence, verifyPoints, zoomRange, type ChartFocus, type ZoomRange } from './chartFocus';
import { useT } from '@/i18n-pilot/useT';

const props = defineProps<{ chart: FixedChart; compact?: boolean }>();
const { t } = useT();
const askAi = inject(askAiKey, null);
const INITIAL_WINDOW = 10;
const initialZoom = (): ZoomRange => props.chart.points.length > INITIAL_WINDOW ? [0, INITIAL_WINDOW - 1] : null;
const focusLabel = ref<string | null>(null);
const zoom = ref<ZoomRange>(initialZoom());
const drawerOpen = ref(false);
watch(() => props.chart.points, () => { focusLabel.value = null; zoom.value = initialZoom(); });
const tourPoint = ref<FixedChart['points'][number]>();

function showTourValue() {
  const dataIndex = Math.floor(Math.min(props.chart.points.length, 10) / 2);
  tourPoint.value = props.chart.points[dataIndex];
}

const option = computed(() => {
  const { title, kind, points, unit } = props.chart;
  return {
    animation: false,
    tooltip: { trigger: 'axis', confine: true, renderMode: 'richText' },
    grid: { top: 22, left: 20, right: 25, bottom: points.length > INITIAL_WINDOW ? 62 : 34, containLabel: true },
    xAxis: { type: 'category', data: points.map(point => point.label), axisLabel: { width: 130, overflow: 'truncate', hideOverlap: true },
      triggerEvent: true },
    yAxis: { type: 'value', name: unit, scale: unit === '%' },
    dataZoom: points.length > INITIAL_WINDOW ? [{ type: 'slider', startValue: 0, endValue: INITIAL_WINDOW - 1 }] : [],
    series: [{ type: kind, name: title, color: '#0f766e', barMaxWidth: 32, cursor: 'pointer',
      data: points.map(point => point.label === focusLabel.value
        ? { value: point.value, itemStyle: { color: '#b45309' }, symbolSize: 10 } : point.value) }],
    ...(props.compact && { media: [
      { query: { maxWidth: 720 }, option: { xAxis: { axisLabel: { width: 72, hideOverlap: true } } } },
      { option: { xAxis: { axisLabel: { width: 130, hideOverlap: true } } } },
    ] }),
  };
});

const focusPoint = computed(() => props.chart.points.find(point => point.label === focusLabel.value) ?? null);
const verifyRows = computed(() => verifyPoints(props.chart.points, focusLabel.value, zoom.value));
const drill = computed(() => focusPoint.value && props.chart.drill ? props.chart.drill(focusPoint.value) : null);
const verifyTitle = computed(() => focusPoint.value
  ? t('common.blacklakeFixed.drill.verifyFocus', { label: focusPoint.value.label })
  : verifyRows.value.length < props.chart.points.length
    ? t('common.blacklakeFixed.drill.verifyRange', { count: verifyRows.value.length, total: props.chart.points.length })
    : t('common.blacklakeFixed.chart.verify', { count: props.chart.points.length }));

function selectPoint(label: string | undefined) {
  if (!label || !props.chart.points.some(point => point.label === label)) return;
  focusLabel.value = label;
  drawerOpen.value = true;
}
function onClick(event: { name?: string; value?: unknown; componentType?: string }) {
  selectPoint(event.componentType === 'xAxis' && typeof event.value === 'string' ? event.value : event.name);
}
function onZoom(event: Parameters<typeof zoomRange>[0]) {
  zoom.value = zoomRange(event, props.chart.points.length) ?? zoom.value;
}
function clearFocus() {
  focusLabel.value = null;
  drawerOpen.value = false;
}
function focusOf(): ChartFocus | null {
  const point = focusPoint.value;
  if (!point) return null;
  return { chartKey: props.chart.key, chartTitle: props.chart.title, unit: props.chart.unit,
    label: point.label, value: point.value, evidence: drillEvidence(drill.value) };
}
function explain() {
  const focus = focusOf();
  if (!focus || !askAi) return;
  askAi({ focus, question: t('common.blacklakeFixed.drill.question', {
    title: focus.chartTitle, label: focus.label, value: formatBiValue(focus.value, focus.unit).trim(),
  }) });
}
defineExpose({ selectPoint, clearFocus, onZoom });
</script>

<template>
  <article class="blacklake-fixed-chart" data-testid="blacklake-fixed-chart">
    <h3>{{ chart.title }} <span>· {{ chart.unit }}</span></h3>
    <div class="relative" data-tour="dashboard.chart" @tour-hover="showTourValue">
      <VChart :option="option" class="plot" autoresize :aria-label="t('common.blacklakeFixed.chart.aria', { title: chart.title, unit: chart.unit })" role="img"
        @click="onClick" @datazoom="onZoom" />
      <output v-if="tourPoint" data-testid="tour-chart-value"
        class="pointer-events-none absolute left-1/2 top-1/2 z-10 ml-5 rounded-lg border bg-white px-3 py-2 text-sm text-slate-900 shadow">
        {{ tourPoint.label }} · {{ formatBiValue(tourPoint.value, chart.unit) }}
      </output>
    </div>
    <p class="drill-hint">{{ t('common.blacklakeFixed.drill.hint') }}</p>
    <section class="chart-analysis" data-testid="blacklake-chart-analysis" :aria-label="t('common.blacklakeFixed.chart.analysis')">
      <strong>{{ t('common.blacklakeFixed.chart.analysis') }}</strong>
      <p>{{ chart.finding }}</p>
      <p class="basis">{{ chart.basis }}</p>
    </section>
    <details :open="focusPoint !== null || undefined">
      <summary data-tour="dashboard.analysis" data-tour-action="click" data-testid="blacklake-chart-verify-title">{{ verifyTitle }}</summary>
      <el-button v-if="focusPoint" link type="primary" data-testid="blacklake-chart-clear-focus" @click="clearFocus">
        {{ t('common.blacklakeFixed.drill.clear') }}
      </el-button>
      <table>
        <thead><tr><th scope="col">{{ t('common.blacklakeFixed.chart.item') }}</th><th scope="col">{{ t('common.blacklakeFixed.chart.value') }}</th></tr></thead>
        <tbody><tr v-for="point in verifyRows" :key="point.label" data-testid="blacklake-chart-verify-row" class="verify-row" @click="selectPoint(point.label)">
          <td>{{ point.label }}</td><td>{{ formatBiValue(point.value, chart.unit) }}</td>
        </tr></tbody>
      </table>
    </details>
    <el-drawer v-model="drawerOpen" :title="focusPoint ? t('common.blacklakeFixed.drill.title', { title: chart.title, label: focusPoint.label }) : ''"
      size="min(720px, 96vw)" append-to-body data-testid="blacklake-chart-drill">
      <template v-if="focusPoint">
        <p class="drill-value">{{ formatBiValue(focusPoint.value, chart.unit) }}</p>
        <el-button v-if="askAi" type="primary" data-testid="blacklake-chart-drill-ask" @click="explain">
          {{ t('common.blacklakeFixed.drill.ask') }}
        </el-button>
        <table v-if="drill?.rows.length" class="drill-table" data-testid="blacklake-chart-drill-table">
          <thead><tr><th v-for="column in drill.columns" :key="column" scope="col">{{ column }}</th></tr></thead>
          <tbody><tr v-for="(row, index) in drill.rows" :key="index" data-testid="blacklake-chart-drill-row">
            <td v-for="(cell, cellIndex) in row" :key="cellIndex">{{ cell }}</td>
          </tr></tbody>
        </table>
        <p v-else class="basis" data-testid="blacklake-chart-drill-empty">{{ t('common.blacklakeFixed.drill.empty') }}</p>
      </template>
    </el-drawer>
  </article>
</template>

<style scoped>
.blacklake-fixed-chart { min-width: 0; padding: 18px; border: 1px solid var(--el-border-color-light); border-radius: 12px; }
h3 { margin: 0; font-size: 15px; }
h3 span, .basis, .drill-hint { color: var(--el-text-color-secondary); font-size: 13px; }
.drill-hint { margin: 0; font-size: 12px; }
.plot { height: 260px; }
.chart-analysis { border-top: 1px solid var(--el-border-color-light); padding-top: 12px; }
p { margin: 6px 0; line-height: 1.6; }
details { margin-top: 10px; font-size: 13px; }
summary { cursor: pointer; color: var(--el-color-primary); }
table { width: 100%; margin-top: 10px; border-collapse: collapse; }
th, td { padding: 5px; border-bottom: 1px solid var(--el-border-color-light); text-align: left; }
th:last-child, td:last-child { text-align: right; }
.verify-row { cursor: pointer; }
.verify-row:hover { background: var(--el-fill-color-light); }
.drill-value { font-size: 20px; font-weight: 600; }
.drill-table td:last-child, .drill-table th:last-child { text-align: left; }
</style>
