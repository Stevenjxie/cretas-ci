import { describe, expect, it } from 'vitest';
import { buildProductionReportAiContexts } from '@/views/analytics/production-report/productionReportAiContexts';
import { buildBomAchievementAiContexts } from '@/views/production/bomAchievementAiContexts';
import { buildProcessIoAiContexts, type ProcessIoAiInput } from '@/views/production/processIoAiContexts';
import { buildLaborEfficiencyAiContexts } from '@/views/production/labor-efficiency/laborEfficiencyAiContexts';
import { buildM67YieldCostAiContexts, type M67YieldCostAiInput } from '@/views/production-analytics/m67YieldCostAiContexts';
import { buildAnalyticsOverviewAiContexts, type AnalyticsOverviewAiInput } from '@/views/analytics/analyticsOverviewAiContexts';
import { buildAiReportsAiContexts, type AiReportsAiInput } from '@/views/analytics/ai-reports/aiReportsAiContexts';
import { buildAlertDashboardAiContexts, type AlertDashboardAiInput } from '@/views/analytics/alertDashboardAiContexts';
import type { AnalysisChartContext } from '../analysisBullets';

const byKey = (list: AnalysisChartContext[], key: string): AnalysisChartContext => {
  const found = list.find((c) => c.key === key);
  if (!found) throw new Error(`missing context ${key}: ${list.map((c) => c.key).join(',')}`);
  return found;
};
/** 负例：摘要里不许出现任何数字 (没加载/失败时不编数) */
const noDigits = (s: string) => expect(s).not.toMatch(/\d/);

describe('车间实时生产报表', () => {
  const rows = [
    { productName: '黑椒牛柳', totalQuantity: 1250, unit: 'kg' },
    { productName: '宫保鸡丁', totalQuantity: 830.5, unit: 'kg' },
    { productName: '礼盒装', totalQuantity: 40, unit: '箱' },
  ];
  it('reports real per-product quantities, per-unit totals and the shown window', () => {
    const ctx = buildProductionReportAiContexts({
      rows, loaded: true, loadError: '', periodLabel: '本月',
      window: { start: '2026-11-01', end: '2026-11-28' }, windowNotice: '',
    });
    const chart = byKey(ctx, 'production-by-product');
    expect(chart.title).toBe('产品生产统计');
    expect(chart.dataSummary).toContain('黑椒牛柳 1,250 kg');
    expect(chart.dataSummary).toContain('礼盒装 40 箱');
    expect(chart.dataScope).toContain('2026-11-01 至 2026-11-28');
    const summary = byKey(ctx, 'production-summary');
    expect(summary.dataSummary).toContain('产品种类 3 种');
    expect(summary.dataSummary).toContain('2,080.5 kg + 40 箱');
    expect(summary.dataSummary).toContain('最高产量产品 黑椒牛柳');
  });
  it('load failure → error text, no invented numbers', () => {
    const ctx = buildProductionReportAiContexts({
      rows: [], loaded: true, loadError: '网络错误', periodLabel: '今日', window: null, windowNotice: '',
    });
    for (const c of ctx) {
      expect(c.dataSummary).toBe('加载失败：网络错误');
      expect(c.unavailableMetrics?.length).toBeGreaterThan(0);
    }
    const notLoaded = buildProductionReportAiContexts({ rows: [], loaded: false, loadError: '', periodLabel: '今日', window: null, windowNotice: '' });
    notLoaded.forEach((c) => { expect(c.dataSummary).toBe('尚未加载'); noDigits(c.dataSummary); });
  });
});

