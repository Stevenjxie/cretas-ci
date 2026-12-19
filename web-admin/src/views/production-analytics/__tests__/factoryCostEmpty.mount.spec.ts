import { flushPromises, mount } from '@vue/test-utils';
import ElementPlus, { ElDatePicker } from 'element-plus';
import { expect, it, vi } from 'vitest';
import FactoryCostAnalysis from '../FactoryCostAnalysis.vue';

const { pythonFetch, auth } = vi.hoisted(() => ({ pythonFetch: vi.fn(), auth: { factoryId: 'F006' } }));
vi.mock('@/api/smartbi/common', () => ({ pythonFetch, PYTHON_LLM_TIMEOUT_MS: 300000 }));
vi.mock('@/api/request', () => ({ default: { get: vi.fn().mockResolvedValue({ data: [] }) } }));
vi.mock('@/store/modules/auth', () => ({ useAuthStore: () => auth }));
vi.mock('@/store/modules/permission', () => ({ usePermissionStore: () => ({ canViewPrice: true }) }));
vi.mock('@/utils/echarts', () => ({
  default: { init: () => ({ setOption: vi.fn(), resize: vi.fn(), dispose: vi.fn() }) },
}));

it('B133 切到无生产成本的期间时，不能把上期金额、图表或图下分析留在当前页', async () => {
  vi.useFakeTimers({ toFake: ['Date'] });
  vi.setSystemTime(new Date('2026-11-26T12:00:00'));
  const totals = { totalCost: 456, totalMaterialCost: 400, totalLaborCost: 56, batchCount: 2 };
  const periods: string[] = [];
  pythonFetch.mockImplementation(async (path: string) => {
    const url = new URL(path, 'https://fixture.invalid');
    if (url.pathname !== '/api/smartbi/factory/cost-structure') return { success: true, data: null };
    periods.push(url.search);
    const available = url.searchParams.get('endDate') === '2026-11-26';
    return {
      success: true,
      data: available
        ? { rows: [{ statDate: '2026-11-26', ...totals }], summary: totals }
        : { rows: [], summary: null },
    };
  });
  const page = mount(FactoryCostAnalysis, {
    global: { plugins: [ElementPlus], stubs: { ChartInsightProvider: true } },
  });
  try {
    await flushPromises();
    expect(page.get('.fca-kpi-row').text()).toContain('¥456');
    expect(page.find('.fca-chart-body').exists()).toBe(true);
    expect(page.find('chart-insight-provider-stub').exists()).toBe(true);

    periods.length = 0;
    const picker = page.getComponent(ElDatePicker);
    const range = ['2026-11-27', '2026-11-27'];
    picker.vm.$emit('update:modelValue', range);
    picker.vm.$emit('change', range);
    await flushPromises();

    expect(periods).toContain('?factory_id=F006&startDate=2026-11-27&endDate=2026-11-27');
    expect(periods).toContain('?factory_id=F006&startDate=2026-11-26&endDate=2026-11-26');
    expect(page.get('.fca-empty-title').text()).toBe('该工厂暂无生产成本数据');
    expect(page.text()).not.toContain('¥456');
    expect(page.find('.fca-kpi-row, .fca-chart-body, chart-insight-provider-stub').exists()).toBe(false);
  } finally {
    page.unmount();
    vi.useRealTimers();
  }
});

it.each([
  [false, '所选期间暂无黑湖成本数据'],
  [true, '所选期间暂无黑湖工单成本和生产领料'],
] as const)('B133 六膳门切换到空期间（有快照 %s）清除黑湖金额、趋势和图下分析', async (hasSnapshot, message) => {
  vi.useFakeTimers({ toFake: ['Date'] });
  vi.setSystemTime(new Date('2026-11-26T12:00:00'));
  auth.factoryId = 'LIUSHANMEN';
  const metrics = {
    totalCost: 876, materialCost: 800, laborCost: 76, workOrderCount: 1,
    unitCosts: [], inputByUnit: [], yieldRate: null, issuedMaterialCost: 800,
  };
  const snapshot = {
    sourceSystem: 'blacklake', sourceLabel: '黑湖', costCollectedAt: '2026-11-26T01:00:00Z',
    issueCollectedAt: null, stale: false, permissionMessage: null,
    products: [], workOrders: [], materialIssues: [], summary: null, daily: [],
  };
  const requests: string[] = [];
  pythonFetch.mockImplementation(async (path: string) => {
    requests.push(path);
    const url = new URL(path, 'https://fixture.invalid');
    if (url.pathname === '/api/smartbi/factory/external-production/overview') {
      return { success: true, data: { sourceSystem: 'blacklake' } };
    }
    if (url.pathname !== '/api/smartbi/factory/external-cost') return { success: true, data: null };
    const available = url.searchParams.get('endDate') === '2026-11-26';
    return {
      success: true,
      data: available
        ? { ...snapshot, summary: metrics, daily: [{ ...metrics, costDate: '2026-11-26' }] }
        : hasSnapshot ? snapshot : null,
    };
  });
  const page = mount(FactoryCostAnalysis, {
    global: {
      plugins: [ElementPlus],
      stubs: { ChartInsightProvider: true, RouterLink: true, BlacklakeCostOverview: true },
    },
  });
  try {
    await flushPromises();
    expect(page.get('.blacklake-cost .kpis').text()).toContain('876.00');
    expect(page.find('.blacklake-cost .cost-chart').exists()).toBe(true);
    expect(page.find('.blacklake-cost chart-insight-provider-stub').exists()).toBe(true);

    requests.length = 0;
    const picker = page.getComponent(ElDatePicker);
    const range = ['2026-11-27', '2026-11-27'];
    picker.vm.$emit('update:modelValue', range);
    picker.vm.$emit('change', range);
    await flushPromises();

    expect(requests).toEqual([
      '/api/smartbi/factory/external-cost?factory_id=LIUSHANMEN&startDate=2026-11-27&endDate=2026-11-27&configuredSource=true',
    ]);
    expect(page.get('.el-empty__description').text()).toBe(message);
    expect(page.find('.blacklake-cost').exists()).toBe(hasSnapshot);
    expect(page.text()).not.toContain('876.00');
    expect(page.find('.kpis, .cost-chart, chart-insight-provider-stub, .fca-kpi-row, .fca-chart-body').exists()).toBe(false);
  } finally {
    page.unmount();
    auth.factoryId = 'F006';
    vi.useRealTimers();
  }
});
