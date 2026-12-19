import { describe, it, expect } from 'vitest';
import { readFileSync } from 'node:fs';
import { resolve } from 'node:path';
import {
  periodSelectionToRequest,
  periodRequestLabel,
  dashboardRenderKey,
  createQueryHistory,
  findingSections,
  chartGapReason,
  chartNotes,
  createDataVersion,
  buildChartNav,
  kpiDisplayParts,
} from '../financialDashboardState';
import type { ChartStateLike as ChartLike } from '../financialDashboardState';
import type { PeriodSelection } from '@/components/smartbi/PeriodSelector.vue';

const sel = (s: Partial<PeriodSelection>): PeriodSelection =>
  ({ type: 'year', year: 2026, value: '2026', ...s }) as PeriodSelection;

describe('KPI 金额与完整单位分开排版', () => {
  it.each([
    ['35,430.33万', '元', '35,430.33', '万元'],
    ['-1.20亿', '元', '-1.20', '亿元'],
    ['26.3', '%', '26.3', '%'],
    ['+0.1', '个百分点', '+0.1', '个百分点'],
    ['8月 (124.4%)', '', '8月 (124.4%)', ''],
  ])('%s %s 保留金额与单位', (value, unit, expectedValue, expectedUnit) => {
    expect(kpiDisplayParts(value, unit)).toMatchObject({ value: expectedValue, unit: expectedUnit });
  });
});

describe('periodSelectionToRequest (期间选择 → 后端参数)', () => {
  it('全部历史 → period_type=all, 不按年过滤', () => {
    expect(periodSelectionToRequest(sel({ allHistory: true }))).toEqual({
      periodType: 'all', year: 2026, startMonth: 1, endMonth: 12,
    });
  });

  it('单年 → period_type=year, 只要那一年', () => {
    expect(periodSelectionToRequest(sel({ type: 'year', year: 2025, value: '2025' }))).toEqual({
      periodType: 'year', year: 2025, startMonth: 1, endMonth: 12,
    });
  });

  it('单月 "2026-03" → 只要 3 月 (修复前会落到 1-12 月)', () => {
    expect(periodSelectionToRequest(sel({ type: 'month', value: '2026-03' }))).toEqual({
      periodType: 'month_range', year: 2026, startMonth: 3, endMonth: 3,
    });
  });

  it('单季 "2026-Q3" → 7-9 月', () => {
    expect(periodSelectionToRequest(sel({ type: 'quarter', value: '2026-Q3' }))).toEqual({
      periodType: 'month_range', year: 2026, startMonth: 7, endMonth: 9,
    });
  });

  it('月份区间 1-7 月', () => {
    expect(periodSelectionToRequest(sel({ type: 'month_range', value: ['2026-01', '2026-07'] }))).toEqual({
      periodType: 'month_range', year: 2026, startMonth: 1, endMonth: 7,
    });
  });

  it('季度区间 Q1-Q2 → 1-6 月 (修复前把 "Q1" 当数字解析成 NaN)', () => {
    expect(periodSelectionToRequest(sel({ type: 'quarter_range', value: ['2026-Q1', '2026-Q2'] }))).toEqual({
      periodType: 'month_range', year: 2026, startMonth: 1, endMonth: 6,
    });
  });

  it('同年自定义区间按月份区间处理, 年份取区间本身', () => {
    expect(periodSelectionToRequest(sel({ type: 'custom', year: 2026, value: ['2025-02', '2025-08'] }))).toEqual({
      periodType: 'month_range', year: 2025, startMonth: 2, endMonth: 8,
    });
  });

  it('跨年自定义区间 → 明确报错, 不静默截断', () => {
    const r = periodSelectionToRequest(sel({ type: 'custom', value: ['2025-11', '2026-02'] }));
    expect('error' in r && r.error).toContain('跨年');
  });
});

