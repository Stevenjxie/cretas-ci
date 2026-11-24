import { computed, ref, watch, type Ref } from 'vue';
import { getStatementAmountAccess } from '@/api/financeReport';
import { useT } from '@/i18n-pilot/useT';

export function useStatementAmountAccess(factoryId: Readonly<Ref<string | null | undefined>>) {
  const { t } = useT();
  const state = ref<'pending' | 'allowed' | 'denied' | 'unavailable'>('pending');

  watch(factoryId, async (id, _, onCleanup) => {
    let current = true;
    onCleanup(() => { current = false; });
    state.value = 'pending';
    if (!id) return;
    try {
      const result = await getStatementAmountAccess(id);
      if (!current) return;
      state.value = result.success && typeof result.data === 'boolean'
        ? (result.data ? 'allowed' : 'denied')
        : 'unavailable';
    } catch {
      if (current) state.value = 'unavailable';
    }
  }, { immediate: true, flush: 'sync' });

  const canViewStatementAmounts = computed(() => state.value === 'allowed');
  const statementExportNote = computed(() => {
    if (state.value === 'denied') return t('common.statementAmount.denied');
    if (state.value === 'unavailable') return t('common.statementAmount.unavailable');
    return '';
  });
  return { canViewStatementAmounts, statementExportNote };
}
