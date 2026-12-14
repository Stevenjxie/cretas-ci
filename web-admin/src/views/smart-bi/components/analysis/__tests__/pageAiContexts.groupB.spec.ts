import { describe, expect, it } from 'vitest';
import type { AnalysisChartContext } from '../analysisBullets';
import { buildDashboardAiContexts, type DashboardAiInput } from '@/views/smart-bi/dashboardAiContexts';
import { buildIndicatorCenterAiContexts } from '@/views/indicator-center/indicatorCenterAiContexts';
import { buildSupplyChainAiContexts, type SupplyChainAiInput } from '@/views/analytics/supplyChainAiContexts';
import { buildMaterialPriceTrendAiContexts, type MaterialPriceTrendAiInput } from '@/views/warehouse/materialPriceTrendAiContexts';
import { buildCostVarianceAiContexts } from '@/views/finance/cost-variance/costVarianceAiContexts';
import { buildCostDeviationAiContexts } from '@/views/finance/cost-deviation-cases/costDeviationAiContexts';
import { buildM67CostSummaryAiContexts } from '@/views/production-analytics/m67CostSummaryAiContexts';
import { buildExternalSoftwareAiContexts, type ExternalSoftwareAiInput } from '@/views/external-software/externalSoftwareAiContexts';
import { buildDataCompletenessAiContexts } from '@/views/smart-bi/dataCompletenessAiContexts';
import type { CostVarianceReport } from '@/api/costVariance';
import type { CostDeviationCase } from '@/api/costDeviationCases';

const byKey = (list: AnalysisChartContext[], key: string) => {
  const found = list.find((c) => c.key === key);
  if (!found) throw new Error(`missing context ${key}; have ${list.map((c) => c.key).join(',')}`);
  return found;
};
const allText = (list: AnalysisChartContext[]) => list.map((c) => `${c.title} ${c.dataSummary} ${c.dataScope ?? ''}`).join('\n');
/** 任何金额样式 (¥ / 元) 都不应出现。 */
const AMOUNT = /¥|元/;

// ---------------------------------------------------------------- 1. 经营驾驶舱
function dashboardInput(over: Partial<DashboardAiInput> = {}): DashboardAiInput {
  return {
    loading: false,
    error: '',
    loaded: true,
    amountsHidden: false,
    period: { startDate: '2026-11-01', endDate: '2026-11-27', fallbackLabel: '' },
    kpi: {
      totalRevenue: 1234567, revenueLabel: '本月销售额', totalProfit: 234000, profitLabel: '本月利润',
      orderCount: 321, orderLabel: '订单数量', customerCount: 45, customerLabel: '活跃客户',
    },
    departmentRanking: [{ name: '华东部', sales: 500000 }],
    regionRanking: [{ name: '上海', value: 300000 }],
    trend: { title: '销售趋势', chart: { config: { xAxis: { data: ['2026-11-01', '2026-11-02'] }, series: [{ data: [1000, 2500] }] } } },
    category: { title: '产品类别占比', chart: { config: { series: [{ data: [{ name: '牛肉', value: 300 }, { name: '鸡肉', value: 100 }] }] } } },
    blacklake: { error: '', data: null },
    money: (v) => `¥${v}`,
    count: (v) => String(v),
    ...over,
  };
}

