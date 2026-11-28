import type { AnalysisChartContext } from '@/views/smart-bi/components/analysis/analysisBullets';
import { summarizeRows } from '@/views/smart-bi/components/analysis/pageAiChat';
import type { ChartWithMeta } from './components/chartInsight';
import { i18n } from '@/i18n';

export interface DashboardAiKpi {
  totalRevenue: number | null;
  revenueLabel?: string;
  totalProfit: number | null;
  profitLabel?: string;
  profitUnit?: string;
  orderCount: number | null;
  orderLabel?: string;
  customerCount: number | null;
  customerLabel?: string;
  customerUnit?: string;
}

export interface DashboardAiInput {
  loading: boolean;
  /** 页面错误文字 (hasError 时)。 */
  error: string;
  loaded: boolean;
  /** 与页面同一判定: 无价格权限或后端去掉了金额 → 金额卡 / 排行 / 趋势 / 占比都不交。 */
  amountsHidden: boolean;
  period: { startDate?: string; endDate?: string; fallbackLabel?: string } | null;
  kpi: DashboardAiKpi;
  departmentRanking: ReadonlyArray<{ name: string; sales: number }>;
  regionRanking: ReadonlyArray<{ name: string; value: number }>;
  trend: { title: string; chart: ChartWithMeta | null };
  category: { title: string; chart: ChartWithMeta | null };
  blacklake: {
    error: string;
    data: {
      sourceLabel: string;
      latestReportDate: string | null;
      weekStart: string;
      weekEnd: string;
      stale: boolean;
      latestOutput: ReadonlyArray<{ unit: string; quantity: number | string }>;
      weekOutput: ReadonlyArray<{ unit: string; quantity: number | string }>;
    } | null;
  };
  money: (v: number) => string;
  count: (v: number) => string;
}

function seriesPoints(chart: ChartWithMeta | null): Array<{ label: string; value: number }> {
  const cfg = chart?.config;
  if (!cfg) return [];
  const xAxis = Array.isArray(cfg.xAxis) ? cfg.xAxis[0] : cfg.xAxis;
  const labels = xAxis?.data ?? [];
  const data = cfg.series?.[0]?.data ?? [];
  const points: Array<{ label: string; value: number }> = [];
  data.forEach((d, i) => {
    const obj = d !== null && typeof d === 'object' ? d as { name?: unknown; value?: unknown } : null;
    const value = obj ? obj.value : d;
    if (typeof value !== 'number' || !Number.isFinite(value)) return;
    points.push({ label: obj?.name != null ? String(obj.name) : (labels[i] ?? i18n.global.t('common.pageAiCtx.itemN', { n: i + 1 })), value });
  });
  return points;
}

const outputText = (list: ReadonlyArray<{ unit: string; quantity: number | string }>) =>
  (list.length ? list.map((o) => `${o.quantity} ${o.unit}`).join('、') : '无报工');

