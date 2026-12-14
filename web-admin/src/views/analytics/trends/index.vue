<script setup lang="ts">
import { CS_TOKENS } from '@/styles/csTokens';
import { ref, computed, onMounted, onUnmounted, watch, nextTick } from 'vue';
import { useAuthStore } from '@/store/modules/auth';
import { usePermissionStore } from '@/store/modules/permission';
import { get } from '@/api/request';
import { ElMessage } from 'element-plus';
import echarts from '@/utils/echarts';
import { pythonFetch, PYTHON_LLM_TIMEOUT_MS } from '@/api/smartbi/common';
import { buildFactoryTrendSeries } from './factoryTrendSeries';
import { getDailyTrend, type DailyTrend } from '@/api/smartbi/gold';
import { getGoldDataRange } from '@/api/smartbi/dataRange';
import { resolveAllHistoryRange } from '@/views/smart-bi/analysisDefaults';
// chart-insight: LINE×(production/quality/gold-revenue/gold-bundle-revenue) + BAR×(cost/ww) wired
import ChartInsight from '@/views/smart-bi/components/ChartInsight.vue';
import { useChartInsight } from '@/composables/useChartInsight';
import type { ChartWithMeta } from '@/views/smart-bi/components/chartInsight';
import {
  goldTrendBundleToViewModel,
  type GoldTrendBundlePayload,
  type TrendBundleViewModel,
} from './goldTrendBundle';
// Day 9 数据织网 Sub-Project A: capability-driven card visibility
import { useCapability } from '@/composables/useCapability';
import CapabilityGate from '@/components/CapabilityGate.vue';
import UnlockMoreCTA from '@/components/UnlockMoreCTA.vue';
import { toDateString } from '@/utils/dateFormat';
import { i18n } from '@/i18n';
import { I18nT } from 'vue-i18n';

const { t } = i18n.global;

const { fetchCapability } = useCapability();

const authStore = useAuthStore();
const permissionStore = usePermissionStore();
const factoryId = computed(() => authStore.factoryId);
const canViewPrice = computed(() => permissionStore.canViewPrice);
// Apr 24 2026 UX P1-11: restaurant tenants have no production/quality/cost
// tracking — don't show the 3 zero-value charts for them. Gold POS trend
// card above is the relevant content; legacy charts only matter for
// manufacturing tenants (type=FACTORY).
const isRestaurantTenant = computed(() => authStore.factoryType === 'RESTAURANT');

const loading = ref(false);
// WS4 #12: 默认"全部历史" (而非近7天) — 餐饮 POS 趋势第一眼即看到完整历史曲线。
const selectedPeriod = ref('all');

// ── chart-insight reactive sources ──────────────────────────────────────────
// Each ref is updated inside the corresponding chart-update function so that
// useChartInsight's watcher picks up new data and re-evaluates Tier1/Tier2.
const productionChartData = ref<ChartWithMeta | null>(null); // LINE TREND factory
const qualityChartData    = ref<ChartWithMeta | null>(null); // LINE TREND factory (pct)
const costChartData       = ref<ChartWithMeta | null>(null); // BAR  RANKING factory
const goldRevChartData    = ref<ChartWithMeta | null>(null); // LINE TREND restaurant (revenue)
const goldBundleRevData   = ref<ChartWithMeta | null>(null); // LINE TREND restaurant (revenue)
const goldBundleWwData    = ref<ChartWithMeta | null>(null); // BAR  RANKING restaurant (revenue)

// perms: use canViewPrice as the finance gate (revenue/cost metrics gate on price view)
const trendsPerms = computed(() => ({ canViewFinance: canViewPrice.value }));

const { insight: productionInsight, loading: productionInsightLoading } = useChartInsight(
  () => productionChartData.value ? { chart: productionChartData.value } : null,
  () => trendsPerms.value,
  { factoryId: () => factoryId.value ?? '' },
);
const { insight: qualityInsight, loading: qualityInsightLoading } = useChartInsight(
  () => qualityChartData.value ? { chart: qualityChartData.value } : null,
  () => trendsPerms.value,
  { factoryId: () => factoryId.value ?? '' },
);
const { insight: costInsight, loading: costInsightLoading } = useChartInsight(
  () => costChartData.value ? { chart: costChartData.value } : null,
  () => trendsPerms.value,
  { factoryId: () => factoryId.value ?? '' },
);
const { insight: goldRevInsight, loading: goldRevInsightLoading } = useChartInsight(
  () => goldRevChartData.value ? { chart: goldRevChartData.value } : null,
  () => trendsPerms.value,
  { factoryId: () => factoryId.value ?? '' },
);
const { insight: goldBundleRevInsight, loading: goldBundleRevInsightLoading } = useChartInsight(
  () => goldBundleRevData.value ? { chart: goldBundleRevData.value } : null,
  () => trendsPerms.value,
  { factoryId: () => factoryId.value ?? '' },
);
const { insight: goldBundleWwInsight, loading: goldBundleWwInsightLoading } = useChartInsight(
  () => goldBundleWwData.value ? { chart: goldBundleWwData.value } : null,
  () => trendsPerms.value,
  { factoryId: () => factoryId.value ?? '' },
);

// 趋势数据
const trendData = ref({
  productionTrend: [] as { date: string; value: number }[],
  qualityTrend: [] as { date: string; value: number }[],
  costTrend: [] as { date: string; value: number }[],
  materialTrend: [] as { date: string; value: number }[],
  equipmentTrend: [] as { date: string; value: number }[]
});

// 图表实例
let productionChart: echarts.ECharts | null = null;
let qualityChart: echarts.ECharts | null = null;
let costChart: echarts.ECharts | null = null;
let resizeRaf = 0;

