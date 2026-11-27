import { describe, expect, it } from 'vitest';
import type { ExternalCostData, ExternalCostMetrics, ExternalProductionRow } from '@/api/smartbi/factoryGold';
import { snapshotPeriod } from '@/composables/useFixedBiSource';
import { whenLocaleReady } from '@/i18n';
import { setExplicitLocale } from '@/i18n/preferences';
import { BLACKLAKE_MODULES, fixedBiSnapshot, type FixedBiModule, type Snapshot } from '../blacklakeFixedBi';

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
      expect(finished?.points, name).toEqual([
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

  it('never derives sales from production or hours from labor cost', () => {
    for (const name of ['sales', 'labor'] as const) {
      const result = fixedBiSnapshot(name, { production, cost }, before);
      expect(result.charts).toEqual([]);
      expect(result.notices[0]).toContain('未提供');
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
});
