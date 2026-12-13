import { mount } from '@vue/test-utils';
import ElementPlus from 'element-plus';
import { expect, it, vi } from 'vitest';
import { explicitLocale, setExplicitLocale } from '@/i18n/preferences';
import Trends from '../index.vue';

vi.mock('@/store/modules/auth', () => ({ useAuthStore: () => ({ factoryId: 'TEST', factoryType: 'FACTORY' }) }));
vi.mock('@/store/modules/permission', () => ({ usePermissionStore: () => ({ canViewPrice: true }) }));
vi.mock('@/composables/useCapability', () => ({ useCapability: () => ({ fetchCapability: vi.fn() }) }));
vi.mock('@/utils/echarts', () => ({ default: { init: () => ({ setOption: vi.fn(), resize: vi.fn(), dispose: vi.fn() }) } }));
vi.mock('@/api/smartbi/common', () => ({ getPythonAuthHeaders: async () => ({}) }));
vi.mock('@/api/smartbi/dataRange', () => ({ getGoldDataRange: async () => null }));
vi.mock('@/api/smartbi/gold', () => ({ getDailyTrend: async () => ({ success: false }) }));
vi.mock('@/api/request', () => ({
  get: async () => {
    const points = [{ date: '2026-10-03', value: 85 }, { date: '2026-10-04', value: 90 }];
    return { success: true, data: { productionTrend: points, qualityTrend: points, costTrend: points } };
  },
}));

it('sends localized series_metric values on initial load and language switches without reloading data', async () => {
  const original = explicitLocale.value;
  const metrics: string[] = [];
  vi.stubGlobal('fetch', async (url: string, init: RequestInit) => {
    if (url.endsWith('/api/smartbi/chart-insight')) metrics.push(JSON.parse(String(init.body)).series_metric);
    return Response.json({ success: false, code: 'RESULT_UNAVAILABLE' });
  });
  setExplicitLocale('it-IT');
  const wrapper = mount(Trends, {
    attachTo: document.body,
    global: { plugins: [ElementPlus], stubs: { CapabilityGate: true, UnlockMoreCTA: true, ChartInsight: true } },
  });
  try {
    for (const [locale, expected] of [
      ['it-IT', ['Produzione giornaliera（kg）', 'Tasso di conformità（%）', 'Costo giornaliero（元）']],
      ['en-US', ['Daily output（kg）', 'Pass rate（%）', 'Daily cost（元）']],
      ['zh-CN', ['日产量（kg）', '合格率（%）', '日成本（元）']],
    ] as const) {
      setExplicitLocale(locale);
      await vi.waitFor(() => expect(metrics).toHaveLength(3));
      expect(metrics.splice(0).sort()).toEqual([...expected].sort());
    }
  } finally {
    wrapper.unmount();
    vi.unstubAllGlobals();
    setExplicitLocale(original);
  }
});