const periodOptions = computed(() => [
  { label: t('common.bizHub.indicator.periodAll'), value: 'all' },
  { label: t('common.trends.lastDays', { days: 7 }), value: 'week' },
  { label: t('common.trends.lastDays', { days: 30 }), value: 'month' },
  { label: t('common.trends.lastDays', { days: 90 }), value: 'quarter' },
  { label: t('common.trends.year', { year: 2025 }), value: 'y2025' },
  { label: t('common.trends.year', { year: 2024 }), value: 'y2024' },
]);

// Apr 21 2026: detect empty state to show CTA pointing users to AI 问答
// for POS/sales data (this page is only for production-batch sourced
// metrics; empty for factories without 生产批次).
const isEmptyAll = computed(() => {
  const arrs = [
    trendData.value.productionTrend,
    trendData.value.qualityTrend,
    trendData.value.costTrend,
  ];
  return arrs.every(a => {
    if (!Array.isArray(a) || a.length === 0) return true;
    return a.every((d: Record<string, unknown>) => {
      const v = Number((d as { value?: unknown }).value ?? 0);
      return !Number.isFinite(v) || v === 0;
    });
  });
});

let resizeObserver: ResizeObserver | null = null;

// v1.2 Week 9 Gold flip (趋势): restaurant tenants see POS-derived
// revenue+orders trend backed by /gold/daily-trend. Manufacturing tenants
// get empty points → the section hides and legacy production charts show.
const goldTrend = ref<(DailyTrend & { amountsHidden?: boolean }) | null>(null);
const goldDailyAmountsHidden = computed(() => goldTrend.value?.amountsHidden === true);
let goldRevenueChart: echarts.ECharts | null = null;
// Apr 24 Plan C Phase 8: second-axis metric toggle. Data already in /gold/daily-trend
// — 3 fields per point: revenue, bill_count, avg_bill_value.
type TrendMetric = 'bills' | 'avg';
const TREND_METRIC_KEY = 'trends.secondMetric.v1';
const trendSecondMetric = ref<TrendMetric>(
  (() => {
    try { const v = localStorage.getItem(TREND_METRIC_KEY); return (v === 'avg' || v === 'bills') ? v : 'bills'; }
    catch { return 'bills'; }
  })()
);
watch(trendSecondMetric, (v) => {
  try { localStorage.setItem(TREND_METRIC_KEY, v); } catch { /* quota/privacy mode */ }
});

function _periodToDateRange(period: string): [string, string] {
  const iso = (d: Date): string => toDateString(d);
  if (period === 'y2025') return ['2025-01-01', '2025-12-31'];
  if (period === 'y2024') return ['2024-01-01', '2024-12-31'];
  const end = new Date();
  const start = new Date();
  const days = period === 'week' ? 7 : period === 'quarter' ? 90 : 30;
  start.setDate(start.getDate() - (days - 1));
  return [iso(start), iso(end)];
}

// WS4 #12: 'all' = 全部历史 — 探 gold 数据窗拿真实 [min, max]; 失败回落宽窗。
async function _resolvePrimaryRange(period: string): Promise<[string, string]> {
  if (period === 'all') {
    try {
      const probe = factoryId.value ? await getGoldDataRange(factoryId.value) : null;
      return resolveAllHistoryRange(probe);
    } catch {
      return resolveAllHistoryRange(null);
    }
  }
  return _periodToDateRange(period);
}

// Auto-fallback label shown when Gold chart falls back to a prior range.
// Rebuild labels from dates so old cached translations cannot leak across locales.
const fallbackRange = ref<{ s: string; e: string } | null>(null);
const goldTrendFallbackLabel = computed(() => {
  const range = fallbackRange.value;
  if (!range) return '';
  const year = range.s.slice(0, 4);
  return range.s === `${year}-01-01` && range.e === `${year}-12-31`
    ? t('common.trends.year', { year })
    : t('common.trends.lastDays', { days: 90 });
});

// WS4b #12: restaurant tenants' MAIN trend now renders from the gold
// /api/smartbi/gold/trend-bundle (all history) — a monthly (or daily fallback)
// revenue line + a weekday-vs-weekend average comparison. This supersedes the
// old "需上传含 date 的数据" CapabilityGate placeholder + stale upload-template
// 评分趋势 cards. Gold aggregation needs NO upload-capability check.
const goldBundle = ref<TrendBundleViewModel | null>(null);
const goldBundleLoading = ref(false);
/** 后端按价格权限去掉了营收: 说明权限, 不提示去上传 */
const goldAmountsHidden = ref(false);
let goldBundleRevenueChart: echarts.ECharts | null = null;
let goldBundleWwChart: echarts.ECharts | null = null;

async function loadGoldBundle() {
  // Only restaurant tenants with price-view get the gold POS revenue bundle;
  // manufacturing tenants keep the production/quality/cost charts below, and
  // non-price-view restaurant roles get RBAC-nulled revenue (don't fetch/show).
  if (!isRestaurantTenant.value || !canViewPrice.value || !factoryId.value) {
    goldBundle.value = null;
    return;
  }
  goldBundleLoading.value = true;
  goldAmountsHidden.value = false;
  try {
    // Omit start/end = all history (gold _parse_range treats missing bounds as open).
    const res = await pythonFetch(
      `/api/smartbi/gold/trend-bundle?factory_id=${factoryId.value}`,
      { timeoutMs: PYTHON_LLM_TIMEOUT_MS },
    ) as (GoldTrendBundlePayload & { success?: boolean; message?: string });
    // Defensive: honour an explicit envelope failure flag if a future endpoint adopts it.
    if (res && (res as { success?: boolean }).success === false) {
      goldBundle.value = null;
      return;
    }
    goldAmountsHidden.value = res?.amountsHidden === true;
    goldBundle.value = goldTrendBundleToViewModel(res);
    updateGoldBundleCharts();
  } catch (e) {
    // Honest empty on failure — show empty state, not a stale/fake chart.
    console.error('[trends] gold trend-bundle load failed:', e);
    goldBundle.value = null;
  } finally {
    goldBundleLoading.value = false;
  }
}

