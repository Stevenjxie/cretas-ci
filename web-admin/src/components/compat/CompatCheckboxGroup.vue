<script setup lang="ts">
import { computed, provide } from 'vue';
import { checkboxGroup, type OptionValue } from './groupContext';
const props = defineProps<{ modelValue?: OptionValue[]; min?: number; max?: number; disabled?: boolean }>();
const emit = defineEmits<{ 'update:modelValue': [values: OptionValue[]]; change: [values: OptionValue[]] }>();
const values = computed(() => props.modelValue ?? []);
function atLimit(checked: boolean) {
  return checked ? values.value.length <= (props.min ?? 0) : values.value.length >= (props.max ?? Infinity);
}
provide(checkboxGroup, {
  values, disabled: computed(() => props.disabled ?? false), atLimit,
  toggle(value, checked) {
    if (props.disabled || atLimit(!checked) || checked === values.value.includes(value)) return;
    const next = checked ? [...values.value, value] : values.value.filter(item => item !== value);
    emit('update:modelValue', next);
    emit('change', next);
  },
});
</script>
<template><div role="group" class="inline-flex flex-wrap gap-3"><slot /></div></template>
