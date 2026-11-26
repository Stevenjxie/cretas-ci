import { afterEach, describe, expect, it, vi } from 'vitest';
import indexSource from '../index.ts?raw';
import { localeBundle } from '../../../scripts/i18n/localeBundle';
import manifest from '../../locales/locales.json';
import enCommon from '../../locales/en-US/common.json';
import itProduction from '../../locales/it-IT/production.json';

// 每个用例都拿全新的 i18n 与偏好模块（冷启动：只有默认语言词条在手）
async function cold() {
  vi.resetModules();
  const preferences = await import('../preferences');
  const index = await import('../index');
  return { ...preferences, ...index };
}

afterEach(() => {
  localStorage.clear();
});

const enKey = Object.keys(enCommon).find(key => (enCommon as Record<string, string>)[key].length > 12 && /^[\x20-\x7e]+$/.test((enCommon as Record<string, string>)[key]) && !/[{}@|]/.test((enCommon as Record<string, string>)[key]))!; // 只取不含插值/链接语法的纯文本词条：t() 原样返回才能逐字比较
const enValue = (enCommon as Record<string, string>)[enKey];
const itKey = Object.keys(itProduction)[0];

describe('公共词条按需加载（B054）', () => {
  it('同步词条的目录跟随 locales.json 的默认语言，换默认语言不用改页面代码', () => {
    for (const code of [manifest.defaultLocale, 'it-IT']) {
      const load = localeBundle({ ...manifest, defaultLocale: code }).load as (id: string) => string | undefined;
      const source = load('\0virtual:cretas-shared-catalogs')!;
      expect(source).toContain(`glob("/src/locales/${code}/{common,nav,validation,errors,list-ui}.json", { eager: true`);
      expect(source).toContain(`"!/src/locales/${code}/{common,nav,validation,errors,list-ui}.json"`);
    }
    expect(indexSource).not.toContain(manifest.defaultLocale);
  });

  it('冷启动只有默认语言词条；切到 en-US 先加载完再生效，期间不闪 key', async () => {
    const { i18n, setExplicitLocale, whenLocaleReady } = await cold();
    expect(Object.keys(i18n.global.getLocaleMessage('en-US'))).toEqual([]);
    expect(Object.keys(i18n.global.getLocaleMessage('it-IT'))).toEqual([]);
    setExplicitLocale('en-US');
    // 加载完成前：仍是默认语言，取词不是裸 key
    expect(i18n.global.locale.value).toBe(manifest.defaultLocale);
    expect(i18n.global.t(enKey)).not.toBe(enKey);
    await whenLocaleReady();
    expect(i18n.global.locale.value).toBe('en-US');
    expect(i18n.global.t(enKey)).toBe(enValue);
    expect(document.documentElement.lang).toBe('en-US');
    // 没用到的 it-IT 仍没加载
    expect(Object.keys(i18n.global.getLocaleMessage('it-IT'))).toEqual([]);
  });

  it('先加载了业务模块再切语言：后加载的语言带上已加载的模块', async () => {
    const { i18n, loadLocaleModule, setExplicitLocale, whenLocaleReady } = await cold();
    await loadLocaleModule('production');
    setExplicitLocale('it-IT');
    await whenLocaleReady();
    expect(i18n.global.te(itKey, 'it-IT')).toBe(true);
    expect(i18n.global.t(itKey)).toBe((itProduction as Record<string, string>)[itKey]);
  });

  it('切换回已加载的语言同步生效（不再等待）', async () => {
    const { i18n, setExplicitLocale, whenLocaleReady } = await cold();
    setExplicitLocale('en-US');
    await whenLocaleReady();
    setExplicitLocale();
    expect(i18n.global.locale.value).toBe(manifest.defaultLocale);
  });

  it('loadLocaleModule 会等待当前语言就绪（路由守卫据此阻塞首屏）', async () => {
    const { i18n, setExplicitLocale, loadLocaleModule } = await cold();
    setExplicitLocale('it-IT');
    await loadLocaleModule('production');
    expect(i18n.global.locale.value).toBe('it-IT');
    expect(i18n.global.t(itKey)).toBe((itProduction as Record<string, string>)[itKey]);
  });
});
