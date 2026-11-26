/**
 * B484-SRC: 销售/财务分析页没有「数据源」下拉, 数据只跟日期/维度/类别筛选走。
 * 系统里没有数据时如实显示空状态, 不会自动切到任何上传文件(不管它是不是销售数据)。
 */
import { beforeEach, describe, expect, it, vi } from 'vitest';
import { flushPromises, mount } from '@vue/test-utils';

const mocks = vi.hoisted(() => ({ get: vi.fn(), dynamic: vi.fn(), uploads: vi.fn(), table: vi.fn() }));
vi.mock('echarts-wordcloud', () => ({}));
vi.mock('@/utils/echarts', () => ({ default: { init: vi.fn(() => ({ setOption: vi.fn(), resize: vi.fn(), dispose: vi.fn(), on: vi.fn(), off: vi.fn(), clear: vi.fn() })), getInstanceByDom: vi.fn(), graphic: { LinearGradient: vi.fn() } } }));
vi.mock('@/api/request', () => ({ get: mocks.get, post: vi.fn(), default: { get: vi.fn() } }));
vi.mock('@/store/modules/auth', () => ({ useAuthStore: () => ({ factoryId: 'F006', factoryType: 'FACTORY', user: { id: 1 } }) }));
vi.mock('@/store/modules/permission', () => ({ usePermissionStore: () => ({ canViewPrice: true, canWrite: () => true, canAccess: () => true }) }));
vi.mock('vue-router', () => ({ useRoute: () => ({ query: {}, fullPath: '/x' }), useRouter: () => ({ push: vi.fn(), replace: vi.fn() }) }));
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

const stubs = {
  teleport: true, TemplateGrid: true, UnlockMoreCTA: true, DynamicChartRenderer: true, ChartInsightProvider: true,
  ChartSkeleton: true, ShippedGrossProfitCard: true, CapabilityGate: { template: '<div><slot /></div>' },
  SmartBIEmptyState: { props: ['type'], template: '<div class="empty-state">{{ type }}</div>' },
  ElAlert: { props: ['title', 'description'], template: '<div class="el-alert-stub">{{ title }}{{ description }}<slot /></div>' },
  ElEmpty: { props: ['description'], template: '<div class="el-empty-stub">{{ description }}</div>' },
};
// 味美式上传的生产表: 英文列名, 不是销售数据
const productionUpload = { id: 9, fileName: '味美10月-05-和面_日汇总-编码修正.xlsx', sheetName: '和面', tableType: 'PRODUCTION', status: 'COMPLETED' };

async function show(component: unknown, data: unknown) {
  mocks.get.mockImplementation(async (url: string) =>
    url.includes('/smart-bi/analysis/') ? { success: true, data } : { success: true, data: [] });
  const w = mount(component as never, { global: { stubs, directives: { loading: {} } } });
  for (let i = 0; i < 4; i += 1) await flushPromises();
  return w;
}

beforeEach(() => {
  Object.values(mocks).forEach(mock => mock.mockReset());
  mocks.uploads.mockResolvedValue({ success: true, data: [productionUpload] });
  mocks.table.mockResolvedValue({ success: false });
  mocks.dynamic.mockResolvedValue({
    success: true,
    data: { kpiCards: [{ title: 'input_quantity', value: '12.7万', rawValue: 127000 }, { title: 'labor_hours', value: '3821', rawValue: 3821 }], charts: [], insights: [] },
  });
  localStorage.clear();
  vi.spyOn(console, 'warn').mockImplementation(() => {});
});

describe('SalesAnalysis follows the filters, not an uploaded file', () => {
  it('has no data-source dropdown and, with no system sales, shows the empty state and never reads an upload', async () => {
    const w = await show(SalesAnalysis, { overview: { kpiCards: [], rankings: {}, charts: {} } });
    expect(w.text()).not.toContain('数据源');
    expect(w.text()).not.toContain('系统数据');
    expect(w.text()).toContain('所选期间没有销售数据');
    expect(w.text()).not.toContain('切换到已上传');
    expect(mocks.dynamic).not.toHaveBeenCalled();
    expect(mocks.table).not.toHaveBeenCalled();
    // 阳性对照: 页面确实请求了系统销售接口
    expect(mocks.get.mock.calls.some(([url]) => String(url).includes('/smart-bi/analysis/sales'))).toBe(true);
    // 生产表的列名不会出现在页面上
    expect(w.text()).not.toContain('input_quantity');
    expect(w.text()).not.toContain('labor_hours');
  });

  it('ignores a dataSource left in the old saved filters', async () => {
    const keys = Object.keys(localStorage);
    expect(keys).toEqual([]);
    // 旧版本存的是 { dimensionType, categoryFilter, dataSource } 之一, 键名不确定时对所有键都写一份
    const stale = JSON.stringify({ dimensionType: 'weekly', categoryFilter: 'all', dataSource: '9' });
    const setItem = vi.spyOn(Storage.prototype, 'setItem');
    await show(SalesAnalysis, { overview: { kpiCards: [], rankings: {}, charts: {} } });
    const saveKey = setItem.mock.calls.find(([, v]) => String(v).includes('dimensionType'))?.[0] as string | undefined;
    expect(saveKey).toBeTruthy();
    // 保存出来的筛选里不再有 dataSource
    expect(String(setItem.mock.calls.find(([k]) => k === saveKey)?.[1])).not.toContain('dataSource');
    setItem.mockRestore();
    localStorage.setItem(saveKey as string, stale);
    const w = await show(SalesAnalysis, { overview: { kpiCards: [], rankings: {}, charts: {} } });
    expect(mocks.dynamic).not.toHaveBeenCalled();
    expect(w.text()).not.toContain('input_quantity');
  });

  it('a real zero KPI is shown, not treated as missing data', async () => {
    const zero = { key: 'ORDER_COUNT', title: '订单数', value: '0', rawValue: 0, unit: '单' };
    const w = await show(SalesAnalysis, { overview: { kpiCards: [zero], rankings: {}, charts: {} } });
    expect(w.text()).toContain('订单数');
    expect(w.text()).not.toContain('所选期间没有销售数据');
    expect(mocks.dynamic).not.toHaveBeenCalled();
  });
});

describe('FinanceAnalysis follows the filters, not an uploaded file', () => {
  it('has no data-source dropdown, never reads an upload even with no system data', async () => {
    const w = await show(FinanceAnalysis, { metrics: [] });
    expect(w.text()).not.toContain('数据源');
    expect(w.text()).not.toContain('切换到已上传');
    expect(mocks.dynamic).not.toHaveBeenCalled();
    expect(mocks.table).not.toHaveBeenCalled();
    expect(mocks.get.mock.calls.some(([url]) => String(url).includes('/smart-bi/analysis/'))).toBe(true);
    expect(w.text()).not.toContain('input_quantity');
  });
});