describe('BOM用量对比', () => {
  it('reports KPI with caliber and worst-deviation batches first', () => {
    const ctx = buildBomAchievementAiContexts({
      rows: [
        { batchNumber: 'PB-001', productName: '黑椒牛柳', plannedTotal: 100, actualTotal: 101, achievementRate: 101 },
        { batchNumber: 'PB-002', productName: '宫保鸡丁', plannedTotal: 200, actualTotal: 236, achievementRate: 118 },
        { batchNumber: 'PB-003', productName: '酱牛肉', plannedTotal: 0, actualTotal: null },
      ],
      kpi: { total: 3, avgRate: 109.5, overConsumptionCount: 1, minRate: 101 },
      caliber: '仅基于 2/3 个有计划数据的批次',
      dateRange: ['2026-11-01', '2026-11-28'],
      loaded: true, loadError: '',
    });
    const kpi = byKey(ctx, 'bom-kpi');
    expect(kpi.dataSummary).toContain('总批次数 3');
    expect(kpi.dataSummary).toContain('平均用量比 109.5%');
    expect(kpi.dataSummary).toContain('用量偏差批次数 (偏离计划 >5%) 1');
    expect(kpi.dataSummary).toContain('仅基于 2/3');
    expect(kpi.dataScope).toContain('2026-11-01 至 2026-11-28');
    const batches = byKey(ctx, 'bom-batches').dataSummary;
    expect(batches.indexOf('PB-002')).toBeLessThan(batches.indexOf('PB-001'));
    expect(batches).toContain('用量比 118%');
    expect(batches).toContain('PB-003(酱牛肉) 计划 0 / 实际含工艺保密物料未合计，用量比 算不出');
  });
  it('no rated batch → averages listed unavailable, not 0%', () => {
    const ctx = buildBomAchievementAiContexts({
      rows: [{ batchNumber: 'PB-9', plannedTotal: 0, actualTotal: 0 }],
      kpi: { total: 1, avgRate: null, overConsumptionCount: 0, minRate: null },
      caliber: '无批次有计划数据, 算不出用量比', dateRange: null, loaded: true, loadError: '',
    });
    const kpi = byKey(ctx, 'bom-kpi');
    expect(kpi.dataSummary).not.toContain('0%');
    expect(kpi.unavailableMetrics).toEqual(['平均用量比', '最低用量比']);
    const failed = buildBomAchievementAiContexts({
      rows: [], kpi: { total: 0, avgRate: null, overConsumptionCount: 0, minRate: null },
      caliber: '', dateRange: null, loaded: true, loadError: '加载批次数据失败',
    });
    failed.forEach((c) => { expect(c.dataSummary).toContain('加载失败'); noDigits(c.dataSummary); });
  });
});

describe('工序级投入产出对比', () => {
  const base: ProcessIoAiInput = {
    activeTab: 'summary',
    titles: { summary: '工序汇总', balance: '物料平衡表' },
    rows: [
      { processName: '解冻', inputQuantity: 500, outputQuantity: 470, conversionRate: 94, wastageRate: 6, inputUnit: 'kg', outputUnit: 'kg', unitComparable: true, batchCount: 4 },
      { processName: '包装', inputQuantity: null, outputQuantity: 120, conversionRate: null, wastageRate: null, inputUnit: null, outputUnit: '箱', unitComparable: false, batchCount: 2 },
    ],
    kpi: { processCount: 2, comparableCount: 1, avgConversion: 94, avgWastage: 6, lowEfficiencyCount: 0 },
    dateRange: ['2026-11-20', '2026-11-27'],
    productName: '黑椒牛柳',
    loaded: true, loadError: '',
    balance: { warnPct: 5, redPct: 15, plans: [] },
    balanceDate: '2026-11-27', balanceLoaded: false, balanceError: '',
  };
  it('summary tab: KPI + per-process numbers, incomparable stays unknown', () => {
    const [ctx] = buildProcessIoAiContexts(base);
    expect(ctx.key).toBe('process-io-summary');
    expect(ctx.title).toBe('工序汇总');
    expect(ctx.dataSummary).toContain('工序 2 道 (1 道可计算)');
    expect(ctx.dataSummary).toContain('解冻 投入 500 kg → 产出 470 kg，转化率 94%，损耗率 6%');
    expect(ctx.dataSummary).toContain('包装 投入 — → 产出 120 箱，转化率算不出');
    expect(ctx.dataScope).toBe('2026-11-20 至 2026-11-27，黑椒牛柳');
  });
  it('balance tab: only the balance context, with plan rows', () => {
    const ctx = buildProcessIoAiContexts({
      ...base,
      activeTab: 'balance',
      balanceLoaded: true,
      balance: { warnPct: 5, redPct: 15, plans: [{ planNumber: 'PP-7', productName: '黑椒牛柳', rows: [
        { processName: '腌制', level: 'RED', unit: 'kg', input: 300, output: 240, unexplained: 48, unexplainedPct: 16 },
      ] }] },
    });
    expect(ctx).toHaveLength(1);
    expect(ctx[0].key).toBe('process-material-balance');
    expect(ctx[0].dataSummary).toContain('黑椒牛柳(PP-7) 腌制 投入 300 kg 产出 240 kg 未解释 48 kg (16%) 超差');
    expect(ctx[0].dataScope).toContain('2026-11-27');
  });
  it('failure / not loaded → no numbers', () => {
    const [failed] = buildProcessIoAiContexts({ ...base, rows: [], loadError: '服务不可用' });
    expect(failed.dataSummary).toBe('加载失败：服务不可用');
    const [bal] = buildProcessIoAiContexts({ ...base, activeTab: 'balance' });
    expect(bal.dataSummary).toBe('尚未加载');
  });
});

