import { describe, expect, it, vi } from 'vitest';
import { flushPromises, shallowMount } from '@vue/test-utils';
import BlacklakeFixedBoard from '../BlacklakeFixedBoard.vue';
import type { ExternalCostData, ExternalCostMetrics, ExternalProductionRow } from '@/api/smartbi/factoryGold';
import { snapshotPeriod } from '@/composables/useFixedBiSource';
import { whenLocaleReady } from '@/i18n';
import { setExplicitLocale } from '@/i18n/preferences';
import { useT } from '@/i18n-pilot/useT';
import { BLACKLAKE_MODULES, fixedBiSnapshot, formatBiValue, type FixedBiModule, type Snapshot } from '../blacklakeFixedBi';

vi.mock('../BlacklakeFixedChart.vue', () => ({ default: { template: '<div />' } }));
vi.mock('@/views/production-analytics/BlacklakeCostAnalysis.vue', () => ({ default: { template: '<div />' } }));
vi.mock('@/views/production-analytics/CostLaborReview.vue', () => ({ default: { template: '<div />' } }));

const row = (reportDate: string, goodQty: number, defectQty: number, unit = 'KG', processName = '成品入库'): ExternalProductionRow => ({
  reportDate, productCode: 'P1', productName: '产品 A', processName, unit, goodQty, defectQty, defectRate: null, reportCount: 2,
});
const amounts: ExternalCostMetrics = {
  materialCost: 140, materialCostMissingOrders: 0, laborCost: 40, laborCostMissingOrders: 0,
  totalCost: 180, costMissingOrders: 0, unitCosts: [], unitCostMissingOrders: 1,
  inputByUnit: [], issuedMaterialCost: 50, yieldRate: null, yieldComparableOrders: 0, workOrderCount: 1,
  priceMissingCount: 1, valuationIssueCount: 0, overheadMissingCount: 1,
};
const cost: ExternalCostData = {
  sourceSystem: 'blacklake', sourceLabel: '黑湖', costCollectedAt: '2026-11-26T00:01:14Z', issueCollectedAt: null,
  stale: false, permissionMessage: null, summary: amounts, workOrders: [],
  daily: [{ ...amounts, costDate: '2026-11-24', hasMaterialCredit: true }],
  products: [{ ...amounts, productCode: 'P1', productName: '产品 A' }],
  materialIssues: [{ lineId: 'I1', issueDate: '2026-11-23', workOrderCode: 'WO1', materialCode: 'M1',
    materialName: '物料 A', unit: 'KG', quantity: 25, effectiveUnitPrice: null, issueCost: null, priceSource: 'price_missing' }],
};
const rows = [
  row('2026-11-23', 40, 0), row('2026-11-24', 60, 5), row('2026-11-24', 200, 2, '盒'),
  row('2026-11-24', 350, 5, 'KG', '出料'), row('2026-11-25', 0, 0),
];
const production = {
  sourceSystem: 'blacklake' as const, sourceLabel: '黑湖', snapshotCollectedAt: '2026-11-26T00:01:14Z',
  stale: false, yieldRate: null, cost: null, unavailableMessage: '无投入量', rows,
};
const before: Snapshot = { production: { ...production, rows: [row('2026-10-19', 80, 8)] }, cost: null };

