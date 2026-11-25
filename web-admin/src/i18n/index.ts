import { watch } from 'vue';
import { createI18n } from 'vue-i18n';
import { expandCatalogs } from './catalog.mjs';
import { defaultShared, lazyShared } from 'virtual:cretas-shared-catalogs';
import { defaultLocale, effectiveLocale, supportedLocales } from './preferences';
import { localeChain } from './localeRegistry';
import { pseudoLocale, pseudoMessage } from './pseudoLocale';

// B054: 默认语言公共词条同步进入口——它是所有语言的回退根；其余语言的公共词条按需加载，
// 切换语言时先加载完再切（见 ensureLocale / watch）。默认语言目录由 localeBundle 插件按 locales.json 生成。
const modules = import.meta.glob<string>([
  '/src/locales/*/*.json',
  '!/src/locales/*/{common,nav,validation,errors,list-ui}.json',
], { query: '?raw', import: 'default' });

const loadedCatalogs: Record<string, Record<string, string>> = {
  [defaultLocale]: { ...defaultShared },
};
const loadedLocales = new Set<string>([defaultLocale]);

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

if (import.meta.env.DEV) {
  loadedCatalogs[pseudoLocale] = { ...loadedCatalogs[defaultLocale] };
  loadedLocales.add(pseudoLocale);
}

export const i18n = createI18n({
  legacy: false,
  // 启动时只有默认语言词条在手；其它语言在 watch 里先加载完再切，不会出现缺词显示 key
  locale: loadedLocales.has(effectiveLocale.value) ? effectiveLocale.value : defaultLocale,
  fallbackLocale: {
    ...Object.fromEntries(supportedLocales.map(code => [code, localeChain(code).slice(1).map(entry => entry.code)])),
    default: [defaultLocale],
  },
  messages: Object.fromEntries([...loadedLocales].map(value => [
    value, messagesFor(value, loadedCatalogs[value]),
  ])),
});

const loadedModules = new Set<string>();

// 所有改动词条的加载串行执行：语言加载与模块加载互不交叉，新加载的语言一定带上已加载的模块
let queue: Promise<unknown> = Promise.resolve();
function exclusive<T>(job: () => Promise<T>): Promise<T> {
  const run = queue.then(job);
  queue = run.catch(() => {});
  return run;
}

function catalogLocaleOf(code: string): string {
  return code === pseudoLocale ? defaultLocale : code;
}

async function loadLocale(code: string): Promise<void> {
  if (loadedLocales.has(code)) return;
  const prefix = `/src/locales/${catalogLocaleOf(code)}/`;
  const paths = [
    ...Object.keys(lazyShared).filter(path => path.startsWith(prefix)),
    ...[...loadedModules].map(module => `${prefix}${module}.json`).filter(path => path in modules),
  ];
  const entries = await Promise.all(paths.map(async path => [path, await (lazyShared[path] ?? modules[path])()] as const));
  loadedCatalogs[code] = Object.fromEntries(entries);
  // merge 而不是 set：不覆盖外部先注入的词条
  i18n.global.mergeLocaleMessage(code, messagesFor(code, loadedCatalogs[code]));
  loadedLocales.add(code);
}

function hasLazyFiles(code: string): boolean {
  const prefix = `/src/locales/${catalogLocaleOf(code)}/`;
  return Object.keys(lazyShared).some(path => path.startsWith(prefix));
}

function chainLoaded(locale: string): boolean {
  // 没有任何目录文件的语言（运行时自行注入词条）无需等待
  return localeChain(locale).every(entry => loadedLocales.has(entry.code) || !hasLazyFiles(entry.code));
}

function ensureLocale(locale: string): Promise<void> {
  return exclusive(async () => {
    for (const entry of localeChain(locale)) await loadLocale(entry.code);
  });
}

function applyLocale(locale: string): void {
  i18n.global.locale.value = locale;
  if (typeof document !== 'undefined') document.documentElement.lang = locale;
}

let switching: Promise<void> = Promise.resolve();
watch(effectiveLocale, locale => {
  if (chainLoaded(locale)) {
    applyLocale(locale);
    return;
  }
  // 先加载完再切：期间界面仍显示旧语言，不闪 key；失败留日志，下一次 loadLocaleModule/切换会重试
  switching = ensureLocale(locale).then(() => {
    if (effectiveLocale.value === locale) applyLocale(locale);
  }).catch(error => {
    console.error(`[i18n] failed to load locale ${locale}`, error);
  });
}, { immediate: true, flush: 'sync' });

/** 加载全部语言词条（vitest setup 用：让既有用例保持「切语言即时生效」的同步语义，生产路径不调用） */
export async function preloadAllLocales(): Promise<void> {
  for (const code of supportedLocales) await ensureLocale(code);
}

/** 等当前语言的词条加载并生效；加载失败会抛出（不吞错），再次调用即重试 */
export async function whenLocaleReady(): Promise<void> {
  await switching;
  const locale = effectiveLocale.value;
  if (chainLoaded(locale)) return;
  await ensureLocale(locale);
  if (effectiveLocale.value === locale) applyLocale(locale);
}

export async function loadLocaleModule(module: string): Promise<void> {
  await whenLocaleReady();
  return exclusive(async () => {
    if (loadedModules.has(module)) return;
    const catalogs = await Promise.all([...loadedLocales].map(async value => {
      const path = `/src/locales/${catalogLocaleOf(value)}/${module}.json`;
      const read = modules[path];
      return { value, path, raw: read ? await read() : undefined };
    }));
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
  });
}

