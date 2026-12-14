// @vitest-environment jsdom
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { flushPromises, mount } from '@vue/test-utils';
import ElementPlus from 'element-plus';
import { i18n } from '@/i18n';


const mocks = vi.hoisted(() => ({ get: vi.fn() }));
vi.mock('echarts-wordcloud', () => ({}));
vi.mock('@/utils/echarts', () => ({ default: { init: vi.fn(() => ({ setOption: vi.fn(), resize: vi.fn(), dispose: vi.fn(), on: vi.fn(), off: vi.fn(), clear: vi.fn() })), getInstanceByDom: vi.fn(), graphic: { LinearGradient: vi.fn() } } }));
vi.mock('@/api/request', () => ({ get: mocks.get, post: vi.fn(), default: { get: vi.fn() } }));
vi.mock('@/store/modules/auth', () => ({ useAuthStore: () => ({ factoryId: 'TEST_AR', factoryType: 'FACTORY', user: { id: 1 } }) }));
vi.mock('@/store/modules/permission', () => ({ usePermissionStore: () => ({ canViewPrice: true, canWrite: () => true, canAccess: () => true }) }));
vi.mock('vue-router', () => ({ useRoute: () => ({ query: { tab: 'receivable' }, fullPath: '/x' }), useRouter: () => ({ push: vi.fn(), replace: vi.fn() }) }));
vi.mock('@/api/smartbi', async (orig) => ({
  ...(await orig<typeof import('@/api/smartbi')>()),
  getUploadHistory: vi.fn(async () => ({ success: true, data: [] })),
}));
vi.mock('@/api/smartbi/dataRange', () => ({ getGoldDataRange: vi.fn(async () => { throw new Error('no gold'); }) }));
vi.mock('@/api/smartbi/gold', () => ({ getFinanceSummary: vi.fn() }));
vi.mock('@/composables/useCapability', async () => {
  const { ref } = await import('vue');
  return { useCapability: () => ({ fetchCapability: vi.fn(), hasAll: () => true, missingOf: () => [], available: ref(true), loading: ref(false), suggestions: ref([]) }) };
});

import FinanceAnalysis from '../FinanceAnalysis.vue';


const stubs = { teleport: true, TemplateGrid: true, UnlockMoreCTA: true, DynamicChartRenderer: true, ChartInsightProvider: true, ChartTypeSelector: true, ShippedGrossProfitCard: true, CapabilityGate: { template: '<div><slot /></div>' } };

async function mountPage(data: Record<string, unknown>) {
  mocks.get.mockImplementation(async (url: string) => {
    if (url.includes('/smart-bi/analysis/finance')) return { success: true, data };
    return { success: true, data: [] };
  });
  vi.spyOn(console, 'warn').mockImplementation(() => {});
  const w = mount(FinanceAnalysis, { global: { plugins: [ElementPlus], stubs } });
  await flushPromises();
  await flushPromises();
  return w;
}


afterEach(() => { vi.restoreAllMocks(); });

describe('receivables', () => {
  beforeEach(() => { i18n.global.locale.value = 'en-US'; });
  it.each([
    ['OK', 0, 'Current ledger', '0.00'],
    ['OK', -23.56, 'Current ledger', '-23.56'],
    ['UNAVAILABLE', null, 'Temporarily unavailable', ''],
    ['EMPTY', null, 'No data', ''],
  ])('shows the source and preserves %s / %s', async (status, value, label, amount) => {
    const page = await mountPage({
      metrics: [{ metricCode: 'AR_BALANCE', value, arSource: { label, status, uploadStatus: 'EMPTY', trendStatus: 'EMPTY' } }],
    });
    try {
      expect(page.get('[data-testid="ar-source"]').text()).toBe(label);
      const values = page.findAll('.kpi-section .kpi-value');
      expect(values).toHaveLength(value == null ? 0 : 1);
      if (value != null) expect(values[0].text()).toContain(amount);
      expect(page.text()).toContain('No uploaded data');
    } finally { page.unmount(); }
  });

  it('hides ledger and upload information when permission is revoked', async () => {
    const page = await mountPage({ amountsHidden: true, metrics: null });
    expect(page.find('[data-testid="ar-source"]').exists()).toBe(false);
    expect(page.find('.ar-upload-note').exists()).toBe(false);
    expect(page.find('.kpi-section').exists()).toBe(false);
    page.unmount();
  });
});
