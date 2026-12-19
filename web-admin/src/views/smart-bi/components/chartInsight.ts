/**
 * U2 — Chart Auto-Insight Tier 1 (rules-first, 0 LLM token) + Tier 2 gateway.
 *
 * Phase 1: TREND + RANKING families (Tier 1).
 * Phase 2 (U2 task): PROPORTION + COMPARISON + KPI families added.
 *
 * Reads chart._meta (ChartMeta, supplied by backend U1) + userPermissions,
 * produces a structured InsightResult or null (data insufficient → no display).
 *
 * Design constraints (spec §2.3/§2.6, plan U2 contracts):
 * - Strict null for insufficient data — no fabrication ("禁止降级处理")
 * - RBAC: finance yMetric (revenue/margin/cost) + !canViewFinance → ratios/% only, NEVER ¥
 * - Suggestion verbs: observation only (关注/排查/分析/了解)
 *   NEVER causal-prescriptive (复制/引流/加大/扩张/推广)
 * - Replaces getChartMiniInsight() in SmartBIAnalysis.vue (single Tier 1 source)
 *
 * U2 additions (2026-06-10):
 * - PROPORTION family (PIE chartType): ≥2 slices → "X 占 N%, 前二占 M%"
 * - COMPARISON family: 2 comparable series → "A 较 B 高 N%"
 * - KPI family: actual+target → "达成 N%"; finance guard: only %, NEVER absolute ¥
 * - Removed showAbsolute dead code in RANKING (both branches were identical)
 * - PIE chartType now routes to PROPORTION (no longer always null)
 *
 * U3 addition (2026-06-10):
 * - deriveChartMeta: heuristic ChartMeta inference from plan/column names with expanded word tables
 *
 * Gold-wire additions (2026-06-10):
 * - computeDataPattern: deterministic canonical bucket string for Tier 2 request
 * - fetchTier2Insight: async POST to /api/smartbi/chart-insight; honest-null on failure
 */

import { i18n } from '@/i18n';
import { defaultLocale, localeChain } from '@/i18n/localeRegistry';

// ============================================================
// Contracts (locked — mirrors plan U2 §契约)
// ============================================================

import { getPythonAuthHeaders } from '@/api/smartbi/common';

export interface ChartMeta {
  xDim: 'time' | 'store' | 'product' | 'channel' | 'category' | 'other';
  yMetric: 'revenue' | 'quantity' | 'margin' | 'cost' | 'count' | 'pct' | 'other';
  aggregation: 'sum' | 'avg' | 'max' | 'count';
  domain: 'restaurant' | 'factory' | 'finance';
  /** 数值单位：'元'（默认按金额写 ¥）、'%'、'kg'、'件'……；不给时金额类按 ¥，其余只写数字 */
  unit?: string;
  /** Ask charts use the primary series name and chart precision in the finding. */
  metricName?: string;
  askChart?: boolean;
  /** The Ask renderer projects series data but keeps a shared stack in the metadata. */
  askStack?: string;
  /** Chart plans sometimes describe displayed points without a confirmed aggregation. */
  factAggregation?: ChartMeta['aggregation'] | 'daily_avg' | 'unknown';
  seriesMetric?: string;
  /** 哪个方向算好：成本默认 lower，其余默认 higher；决定「最该看的那一项」 */
  betterWhen?: 'higher' | 'lower';
}

export interface InsightResult {
  finding: string;
  implication?: string;
  suggestion?: string;
  source: 'rules' | 'template' | 'llm' | 'cache';
  tier: 1 | 2;
  /** G4: corpus row key returned by Tier 2 endpoint; null/undefined for Tier 1 rules-based insights */
  input_hash?: string | null;
  cacheHit?: boolean;
  cacheToken?: string;
}

export interface UserPermissions {
  /** Whether the current user holds finance:read_write — gates absolute ¥ values */
  canViewFinance: boolean;
}

/** Minimal chart shape consumed by Tier 1 — matches ChartGridItem's chart prop + optional meta */
export interface ChartWithMeta {
  chartType?: string;
  title?: string;
  meta?: ChartMeta | null;
  datasetId?: number;
  /** Upload-backed source when the chart has no materialized dataset projection. */
  uploadId?: number;
  businessQueryId?: 'blacklake_good_daily' | 'blacklake_good_rank';
  amountsHidden?: boolean;
  config?: {
    xAxis?: { data?: string[] } | Array<{ data?: string[] }>;
    series?: Array<{ name?: string; type?: string; stack?: string; data?: unknown[];
      xAxisIndex?: number; yAxisIndex?: number; unit?: string }>;
    [key: string]: unknown;
  };
  /** 上一期同口径数据（同样的 config 形状）；不给 → 不写环比，⛔ 不编 */
  previous?: { config?: ChartWithMeta['config'] } | null;
  /** 逐点单位（与类目轴一一对应），如单位成本的「盒」「kg」：不同单位不互相比大小 */
  pointUnits?: Array<string | undefined>;
  /** 漏斗 / 桑基这类「环节接环节」的图：按环节顺序给出各环节的量（FLOW 族） */
  flow?: FlowData | null;
}

/** FLOW 族的一个环节。value 为 null 表示这一环节没有可用的数，missing 写清缺的是什么。 */
export interface FlowStage {
  label: string;
  value: number | null;
  /** 显示单位：'元' 按金额写 ¥；'个'、'kg'、'袋'…… */
  unit?: string;
  /** 只有 compareKey 相同的环节才互相比；默认等于 unit。不同东西同单位（入库批次 / 生产批次）给不同的 key */
  compareKey?: string;
  /** 金额环节：没有价格权限时整段不出现 */
  money?: boolean;
  /** 统计口径（如「最近10张采购单」）：口径不同的环节不互相比 */
  scope?: string;
  /** value 为 null 时，缺的是什么（如「袋、盒两种单位，没法相加」） */
  missing?: string;
  /** 页面上这个读数的写法（卡片 / 提示框），给了就照抄，保证分析里的数与图上逐字一致 */
  display?: string;
}

export interface FlowData {
  /** funnel = 相邻阶段转化；chain = 每个环节只和前面最近的同单位环节比 */
  kind: 'funnel' | 'chain';
  stages: FlowStage[];
  /** 附在结论后的口径说明（如「采购额只合计了列表里的10张单，共99张」） */
  note?: string;
}

// ============================================================
// Internal helpers
// ============================================================

/** Finance-sensitive yMetric types that gate absolute ¥ display (§2.6) */
const FINANCE_METRICS = new Set<ChartMeta['yMetric']>(['revenue', 'margin', 'cost']);

/** xDim values that trigger RANKING family */
const RANKING_DIMS = new Set<ChartMeta['xDim']>(['store', 'product', 'channel', 'category']);

/** Minimum data points for TREND（日度图有 3 个点就能说均值和最差一天） */
const TREND_MIN_POINTS = 3;

export function preservesChartFormat(locale: string): boolean {
  return localeChain(locale)[0]?.preserveChartFormat === true;
}