describe('人效对比分析', () => {
  it('lists batches by variance with money and status counts', () => {
    const [ctx] = buildLaborEfficiencyAiContexts({
      rows: [
        { batchNumber: 'B-1', productName: '黑椒牛柳', quotedLaborCostPerKg: 2.5, actualLaborCostPerKg: 2.8, quotedLaborCostPerBox: 10, actualLaborCostPerBox: 11.2, varianceRate: 12, varianceStatus: 'WARNING', stepDetails: [] },
        { batchNumber: 'B-2', productName: '宫保鸡丁', quotedLaborCostPerKg: 2, actualLaborCostPerKg: 1.9, quotedLaborCostPerBox: 8, actualLaborCostPerBox: 7.6, varianceRate: -5, varianceStatus: 'NORMAL', stepDetails: [] },
      ],
      startDate: '2026-10-29', endDate: '2026-11-28', productName: '', loaded: true, loadError: '',
    });
    expect(ctx.key).toBe('labor-cost-compare');
    expect(ctx.dataSummary).toContain('共 2 个批次 (预警 1、正常 1)');
    expect(ctx.dataSummary).toContain('B-1(黑椒牛柳) 报价 ¥2.50/kg、实际 ¥2.80/kg');
    expect(ctx.dataSummary).toContain('偏差率 +12.00%');
    expect(ctx.dataSummary.indexOf('B-1')).toBeLessThan(ctx.dataSummary.indexOf('B-2'));
    expect(ctx.dataScope).toBe('2026-10-29 至 2026-11-28，全部产品，实际 vs 报价人工成本');
  });
  it('price-masked money stays "—" and is listed unavailable, never ¥0', () => {
    const [ctx] = buildLaborEfficiencyAiContexts({
      rows: [{ batchNumber: 'B-3', productName: '酱牛肉', quotedLaborCostPerKg: null, actualLaborCostPerKg: null, quotedLaborCostPerBox: null, actualLaborCostPerBox: null, varianceRate: null, varianceStatus: 'NORMAL', stepDetails: [] }],
      startDate: '2026-11-01', endDate: '2026-11-28', productName: '酱牛肉', loaded: true, loadError: '',
    });
    expect(ctx.dataSummary).not.toContain('¥0');
    expect(ctx.unavailableMetrics).toContain('偏差率');
    expect(ctx.unavailableMetrics?.[0]).toContain('人工成本');
    const [failed] = buildLaborEfficiencyAiContexts({ rows: [], startDate: '', endDate: '', productName: '', loaded: true, loadError: '网络错误' });
    expect(failed.dataSummary).toBe('加载失败：网络错误');
  });
});

describe('成品出厂核算', () => {
  const base: M67YieldCostAiInput = {
    target: 'PB-20261127-01', mode: 'batch', loading: false, error: '', costError: '', hasData: true,
    overallYield: { value: 72.36, unit: '%', subtitle: '' },
    singleBoxCost: 18.456, singleBoxLaborCost: 2.1, boxCount: 200,
    steps: [{ processName: '解冻', totalInput: 500, totalOutput: 470, inputUnit: 'kg', outputUnit: 'kg', avgYieldRate: 0.94 }],
    costRows: [
      { name: '原料', amount: 3000, perBox: 15, collectionLabel: '已归集', complete: true },
      { name: '设备', amount: null, perBox: null, collectionLabel: '未归集', complete: false },
    ],
    totalCost: 3691.2, missingCostItemCount: 0,
    recon: { warnMessages: ['腌料多投 8%'], auxOverCostTotal: 56.4, overFeedRate: 0.08 },
  };
  it('KPI, step yield, cost breakdown and recon carry the page numbers', () => {
    const ctx = buildM67YieldCostAiContexts(base);
    const kpi = byKey(ctx, 'm67-kpi');
    expect(kpi.dataSummary).toContain('整批出成率 72.4%');
    expect(kpi.dataSummary).toContain('单盒成本 18.46 元/盒');
    expect(kpi.dataSummary).toContain('产出盒数 200 盒');
    expect(kpi.dataScope).toBe('批次 PB-20261127-01');
    expect(byKey(ctx, 'm67-step-yield').dataSummary).toContain('解冻 500 kg → 470 kg，出成率 94.0%');
    const cost = byKey(ctx, 'm67-box-cost');
    expect(cost.dataSummary).toContain('总成本 ¥3691.20');
    expect(cost.dataSummary).toContain('原料 ¥3000.00 (15.00 元/盒)');
    expect(cost.dataSummary).toContain('设备 未归集');
    expect(cost.unavailableMetrics).toEqual(['设备']);
    expect(byKey(ctx, 'm67-aux-recon').dataSummary).toContain('辅料超标成本 ¥56.40');
  });
  it('unknown cost/box count stays unknown; nothing selected → no numbers', () => {
    const ctx = buildM67YieldCostAiContexts({ ...base, singleBoxCost: null, boxCount: null, missingCostItemCount: 2, recon: null,
      overallYield: { value: '不可计算', unit: '', subtitle: '投入、产出或计划 pinned 换算依据不完整' } });
    const kpi = byKey(ctx, 'm67-kpi');
    expect(kpi.dataSummary).toContain('单盒成本 未归集 (2 项待处理)');
    expect(kpi.dataSummary).toContain('产出盒数 算不出');
    expect(kpi.unavailableMetrics).toEqual(expect.arrayContaining(['整批出成率', '单盒成本', '产出盒数']));
    const empty = buildM67YieldCostAiContexts({ ...base, target: '', hasData: false });
    expect(empty).toHaveLength(1);
    noDigits(empty[0].dataSummary);
    expect(buildM67YieldCostAiContexts({ ...base, error: '批次不存在' })[0].dataSummary).toBe('加载失败：批次不存在');
  });
});

