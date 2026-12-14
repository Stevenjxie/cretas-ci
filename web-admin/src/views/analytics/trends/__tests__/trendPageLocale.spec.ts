import { flushPromises, mount } from '@vue/test-utils';
import ElementPlus, { ElOption } from 'element-plus';
import { expect, it, vi } from 'vitest';
import { explicitLocale, setExplicitLocale } from '@/i18n/preferences';
import { whenLocaleReady } from '@/i18n';
import Trends from '../index.vue';

const { tenant, charts, daily, report } = vi.hoisted(() => ({
  tenant: { factoryId: 'TEST', factoryType: 'FACTORY' },
  charts: new Map<string, { title: { text: string }; series: { name: string }[] }>(),
  daily: vi.fn(),
  report: vi.fn(async () => ({ success: true, data: { productionTrend: [], qualityTrend: [], costTrend: [] } })),
}));

vi.mock('@/store/modules/auth', () => ({ useAuthStore: () => tenant }));
vi.mock('@/store/modules/permission', () => ({ usePermissionStore: () => ({ canViewPrice: true }) }));
vi.mock('@/composables/useCapability', () => ({ useCapability: () => ({ fetchCapability: vi.fn() }) }));
vi.mock('@/composables/useChartInsight', () => ({ useChartInsight: () => ({}) }));
vi.mock('@/utils/echarts', () => ({ default: { init: (el: HTMLElement) => ({
  setOption: (option: Parameters<typeof charts.set>[1]) => charts.set(el.id, option),
  resize: vi.fn(), dispose: vi.fn(),
}) } }));
vi.mock('@/api/request', () => ({ get: report }));
vi.mock('@/api/smartbi/gold', () => ({ getDailyTrend: daily }));
vi.mock('@/api/smartbi/dataRange', () => ({ getGoldDataRange: async () => null }));
vi.mock('@/api/smartbi/common', () => ({
  PYTHON_LLM_TIMEOUT_MS: 1000,
  pythonFetch: async () => ({
    monthlyTrend: [{ month: '2026-01', revenue: 30000 }],
    weekdayWeekend: { weekdayAvg: 2000, weekendAvg: 1500, weekdayDays: 20, weekendDays: 8 },
  }),
}));

it.each(['FACTORY', 'RESTAURANT'])('translates %s controls and chart labels in place', async factoryType => {
  const original = explicitLocale.value;
  const cacheKey = 'goldTrend.lastRange.TEST';
  const previous = localStorage.getItem(cacheKey);
  charts.clear();
  tenant.factoryType = factoryType;
  daily.mockResolvedValue({ points: [] });
  if (factoryType === 'RESTAURANT') {
    localStorage.setItem(cacheKey, JSON.stringify({ s: '2021-01-01', e: '2021-12-31', label: '2021全年' }));
    daily.mockResolvedValueOnce({ points: [] }).mockResolvedValue({
      points: [{ date: '2021-01-02', revenue: 50, billCount: 2, avgBillValue: 25 }],
    });
  }
  setExplicitLocale('zh-CN');
  await whenLocaleReady();
  const wrapper = mount(Trends, {
    attachTo: document.body,
    global: { plugins: [ElementPlus], stubs: {
      ChartInsight: true, CapabilityGate: { inheritAttrs: false, template: '<slot />' }, UnlockMoreCTA: true,
    } },
  });
  try {
    await flushPromises();
    const calls = [report.mock.calls.length, daily.mock.calls.length];
    for (const [locale, nav, title, refresh, periods, production, orders, fallback] of [
      ['zh-CN', '数据分析', '趋势分析', '刷新', ['全部历史', '近7天', '近30天', '近90天', '2025全年', '2024全年'], '生产趋势', '订单数', '2021全年'],
      ['en-US', 'Data analytics', 'Trend analysis', 'Refresh', ['All history', 'Last 7 days', 'Last 30 days', 'Last 90 days', 'Full year 2025', 'Full year 2024'], 'Production trend', 'Orders', 'Full year 2021'],
      ['it-IT', 'Analisi dei dati', 'Analisi dei trend', 'Aggiorna', ['Tutto lo storico', 'Ultimi 7 giorni', 'Ultimi 30 giorni', 'Ultimi 90 giorni', 'Anno 2025', 'Anno 2024'], 'Andamento della produzione', 'Ordini', 'Anno 2021'],
    ] as const) {
      setExplicitLocale(locale);
      await whenLocaleReady();
      await flushPromises();
      expect(wrapper.get('.el-breadcrumb').text()).toContain(nav);
      expect(wrapper.get('h1').text()).toBe(title);
      expect(wrapper.get('.header-right button').text()).toBe(refresh);
      expect(wrapper.findAllComponents(ElOption).map(o => o.props('label'))).toEqual(periods);
      if (factoryType === 'FACTORY') {
        expect(wrapper.findAll('.el-alert a')).toHaveLength(2);
        expect(charts.get('production-chart')?.title.text).toBe(production);
      } else {
        expect(wrapper.text()).toContain(fallback);
        expect(charts.get('gold-revenue-chart')?.series[1].name).toBe(orders);
        expect(charts.has('gold-bundle-revenue-chart')).toBe(true);
      }
      const rendered = wrapper.text() + JSON.stringify([...charts.values()]);
      expect(rendered).not.toMatch(/common\.|nav\.menu/);
      if (locale !== 'zh-CN') expect(rendered).not.toMatch(/\p{Script=Han}/u);
      expect([report.mock.calls.length, daily.mock.calls.length]).toEqual(calls);
    }
  } finally {
    wrapper.unmount();
    setExplicitLocale(original);
    if (previous === null) localStorage.removeItem(cacheKey);
    else localStorage.setItem(cacheKey, previous);
  }
});