async function updateGoldBundleCharts(labelsOnly = false) {
  const vm = goldBundle.value;
  if (!vm) return;
  // The chart DOM nodes render only after goldBundle is set (v-show card +
  // v-if ww col) — wait a tick, then lazily init any chart whose element now
  // exists but hasn't been initialized yet.
  await nextTick();
  if (!goldBundleRevenueChart) {
    const el = document.getElementById('gold-bundle-revenue-chart');
    if (el) goldBundleRevenueChart = echarts.init(el, 'cretas');
  }
  if (!goldBundleWwChart) {
    const el = document.getElementById('gold-bundle-ww-chart');
    if (el) goldBundleWwChart = echarts.init(el, 'cretas');
  }

  const fmtRevenue = (value: unknown) => {
    if (typeof value !== 'number' || !Number.isFinite(value)) return '—';
    return value >= 10000
      ? `¥${(value / 10000).toFixed(2)}${t('common.ask.tenThousandUnit')}`
      : `¥${value.toLocaleString('zh-CN', { maximumFractionDigits: 0 })}`;
  };

  if (goldBundleRevenueChart) {
    const granLabel = vm.granularity === 'monthly' ? '按月' : '按日';
    const option = {
      title: { text: `${t('common.trends.pos')} · ${vm.granularity === 'monthly' ? t('common.trends.monthly') : t('common.trends.daily')} (Gold)`, left: 'center', textStyle: { fontSize: 14 } },
      tooltip: {
        trigger: 'axis', confine: true,
        formatter: (params: Array<{ value: unknown; axisValue: string; marker: string }>) => {
          if (!Array.isArray(params) || params.length === 0) return '';
          const p = params[0];
          return `${p.axisValue}<br/>${p.marker} ${t('common.trends.revenue')}: ${fmtRevenue(p.value)}`;
        },
      },
      grid: { top: 50, left: 60, right: 30, bottom: 60 },
      xAxis: {
        type: 'category',
        data: vm.categories,
        // Rotate + auto-thin labels so a long (daily-fallback) series doesn't
        // pile labels into an unreadable wall.
        axisLabel: { rotate: vm.categories.length > 12 ? 40 : 0, interval: 'auto' },
      },
      yAxis: {
        type: 'value', name: t('common.trends.revenue'),
        axisLabel: { formatter: (v: number) => v >= 10000 ? `${(v / 10000).toFixed(1)}${t('common.ask.tenThousandUnit')}` : String(v) },
      },
      series: [{
        name: t('common.trends.revenue'),
        type: 'line',
        smooth: true,
        areaStyle: { opacity: 0.3 },
        itemStyle: { color: '#67C23A' },
        data: vm.revenue,
      }],
    };
    goldBundleRevenueChart.setOption(option, true);
    // chart-insight: update reactive source (LINE TREND restaurant revenue)
    if (!labelsOnly) goldBundleRevData.value = {
      chartType: 'line',
      title: `POS 营收趋势 · ${granLabel} (Gold)`,
      meta: { xDim: 'time', yMetric: 'revenue', aggregation: granLabel.includes('月') ? 'avg' : 'sum', domain: 'restaurant' },
      config: {
        xAxis: { data: vm.categories },
        series: [{ type: 'line', data: vm.revenue }],
      },
    };
  }

  if (goldBundleWwChart) {
    const ww = vm.weekdayWeekend;
    const wwData = ww
      ? [
          { value: ww.weekdayAvg, itemStyle: { color: CS_TOKENS.primary } },
          { value: ww.weekendAvg, itemStyle: { color: '#E6A23C' } },
        ]
      : [];
    goldBundleWwChart.setOption({
      title: { text: t('common.trends.comparison'), left: 'center', textStyle: { fontSize: 14 } },
      tooltip: {
        trigger: 'axis', confine: true, axisPointer: { type: 'shadow' },
        formatter: (params: Array<{ value: unknown; name: string; marker: string }>) => {
          if (!Array.isArray(params) || params.length === 0) return '';
          const p = params[0];
          return `${p.name}<br/>${p.marker} ${t('common.trends.dailyRevenue')}: ${fmtRevenue(p.value)}`;
        },
      },
      grid: { top: 50, left: 60, right: 30, bottom: 40 },
      xAxis: { type: 'category', data: [t('common.trends.weekdays'), t('common.trends.weekends')] },
      yAxis: {
        type: 'value', name: t('common.trends.dailyRevenue'),
        axisLabel: { formatter: (v: number) => v >= 10000 ? `${(v / 10000).toFixed(1)}${t('common.ask.tenThousandUnit')}` : String(v) },
      },
      series: [{
        name: t('common.trends.dailyRevenue'),
        type: 'bar',
        barWidth: '45%',
        data: wwData,
        label: { show: true, position: 'top', formatter: (p: { value: unknown }) => fmtRevenue(p.value) },
      }],
    }, true);
    // chart-insight: update reactive source (BAR RANKING restaurant revenue)
    if (!labelsOnly) goldBundleWwData.value = {
      chartType: 'bar',
      title: '工作日 vs 周末 · 日均营收',
      meta: { xDim: 'category', yMetric: 'revenue', aggregation: 'avg', domain: 'restaurant' },
      config: {
        xAxis: { data: ['工作日', '周末'] },
        series: [{ type: 'bar', data: ww ? [ww.weekdayAvg, ww.weekendAvg] : [] }],
      },
    };
  }
}

