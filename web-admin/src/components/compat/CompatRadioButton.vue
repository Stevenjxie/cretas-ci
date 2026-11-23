<script setup lang="ts">
import { computed, inject } from 'vue';
import { radioGroup, type OptionValue } from './groupContext';
const props = withDefaults(defineProps<{ label?: OptionValue; value?: OptionValue; disabled?: boolean; name?: string; modelValue?: OptionValue }>(), { modelValue: undefined, label: undefined, value: undefined });
const emit = defineEmits<{ 'update:modelValue': [value: OptionValue]; change: [value: OptionValue] }>();
const group = inject(radioGroup, undefined);
const value = computed(() => props.value ?? props.label ?? '');
const selected = computed(() => (group?.value.value ?? props.modelValue) === value.value);
function choose() {
  if (group) group.update(value.value);
  else if (!selected.value) { emit('update:modelValue', value.value); emit('change', value.value); }
}
</script>
<template>
  <label class="relative inline-flex cursor-pointer items-center rounded-md border px-3 py-1.5 focus-within:outline-2 focus-within:outline-primary"
    :class="selected ? 'border-primary bg-primary text-inverted' : 'border-default text-default'">
    <input type="radio" class="sr-only" :name="group?.name.value ?? name" :checked="selected"
      :disabled="disabled || group?.disabled.value" @change="choose" />
    <slot>{{ label ?? value }}</slot>
  </label>
</template>
