/**
 * 后端按价格权限去掉金额 (amountsHidden) 时, 财务分析 / 销售分析 / 财务首页:
 * 说明权限, 不显示 0, 不当成「没有数据」(不叫联系管理员导入, 不自动切到上传数据)。
 */
import { beforeEach, describe, expect, it, vi } from 'vitest';
import { flushPromises, mount } from '@vue/test-utils';

const mocks = vi.hoisted(() => ({
  get: vi.fn(), dynamic: vi.fn(), uploads: vi.fn(), table: vi.fn(), errorToast: vi.fn(),
}));
vi.mock('element-plus', async (original) => ({
  ...await original<typeof import('element-plus')>(),
  ElMessage: { error: mocks.errorToast },
}));
vi.mock('echarts-wordcloud', () => ({}));
vi.mock('@/utils/echarts', () => ({ default: { init: vi.fn(() => ({ setOption: vi.fn(), resize: vi.fn(), dispose: vi.fn(), on: vi.fn(), off: vi.fn(), clear: vi.fn() })), getInstanceByDom: vi.fn(), graphic: { LinearGradient: vi.fn() } } }));
vi.mock('@/api/request', () => ({ get: mocks.get, post: vi.fn(), default: { get: vi.fn() } }));
vi.mock('@/store/modules/auth', () => ({ useAuthStore: () => ({ factoryId: 'F006', factoryType: 'FACTORY', user: { id: 1 } }) }));
vi.mock('@/store/modules/permission', () => ({ usePermissionStore: () => ({ canViewPrice: true, canWrite: () => true, canAccess: () => true }) }));
vi.mock('vue-router', () => ({ useRoute: () => ({ query: { tab: 'profit' }, fullPath: '/x' }), useRouter: () => ({ push: vi.fn(), replace: vi.fn() }) }));
vi.mock('@/api/smartbi', async (orig) => ({
  ...(await orig<typeof import('@/api/smartbi')>()),
  getUploadHistory: mocks.uploads, getDynamicAnalysis: mocks.dynamic, getUploadTableData: mocks.table,
}));
vi.mock('@/api/smartbi/dataRange', () => ({ getGoldDataRange: vi.fn(async () => { throw new Error('no gold'); }) }));
vi.mock('@/api/smartbi/gold', () => ({ getFinanceSummary: vi.fn() }));
vi.mock('@/composables/useCapability', async () => {
  const { ref } = await import('vue');
  return { useCapability: () => ({ fetchCapability: vi.fn(), hasAll: () => true, missingOf: () => [], available: ref(true), loading: ref(false), suggestions: ref([]) }) };
});

import FinanceAnalysis from '../FinanceAnalysis.vue';
import SalesAnalysis from '../SalesAnalysis.vue';
import DashboardFinance from '@/components/dashboard/DashboardFinance.vue';
import { ApiError } from '@/types/api';

const NOTE = '[data-testid="amounts-hidden-note"]';
const stubs = {
  teleport: true, TemplateGrid: true, UnlockMoreCTA: true, DynamicChartRenderer: true, ChartInsightProvider: true,
  ChartTypeSelector: true, ChartSkeleton: true, ShippedGrossProfitCard: true, CapabilityGate: { template: '<div><slot /></div>' },
  SmartBIEmptyState: { props: ['type'], template: '<div class="empty-state">{{ type }}</div>' },
  ElAlert: { props: ['title', 'description'], template: '<div class="el-alert-stub">{{ title }}{{ description }}<slot /></div>' },
  ElEmpty: { props: ['description'], template: '<div class="el-empty-stub">{{ description }}</div>' },
};
const upload = { id: 9, fileName: 'a.xlsx', status: 'COMPLETED' };

async function show(component: unknown, data: unknown, extraStubs = {}) {
  mocks.get.mockImplementation(async (url: string) =>
    url.includes('/smart-bi/analysis/') ? { success: true, data } : { success: true, data: [] });
  const w = mount(component as never, { global: { stubs: { ...stubs, ...extraStubs }, directives: { loading: {} } } });
  for (let i = 0; i < 4; i += 1) await flushPromises();
  return w;
}

beforeEach(() => {
  Object.values(mocks).forEach(mock => mock.mockReset());
  mocks.uploads.mockResolvedValue({ success: true, data: [upload] });
  mocks.table.mockResolvedValue({ success: false });
  mocks.dynamic.mockResolvedValue({ success: true, data: { kpiCards: [], charts: [], insights: [] } });
  localStorage.clear();
  vi.spyOn(console, 'warn').mockImplementation(() => {});
});

describe('FinanceAnalysis', () => {
  const hidden = { amountsHidden: true, metrics: [], overview: { kpiCards: [], charts: {} }, trendChart: {}, overdueRanking: [] };

  it('explains the permission and neither shows zeros nor falls over to an upload', async () => {
    const w = await show(FinanceAnalysis, hidden);
    expect(w.get(NOTE).text()).toBe('当前权限下不显示金额');
    expect(w.find('[data-testid="fa-gross-profit"]').exists()).toBe(false);
    expect(w.text()).not.toContain('联系管理员');
    expect(w.text()).not.toContain('数据质量提示');
    expect(w.get('.content-section').attributes('style')).toContain('display: none');
    expect(mocks.dynamic).not.toHaveBeenCalled();
  });

  it('keeps a real zero, and an empty {} chart is not a chart', async () => {
    const w = await show(FinanceAnalysis, {
      metrics: [{ metricCode: 'GROSS_PROFIT', value: 0 }, { metricCode: 'NET_PROFIT', value: 5 }], trendChart: {},
    });
    expect(w.find(NOTE).exists()).toBe(false);
    expect(w.get('[data-testid="fa-gross-profit"]').text()).toContain('0');
    expect(w.find('.chart-empty-hint').exists()).toBe(true);
  });

  it('no system data: stays empty, never loads an upload, no data-source dropdown', async () => {
    const w = await show(FinanceAnalysis, { metrics: [] });
    expect(mocks.dynamic).not.toHaveBeenCalled();
    expect(mocks.table).not.toHaveBeenCalled();
    expect(w.text()).not.toContain('数据源');
    expect(w.text()).not.toContain('切换到已上传');
  });
});