// Apr 25 2026 UX P3 (C-3): 365-day daily granularity creates "noise wall".
// Auto-aggregate to weekly (90-365 days) or monthly (>365 days). Granularity
// tag in card header tells user data is summarized, not raw daily.
type TrendGranularity = 'daily' | 'weekly' | 'monthly';
type TrendPoint = Omit<DailyTrend['points'][number], 'revenue'> & { revenue: number | null };
const trendGranularity = ref<TrendGranularity>('daily');

function aggregatePoints(points: TrendPoint[]): { points: TrendPoint[]; granularity: TrendGranularity } {
  if (!points || points.length === 0) return { points, granularity: 'daily' };
  if (points.length <= 90) return { points, granularity: 'daily' };

  const granularity: TrendGranularity = points.length <= 365 ? 'weekly' : 'monthly';
  const buckets = new Map<string, TrendPoint[]>();

  for (const p of points) {
    const d = new Date(p.date);
    if (isNaN(d.getTime())) continue;
    let key: string;
    if (granularity === 'weekly') {
      // ISO week bucket: Monday-aligned, label = Monday's YYYY-MM-DD
      const day = d.getDay() || 7; // Sunday = 7
      const monday = new Date(d);
      monday.setDate(d.getDate() - day + 1);
      key = toDateString(monday);
    } else {
      key = `${d.getFullYear()}-${String(d.getMonth() + 1).padStart(2, '0')}`;
    }
    if (!buckets.has(key)) buckets.set(key, []);
    buckets.get(key)!.push(p);
  }

  const aggregated: TrendPoint[] = Array.from(buckets.entries())
    .sort((a, b) => a[0].localeCompare(b[0]))
    .map(([date, pts]) => {
      const revenueSum = pts.reduce<number | null>((sum, p) =>
        sum == null || p.revenue == null ? null : sum + p.revenue, 0);
      const billCountSum = pts.reduce((s, p) => s + (Number(p.billCount) || 0), 0);
      // avg bill value = sum revenue / sum bills (correct weighted avg, not mean of means)
      const avgBillValue = revenueSum != null && billCountSum > 0 ? revenueSum / billCountSum : null;
      return { date, revenue: revenueSum, billCount: billCountSum, avgBillValue };
    });

  return { points: aggregated, granularity };
}

// Apr 25 2026 UX P2 (C-3): banner must explicitly name BOTH the originally
// requested range and the actual range being shown, otherwise user thinks
// they are seeing data for the period the dropdown says (e.g. picks 2024全年
// but chart shows 2025 data with only "已显示 2025全年" hint).
const selectedPeriodLabel = computed(() => {
  const opt = periodOptions.value.find(o => o.value === selectedPeriod.value);
  return opt ? opt.label : selectedPeriod.value;
});

async function loadGoldTrend() {
  if (!factoryId.value) return;
  // P1-14 perf: cache last-found non-empty range per factory in localStorage
  // so subsequent visits skip the serial empty-range fallback ladder (~700ms).
  // Primary range is still tried first; cached fallback used only when primary empty.
  const iso = (d: Date): string => toDateString(d);
  const y = new Date().getFullYear();
  const primary = await _resolvePrimaryRange(selectedPeriod.value);
  const cacheKey = `goldTrend.lastRange.${factoryId.value}`;
  const cached = (() => {
    try { return JSON.parse(localStorage.getItem(cacheKey) || 'null') as { s: string; e: string } | null; }
    catch { return null; }
  })();

  // 1. Always try user's primary selection first
  try {
    const resp = await getDailyTrend({ factoryId: factoryId.value, startDate: primary[0], endDate: primary[1] });
    if (resp && resp.points && resp.points.length > 0) {
      goldTrend.value = resp;
      fallbackRange.value = null;
      updateGoldChart();
      return;
    }
  } catch { /* fall through */ }

  // 2. If cache has a known-good range, try it next (skip empty intermediates)
  if (cached && (cached.s !== primary[0] || cached.e !== primary[1])) {
    try {
      const resp = await getDailyTrend({ factoryId: factoryId.value, startDate: cached.s, endDate: cached.e });
      if (resp && resp.points && resp.points.length > 0) {
        goldTrend.value = resp;
        fallbackRange.value = cached;
        updateGoldChart();
        return;
      }
    } catch { /* fall through */ }
  }

  // 3. Standard fallback ladder (also populates cache)
  const fallbackChain: Array<[string, string]> = [
    (() => { const e = new Date(); const s = new Date(); s.setDate(s.getDate() - 89); return [iso(s), iso(e)] as [string, string]; })(),
    [`${y - 1}-01-01`, `${y - 1}-12-31`],
    [`${y - 2}-01-01`, `${y - 2}-12-31`],
  ];
  for (const [s, e] of fallbackChain) {
    try {
      const resp = await getDailyTrend({ factoryId: factoryId.value, startDate: s, endDate: e });
      if (resp && resp.points && resp.points.length > 0) {
        goldTrend.value = resp;
        fallbackRange.value = { s, e };
        updateGoldChart();
        try { localStorage.setItem(cacheKey, JSON.stringify({ s, e })); } catch { /* quota/privacy mode ignore */ }
        return;
      }
    } catch { /* try next */ }
  }
  goldTrend.value = null;
  fallbackRange.value = null;
}