describe('buildDashboardAiContexts', () => {
  it('exposes the displayed KPI, rankings, trend and category share with the period', () => {
    const list = buildDashboardAiContexts(dashboardInput());
    const kpi = byKey(list, 'kpi');
    expect(kpi.dataSummary).toContain('本月销售额 ¥1234567');
    expect(kpi.dataSummary).toContain('订单数量 321');
    expect(kpi.dataScope).toBe('2026-11-01 至 2026-11-27');
    expect(byKey(list, 'department-ranking').dataSummary).toContain('华东部 ¥500000');
    expect(byKey(list, 'region-sales').dataSummary).toContain('上海 ¥300000');
    expect(byKey(list, 'sales-trend').dataSummary).toBe('2026-11-01 ¥1000；2026-11-02 ¥2500');
    expect(byKey(list, 'category-share').dataSummary).toContain('牛肉 ¥300（75.0%）');
  });

  it('drops every amount when amounts are hidden, keeps counts', () => {
    const list = buildDashboardAiContexts(dashboardInput({ amountsHidden: true }));
    expect(list.map((c) => c.key)).toEqual(['kpi']);
    expect(list[0].dataSummary).toContain('订单数量 321');
    expect(list[0].dataSummary).not.toContain('1234567');
    expect(list[0].dataSummary).not.toContain('¥');
  });

  it('lists unknown KPIs as unavailable instead of 0 and reports load failure honestly', () => {
    const list = buildDashboardAiContexts(dashboardInput({ kpi: { ...dashboardInput().kpi, totalProfit: null } }));
    expect(byKey(list, 'kpi').unavailableMetrics).toContain('本月利润');
    expect(byKey(list, 'kpi').dataSummary).not.toContain('本月利润');
    const failed = buildDashboardAiContexts(dashboardInput({ error: '服务超时', loaded: false }));
    expect(failed).toHaveLength(1);
    expect(failed[0].dataSummary).toBe('读取失败：服务超时');
    expect(buildDashboardAiContexts(dashboardInput({ loaded: false }))[0].dataSummary).toBe('尚未加载');
  });

  it('adds the Blacklake production overview when present', () => {
    const list = buildDashboardAiContexts(dashboardInput({
      blacklake: { error: '', data: { sourceLabel: '黑湖', latestReportDate: '2026-11-26', weekStart: '2026-11-24', weekEnd: '2026-11-30', stale: false, latestOutput: [{ unit: 'kg', quantity: 820.5 }], weekOutput: [{ unit: 'kg', quantity: 2400 }] } },
    }));
    const bl = byKey(list, 'blacklake-production');
    expect(bl.dataSummary).toContain('2026-11-26 产出 820.5 kg');
    expect(bl.dataSummary).toContain('本周 2400 kg');
  });
});

// ---------------------------------------------------------------- 2. 指标中心
describe('buildIndicatorCenterAiContexts', () => {
  const base = {
    indicators: [
      { code: 'A', name: '出成率', unit: '%', lastValue: 82.5, status: 'AVAILABLE' as const },
      { code: 'B', name: '单位成本', unit: '元/kg', lastValue: null, valueHidden: true },
      { code: 'C', name: '良品率', unit: '%', lastValue: null, status: 'NO_DATA' as const },
    ],
    stats: { total: 3, available: 1, missing: 1, failed: 0, hidden: 1 },
    periodLabel: '2026-10-29 至 2026-11-27',
    periodError: null,
    loading: false,
  };
  it('summarizes stats and values with the period', () => {
    const list = buildIndicatorCenterAiContexts(base);
    expect(byKey(list, 'indicator-summary').dataSummary).toBe('总指标 3 个（其中 1 个无权限查看）；数据可用 1；缺数 1；计算失败 0');
    const rows = byKey(list, 'indicator-list');
    expect(rows.dataSummary).toContain('出成率：82.5 %');
    expect(rows.dataSummary).toContain('良品率：缺数');
    expect(rows.dataScope).toBe('2026-10-29 至 2026-11-27');
  });
  it('hidden amount indicators say 无权限查看, never a number', () => {
    const rows = byKey(buildIndicatorCenterAiContexts(base), 'indicator-list');
    expect(rows.dataSummary).toContain('单位成本：无权限查看');
    expect(rows.unavailableMetrics).toEqual(['单位成本']);
  });
  it('reports a read failure instead of zero counts', () => {
    const list = buildIndicatorCenterAiContexts({ ...base, indicators: [], stats: { total: 0, available: 0, missing: 0, failed: 0, hidden: 0 }, periodError: '指标读取失败：500' });
    expect(list).toHaveLength(1);
    expect(list[0].dataSummary).toBe('指标读取失败：500');
    expect(list[0].dataSummary).not.toMatch(/\d+ 个/);
  });
});

