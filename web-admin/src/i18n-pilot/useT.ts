import { i18n, loadLocaleModule } from '@/i18n';
import { catalogs } from 'virtual:cretas-pilot-fallback';
import { defaultLocale } from '@/i18n/preferences';
import { localeChain } from '@/i18n/localeRegistry';
import { pseudoLocale, pseudoMessage } from '@/i18n/pseudoLocale';

type Parameters = Record<string, unknown> | readonly unknown[];
type Branch = { [name: string]: Branch | string };

// 中文目录同步打进首包，作为目录还没懒加载完时的底：首屏最差显示中文，不闪裸 key。
const bundledChinese = Object.assign({}, ...Object.values(catalogs)) as Record<string, string>;

const requested = new Set<string>();
function ensureModule(key: string): void {
  // 目录文件名 == key 的第一段（production.* → production.json），不依赖路由路径。
  const module = key.split('.')[0];
  if (requested.has(module)) return;
  requested.add(module);
  loadLocaleModule(module).catch(() => requested.delete(module));
}

function fill(text: string, values?: Parameters): string {
  if (!values) return text;
  return text.replace(/\{(\w+)\}/g, (match, name: string) => {
    const value = Array.isArray(values) ? values[Number(name)] : (values as Record<string, unknown>)[name];
    return value == null ? match : String(value);
  });
}

function lookup(messages: unknown, key: string): string | undefined {
  let node = messages as Branch | string | undefined;
  for (const part of key.split('.')) {
    if (node === undefined || typeof node === 'string') return undefined;
    node = Object.hasOwn(node, part) ? node[part] : undefined;
  }
  return typeof node === 'string' ? node : undefined;
}

/**
 * 页面译文入口。t() 读取 vue-i18n 实例的当前语言和消息表（都是响应式 ref），
 * 所以在 template / computed / getter 里调用会随语言切换和目录加载自动重算；
 * 在 setup 里存成普通值则不会，调用方必须用 computed。
 * 回退顺序：当前语言 → 中文（实例）→ 首包中文 → key。
 * 不走 vue-i18n 的消息编译：中文文案里有 "|"、"%" 等字符，会被当成复数/链接语法。
 */
export function useT() {
  /** 固定中文：写给接口、比较值、持久化键的文案不随界面语言变，只用这个取。 */
  function zh(key: string, values?: Parameters): string {
    return fill(bundledChinese[key] ?? key, values);
  }
  function t(key: string, values?: Parameters): string {
    ensureModule(key);
    const global = i18n.global;
    const all = global.messages.value;
    if (import.meta.env.DEV && global.locale.value === pseudoLocale) {
      const original = lookup(all[defaultLocale], key) ?? bundledChinese[key];
      return original === undefined ? key : fill(pseudoMessage(original), values);
    }
    const text = localeChain(global.locale.value).map(entry => lookup(all[entry.code], key)).find(value => value !== undefined)
      ?? bundledChinese[key]
      ?? key;
    return fill(text, values);
  }
  return { t, zh };
}
