<script setup lang="ts">
import { computed } from 'vue';
import { useI18n } from 'vue-i18n';
import { effectiveLocale, explicitLocale, setExplicitLocale, supportedLocale } from '@/i18n/preferences';
import { localeOptions } from '@/i18n/localeRegistry';

const props = defineProps<{ allowInherit?: boolean }>();
const { t } = useI18n();
const items = computed(() => [
  ...(props.allowInherit ? [{ value: 'inherit', label: t('common.language.inherit') }] : []),
  ...localeOptions.map(({ code: value, name: label }) => ({ value, label })),
]);
const selection = computed(() => props.allowInherit ? explicitLocale.value ?? 'inherit' : effectiveLocale.value);

function changeLocale(value: unknown): void {
  setExplicitLocale(supportedLocale(value));
}
</script>

<template>
  <USelect
    :model-value="selection"
    :items="items"
    :aria-label="t('common.language.label')"
    icon="i-lucide-languages"
    color="neutral"
    variant="outline"
    class="min-w-28"
    @update:model-value="changeLocale"
  />
</template>
