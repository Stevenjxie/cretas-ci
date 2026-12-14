/**
 * B150 选 A (BI-PRICE-R3-1209): 上传表分析页的金额按价格权限不显示。
 *
 * 后端两个出口带标记:
 *  - Java GET /smart-bi/uploads/{id}/data → maskedColumns / priceRestricted, 金额格为 null
 *  - Python /api/insight/quick-summary → 金额列 masked: true, 统计全为 null
 * 前端只做展示: 显示「按权限不显示」, 不求和、不求平均、不当 0 画图, 也不作为筛选字段。
 */
import type { ColumnSummary, SmartKPI } from '@/api/smartbi';

export const PRICE_MASKED_TEXT = '按权限不显示';

interface SummaryLike {
  columns?: ColumnSummary[] | null;
}

/** quick-summary 里被按权限遮盖的列名。 */
export function maskedSummaryColumns(summary: SummaryLike | null | undefined): string[] {
  return (summary?.columns || []).filter(col => col.masked === true).map(col => col.name);
}

/** 被遮盖列的 KPI 卡: 值是「按权限不显示」文字, 没有数值、没有趋势和迷你图。 */
export function maskedKpis(summary: SummaryLike | null | undefined): SmartKPI[] {
  return maskedSummaryColumns(summary).map((name): SmartKPI => ({
    title: name,
    value: PRICE_MASKED_TEXT,
    unit: '',
    status: 'default',
    displayMode: 'default',
    sparklineData: [],
  }));
}

/** 原始行预览的单元格: 被遮盖列中置空的格子显示「按权限不显示」(不显示空白, 更不显示 0)。 */
export function previewCell(row: Record<string, unknown>, header: string, maskedColumns?: string[] | null): unknown {
  if (row[header] == null && maskedColumns?.includes(header)) return PRICE_MASKED_TEXT;
  return row[header];
}

/** 字段筛选可选的维度: 去掉被遮盖的金额列 (它们的值和统计都不可见)。 */
/** 统计量缺失 (含按权限置空的金额列) 显示「—」, 不回落成 0。 */
export const MISSING_STAT = '—';

export function statLocale(value: number | null | undefined, maximumFractionDigits = 2): string {
  return value == null || !Number.isFinite(value) ? MISSING_STAT : value.toLocaleString(undefined, { maximumFractionDigits });
}

export function statFixed(value: number | null | undefined, digits: number, suffix = ''): string {
  return value == null || !Number.isFinite(value) ? MISSING_STAT : value.toFixed(digits) + suffix;
}

export function statCount(value: number | null | undefined): string {
  return value == null || !Number.isFinite(value) ? MISSING_STAT : String(value);
}

export interface YoYChartRow {
  period: string;
  current: number;
  lastYearSame: number;
  yoyGrowth: number;
}

interface YoYItemLike {
  label: string;
  currentValue: number | null;
  previousValue: number | null;
  yoyGrowth: number | null;
  masked?: boolean;
}

/** 同比图只画有真实数值的行; 按权限不显示的行不进图 (不画成 0)。 */
export function yoyChartRows(comparison: YoYItemLike[]): YoYChartRow[] {
  return comparison
    .filter(item => !item.masked && item.currentValue != null && item.previousValue != null)
    .map(item => ({
      period: item.label,
      current: item.currentValue as number,
      lastYearSame: item.previousValue as number,
      yoyGrowth: item.yoyGrowth ?? 0,
    }));
}

/** 按权限不显示的同比行 (只列名称)。 */
export function yoyMaskedLabels(comparison: YoYItemLike[]): string[] {
  return comparison.filter(item => item.masked).map(item => item.label);
}

export function withoutMaskedFields(fields: string[], maskedColumns: Iterable<string>): string[] {
  const masked = new Set(maskedColumns);
  return masked.size ? fields.filter(field => !masked.has(field)) : fields;
}