describe('periodRequestLabel (期间按钮上的文字)', () => {
  const label = (s: Partial<PeriodSelection>) => periodRequestLabel(periodSelectionToRequest(sel(s)));

  it('各种期间各有一句人话', () => {
    expect(label({ allHistory: true })).toBe('全部历史');
    expect(label({ type: 'year', year: 2025, value: '2025' })).toBe('2025年');
    expect(label({ type: 'month', value: '2026-03' })).toBe('2026年3月');
    expect(label({ type: 'quarter', value: '2026-Q3' })).toBe('2026年Q3');
    expect(label({ type: 'month_range', value: ['2026-01', '2026-07'] })).toBe('2026年1–7月');
    expect(label({ type: 'quarter_range', value: ['2026-Q1', '2026-Q2'] })).toBe('2026年1–6月');
  });

  it('无效选择显示原因, 不显示一个看起来正常的期间', () => {
    expect(label({ type: 'custom', value: ['2025-11', '2026-02'] })).toContain('跨年');
  });
});

describe('chartGapReason / chartNotes (数据不足与口径说明要显示给用户)', () => {
  it('没有图的图表返回后端给的原因', () => {
    const chart = {
      chartType: 'channel_analysis', echartsOption: {}, kpis: [],
      metadata: { dataQuality: 'insufficient', reason: '上传的数据里没有「渠道」列' },
      analysisContext: '上传的数据里没有「渠道」列',
    };
    expect(chartGapReason(chart)).toContain('渠道');
  });

  it('有图的图表不算缺数据', () => {
    const chart = { chartType: 'x', echartsOption: { series: [] }, kpis: [], metadata: { dataQuality: 'good' } };
    expect(chartGapReason(chart)).toBeNull();
  });

  it('对账差异与口径说明都要列出', () => {
    const chart = {
      chartType: 'pnl_waterfall', echartsOption: { series: [] }, kpis: [],
      metadata: { reconciliation: ['净利润：表内 3,300，按明细计算 3,308，差额 -8'], note: '合计为各月简单平均' },
    };
    expect(chartNotes(chart)).toEqual(['净利润：表内 3,300，按明细计算 3,308，差额 -8', '合计为各月简单平均']);
  });
});

describe('buildChartNav (图表切换条只放能出图的图表)', () => {
  const entries = [
    { key: 'budget_achievement', label: '预算达成分析', group: '核心财务' },
    { key: 'yoy_mom_comparison', label: '同环比分析', group: '核心财务' },
    { key: 'channel_analysis', label: '渠道分析', group: '品类与渠道' },
    { key: 'bullet_chart', label: '目标达成进度', group: '运营专项' },
  ];
  const charts: Record<string, ChartLike> = {
    budget_achievement: { echartsOption: { series: [] }, metadata: { dataQuality: 'good' } },
    channel_analysis: { echartsOption: {}, metadata: { dataQuality: 'insufficient', reason: '上传的数据里没有「渠道」列' } },
    bullet_chart: { echartsOption: { series: [] }, metadata: { dataQuality: 'good' } },
  };
  const nav = buildChartNav(entries, k => charts[k]);

  it('能出图的按分组列出, 保持原顺序, 空分组不出现', () => {
    expect(nav.groups.map(g => [g.name, g.items.map(i => i.key)])).toEqual([
      ['核心财务', ['budget_achievement']],
      ['运营专项', ['bullet_chart']],
    ]);
  });

  it('出不了的图收进缺数据, 带原因 (后端没返回的也算)', () => {
    expect(nav.missing.map(m => [m.key, m.reason])).toEqual([
      ['yoy_mom_comparison', '这份数据缺少这张图需要的列'],
      ['channel_analysis', '上传的数据里没有「渠道」列'],
    ]);
  });
});

describe('createDataVersion (换期间/换数据后丢弃旧的分析结果)', () => {
  it('旧版本发出的请求在新版本下不再算数', () => {
    const v = createDataVersion();
    const first = v.current();
    v.bump();
    expect(v.isCurrent(first)).toBe(false);
    expect(v.isCurrent(v.current())).toBe(true);
  });
});

