<script setup lang="ts">
import { computed, inject } from 'vue';
import { checkboxGroup, type OptionValue } from './groupContext';
const props = withDefaults(defineProps<{
  modelValue?: OptionValue; value?: OptionValue; label?: OptionValue; trueValue?: OptionValue; falseValue?: OptionValue;
  disabled?: boolean; indeterminate?: boolean; id?: string; name?: string;
}>(), { modelValue: undefined, label: undefined, value: undefined, trueValue: undefined, falseValue: undefined });
const emit = defineEmits<{ 'update:modelValue': [value: OptionValue]; change: [value: OptionValue] }>();
const group = inject(checkboxGroup, undefined);
const option = computed(() => props.value ?? props.label ?? '');
const checked = computed(() => group ? group.values.value.includes(option.value) : props.modelValue === (props.trueValue ?? true));
function update(value: boolean | 'indeterminate') {
  const on = value === true;
  if (group) group.toggle(option.value, on);
  else {
    const next = on ? props.trueValue ?? true : props.falseValue ?? false;
    emit('update:modelValue', next);
    emit('change', next);
  }
}
</script>
<template>
  <UCheckbox :id="id" :name="name" :model-value="indeterminate ? 'indeterminate' : checked"
    :disabled="disabled || group?.disabled.value || group?.atLimit(checked)" :label="String(label ?? value ?? '')" @update:model-value="update">
    <template v-if="$slots.default" #label><slot /></template>
  </UCheckbox>
</template>
