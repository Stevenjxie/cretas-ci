import { computed, inject, nextTick, ref, shallowRef, watch, type Ref } from 'vue';
import { explicitNativeBiSource } from './useFixedBiSource';
import {
  getExternalCost, getExternalProductionOverview,
  type ExternalCostData, type ExternalProductionOverview,
} from '@/api/smartbi/factoryGold';
import type { PythonServiceError } from '@/api/smartbi/common';
import { getFactoryExternalAuthorizations, isExternalAuthorized } from '@/api/externalIntegrations';
import { i18n } from '@/i18n';

export function useBlacklakeOverview(
  factoryId: Ref<string | null>, canReadOverview: Ref<boolean> = ref(true), accountScope: Ref<string> = ref(''),
) {
  const native = inject(explicitNativeBiSource, ref(false));
  const { t } = i18n.global;
  const source = ref<'pending' | 'native' | 'blacklake' | 'failed'>('pending');
  const data = shallowRef<ExternalProductionOverview | null>(null);
  const cost = shallowRef<ExternalCostData | null>(null);
  const error = ref('');
  const costError = ref('');
  const costLoading = ref(false);
  const refresh = ref(0);

  watch([factoryId, refresh, native, canReadOverview, accountScope], async ([factory, , useNative, allowed, scope], _, onCleanup) => {
    let cancelled = false;
    onCleanup(() => { cancelled = true; });
    // null waits for the account's permissions. An empty string keeps the native-only view.
    source.value = factory === null || (factory && !useNative) ? 'pending' : 'native';
    data.value = null;
    cost.value = null;
    error.value = '';
    costError.value = '';
    costLoading.value = false;
    if (!factory || useNative) return;
    // Invalidate synchronously, but let a login finish updating all permission fields
    // before sending a request for the surviving snapshot.
    if (scope) {
      await nextTick();
      if (cancelled) return;
    }

    // Lack of analytics access says nothing about which production source the factory uses.
    async function resolveRestrictedSource() {
      try {
        const authorizations = await getFactoryExternalAuthorizations(factory, true);
        if (cancelled) return;
        const isBlacklake = isExternalAuthorized(authorizations, 'blacklake');
        source.value = isBlacklake ? 'blacklake' : 'native';
        if (isBlacklake) error.value = t('common.dashboard.blacklake.permissionDenied');
      } catch {
        if (cancelled) return;
        source.value = 'failed';
        error.value = t('common.dashboard.blacklake.sourceUnavailable');
      }
    }
    if (!allowed) return resolveRestrictedSource();
    try {
      const result = await getExternalProductionOverview(factory);
      if (cancelled) return;
      if (!result.success) throw new Error(result.message);
      data.value = result.data;
    } catch (cause) {
      if (cancelled) return;
      if ((cause as PythonServiceError | undefined)?.status === 403) {
        return resolveRestrictedSource();
      } else {
        source.value = 'failed';
        error.value = cause instanceof Error && cause.message
          ? cause.message : t('common.dashboard.blacklake.sourceUnavailable');
      }
      return;
    }

    source.value = data.value?.sourceSystem === 'blacklake' ? 'blacklake' : 'native';
    if (source.value !== 'blacklake' || !data.value) return;
    costLoading.value = true;
    try {
      const result = await getExternalCost({
        factoryId: factory, startDate: data.value.weekStart, endDate: data.value.weekEnd,
      }, true);
      if (cancelled) return;
      if (!result.success) throw new Error(result.message);
      cost.value = result.data;
    } catch (cause) {
      if (!cancelled) costError.value = cause instanceof Error && cause.message
        ? cause.message : t('common.dashboard.blacklake.ordersUnavailable');
    } finally {
      if (!cancelled) costLoading.value = false;
    }
  }, { immediate: true, flush: 'sync' });

  return {
    source, data, cost, error, costError, costLoading,
    showNative: computed(() => source.value === 'native'),
    reload: () => { refresh.value++; },
  };
}
