<script setup lang="ts">
import { computed, ref, watch } from 'vue';
import { useT } from '@/i18n-pilot/useT';
import { readImportReconSummary, type ImportReconSummary } from '@/api/importRecon';
import ImportReconUnchecked from './ImportReconUnchecked.vue';

const props = defineProps<{ factoryId: string; refreshKey: number }>();
const emit = defineEmits<{ change: [hasWarnings: boolean] }>();
const { t } = useT();
const result = ref<ImportReconSummary>();
const missing = computed(() => result.value?.run?.unchecked.filter(row => row.reason === 'MISSING_SOURCE') ?? []);
const differences = computed(() => result.value?.openCount ?? 0);
watch(() => missing.value.length > 0 || differences.value > 0, value => emit('change', value), { immediate: true });

watch(() => [props.factoryId, props.refreshKey] as const, async ([factory], _, onCleanup) => {
  let current = true;
  onCleanup(() => { current = false; });
  result.value = undefined;
  try {
    const response = await readImportReconSummary(factory);
    if (current && response.success && response.data?.status !== 'PENDING') result.value = response.data;
  } catch {
    // This supplementary notice uses the same access rules as the full reconciliation panel.
  }
}, { immediate: true });
</script>

<template>
  <section v-if="missing.length || differences" class="import-recon-notice" role="status"
    data-testid="import-recon-notice">
    <p v-if="differences">{{ t('importRecon.open', { count: differences }) }}</p>
    <ImportReconUnchecked :items="missing" />
    <RouterLink :to="{ path: '/issues', query: { source: 'importRecon' } }">{{ t('importRecon.tab') }}</RouterLink>
  </section>
</template>

<style scoped>
.import-recon-notice {
  margin-bottom: 12px;
  padding: 12px 16px;
  border: 1px solid var(--el-color-warning-light-5);
  border-radius: var(--el-border-radius-base);
  background: var(--el-color-warning-light-9);
  overflow-wrap: anywhere;
}
</style>