describe('dashboardRenderKey (每次生成完成都要重画图)', () => {
  const resp = (n: number) => ({ charts: Array.from({ length: n }, (_, i) => ({ chartType: `c${i}` })) });

  it('生成中为 null; 生成完成给出这次的结果', () => {
    const r = resp(3);
    expect(dashboardRenderKey(r, true)).toBeNull();
    expect(dashboardRenderKey(null, false)).toBeNull();
    expect(dashboardRenderKey(r, false)).toBe(r);
  });

  it('月份筛选后图表数量不变, 触发值仍然变了 (旧触发「图表数量」在这里不变, 图表区一直空着)', () => {
    const first = resp(5);
    const filtered = resp(5);
    expect(first.charts.length).toBe(filtered.charts.length);
    expect(Object.is(dashboardRenderKey(first, false), dashboardRenderKey(filtered, false))).toBe(false);
  });

  it('看板组件里画图的那个 watch 用的就是它, 不是图表数量', () => {
    const src = readFileSync(resolve(__dirname, '../FinancialDashboardPBI.vue'), 'utf8');
    const body = src.indexOf('observeChartCard(cardEl, chartType)');
    expect(body).toBeGreaterThan(0);
    const watcher = src.slice(src.lastIndexOf('watch(', body), body);
    expect(watcher.startsWith('watch(() => dashboardRenderKey(dashboardResponse.value, isGenerating.value)')).toBe(true);
    expect(watcher).not.toContain('charts.value.length');
  });
});

describe('buildChartNav + 后端给的缺数据原因 (设计复评 2026-10-23)', () => {
  const entries = [
    { key: 'budget_achievement', label: '预算达成分析', group: '核心财务' },
    { key: 'yoy_mom_comparison', label: '同环比分析', group: '核心财务' },
    { key: 'pnl_waterfall', label: '损益表瀑布图', group: '核心财务' },
    { key: 'channel_analysis', label: '渠道分析', group: '品类与渠道' },
    { key: 'hr_cost_analysis', label: '人力成本分析', group: '运营专项' },
  ];
  const charts: Record<string, ChartLike> = {
    budget_achievement: { echartsOption: { series: [] }, metadata: { dataQuality: 'good' } },
    channel_analysis: { echartsOption: {}, metadata: { dataQuality: 'insufficient', reason: '没有「渠道」列', gapKind: 'column' } },
    hr_cost_analysis: { echartsOption: {}, metadata: { dataQuality: 'insufficient', reason: '需要人工成本明细', gapKind: 'statement' } },
  };
  const unavailable = [
    { chartType: 'yoy_mom_comparison', reason: '缺少「上年」列（如 上年、去年同期），在表里补上后重新上传。', gapKind: 'column' as const },
    { chartType: 'pnl_waterfall', reason: '需要损益表：一列「项目」写科目…', gapKind: 'statement' as const },
  ];

  it('后端没出的图用后端写的原因, 不再是同一句通用话', () => {
    const nav = buildChartNav(entries, k => charts[k], unavailable);
    const byKey = Object.fromEntries(nav.missing.map(m => [m.key, m]));
    expect(byKey.yoy_mom_comparison.reason).toContain('「上年」');
    expect(byKey.pnl_waterfall.reason).toContain('损益表');
    expect(nav.missing.every(m => m.reason !== '这份数据缺少这张图需要的列')).toBe(true);
  });

  it('按「补一列」和「需要另一张表」分组', () => {
    const nav = buildChartNav(entries, k => charts[k], unavailable);
    expect(nav.missingByKind.column.map(m => m.key)).toEqual(['yoy_mom_comparison', 'channel_analysis']);
    expect(nav.missingByKind.statement.map(m => m.key)).toEqual(['pnl_waterfall', 'hr_cost_analysis']);
  });

  it('后端什么都没说时才退回通用说明 (旧后端兼容)', () => {
    const nav = buildChartNav(entries, k => charts[k]);
    const yoy = nav.missing.find(m => m.key === 'yoy_mom_comparison')!;
    expect(yoy.reason).toBe('这份数据缺少这张图需要的列');
    expect(yoy.kind).toBe('column');
  });
});

