/**
 * 图表下钻 (B529, Steve 11-28)：点图上一个点 → 记下焦点（日期 / 分类）。
 *   · 「核对数据」表只列焦点那一项；没点时跟随 dataZoom 可见范围，不再列全部日期。
 *   · 明细抽屉列该点背后的原始行，并能让 AI 只解读这一个点。
 *   · 「问 AI」带上焦点：页面上层 provide(askAiKey)，图表和成本明细按需 inject；
 *     没有上层（页面被嵌在别处）时不显示 AI 按钮，不另做对话界面。
 */
import type { InjectionKey } from 'vue';
import type { FactoryAnalysisPointFocus } from '@/api/smartbi/factory-analysis';
import type { AnalysisChartContext } from './components/analysis/analysisBullets';

export interface DrillTable {
  columns: string[];
  rows: string[][];
}

export interface ChartPoint {
  /** Display label (may carry tags such as 含冲销). */
  label: string;
  value: number;
  /** Grouping key the point was built from (date / code); drill-down matches on it. */
  key?: string;
}

export interface ChartFocus {
  chartKey: string;
  chartTitle: string;
  unit: string;
  label: string;
  value: number;
  /** Short text of the underlying rows (first rows only) handed to the AI with the question. */
  evidence: string;
}

export interface AskAiRequest {
  question: string;
  focus?: ChartFocus;
  pointFocus?: FactoryAnalysisPointFocus;
}

export const askAiKey: InjectionKey<(request: AskAiRequest) => void> = Symbol('askAi');

/** Index range [start, end] of the visible points, or null when everything is visible. */
export type ZoomRange = [number, number] | null;

export function verifyPoints<P extends ChartPoint>(points: readonly P[], focusLabel: string | null, zoom: ZoomRange): P[] {
  if (focusLabel !== null) {
    const point = points.find(item => item.label === focusLabel);
    if (point) return [point];
  }
  if (!zoom) return [...points];
  const [start, end] = zoom;
  return points.slice(Math.max(0, start), Math.min(points.length - 1, end) + 1);
}

/** ECharts datazoom event / option → visible index range. */
export function zoomRange(
  event: { startValue?: number; endValue?: number; start?: number; end?: number; batch?: Array<Record<string, number>> },
  length: number,
): ZoomRange {
  const source = event.batch?.[0] ?? event;
  if (!length) return null;
  if (typeof source.startValue === 'number' && typeof source.endValue === 'number') {
    return [Math.round(source.startValue), Math.round(source.endValue)];
  }
  if (typeof source.start === 'number' && typeof source.end === 'number') {
    const last = length - 1;
    return [Math.round(last * source.start / 100), Math.round(last * source.end / 100)];
  }
  return null;
}

export function drillEvidence(table: DrillTable | null, limit = 8): string {
  if (!table?.rows.length) return '';
  return table.rows.slice(0, limit).map(row => table.columns.map((column, i) => `${column}=${row[i] ?? ''}`).join('，')).join('；');
}

/** The AI context for the focused point (same shape #2374's page registry consumes). */
export function focusContext(focus: ChartFocus): AnalysisChartContext {
  return {
    key: `focus:${focus.chartKey}:${focus.label}`,
    title: `${focus.chartTitle} · ${focus.label}`,
    dataSummary: `${focus.label}: ${focus.value} ${focus.unit}${focus.evidence ? `；${focus.evidence}` : ''}`,
    dataScope: focus.label,
  };
}