// ---------------------------------------------------------------- 3. 进销存闭环
function supplyInput(over: Partial<SupplyChainAiInput> = {}): SupplyChainAiInput {
  const ok = (listed: number, total = listed) => ({ ok: true, listed, total });
  return {
    loaded: true,
    loading: false,
    dateRange: ['2026-11-01', '2026-11-27'],
    canViewPrice: true,
    canViewPurchasePrice: true,
    summary: {
      purchaseTotal: 88000, receivedQuantity: 12,
      consumedQuantity: { value: 350, unit: 'kg', reason: 'single-unit' },
      productionBatches: 4,
      finishedGoods: { value: null, unit: null, reason: 'mixed-units' },
      salesTotal: 56000,
    },
    sources: { purchase: ok(2), material: ok(10, 12), batches: ok(4), sales: ok(1) },
    purchaseOrders: [{ orderNumber: 'PO-1', supplierName: '牧场甲', totalAmount: 50000, status: 'APPROVED' }],
    materialBatches: [{ batchNumber: 'MB-1', materialName: '牛肉', receiptQuantity: 200, unit: 'kg', status: 'AVAILABLE' }],
    productionBatches: [{ batchNumber: 'PB-1', productTypeName: '牛肉丸', plannedQuantity: 100, actualQuantity: 96, unit: 'kg', status: 'COMPLETED' }],
    salesOrders: [{ orderNumber: 'SO-1', customerName: '客户乙', totalAmount: 56000, status: 'DELIVERED' }],
    statusText: { purchase: (s) => `P:${s}`, material: (s) => `M:${s}`, production: (s) => `B:${s}`, sales: (s) => `S:${s}` },
    ...over,
  };
}

describe('buildSupplyChainAiContexts', () => {
  it('reports each stage reading with units and partial-list caveats', () => {
    const list = buildSupplyChainAiContexts(supplyInput());
    const flow = byKey(list, 'supply-chain-flow');
    expect(flow.dataSummary).toContain('采购总额 ¥88000');
    expect(flow.dataSummary).toContain('入库批次 12 批');
    expect(flow.dataSummary).toContain('领用数量 350kg');
    expect(flow.dataSummary).toContain('成品数量 多单位，不能相加');
    expect(flow.dataSummary).toContain('出库/销售额 ¥56000');
    expect(flow.dataScope).toBe('2026-11-01 至 2026-11-27');
    expect(byKey(list, 'production-batches').dataSummary).toContain('PB-1 牛肉丸 计划 100 kg 实际 96 kg B:COMPLETED');
  });
  it('hides purchase / sales amounts with the same permission switches as the page', () => {
    const text = allText(buildSupplyChainAiContexts(supplyInput({ canViewPrice: false, canViewPurchasePrice: false })));
    expect(text).not.toMatch(AMOUNT);
    expect(text).not.toContain('88000');
    expect(text).not.toContain('56000');
    expect(text).toContain('PO-1 牧场甲 P:APPROVED');
  });
  it('a failed stage is 读取失败, not 0', () => {
    const list = buildSupplyChainAiContexts(supplyInput({
      summary: { ...supplyInput().summary, receivedQuantity: 0 },
      sources: { purchase: { ok: true, listed: 2, total: 2 }, material: { ok: false, listed: 0, total: 0 }, batches: { ok: true, listed: 4, total: 4 }, sales: { ok: true, listed: 1, total: 1 } },
    }));
    const flow = byKey(list, 'supply-chain-flow');
    expect(flow.dataSummary).toContain('入库批次 读取失败');
    expect(flow.dataSummary).not.toContain('入库批次 0');
    expect(flow.unavailableMetrics).toContain('入库批次');
    expect(list.some((c) => c.key === 'material-receipts')).toBe(false);
    expect(buildSupplyChainAiContexts(supplyInput({ loaded: false }))[0].dataSummary).toBe('尚未加载');
  });
});

