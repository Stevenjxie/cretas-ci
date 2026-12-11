import { readFileSync } from 'node:fs';
import { resolve } from 'node:path';

/**
 * 源码契约测试（*.source.spec.ts）读 .vue 源码断言「某段中文文案/某个结构还在」。
 * 页面迁到 t('模块.页面.key') 之后，中文字面量搬进了 zh-CN 词条目录，源码里只剩 key，
 * 直接 toContain('中文') 会因为「字在目录里」而误红。
 *
 * 本 helper 把源码里的 t('key') / $t('key') 按 zh-CN 目录展开回中文原文，
 * 让契约继续守住「该文案仍由页面渲染」这一性质；展开不到目录里的 key 原样保留，
 * 所以删掉文案、写错 key 仍会让对应断言变红。
 */
const catalogCache = new Map<string, Record<string, string>>();

function catalog(module: string): Record<string, string> {
  let found = catalogCache.get(module);
  if (!found) {
    try {
      found = JSON.parse(readFileSync(resolve(process.cwd(), 'src/locales/zh-CN', module + '.json'), 'utf8')) as Record<string, string>;
    } catch {
      found = {};
    }
    catalogCache.set(module, found);
  }
  return found;
}

export function zhText(key: string): string | undefined {
  return catalog(key.split('.')[0] ?? '')[key];
}

/** 把 t('key')/$t('key') 展开为 zh-CN 原文：`{{ t('k') }}` -> 文本，其余位置 -> 带引号的字符串字面量 */
export function expandI18nKeys(source: string): string {
  const keyed = source.replace(/\{\{\s*\$?t\(\s*'([\w.]+)'\s*\)\s*\}\}/g, (all, key: string) => zhText(key) ?? all);
  return keyed.replace(/(\$?\bt\(\s*)'([\w.]+)'/g, (all, head: string, key: string) => {
    const text = zhText(key);
    return text === undefined ? all : head + JSON.stringify(text);
  });
}

export function readExpandedSource(absolutePath: string): string {
  return expandI18nKeys(readFileSync(absolutePath, 'utf8'));
}
