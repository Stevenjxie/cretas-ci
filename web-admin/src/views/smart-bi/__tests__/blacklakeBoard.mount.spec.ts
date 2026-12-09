import { describe, expect, it, vi } from 'vitest';
import { flushPromises, mount } from '@vue/test-utils';
import type { FixedBiModule } from '../blacklakeFixedBi';

vi.mock('echarts-wordcloud', () => ({}));
vi.mock('../BlacklakeFixedChart.vue', () => ({ default: { name: 'BlacklakeFixedChart', props: ['chart'], template: '<div class="test-chart">{{ chart.key }}</div>' } }));
vi.mock('@/views/production-analytics/BlacklakeCostAnalysis.vue', () => ({ default: { name: 'BlacklakeCostAnalysis', props: ['detailsOnly'], template: '<div class="test-cost">{{ detailsOnly ? "details" : "full" }}</div>' } }));
vi.mock('@/views/production-analytics/CostLaborReview.vue', () => ({ default: { name: 'CostLaborReview', template: '<div />' } }));
vi.mock('@/api/smartbi/factoryGold', () => ({
  getExternalProduction: vi.fn(async () => ({ success: true, data: { rows: [
    { reportDate: '2026-11-10', processName: '成品入库', productCode: 'CP1', productName: '牛腩', unit: 'KG', goodQty: 100, defectQty: 0, reportCount: 20 },
    { reportDate: '2026-11-10', processName: '砍排修油', productCode: 'BCP1', productName: '牛腩半成品', unit: 'KG', goodQty: 90, defectQty: 10, reportCount: 20 },
  ], snapshotCollectedAt: '2026-11-27T00:00:00Z' } })),
  getExternalCost: vi.fn(async () => ({ success: true, data: { permissionMessage: null, summary: { totalCost: 120, issuedMaterialCost: 40, unitCosts: [] }, products: [{ productName: 'A', productCode: 'A', totalCost: 120 }], daily: [{ costDate: '2026-11-10', totalCost: 120 }], workOrders: [], materialIssues: [{ issueDate: '2026-11-10', materialName: 'A', materialCode: 'A', issueCost: 40, unit: 'KG', quantity: 1 }] } })),
  getReportComparison: vi.fn(),
}));
import Board from '../BlacklakeFixedBoard.vue';
import { getExternalProduction } from '@/api/smartbi/factoryGold';

const stubs = {
  BlacklakeFixedChart: { props: ['chart'], template: '<div class="test-chart">{{ chart.key }}</div>' },
  BlacklakeCostAnalysis: { props: ['detailsOnly'], template: '<div class="test-cost">{{ detailsOnly ? "details" : "full" }}</div>' },
  CostLaborReview: true, RouterLink: { template: '<a><slot /></a>' },
  ElButton: { template: '<button><slot /></button>' },
  ElTabs: { template: '<div><slot /></div>' }, ElTabPane: true, ElDatePicker: true, ElDrawer: true, ElEmpty: true,
};
async function show(module: FixedBiModule, period: [string, string] = ['2026-11-10', '2026-11-10']) {
  const wrapper = mount(Board, { props: { factoryId: 'LIUSHANMEN', module, defaultPeriod: period, overview: { earliestActivityDate: '2026-10-15', snapshotCollectedAt: '2026-11-27T00:00:00Z', latestReportDate: '2026-11-10' } as never }, global: { stubs } });
  await flushPromises();
  return wrapper;
}
describe('Blacklake board module rendering', () => {
  it('renders synthesis findings as visible page content', async () => {
    const w = await show('factory');
    const synthesis = w.get('[data-testid="blacklake-synthesis"]');
    expect(synthesis.find('template').exists()).toBe(false);
    expect(synthesis.get('li').text()).toContain('成品入库');
    w.unmount();
  });
  it.each<FixedBiModule>(['cost', 'costVariance', 'costExceptions'])('%s shows full cost analysis', async module => {
    const w = await show(module);
    expect(w.get('.test-cost').text()).toBe('full');
    expect(w.findAll('.test-chart')).toHaveLength(0);
    expect(w.get('[data-testid="blacklake-synthesis"]').text()).not.toContain('未采到快照');
    w.unmount();
  });
  it('finance uses production snapshot for gap analysis', async () => {
    const w = await show('finance');
    expect(w.get('[data-testid="blacklake-synthesis"]').text()).not.toContain('未采到快照');
    w.unmount();
  });
  it('cost summary keeps the data-gap warning in its top-5 list, with no collapse toggle (B530)', async () => {
    const w = await show('cost', ['2026-11-10', '2026-11-12']);
    const synthesis = w.get('[data-testid="blacklake-synthesis"]');
    const findings = synthesis.findAll('[data-testid="analysis-summary-item"]');
    expect(findings.length).toBeGreaterThan(0);
    expect(findings.length).toBeLessThanOrEqual(5);
    expect(findings.map(item => item.text()).join(' ')).toContain('2026-11-11, 2026-11-12 黑湖没有报工');
    expect(synthesis.text()).not.toMatch(/展开全部|收起/);
    w.unmount();
  });
  it('warns when history needed for low-activity detection cannot be loaded', async () => {
    const mock = vi.mocked(getExternalProduction);
    const original = mock.getMockImplementation()!;
    mock.mockImplementation(async (...args) => {
      if (args[0].startDate === '2026-08-12') throw new Error('history unavailable');
      return original(...args);
    });
    try {
      const w = await show('factory');
      expect(w.get('[data-testid="blacklake-synthesis"]').text()).toContain('历史报工读取失败');
      w.unmount();
    } finally { mock.mockImplementation(original); }
  });
  it.each<FixedBiModule>(['kpi', 'indicator'])('%s shows missing-data cards, no chart wall', async module => {
    const w = await show(module);
    expect(w.get('[data-testid="blacklake-kpis"]').text()).toContain('黑湖未提供');
    expect(w.findAll('.test-chart')).toHaveLength(0);
    w.unmount();
  });
  it.each<FixedBiModule>(['dashboard', 'overview', 'factory', 'report', 'trend', 'finance', 'production'])('%s renders bounded charts', async module => {
    const w = await show(module);
    const keys = w.findAll('.test-chart').map(c => c.text());
    expect(keys.length).toBeGreaterThan(0);
    expect(keys.length).toBeLessThanOrEqual(module === 'report' ? 3 : 8);
    if (module === 'finance') expect(keys.every(k => k.startsWith('cost-'))).toBe(true);
    if (module === 'production') expect(keys.every(k => /^(quality|stage)-/.test(k))).toBe(true);
    if (module === 'trend') expect(keys.every(k => /^(finished-|cost-daily|issues-daily)/.test(k))).toBe(true);
    w.unmount();
  });
  it('factory expansion preserves every chart once', async () => {
    const w = await show('factory');
    const before = w.findAll('.test-chart').length;
    expect(w.findAll('.test-chart').map(c => c.text())).toContain('issues-value');
    for (const button of w.findAll('.group button')) await button.trigger('click');
    const keys = w.findAll('.test-chart').map(c => c.text());
    expect(keys.length).toBeGreaterThan(before);
    expect(new Set(keys).size).toBe(keys.length);
    expect(keys).toContain('issues-value');
    w.unmount();
  });
  it('report has no navigation to absent chart groups', async () => {
    const w = await show('report');
    expect(w.findAll('.test-chart').length).toBeGreaterThan(0);
    expect(w.find('.group-nav').exists()).toBe(false);
    const factory = await show('factory');
    expect(factory.find('.group-nav').exists()).toBe(true);
    w.unmount();
    factory.unmount();
  });
});
