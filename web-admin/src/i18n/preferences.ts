import { computed, shallowRef } from 'vue';
import { defaultLocale, localeOptions } from './localeRegistry';

export { defaultLocale };
export const supportedLocales = localeOptions.map(entry => entry.code);
export type WebLocale = string;

export function supportedLocale(value: unknown): WebLocale | undefined {
  return supportedLocales.find(locale => locale === value);
}

const storagePrefix = 'cretas:web-locale:';
const preferenceKey = shallowRef('anonymous');
const selectedLocale = shallowRef<WebLocale>();
const factoryLocale = shallowRef<WebLocale>();

function storedPreference(key: string): WebLocale | undefined {
  return supportedLocale(globalThis.localStorage?.getItem(storagePrefix + key));
}

export const effectiveLocale = computed(() => selectedLocale.value ?? factoryLocale.value ?? defaultLocale);
export const explicitLocale = computed(() => selectedLocale.value);

export function setLocaleContext(account?: { userType: string; id: number }, factoryId = ''): void {
  const key = account ? JSON.stringify([account.userType, account.id, factoryId]) : 'anonymous';
  if (key === preferenceKey.value && key !== 'anonymous') return;
  preferenceKey.value = key;
  factoryLocale.value = undefined;
  selectedLocale.value = storedPreference(key);
}

export function setFactoryLocale(value: unknown): void {
  factoryLocale.value = supportedLocale(value);
}

export function setExplicitLocale(locale?: WebLocale): void {
  locale = supportedLocale(locale);
  const key = storagePrefix + preferenceKey.value;
  if (locale) globalThis.localStorage?.setItem(key, locale);
  else globalThis.localStorage?.removeItem(key);
  selectedLocale.value = locale;
}
