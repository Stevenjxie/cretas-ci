import { flushPromises, mount } from '@vue/test-utils';
import ElementPlus, { ElDatePicker } from 'element-plus';
import { expect, it, vi } from 'vitest';
import FactoryCostAnalysis from '../FactoryCostAnalysis.vue';

const { pythonFetch } = vi.hoisted(() => ({ pythonFetch: vi.fn() }));
vi.mock('@/api/smartbi/common', () => ({ pythonFetch, PYTHON_LLM_TIMEOUT_MS: 300000 }));
vi.mock('@/api/request', () => ({ default: { get: vi.fn().mockResolvedValue({ data: [] }) } }));
vi.mock('@/store/modules/auth', () => ({ useAuthStore: () => ({ factoryId: 'F006' }) }));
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
