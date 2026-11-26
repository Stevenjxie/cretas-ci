/**
 * Readability polish for factory chart cards, applied only at render time.
 * Category data and series data are never reordered or renamed, so tooltips
 * and click-through to the source rows keep working.
 */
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

  const labelWidth = Math.max(48, Math.floor((width || 400) * MAX_LABEL_WIDTH_SHARE) - 8);
  polished.yAxis = {
    ...yAxis,
    inverse: true,
    axisLabel: {
      ...record(yAxis.axisLabel),
      interval: 0, hideOverlap: false, width: labelWidth, overflow: 'truncate', ellipsis: '…',
      formatter: (value: string) => shortProductLabel(String(value)),
    },
  };
  polished.series = (polished.series as ChartOption[]).map(item => ({
    ...item,
    label: { ...record(item.label), show: true, position: 'right' },
  }));
  const grid = record(option.grid);
  polished.grid = { ...grid, left: 8, right: 56, containLabel: true };
  return polished;
}