describe('fixed Blacklake metrics match their original measures', () => {
  it('switches the mounted board empty state and comparison tooltip', async () => {
    const board = shallowMount(BlacklakeFixedBoard, {
      props: { factoryId: 'FACTORY-FIXTURE', module: 'report', defaultPeriod: null, overview: null },
      global: { stubs: {
        ElButton: { template: '<button><slot /></button>' },
        ElEmpty: { props: ['description'], template: '<p class="board-empty">{{ description }}</p>' },
        ElDatePicker: true, ElDrawer: true, RouterLink: true,
      } },
    });
    try {
      for (const [locale, empty, title] of [
        ['it-IT', 'Nessun grafico Blacklake disponibile per questo periodo', "Usa l'intervallo di date del report di confronto Blacklake"],
        ['en-US', 'No Blacklake charts are available for this period', 'Use the date range of the Blacklake comparison report'],
        ['zh-CN', '本期暂无可用的黑湖图表', '将日期范围切换为黑湖对照报告的期间'],
      ] as const) {
        setExplicitLocale(locale);
        await whenLocaleReady();
        await flushPromises();
        expect(board.get('.board-empty').text()).toBe(empty);
        expect(board.get('[data-tour="dashboard.period"]').attributes('title')).toBe(title);
        expect(board.text()).not.toContain('common.blacklakeFixed.');
      }
    } finally {
      board.unmount();
      setExplicitLocale();
      await whenLocaleReady();
    }
  });
  it('keeps all 101 factory charts for the observed snapshot shape, including zero-defect processes', () => {
    // Anonymized shape: 43 process/unit pairs, 42 with report quantities,
    // four finished-goods units and six material units; no customer rows are stored here.
    const units = ['KG', 'u1', 'u2', 'u3', 'u4', 'u5'];
    const sampleRows = Array.from({ length: 43 }, (_, i) => ({
      ...row('2026-11-24', i === 42 ? 0 : 10, i === 1 ? 1 : 0,
        units[i < 4 ? i : i % units.length], i < 4 ? '成品入库' : `process-${i}`),
      productCode: 'CP1',
    }));
    const sampleCost = { ...cost, materialIssues: units.map((unit, i) => ({
      ...cost.materialIssues[0], lineId: `line-${i}`, unit,
    })) };
    const result = fixedBiSnapshot('factory', { production: { ...production, rows: sampleRows }, cost: sampleCost }, before);
    expect(result.charts).toHaveLength(101);
    expect(result.charts.filter(item => item.key.startsWith('quality-'))).toHaveLength(42);
    expect(result.charts.some(item => item.key.startsWith('quality-') && item.total === 0)).toBe(true);
    expect(result.charts.some(item => item.key.startsWith('quality-') && item.total > 0)).toBe(true);
  });
  it.each([
    ['en-US', 'Conforming finished product receipts'],
    ['it-IT', 'Prodotti finiti conformi a magazzino'],
  ])('localizes chart copy in %s without changing the finished-goods filter', async (locale, title) => {
    try {
      setExplicitLocale(locale);
      await whenLocaleReady();
      const finished = fixedBiSnapshot('dashboard', { production, cost }, before).charts.find(chart => chart.key === 'finished-KG');
      expect(finished?.title).toBe(title);
      expect(finished?.finding).toContain(title);
      expect(finished?.total).toBe(100);
      expect(finished?.previous).toBe(80);
    } finally {
      setExplicitLocale();
      await whenLocaleReady();
    }
  });

  it('anchors the shared inclusive 30 day range to the last synchronized activity date', () => {
    expect(snapshotPeriod('2026-11-24')).toEqual(['2026-10-26', '2026-11-24']);
    expect(snapshotPeriod('2026-03-01')).toEqual(['2026-01-31', '2026-03-01']);
    expect(snapshotPeriod('2026-03-01', '2026-02-27')).toEqual(['2026-02-27', '2026-03-01']);
  });

  it('never joins finished output across process or unit in any module', () => {
    for (const [name, module] of Object.entries(BLACKLAKE_MODULES)) {
      const charts = fixedBiSnapshot(name as FixedBiModule, { production, cost }, before).charts;
      if (!(module.metrics as readonly string[]).includes('finished')) continue;
      const finished = charts.find(chart => chart.key === 'finished-KG');
      expect(finished?.total, name).toBe(100);
      expect(finished?.previous, name).toBe(80);
      expect(finished?.points.map(({ label, value }) => ({ label, value })), name).toEqual([
        { label: '2026-11-23', value: 40 }, { label: '2026-11-24', value: 60 }, { label: '2026-11-25', value: 0 },
      ]);
      expect(charts.find(chart => chart.key === 'finished-盒')?.total, name).toBe(200);
    }
  });

  it('divides the same-unit summed defects by the summed inspected quantity', () => {
    const result = fixedBiSnapshot('quality', { production, cost }, before);
    const finished = result.charts.find(chart => chart.title === '成品入库报工不良率（KG）');
    expect(finished?.total).toBeCloseTo(5 * 100 / 105);
    expect(finished?.points.map(point => point.label)).toEqual(['2026-11-23', '2026-11-24']);
    expect(result.notices.join('\n')).toContain('2026-11-24 产品 A · P1，成品入库报工不良 5 KG');
  });

  it('keeps daily totals and warning provenance on cost, and product totals in general BI', () => {
    const result = fixedBiSnapshot('cost', { production, cost }, before);
    expect(result.charts.find(chart => chart.key === 'cost-daily')?.total).toBe(cost.summary?.totalCost);
    expect(result.charts.some(chart => chart.key === 'cost-product')).toBe(false);
    const dashboard = fixedBiSnapshot('dashboard', { production, cost }, before);
    expect(dashboard.charts.find(chart => chart.key === 'cost-product')?.total).toBe(cost.products[0].totalCost);
    expect(result.charts.find(chart => chart.key === 'issues-KG')?.total).toBe(25);
    expect(result.notices.join('\n')).toContain('2026-11-24 含材料冲销或退料');
    expect(result.notices.join('\n')).toContain('2026-11-23 物料 A · M1（工单 WO1）');
  });

  it('marks test products last and retains semi-finished and zero-defect charts', () => {
    const sample = { ...production, rows: [
      { ...row('2026-11-24', 20, 0), productCode: 'CP1', productName: '测试产品' },
      { ...row('2026-11-24', 10, 0), productCode: 'CP2', productName: '正常产品' },
      { ...row('2026-11-24', 30, 0), productCode: 'BCP1', productName: '半成品' },
      { ...row('2026-11-24', 7, 0), productCode: 'OTHER', productName: '其他产品' },
      row('2026-11-24', 10, 1, 'KG', '砍排修油'),
    ] };
    const result = fixedBiSnapshot('factory', { production: sample, cost: null }, before);
    const products = result.charts.find(item => item.key === 'products-KG')!;
    expect(products.total).toBe(67);
    expect(products.points.at(-1)?.label).toContain('黑湖测试单');
    expect(products.points).toContainEqual(expect.objectContaining({ label: '半成品入库', value: 30 }));
    expect(products.points).toContainEqual(expect.objectContaining({ label: '其他编码入库', value: 7 }));
    expect(products.points.some(point => point.label.includes('其他产品'))).toBe(false);
    expect(products.finding).toContain('含半成品 30 KG');
    expect(result.charts.filter(item => item.key.startsWith('quality-'))).toHaveLength(2);
  });

  it('marks negative material cost days and explains their count', () => {
    const order = { workOrderCode: 'WO', costDate: '2026-11-24', productCode: 'CP', productName: '测试产品', outputUnit: 'KG', outputQty: 1, materialCost: -10, laborCost: 0, totalCost: -10, unitCost: -10, inputByUnit: [], yieldRate: null, yieldUnavailableReason: null } as const;
    const result = fixedBiSnapshot('dashboard', { production, cost: { ...cost, workOrders: [order] } }, before);
    const daily = result.charts.find(item => item.key === 'cost-daily')!;
    expect(daily.points[0].label).toContain('冲销');
    expect(daily.finding).toContain('共 1 张');
    expect(result.charts.find(item => item.key === 'cost-product')?.finding).toContain('含黑湖测试单 1 张');
  });

  it('explains test order cost below the matching finished-product ranking', () => {
    const testRow = { ...row('2026-11-24', 1000, 0), productCode: 'CP1', productName: '测试产品' };
    const order = { workOrderCode: 'WO', costDate: '2026-11-24', productCode: 'CP1', productName: '测试产品', outputUnit: 'KG', outputQty: 1000, materialCost: 20000, laborCost: 1430, totalCost: 21430, unitCost: 21.43, inputByUnit: [], yieldRate: null, yieldUnavailableReason: null } as const;
    const snapshot = { production: { ...production, rows: [testRow] }, cost: { ...cost, workOrders: [order] } };
    const product = fixedBiSnapshot('factory', snapshot, before).charts.find(item => item.key === 'products-KG')!;
    expect(product.finding).toContain('含黑湖测试单 1 张，21,430 元');
    expect(fixedBiSnapshot('factory', { ...snapshot, cost: { ...cost, workOrders: [] } }, before).charts.find(item => item.key === 'products-KG')!.finding).not.toContain('含黑湖测试单');
  });

  it('warns for negative material cost even without a corroborating credit flag', () => {
    const order = { workOrderCode: 'WO', costDate: '2026-11-24', productCode: 'CP', productName: '产品', outputUnit: 'KG', outputQty: 1, materialCost: -10, laborCost: 0, totalCost: -10, unitCost: -10, inputByUnit: [], yieldRate: null, yieldUnavailableReason: null } as const;
    const sample = { ...cost, daily: [{ ...cost.daily[0], hasMaterialCredit: false }], workOrders: [order] };
    const chart = fixedBiSnapshot('dashboard', { production, cost: sample }, before).charts.find(item => item.key === 'cost-daily')!;
    expect(chart.finding).toContain('共 1 张');
    expect(chart.points[0].label).toContain('冲销');
    const positive = fixedBiSnapshot('dashboard', { production, cost: { ...sample, workOrders: [{ ...order, materialCost: 10 }] } }, before).charts.find(item => item.key === 'cost-daily')!;
    expect(positive.points[0].label).not.toContain('冲销');
  });

  it('never derives sales from production or hours from labor cost', () => {
    for (const name of ['sales', 'labor'] as const) {
      const result = fixedBiSnapshot(name, { production, cost }, before);
      expect(result.charts).toEqual([]);
      // 首条提示必须是该模块的「缺口」说明词条（不依赖具体措辞），而不是任何推算出来的数。
      const gapKey = `common.blacklakeFixed.gap.${name}`;
      expect(BLACKLAKE_MODULES[name].missingKey).toBe(`gap.${name}`);
      expect(result.notices[0]).toBe(useT().t(gapKey));
      expect(result.notices[0]).not.toBe(gapKey);
    }
    const restricted = fixedBiSnapshot('cost', { production, cost: {
      ...cost, permissionMessage: '当前身份没有成本查看权限', materialIssues: [],
    } }, before);
    expect(restricted.charts).toEqual([]);
    expect(restricted.notices).toContain('当前身份没有成本查看权限');
  });

  it('weights prices by current-period positive quantities of the same material and unit', () => {
    const issue = { ...cost.materialIssues[0], priceSource: 'reported' as const };
    const priced = { ...cost, materialIssues: [
      { ...issue, quantity: 1, effectiveUnitPrice: 10 },
      { ...issue, quantity: 3, effectiveUnitPrice: 2 },
      { ...issue, quantity: -3, effectiveUnitPrice: 2 },
      { ...issue, quantity: 100, effectiveUnitPrice: 20, issueDate: '2026-10-01' },
      { ...issue, quantity: 10, effectiveUnitPrice: 11, unit: '包' },
    ] };
    const result = fixedBiSnapshot('price', { production, cost: priced, period: ['2026-11-11', '2026-11-24'] }, before);
    expect(result.charts.find(chart => chart.unit === '元/KG')?.total).toBe(4);
    expect(result.charts.find(chart => chart.unit === '元/包')?.total).toBe(11);
  });

  it('均价图按领料金额挑前 3 个物料，不按领料条数', () => {
    const issue = { ...cost.materialIssues[0], priceSource: 'reported' as const, issueDate: '2026-11-12', quantity: 1, effectiveUnitPrice: 1 };
    const many = (code: string, n: number, issueCost: number) => Array.from({ length: n }, () => ({ ...issue, materialCode: code, materialName: code, issueCost }));
    const priced = { ...cost, materialIssues: [
      ...many('BOX', 9, 1), ...many('LID', 8, 1), ...many('BAG', 7, 1),
      ...many('BEEF-A', 1, 5000), ...many('BEEF-B', 1, 4000), ...many('BEEF-C', 1, 3000),
    ] };
    const result = fixedBiSnapshot('price', { production, cost: priced, period: ['2026-11-11', '2026-11-24'] }, before);
    const titles = result.charts.map(chart => chart.title).join(' ');
    for (const code of ['BEEF-A', 'BEEF-B', 'BEEF-C']) expect(titles).toContain(code);
    for (const code of ['BOX', 'LID', 'BAG']) expect(titles).not.toContain(code);
  });
});

describe('图下分析数字', () => {
  it('最多两位小数，不再出现 7,422,846.906003 这种读数', () => {
    const text = formatBiValue(7422846.906003, 'X');
    expect(text).toMatch(/^7.?422.?846[.,]91 X$/);
    expect(formatBiValue(3.316768, '%')).toMatch(/^3[.,]32 %$/);
  });
});
