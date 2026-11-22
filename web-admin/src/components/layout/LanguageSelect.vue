<script setup lang="ts">
import { computed } from 'vue';
import { useI18n } from 'vue-i18n';
import { effectiveLocale, explicitLocale, supportedLocales, setExplicitLocale, supportedLocale } from '@/i18n/preferences';

const props = defineProps<{ allowInherit?: boolean }>();
const { t } = useI18n();
const items = computed(() => [
  ...(props.allowInherit ? [{ value: 'inherit', label: t('common.language.inherit') }] : []),
  ...supportedLocales.map(value => ({ value, label: t(`common.language.names.${value}`) })),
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
