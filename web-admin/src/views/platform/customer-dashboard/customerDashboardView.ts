import type {
  CustomerDashboardChart,
  CustomerDashboardKpi,
  CustomerDashboardPayload,
  CustomerDashboardRanking,
  CustomerDashboardSection,
} from '@/api/platformCustomerDashboard';
import { localeNumber } from '@/i18n/format';

/** 本页展示的分区。采购分区不在其中：平台看客户驾驶舱不显示采购金额。 */
export const SECTION_KEYS = ['sales', 'finance', 'inventory', 'production', 'quality'] as const;
export type SectionKey = typeof SECTION_KEYS[number];

export interface ChartView {
  key: string;
  title: string;
  kind: 'pie' | 'bar' | 'line';
  /** 横轴（或饼图扇区）名称，与 rows 一一对应。 */
  labels: string[];
  /** 每个系列一列；单系列图只有一列。null = 后端没有给这个数（按权限不显示），不当 0。 */
  series: Array<{ name: string; values: Array<number | null> }>;
}

export interface RankingView {
  key: string;
  rows: Array<{ rank: number; name: string; value: number | null }>;
}

export interface KpiView {
  key: string;
  title: string;
  value: string | null;
  unit: string;
}

export interface SectionView {
  key: SectionKey;
  kpis: KpiView[];
  charts: ChartView[];
  rankings: RankingView[];
}

export interface CustomerDashboardView {
  sections: SectionView[];
  /** 统一驾驶舱顶层的部门 / 区域排行。 */
  rankings: RankingView[];
}

function numberOrNull(value: unknown): number | null {
  return typeof value === 'number' && Number.isFinite(value) ? value : null;
}

/** 完整数字加千分位，最多两位小数；不折成「万 / 亿」，页面要能逐位核对金额。 */
export function formatExact(value: number | null | undefined): string | null {
  if (value == null || !Number.isFinite(value)) return null;
  return localeNumber(value, { maximumFractionDigits: 2 });
}

function chartKind(type: string | null | undefined): ChartView['kind'] {
  const name = (type || '').toLowerCase();
  if (name === 'pie' || name === 'doughnut') return 'pie';
  return name === 'bar' || name === 'stacked_bar' ? 'bar' : 'line';
}

/**
 * 后端图表（行 + 轴字段）转成可画、可列表的形状。
 * 系列列怎么定：有 seriesField，或者行里根本没有 yAxisField 这个键（部门趋势的行键就是部门名）⇒
 * 横轴以外、出现过数字或 null 的键各成一列；否则只有 yAxisField 一列。
 */
export function toChartView(key: string, chart: CustomerDashboardChart | null | undefined): ChartView | null {
  const rows = chart?.data;
  if (!chart || !Array.isArray(rows) || rows.length === 0) return null;
  const xField = chart.xAxisField || 'name';
  const yField = chart.yAxisField || 'value';
  const hasYField = rows.some((row) => Object.prototype.hasOwnProperty.call(row, yField));
  let seriesNames: string[];
  if (chart.seriesField || !hasYField) {
    const names = new Set<string>();
    for (const row of rows) {
      for (const [name, cell] of Object.entries(row)) {
        if (name !== xField && (cell === null || typeof cell === 'number')) names.add(name);
      }
    }
    seriesNames = [...names];
  } else {
    seriesNames = [yField];
  }
  if (seriesNames.length === 0) return null;
  const title = chart.title || key;
  return {
    key,
    title,
    kind: chartKind(chart.chartType),
    labels: rows.map((row) => String(row[xField] ?? '')),
    series: seriesNames.map((name) => ({
      name: seriesNames.length === 1 && name === yField ? title : name,
      values: rows.map((row) => numberOrNull(row[name])),
    })),
  };
}

function toRankingView(key: string, rows: CustomerDashboardRanking[] | null | undefined): RankingView | null {
  if (!Array.isArray(rows) || rows.length === 0) return null;
  return {
    key,
    rows: rows.map((row, index) => ({
      rank: typeof row.rank === 'number' ? row.rank : index + 1,
      name: String(row.name ?? ''),
      value: numberOrNull(row.value),
    })),
  };
}

function toKpiView(card: CustomerDashboardKpi, index: number): KpiView {
  const text = typeof card.value === 'string' && card.value.trim() ? card.value : formatExact(card.rawValue);
  return {
    key: card.key || `kpi-${index}`,
    title: card.title || card.key || '',
    value: text,
    unit: card.unit || '',
  };
}

function toSectionView(key: SectionKey, section: CustomerDashboardSection | null | undefined): SectionView | null {
  if (!section) return null;
  const kpis = (section.kpiCards || []).filter(Boolean).map(toKpiView);
  const charts = Object.entries(section.charts || {})
    .map(([chartKey, chart]) => toChartView(chartKey, chart))
    .filter((chart): chart is ChartView => chart !== null);
  const rankings = Object.entries(section.rankings || {})
    .map(([rankingKey, rows]) => toRankingView(rankingKey, rows))
    .filter((ranking): ranking is RankingView => ranking !== null);
  if (kpis.length === 0 && charts.length === 0 && rankings.length === 0) return null;
  return { key, kpis, charts, rankings };
}

export function buildCustomerDashboardView(payload: CustomerDashboardPayload): CustomerDashboardView {
  const sections = SECTION_KEYS
    .map((key) => toSectionView(key, payload[key]))
    .filter((section): section is SectionView => section !== null);
  const rankings = [
    toRankingView('department', payload.departmentRanking),
    toRankingView('region', payload.regionRanking),
  ].filter((ranking): ranking is RankingView => ranking !== null);
  return { sections, rankings };
}
