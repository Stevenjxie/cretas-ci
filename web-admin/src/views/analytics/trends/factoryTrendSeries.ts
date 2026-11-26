/**
 * 工厂趋势页 (产量 / 合格率 / 成本) 的取数整形。
 *
 * 后端 /dashboard/trends 对没有任何批次的日子也补一行 value=0 (SUM/AVG 为空时兜底成 0),
 * 页面原来照画: 数据只到 10-31, 却把 11-01 到今天每天画成 0, 还写「11-01 最低，为 0.00」。
 *
 * 规则 (⛔ 缺期不补零):
 * - 一天只要 产量 / 合格率 / 成本 任一项 > 0 就算「有记录」; 三项全 0 视为没有记录。
 * - 没有记录的日子该点为 null (图上断开, 图下文字只在有记录的日子里找最高/最低)。
 * - 首个与最后一个有记录日之外的空日整段不画, 横轴只覆盖有数据的区间。
 * - 合格率、成本在有记录的日子里仍为 0 时 (没有完成批次 / 没填成本) 也是 null, 不画成 0。
 * 后端无法区分「真的 0」与「没记录」, 这里按「0 = 没有读数」处理; 真实停产日会显示为断开而非 0。
 */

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

function positive(v: unknown): number | null {
  const n = num(v);
  return n !== null && n > 0 ? n : null;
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
    dateSet.add(k); prodMap.set(k, positive(p.output ?? p.value));
  }
  for (const p of input.qualityTrend ?? []) {
    const k = keyOf(p); if (!k) continue;
    dateSet.add(k);
    const r = positive(p.passRate ?? p.value);
    // 后端 passRate 本来就是百分数 (94.42); 原来再 ×100 得到 9442, 图顶成一块、图下写「最高 9,955.00」。
    qualMap.set(k, r === null ? null : Math.round(r * 10) / 10);
  }
  for (const p of input.costTrend ?? []) {
    const k = keyOf(p); if (!k) continue;
    dateSet.add(k); costMap.set(k, positive(p.totalCost ?? p.value));
  }

  const all = [...dateSet].sort();
  const recorded = all.map(d => prodMap.get(d) != null || qualMap.get(d) != null || costMap.get(d) != null);
  const first = recorded.indexOf(true);
  const last = recorded.lastIndexOf(true);
  const dates = first < 0 ? [] : all.slice(first, last + 1);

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