function insightFormat(locale: string) {
  const chain = localeChain(locale);
  const intl = chain.map(entry => entry.intl);
  const preserve = preservesChartFormat(locale);
  const prefix = 'common.chartinsight.rules.';
  const t = (key: string, values: Record<string, string | number> = {}, plural?: number) => {
    const options = { locale };
    return plural === undefined
      ? i18n.global.t(prefix + key, values, options)
      : i18n.global.t(prefix + key, values, { ...options, plural });
  };
  const decimal = (value: number, digits = 0) => new Intl.NumberFormat(intl, {
    useGrouping: false, minimumFractionDigits: digits, maximumFractionDigits: digits,
  }).format(Number(value.toFixed(digits)));
  const pct = (ratio: number) => t('percent', { number: decimal(ratio * 100, 1) });
  const points = (value: number) => t('points', { number: decimal(value, 1) });
  const grouped = (value: number, min = 0, max = min) => new Intl.NumberFormat(intl, {
    minimumFractionDigits: min, maximumFractionDigits: max,
  }).format(value);
  const localizedAmount = (value: number, minimumFractionDigits = 0) =>
    Math.abs(value) >= 100 ? grouped(value) : grouped(value, minimumFractionDigits, 2);

  const amount = (value: number) => {
    if (!preserve) return localizedAmount(value);
    if (Math.abs(value) >= 10000) {
      const wan = Number((value / 10000).toFixed(2));
      return t('wan', { number: String(wan) });
    }
    if (Math.abs(value) >= 100) return grouped(Math.round(value));
    return grouped(Number(value.toFixed(2)) || 0, 0, 2);
  };
  const unit = (label: string, count = 1) => {
    if (preserve) return label;
    return label.split('/').map(part => {
      const key = 'unit.' + part.trim();
      return chain.some(entry => i18n.global.te(prefix + key, entry.code))
        ? t(key, {}, Math.abs(count))
        : part;
    }).join('/');
  };
  const quantity = (number: string, label: string, count: number) =>
    label ? t('quantity', { number, unit: unit(label, count) }) : number;
  const date = (label: string) => {
    if (preserve) return label;
    const match = /^(\d{4})[-/年](\d{1,2})(?:[-/月](\d{1,2})日?|月)?$/.exec(label);
    if (!match) return label;
    const [, year, month, day] = match;
    const value = new Date(`${year}-${month.padStart(2, '0')}-${(day ?? '1').padStart(2, '0')}T00:00:00Z`);
    if (!Number.isFinite(value.getTime()) || value.getUTCDate() !== Number(day ?? '1')) return label;
    return new Intl.DateTimeFormat(intl, {
      year: 'numeric', month: 'short', ...(day ? { day: 'numeric' } : {}), timeZone: 'UTC',
    }).format(value);
  };
  return { t, decimal, pct, points, grouped, localizedAmount, amount, unit, quantity, date, preserve };
}

type InsightFormat = ReturnType<typeof insightFormat>;

/**
 * Determine monotonicity of a series.
 * Returns 'rising', 'falling', or 'mixed'.
 */
function monotonicity(values: number[]): 'rising' | 'falling' | 'mixed' {
  let rises = 0;
  let falls = 0;
  for (let i = 1; i < values.length; i++) {
    const delta = values[i] - values[i - 1];
    if (delta > 0) rises++;
    else if (delta < 0) falls++;
  }
  if (falls === 0) return 'rising';
  if (rises === 0) return 'falling';
  return 'mixed';
}

// ============================================================
// Computed-insight helpers (LSM-COSTBI-D, 2026-11-18)
//
// 每张图一句「按当前数据现算」的结论 + 一句建议：
// - 点出最该看的那一项：数值、占比、和上期比的变化（chart.previous 给了才算环比，⛔ 不编）
// - 没有成本/价格查看权限（finance yMetric + !canViewFinance）：不出现金额，也不出现占比
// - 不写「超过一半」「分布相对均衡」这类不看数也能说的模板话；中文与标签之间不留空格
// ============================================================

type Point = { label: string; value: number; unit?: string };

function isMoneyMetric(meta: ChartMeta): boolean {
  return FINANCE_METRICS.has(meta.yMetric) && (meta.unit == null || meta.unit === '元' || meta.unit === '¥');
}

function isPctMetric(meta: ChartMeta): boolean {
  return meta.yMetric === 'pct' || meta.unit === '%';
}

/** 一个值带单位的写法；pointUnit 是逐点单位（如单位成本的「盒」「kg」）。 */
function fmtValue(format: InsightFormat, v: number, meta: ChartMeta, pointUnit?: string): string {
  const { t, decimal, amount, unit, quantity, grouped, localizedAmount, preserve } = format;
  if (isPctMetric(meta)) return t('percent', { number: decimal(v, 1) });
  if (!preserve && !pointUnit && FINANCE_METRICS.has(meta.yMetric) && meta.unit === '万元') {
    return t('yuanRounded', { number: grouped(v * 10_000), unit: 'CNY' });
  }
  if (isMoneyMetric(meta)) {
    const money = t('money', { number: amount(v) });
    return pointUnit ? t('per', { amount: money, unit: unit(pointUnit) }) : money;
  }
  if (!pointUnit && FINANCE_METRICS.has(meta.yMetric) && meta.unit?.endsWith('元')) {
    return t('yuanRounded', { number: preserve ? grouped(v, 2) : localizedAmount(v, 2), unit: unit(meta.unit) });
  }
  const number = meta.metricName ? grouped(v, 0, 2) : amount(v);
  return quantity(number, pointUnit ?? meta.unit ?? '', v);
}

/** 两个值的差：百分比指标说「个百分点」，其余说相对变化 %。 */
function fmtDelta(format: InsightFormat, cur: number, base: number, meta: ChartMeta): { text: string; dir: 'higher' | 'lower' | 'flat' } | null {
  if (isPctMetric(meta)) {
    const d = cur - base;
    if (Math.abs(d) < 0.05) return { text: '', dir: 'flat' };
    return { text: format.points(Math.abs(d)), dir: d > 0 ? 'higher' : 'lower' };
  }
  if (base === 0) return null;
  const r = (cur - base) / Math.abs(base);
  if (Math.abs(r) < 0.0005) return { text: '', dir: 'flat' };
  return { text: format.pct(Math.abs(r)), dir: r > 0 ? 'higher' : 'lower' };
}

function vsPrevious(format: InsightFormat, cur: number, prev: number | null | undefined, meta: ChartMeta, subject?: string): string {
  if (prev == null || !isFinite(prev)) return '';
  const d = fmtDelta(format, cur, prev, meta);
  if (!d) return '';
  const suffix = { flat: '', higher: 'Higher', lower: 'Lower' }[d.dir];
  return format.t(`previous.${subject ? 'subject' : 'value'}${suffix}`, { subject: subject ?? '', delta: d.text });
}

function financeGated(meta: ChartMeta, permissions: UserPermissions): boolean {
  return FINANCE_METRICS.has(meta.yMetric) && !permissions.canViewFinance;
}

function betterDirection(meta: ChartMeta): 'higher' | 'lower' {
  if (meta.betterWhen) return meta.betterWhen;
  return meta.yMetric === 'cost' ? 'lower' : 'higher';
}

/** 类目轴标签：竖条图在 xAxis，横条图在 yAxis。 */
function categoryLabels(config: ChartWithMeta['config']): string[] {
  const primary = config?.series?.[0];
  const axisLabels = (axes: unknown, index = 0): string[] => {
    const axis = Array.isArray(axes) ? axes[index] : axes;
    const data = (axis as { data?: unknown } | undefined)?.data;
    return Array.isArray(data) ? data.map(item => String(item)) : [];
  };
  const x = axisLabels(config?.xAxis, primary?.xAxisIndex);
  return x.length ? x : axisLabels(config?.yAxis, primary?.yAxisIndex);
}

function numericAt(d: unknown): number | null {
  if (typeof d === 'number' && isFinite(d)) return d;
  if (typeof d === 'string') {
    const raw = d.trim();
    if (/^[+-]?(?:\d+(?:\.\d+)?|\d{1,3}(?:,\d{3})+(?:\.\d+)?)$/.test(raw)) {
      const value = Number(raw.replaceAll(',', ''));
      return Number.isFinite(value) ? value : null;
    }
  }
  if (d !== null && typeof d === 'object' && 'value' in d) {
    const v = (d as { value?: unknown }).value;
    return typeof v === 'number' || typeof v === 'string' ? numericAt(v) : null;
  }
  return null;
}

/** 保留主系列的空位，让数值与原来的类目标签对齐。 */
type StackSeries = { stack?: unknown; xAxisIndex?: unknown; yAxisIndex?: unknown; unit?: unknown };

function sameStackAxesAndUnit(series: ReadonlyArray<StackSeries>): boolean {
  const primary = series[0];
  return series.every(item => (item.xAxisIndex ?? 0) === (primary.xAxisIndex ?? 0)
    && (item.yAxisIndex ?? 0) === (primary.yAxisIndex ?? 0)
    && item.unit === primary.unit);
}

export function sharedSeriesStack(series?: ReadonlyArray<StackSeries>): string | undefined {
  const stack = series?.[0]?.stack;
  return series && series.length > 1 && typeof stack === 'string' && stack.trim()
    && series.every(item => item.stack === stack) && sameStackAxesAndUnit(series) ? stack : undefined;
}

function isAskChart(meta: ChartMeta): boolean {
  return Boolean(meta.askChart || meta.metricName || meta.askStack);
}

function insightSeries(config: ChartWithMeta['config'], meta: ChartMeta) {
  const all = config?.series ?? [];
  const sumSeries = meta.askStack ? sameStackAxesAndUnit(all) : sharedSeriesStack(all);
  return sumSeries ? all : all.slice(0, 1);
}

