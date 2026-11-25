/**
 * 黑湖成本页「产品平均单位成本」图：按计量单位分组，不跨单位混轴。
 * 守的行为：每个单位一张图、默认工单数最多的单位、组内降序、标题/图下分析/dataVersion 与图同口径、
 * 缺单位成本的产品不当 0、仅人工产品留图但不进分析。
 */
import { flushPromises, mount, RouterLinkStub } from '@vue/test-utils';
import ElementPlus from 'element-plus';
import { afterEach, describe, expect, it, vi } from 'vitest';
import { setExplicitLocale } from '@/i18n/preferences';
import type { ExternalCostData, ExternalCostMetrics } from '@/api/smartbi/factoryGold';
import ChartInsightProvider from '@/views/smart-bi/components/ChartInsightProvider.vue';
import BlacklakeCostAnalysis from '../BlacklakeCostAnalysis.vue';
import BlacklakeBarChart from '../BlacklakeBarChart.vue';

const { setOption } = vi.hoisted(() => ({ setOption: vi.fn() }));
vi.mock('@/api/smartbi/common', () => ({
  pythonFetch: vi.fn(), PYTHON_LLM_TIMEOUT_MS: 300000, getPythonAuthHeaders: async () => ({}),
}));
vi.mock('@/api/request', () => ({ default: { get: vi.fn().mockResolvedValue({ data: [] }) } }));
vi.mock('@/store/modules/auth', () => ({ useAuthStore: () => ({ factoryId: 'LIUSHANMEN' }) }));
vi.mock('@/store/modules/permission', () => ({ usePermissionStore: () => ({ canViewPrice: true }) }));
vi.mock('@/utils/echarts', () => ({
  default: {
    init: (element: HTMLElement) => ({ getDom: () => element, setOption, resize: vi.fn(), dispose: vi.fn() }),
  },
}));

type UnitCost = ExternalCostMetrics['unitCosts'][number];
const uc = (unit: string, cost: number, workOrderCount = 1, zeroMaterialCostOrders = 0): UnitCost =>
  ({ unit, cost, workOrderCount, zeroMaterialCostOrders });
const metrics: ExternalCostMetrics = {
  totalCost: 100, materialCost: 80, laborCost: 20, costMissingOrders: 0,
  materialCostMissingOrders: 0, laborCostMissingOrders: 0, unitCosts: [], unitCostMissingOrders: 0,
  inputByUnit: [], issuedMaterialCost: null, yieldRate: null, yieldComparableOrders: 0, workOrderCount: 1,
  priceMissingCount: 0, valuationIssueCount: 0, overheadMissingCount: 0,
};
const product = (code: string, unitCosts: UnitCost[], over: Partial<ExternalCostMetrics> = {}) => ({
  productCode: code, productName: `产品${code}`, ...metrics, unitCosts, ...over,
});
const snapshot = (products: ReturnType<typeof product>[]): ExternalCostData => ({
  sourceSystem: 'blacklake', sourceLabel: '黑湖', costCollectedAt: '2026-11-18T15:09:00+00:00',
  issueCollectedAt: '2026-11-18T15:09:00+00:00', stale: false, permissionMessage: null, summary: metrics,
  daily: [], products, workOrders: [], materialIssues: [],
});
const mountPage = (products: ReturnType<typeof product>[]) => mount(BlacklakeCostAnalysis, {
  global: { plugins: [ElementPlus], stubs: { RouterLink: RouterLinkStub, ChartInsightProvider: true, ChartInsight: true } },
  props: { data: snapshot(products), factoryId: 'LIUSHANMEN', canViewPrice: true, dateRange: '2026-11' },
});
const lastBar = (title: string) => [...setOption.mock.calls].reverse().find(([option]) =>
  option.series?.some((series: { name: string }) => series.name === title))?.[0];
const unitSwitch = (page: ReturnType<typeof mountPage>) => page.find('.unit-switch');

// 盒：3 单（2 个产品），kg：5 单（2 个产品）→ 默认 kg
const MULTI = [
  product('A', [uc('盒', 30, 2), uc('kg', 5, 3)]),
  product('B', [uc('kg', 9, 2)]),
  product('C', [uc('盒', 70, 1)]),
];

afterEach(() => { vi.clearAllMocks(); setExplicitLocale(); });

