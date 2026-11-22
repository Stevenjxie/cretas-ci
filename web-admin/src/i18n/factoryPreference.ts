import { watch } from 'vue';
import { setFactoryLocale, setLocaleContext } from './preferences';
import type { useAuthStore } from '@/store/modules/auth';

async function readFactoryLocale(factoryId: string, signal: AbortSignal): Promise<void> {
  try {
    const base = import.meta.env.VITE_API_BASE_URL || '/api/mobile';
    const token = localStorage.getItem('cretas_access_token');
    const response = await fetch(`${base.replace(/\/$/, '')}/${encodeURIComponent(factoryId)}/settings/display`, {
      credentials: 'include',
      signal,
      headers: {
        'X-Client-Type': 'web',
        ...(token ? { Authorization: `Bearer ${token}` } : {}),
      },
    });
    if (!response.ok) throw new Error(`HTTP ${response.status}`);
    const result: { success: boolean; data?: { language?: string } } = await response.json();
    if (!result.success) throw new Error('Display settings request failed');
    if (!signal.aborted) setFactoryLocale(result.data?.language);
  } catch (error) {
    if (!signal.aborted) console.warn('Unable to read factory language', error);
  }
}

export function bindLocaleIdentity(auth: ReturnType<typeof useAuthStore>): () => Promise<void> {
  let pending = Promise.resolve();
  watch(
    () => [auth.user?.id, auth.user?.userType, auth.factoryId] as const,
    ([id, userType, factoryId], _, onCleanup) => {
      setLocaleContext(id != null && userType ? { id, userType } : undefined, factoryId);
      if (!factoryId || id == null || userType !== 'factory' || auth.isPlatform) {
        pending = Promise.resolve();
        return;
      }
      const controller = new AbortController();
      onCleanup(() => controller.abort());
      pending = readFactoryLocale(factoryId, AbortSignal.any([controller.signal, AbortSignal.timeout(3000)]));
    },
    { immediate: true, flush: 'sync' },
  );
  return () => pending;
}