function totalsByIndex(config: ChartWithMeta['config'], meta: ChartMeta): Array<number | null> {
  const series = insightSeries(config, meta);
  const length = Math.max(categoryLabels(config).length, ...series.map(item => item.data?.length ?? 0));
  return Array.from({ length }, (_, index) => {
    const values = series.map(item => numericAt(item.data?.[index])).filter(value => value !== null);
    return values.length ? values.reduce((total, value) => total + value, 0) : null;
  });
}

function hasDistinctLabels(labels: string[]): boolean {
  const names = labels.map(label => label.trim());
  return new Set(names).size === names.length;
}

function isAdditive(meta: ChartMeta): boolean {
  return !isPctMetric(meta) && (meta.aggregation === 'sum' || meta.aggregation === 'count');
}

function repeatedCategoryInsight(chart: ChartWithMeta, permissions: UserPermissions, format: InsightFormat): InsightResult | null {
  const meta = chart.meta!;
  if (financeGated(meta, permissions)) return null;
  const values = totalsByIndex(chart.config, meta).filter(value => value !== null);
  if (!values.length) return null;
  return finish(format.t('repeatedCategories', {
    metric: meta.metricName || chart.title || format.t('details'),
    count: format.decimal(values.length),
    max: fmtValue(format, Math.max(...values), meta),
    min: fmtValue(format, Math.min(...values), meta),
  }, values.length));
}

function seriesTotals(config: ChartWithMeta['config'], { t }: InsightFormat): Array<{ name: string; total: number }> {
  return (config?.series ?? []).map((s, i) => ({
    name: String(s.name ?? t('series', { index: i + 1 })),
    total: (Array.isArray(s.data) ? s.data : []).reduce<number>((acc, d) => acc + (numericAt(d) ?? 0), 0),
  }));
}

function finish(finding: string, suggestion?: string): InsightResult {
  return { finding, suggestion, source: 'rules', tier: 1 };
}

// ============================================================
// TREND family generator
// ============================================================

function buildTrendInsight(
  chart: ChartWithMeta,
  permissions: UserPermissions,
  format: InsightFormat,
): InsightResult | null {
  const { t, date, decimal, pct, points: percentagePoints } = format;
  const meta = chart.meta!;
  const labels = categoryLabels(chart.config);
  const totals = totalsByIndex(chart.config, meta);
  const points: Point[] = totals
    .map((v, i) => (v === null ? null : { label: labels[i] === undefined ? t('period', { index: i + 1 }) : date(labels[i]), value: v }))
    .filter((p): p is Point => p !== null);
  if (points.length < TREND_MIN_POINTS) return null;

  const gated = financeGated(meta, permissions);
  const gaps = totals.length - points.length;
  const gapNote = gaps > 0 ? t('trend.gaps', { count: decimal(gaps) }, gaps) : '';
  const mean = points.reduce((s, p) => s + p.value, 0) / points.length;
  const half = Math.floor(points.length / 2);
  const firstHalf = points.slice(0, half);
  const secondHalf = points.slice(points.length - half);
  const avg = (ps: Point[]) => ps.reduce((s, p) => s + p.value, 0) / ps.length;
  const halfDelta = half > 0 ? fmtDelta(format, avg(secondHalf), avg(firstHalf), meta) : null;
  // 前后半段差不到 2%（百分比指标差不到 0.5 个百分点）算持平：日常波动不当成趋势说。
  const halfFlat = half > 0 && (isPctMetric(meta)
    ? Math.abs(avg(secondHalf) - avg(firstHalf)) < 0.5
    : avg(firstHalf) !== 0 && Math.abs(avg(secondHalf) - avg(firstHalf)) / Math.abs(avg(firstHalf)) < 0.02);
  const halfText = !halfDelta
    ? ''
    : halfFlat || halfDelta.dir === 'flat'
      ? t('trend.halvesFlat')
      : t(halfDelta.dir === 'higher' ? 'trend.halvesHigher' : 'trend.halvesLower', { delta: halfDelta.text });
  const halfClause = halfText ? t('clauseSeparator') + halfText : '';
  const better = betterDirection(meta);
  const averageLike = isAskChart(meta) && !meta.askStack ? !isAdditive(meta) : meta.aggregation === 'avg' || isPctMetric(meta);
  const prevValues = totalsByIndex(chart.previous?.config, meta);

  if (averageLike) {
    const worst = points.reduce((w, p) => (better === 'higher' ? (p.value < w.value ? p : w) : (p.value > w.value ? p : w)));
    const d = fmtDelta(format, worst.value, mean, meta);
    const extreme = t(better === 'higher' ? 'minimum' : 'maximum', { label: worst.label });
    const prevTotals = prevValues.filter((v): v is number => v !== null);
    const prevMean = prevTotals.length ? prevTotals.reduce((s, v) => s + v, 0) / prevTotals.length : null;
    if (gated) {
      return finish(
        t('trend.gatedAverage', { extreme, half: halfText ? t('comma') + halfText : '', gaps: gapNote }),
        t('checkDetails', { label: worst.label }),
      );
    }
    // 各期几乎一样（百分比指标差不到 0.5 个百分点，其余差不到 2%）：没有「最差的一天」可点名。
    const hi = Math.max(...points.map((p) => p.value));
    const lo = Math.min(...points.map((p) => p.value));
    const noSpread = isPctMetric(meta) ? hi - lo < 0.5 : mean !== 0 && (hi - lo) / Math.abs(mean) < 0.02;
    if (noSpread) {
      return finish(
        t('trend.flat', {
          count: decimal(points.length), value: fmtValue(format, mean, meta),
          previous: vsPrevious(format, mean, prevMean, meta, t('average')),
          threshold: isPctMetric(meta) ? percentagePoints(0.5) : t('percent', { number: decimal(2) }), gaps: gapNote,
        }),
        meta.domain === 'factory' && isPctMetric(meta)
          ? t('trend.flatYieldAdvice')
          : t('trend.flatAdvice'),
      );
    }
    const dText = d && d.dir !== 'flat'
      ? t(d.dir === 'higher' ? 'averageHigher' : 'averageLower', { delta: d.text }) : '';
    return finish(
      t('trend.average', {
        mean: fmtValue(format, mean, meta), previous: vsPrevious(format, mean, prevMean, meta, t('average')),
        extreme, value: fmtValue(format, worst.value, meta), delta: dText, half: halfClause, gaps: gapNote,
      }),
      t(better === 'higher' ? 'trend.checkLow' : 'trend.checkHigh', { label: worst.label }),
    );
  }

  // 合计类（每日成本、每日产量……）：看峰值和合计
  const peak = points.reduce((m, p) => (p.value > m.value ? p : m));
  const total = points.reduce((s, p) => s + p.value, 0);
  const ratio = mean !== 0 ? peak.value / mean : null;
  const ratioText = ratio !== null ? t('trend.ratio', { ratio: decimal(ratio, 1) }) : '';
  const prevTotal = chart.previous
    ? prevValues.reduce<number>((s, v) => s + (v ?? 0), 0)
    : null;
  const peakText = t('maximum', { label: peak.label });

  if (gated) {
    return finish(
      t('trend.gatedSum', { peak: peakText, ratio: ratioText, half: halfClause, gaps: gapNote, notice: t('noFinance') }),
      t('checkDetails', { label: peak.label }),
    );
  }
  const parts = seriesTotals({ series: insightSeries(chart.config, meta) }, format)
    .filter(item => item.total > 0).sort((a, b) => b.total - a.total);
  const mainPart = parts.length >= 2 && total > 0 ? parts[0] : undefined;
  const part = mainPart ? t('trend.part', { series: mainPart.name, share: pct(mainPart.total / total) }) : '';
  const finding = t('trend.sum', {
    total: fmtValue(format, total, meta),
    previous: vsPrevious(format, total, prevTotal && prevTotal > 0 ? prevTotal : null, meta, t('total')),
    peak: peakText, value: fmtValue(format, peak.value, meta), ratio: ratioText, part, half: halfClause, gaps: gapNote,
  });
  const suggestion = ratio !== null && ratio >= 1.5
    ? t('trend.checkPeak', { label: peak.label, delta: pct(ratio - 1), series: mainPart?.name ?? meta.metricName ?? t('details') })
    : undefined;
  return finish(finding, suggestion);
}

