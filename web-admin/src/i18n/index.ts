import { watch } from 'vue';
import { createI18n } from 'vue-i18n';
import { expandCatalogs } from './catalog.mjs';
import { defaultLocale, effectiveLocale, supportedLocales } from './preferences';
import { localeChain } from './localeRegistry';
import { pseudoLocale, pseudoMessage } from './pseudoLocale';

const shared = import.meta.glob<string>('../locales/*/{common,nav,validation,errors,list-ui}.json', {
  eager: true, query: '?raw', import: 'default',
});
const modules = import.meta.glob<string>([
  '../locales/*/*.json',
  '!../locales/*/{common,nav,validation,errors,list-ui}.json',
], { query: '?raw', import: 'default' });

const loadedCatalogs = Object.fromEntries(supportedLocales.map(value => [
  value, Object.fromEntries(Object.entries(shared).filter(([path]) => path.includes(`/${value}/`))),
]));

type Messages = ReturnType<typeof expandCatalogs>;
function pseudoMessages(messages: Messages): Messages {
  return Object.fromEntries(Object.entries(messages).map(([key, value]) => [
    key, typeof value === 'string' ? pseudoMessage(value) : pseudoMessages(value),
  ]));
}

function messagesFor(locale: string, sources: Record<string, string>) {
  const messages = expandCatalogs(sources);
  return import.meta.env.DEV && locale === pseudoLocale ? pseudoMessages(messages) : messages;
}

if (import.meta.env.DEV) loadedCatalogs[pseudoLocale] = { ...loadedCatalogs[defaultLocale] };

export const i18n = createI18n({
  legacy: false,
  locale: effectiveLocale.value,
  fallbackLocale: {
    ...Object.fromEntries(supportedLocales.map(code => [code, localeChain(code).slice(1).map(entry => entry.code)])),
    default: [defaultLocale],
  },
  messages: Object.fromEntries(supportedLocales.map(value => [
    value, messagesFor(value, loadedCatalogs[value]),
  ])),
});

watch(effectiveLocale, locale => {
  i18n.global.locale.value = locale;
  if (typeof document !== 'undefined') document.documentElement.lang = locale;
}, { immediate: true, flush: 'sync' });

const loadedModules = new Set<string>();
export async function loadLocaleModule(module: string): Promise<void> {
  if (loadedModules.has(module)) return;
  const catalogs = await Promise.all(supportedLocales.map(async value => {
    const catalogLocale = value === pseudoLocale ? defaultLocale : value;
    const path = `../locales/${catalogLocale}/${module}.json`;
    const read = modules[path];
    return { value, path, raw: read ? await read() : undefined };
  }));
  if (loadedModules.has(module)) return;
  const updates = catalogs.flatMap(({ value, path, raw }) => {
    if (raw === undefined) return [];
    const sources = { ...loadedCatalogs[value], [path]: raw };
    return [{ value, sources, messages: messagesFor(value, sources) }];
  });
  for (const { value, sources, messages } of updates) {
    loadedCatalogs[value] = sources;
    i18n.global.setLocaleMessage(value, messages);
  }
  loadedModules.add(module);
}
