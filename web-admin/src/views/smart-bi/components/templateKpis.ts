import { useT } from '@/i18n-pilot/useT';

/**
 * Which kpiValues entries a TemplateCard shows in its 4 KPI slots.
 *
 * Templates put context fields next to the KPIs (monthly_trend emits
 * `unit: "元"` and `aggregation: "sum"`). They are not KPIs, but Postgres
 * jsonb stores keys shortest-first, so they sorted to the front and took two
 * of the four slots as raw English ("unit / 元 / aggregation / sum" on the
 * F006 经营驾驶舱, 2026-10-12). They describe the values; never show them as one.
 */
export const KPI_META_KEYS: ReadonlySet<string> = new Set(['unit', 'aggregation']);

export const KPI_SLOT_COUNT = 4;

export function visibleKpiEntries(
  kv: Record<string, unknown> | null | undefined,
  hideKey: (key: string) => boolean = () => false,
): Array<[string, unknown]> {
  if (!kv || typeof kv !== 'object') return [];
  return Object.entries(kv)
    .filter(([key]) => !KPI_META_KEYS.has(key) && !hideKey(key))
    .slice(0, KPI_SLOT_COUNT);
}

export const KPI_LABEL_MAP: Readonly<Record<string, string>> = {
  total: 'smartbi.template.kpi.total',
  totalRevenue: 'smartbi.template.kpi.totalRevenue',
  totalTracked: 'smartbi.template.kpi.totalTracked',
  totalOrders: 'smartbi.template.kpi.totalOrders',
  totalItemCount: 'smartbi.template.kpi.totalItemCount',
  grandTotal: 'smartbi.template.kpi.grandTotal',
  grandRevenue: 'smartbi.template.kpi.grandRevenue',
  grandOrders: 'smartbi.template.kpi.grandOrders',
  grandAmount: 'smartbi.template.kpi.grandAmount',
  revenue: 'smartbi.template.kpi.revenue',
  orders: 'smartbi.template.kpi.orders',
  orderCount: 'smartbi.template.kpi.orderCount',
  billCount: 'smartbi.template.kpi.billCount',
  avgBillValue: 'smartbi.template.kpi.avgBillValue',
  avgOrder: 'smartbi.template.kpi.avgOrder',
  storeCount: 'smartbi.template.kpi.storeCount',
  dayCount: 'smartbi.template.kpi.dayCount',
  periodCount: 'smartbi.template.kpi.periodCount',
  monthCount: 'smartbi.template.kpi.monthCount',
  latestMonth: 'smartbi.template.kpi.latestMonth',
  latestRevenue: 'smartbi.template.kpi.latestRevenue',
  peakValue: 'smartbi.template.kpi.peakValue',
  peakPeriod: 'smartbi.template.kpi.peakPeriod',
  peakMonth: 'smartbi.template.kpi.peakMonth',
  peakArea: 'smartbi.template.kpi.peakArea',
  peakSlot: 'smartbi.template.kpi.peakSlot',
  peakRevenue: 'smartbi.template.kpi.peakRevenue',
  worstMonth: 'smartbi.template.kpi.worstMonth',
  troughMonth: 'smartbi.template.kpi.troughMonth',
  max: 'smartbi.template.kpi.max',
  min: 'smartbi.template.kpi.min',
  mean: 'smartbi.template.kpi.mean',
  std: 'smartbi.template.kpi.std',
  median: 'smartbi.template.kpi.median',
  avg: 'smartbi.template.kpi.avg',
  deltaPct: 'smartbi.template.kpi.deltaPct',
  dodDeltaPct: 'smartbi.template.kpi.dodDeltaPct',
  yoyDeltaPct: 'smartbi.template.kpi.yoyDeltaPct',
  sharePct: 'smartbi.template.kpi.sharePct',
  netSharePct: 'smartbi.template.kpi.netSharePct',
  anomalyCount: 'smartbi.template.kpi.anomalyCount',
  weekdayAvgOrder: 'smartbi.template.kpi.weekdayAvgOrder',
  weekendAvgOrder: 'smartbi.template.kpi.weekendAvgOrder',
  weekendOrderShare: 'smartbi.template.kpi.weekendOrderShare',
  dimCount: 'smartbi.template.kpi.dimCount',
  topLabel: 'smartbi.template.kpi.topLabel',
  topValue: 'smartbi.template.kpi.topValue',
  topSharePct: 'smartbi.template.kpi.topSharePct',
  topCategory: 'smartbi.template.kpi.topCategory',
  categoryCount: 'smartbi.template.kpi.categoryCount',
  topCategoryShare: 'smartbi.template.kpi.topCategoryShare',
  netRevenue: 'smartbi.template.kpi.netRevenue',
  grossRevenue: 'smartbi.template.kpi.grossRevenue',
  hasCostData: 'smartbi.template.kpi.hasCostData',
  topSlot: 'smartbi.template.kpi.topSlot',
  topChannel: 'smartbi.template.kpi.topChannel',
  topPlatform: 'smartbi.template.kpi.topPlatform',
  topPlatformAmount: 'smartbi.template.kpi.topPlatformAmount',
  platformCount: 'smartbi.template.kpi.platformCount',
  cardTotal: 'smartbi.template.kpi.cardTotal',
  cardOrders: 'smartbi.template.kpi.cardOrders',
  topDishName: 'smartbi.template.kpi.topDishName',
  topDishQty: 'smartbi.template.kpi.topDishQty',
  topDishRevenue: 'smartbi.template.kpi.topDishRevenue',
  distinctDishes: 'smartbi.template.kpi.distinctDishes',
  bottomDish: 'smartbi.template.kpi.bottomDish',
  bottomQty: 'smartbi.template.kpi.bottomQty',
  nearZeroCount: 'smartbi.template.kpi.nearZeroCount',
  comboOrders: 'smartbi.template.kpi.comboOrders',
  topComboName: 'smartbi.template.kpi.topComboName',
  usageRatePct: 'smartbi.template.kpi.usageRatePct',
  topProduct: 'smartbi.template.kpi.topProduct',
  topProductRevenue: 'smartbi.template.kpi.topProductRevenue',
  troughValue: 'smartbi.template.kpi.troughValue',
  troughPeriod: 'smartbi.template.kpi.troughPeriod',
  avgValue: 'smartbi.template.kpi.avgValue',
  outlierCount: 'smartbi.template.kpi.outlierCount',
  topDim: 'smartbi.template.kpi.topDim',
  totalLabels: 'smartbi.template.kpi.totalLabels',
  labelsFor80Pct: 'smartbi.template.kpi.labelsFor80Pct',
  labelsFor80PctShare: 'smartbi.template.kpi.labelsFor80PctShare',
  labelsFor80pct: 'smartbi.template.kpi.labelsFor80pct',
  labelsFor80pctShare: 'smartbi.template.kpi.labelsFor80pctShare',
  avgDefectRatePct: 'smartbi.template.kpi.avgDefectRatePct',
  topDefectCount: 'smartbi.template.kpi.topDefectCount',
  topDefectRatePct: 'smartbi.template.kpi.topDefectRatePct',
  freq: 'smartbi.template.kpi.freq',
};

const { t } = useT();

function snakeToCamel(key: string): string {
  return key.replace(/_([a-z0-9])/g, (_, c: string) => c.toUpperCase());
}

export function localizeKpiKey(key: string): string {
  const labelKey = KPI_LABEL_MAP[key] || KPI_LABEL_MAP[snakeToCamel(key)];
  return labelKey ? t(labelKey) : key;
}
