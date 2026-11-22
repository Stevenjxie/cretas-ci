import type { App } from 'vue';
import { computed } from 'vue';
import { en, it, zh_cn } from './nuxtUiLocaleSource.mjs';
import { effectiveLocale } from '@/i18n/preferences';

export const NUXT_UI_LOCALE_KEY = Symbol.for('nuxt-ui.locale-context');
const locales = { 'zh-CN': zh_cn, 'en-US': en, 'it-IT': it };

export default {
  install(app: App) {
    app.provide(NUXT_UI_LOCALE_KEY, computed(() => ({
      ...locales[effectiveLocale.value],
      code: effectiveLocale.value,
    })));
  },
};