// ---------------------------------------------------------------- 4. 物料价格趋势
function materialInput(over: Partial<MaterialPriceTrendAiInput> = {}): MaterialPriceTrendAiInput {
  return {
    titles: { list: '原料价格趋势', blacklake: '黑湖领料价', batchTrend: '批次价格走势' },
    canViewPrice: true,
    loading: false,
    error: '',
    blacklake: null,
    blacklakeError: false,
    materials: [{ id: 'm1', name: '牛腩', category: '肉类', unit: 'kg', movingAvgPrice: 58.5, unitPrice: 60, currentStock: 120 }],
    keyword: '',
    expandedBatches: { m1: [{ unitPrice: 55, receiptDate: '2026-10-01T08:00:00' }, { unitPrice: 60, receiptDate: '2026-11-01' }] },
    ...over,
  };
}

describe('buildMaterialPriceTrendAiContexts', () => {
  it('lists materials with prices and stock plus the expanded batch trend', () => {
    const list = buildMaterialPriceTrendAiContexts(materialInput());
    const rows = byKey(list, 'material-list');
    expect(rows.title).toBe('原料价格趋势');
    expect(rows.dataSummary).toContain('牛腩（肉类） 均价 ¥58.50 最新单价 ¥60.00 库存 120 kg');
    expect(byKey(list, 'material-batch-price-trend').dataSummary).toBe('牛腩：2026-10-01 ¥55.00，2026-11-01 ¥60.00');
  });
  it('without price permission: stock only, no price anywhere', () => {
    const list = buildMaterialPriceTrendAiContexts(materialInput({ canViewPrice: false }));
    expect(list.map((c) => c.key)).toEqual(['material-list']);
    expect(allText(list)).not.toMatch(AMOUNT);
    expect(list[0].dataSummary).toContain('库存 120 kg');
    expect(list[0].unavailableMetrics).toEqual(['单价（无价格查看权限）']);
  });
  it('Blacklake mode summarizes issue amounts and price points for the month', () => {
    const list = buildMaterialPriceTrendAiContexts(materialInput({
      blacklake: { month: '2026-11', rows: [{ name: '牛肉', unit: 'KG', amount: 9000, warning: true, points: [{ issueDate: '2026-11-02', effectiveUnitPrice: 45 }, { issueDate: '2026-11-20', effectiveUnitPrice: 48 }] }] },
    }));
    expect(list).toHaveLength(1);
    expect(list[0].dataSummary).toContain('牛肉 领料金额 ¥9000.00，单价 2026-11-02 45 → 2026-11-20 48 元/KG（2 个点），单价异常偏低需核对');
    expect(list[0].dataScope).toBe('领料月份 2026-11');
  });
  it('load failure is reported, not 没有物料', () => {
    const list = buildMaterialPriceTrendAiContexts(materialInput({ materials: [], expandedBatches: {}, error: '加载物料列表失败' }));
    expect(list[0].dataSummary).toBe('读取失败：加载物料列表失败');
  });
});

// ---------------------------------------------------------------- 5. 成本差异
const report: CostVarianceReport = {
  comparable: true, comparabilityReason: null, standardCostBasis: null, processSecretNote: null,
  startDate: '2026-10-28', endDate: '2026-11-27',
  totalBomCost: 10000, totalActualCost: 10850, totalVariance: 850, totalVarianceRate: 8.5, varianceStatus: null,
  priceVariance: 600, usageVariance: 250, substituteVariance: null, laborVariance: 0,
  reworkVariance: null, reworkStatus: 'NONE', reworkSummary: null,
  comparedPlanCount: 3, incomparablePlanCount: 1, batchCount: 5,
  planVariances: [{
    planId: 'p1', planNumber: 'PP-001', productName: '牛肉丸', standardCost: 4000, actualCost: 4400, totalVariance: 400, varianceRate: 10,
  } as NonNullable<CostVarianceReport['planVariances']>[number]],
};