// ============================================================
// RANKING family generator
// ============================================================

function buildRankingInsight(
  chart: ChartWithMeta,
  permissions: UserPermissions,
  format: InsightFormat,
): InsightResult | null {
  const { t, decimal, pct, points, unit } = format;
  const meta = chart.meta!;
  const labels = categoryLabels(chart.config);
  const totals = totalsByIndex(chart.config, meta);
  const all: Point[] = totals
    .map((v, i): Point | null => (v === null ? null : { label: labels[i] ?? t('item', { index: i + 1 }), value: v, unit: chart.pointUnits?.[i] }))
    .filter((p): p is Point => p !== null && p.value > 0);
  if (all.length < 2) return null;

  const sortedAll = [...all].sort((a, b) => b.value - a.value);
  // 逐点单位不同（盒 / kg）时只在同单位里比，跨单位比大小没意义：取项目最多的那个单位组
  // （一样多时取含最大值的那组）。
  const unitCount = new Map<string, number>();
  for (const p of all) unitCount.set(p.unit ?? '', (unitCount.get(p.unit ?? '') ?? 0) + 1);
  const mixedUnits = unitCount.size > 1;
  const topUnitKey = [...unitCount.entries()].sort((x, y) =>
    y[1] - x[1] || (sortedAll.findIndex((p) => (p.unit ?? '') === x[0]) - sortedAll.findIndex((p) => (p.unit ?? '') === y[0])),
  )[0][0];
  const topUnit = topUnitKey || undefined;
  const group = mixedUnits ? sortedAll.filter((p) => (p.unit ?? '') === topUnitKey) : sortedAll;
  if (group.length < 2) {
    const top = sortedAll[0];
    const gated = financeGated(meta, permissions);
    return finish(
      gated
        ? t('ranking.singleGated', { label: top.label })
        : t('ranking.single', { label: top.label, value: fmtValue(format, top.value, meta, top.unit) }),
      t('ranking.inspectComposition', { label: top.label }),
    );
  }
  const top = group[0];
  const bottom = group[group.length - 1];
  const mean = group.reduce((s, p) => s + p.value, 0) / group.length;
  const total = group.reduce((s, p) => s + p.value, 0);
  const ratio = top.value / mean;
  const count = decimal(group.length);
  const scope = mixedUnits ? t('ranking.scope', { unit: topUnit ? unit(topUnit) : t('ranking.sameUnit'), count }) : '';
  const gated = financeGated(meta, permissions);
  const ask = isAskChart(meta);
  const shareable = (ask ? isAdditive(meta) : meta.aggregation === 'sum' || meta.aggregation === 'count')
    && !mixedUnits && total > 0 && (!ask || totals.every(value => value !== null && value >= 0));
  const better = betterDirection(meta);
  const flat = isPctMetric(meta) ? top.value - bottom.value < 0.5 : (top.value - bottom.value) / mean < 0.02;
  if (flat) {
    return finish(
      gated
        ? t('ranking.flatGated', { scope, count })
        : t('ranking.flat', {
          scope, count, value: fmtValue(format, mean, meta, top.unit),
          threshold: isPctMetric(meta) ? points(0.5) : t('percent', { number: decimal(2) }),
        }),
      t('ranking.flatAdvice'),
    );
  }
  const focus = better === 'lower' ? top : bottom;
  const focusGap = fmtDelta(format, focus.value, mean, meta);
  const focusGapText = focusGap && focusGap.dir !== 'flat'
    ? t(focusGap.dir === 'higher' ? 'ranking.aboveAverage' : 'ranking.belowAverage', { delta: focusGap.text })
    : t('ranking.nearAverage');
  const checkWhat = t(meta.domain === 'factory' && meta.yMetric === 'cost' ? 'ranking.materialLabor' : 'ranking.composition');
  const suggestion =
    better === 'lower'
      ? t('ranking.checkCost', { label: focus.label, delta: focusGapText, details: checkWhat })
      : t('ranking.checkGap', { label: focus.label, delta: focusGapText });

  if (gated) {
    return finish(
      t('ranking.gated', { scope, top: top.label, ratio: decimal(ratio, 1), bottom: bottom.label, notice: t('noFinance') }),
      suggestion,
    );
  }
  const prevLabels = chart.previous ? categoryLabels(chart.previous.config) : [];
  const prevTotals = totalsByIndex(chart.previous?.config, meta);
  const prevIdx = !ask || hasDistinctLabels(prevLabels) ? prevLabels.indexOf(top.label) : -1;
  const prevTop = prevIdx >= 0 ? prevTotals[prevIdx] : null;
  const shareText = shareable && (!ask || (labels.length === totals.length && labels.every(label => label.trim()))) && group.length > 3
    ? t('ranking.topThree', { share: pct((group[0].value + group[1].value + group[2].value) / total) })
    : shareable
      ? t('ranking.topShare', { share: pct(top.value / total) })
      : '';
  return finish(
    t('ranking.finding', {
      scope, top: top.label, topValue: fmtValue(format, top.value, meta, top.unit), ratio: decimal(ratio, 1),
      previous: vsPrevious(format, top.value, prevTop, meta), share: shareText,
      bottom: bottom.label, bottomValue: fmtValue(format, bottom.value, meta, bottom.unit),
    }),
    suggestion,
  );
}

// ============================================================
// PROPORTION family generator (PIE charts)
// ============================================================

/**
 * Extract PIE series slices: [{label, value}] from config.series[0].data[].
 * Each item may be {name, value} object or bare number.
 */
export function extractPieSlices(config: ChartWithMeta['config'], locale = defaultLocale): Array<{ label: string; value: number }> {
  const series = config?.series;
  if (!series?.length) return [];
  const s = series[0];
  if (!Array.isArray(s.data)) return [];
  const { t } = insightFormat(locale);
  const result: Array<{ label: string; value: number }> = [];
  let idx = 0;
  for (const d of s.data) {
    if (typeof d === 'number' || typeof d === 'string') {
      const value = numericAt(d);
      if (value !== null) result.push({ label: t('item', { index: idx + 1 }), value });
    } else if (d !== null && typeof d === 'object') {
      const obj = d as { name?: unknown; value?: unknown };
      const v = numericAt(obj.value);
      const n = obj.name;
      if (v !== null) {
        result.push({ label: String(n ?? t('item', { index: idx + 1 })), value: v });
      }
    }
    idx++;
  }
  return result;
}

/**
 * PROPORTION (PIE)：最大一项的占比与金额，给了上期就算占比变化（个百分点）。
 * - ≥2 个正值扇区，否则 null
 * - 无成本查看权限：只说排序，不出金额和占比
 */
export function buildProportionInsight(
  chart: ChartWithMeta,
  permissions: UserPermissions,
  locale = defaultLocale,
): InsightResult | null {
  if (!chart?.meta || !permissions.canViewFinance) return null;
  const format = insightFormat(locale);
  const { t, pct, points, decimal } = format;
  const meta = chart.meta;

  const slices = extractPieSlices(chart.config, locale).filter((s) => s.value > 0);
  if (slices.length < 2) return null;

  const sorted = [...slices].sort((a, b) => b.value - a.value);
  const total = sorted.reduce((s, p) => s + p.value, 0);
  if (total <= 0) return null;
  const [top, second] = sorted;

  if (financeGated(meta, permissions)) {
    return finish(
      t('pie.gated', { top: top.label, second: second.label, notice: t('noFinance') }),
      t('inspectDetails', { label: top.label }),
    );
  }

  const share = top.value / total;
  const check = t(meta.yMetric === 'revenue' ? 'pie.revenue' : meta.yMetric === 'cost' ? 'pie.cost' : 'pie.details');
  const prevSlices = chart.previous ? extractPieSlices(chart.previous.config, locale).filter((s) => s.value > 0) : [];
  const prevTotal = prevSlices.reduce((s, p) => s + p.value, 0);
  const prevTop = prevSlices.find((s) => s.label === top.label);
  let prevText = '';
  if (prevTotal > 0 && prevTop) {
    const d = (share - prevTop.value / prevTotal) * 100;
    prevText = Math.abs(d) < 0.05 ? t('pie.previousFlat')
      : t(d > 0 ? 'pie.previousHigher' : 'pie.previousLower', { delta: points(Math.abs(d)) });
  }

  const topShare = pct(share);
  const value = fmtValue(format, top.value, meta);
  if (share >= 0.4) {
    const rest = sorted.slice(1, 3).map((s) => t('pie.slice', { label: s.label, share: pct(s.value / total) })).join(t('listSeparator'));
    return finish(
      t('pie.concentrated', { top: top.label, share: topShare, value, previous: prevText, rest }),
      t('pie.checkTop', { top: top.label, share: topShare, check }),
    );
  }
  const k = Math.min(3, sorted.length);
  const topK = sorted.slice(0, k).reduce((s, p) => s + p.value, 0);
  return finish(
    t('pie.distributed', {
      top: top.label, share: topShare, value, previous: prevText, count: decimal(k), topShare: pct(topK / total),
      restCount: decimal(sorted.length - k), restShare: pct((total - topK) / total),
    }),
    t('pie.checkPair', { top: top.label, second: second.label, share: pct((top.value + second.value) / total), check }),
  );
}

