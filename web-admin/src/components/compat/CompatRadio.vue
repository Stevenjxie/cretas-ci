<script setup lang="ts">
import { inject } from 'vue';
import { radioGroup } from './groupContext';
const group = inject(radioGroup, undefined);
type Value = string | number | boolean;
const model = defineModel<Value>({ default: undefined });
const props = withDefaults(defineProps<{ label?: Value; value?: Value; disabled?: boolean; name?: string }>(), { label: undefined, value: undefined });
const emit = defineEmits<{ change: [value: Value] }>();
function update(value: Value | undefined) {
  if (group && value !== undefined) { group.update(value); return; }
  if (value === undefined || value === model.value) return;
  model.value = value;
  emit('change', value);
}
</script>

<template>
  <label v-if="group" class="inline-flex items-center gap-2">
    <input type="radio" class="accent-primary" :name="group.name.value" :disabled="disabled || group.disabled.value"
      :checked="group.value.value === (value ?? label ?? '')" @change="update(value ?? label ?? '')" />
    <slot>{{ label ?? value }}</slot>
  </label>
  <URadioGroup v-else :name="name" :disabled="disabled" :model-value="model"
    :items="[{ value: props.value ?? props.label ?? '', label: String(props.label ?? props.value ?? '') }]"
    @update:model-value="update">
    <template v-if="$slots.default" #label><slot /></template>
  </URadioGroup>
</template>