function updateGoldChart(labelsOnly = false) {
  if (!goldRevenueChart || !goldTrend.value || goldDailyAmountsHidden.value) return;
  // Apr 25 UX P3: aggregate weekly/monthly when range too dense for daily display
  const agg = aggregatePoints(goldTrend.value.points);
  trendGranularity.value = agg.granularity;
  const pts = agg.points;
  const secondMetric = trendSecondMetric.value;
  const secondMeta = secondMetric === 'bills'
    ? { name: t('common.trends.orders'), color: '#E6A23C', data: pts.map(p => p.billCount), unit: '' }
    : { name: t('common.trends.average'), color: CS_TOKENS.primary, data: pts.map(p => p.avgBillValue ?? null), unit: t('common.trends.currency') };
  // Series-aware tooltip: 营收 always gets ¥ + thousands + 万; second metric
  // formats per its nature (整数 for bills, 2-decimal ¥ for avg).
  const fmtRevenue = (v: number) => v >= 10000 ? `¥${(v / 10000).toFixed(2)}${t('common.ask.tenThousandUnit')}` : `¥${v.toLocaleString('zh-CN', { maximumFractionDigits: 0 })}`;
  const fmtSecond = secondMetric === 'bills'
    ? (v: number) => String(Math.round(v))
    : (v: number) => `¥${v.toFixed(2)}`;
  const granularitySuffix = agg.granularity === 'weekly' ? ' · 按周' : agg.granularity === 'monthly' ? ' · 按月' : '';
  const displaySuffix = agg.granularity === 'weekly' ? ` · ${t('common.trends.weekly')}`
    : agg.granularity === 'monthly' ? ` · ${t('common.trends.monthly')}` : '';
  const revenueData = pts.map(p => p.revenue ?? null);
  goldRevenueChart.setOption({
    title: { text: `${t('common.trends.pos')} (Gold)${displaySuffix}`, left: 'center', textStyle: { fontSize: 14 } },
    tooltip: {
      trigger: 'axis', confine: true,
      formatter: (params: Array<{ seriesName: string; value: unknown; axisValue: string; marker: string }>) => {
        if (!Array.isArray(params) || params.length === 0) return '';
        const lines = [params[0].axisValue];
        for (const p of params) {
          const formatted = typeof p.value === 'number' && Number.isFinite(p.value)
            ? (p.seriesName === t('common.trends.revenue') ? fmtRevenue(p.value) : fmtSecond(p.value))
            : '—';
          lines.push(`${p.marker} ${p.seriesName}: ${formatted}`);
        }
        return lines.join('<br/>');
      },
    },
    legend: { data: [t('common.trends.revenue'), secondMeta.name], top: 24 },
    grid: { top: 60, left: 60, right: 60, bottom: 40 },
    xAxis: { type: 'category', data: pts.map(p => p.date) },
    yAxis: [
      { type: 'value', name: t('common.trends.revenue'), axisLabel: { formatter: (v: number) => v >= 10000 ? `${(v / 10000).toFixed(1)}${t('common.ask.tenThousandUnit')}` : String(v) } },
      { type: 'value', name: secondMeta.name + (secondMeta.unit ? `(${secondMeta.unit})` : '') },
    ],
    series: [
      {
        name: t('common.trends.revenue'),
        type: 'line',
        smooth: true,
        areaStyle: { opacity: 0.3 },
        itemStyle: { color: '#67C23A' },
        data: revenueData,
      },
      {
        name: secondMeta.name,
        type: 'line',
        yAxisIndex: 1,
        smooth: true,
        itemStyle: { color: secondMeta.color },
        data: secondMeta.data,
      },
    ],
  }, true);
  // chart-insight: update reactive source (LINE TREND restaurant revenue gold daily)
  if (!labelsOnly) goldRevChartData.value = {
    chartType: 'line',
    title: `POS 营收趋势 (Gold)${granularitySuffix}`,
    meta: {
      xDim: 'time',
      yMetric: 'revenue',
      aggregation: agg.granularity === 'monthly' ? 'avg' : agg.granularity === 'weekly' ? 'sum' : 'sum',
      domain: 'restaurant',
    },
    config: {
      xAxis: { data: pts.map(p => p.date) },
      series: [{ type: 'line', data: revenueData }],
    },
  };
}

function onTrendMetricChange() {
  updateGoldChart();
}

onMounted(() => {
  // Day 9 数据织网 Sub-Project A: prime capability cache (fire-and-forget,
  // useCapability handles errors and is fail-open).
  fetchCapability();
  loadTrendData();
  loadGoldTrend();
  loadGoldBundle();
  initCharts();
  const goldEl = document.getElementById('gold-revenue-chart');
  if (goldEl) {
    goldRevenueChart = echarts.init(goldEl, 'cretas');
    updateGoldChart();
  }
  // WS4b #12: restaurant gold trend-bundle charts (revenue + weekday/weekend)
  // are lazily initialized inside updateGoldBundleCharts() once goldBundle data
  // arrives (the ww col uses v-if, so its DOM node doesn't exist at mount).
  if (goldBundle.value) {
    updateGoldBundleCharts();
  }
  if (typeof ResizeObserver !== 'undefined') {
    resizeObserver = new ResizeObserver(handleResize);
    document.querySelectorAll('.chart').forEach(el => resizeObserver!.observe(el));
  }
  window.addEventListener('resize', handleResize);
});

// ECharts holds static strings. Repaint from existing data without publishing new insight inputs.
watch(i18n.global.locale, () => {
  updateCharts(true);
  updateGoldChart(true);
  void updateGoldBundleCharts(true);
});

