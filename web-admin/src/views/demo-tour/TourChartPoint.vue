<script setup lang="ts">
import { shallowRef, watch } from 'vue';
import type echarts from '@/utils/echarts';

const props = defineProps<{ chart?: echarts.ECharts }>();
const point = shallowRef<{ x: number; y: number; dataIndex: number; value: number }>();

watch(() => props.chart, (chart, _, onCleanup) => {
  point.value = undefined;
  if (!chart || chart.isDisposed()) return;

  function updatePoint() {
    if (!chart || chart.isDisposed()) return;
    const { series } = chart.getOption() as { series?: Array<{ data?: unknown[] }> };
    let peak: typeof point.value;
    series?.[0]?.data?.forEach((value, dataIndex) => {
      if (typeof value !== 'number' || !Number.isFinite(value) || (peak && value <= peak.value)) return;
      const pixel = chart.convertToPixel({ seriesIndex: 0 }, [dataIndex, value]);
      if (!Array.isArray(pixel) || !pixel.every(Number.isFinite) || !chart.containPixel({ gridIndex: 0 }, pixel)) return;
      peak = { x: pixel[0], y: pixel[1], dataIndex, value };
    });
    point.value = peak;
  }

  updatePoint();
  chart.on('finished', updatePoint);
  onCleanup(() => {
    if (!chart.isDisposed()) chart.off('finished', updatePoint);
  });
}, { immediate: true, flush: 'post' });

function showTip() {
  if (!point.value) return;
  props.chart?.dispatchAction({ type: 'showTip', seriesIndex: 0, dataIndex: point.value.dataIndex });
}

function hideTip() {
  if (props.chart && !props.chart.isDisposed()) props.chart.dispatchAction({ type: 'hideTip' });
}
</script>

<template>
  <span v-if="point" class="tour-chart-point" data-tour="dashboard.chart-point" aria-hidden="true"
    :style="{ left: point.x + 'px', top: point.y + 'px' }" @tour-hover="showTip" @tour-hover-end="hideTip" />
</template>

<style scoped>
.tour-chart-point {
  position: absolute;
  width: 18px;
  height: 18px;
  transform: translate(-50%, -50%);
  pointer-events: none;
}
</style>
