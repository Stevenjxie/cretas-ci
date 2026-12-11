import { describe, expect, it, vi } from 'vitest';
import { flushPromises, mount } from '@vue/test-utils';
import type { FixedBiModule } from '../blacklakeFixedBi';

vi.mock('echarts-wordcloud', () => ({}));
vi.mock('@/utils/echarts', () => ({}));
vi.mock('vue-echarts', () => ({ default: { name: 'VChart', emits: ['click', 'datazoom'], template: '<div />' } }));
vi.mock('vue-router', () => ({ useRoute: () => ({ query: {} }) }));
vi.mock('../factoryChartExport', () => ({ captureFactoryChartImages: vi.fn(), buildFactoryChartExportPayload: vi.fn(), downloadFactoryChartExport: vi.fn() }));
vi.mock('../FactoryChartDetails.vue', () => ({ default: { template: '<div />' } }));
vi.mock('../FactoryChartCanvas.vue', () => ({ default: { template: '<div />' } }));
vi.mock('@/store/modules/auth', () => ({ useAuthStore: () => ({ factoryId: 'LIUSHANMEN', currentRole: 'factory_super_admin', user: { id: 42 } }) }));
vi.mock('@/api/smartbi/factory-analysis', async importOriginal => ({
  ...await importOriginal<typeof import('@/api/smartbi/factory-analysis')>(), postFactoryAnalysis: vi.fn(),
}));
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
import { defineComponent, h } from 'vue';
import Board from '../BlacklakeFixedBoard.vue';
import PageAiChatHost from '../components/analysis/PageAiChatHost.vue';
import FactoryAnalysisChat from '../FactoryAnalysisChat.vue';
import { getExternalProduction } from '@/api/smartbi/factoryGold';
import { postFactoryAnalysis } from '@/api/smartbi/factory-analysis';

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
  it('opens the existing Blacklake conversation from the production board header without sending a question', async () => {
    const post = vi.mocked(postFactoryAnalysis);
    post.mockClear();
    const wrapper = mount(Board, {
      props: { factoryId: 'LIUSHANMEN', module: 'production', defaultPeriod: null, overview: null },
      global: { stubs: {
        ...stubs, ElDrawer: { props: ['modelValue'], template: '<div v-if="modelValue"><slot /></div>' },
      } },
    });
    try {
      expect(wrapper.findComponent(FactoryAnalysisChat).exists()).toBe(false);
      const entry = 'header [data-testid="blacklake-board-ask"]';
      await wrapper.get(entry).trigger('click');
      await vi.waitFor(() => expect(wrapper.getComponent(FactoryAnalysisChat).props()).toMatchObject({
        blacklake: true, autoSend: false,
      }));
      expect(post).not.toHaveBeenCalled();
    } finally {
      wrapper.unmount();
    }
  });

  it('under the unified page AI host the board shows one ask entry, which opens the same Blacklake conversation', async () => {
    const post = vi.mocked(postFactoryAnalysis);
    post.mockClear();
    const Wrapped = defineComponent({ setup: () => () => h(PageAiChatHost, null, {
      default: () => h(Board, { factoryId: 'LIUSHANMEN', module: 'production', defaultPeriod: null, overview: null }),
    }) });
    const wrapper = mount(Wrapped, {
      attachTo: document.body,
      global: { stubs: {
        ...stubs, AnalysisChatPanel: true,
        ElDrawer: { props: ['modelValue'], template: '<div v-if="modelValue"><slot /></div>' },
      } },
    });
    try {
      await flushPromises();
      expect(wrapper.findAll('[data-testid="blacklake-board-ask"]')).toHaveLength(0);
      const toggles = wrapper.findAll('[data-testid="page-ai-toggle"]');
      expect(toggles).toHaveLength(1);
      await toggles[0].trigger('click');
      await vi.waitFor(() => expect(wrapper.getComponent(FactoryAnalysisChat).props()).toMatchObject({
        blacklake: true, autoSend: false,
      }));
      expect(post).not.toHaveBeenCalled();
    } finally {
      wrapper.unmount();
      document.body.innerHTML = '';
    }
  });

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

it.each([
  ['成品入库良品', '2026-10-28', 'good', '成品入库', 'KG', 2682.13, '2,682.13 KG'],
  ['砍排修油报工不良率（盒）', '2026-11-08', 'defect_rate', '砍排修油', '盒', 27500 / 2330.79, '11.8 %'],
] as const)('auto-sends the point selected on %s with its metric and raw value', async (title, date, metric, process, unit, value, shown) => {
  const production = vi.mocked(getExternalProduction);
  const original = production.getMockImplementation()!;
  production.mockImplementation(async (...args) => {
    const result = await original(...args);
    return { ...result, data: { ...result.data!, rows: [
      { reportDate: '2026-10-28', processName: '成品入库', productCode: 'BCP2026100003', productName: '牛肉丝/片缓化料', unit: 'KG', goodQty: 2682.13, defectQty: 0, reportCount: 1 },
      { reportDate: '2026-11-08', processName: '砍排修油', productCode: 'CP202610120011', productName: '嫩滑牛肉片', unit: '盒', goodQty: 2055.79, defectQty: 275, reportCount: 1 },
    ] } };
  });
  const post = vi.mocked(postFactoryAnalysis);
  post.mockReset().mockResolvedValue({ success: false, message: 'fixture' });
  const w = mount(Board, {
    props: { factoryId: 'LIUSHANMEN', module: 'overview', defaultPeriod: ['2026-10-01', '2026-11-30'], overview: null },
    global: { stubs: { ...stubs, BlacklakeFixedChart: false, ElDialog: true,
      ElDrawer: { props: ['modelValue'], template: '<div v-if="modelValue"><slot /></div>' },
    } },
  });
  try {
    await flushPromises();
    const chart = w.findAll('[data-testid="blacklake-fixed-chart"]').find(item => item.get('h3').text().startsWith(title));
    expect(chart).toBeDefined();
    await chart!.get('[data-testid="blacklake-chart-verify-row"]').trigger('click');
    await chart!.get('[data-testid="blacklake-chart-drill-ask"]').trigger('click');
    await vi.waitFor(() => expect(post).toHaveBeenCalledTimes(1), { timeout: 8000 });
    expect(w.findComponent(FactoryAnalysisChat).exists()).toBe(true);
    const [factory, payload] = post.mock.calls[0];
    expect(factory).toBe('LIUSHANMEN');
    expect(payload.question).toContain(`只看「${title}」在 ${date} 这一点（${shown}）`);
    expect(payload.question).toContain(`该点原始行：日期=${date}`);
    expect(payload).toMatchObject({ pointFocus: { metric, date, process, unit, comparisonStart: '2026-10-01', comparisonEnd: '2026-11-30' } });
    expect(payload.pointFocus?.value).toBeCloseTo(value, 10);
  } finally {
    w.unmount();
    production.mockImplementation(original);
  }
}, 12000);
