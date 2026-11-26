import { mount } from '@vue/test-utils';
import { afterEach, describe, expect, it } from 'vitest';
import { defineComponent, h } from 'vue';
import { useI18n } from 'vue-i18n';
import { expandCatalogs } from '../catalog.mjs';
import { localeDate, localeNumber } from '../format';
import { i18n, loadLocaleModule, whenLocaleReady } from '../index';
import { navigationLabel } from '../navigation';
import pilotChinese from './fixtures/production-pilot-zh-CN.json?raw';
import { effectiveLocale, setExplicitLocale, setFactoryLocale, setLocaleContext } from '../preferences';
import manifest from '../../locales/locales.json';
import { financeManagerMenu, groupedMenuConfig, menuConfig, platformMenuConfig, wholesalerMenuConfig, type MenuItem } from '@/components/layout/menuConfig';
import { formatDateCell, formatQty } from '@/utils/tableFormatters';

afterEach(() => {
  localStorage.clear();
  setLocaleContext();
});

describe('Web locale foundation', () => {
  it('uses AI as the abbreviation in Italian catalogs', () => {
    const catalogs = import.meta.glob<Record<string, string>>('../../locales/it-IT/*.json', {
      eager: true, import: 'default',
    });
    const entries = Object.values(catalogs).flatMap(catalog => Object.entries(catalog));
    expect(entries.length).toBeGreaterThan(0);
    expect(entries.filter(([, value]) => /(?<![\p{L}\p{N}_])IA(?![\p{L}\p{N}_])/u.test(value))).toEqual([]);
  });
  it('rejects duplicate JSON members, cross-module duplicates and both directions of prefix collision', () => {
    expect(expandCatalogs({ production: '{"production.batch.label":"A: \\"b\\""}' })).toEqual({
      production: { batch: { label: 'A: "b"' } },
    });
    expect(() => expandCatalogs({ first: '{"a.b":"1","a.\\u0062":"2"}' })).toThrow(/duplicate/);
    expect(() => expandCatalogs({ first: '{"a.b":"1"}', second: '{"a.b":"2"}' })).toThrow(/duplicate/);
    expect(() => expandCatalogs({ first: '{"a":"1"}', second: '{"a.b":"2"}' })).toThrow(/prefix/);
    expect(() => expandCatalogs({ first: '{"a.b":"1"}', second: '{"a":"2"}' })).toThrow(/prefix/);
    expect(() => expandCatalogs({ first: '{"safe.__proto__.x":"1"}' })).toThrow(/invalid/);
  });

  it('checks every catalog together, including lazily loaded modules', () => {
    const sources = import.meta.glob<string>('../../locales/*/*.json', { eager: true, query: '?raw', import: 'default' });
    for (const { code: locale } of manifest.locales) {
      expect(() => expandCatalogs(Object.fromEntries(
        Object.entries(sources).filter(([path]) => path.includes(`/${locale}/`)),
      ))).not.toThrow();
    }
  });

  it('renders existing codemod keys through normal Vue I18n and reacts to language changes', async () => {
    const pilotKey = 'production.batches_list.createFromPlan';
    expect(i18n.global.te(pilotKey)).toBe(false);
    await loadLocaleModule('production');
    // PROTO-NUXT-CODEMOD-PILOT owns the Chinese production catalog.
    i18n.global.mergeLocaleMessage('zh-CN', expandCatalogs({ 'production-pilot-zh-CN.json': pilotChinese }));
    const Probe = defineComponent({
      setup() {
        const { t } = useI18n();
        return () => h('span', t(pilotKey) + ' ' + t('common.language.effective', { language: localeNumber(1234.5) }));
      },
    });
    const wrapper = mount(Probe, { global: { plugins: [i18n] } });
    expect(wrapper.text()).toBe('前往生产计划建批 当前语言：1,234.5');
    setExplicitLocale('en-US');
    await whenLocaleReady();
    await wrapper.vm.$nextTick();
    expect(wrapper.text()).toBe('Create batch from a production plan Current language: 1,234.5');
    setExplicitLocale('it-IT');
    await whenLocaleReady();
    await wrapper.vm.$nextTick();
    expect(wrapper.text()).toBe('Crea lotto da un piano di produzione Lingua attuale: 1.234,5');
    expect(document.documentElement.lang).toBe('it-IT');
    expect(localeDate(new Date(2026, 10, 22))).toMatch(/nov/);
    wrapper.unmount();
  });

  it('isolates anonymous and account/factory choices and restores inheritance', async () => {
    const user = { id: 5, userType: 'factory' };
    setExplicitLocale('en-US');
    await whenLocaleReady();
    setLocaleContext(user, 'A');
    expect(effectiveLocale.value).toBe('zh-CN');
    setFactoryLocale('it-IT');
    expect(effectiveLocale.value).toBe('it-IT');
    setExplicitLocale('zh-CN');
    await whenLocaleReady();
    setLocaleContext(user, 'B');
    setFactoryLocale('not-a-supported-locale');
    expect(effectiveLocale.value).toBe('zh-CN');
    setLocaleContext(user, 'A');
    setFactoryLocale('it-IT');
    expect(effectiveLocale.value).toBe('zh-CN');
    setExplicitLocale();
    await whenLocaleReady();
    expect(effectiveLocale.value).toBe('it-IT');
    setLocaleContext();
    expect(effectiveLocale.value).toBe('en-US');
  });

  it('formats shared table cells in the selected locale and retains invalid source dates', async () => {
    setExplicitLocale('it-IT');
    await whenLocaleReady();
    expect(formatQty(null, null, 1234.5)).toBe('1.234,5');
    expect(formatDateCell(null, null, '2026-11-22')).toBe('22/11/26');
    expect(formatDateCell(null, null, '2026-99-22')).toBe('2026-99-22');
    setExplicitLocale('zh-CN');
    await whenLocaleReady();
    expect(formatDateCell(null, null, new Date(2026, 10, 22))).toBe('2026-11-22');
  });

  it('covers static menu titles and group headings in both foreign languages', async () => {
    function assertTranslated(items: MenuItem[]) {
      for (const { title, groupLabel, children } of items) {
        for (const label of [title, groupLabel]) {
          if (label && /\p{Script=Han}/u.test(label)) {
            expect(navigationLabel(label), label).not.toMatch(/\p{Script=Han}/u);
          }
        }
        if (children) assertTranslated(children);
      }
    }
    for (const locale of ['en-US', 'it-IT'] as const) {
      setExplicitLocale(locale);
      await whenLocaleReady();
      assertTranslated([...menuConfig, ...groupedMenuConfig, ...platformMenuConfig, ...financeManagerMenu, ...wholesalerMenuConfig]);
      expect(navigationLabel('六膳门')).toBe('六膳门');
    }
  });
});
