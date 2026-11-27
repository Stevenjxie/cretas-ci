<script setup lang="ts">
import { computed, ref } from 'vue';
import { i18n } from '@/i18n';
const { t } = i18n.global;
const props = withDefaults(defineProps<{
  modelValue?: number | null; min?: number; max?: number; step?: number; precision?: number;
  controls?: boolean; controlsPosition?: 'right' | ''; stepStrictly?: boolean; disabled?: boolean; readonly?: boolean;
  size?: string; placeholder?: string; clearable?: boolean; name?: string; id?: string; ariaLabel?: string; valueOnClear?: number | 'min' | 'max' | null;
}>(), { controls: true, step: 1 });
const emit = defineEmits<{
  'update:modelValue': [value: number | undefined]; change: [value: number | undefined, previous: number | null | undefined];
}>();
const root = ref<HTMLElement>();
const size = computed(() => props.size === 'large' ? 'lg' : props.size === 'small' ? 'sm' : 'md');
const formatOptions = computed(() => props.precision === undefined ? { maximumFractionDigits: 20 }
  : { minimumFractionDigits: props.precision, maximumFractionDigits: props.precision });
function update(value: number | null | undefined) {
  const empty = value == null || !Number.isFinite(value);
  let next = empty ? (props.valueOnClear === 'min' ? props.min : props.valueOnClear === 'max' ? props.max : props.valueOnClear ?? undefined) : value;
  if (next !== undefined) {
    if (props.precision !== undefined) next = Number(next.toFixed(props.precision));
    next = Math.max(props.min ?? -Infinity, Math.min(props.max ?? Infinity, next));
  }
  if (next === props.modelValue) return;
  emit('update:modelValue', next);
  emit('change', next, props.modelValue);
}
function focus() { root.value?.querySelector('input')?.focus(); }
function blur() { root.value?.querySelector('input')?.blur(); }
defineExpose({ focus, blur });
</script>

<template>
  <div ref="root" class="inline-flex min-w-0 items-center gap-1">
    <slot name="prefix" />
    <UInputNumber class="min-w-0 grow" :model-value="modelValue ?? undefined" :min="min" :max="max" :step="step"
      :step-snapping="stepStrictly" :format-options="formatOptions" :size="size" :placeholder="placeholder" :name="name" :id="id" :aria-label="ariaLabel"
      :orientation="controlsPosition === 'right' ? 'vertical' : 'horizontal'" :increment="controls" :decrement="controls"
      :disabled="disabled" :readonly="readonly" disable-wheel-change @update:model-value="update" />
    <slot name="suffix" />
    <UButton v-if="clearable && modelValue != null && !disabled && !readonly" type="button" variant="ghost" color="neutral"
      size="xs" :aria-label="t('common.action.clear')" icon="i-lucide-x" @click="update(undefined); focus()" />
  </div>
</template>
