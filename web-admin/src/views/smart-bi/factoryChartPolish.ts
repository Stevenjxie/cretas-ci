/**
 * Readability polish for factory chart cards, applied only at render time.
 * Category data and series data are never reordered or renamed, so tooltips
 * and click-through to the source rows keep working.
 */
import { i18n } from '@/i18n';
import { localeNumber } from '@/i18n/format';

type ChartOption = Record<string, unknown>;

function record(value: unknown): ChartOption | undefined {
  return value && typeof value === 'object' && !Array.isArray(value) ? value as ChartOption : undefined;
}

/** Product names often read "English name (中文名 4kg)"; show the Chinese part only. */
export function shortProductLabel(label: string): string {
  const matches = [...label.matchAll(/[（(]([^（()）]*[一-鿿][^（()）]*)[）)]/gu)];
  const last = matches.at(-1)?.[1]?.trim();
  return last || label;
}

/** 横向条形图最多逐个画出的产品数, 其余合并成一根「其他 N 个产品」。 */
export const BAR_TOP_N = 10;
/** 「其他」那根条的数据项标记: 点它没有对应的单条来源明细, 画布据此不带点位打开整图明细。 */
export const OTHER_BAR_FLAG = 'factoryOther';

/** 千分位、最多 2 位小数 (去掉 3322.2200000000007 这类浮点尾巴)。 */
export function formatBarValue(value: unknown): string {
  const n = typeof value === 'number' ? value : Number(value);
  return Number.isFinite(n) ? localeNumber(n, { maximumFractionDigits: 2 }) : '';
}
const round2 = (n: number) => Math.round(n * 100) / 100;

function pointValue(item: unknown): number | null {
  const raw = item && typeof item === 'object' ? (item as { value?: unknown }).value : item;
  return typeof raw === 'number' && Number.isFinite(raw) ? raw : null;
}

/**
 * 产品很多时 (31 个产品全挤在一起, 标签重叠): 取数值最大的 BAR_TOP_N 个, 其余合计成「其他 N 个产品」。
 * 只对可相加的数量图合并; 比率/百分比 (不良率排名等) 把几个产品的值相加没有意义, 原样返回 null。
 */
function topNWithOthers(
  categories: unknown[], seriesItem: ChartOption, xAxis: ChartOption | undefined,
): { categories: string[]; data: unknown[] } | null {
  const data = Array.isArray(seriesItem.data) ? seriesItem.data : null;
  if (!data || data.length !== categories.length || categories.length <= BAR_TOP_N + 1) return null;
  if (/[%％]|率/.test(`${String(seriesItem.name ?? '')}${String(xAxis?.name ?? '')}`)) return null;
  const values = data.map(pointValue);
  if (values.some((v, i) => v === null && data[i] != null)) return null;
  const order = values.map((v, i) => ({ v: v ?? -Infinity, i })).sort((a, b) => b.v - a.v || a.i - b.i);
  const top = order.slice(0, BAR_TOP_N);
  const rest = order.slice(BAR_TOP_N);
  const restSum = rest.reduce((sum, { v }) => sum + (Number.isFinite(v) ? v : 0), 0);
  return {
    categories: [
      ...top.map(({ i }) => String(categories[i])),
      i18n.global.t('common.factoryChart.otherProducts', { count: rest.length }),
    ],
    data: [
      ...top.map(({ i }) => {
        const item = data[i];
        const value = values[i];
        if (value === null) return item;
        return item && typeof item === 'object' ? { ...(item as ChartOption), value: round2(value) } : round2(value);
      }),
      { value: round2(restSum), [OTHER_BAR_FLAG]: true, itemStyle: { color: '#c0c4cc' } },
    ],
  };
}

/** The label column of a horizontal bar chart may use at most this share of the chart width. */
export const MAX_LABEL_WIDTH_SHARE = 0.35;

export function polishFactoryChartOption(option: ChartOption, width: number): ChartOption {
  const series = Array.isArray(option.series) ? option.series.map(item => record(item) ?? {}) : null;
  if (!series) return option;
  const polished: ChartOption = { ...option };
  polished.series = series.map(item => item.type === 'line'
    // No smoothing and no joining across missing periods: a weekend gap must not look like a slope.
    ? { ...item, smooth: false, connectNulls: false } : item);

  const yAxis = record(option.yAxis);
  const xAxis = record(option.xAxis);
  const horizontalBars = yAxis?.type === 'category' && xAxis?.type === 'value'
    && Array.isArray(yAxis.data) && series.length > 0 && series.every(item => item.type === 'bar');
  if (!horizontalBars || !yAxis) return polished;

  const merged = series.length === 1 ? topNWithOthers(yAxis.data as unknown[], series[0], xAxis) : null;
  const labelWidth = Math.max(48, Math.floor((width || 400) * MAX_LABEL_WIDTH_SHARE) - 8);
  polished.yAxis = {
    ...yAxis,
    ...(merged && { data: merged.categories }),
    inverse: true,
    axisLabel: {
      ...record(yAxis.axisLabel),
      interval: 0, hideOverlap: false, width: labelWidth, overflow: 'truncate', ellipsis: '…',
      formatter: (value: string) => shortProductLabel(String(value)),
    },
  };
  polished.series = (polished.series as ChartOption[]).map(item => ({
    ...item,
    ...(merged && { data: merged.data }),
    label: {
      ...record(item.label), show: true, position: 'right',
      formatter: (params: { value?: unknown }) => formatBarValue(params.value),
    },
  }));
  // 数值轴刻度和悬浮提示同一套格式: 千分位, 最多 2 位小数。
  polished.xAxis = { ...xAxis, axisLabel: { ...record(xAxis?.axisLabel), formatter: formatBarValue } };
  polished.tooltip = { ...record(option.tooltip), valueFormatter: formatBarValue };
  const grid = record(option.grid);
  polished.grid = { ...grid, left: 8, right: 56, containLabel: true };
  return polished;
}