watch(selectedPeriod, () => {
  loadTrendData();
  loadGoldTrend();
  // gold trend-bundle is always all-history (period-independent) — reload only
  // to recover from a transient earlier failure.
  if (isRestaurantTenant.value && !goldBundle.value) loadGoldBundle();
});

async function loadTrendData() {
  if (!factoryId.value) return;
  loading.value = true;
  try {
    // 工厂生产趋势 (Java reports) 仅认 week/month/quarter/year; 'all' (全部历史) 映射到 year
    // 作其最宽窗。餐饮 POS 趋势 (loadGoldTrend) 才真正按 gold 数据窗取全部历史。
    const javaPeriod = selectedPeriod.value === 'all' ? 'year' : selectedPeriod.value;
    const response = await get(`/${factoryId.value}/reports/dashboard/trends`, {
      params: { period: javaPeriod }
    });
    if (response.success && response.data) {
      trendData.value = response.data;
      updateCharts();
    } else if (response.success === false) {
      ElMessage.error(response.message || t('common.trends.loadError'));
    }
  } catch (error) {
    console.error('加载趋势数据失败:', error);
    ElMessage.error(t('common.trends.retry'));
  } finally {
    loading.value = false;
  }
}

function initCharts() {
  const productionEl = document.getElementById('production-chart');
  const qualityEl = document.getElementById('quality-chart');
  const costEl = document.getElementById('cost-chart');

  if (productionEl) {
    productionChart = echarts.init(productionEl, 'cretas');
  }
  if (qualityEl) {
    qualityChart = echarts.init(qualityEl, 'cretas');
  }
  if (costEl) {
    costChart = echarts.init(costEl, 'cretas');
  }
}

// 三张图各自有没有读数: 没有读数显示空状态说明, 不画空坐标轴 (B484)
const productionEmpty = ref(false);
const qualityEmpty = ref(false);
const costEmpty = ref(false);

function updateCharts(labelsOnly = false) {
  // 缺期不补零: 没有记录的日子该点为 null (断开), 横轴只覆盖有记录的区间
  const series = buildFactoryTrendSeries(trendData.value);
  const xData = series.dates;
  productionEmpty.value = !series.hasProduction;
  qualityEmpty.value = !series.hasQuality;
  costEmpty.value = !series.hasCost;

  // 生产趋势图
  if (productionChart) {
    const yData = series.production;
    productionChart.setOption({
      title: { text: t('common.trends.production'), left: 'center' },
      tooltip: { trigger: 'axis', confine: true },
      xAxis: { type: 'category', data: xData },
      yAxis: { type: 'value', name: `${t('common.bizHub.trend.dailyOutput')} (kg)` },
      series: [{
        name: t('common.bizHub.trend.dailyOutput'),
        type: 'line',
        smooth: true,
        connectNulls: false,
        data: yData,
        areaStyle: { opacity: 0.3 },
        itemStyle: { color: CS_TOKENS.primary }
      }]
    }, true);
    // chart-insight: LINE TREND factory quantity
    if (!labelsOnly) productionChartData.value = series.hasProduction ? {
      chartType: 'line',
      title: '生产趋势',
      meta: {
        xDim: 'time', yMetric: 'quantity', aggregation: 'sum', domain: 'factory', unit: 'kg',
        get seriesMetric() { return i18n.global.t('common.bizHub.trend.dailyOutput'); },
      },
      config: {
        xAxis: { data: xData },
        series: [{ type: 'line', data: yData }],
      },
    } : null;
  }

  // 质量趋势图
  if (qualityChart) {
    const yData = series.quality;
    qualityChart.setOption({
      title: { text: t('common.trends.quality'), left: 'center' },
      tooltip: { trigger: 'axis', confine: true, formatter: '{b}: {c}%' },
      xAxis: { type: 'category', data: xData },
      yAxis: { type: 'value', name: `${t('common.analyticsHome.passRate')} (%)`, max: 100 },
      series: [{
        name: t('common.analyticsHome.passRate'),
        type: 'line',
        smooth: true,
        connectNulls: false,
        data: yData,
        areaStyle: { opacity: 0.3 },
        itemStyle: { color: '#67C23A' }
      }]
    }, true);
    // chart-insight: LINE TREND factory pct
    if (!labelsOnly) qualityChartData.value = series.hasQuality ? {
      chartType: 'line',
      title: '质量趋势',
      meta: {
        xDim: 'time', yMetric: 'pct', aggregation: 'avg', domain: 'factory', unit: '%',
        get seriesMetric() { return i18n.global.t('common.analyticsHome.passRate'); },
      },
      config: {
        xAxis: { data: xData },
        series: [{ type: 'line', data: yData }],
      },
    } : null;
  }

  // 成本趋势图
  if (costChart) {
    const yData = series.cost;
    costChart.setOption({
      title: { text: t('common.trends.cost'), left: 'center' },
      tooltip: { trigger: 'axis', confine: true },
      xAxis: { type: 'category', data: xData },
      yAxis: { type: 'value', name: t('common.trends.costAxis') },
      series: [{
        name: t('common.trends.totalCost'),
        type: 'bar',
        data: yData,
        itemStyle: { color: '#E6A23C' }
      }]
    }, true);
    // chart-insight: BAR RANKING factory cost
    if (!labelsOnly) costChartData.value = series.hasCost ? {
      chartType: 'bar',
      title: '成本趋势',
      meta: {
        xDim: 'category', yMetric: 'cost', aggregation: 'sum', domain: 'factory', unit: '元',
        get seriesMetric() { return i18n.global.t('common.bizHub.trend.dailyCost'); },
      },
      config: {
        xAxis: { data: xData },
        series: [{ type: 'bar', data: yData }],
      },
    } : null;
  }
  // 图表容器从隐藏变显示后需要重新量尺寸
  void nextTick(() => { productionChart?.resize(); qualityChart?.resize(); costChart?.resize(); });
}

