import type { FactoryChartDetailFilter, FactoryChartDetailsData, FactoryChartDetailsResponse } from '@/api/smartbi/factory-charts';

export const FACTORY_DETAIL_PAGE_SIZE = 50;
export function detailRequestKey(contextId: string, page: number, filters: readonly FactoryChartDetailFilter[] = [], point?: unknown): string {
  return JSON.stringify({ contextId, page, filters, point });
}
// Internal keys are not meaningful to the factory user; the export/back-end contract keeps them.
export const HIDDEN_DETAIL_COLUMNS: readonly string[] = ['来源主键', '产品ID'];
const isHiddenColumn = (name: string) => HIDDEN_DETAIL_COLUMNS.includes(name);
function columnWidth(column: string): number {
  const base = Math.max(120, Math.min(260, column.length * 16 + 32));
  // Dates, batch numbers and product names must not be cut to "2026-10-…".
  if (/日期|时间/.test(column)) return Math.max(base, 150);
  if (/批次/.test(column)) return Math.max(base, 200);
  if (/产品|名称|物料/.test(column)) return Math.max(base, 220);
  return base;
}
export function detailColumns(data: FactoryChartDetailsData | null): Array<{ key: string; dataKey: string; title: string; width: number }> {
  return (data?.columns ?? []).filter((column) => !isHiddenColumn(column))
    .map((column) => ({ key: column, dataKey: column, title: column, width: columnWidth(column) }));
}
export function visibleDetailFilters<T extends { field: string; label: string }>(filters: readonly T[]): T[] {
  return filters.filter((filter) => !isHiddenColumn(filter.field));
}
export function detailFilterPlaceholder(filter: { label: string; kind: string }): string {
  return filter.kind === 'date' ? `输入${filter.label}，如 2026-10-31` : `输入${filter.label}关键词`;
}
export function appendDetailPage(current: readonly Record<string, unknown>[], response: FactoryChartDetailsResponse): Record<string, unknown>[] {
  if (!response.success || !response.data) return [...current];
  return [...current, ...response.data.rows];
}