describe('数据分析中心', () => {
  const ok: AnalyticsOverviewAiInput = {
    loaded: true,
    failed: { production: false, quality: false, warehouse: false, equipment: false },
    production: { todayOutput: 1520, completedBatches: 6 },
    quality: { totalInspections: 40, passRate: 97.5, pendingCount: 3 },
    warehouse: { totalMaterialBatches: 85, lowStockCount: 0 },
    equipment: { totalEquipments: 24, alertCount: 2 },
  };
  it('each card carries its readings; real 0 stays 0', () => {
    const ctx = buildAnalyticsOverviewAiContexts(ok);
    expect(byKey(ctx, 'overview-production').dataSummary).toBe('今日产量 1520；完成批次 6');
    expect(byKey(ctx, 'overview-quality').dataSummary).toBe('合格率 97.5%；待检 3');
    expect(byKey(ctx, 'overview-warehouse').dataSummary).toBe('原料批次 85；低库存 0');
    expect(byKey(ctx, 'overview-equipment').dataSummary).toBe('设备总数 24；告警 2');
    expect(byKey(ctx, 'overview-sales-cost').unavailableMetrics).toContain('今日成本');
  });
  it('failed endpoint → 读取失败, not 0; zero inspections → pass rate unavailable', () => {
    const ctx = buildAnalyticsOverviewAiContexts({
      ...ok,
      failed: { ...ok.failed, production: true },
      production: { todayOutput: null, completedBatches: null },
      quality: { totalInspections: 0, passRate: 0, pendingCount: 1 },
    });
    const prod = byKey(ctx, 'overview-production');
    expect(prod.dataSummary).toContain('读取失败');
    noDigits(prod.dataSummary);
    expect(prod.unavailableMetrics).toEqual(['今日产量', '完成批次']);
    const quality = byKey(ctx, 'overview-quality');
    expect(quality.dataSummary).not.toContain('0%');
    expect(quality.unavailableMetrics).toEqual(['合格率']);
  });
});