// ============================================================
// COMPARISON family generator (2 comparable series)
// ============================================================

/**
 * COMPARISON：两条系列的合计差多少，并指出差距最大的那个类目。
 * 只用 %，不出金额（两组都没权限时也安全）。
 */
export function buildComparisonInsight(
  chart: ChartWithMeta,
  permissions: UserPermissions,
  locale = defaultLocale,
): InsightResult | null {
  if (!chart?.meta || chart.config?.possibleTotalRow === true) return null;
  void permissions;

  const series = chart.config?.series;
  if (!series || series.length < 2) return null;
  const format = insightFormat(locale);
  const { t, pct } = format;
  const [a, b] = seriesTotals(chart.config, format).slice(0, 2);
  if (!a || !b) return null;
  if (b.total === 0) return null;

  const diff = (a.total - b.total) / Math.abs(b.total);
  const higher = a.total >= b.total ? a : b;
  const lower = higher === a ? b : a;
  const labels = categoryLabels(chart.config);
  let widest: { label: string; gap: number } | null = null;
  for (let i = 0; i < labels.length; i++) {
    const va = Array.isArray(series[0].data) ? numericAt(series[0].data[i]) : null;
    const vb = Array.isArray(series[1].data) ? numericAt(series[1].data[i]) : null;
    if (va === null || vb === null || vb === 0) continue;
    const gap = Math.abs((va - vb) / vb);
    if (!widest || gap > widest.gap) widest = { label: labels[i], gap };
  }
  const widestDetails = widest ? { label: widest.label, gap: pct(widest.gap) } : null;
  return finish(
    t('comparison.finding', {
      higher: higher.name, lower: lower.name, delta: pct(Math.abs(diff)),
      widest: widestDetails ? t('comparison.widest', widestDetails) : '',
    }),
    widestDetails ? t('comparison.check', widestDetails) : undefined,
  );
}

// ============================================================
// KPI family generator (actual + target)
// ============================================================

/**
 * KPI：达成率；有权限时补「还差多少」，无权限只给 %。
 */
export function buildKpiInsight(
  chart: ChartWithMeta,
  permissions: UserPermissions,
  locale = defaultLocale,
): InsightResult | null {
  if (!chart?.meta) return null;
  const meta = chart.meta;

  const series = chart.config?.series;
  if (!series || series.length < 2) return null;

  const actual = Array.isArray(series[0].data) ? numericAt(series[0].data[0]) : null;
  const target = Array.isArray(series[1].data) ? numericAt(series[1].data[0]) : null;
  if (actual === null || target === null) return null;
  if (target === 0) return null;

  const achievement = actual / target;
  const gated = financeGated(meta, permissions);
  const format = insightFormat(locale);
  const { t, pct, points } = format;
  const gap = achievement < 1 && !gated ? t('kpi.gap', { gap: fmtValue(format, target - actual, meta) }) : '';
  const finding = t('kpi.finding', { achievement: pct(achievement), gap });
  let suggestion: string | undefined;
  if (achievement < 1) suggestion = t('kpi.below', { delta: points(100 - achievement * 100) });
  else if (achievement > 1) suggestion = t('kpi.above', { delta: points(achievement * 100 - 100) });
  return finish(finding, suggestion);
}

// ============================================================
// FLOW family generator (漏斗 / 桑基：环节接环节)
// ============================================================

/** 保留既有中文环节读数。其他语言直接按原始数值格式化。 */
function fmtFlowValue({ t, grouped, localizedAmount, quantity, preserve }: InsightFormat, stage: FlowStage): string {
  if (preserve && stage.display) return stage.display;
  const value = stage.value as number;
  const number = preserve ? grouped(Number(value.toFixed(2)), 0, 2) : localizedAmount(value);
  if (stage.money || stage.unit === '元' || stage.unit === '¥') return t('money', { number });
  return quantity(number, stage.unit ?? '', value);
}

/**
 * FLOW：
 * - funnel：相邻阶段的转化（后一阶段是前一阶段的百分之几），点出转化最低的一步和整体转化。
 * - chain：每个环节只和「前面最近的、单位与口径都相同」的环节比；单位不同（元 / 批 / 数量）⛔ 不硬换算。
 * - 金额环节在无价格权限时整段不出现（不出 ¥，也不拿它算比例）。
 * - 缺数的环节照实说缺什么，不当 0。
 */
export function buildFlowInsight(
  chart: ChartWithMeta,
  permissions: UserPermissions,
  locale = defaultLocale,
): InsightResult | null {
  const flow = chart.flow;
  if (!flow?.stages?.length) return null;
  const format = insightFormat(locale);
  const { t, decimal, pct, quantity } = format;
  const formatStage = (s: FlowStage) => fmtFlowValue(format, s);
  const describeStage = (s: FlowStage) => t('flow.stageEntry', { label: s.label, value: formatStage(s) });
  const listSeparator = t('listSeparator');
  const clauseSeparator = t('clauseSeparator');
  const sentence = (text: string) => t('sentence', { text });
  const transition = (from: FlowStage, to: FlowStage) => ({
    from: from.label, to: to.label, fromValue: formatStage(from), toValue: formatStage(to),
    rate: pct((to.value as number) / (from.value as number)),
  });
  const gatedMoney = !permissions.canViewFinance;
  const hiddenMoney = gatedMoney && flow.stages.some((s) => s.money);
  const stages = flow.stages.filter((s) => !(s.money && gatedMoney));
  const usable = (s: FlowStage) => s.value !== null && isFinite(s.value);
  const keyOf = (s: FlowStage) => `${s.compareKey ?? s.unit ?? ''}|${s.scope ?? ''}`;
  const missingText = stages
    .filter((s) => !usable(s))
    .map((s) => s.missing ? t('flow.missingReason', { label: s.label, reason: s.missing }) : t('flow.missing', { label: s.label }))
    .join(clauseSeparator);
  const tail = [
    missingText ? sentence(missingText) : '',
    flow.note ? sentence(flow.note) : '',
    hiddenMoney ? t('flow.noMoney') : '',
  ].join('').trimEnd();

  const live = stages.filter(usable);
  if (!live.length) {
    return missingText || flow.note ? finish(tail, t('flow.complete')) : null;
  }

  // 每个环节找前面最近的同 key 环节
  type Pair = { from: FlowStage; to: FlowStage; rate: number };
  const pairs: Pair[] = [];
  const zeroBases: FlowStage[] = [];
  for (let i = 0; i < stages.length; i++) {
    const to = stages[i];
    if (!usable(to)) continue;
    for (let j = i - 1; j >= 0; j--) {
      const from = stages[j];
      if (!usable(from) || keyOf(from) !== keyOf(to)) continue;
      if ((from.value as number) > 0) pairs.push({ from, to, rate: (to.value as number) / (from.value as number) });
      else if (!zeroBases.includes(from)) zeroBases.push(from);
      break;
    }
  }

  if (flow.kind === 'funnel') {
    if (live.every((s) => s.value === 0)) {
      return finish(
        (t('flow.emptyFunnel', {
          count: decimal(live.length), value: quantity(decimal(0), live[0].unit ?? '', 0),
        }, live.length) + tail).trimEnd(),
        t('flow.enterFunnel'),
      );
    }
    const first = live.find((s) => (s.value as number) > 0)!;
    const last = live[live.length - 1];
    const overall = first !== last && keyOf(first) === keyOf(last)
      ? t('flow.overall', transition(first, last))
      : '';
    const worst = pairs.length ? pairs.reduce((w, p) => (p.rate < w.rate ? p : w)) : null;
    const worstText = worst
      ? t('flow.lowest', transition(worst.from, worst.to))
      : '';
    const zeroText = zeroBases.length ? t('flow.zero', { labels: zeroBases.map((s) => s.label).join(listSeparator) }) : '';
    const body = [overall, worstText, zeroText].filter(Boolean).join(clauseSeparator);
    if (!body) return tail ? finish(tail) : null;
    return finish(
      (sentence(body) + tail).trimEnd(),
      worst ? t('flow.funnelCheck', { label: worst.from.label, value: formatStage(worst.from) }) : t('flow.funnelComplete'),
    );
  }

  // chain
  const parts: string[] = [];
  const firstLive = live[0];
  const sameAsFirst = live.filter((s) => keyOf(s) === keyOf(firstLive));
  const lastSame = sameAsFirst[sameAsFirst.length - 1];
  if (lastSame !== firstLive && (firstLive.value as number) > 0) {
    parts.push(t('flow.chainTotal', transition(firstLive, lastSame)));
  }
  const drops = pairs.filter((p) => p.rate < 1);
  const worst = drops.length ? drops.reduce((w, p) => (p.rate < w.rate ? p : w)) : null;
  if (worst) {
    parts.push(t('flow.drop', transition(worst.from, worst.to)));
  }
  const gains = pairs.filter((p) => p.rate > 1.0005);
  if (gains.length) {
    const g = gains.reduce((m, p) => (p.rate > m.rate ? p : m));
    parts.push(t('flow.gain', { from: g.from.label, to: g.to.label, delta: pct(g.rate - 1) }));
  }
  // 单位切换：后面换了单位、前面没有可比的环节，照实说不比
  const switched = live.filter((s, i) => i > 0 && keyOf(s) !== keyOf(firstLive) && !pairs.some((p) => p.to === s)
    && !live.slice(0, i).some((x) => keyOf(x) === keyOf(s)));
  if (!pairs.length) {
    const entries = live.map(describeStage).join(listSeparator);
    parts.push(live.length > 1 ? t('flow.differentUnits', { stages: entries }) : entries);
  } else if (switched.length) {
    parts.push(t('flow.switched', { stages: switched.map(describeStage).join(listSeparator) }));
  }
  if (!parts.length) {
    if (!tail) return null;
    return finish(tail, t('flow.separate'));
  }
  const suggestion = worst
    ? t('flow.dropCheck', { label: worst.from.label })
    : t('flow.noDrop');
  return finish((sentence(parts.join(clauseSeparator)) + tail).trimEnd(), suggestion);
}