describe('产品平均单位成本图', () => {
  it('多个单位：默认工单数最多的单位，只画该单位，组内按单位成本降序，标题写清元/单位', async () => {
    const page = mountPage(MULTI);
    await flushPromises();
    const chart = lastBar('产品平均单位成本（元/kg）');
    expect(chart, '图的系列名要带单位').toBeTruthy();
    expect(chart.series[0].data).toEqual([9, 5]);
    expect(chart.yAxis.data).toEqual(['产品B · B', '产品A · A']);
    expect(page.findAll('h3').map(h => h.text())).toContain('产品平均单位成本（元/kg）');
    expect(page.findAll('h3').map(h => h.text())).not.toContain('产品成本对比（元）');
    page.unmount();
  });

  it('跨单位不混轴：切到「盒」后只剩盒的产品，数值不含 kg 组的数', async () => {
    const page = mountPage(MULTI);
    await flushPromises();
    expect(unitSwitch(page).exists()).toBe(true);
    expect(unitSwitch(page).text()).toContain('盒');
    page.findComponent({ name: 'ElRadioGroup' }).vm.$emit('update:modelValue', '盒');
    await flushPromises();
    const chart = lastBar('产品平均单位成本（元/盒）');
    expect(chart.series[0].data).toEqual([70, 30]);
    expect(chart.series[0].data).not.toContain(9);
    page.unmount();
  });

  it('单一单位不出切换，也不出「请切换」提示', async () => {
    const page = mountPage([product('A', [uc('kg', 5)]), product('B', [uc('kg', 9)])]);
    await flushPromises();
    expect(unitSwitch(page).exists()).toBe(false);
    expect(page.text()).not.toContain('请切换单位');
    expect(lastBar('产品平均单位成本（元/kg）').series[0].data).toEqual([9, 5]);
    page.unmount();
  });

  it('图下分析：标题/口径/单位/dataVersion 与图一致，换单位后 dataVersion 随之变化', async () => {
    const page = mountPage(MULTI);
    await flushPromises();
    const provider = () => page.findAllComponents(ChartInsightProvider).at(-1)!;
    const kgVersion = provider().props('dataVersion');
    expect(page.text()).toContain('分析指标：产品平均单位成本（元/kg）');
    expect(page.text()).not.toContain('产品工单总成本');
    const chart = provider().props('chart') as { title: string; meta: { aggregation: string; unit: string } };
    expect(chart.title).toBe('产品平均单位成本（元/kg）');
    expect(chart.meta).toMatchObject({ aggregation: 'avg', unit: '元/kg' });
    expect(kgVersion).toContain('unit-cost');
    page.findComponent({ name: 'ElRadioGroup' }).vm.$emit('update:modelValue', '盒');
    await flushPromises();
    expect(provider().props('dataVersion')).not.toBe(kgVersion);
    expect(provider().props('dataVersion')).toContain('盒');
    expect(page.text()).toContain('分析指标：产品平均单位成本（元/盒）');
    page.unmount();
  });

  it('缺单位成本的产品列出数量、不当 0 画进图', async () => {
    const page = mountPage([product('A', [uc('kg', 5)]), product('M1', []), product('M2', [])]);
    await flushPromises();
    expect(page.text()).toContain('2 个产品缺少单位成本');
    expect(lastBar('产品平均单位成本（元/kg）').series[0].data).toEqual([5]);
    const none = mountPage([product('A', [uc('kg', 5)])]);
    await flushPromises();
    expect(none.text()).not.toContain('缺少单位成本');
    page.unmount();
    none.unmount();
  });

  it('只含人工的产品留在图上并标明，但不进图下分析；负成本工单产品同样不进分析', async () => {
    const data = snapshot([
      product('A', [uc('kg', 5, 2)]),
      product('L', [uc('kg', 3, 1, 1)]),
      product('N', [uc('kg', 8, 1)]),
    ]);
    data.workOrders = [{
      workOrderCode: 'WO-N', costDate: '2026-11-18', productCode: 'N', productName: '产品N', outputUnit: 'kg',
      outputQty: 1, materialCost: -1, laborCost: 1, totalCost: -2, unitCost: 8, inputByUnit: [],
      yieldRate: null, yieldUnavailableReason: null,
    }] as ExternalCostData['workOrders'];
    const page = mount(BlacklakeCostAnalysis, {
      global: { plugins: [ElementPlus], stubs: { RouterLink: RouterLinkStub, ChartInsightProvider: true, ChartInsight: true } },
      props: { data, factoryId: 'LIUSHANMEN', canViewPrice: true },
    });
    await flushPromises();
    const chart = lastBar('产品平均单位成本（元/kg）');
    expect(chart.yAxis.data).toEqual(['产品N · N', '产品A · A', '产品L · L（仅人工）']);
    const bar = page.getComponent(BlacklakeBarChart);
    expect((bar.props('analysisPoints') as Array<{ code: string }>).map(point => point.code)).toEqual(['A']);
    page.unmount();
  });

  it('换语言：标题/缺失说明/图下口径跟随语言（三语词条齐），缓存键带语言不碰撞', async () => {
    const data = [product('A', [uc('kg', 5, 2), uc('盒', 7)]), product('M', [])];
    const seen: Record<string, { text: string; version: string }> = {};
    for (const [code, title, missing, basisPart] of [
      ['zh-CN', '产品平均单位成本（元/kg）', '1 个产品缺少单位成本', '仅含计量单位为 kg'],
      ['en-US', 'Average unit cost by product (CNY/kg)', '1 products have no unit cost', 'Only products measured in kg'],
      ['it-IT', 'Costo unitario medio per prodotto (CNY/kg)', '1 prodotti non hanno il costo unitario', 'Solo prodotti misurati in kg'],
    ] as const) {
      setExplicitLocale(code);
      const page = mountPage(data);
      await flushPromises();
      expect(page.findAll('h3').map(h => h.text())).toContain(title);
      expect(page.text()).toContain(missing);
      expect(page.text()).toContain(`${title}`);
      expect(page.text()).toContain(basisPart);
      expect(page.text()).not.toMatch(/\{(unit|count|mark)\}/);
      seen[code] = { text: page.text(), version: String(page.findAllComponents(ChartInsightProvider).at(-1)!.props('dataVersion')) };
      page.unmount();
    }
    expect(new Set(Object.values(seen).map(item => item.version)).size).toBe(3);
  });
});
