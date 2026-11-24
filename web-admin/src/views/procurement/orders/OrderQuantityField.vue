<script setup lang="ts">
import { ref, watch } from 'vue';
import { useT } from '@/i18n-pilot/useT';
import { ORDER_QUANTITY_MIN, quantityIsValid } from './orderEntryValidation';

const props = withDefaults(defineProps<{ modelValue?: number | null; minimum?: number; showError?: boolean }>(), {
  minimum: ORDER_QUANTITY_MIN,
  showError: true,
});
const emit = defineEmits<{ 'update:modelValue': [number]; change: [] }>();
const { t } = useT();
const input = ref<HTMLInputElement>();
const text = ref(format(props.modelValue));
const touched = ref(false);

function format(value: number | null | undefined): string {
  return typeof value === 'number' && Number.isFinite(value) ? String(value) : '';
}

function parse(value: string): number {
  const normalized = value.trim().replace(',', '.');
  return /^[+-]?(?:\d+(?:\.\d*)?|\.\d+)$/.test(normalized) ? Number(normalized) : NaN;
}

watch(() => props.modelValue, value => {
  if (!Object.is(value, parse(text.value))) text.value = format(value);
});

function onInput(event: Event): void {
  text.value = (event.target as HTMLInputElement).value;
  touched.value = true;
  emit('update:modelValue', parse(text.value));
}

defineExpose({ focus: () => input.value?.focus() });
</script>

<template>
  <div>
    <input ref="input" :value="text" type="text" inputmode="decimal" autocomplete="off"
      class="order-quantity-input" :aria-label="t('validation.order.quantityLabel')"
      :aria-invalid="showError && touched && !quantityIsValid(modelValue, minimum)"
      @input="onInput" @change="emit('change')">
    <small v-if="showError && touched && !quantityIsValid(modelValue, minimum)" class="text-error" role="alert">
      {{ minimum === 0 ? t('validation.order.positiveQuantity') : t('validation.order.minimumQuantity', { minimum }) }}
    </small>
  </div>
</template>

<style scoped>
.order-quantity-input {
  width: 100%;
  color: var(--cs-text);
  background: var(--cs-surface);
  border: 1px solid var(--cs-border, #dcdfe6);
  border-radius: 4px;
  padding: 6px 8px;
}
.order-quantity-input[aria-invalid="true"] { border-color: var(--ui-error); }
</style>