// ============================================================
// Public API
// ============================================================

/**
 * Build a Tier 1 rules-based insight for a chart.
 *
 * @param chart  Chart object containing `.meta` (ChartMeta from backend U1)
 *               and `.config` (ECharts options).
 * @param permissions  Current user's permission context.
 * @param locale  Current UI locale.
 * @returns  Structured InsightResult, or null when data is insufficient
 *           (caller should render nothing — no fallback fabrication).
 *
 * Family routing:
 * - PIE / PROPORTION: buildProportionInsight (≥2 slices → insight; <2 → null)
 * - time xDim: TREND family
 * - store/product/channel/category xDim: RANKING family
 * - 'kpi' chartType (explicit): KPI family
 * - 'comparison' chartType (explicit): COMPARISON family
 * - otherwise: null (Phase 2+ will add more families)
 *
 * Legacy deterministic renderer. Web chart analysis uses the authenticated
 * server response via useChartInsight.
 */
export function buildChartInsight(
  chart: ChartWithMeta,
  permissions: UserPermissions,
  locale = defaultLocale,
): InsightResult | null {
  // A retained total is not a category we can rank or compare.
  if (!chart?.meta || chart.config?.possibleTotalRow === true) return null;

  const ct = chart.chartType?.toLowerCase() ?? '';
  const first = chart.config?.series?.[0]?.data?.[0];
  if (isAskChart(chart.meta) && first && typeof first === 'object' && 'questionShareFinding' in first) {
    const { questionShareFinding, name } = first as { questionShareFinding?: unknown; name?: unknown };
    if (typeof questionShareFinding === 'string' && typeof name === 'string') {
      if (!permissions.canViewFinance) return null;
      return finish(questionShareFinding, insightFormat(locale).t('inspectDetails', { label: name }));
    }
  }

  // FLOW family：漏斗 / 桑基（环节接环节）
  if (chart.flow || ct === 'funnel' || ct === 'sankey') {
    return buildFlowInsight(chart, permissions, locale);
  }

  // KPI family: explicit chartType dispatch
  if (ct === 'kpi') {
    return buildKpiInsight(chart, permissions, locale);
  }

  // COMPARISON family: explicit chartType dispatch
  if (ct === 'comparison') {
    return buildComparisonInsight(chart, permissions, locale);
  }

  if (ct === 'pie') {
    if (isAskChart(chart.meta)) {
      const labels = extractPieSlices(chart.config, locale).map(slice => slice.label);
      if (!hasDistinctLabels(labels)) return repeatedCategoryInsight(chart, permissions, insightFormat(locale));
      if (!isAdditive(chart.meta)) return null;
    }
    return buildProportionInsight(chart, permissions, locale);
  }

  const { xDim, metricName } = chart.meta;
  const format = insightFormat(locale);
  if (isAskChart(chart.meta) && !hasDistinctLabels(categoryLabels(chart.config))) {
    return repeatedCategoryInsight(chart, permissions, format);
  }
  const result = xDim === 'time'
    ? buildTrendInsight(chart, permissions, format)
    : RANKING_DIMS.has(xDim) ? buildRankingInsight(chart, permissions, format) : null;
  if (!result || !metricName || financeGated(chart.meta, permissions)) return result;
  return { ...result, finding: format.t('metricFinding', { metric: metricName, finding: result.finding }) };
}

// ============================================================
// U3 — deriveChartMeta: heuristic ChartMeta inference
// ============================================================

/**
 * Expanded xDim keyword tables (U3).
 * Each entry: [keyword_pattern, xDim value]
 * Checked in order — first match wins.
 */
const X_DIM_KEYWORDS: Array<[RegExp, ChartMeta['xDim']]> = [
  // Time dimension
  [/月|日期|时间|周|季度|年|date|time|week|month|year/i, 'time'],
  // Store dimension
  [/门店|店|store/i, 'store'],
  // Product dimension
  [/产品|品名|物料|原材料|sku|product/i, 'product'],
  // Channel dimension — 渠道/平台 map to channel
  [/渠道|平台|channel|platform/i, 'channel'],
  // Category dimension — 科目/部门/工序/供应商/客户/批次 map to category
  [/分类|类别|科目|部门|工序|供应商|客户|批次|category|dept|process/i, 'category'],
];

/**
 * Expanded yMetric keyword tables (U3).
 * Each entry: [keyword_pattern, yMetric value]
 * Checked in order — first match wins.
 *
 * ORDERING NOTE: Cost-specific compound terms (领料/采购/损耗/费用/应付/应收) must
 * appear BEFORE the generic revenue check because those compound field names like
 * "领料金额" contain the substring 金额 which would otherwise match revenue first.
 */
const Y_METRIC_KEYWORDS: Array<[RegExp, ChartMeta['yMetric']]> = [
  // Percentage / ratio — check first (占比/完成率 are unambiguous)
  [/占比|比率|比例|完成率|达成率|pct|percent|rate/i, 'pct'],
  // Margin / profit — before revenue to avoid "毛利率" matching rate above
  [/毛利|利润|profit|margin/i, 'margin'],
  // Cost-specific terms BEFORE generic 金额 revenue check
  // 损耗/领料/采购/费用/应付/应收 are cost/payable/receivable domain
  [/成本|损耗|领料|采购|费用|应付|应收|cost|waste|purchase|expense|receivable/i, 'cost'],
  // Revenue / income — 金额 here is generic fallback (after cost-specific terms above)
  [/营收|收入|销售额|金额|revenue|income|sales/i, 'revenue'],
  // Quantity — 产量/件数/单数/次数/人次
  [/数量|产量|件数|单数|次数|人次|耗时|count|qty|quantity|num/i, 'quantity'],
];

/**
 * Infer aggregation from column/metric names (heuristic).
 */
