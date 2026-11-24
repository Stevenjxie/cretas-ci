import { useEffect, useSyncExternalStore } from 'react';
import { factoryApiClient } from '../services/api/factoryApiClient';
import { useAuthStore } from '../store/authStore';
import { useLanguageStore } from '../store/languageStore';

const subscribeToHydration = (notify: () => void) => useLanguageStore.persist.onFinishHydration(notify);

export function useFactoryLanguage(): void {
  const hydrated = useSyncExternalStore(subscribeToHydration, useLanguageStore.persist.hasHydrated);
  const auth = useAuthStore(state => state.isAuthenticated ? state.user : null);
  const accountId = auth?.id;
  const userType = auth?.userType;
  const factoryId = auth?.userType === 'factory' ? auth.factoryUser.factoryId : undefined;

  useEffect(() => {
    if (!hydrated) return;
    const context = accountId == null ? 'anonymous' : JSON.stringify([userType, accountId, factoryId ?? '']);
    useLanguageStore.getState().setLocaleContext(context);
    if (!factoryId || accountId == null) return;

    const controller = new AbortController();
    void factoryApiClient.getDisplayLanguage(factoryId, controller.signal)
      .then(language => {
        if (!controller.signal.aborted) useLanguageStore.getState().setFactoryLanguage(context, language);
      })
      .catch(error => {
        if (!controller.signal.aborted) console.warn('[LanguageStore] Unable to read factory language', error);
      });
    return () => controller.abort();
  }, [hydrated, accountId, userType, factoryId]);
}