describe('AI 经营报告', () => {
  const base: AiReportsAiInput = {
    titles: { list: 'AI 经营报告', detail: '报告详情', latestArchive: '最新归档' },
    typeLabels: { daily: '日报', weekly: '周报', monthly: '月报' },
    filterLabel: '全部',
    reports: [
      { id: 12, reportType: 'monthly', periodStart: '2026-10-01', periodEnd: '2026-10-31', createdAt: '2026-11-01T08:00:00', summaryText: '## 摘要\n收入 **¥1,280,000**，毛利率 23.4%', generationStatus: 'SUCCESS' },
      { id: 11, reportType: 'daily', periodStart: '2026-11-27', periodEnd: '2026-11-27', createdAt: '2026-11-28T01:00:00', generationStatus: 'FAILED', failureReason: '当天没有经营数据' },
    ],
    loaded: true, listError: '', opened: null, openedError: '', latestArchived: null,
  };
  it('opened report: type, period, truncated body key points', () => {
    const longBody = `# 10 月经营月报\n收入 ¥1,280,000，环比 +6.2%。${'明细'.repeat(800)}`;
    const ctx = buildAiReportsAiContexts({ ...base, opened: { reportId: 12, success: true, analysis: longBody, generationStatus: 'SUCCESS', generatedAt: '2026-11-01 08:00' } });
    const opened = byKey(ctx, 'opened-report');
    expect(opened.title).toBe('报告详情');
    expect(opened.dataSummary).toContain('月报 #12');
    expect(opened.dataSummary).toContain('收入 ¥1,280,000，环比 +6.2%');
    expect(opened.dataSummary).not.toContain('# 10 月'); // Markdown 标题标记已去掉
    expect(opened.dataSummary.length).toBeLessThan(800);
    expect(opened.dataScope).toBe('2026-10-01 至 2026-10-31');
    const list = byKey(ctx, 'report-list');
    expect(list.dataSummary).toContain('#11 日报 2026-11-27 至 2026-11-27 失败 (当天没有经营数据)');
    const total = ctx.reduce((n, c) => n + c.title.length + c.dataSummary.length, 0);
    expect(total).toBeLessThan(1900);
  });
  it('list failure / empty → no invented report content', () => {
    const failed = buildAiReportsAiContexts({ ...base, reports: [], listError: '无权限' });
    expect(failed).toHaveLength(1);
    expect(failed[0].dataSummary).toBe('报告列表读取失败：无权限');
    const empty = buildAiReportsAiContexts({ ...base, reports: [] });
    expect(empty[0].dataSummary).toBe('还没有生成过报告');
    const detailFailed = buildAiReportsAiContexts({ ...base, openedError: '报告不存在' });
    expect(byKey(detailFailed, 'opened-report').dataSummary).toBe('报告读取失败：报告不存在');
  });
});

describe('生产异常预警', () => {
  const labels = {
    level: (v: string) => ({ CRITICAL: '严重', WARNING: '警告' } as Record<string, string>)[v] ?? v,
    status: (v: string) => ({ ACTIVE: '待处理' } as Record<string, string>)[v] ?? v,
    alertType: (v: string) => ({ YIELD_DROP: '良率下降' } as Record<string, string>)[v] ?? v,
    metric: (v: string) => ({ yield_rate: '良率' } as Record<string, string>)[v] ?? v,
  };
  const base: AlertDashboardAiInput = {
    summary: { criticalCount: 2, warningCount: 5, activeCount: 6, resolvedToday: 1 },
    summaryLoaded: true, summaryError: '',
    alerts: [{ level: 'CRITICAL', alertType: 'YIELD_DROP', metricName: 'yield_rate', description: '', currentValue: 81.2, baselineValue: 92, deviationPercent: -11.7, status: 'ACTIVE', productName: '黑椒牛柳', createdAt: '2026-11-28 09:12' }],
    totalAlerts: 13, alertsLoaded: true, alertsError: '',
    filterStatusLabel: '待处理', filterLevelLabel: '', page: 1, labels,
  };
  it('summary counts and alert rows with values', () => {
    const ctx = buildAlertDashboardAiContexts(base);
    expect(byKey(ctx, 'alert-summary').dataSummary).toBe('严重告警 2；警告 5；待处理 6；今日已解决 1');
    const list = byKey(ctx, 'alert-list');
    expect(list.dataSummary).toContain('共 13 条，本页 1 条');
    expect(list.dataSummary).toContain('[严重·待处理] 良率下降 黑椒牛柳 良率，当前 81.2 / 基线 92 (偏离 -11.7%)');
    expect(list.dataScope).toBe('状态：待处理，级别：全部，第 1 页');
  });
  it('summary failure / missing fields are unavailable, not 0', () => {
    const failed = buildAlertDashboardAiContexts({ ...base, summary: {}, summaryError: '加载告警汇总失败' });
    const s = byKey(failed, 'alert-summary');
    noDigits(s.dataSummary);
    expect(s.unavailableMetrics).toHaveLength(4);
    const partial = byKey(buildAlertDashboardAiContexts({ ...base, summary: { criticalCount: 0 } }), 'alert-summary');
    expect(partial.dataSummary).toBe('严重告警 0；警告 —；待处理 —；今日已解决 —');
    expect(partial.unavailableMetrics).toEqual(['警告', '待处理', '今日已解决']);
    const listFailed = byKey(buildAlertDashboardAiContexts({ ...base, alerts: [], alertsError: '网络错误' }), 'alert-list');
    expect(listFailed.dataSummary).toBe('列表读取失败：网络错误');
  });
});
