import { computed, ref, shallowRef, watch, type InjectionKey, type Ref } from 'vue';
import { getExternalProductionOverview, type ExternalProductionOverview } from '@/api/smartbi/factoryGold';
import type { PythonServiceError } from '@/api/smartbi/common';
import { getFactoryExternalAuthorizations, isExternalAuthorized } from '@/api/externalIntegrations';
import { recentCalendarRange } from '@/utils/dateFormat';

export const explicitNativeBiSource: InjectionKey<Readonly<Ref<boolean>>> = Symbol('explicitNativeBiSource');
export const BLACKLAKE_DEFAULT_DAYS = 30;
export const SOURCE_VERIFICATION_TIMEOUT_MS = 15000;

export function snapshotPeriod(latest: string, earliest?: string | null): [string, string] {
  const [year, month, day] = latest.split('-').map(Number);
  const [start, end] = recentCalendarRange(BLACKLAKE_DEFAULT_DAYS, new Date(year, month - 1, day));
  return [earliest && earliest > start ? earliest : start, end];
}

export function useFixedBiSource(factoryId: Readonly<Ref<string>>) {
  const state = ref<'pending' | 'blacklake' | 'native' | 'failed'>('pending');
  const overview = shallowRef<ExternalProductionOverview | null>(null);
  const revision = ref(0);

  watch([factoryId, revision], async ([factory], _, onCleanup) => {
    let current = true;
    const timeout = setTimeout(() => {
      if (current) {
        current = false;
        state.value = 'failed';
      }
    }, SOURCE_VERIFICATION_TIMEOUT_MS);
    onCleanup(() => { current = false; clearTimeout(timeout); });
    overview.value = null;
    state.value = factory ? 'pending' : 'native';
    if (!factory) { clearTimeout(timeout); return; }
    try {
      const response = await getExternalProductionOverview(factory);
      if (current && response.success) {
        if (response.data === null) state.value = 'native';
        else if (response.data?.sourceSystem === 'blacklake') {
          overview.value = response.data;
          state.value = 'blacklake';
        } else state.value = 'failed';
        return;
      }
    } catch (error) {
      if (!current) return;
      // Some native pages also serve production-only roles. The overview's
      // 403 cannot by itself identify their factory's configured data source.
      if ((error as PythonServiceError | undefined)?.status === 403) {
        try {
          const authorizations = await getFactoryExternalAuthorizations(factory, true);
          if (current) state.value = isExternalAuthorized(authorizations, 'blacklake') ? 'failed' : 'native';
          return;
        } catch {
          // An unverified source must never silently mount native readers.
        }
      }
    }
    finally { clearTimeout(timeout); }
    if (current) state.value = 'failed';
  }, { immediate: true, flush: 'sync' });

  const period = computed(() => {
    const latest = overview.value?.latestActivityDate ?? overview.value?.latestReportDate;
    return latest ? snapshotPeriod(latest, overview.value?.earliestActivityDate) : null;
  });
  return { state, overview, period, reload: () => { revision.value++; } };
}