/** 经营驾驶舱「问 AI」上下文 (紧凑): KPI / 排行 / 趋势 / 占比 / 黑湖生产概况。 */
export function buildDashboardAiContexts(input: DashboardAiInput): AnalysisChartContext[] {
  const contexts: AnalysisChartContext[] = [];
  const p = input.period;
  const dataScope = p?.startDate && p.endDate
    ? `${p.startDate} 至 ${p.endDate}${p.fallbackLabel ? `（本月无数据，已自动切到${p.fallbackLabel}）` : ''}`
    : (p?.fallbackLabel ?? '');

  const bl = input.blacklake;
  if (bl.data) {
    contexts.push({
      key: 'blacklake-production',
      title: i18n.global.t('common.pageAiCtx.sourceProductionOverview', { source: bl.data.sourceLabel }),
      dataSummary: `最近报工日 ${bl.data.latestReportDate ?? '未知'} 产出 ${outputText(bl.data.latestOutput)}；本周 ${outputText(bl.data.weekOutput)}${bl.data.stale ? '；外部数据可能过期' : ''}`,
      dataScope: `${bl.data.weekStart} 至 ${bl.data.weekEnd}`,
    });
  } else if (bl.error) {
    contexts.push({ key: 'blacklake-production', title: i18n.global.t('common.pageAiCtx.blacklakeOverview'), dataSummary: `读取失败：${bl.error}`, unavailableMetrics: ['外部生产数据'] });
  }

  if (input.error) {
    contexts.push({ key: 'kpi', title: i18n.global.t('common.pageAiCtx.coreKpis'), dataSummary: `读取失败：${input.error}`, dataScope, unavailableMetrics: [i18n.global.t('common.pageAiCtx.coreKpis')] });
    return contexts;
  }
  if (!input.loaded) {
    contexts.push({ key: 'kpi', title: i18n.global.t('common.pageAiCtx.coreKpis'), dataSummary: '尚未加载', dataScope, unavailableMetrics: [i18n.global.t('common.pageAiCtx.coreKpis')] });
    return contexts;
  }

  const k = input.kpi;
  const parts: string[] = [];
  const unavailableMetrics: string[] = [];
  const slot = (label: string, value: number | null, text: (v: number) => string) => {
    if (value == null) unavailableMetrics.push(label);
    else parts.push(`${label} ${text(value)}`);
  };
  if (!input.amountsHidden) {
    slot(k.revenueLabel || '本月销售额', k.totalRevenue, input.money);
    slot(k.profitLabel || '本月利润', k.totalProfit, (v) => (k.profitUnit === '%' ? `${v.toFixed(1)}%` : input.money(v)));
  }
  // 标签缺省与页面模板同一兜底 (`kpiData.xxxLabel || '...'`)
  slot(k.orderLabel || '订单数量', k.orderCount, input.count);
  slot(k.customerLabel || '活跃客户', k.customerCount, (v) => (k.customerUnit === '%' ? `${v >= 0 ? '+' : ''}${v.toFixed(1)}%` : input.count(v)));
  contexts.push({
    key: 'kpi',
    title: i18n.global.t('common.pageAiCtx.coreKpis'),
    dataSummary: (parts.join('；') || '没有可显示的指标') + (input.amountsHidden ? '（无价格查看权限，金额不显示）' : ''),
    dataScope,
    unavailableMetrics,
  });
  if (input.amountsHidden) return contexts;

  if (input.departmentRanking.length) {
    contexts.push({
      key: 'department-ranking',
      title: i18n.global.t('common.pageAiCtx.deptRanking'),
      dataSummary: summarizeRows(input.departmentRanking, (d) => `${d.name} ${input.money(d.sales)}`, 8),
      dataScope,
    });
  }
  if (input.regionRanking.length) {
    contexts.push({
      key: 'region-sales',
      title: i18n.global.t('common.pageAiCtx.regionSales'),
      dataSummary: summarizeRows(input.regionRanking, (r) => `${r.name} ${input.money(r.value)}`, 8),
      dataScope,
    });
  }
  const trend = seriesPoints(input.trend.chart);
  if (trend.length) {
    contexts.push({
      key: 'sales-trend',
      title: input.trend.title,
      dataSummary: summarizeRows(trend, (pt) => `${pt.label} ${input.money(pt.value)}`, 12),
      dataScope,
    });
  }
  const share = seriesPoints(input.category.chart);
  if (share.length) {
    const total = share.reduce((sum, pt) => sum + pt.value, 0);
    contexts.push({
      key: 'category-share',
      title: input.category.title,
      dataSummary: summarizeRows([...share].sort((a, b) => b.value - a.value),
        (pt) => `${pt.label} ${input.money(pt.value)}（${total > 0 ? ((pt.value / total) * 100).toFixed(1) : '—'}%）`, 8),
      dataScope,
    });
  }
  return contexts;
}
