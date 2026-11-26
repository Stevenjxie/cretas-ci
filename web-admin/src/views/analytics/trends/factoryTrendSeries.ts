/**
 * 工厂趋势页 (产量 / 合格率 / 成本) 的取数整形。
 *
 * 横轴从首个读数到最后一个读数，期间的缺日或 null 断线，真实零值照常显示。
 */

import { fillCalendarDays } from '@/views/production-analytics/costAnalysisFormat';

export interface RawTrendPoint {
  date?: unknown;
  label?: unknown;
  value?: unknown;
  output?: unknown;
  passRate?: unknown;
  totalCost?: unknown;
}

export interface FactoryTrendSeries {
  dates: string[];
  production: Array<number | null>;
  /** 合格率, 百分数 (0-100), 保留 1 位小数; 后端已是百分数, 不再换算 */
  quality: Array<number | null>;
  cost: Array<number | null>;
  hasProduction: boolean;
  hasQuality: boolean;
  hasCost: boolean;
}

function num(v: unknown): number | null {
  if (v === null || v === undefined || v === '') return null;
  const n = Number(v);
  return Number.isFinite(n) ? n : null;
}

function keyOf(p: RawTrendPoint): string | null {
  const k = p.date ?? p.label;
  return k === undefined || k === null || k === '' ? null : String(k);
}

export function buildFactoryTrendSeries(input: {
  productionTrend?: RawTrendPoint[] | null;
  qualityTrend?: RawTrendPoint[] | null;
  costTrend?: RawTrendPoint[] | null;
}): FactoryTrendSeries {
  const prodMap = new Map<string, number | null>();
  const qualMap = new Map<string, number | null>();
  const costMap = new Map<string, number | null>();
  const dateSet = new Set<string>();

  for (const p of input.productionTrend ?? []) {
    const k = keyOf(p); if (!k) continue;
    dateSet.add(k); prodMap.set(k, num(p.output === undefined ? p.value : p.output));
  }
  for (const p of input.qualityTrend ?? []) {
    const k = keyOf(p); if (!k) continue;
    dateSet.add(k);
    const r = num(p.passRate === undefined ? p.value : p.passRate);
    // 后端 passRate 本来就是百分数 (94.42); 原来再 ×100 得到 9442, 图顶成一块、图下写「最高 9,955.00」。
    qualMap.set(k, r === null ? null : Math.round(r * 10) / 10);
  }
  for (const p of input.costTrend ?? []) {
    const k = keyOf(p); if (!k) continue;
    dateSet.add(k); costMap.set(k, num(p.totalCost === undefined ? p.value : p.totalCost));
  }

  const all = [...dateSet].sort();
  const recorded = all.map(d => prodMap.get(d) != null || qualMap.get(d) != null || costMap.get(d) != null);
  const first = recorded.indexOf(true);
  const last = recorded.lastIndexOf(true);
  const observedRange = first < 0 ? [] : all.slice(first, last + 1);
  const dates = observedRange.every(date => /^\d{4}-\d{2}-\d{2}$/.test(date))
    ? fillCalendarDays(observedRange.map(statDate => ({ statDate }))).map(day => day.date)
    : observedRange;

  const production = dates.map(d => prodMap.get(d) ?? null);
  const quality = dates.map(d => qualMap.get(d) ?? null);
  const cost = dates.map(d => costMap.get(d) ?? null);
  return {
    dates, production, quality, cost,
    hasProduction: production.some(v => v !== null),
    hasQuality: quality.some(v => v !== null),
    hasCost: cost.some(v => v !== null),
  };
}