describe('buildCostVarianceAiContexts', () => {
  it('honors report masking even without a per-plan flag', () => {
    const list = buildCostVarianceAiContexts({
      report: { ...report, amountsHidden: true, totalBomCost: null, totalVariance: null },
      range: ['2026-10-28', '2026-11-27'], loading: false, error: '',
    });
    for (const key of ['cost-variance-summary', 'cost-variance-plans']) {
      const { dataSummary } = byKey(list, key);
      expect(dataSummary).toContain('经营成本查看权限');
      expect(dataSummary).toContain('已隐藏');
      expect(dataSummary).not.toMatch(/无法比较|¥|%/);
    }
    expect(byKey(list, 'cost-variance-plans').dataSummary).toContain('PP-001');
  });
  it('summarizes the period cards and per-plan rows', () => {
    const list = buildCostVarianceAiContexts({ report, range: ['2026-10-28', '2026-11-27'], loading: false, error: '' });
    const sum = byKey(list, 'cost-variance-summary');
    expect(sum.dataSummary).toContain('标准成本（可比部分）¥10000.00');
    expect(sum.dataSummary).toContain('差异 +¥850.00（+8.50%）');
    expect(sum.dataSummary).toContain('回料差 无回料');
    expect(sum.dataScope).toBe('2026-10-28 至 2026-11-27');
    expect(byKey(list, 'cost-variance-plans').dataSummary).toContain('PP-001 牛肉丸：标准 ¥4000.00，实际 ¥4400.00，差异 +¥400.00（+10.00%）');
  });
  it('null items are 无法比较 and listed as unavailable, never ¥0', () => {
    const sum = byKey(buildCostVarianceAiContexts({ report, range: ['2026-10-28', '2026-11-27'], loading: false, error: '' }), 'cost-variance-summary');
    expect(sum.dataSummary).toContain('替代料差 无法比较');
    expect(sum.unavailableMetrics).toEqual(['替代料差']);
  });
  it('failed load says so without numbers', () => {
    const list = buildCostVarianceAiContexts({ report: null, range: ['2026-10-28', '2026-11-27'], loading: false, error: '成本差异报表加载失败' });
    expect(list).toHaveLength(1);
    expect(list[0].dataSummary).toBe('读取失败：成本差异报表加载失败');
    expect(list[0].dataSummary).not.toMatch(AMOUNT);
  });
});

// ---------------------------------------------------------------- 6. 成本损耗异常
const deviation = (over: Partial<CostDeviationCase>): CostDeviationCase => ({
  id: 'c1', sourceType: 'COST_VARIANCE', sourceLabel: '成本差异', planId: 'p1', planNumber: 'PP-001', productName: '牛肉丸',
  stage: 'OPEN', stageLabel: '待处理', ownerRole: 'finance', ownerUserId: null, ownerName: null, metricPct: 12, thresholdPct: 5,
  amountVariance: 480, priceMasked: false, unknownItemCount: 0, summary: '实际成本高于标准 12%', belowThresholdAt: null,
  resolutionCode: null, resolutionLabel: null, resolutionNote: null, resolvedAt: null, lastRefreshedAt: '', createdAt: '',
  ...over,
});

describe('buildCostDeviationAiContexts', () => {
  const thresholds = { variancePct: 5, balancePct: null };
  it('lists cases with amount, owner and stage, plus thresholds', () => {
    const list = buildCostDeviationAiContexts({ cases: [deviation({})], thresholds, openOnly: true, loading: false, error: '' });
    expect(byKey(list, 'deviation-thresholds').dataSummary).toBe('成本差异阈值 5%，物料损耗阈值 未配置');
    const cases = byKey(list, 'deviation-cases');
    expect(cases.dataSummary).toContain('成本差异 PP-001 牛肉丸：实际成本高于标准 12%，差异金额 ¥480，负责人 未指定，待处理');
    expect(cases.dataScope).toBe('只看未处理');
  });
  it('masked amounts stay hidden', () => {
    const cases = byKey(buildCostDeviationAiContexts({ cases: [deviation({ priceMasked: true, amountVariance: null })], thresholds, openOnly: false, loading: false, error: '' }), 'deviation-cases');
    expect(cases.dataSummary).toContain('差异金额 无权查看');
    expect(cases.dataSummary).not.toMatch(AMOUNT);
  });
  it('a failed list is not reported as 没有异常', () => {
    const cases = byKey(buildCostDeviationAiContexts({ cases: [], thresholds, openOnly: true, loading: false, error: '网络错误' }), 'deviation-cases');
    expect(cases.dataSummary).toBe('读取失败：网络错误');
    expect(cases.dataSummary).not.toContain('没有异常');
  });
});