function inferAggregation(name: string): ChartMeta['aggregation'] {
  if (/平均|avg|average|mean/i.test(name)) return 'avg';
  if (/最大|最高|max/i.test(name)) return 'max';
  if (/计数|count|数量/i.test(name)) return 'count';
  return 'sum'; // default
}

/**
 * Infer domain from column/context strings.
 */
function inferDomain(text: string): ChartMeta['domain'] {
  if (/餐饮|门店|堂食|外卖|菜品|桌/i.test(text)) return 'restaurant';
  if (/财务|应收|应付|结账|报表|科目/i.test(text)) return 'finance';
  return 'factory'; // default
}

/**
 * Derive a ChartMeta heuristically from plan/column context.
 *
 * @param plan            Plan object — expects {xField?, yFields?, chartType?, title?}
 * @param monthlyColumns  Column names (array of strings) for time-dimension detection
 * @param dataInfo        Free-form context string (title, description, domain hints)
 * @returns ChartMeta when sufficient clues exist, null when clues are insufficient.
 *          Never throws.
 *
 * Word tables (U3 expanded):
 * - xDim: 时间/月/日期 + 门店/产品/品名/物料/原材料 + 渠道/平台 + 科目/部门/工序/供应商/客户/批次
 * - yMetric: 营收/收入 + 毛利/利润 + 成本/损耗/领料/采购/费用/应收/应付 + 数量/件数 + 占比/比率
 *
 * Phase A consumers: U5 only. The 6 explicit gold/dashboard metas are NOT affected
 * (they use hand-filled explicit meta; this function is for unmatched charts).
 */
export function deriveChartMeta(
  plan: {
    xField?: string;
    yFields?: string[];
    chartType?: string;
    title?: string;
  } | null | undefined,
  monthlyColumns: string[],
  dataInfo: string,
): ChartMeta | null {
  try {
    // Collect all text clues
    const xFieldStr = plan?.xField ?? '';
    const yFieldsStr = (plan?.yFields ?? []).join(' ');
    const titleStr = plan?.title ?? '';
    const allText = [xFieldStr, yFieldsStr, titleStr, dataInfo, ...monthlyColumns].join(' ');

    // ------- infer xDim -------
    let xDim: ChartMeta['xDim'] | null = null;

    // Check monthly columns first — common pattern for time series
    if (monthlyColumns.length >= 3) {
      const monthPattern = /^\d{4}[-年]\d{1,2}月?$|^(Jan|Feb|Mar|Apr|May|Jun|Jul|Aug|Sep|Oct|Nov|Dec)/i;
      const hasMonthly = monthlyColumns.some((c) => monthPattern.test(c.trim()));
      if (hasMonthly) xDim = 'time';
    }

    // Check xField keywords
    if (!xDim && xFieldStr) {
      for (const [re, dim] of X_DIM_KEYWORDS) {
        if (re.test(xFieldStr)) {
          xDim = dim;
          break;
        }
      }
    }

    // Fallback: scan allText for xDim clues
    if (!xDim) {
      for (const [re, dim] of X_DIM_KEYWORDS) {
        if (re.test(allText)) {
          xDim = dim;
          break;
        }
      }
    }

    // ------- infer yMetric -------
    let yMetric: ChartMeta['yMetric'] | null = null;

    // Check yFields first (most specific)
    if (yFieldsStr) {
      for (const [re, metric] of Y_METRIC_KEYWORDS) {
        if (re.test(yFieldsStr)) {
          yMetric = metric;
          break;
        }
      }
    }

    // Fallback: scan titleStr + dataInfo
    if (!yMetric) {
      const titleAndInfo = `${titleStr} ${dataInfo}`;
      for (const [re, metric] of Y_METRIC_KEYWORDS) {
        if (re.test(titleAndInfo)) {
          yMetric = metric;
          break;
        }
      }
    }

    // If we can't determine either dimension, return null (insufficient clues)
    if (!xDim || !yMetric) return null;

    // ------- infer aggregation + domain -------
    const aggregation = inferAggregation(yFieldsStr || dataInfo);
    const domain = inferDomain(allText);

    return {
      xDim,
      yMetric,
      aggregation,
      domain,
    };
  } catch {
    return null;
  }
}

// ============================================================
// computeDataPattern — deterministic canonical bucket string (spec §2.1)
// ============================================================

/**
 * Compute a deterministic canonical data-pattern string for Tier 2 requests.
 *
 * - RANKING / PROPORTION: topShare bucketed + count bucket
 *   e.g. `ranking:top-share:50-65:n4-8` or `proportion:top-share:65-80:n2-3`
 * - TREND (xDim=time): monotonicity + volatility
 *   e.g. `trend:rising:low`
 * - Empty values → `other` (never throws)
 *
 * @param meta        ChartMeta (for routing to correct family)
 * @param values      Numeric series values
 * @param labels      Parallel string labels (may be empty for TREND)
 * @param chartType   Optional: 'pie'/'PIE' triggers 'proportion:' prefix instead of 'ranking:'
 */
export function computeDataPattern(
  meta: ChartMeta,
  values: number[],
  labels: string[],
  chartType?: string,
): string {
  try {
    if (!values.length) return 'other:empty';

    // TREND family
    if (meta.xDim === 'time') {
      if (values.length < 2) return 'trend:insufficient';
      const mono = monotonicity(values);

      // Volatility: σ/μ at threshold 0.3
      const mean = values.reduce((s, v) => s + v, 0) / values.length;
      let volatility: 'low' | 'high' = 'low';
      if (mean !== 0) {
        const variance = values.reduce((s, v) => s + (v - mean) ** 2, 0) / values.length;
        const cv = Math.sqrt(variance) / Math.abs(mean);
        volatility = cv >= 0.3 ? 'high' : 'low';
      }
      return `trend:${mono}:${volatility}`;
    }

    // RANKING / PROPORTION family
    const isPie = chartType ? chartType.toLowerCase() === 'pie' : false;
    const prefix = isPie ? 'proportion' : 'ranking';

    const positiveValues = values.filter((v) => v > 0);
    if (!positiveValues.length) return `${prefix}:no-data`;

    const total = positiveValues.reduce((s, v) => s + v, 0);
    if (total === 0) return `${prefix}:zero-total`;

    const maxVal = Math.max(...positiveValues);
    const topSharePct = (maxVal / total) * 100;

    // Top-share bucket
    let shareBucket: string;
    if (topSharePct >= 80) {
      shareBucket = '80+';
    } else if (topSharePct >= 65) {
      shareBucket = '65-80';
    } else if (topSharePct >= 50) {
      shareBucket = '50-65';
    } else {
      shareBucket = '0-50';
    }

    // Count bucket
    const n = positiveValues.length;
    let countBucket: string;
    if (n >= 9) {
      countBucket = 'n9+';
    } else if (n >= 4) {
      countBucket = 'n4-8';
    } else {
      countBucket = 'n2-3';
    }

    // Suppress unused labels (may be used for richer patterns in future phases)
    void labels;

    return `${prefix}:top-share:${shareBucket}:${countBucket}`;
  } catch {
    return 'other:error';
  }
}

// ============================================================
// Tier 2 request/response types (mirrors Python ChartInsightRequest)
// ============================================================

interface Tier2Request {
  possible_total_row?: boolean;
  total_indices?: number[];
  chart_type: string;
  x_dim: string;
  y_metric: string;
  aggregation: string;
  domain: string;
  data_pattern: string;
  permission_tier: 'finance_visible' | 'finance_hidden';
  factory_id: string;
  series_values: Array<number | null>;
  series_labels: string[];
  series_unit?: string;
  series_metric?: string;
  data_version?: string;
  dataset_id?: number;
  upload_id?: number;
  business_query_id?: ChartWithMeta['businessQueryId'];
  projected_stack?: boolean;
  stack_series?: Array<{ name: string; values: Array<number | null> }>;
}

interface Tier2ResponseData {
  finding: string;
  implication?: string;
  suggestion?: string;
  source: InsightResult['source'];
  tier: number;
  /** G4: corpus row key for the feedback endpoint */
  input_hash?: string | null;
  cacheHit?: boolean;
  cacheToken?: string;
}

interface Tier2Response {
  success: boolean;
  data: Tier2ResponseData | null;
  code?: string;
}