function handleResize() {
  if (resizeRaf) return;
  resizeRaf = requestAnimationFrame(() => {
    resizeRaf = 0;
    productionChart?.resize();
    qualityChart?.resize();
    costChart?.resize();
    goldRevenueChart?.resize();
    goldBundleRevenueChart?.resize();
    goldBundleWwChart?.resize();
  });
}

function handleRefresh() {
  loadTrendData();
  loadGoldTrend();
  loadGoldBundle();
}

onUnmounted(() => {
  resizeObserver?.disconnect();
  if (resizeRaf) cancelAnimationFrame(resizeRaf);
  window.removeEventListener('resize', handleResize);
  productionChart?.dispose();
  qualityChart?.dispose();
  costChart?.dispose();
  goldRevenueChart?.dispose();
  goldBundleRevenueChart?.dispose();
  goldBundleWwChart?.dispose();
  productionChart = null;
  qualityChart = null;
  goldRevenueChart = null;
  costChart = null;
  goldBundleRevenueChart = null;
  goldBundleWwChart = null;
});
</script>

<template>
  <div class="trends-page">
    <div class="page-header">
      <div class="header-left">
        <el-breadcrumb separator="/">
          <el-breadcrumb-item :to="{ path: '/analytics' }">{{ t('nav.menu.data_analytics') }}</el-breadcrumb-item>
          <el-breadcrumb-item>{{ t('common.analyticsHome.trendTitle') }}</el-breadcrumb-item>
        </el-breadcrumb>
        <h1>{{ t('common.analyticsHome.trendTitle') }}</h1>
      </div>
      <div class="header-right">
        <el-select v-model="selectedPeriod" style="width: 160px; margin-right: 12px;">
          <el-option v-for="opt in periodOptions" :key="opt.value" :label="opt.label" :value="opt.value" />
        </el-select>
        <el-button type="primary" @click="handleRefresh">{{ t('common.templateGrid.refresh') }}</el-button>
      </div>
    </div>

    <el-alert
      v-if="isEmptyAll && !goldTrend && !isRestaurantTenant"
      type="info"
      :closable="false"
      show-icon
      style="margin-bottom: 16px;"
    >
      <template #title>
        <I18nT keypath="common.trends.empty" :i18n="i18n.global">
          <template #batches>
            <el-link type="primary" href="/production/batches" underline="never">{{ t('common.trends.batches') }}</el-link>
          </template>
          <template #query>
            <el-link type="primary" href="/smart-bi/query" underline="never">{{ t('common.trends.query') }}</el-link>
          </template>
        </I18nT>
      </template>
    </el-alert>

    <!-- WS4b #12: restaurant tenants' MAIN trend = gold /trend-bundle (all
         history). Monthly (or daily fallback) revenue line + weekday/weekend
         day-average comparison. Supersedes the old "需上传含 date 的数据"
         CapabilityGate placeholder + stale upload-template 评分趋势 cards.
         Gold aggregation needs NO upload-capability check. Revenue is a
         price-view metric → gate on canViewPrice (non-price roles get RBAC
         -nulled revenue from the backend, so an all-zero chart would mislead). -->
    <template v-if="isRestaurantTenant && canViewPrice">
      <el-card
        v-show="goldBundle"
        class="chart-card gold-trend-card"
        style="margin-bottom: 16px; border-top: 3px solid #67C23A;"
        v-loading="goldBundleLoading"
      >
        <template #header>
          <div style="display: flex; align-items: center; gap: 8px; font-weight: 600; flex-wrap: wrap;">
            <span>{{ t('common.trends.pos') }}</span>
            <el-tag size="small" type="success">Gold · trend_bundle</el-tag>
            <el-tag v-if="goldBundle" size="small" type="info" effect="plain">
              {{ goldBundle.granularity === 'monthly' ? t('common.trends.monthlyGroup') : t('common.trends.dailyGroup') }} · {{ t('common.bizHub.indicator.periodAll') }}
            </el-tag>
            <span v-if="goldBundle" style="color: #909399; font-size: 12px; margin-left: auto;">
              {{ goldBundle.granularity === 'monthly'
                ? t('common.trends.months', { count: goldBundle.pointCount })
                : t('common.trends.days', { count: goldBundle.pointCount }) }}
            </span>
          </div>
        </template>
        <el-row :gutter="16">
          <el-col :span="goldBundle && goldBundle.weekdayWeekend ? 16 : 24">
            <div id="gold-bundle-revenue-chart" class="chart" style="height: 320px;"></div>
            <ChartInsight :insight="goldBundleRevInsight" :loading="goldBundleRevInsightLoading" depth="concise" />
          </el-col>
          <el-col v-if="goldBundle && goldBundle.weekdayWeekend" :span="8">
            <div id="gold-bundle-ww-chart" class="chart" style="height: 320px;"></div>
            <ChartInsight :insight="goldBundleWwInsight" :loading="goldBundleWwInsightLoading" depth="concise" />
          </el-col>
        </el-row>
      </el-card>

      <!-- Honest empty: gold returned no usable revenue data. -->
      <el-card
        v-show="!goldBundle && !goldBundleLoading"
        class="chart-card"
        style="margin-bottom: 16px;"
      >
        <el-empty v-if="goldAmountsHidden" :image-size="80" :description="i18n.global.t('common.dashboard.amountsHidden')" />
        <el-empty v-else :image-size="80">
          <template #description>
            <p style="margin: 0 0 8px;">{{ t('common.trends.noPos') }}</p>
            <p style="margin: 0; color: #909399; font-size: 13px;">
              <I18nT keypath="common.trends.uploadHint" :i18n="i18n.global">
                <template #upload>
                  <el-link type="primary" href="/smart-bi/upload" underline="never">{{ t('common.trends.upload') }}</el-link>
                </template>
              </I18nT>
            </p>
          </template>
        </el-empty>
      </el-card>
    </template>

    <!-- v1.2 Week 9 Gold flip: POS revenue+orders trend for restaurant tenants.
         Restaurant tenants force-render (gold needs no upload-capability check);
         factory tenants keep the capability gate. -->
    <CapabilityGate v-if="canViewPrice" card-id="trends_monthly" :requires="['date', 'net_amount']" :force="isRestaurantTenant">
    <el-card v-show="goldTrend" class="chart-card gold-trend-card" style="margin-bottom: 16px; border-top: 3px solid #67C23A;">
      <template #header>
        <div style="display: flex; align-items: center; gap: 8px; font-weight: 600; flex-wrap: wrap;">
          <span>{{ t('common.trends.details') }}</span>
          <el-tag size="small" type="success">Gold · daily_trend</el-tag>
          <el-tag v-if="trendGranularity === 'weekly'" size="small" type="info" effect="plain"
                  :title="t('common.trends.weeklyHint')">{{ t('common.trends.weeklyGroup') }}</el-tag>
          <el-tag v-else-if="trendGranularity === 'monthly'" size="small" type="info" effect="plain"
                  :title="t('common.trends.monthlyHint')">{{ t('common.trends.monthlyGroup') }}</el-tag>
          <el-tag v-if="goldTrendFallbackLabel" size="small" type="warning" effect="plain">
            {{ t('common.trends.fallback', { period: selectedPeriodLabel, range: goldTrendFallbackLabel }) }}
          </el-tag>
          <el-radio-group v-if="!goldDailyAmountsHidden" v-model="trendSecondMetric" size="small" @change="onTrendMetricChange" style="margin-left: auto;">
            <el-radio-button value="bills">{{ t('common.trends.orders') }}</el-radio-button>
            <el-radio-button value="avg">{{ t('common.trends.average') }}</el-radio-button>
          </el-radio-group>
          <span v-if="goldTrend" style="color: #909399; font-size: 12px;">
            {{ t('common.trends.days', { count: goldTrend.points.length }) }}
          </span>
        </div>
      </template>
      <p v-if="goldDailyAmountsHidden">{{ i18n.global.t('common.dashboard.amountsHidden') }}</p>
      <div v-show="!goldDailyAmountsHidden" id="gold-revenue-chart" class="chart" style="height: 320px;"></div>
      <ChartInsight v-if="!goldDailyAmountsHidden" :insight="goldRevInsight" :loading="goldRevInsightLoading" depth="concise" />
    </el-card>
    </CapabilityGate>

    <!-- 餐饮租户不需要生产/质量/成本图 (P1-11) — 隐藏占屏的 0 值 chart -->
    <div v-if="!isRestaurantTenant" class="charts-container" v-loading="loading">
      <el-row :gutter="16">
        <el-col :span="24">
          <el-card class="chart-card">
            <el-empty v-if="productionEmpty" :image-size="80" :description="i18n.global.t('common.bizHub.trend.emptyProduction')" />
            <div v-show="!productionEmpty" id="production-chart" class="chart"></div>
            <ChartInsight :insight="productionInsight" :loading="productionInsightLoading" depth="concise" />
          </el-card>
        </el-col>
      </el-row>

      <el-row :gutter="16">
        <el-col :span="canViewPrice ? 12 : 24">
          <el-card class="chart-card">
            <el-empty v-if="qualityEmpty" :image-size="80" :description="i18n.global.t('common.bizHub.trend.emptyQuality')" />
            <div v-show="!qualityEmpty" id="quality-chart" class="chart"></div>
            <ChartInsight :insight="qualityInsight" :loading="qualityInsightLoading" depth="concise" />
          </el-card>
        </el-col>
        <el-col v-if="canViewPrice" :span="12">
          <el-card class="chart-card">
            <el-empty v-if="costEmpty" :image-size="80" :description="i18n.global.t('common.bizHub.trend.emptyCost')" />
            <div v-show="!costEmpty" id="cost-chart" class="chart"></div>
            <ChartInsight :insight="costInsight" :loading="costInsightLoading" depth="concise" />
          </el-card>
        </el-col>
      </el-row>
    </div>

    <!-- B484: 原来这里挂 TemplateGrid (page-key=trend) —「模板分析 · AI 自动为本次上传生成的 N 项分析」。
         它按【单个上传文件】(如和面日汇总) 出分析, 与「分析页用综合数据、不按单文件分析」(B485) 相悖,
         还把「和面趟次」当金额、AI 文字猜原因、露出 [营收趋势对比] 这类开发口径。先移除, 待 B485 基于综合数据重做。 -->

    <UnlockMoreCTA />
  </div>
</template>

<style lang="scss" scoped>
.trends-page {
  padding: 20px;
}

.page-header {
  display: flex;
  justify-content: space-between;
  align-items: flex-start;
  margin-bottom: 24px;

  .header-left {
    h1 {
      margin: 12px 0 0;
      font-size: 20px;
      font-weight: 600;
    }
  }

  .header-right {
    display: flex;
    align-items: center;
  }
}

.charts-container {
  .el-row {
    margin-bottom: 16px;
  }
}

.chart-card {
  border-radius: 8px;

  .chart {
    height: 350px;
    width: 100%;
  }
}
</style>