describe('createQueryHistory (刷新失败时把筛选/期间退回到页面上正显示的那一次)', () => {
  type Q = { slicers: Record<string, string[]>; period: { type: string; value: string } };

  it('没成功过时没有可退回的', () => {
    expect(createQueryHistory<Q>().lastApplied()).toBeNull();
  });

  it('退回的是成功那一次的值, 之后改动不影响它 (深拷贝)', () => {
    const h = createQueryHistory<Q>();
    const live: Q = { slicers: { 月份: [] }, period: { type: 'year', value: '2026' } };
    h.commit(live);
    live.slicers.月份.push('3月');
    live.period.value = '2026-Q3';
    const back = h.lastApplied()!;
    expect(back).toEqual({ slicers: { 月份: [] }, period: { type: 'year', value: '2026' } });
    back.slicers.月份.push('x');
    expect(h.lastApplied()!.slicers.月份).toEqual([]);
  });
});

describe('看板组件接上了失败回滚 (源码断言)', () => {
  const src = readFileSync(resolve(__dirname, '../FinancialDashboardPBI.vue'), 'utf8');
  const start = src.indexOf('async function generate(');
  const body = src.slice(start, src.indexOf('\n}\n', start));

  it('成功时记下这次的数据源、筛选和期间', () => {
    // 线上验收 (2026-10-23): 数据源编号输错时, 页面还是 5250 的数, 标签却变成「数据源 #99999999」
    expect(body).toContain('queryHistory.commit(currentQuery())');
    const fn = src.slice(src.indexOf('function currentQuery('), src.indexOf('function restoreLastApplied('));
    for (const field of ['uploadId', 'uploadIdInput', 'isInDemoMode', 'slicerFilters', 'periodSelection']) {
      expect(fn).toContain(`${field}.value`);
    }
    const restoreStart = src.indexOf('function restoreLastApplied(');
    const restore = src.slice(restoreStart, src.indexOf('function ', restoreStart + 10));
    for (const field of ['uploadId', 'uploadIdInput', 'isInDemoMode', 'slicerFilters', 'periodSelection']) {
      expect(restore).toContain(`${field}.value =`);
    }
  });

  it('接口返回失败和请求抛错两条路都退回', () => {
    const elseBranch = body.slice(body.indexOf('} else {'), body.indexOf('} catch (err) {'));
    const catchBranch = body.slice(body.indexOf('} catch (err) {'), body.indexOf('} finally {'));
    expect(elseBranch).toContain('restoreLastApplied({ preserveSource: true })');
    expect(catchBranch).toContain('restoreLastApplied({ preserveSource: true })');
  });
});

describe('findingSections (分析结论与建议的规则部分)', () => {
  it('按 做得好的 / 需要关注 / 建议 分组, 空组不出现', () => {
    const s = findingSections({ good: ['Q4 达成 110.0%'], attention: [], suggestions: ['Q1 缺口 2,400.00：先复盘'] });
    expect(s.map(x => [x.title, x.items])).toEqual([
      ['做得好的', ['Q4 达成 110.0%']],
      ['建议', ['Q1 缺口 2,400.00：先复盘']],
    ]);
  });

  it('后端说不出结论 (比率表) 时为空', () => {
    expect(findingSections(null)).toEqual([]);
    expect(findingSections(undefined)).toEqual([]);
  });
});

function expectSnapshotMetadata(src: string, start: number, call: string) {
  const handler = src.slice(src.lastIndexOf('async function handleExport', start), start);
  expect(handler.split('await ')[0]).toContain('const snapshot = captureExportSnapshot(dashboardResponse.value)');
  const snapshot = src.split('function captureExportSnapshot(')[1].split('\n}')[0];
  expect(snapshot).toContain('charts: response.charts');
  const metadata = snapshot.split('metadata: {')[1];
  expect(metadata).toContain('headline: response.headline ?? null');
  expect(metadata).toContain('findings: response.findings ?? null');
  expect(call).toContain('...snapshot.metadata');
  expect(call).not.toMatch(/headline:|findings:|dashboardResponse\.value/);
}