export function chartFactRequest(
  chart: ChartWithMeta, perms: UserPermissions, factoryId: string, dataVersion?: string,
): Tier2Request | null {
  const { meta, config } = chart;
  if (!meta || chart.pointUnits?.some(unit => unit && unit !== meta.unit)) return null;
  if (hiddenChartMetric(chart, perms)) return null;
  const chartType = (chart.chartType ?? 'bar').toUpperCase();
  const series = config?.series ?? [];
  if (!['PIE', 'LINE', 'BAR', 'COMPARISON'].includes(chartType) || !series[0]?.data?.length) return null;
  const stackGroup = meta.askStack || sharedSeriesStack(series);
  if (series.length > 1 && (chartType === 'PIE' || (stackGroup ? !isAdditive(meta) : !isAskChart(meta)))) return null;
  if (stackGroup && series.some(item =>
    (item.xAxisIndex ?? 0) !== (series[0].xAxisIndex ?? 0)
    || (item.yAxisIndex ?? 0) !== (series[0].yAxisIndex ?? 0)
    || (item.unit ?? meta.unit) !== (series[0].unit ?? meta.unit))) return null;
  // An opaque chart can use the original first series, but only an upload
  // projection that the service can independently reproduce may use a stack total.
  const stacked = Boolean(stackGroup && (chart.datasetId || chart.uploadId) && series.length > 1 && series.length <= 8
    && series.every(item => item.name && item.name.length <= 256));
  let values: Array<number | null>;
  let labels: string[];
  let stackSeries: Tier2Request['stack_series'];
  if (chartType === 'PIE') {
    const slices = extractPieSlices(config);
    if (slices.length !== series[0].data.length || !isAdditive(meta)) return null;
    values = slices.map(slice => slice.value);
    labels = slices.map(slice => slice.label);
  } else {
    labels = categoryLabels(config);
    const measureSeries = stacked ? series : series.slice(0, 1);
    if (stacked) {
      stackSeries = measureSeries.map(item => ({
        name: item.name!, values: labels.map((_, index) => numericAt(item.data?.[index])),
      }));
    }
    values = labels.map((_, index) => {
      const components = measureSeries.map(item => numericAt(item.data?.[index]));
      return components.every(value => value !== null)
        ? components.reduce((total, value) => total + value, 0) : null;
    });
    if (measureSeries.some(item => (item.data?.length ?? 0) > labels.length)) return null;
  }
  if (values.length !== labels.length || !hasDistinctLabels(labels) || !values.some(value => value !== null)) return null;
  return {
    ...(config?.possibleTotalRow === true && {
      possible_total_row: true,
      total_indices: labels.flatMap((label, i) =>
        Array.isArray(config.possibleTotalLabels) && config.possibleTotalLabels.includes(label) ? [i] : []),
    }),
    chart_type: chartType,
    x_dim: meta.xDim,
    y_metric: 'other',
    aggregation: 'unknown',
    domain: meta.domain,
    data_pattern: 'source-required',
    permission_tier: perms.canViewFinance ? 'finance_visible' : 'finance_hidden',
    factory_id: factoryId,
    series_values: values,
    series_labels: labels,
    // B484: 图下文字原来对没有数据源的图一律写「指标」且不带单位; 名称/单位只作显示, 服务端清洗后才用。
    // 单位不单独声明 (series_unit 由服务端核实, 见 chartInsight.spec), 写进显示名: 「日产量（kg）」
    ...((meta.metricName || meta.seriesMetric) && { series_metric: (meta.metricName || meta.seriesMetric) + (meta.unit ? `（${meta.unit}）` : '') }),
    // A materialized dataset is the strongest source attestation.  Preserve it
    // when present; otherwise forward the real upload that produced the chart.
    ...(chart.datasetId ? { dataset_id: chart.datasetId } : chart.uploadId ? { upload_id: chart.uploadId } : {}),
    ...(chart.businessQueryId && { business_query_id: chart.businessQueryId }),
    ...(stackSeries && { projected_stack: true, stack_series: stackSeries }),
    ...(dataVersion !== undefined && { data_version: dataVersion }),
  };
}

export function hiddenChartMetric(chart: ChartWithMeta, perms: UserPermissions): boolean {
  return chart.amountsHidden === true || (!perms.canViewFinance && !chart.datasetId && !chart.businessQueryId);
}

/**
 * The Python SmartBI service URL — mirrors how pythonFetch resolves it.
 * Uses the same env var as common.ts so auth headers and baseURL are consistent.
 */
const PYTHON_SMARTBI_URL =
  typeof import.meta !== 'undefined' && import.meta.env
    ? (import.meta.env.VITE_SMARTBI_URL as string | undefined) ?? '/smartbi-api'
    : '/smartbi-api';

/**
 * Fetch a Tier 2 LLM/template insight from the backend.
 *
 * Posts to POST /api/smartbi/chart-insight (JWT-authenticated via auth header
 * from localStorage, same mechanism as pythonFetch in common.ts).
 *
 * - `factory_id` MUST equal the JWT factoryId — pass the component's prop factoryId.
 * - On success: returns mapped InsightResult (tier:2, source from response).
 * - Returns the API reason for a known empty response or access/service error.
 * - Returns null when the server does not provide a reason.
 * - Never throws to the caller.
 *
 * @param chart      ChartWithMeta (provides meta, config, chartType for request body)
 * @param perms      User permissions (gates permission_tier field)
 * @param factoryId  JWT-matching factory ID (from component prop, NOT derived internally)
 */
export async function fetchTier2Insight(
  chart: ChartWithMeta,
  perms: UserPermissions,
  factoryId: string,
  signal?: AbortSignal,
  rulesOnly = false,
): Promise<InsightResult | { reason: string } | null> {
  if (!chart.meta) return null;
  try {
    const body = chartFactRequest(chart, perms, factoryId);
    if (!body) return null;

    // Auth header — same pattern as getPythonAuthHeaders() in common.ts
    const headers = await getPythonAuthHeaders();

    const response = await fetch(`${PYTHON_SMARTBI_URL}/api/smartbi/chart-insight`, {
      method: 'POST',
      headers,
      credentials: 'include',
      signal,
      body: JSON.stringify(rulesOnly ? { ...body, rules_only: true } : body),
    });

    if (!response.ok) {
      console.warn(`[chart-insight] Tier2 HTTP ${response.status} for factory ${factoryId}`);
      if (response.status === 401) return { reason: 'UNAUTHORIZED' };
      if (response.status === 403) return { reason: 'PERMISSION_DENIED' };
      if (response.status === 503) return { reason: 'SERVICE_UNAVAILABLE' };
      return null;
    }

    const json = (await response.json()) as Tier2Response;

    if (!json.success || !json.data) {
      return typeof json.code === 'string' ? { reason: json.code } : null;
    }

    const d = json.data;
    return {
      finding: d.finding,
      implication: d.implication,
      suggestion: d.suggestion,
      source: d.source,
      tier: 2,
      input_hash: d.input_hash ?? null,  // G4: carry corpus key for feedback
      cacheHit: d.cacheHit,
      cacheToken: d.cacheToken,
    };
  } catch (err) {
    console.warn('[chart-insight] Tier2 fetch failed (honest-null):', err);
    return null;
  }
}

// ============================================================
// G4 — submitInsightFeedback: POST /api/smartbi/insight/feedback
// ============================================================

/**
 * Submit a 👍/👎 vote for a served corpus insight.
 *
 * @param inputHash   The `input_hash` from the InsightResult (corpus row key)
 * @param vote        'up' or 'down'
 * @param factoryId   Must match the JWT factoryId (same as used in fetchTier2Insight)
 * @returns           true on success, false on any error (never throws)
 */
export async function submitInsightFeedback(
  inputHash: string,
  vote: 'up' | 'down',
  factoryId: string,
  cacheToken?: string,
): Promise<boolean> {
  try {
    const headers = await getPythonAuthHeaders();

    const response = await fetch(`${PYTHON_SMARTBI_URL}/api/smartbi/insight/feedback`, {
      method: 'POST',
      headers,
      credentials: 'include',
      body: JSON.stringify({ input_hash: inputHash, vote, factory_id: factoryId, cache_token: cacheToken }),
    });

    if (!response.ok) {
      console.warn(`[insight-feedback] HTTP ${response.status} for vote=${vote}`);
      return false;
    }
    const json = await response.json();
    return json?.success === true;
  } catch (err) {
    console.warn('[insight-feedback] submitFeedback failed:', err);
    return false;
  }
}
