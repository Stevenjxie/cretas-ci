import { afterEach, describe, expect, it } from 'vitest';
import { flushPromises, mount } from '@vue/test-utils';
import ElementPlus from 'element-plus';
import { loadLocaleModule } from '@/i18n';
import { explicitLocale, setExplicitLocale } from '@/i18n/preferences';
import PeriodSelector, { type PeriodSelection } from '../PeriodSelector.vue';

const initialLocale = explicitLocale.value;
afterEach(() => setExplicitLocale(initialLocale));

describe('PeriodSelector locale', () => {
  it.each([
    ['it-IT', 'ott 2026', 'set', 'ott'],
    ['en-US', 'Oct 2026', 'Sep', 'Oct'],
    ['zh-CN', '2026年10-10月', '9', '10'],
  ])('renders the query period and comparison in %s', async (locale, october, sep, oct) => {
    setExplicitLocale(locale);
    await loadLocaleModule('smartbi');
    const period = (type: PeriodSelection['type'], value: PeriodSelection['value']): PeriodSelection =>
      ({ type, value, year: 2026, compareEnabled: true });
    const wrapper = mount(PeriodSelector, {
      props: { modelValue: period('month_range', ['2026-10', '2026-10']), showAllHistory: true },
      global: { plugins: [ElementPlus] },
    });
    try {
      await flushPromises();
      const label = () => wrapper.get('.summary-main').text();
      function checkLanguage() {
        if (locale !== 'zh-CN') expect(wrapper.text()).not.toMatch(/[\u3400-\u9fff]/u);
      }
      expect(label()).toBe(october);
      expect(wrapper.get('.summary-compare').text()).toContain(october.replace('2026', '2025'));
      checkLanguage();
      for (const [selection, parts] of [
        [period('month_range', ['2026-09', '2026-10']), [sep, oct, '2026']],
        [period('month', '2026-10'), [oct, '2026']],
        [period('year', '2026'), ['2026']],
        [period('quarter', '2026-Q2'), ['Q2', '2026']],
        [period('quarter_range', ['2026-Q1', '2026-Q3']), ['Q1', 'Q3', '2026']],
        [period('custom', ['2025-09', '2026-10']), [sep, '2025', oct, '2026']],
      ] as const) {
        await wrapper.setProps({ modelValue: selection });
        for (const part of parts) expect(label()).toContain(part);
        checkLanguage();
      }
    } finally {
      wrapper.unmount();
    }
  });
});