describe('Excel 导出带上页首结论与规则结论 (源码断言)', () => {
  it('exportExcel 请求里传了这次看板的 headline 和 findings', () => {
    // 导出报告原来只有 KPI / 明细 / AI 分析, 页面上的结论带不出去
    const src = readFileSync(resolve(__dirname, '../FinancialDashboardPBI.vue'), 'utf8');
    const start = src.indexOf('await exportExcel({');
    const call = src.slice(start, src.indexOf('});', start));
    expectSnapshotMetadata(src, start, call);
    expect(src.slice(src.lastIndexOf('async function handleExportExcel', start), start))
      .toContain('const charts = snapshot.charts.map');
  });
});

describe('PPT/PDF 导出带上页面上的规则结论', () => {
  it.each(['exportPPT', 'exportPDF'])('%s 传递当前 headline 和 findings', name => {
    const src = readFileSync(resolve(__dirname, '../FinancialDashboardPBI.vue'), 'utf8');
    const start = src.indexOf(`await ${name}({`);
    const call = src.slice(start, src.indexOf('});', start));
    expectSnapshotMetadata(src, start, call);
    expect(src.slice(src.lastIndexOf('async function handleExport', start), start))
      .toContain('const chartImages = collectChartImages(snapshot)');
    expect(call).toContain('chart_images: chartImages');
    expect(call).toContain('upload_id: snapshot.uploadId');
  });

  it('binds PDF and chart insight to the upload applied on success only', () => {
    const src = readFileSync(resolve(__dirname, '../FinancialDashboardPBI.vue'), 'utf8');
    const pdf = src.split('await exportPDF({')[1].split('});')[0];
    const chart = src.split('function buildFinanceChartWithMeta(')[1].split('\n}')[0];
    const generate = src.split('async function generate(')[1].split('\n}')[0];
    const snapshot = src.split('function captureExportSnapshot(')[1].split('\n}')[0];
    expect(snapshot).toContain('uploadId: uploadId.value ?? undefined');
    expect(pdf).toContain('upload_id: snapshot.uploadId');
    expect(chart).toContain('uploadId: uploadId.value ?? undefined');
    expect(generate).toContain('uploadId.value ?? (uploadIdInput.value ? parseInt(');
    expect(generate).toMatch(/if \(resp\.success\) \{(?:\s*\/\/[^\n]*)*\s*uploadId\.value = useDemo \? null : id;/);
    expect(generate.match(/uploadId\.value\s*=/g)).toHaveLength(1);
    expect(generate).toContain('restoreLastApplied({ preserveSource: true });');
  });

  it('clears the prior snapshot before switching source', () => {
    const src = readFileSync(resolve(__dirname, '../FinancialDashboardPBI.vue'), 'utf8');
    expect(src).toContain('dashboardResponse.value = null;');
    expect(src).toContain('analysisByType.value = {};');
    expect(src).toContain('if (!options.preserveSource)');
  });
});

describe('看板列出了业务单元分析 (源码断言)', () => {
  it('chartTypes 里有 business_unit_analysis', () => {
    const src = readFileSync(resolve(__dirname, '../FinancialDashboardPBI.vue'), 'utf8');
    expect(src).toMatch(/key: 'business_unit_analysis', label: '业务单元分析'/);
  });

  it('结论页先显示规则结论, 再显示 AI 补充', () => {
    const src = readFileSync(resolve(__dirname, '../FinancialDashboardPBI.vue'), 'utf8');
    const tab = src.slice(src.indexOf("<template v-if=\"activeTab === 'conclusions'\">"));
    expect(tab.indexOf('data-testid="findings"')).toBeGreaterThan(0);
    expect(tab.indexOf('data-testid="findings"')).toBeLessThan(tab.indexOf('renderAiMarkdown(conclusionsText)'));
  });
});
