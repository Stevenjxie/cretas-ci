type LocaleEntry = {
  code: string;
  name: string;
  intl: string;
  fallback: string | null;
  status: 'enabled' | 'draft';
};

const manifest: { defaultLocale: string; locales: LocaleEntry[] } = require('./generated/locales.json');

export const DEFAULT_LANGUAGE = manifest.defaultLocale;
export const localeOptions = manifest.locales.filter(entry => entry.status === 'enabled');
export const SUPPORTED_LANGUAGES = localeOptions.map(entry => entry.code);
export type SupportedLanguage = (typeof SUPPORTED_LANGUAGES)[number];
export const LANGUAGE_NAMES = Object.fromEntries(localeOptions.map(entry => [entry.code, entry.name]));

export function supportedLanguage(value: unknown): SupportedLanguage | undefined {
  return SUPPORTED_LANGUAGES.find(code => code === value);
}

export function matchDeviceLanguage(value: string | null | undefined): SupportedLanguage | undefined {
  const tag = value?.replaceAll('_', '-').toLowerCase();
  if (!tag) return undefined;
  return localeOptions.find(entry => entry.code.toLowerCase() === tag)?.code
    ?? localeOptions.find(entry => entry.code.toLowerCase().split('-')[0] === tag.split('-')[0])?.code;
}

export function nextLanguage(current: SupportedLanguage): SupportedLanguage {
  return SUPPORTED_LANGUAGES[(SUPPORTED_LANGUAGES.indexOf(current) + 1) % SUPPORTED_LANGUAGES.length]
    ?? DEFAULT_LANGUAGE;
}

export function intlLocale(language: unknown): string {
  return localeOptions.find(entry => entry.code === language)?.intl
    ?? localeOptions.find(entry => entry.code === DEFAULT_LANGUAGE)!.intl;
}
