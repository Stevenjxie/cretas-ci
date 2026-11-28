export interface ProfitTrendPoint {
  period: string;
  revenue?: number | null;
  cost?: number | null;
  grossProfit?: number | null;
}

export interface ProfitAnalysisSummary {
  amountsHidden?: boolean;
  metrics?: Array<{ metricCode: string; value: number | null }>;
  trendChart?: { data?: ProfitTrendPoint[] };
}

export function summarizeProfitAnalysis(response?: ProfitAnalysisSummary) {
  const points = response?.amountsHidden ? [] : response?.trendChart?.data ?? [];
  const costMissing = points.some(point => point.revenue != null && point.cost == null);
  const revenueMissingPeriods = points.filter(point => point.revenue == null && point.cost != null)
    .map(point => point.period);
  const matched = points.filter(point => point.revenue != null && point.cost != null);
  const sum = (rows: ProfitTrendPoint[], field: 'revenue' | 'cost') =>
    rows.reduce((total, point) => total + Number(point[field]), 0);
  const totalRevenue = costMissing ? sum(points.filter(point => point.revenue != null), 'revenue')
    : matched.length ? sum(matched, 'revenue') : undefined;
  const totalCost = !costMissing && matched.length ? sum(matched, 'cost') : undefined;
  const metric = (code: string) =>
    response?.metrics?.find(item => item.metricCode === code)?.value;
  const totalsKnown = totalRevenue != null && totalCost != null;
  const profit = totalsKnown ? metric('GROSS_PROFIT') : null;
  const margin = totalsKnown ? metric('GROSS_MARGIN') : null;
  return {
    totalRevenue, totalCost, grossProfit: profit == null ? undefined : Number(profit),
    profitMargin: margin == null ? null : Number(margin), costMissing, revenueMissingPeriods,
  };
}
