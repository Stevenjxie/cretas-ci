import { i18n } from './index';
import { localeChain } from './localeRegistry';
import { defaultLocale } from './preferences';

/** Translates an already resolved unit label, preserving the caller's display text on a miss. */
export function translateUnitLabel(label: string, fallback = label, untranslated = fallback): string {
  const locale = i18n.global.locale.value;
  if (locale === defaultLocale || !label) return fallback;

  const key = `common.units.${label}`;
  for (const { code } of localeChain(locale)) {
    if (code === defaultLocale && code !== locale) continue;
    if (i18n.global.te(key, code)) return i18n.global.t(key, {}, { locale: code });
  }
  return untranslated;
}
