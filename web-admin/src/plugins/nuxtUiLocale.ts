import type { App } from 'vue';
import { computed } from 'vue';
import { packs } from './nuxtUiLocaleSource.mjs';
import { effectiveLocale } from '@/i18n/preferences';
import { localeChain } from '@/i18n/localeRegistry';

export const NUXT_UI_LOCALE_KEY = Symbol.for('nuxt-ui.locale-context');

export default {
  install(app: App) {
    app.provide(NUXT_UI_LOCALE_KEY, computed(() => ({
      ...localeChain(effectiveLocale.value).map(entry => packs[entry.nuxt]).find(Boolean),
      code: effectiveLocale.value,
    })));
  },
};