describe('SalesAnalysis', () => {
  const count = { key: 'ORDER_COUNT', title: '订单数', value: '0', rawValue: 0, unit: '单' };

  it('reads top-level salespeople separately from the store ranking', async () => {
    const w = await show(SalesAnalysis, {
      overview: { kpiCards: [count], rankings: { top_stores: [{ name: 'Shop' }] } },
      salespersonRanking: [{ name: 'Alex', value: 375 }],
    }, { ElTable: { props: ['data'], template: '<div>{{ data[0].name }} {{ data[0].sales }}</div>' } });
    expect(w.get('.ranking-card').text()).toContain('Alex 375');
    expect(w.find('.ranking-card .empty-ranking').exists()).toBe(false);
    expect(mocks.get.mock.calls.some(([, opts]) => opts?.params?.dimension === 'salesperson')).toBe(false);
    w.unmount();
  });

  it('distinguishes missing salesperson detail from missing sales', async () => {
    const w = await show(SalesAnalysis, {
      overview: { kpiCards: [{ ...count, rawValue: 279, value: '279' }], rankings: { top_stores: [{ name: 'Shop' }] } },
      salespersonRanking: [],
    });
    expect(w.get('.empty-ranking .empty-state').attributes('title')).toBe('暂无销售员排行');
    expect(w.get('.empty-ranking .empty-state').attributes('description')).toContain('按销售员');
    w.unmount();
  });

  it('keeps the shared no-sales message when the entire period is empty', async () => {
    const w = await show(SalesAnalysis, { overview: { kpiCards: [] }, salespersonRanking: [] });
    expect(w.get('.empty-ranking .empty-state').attributes('title')).toBe('所选期间没有销售数据');
    w.unmount();
  });

  it('requests the initial overview once and leaves its 403 notification to the shared request handler', async () => {
    mocks.get.mockRejectedValue(new ApiError('权限不足', 'FORBIDDEN', 403));
    const wrapper = mount(SalesAnalysis, { global: { stubs, directives: { loading: {} } } });
    await flushPromises();
    const sales = mocks.get.mock.calls.filter(([url]) => String(url).includes('/smart-bi/analysis/sales'));
    expect(sales).toHaveLength(1);
    expect(sales[0][1]).not.toHaveProperty('_silent', true);
    expect(sales[0][1].params).not.toHaveProperty('dimension');
    expect(mocks.errorToast).not.toHaveBeenCalled();
    expect(wrapper.text()).not.toContain('所选期间没有销售数据');
    expect(wrapper.get('.content-section').attributes('style')).toContain('display: none');
    wrapper.unmount();
  });

  it('shows counts with the note, keeps the system source and does not ask for an import', async () => {
    const w = await show(SalesAnalysis, { amountsHidden: true, overview: { kpiCards: [count], rankings: {}, charts: { 销售趋势: {} } } });
    expect(w.get(NOTE).text()).toBe('当前权限下不显示金额');
    expect(w.text()).toContain('订单数');
    expect(w.text()).not.toContain('联系管理员');
    expect(w.text()).not.toContain('所选期间没有销售数据');
    expect(w.get('.content-section').attributes('style')).toContain('display: none');
    expect(mocks.dynamic).not.toHaveBeenCalled();
    const sales = mocks.get.mock.calls.filter(([url]) => String(url).includes('/smart-bi/analysis/sales'));
    // no fan-out for parts that were withheld
    expect(sales.length).toBeGreaterThan(0);
    expect(sales.filter(([, options]) => options?.params?.dimension)).toEqual([]);
  });

  it('control: without the flag the zeros are real zeros, shown as is, and no upload takes over', async () => {
    const w = await show(SalesAnalysis, { overview: { kpiCards: [count], rankings: {}, charts: {} } });
    expect(w.find(NOTE).exists()).toBe(false);
    expect(w.text()).toContain('订单数');
    expect(mocks.dynamic).not.toHaveBeenCalled();
  });
});

describe('DashboardFinance', () => {
  it('shows dashes and the note, not 0.0', async () => {
    const w = await show(DashboardFinance, { amountsHidden: true, metrics: [], trendChart: {} });
    expect(w.get(NOTE).text()).toBe('当前权限下不显示金额');
    expect(w.findAll('.stat-value').map(v => v.text())).toEqual(['—', '—', '—', '—']);
    expect(w.get('.revenue-overview').text()).toContain('当前权限下不显示金额');
    expect(w.text()).not.toContain('暂无本月收支数据');
  });

  it('keeps a real zero', async () => {
    const w = await show(DashboardFinance, {
      trendChart: { data: [{ period: '2026-11', revenue: 20000, cost: 0 }] },
      metrics: [{ metricCode: 'GROSS_PROFIT', value: 20000 }, { metricCode: 'GROSS_MARGIN', value: 100 }],
    });
    expect(w.find(NOTE).exists()).toBe(false);
    expect(w.findAll('.stat-value').map(v => v.text().replace(/\s+/g, ''))).toEqual(['2.0万元', '0.0万元', '2.0万元', '100.0%']);
  });
});