// ---------------------------------------------------------------- 7. 成本汇总 (M67)
describe('buildM67CostSummaryAiContexts', () => {
  const rows = [
    { orderNumber: 'SO-1', productName: '牛肉丸', overallYieldRate: 0.82, totalCost: 1200.5 },
    { orderNumber: 'SO-2', productName: '鸡块', overallYieldRate: null, totalCost: null, knownCostSubtotal: 300 },
  ];
  it('summarizes orders with yield and cost and the order-date range', () => {
    const [ctx] = buildM67CostSummaryAiContexts({ rows, range: ['2026-10-28', '2026-11-27'], loading: false, error: '', masked: false });
    expect(ctx.dataSummary).toContain('SO-1 牛肉丸：出成率 82.0%，总成本 ¥1,200.50');
    expect(ctx.dataSummary).toContain('SO-2 鸡块：出成率 —，已知成本 ¥300.00（待补）');
    expect(ctx.dataSummary).toContain('costComplete=false · 已知成本小计 ¥1,500.50（含 1 单待补成本）');
    expect(ctx.dataSummary).not.toContain('合计总成本');
    expect(ctx.dataScope).toBe('下单日 2026-10-28 至 2026-11-27');
  });
  it('rows without any visible cost carry no amount', () => {
    const [ctx] = buildM67CostSummaryAiContexts({ rows: [{ orderNumber: 'SO-3', productName: '鱼丸', overallYieldRate: 0.9, totalCost: null }], range: ['2026-10-28', '2026-11-27'], loading: false, error: '', masked: true });
    expect(ctx.dataSummary).not.toMatch(AMOUNT);
    expect(ctx.dataSummary).not.toContain('合计');
    expect(ctx.unavailableMetrics).toEqual(['总成本（无价格权限或未采集）']);
  });
  it('error / empty are honest', () => {
    expect(buildM67CostSummaryAiContexts({ rows: [], range: ['a', 'b'], loading: false, error: '加载失败', masked: false })[0].dataSummary).toBe('读取失败：加载失败');
    expect(buildM67CostSummaryAiContexts({ rows: [], range: ['a', 'b'], loading: true, error: '', masked: false })[0].dataSummary).toBe('尚未加载');
  });
});

// ---------------------------------------------------------------- 8. 外部软件对照
const STATE_LABELS = { MATCH: '一致', DIFF: '有差异', UNIT_MISMATCH: '单位不同，不比较', EXTERNAL_ONLY: 'Cretas 没有记录', CRETAS_ONLY: '外部没有记录' };
function externalInput(over: Partial<ExternalSoftwareAiInput> = {}): ExternalSoftwareAiInput {
  return {
    loading: false,
    error: '',
    integration: {
      system: 'blacklake', label: '黑湖', status: 'AUTHORIZED', authorizedAt: '2026-10-01', lastCollectedAt: '2026-11-27 06:00', stale: false, connected: true, reason: null,
      datasets: [{ dataset: 'report', label: '报工', rowCount: 340, collectedAt: '2026-11-27 06:00' }],
    } as ExternalSoftwareAiInput['integration'],
    comparison: {
      system: 'blacklake', label: '黑湖', available: true, reason: null, asOf: '2026-11-27 06:00', stale: false, from: '2026-11-14', to: '2026-11-27', cretasTruncated: false,
      rows: [
        { reportDate: '2026-11-20', productName: '牛肉丸', processName: '成型', externalGoodQty: 100, externalUnit: 'kg', externalReportCount: 1, cretasGoodQty: 96, cretasUnit: 'kg', cretasReportCount: 1, difference: -4, state: 'DIFF' },
        { reportDate: '2026-11-21', productName: '牛肉丸', processName: '成型', externalGoodQty: 80, externalUnit: 'kg', externalReportCount: 1, cretasGoodQty: 80, cretasUnit: 'kg', cretasReportCount: 1, difference: 0, state: 'MATCH' },
      ],
    } as ExternalSoftwareAiInput['comparison'],
    dataIssues: null,
    issueError: '',
    stateLabels: STATE_LABELS,
    ...over,
  };
}

