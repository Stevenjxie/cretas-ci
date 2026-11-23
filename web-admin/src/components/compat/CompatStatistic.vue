<script setup lang="ts">
import { computed } from 'vue';
const props = defineProps<{
  value?: number | string; title?: string; precision?: number; decimalSeparator?: string; groupSeparator?: string;
  prefix?: string; suffix?: string; valueStyle?: string | Record<string, string | number>; formatter?: (value: number | string) => number | string;
}>();
const formatted = computed(() => {
  const value = props.value ?? 0;
  if (props.formatter) return props.formatter(value);
  const number = Number(value);
  if (!Number.isFinite(number)) return value;
  const [integer, fraction] = number.toFixed(props.precision ?? 0).split('.');
  const grouped = integer.replace(/\B(?=(\d{3})+(?!\d))/g, () => props.groupSeparator ?? ',');
  return fraction === undefined ? grouped : grouped + (props.decimalSeparator ?? '.') + fraction;
});
</script>
<template>
  <div>
    <div v-if="title || $slots.title" class="text-sm text-muted"><slot name="title">{{ title }}</slot></div>
    <div class="text-xl tabular-nums" :style="valueStyle"><slot name="prefix">{{ prefix }}</slot>{{ formatted }}<slot name="suffix">{{ suffix }}</slot></div>
  </div>
</template>
