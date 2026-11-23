<script setup lang="ts">
import { computed } from 'vue';
import { elementSize } from './nuxtValues';
type Value = string | number | boolean;
const props = withDefaults(defineProps<{
  modelValue?: Value; activeValue?: Value; inactiveValue?: Value; activeText?: string; inactiveText?: string;
  disabled?: boolean; loading?: boolean; inlinePrompt?: boolean; size?: string; name?: string; id?: string;
}>(), { activeValue: true, inactiveValue: false });
const emit = defineEmits<{ 'update:modelValue': [value: Value]; change: [value: Value] }>();
const checked = computed(() => props.modelValue === props.activeValue);
function update(on: boolean) {
  const value = on ? props.activeValue : props.inactiveValue;
  emit('update:modelValue', value);
  emit('change', value);
}
</script>

<template>
  <div class="inline-flex items-center gap-2">
    <span v-if="!inlinePrompt && inactiveText" :class="{ 'text-primary': !checked }">{{ inactiveText }}</span>
    <USwitch :model-value="checked" :disabled="disabled || loading" :loading="loading" :size="elementSize(size)"
      :name="name" :id="id" :aria-label="activeText || inactiveText" @update:model-value="update">
      <template v-if="inlinePrompt" #label>{{ checked ? activeText : inactiveText }}</template>
    </USwitch>
    <span v-if="!inlinePrompt && activeText" :class="{ 'text-primary': checked }">{{ activeText }}</span>
  </div>
</template>
