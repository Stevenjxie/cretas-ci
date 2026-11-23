<script setup lang="ts">
import { computed } from 'vue';
import { i18n } from '@/i18n';
import { elementSize } from './nuxtValues';
const { t } = i18n.global;
const props = withDefaults(defineProps<{
  modelValue?: string; start?: string; end?: string; step?: string; minTime?: string; maxTime?: string;
  clearable?: boolean; disabled?: boolean; placeholder?: string; size?: string;
}>(), { start: '09:00', end: '18:00', step: '00:30', clearable: true });
const emit = defineEmits<{ 'update:modelValue': [value: string]; change: [value: string]; clear: [] }>();
function minutes(value?: string) {
  const match = /^(\d{1,2}):([0-5]\d)$/.exec(value ?? '');
  if (!match || Number(match[1]) > 24 || Number(match[1]) === 24 && Number(match[2]) !== 0) return undefined;
  return Number(match[1]) * 60 + Number(match[2]);
}
const choices = computed(() => {
  const first = minutes(props.start);
  const last = minutes(props.end);
  const step = minutes(props.step);
  if (first === undefined || last === undefined || !step || first > last) return [];
  const min = minutes(props.minTime) ?? -1;
  const max = minutes(props.maxTime) ?? 1440;
  return Array.from({ length: Math.floor((last - first) / step) + 1 }, (_, index) => {
    const value = first + index * step;
    const time = [Math.floor(value / 60), value % 60].map(part => String(part).padStart(2, '0')).join(':');
    return { label: time, value: time, disabled: value <= min || value >= max && props.maxTime !== undefined };
  });
});
function update(value: string) { emit('update:modelValue', value); emit('change', value); }
function clear() { update(''); emit('clear'); }
</script>
<template>
  <div class="inline-flex min-w-0 items-center gap-1">
    <USelect class="grow" :model-value="modelValue || undefined" :items="choices" :disabled="disabled" :placeholder="placeholder"
      :size="elementSize(size)" @update:model-value="update" />
    <UButton v-if="clearable && modelValue" type="button" :disabled="disabled" color="neutral" variant="ghost" size="xs"
      :aria-label="t('common.action.clearTime')" icon="i-lucide-x" @click="clear" />
  </div>
</template>