describe('buildExternalSoftwareAiContexts', () => {
  it('reports source freshness, comparison counts and mismatching rows', () => {
    const list = buildExternalSoftwareAiContexts(externalInput());
    expect(byKey(list, 'external-source').dataSummary).toContain('外部数据时点 2026-11-27 06:00');
    expect(byKey(list, 'external-source').dataSummary).toContain('报工 340 行汇总');
    const cmp = byKey(list, 'report-comparison');
    expect(cmp.dataSummary).toContain('共 2 行（一致 1，有差异 1');
    expect(cmp.dataSummary).toContain('2026-11-20 牛肉丸 成型：Cretas 96 kg，黑湖 100 kg，有差异');
    expect(cmp.dataSummary).not.toContain('2026-11-21');
    expect(cmp.dataScope).toContain('报工日 2026-11-14 至 2026-11-27');
  });
  it('not connected / issue read failure never become 0 rows', () => {
    const list = buildExternalSoftwareAiContexts(externalInput({
      comparison: { ...externalInput().comparison!, available: false, reason: '外部数据未接入（找平台）', rows: [] },
      issueError: '数据需修正清单读取失败',
    }));
    expect(byKey(list, 'report-comparison').dataSummary).toBe('外部数据未接入（找平台）');
    expect(byKey(list, 'data-issues').dataSummary).toBe('读取失败：数据需修正清单读取失败');
    expect(allText(list)).not.toContain('共 0');
  });
  it('unauthorized factory and load failure', () => {
    expect(buildExternalSoftwareAiContexts(externalInput({ integration: null, comparison: null }))[0].dataSummary).toBe('本厂未授权外部软件接口，没有对照数据');
    expect(buildExternalSoftwareAiContexts(externalInput({ integration: null, comparison: null, error: '外部软件授权读取失败' }))[0].dataSummary).toBe('读取失败：外部软件授权读取失败');
  });
});

// ---------------------------------------------------------------- 9. 数据完整度
describe('buildDataCompletenessAiContexts', () => {
  const modules = [
    { entityType: 'PROCESSING_BATCH', overallCompleteness: 90, totalRecords: 120, fieldCompleteness: { batch_number: 100, actual_quantity: 62.5 } },
    { entityType: 'MATERIAL_BATCH', overallCompleteness: 70, totalRecords: 80, fieldCompleteness: {} },
  ];
  const labels = { entityLabel: (t: string) => ({ PROCESSING_BATCH: '生产批次', MATERIAL_BATCH: '物料批次' }[t] ?? t), fieldLabel: (f: string) => ({ batch_number: '批次号', actual_quantity: '实际数量' }[f] ?? f), moduleMeta: () => '' };
  it('summarizes average, modules and the selected module fields (lowest first)', () => {
    const list = buildDataCompletenessAiContexts({ modules, selected: modules[0], loading: false, error: '', serviceAvailable: true, ...labels });
    expect(byKey(list, 'completeness-overview').dataSummary).toBe('平均完整度 80%；2 个模块；共 200 条记录');
    expect(byKey(list, 'completeness-modules').dataSummary).toBe('生产批次 90.0%（120 条）；物料批次 70.0%（80 条）');
    const fields = byKey(list, 'completeness-fields');
    expect(fields.title).toBe('生产批次 - 字段完整度');
    expect(fields.dataSummary).toBe('实际数量 62.5%；批次号 100.0%');
  });
  it('service down / failed load never reports 0%', () => {
    const down = buildDataCompletenessAiContexts({ modules: [], selected: null, loading: false, error: '', serviceAvailable: false, ...labels });
    expect(down).toHaveLength(1);
    expect(down[0].dataSummary).toBe('数据完整度服务暂不可用');
    const failed = buildDataCompletenessAiContexts({ modules: [], selected: null, loading: false, error: '加载完整度数据失败', serviceAvailable: true, ...labels });
    expect(failed[0].dataSummary).toBe('读取失败：加载完整度数据失败');
    expect(failed[0].dataSummary).not.toContain('0%');
  });
});
