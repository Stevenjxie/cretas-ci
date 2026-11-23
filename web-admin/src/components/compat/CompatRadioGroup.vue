<script setup lang="ts">
import { computed, provide, useId } from 'vue';
import { radioGroup, type OptionValue } from './groupContext';
const props = withDefaults(defineProps<{ modelValue?: OptionValue; disabled?: boolean; name?: string; size?: string }>(), { modelValue: undefined });
const emit = defineEmits<{ 'update:modelValue': [value: OptionValue]; change: [value: OptionValue] }>();
const id = useId();
provide(radioGroup, {
  value: computed(() => props.modelValue), disabled: computed(() => props.disabled ?? false), name: computed(() => props.name ?? id),
  update(value) {
    if (props.disabled || value === props.modelValue) return;
    emit('update:modelValue', value);
    emit('change', value);
  },
});
</script>
<template><div role="radiogroup" class="inline-flex flex-wrap items-center gap-2" :class="{ 'text-sm': size === 'small' }"><slot /></div></template>
