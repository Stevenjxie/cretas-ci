import { readFileSync } from 'node:fs';
import { resolve } from 'node:path';
import { createApp, defineComponent, h, inject, unref } from 'vue';
import type { Ref } from 'vue';
import { afterEach, describe, expect, it } from 'vitest';
import { packs } from '../nuxtUiLocaleSource.mjs';
import nuxtUiLocale, { NUXT_UI_LOCALE_KEY } from '../nuxtUiLocale';
import { setExplicitLocale } from '@/i18n/preferences';

const { en, it: italian, zh_cn } = { en: packs.en!, it: packs.it!, zh_cn: packs.zh_cn! };

/**
 * UApp and Nuxt UI's useLocale consume the app-level injection.
 * Probe that contract in a real Vue app without loading Nuxt's #imports alias.
 */
type LocaleLike = { messages: Record<string, unknown> };

function readMessages(withPlugin: boolean) {
  let captured: { t: (path: string) => string } | undefined;
  const Probe = defineComponent({
    setup() {
      const loc = inject<Ref<LocaleLike> | LocaleLike>(NUXT_UI_LOCALE_KEY, en as unknown as LocaleLike);
      captured = {
        t: (path: string) => path.split('.').reduce<unknown>((o, k) => (o as Record<string, unknown>)[k], unref(loc).messages) as string,
      };
      return () => h('div');
    },
  });
  const app = createApp(Probe);
  if (withPlugin) app.use(nuxtUiLocale);
  app.mount(document.createElement('div'));
  return captured!;
}

const KEYS = [
  'selectMenu.search', // USelectMenu 搜索框占位 (本次缺陷)
  'selectMenu.noMatch',
  'selectMenu.noData',
  'inputMenu.noMatch',
  'pagination.next',
  'pagination.prev',
  'table.noData',
  'modal.close',
  'slideover.close',
  'toast.close',
  'alert.close',
];

describe('Nuxt UI 中文 locale', () => {
  afterEach(() => setExplicitLocale());
  it('阴性对照: 不装 plugin 时回落英文 (证明仪器能看见缺陷)', () => {
    const locale = readMessages(false);
    expect(locale.t('selectMenu.search')).toBe(en.messages.selectMenu.search);
    expect(locale.t('selectMenu.search')).toMatch(/Search/);
  });

  it('装了 plugin: 内置文案全部是中文, 不含英文字母词', () => {
    const locale = readMessages(true);
    for (const key of KEYS) {
      const text = locale.t(key);
      expect(text, key).toMatch(/[一-龥]/);
      expect(text, key).not.toMatch(/[A-Za-z]{3,}/);
    }
    expect(locale.t('selectMenu.search')).toBe('搜索…');
  });

  it('Nuxt UI 的 useLocale 确实读这个注入键 (键漂了这里红)', () => {
    const src = readFileSync(
      resolve(process.cwd(), 'node_modules/@nuxt/ui/dist/runtime/composables/useLocale.js'),
      'utf8',
    );
    expect(src).toContain('Symbol.for("nuxt-ui.locale-context")');
  });

  it('注入的就是 zh_cn', () => {
    expect(zh_cn.code).toBe('zh-CN');
    expect(NUXT_UI_LOCALE_KEY).toBe(Symbol.for('nuxt-ui.locale-context'));
  });

  it('changes the existing provider on language switch', () => {
    const locale = readMessages(true);
    expect(locale.t('selectMenu.search')).toBe(zh_cn.messages.selectMenu.search);
    setExplicitLocale('en-US');
    expect(locale.t('selectMenu.search')).toBe(en.messages.selectMenu.search);
    setExplicitLocale('it-IT');
    expect(locale.t('selectMenu.search')).toBe(italian.messages.selectMenu.search);
  });

  it('接线: main.ts 真的 app.use 了它 (只 import 不装等于没修)', () => {
    const main = readFileSync(resolve(process.cwd(), 'src/main.ts'), 'utf8');
    expect(main).toMatch(/import\(['"]\.\/plugins\/nuxtUiLocale['"]\)/);
    expect(main).toMatch(/app\.use\(\s*nuxtUiLocale\.default\s*\)/);
  });
});
