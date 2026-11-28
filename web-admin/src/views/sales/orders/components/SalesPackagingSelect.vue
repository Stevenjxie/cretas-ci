<template>
  <CompatSelect v-if="options.length > 1" :model-value="modelValue" :placeholder="t('sales.orders_components_salespackagingselect.placeholder_5f2bf1375969')" :aria-label="t('sales.orders_components_salespackagingselect.aria_label_64a1c7faddfb')"
    clearable @update:model-value="selectPackaging">
    <CompatOption v-for="spec in options" :key="String(spec.id)" :value="spec.id"
      :label="`${spec.name || '包装规格'} · 1${spec.packageUnit}=${spec.conversionFactor}${spec.baseUnit}`" />
  </CompatSelect>
  <span v-else-if="options.length === 1">1{{ options[0].packageUnit }}={{ options[0].conversionFactor }}{{ options[0].baseUnit }}</span>
  <span v-else>{{ t('sales.orders_components_salespackagingselect.text_4bcdc13715e5') }}</span>
</template>

<script setup lang="ts">
import { CompatOption, CompatSelect } from '@/components/compat';
import { useT } from '@/i18n-pilot/useT';
const { t } = useT();

import type { SalesOrderPackagingSpec } from '../salesOrderNewLineContract';
defineProps<{ options: SalesOrderPackagingSpec[]; modelValue?: string }>();
const emit = defineEmits<{ 'update:modelValue': [value: string | undefined] }>();
function selectPackaging(value: string | undefined): void {
  emit('update:modelValue', value || undefined);
}
</script>
