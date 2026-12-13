<template>
  <el-card class="tpl-card" shadow="hover">
    <template #header>
      <div class="tpl-header">
        <span
          class="tpl-title"
          :title="uploadLabel ? t('smartbi.template.card.source', { file: uploadLabel, date: formattedDate }) : undefined"
        >{{ title }}</span>
      </div>
    </template>

    <!-- Loading -->
    <div v-if="status === 'loading'" class="tpl-loading">
      <el-skeleton :rows="4" animated />
    </div>

    <!-- Loaded: real chart + KPI + insight -->
    <template v-else-if="status === 'loaded' && item">
      <div v-if="factsOnly && !kpis.length && !chartOption && !insightText" class="tpl-empty">
        {{ i18n.global.t('common.demoTour.noData') }}
      </div>
      <div v-if="kpis.length > 0" class="tpl-kpis">
        <div v-for="kpi in kpis" :key="kpi.label" class="tpl-kpi" :title="kpi.value">
          <div class="tpl-kpi-label">{{ kpi.label }}</div>
          <div
            class="tpl-kpi-value"
            :class="{ 'tpl-kpi-value--long': kpi.isLongText }"
          >{{ kpi.value }}</div>
        </div>
      </div>
      <div ref="chartRef" class="tpl-chart" v-if="chartOption"></div>
      <!-- R6-1: collapsible insight — long text clamps to 3 lines with
           "more/less" toggle so user sees short at-a-glance, expands when needed. -->
      <div v-if="insightText" class="tpl-insight">
        <div
          class="tpl-insight-text"
          :class="{ 'tpl-insight-text--clamped': !insightExpanded && insightIsLong }"
          :title="insightText"
        >{{ insightText }}</div>
        <button
          v-if="insightIsLong"
          class="tpl-insight-toggle"
          type="button"
          @click="insightExpanded = !insightExpanded"
        >{{ insightExpanded ? t('smartbi.template.card.collapse') : t('smartbi.template.card.expand') }}</button>
      </div>
    </template>

    <!-- Empty: code was in some upload but not this one -->
    <div v-else-if="status === 'missing'" class="tpl-empty">
 <div class="tpl-empty-icon"></div>
      <div class="tpl-empty-title">{{ t('smartbi.template.card.missing', { title }) }}</div>
      <div class="tpl-empty-hint">{{ t('smartbi.template.card.missingHint', { fields: requiredFields }) }}</div>
    </div>

    <!-- Empty: code never materialized for this factory -->
    <div v-else-if="status === 'never'" class="tpl-empty">
 <div class="tpl-empty-icon"></div>
      <div class="tpl-empty-title">{{ t('smartbi.template.card.never', { title }) }}</div>
      <div class="tpl-empty-hint">{{ t('smartbi.template.card.neverHint', { fields: requiredFields }) }}</div>
      <!-- UX P2-10: 空工厂 onboarding — CTA 直接跳上传 -->
      <el-button
        class="tpl-empty-cta"
        type="primary"
        size="small"
        plain
        @click="$emit('go-upload', code)"
      >{{ t('smartbi.template.card.upload') }}</el-button>
    </div>

    <!-- Footer: 数据来源 + 生成时间 (P2-17: 从标题挪到这里,不挤占卡片标题行) -->
    <div v-if="uploadLabel && status === 'loaded'" class="tpl-footer">
 <span :title="t('smartbi.template.card.file', { file: uploadLabel })"> {{ formattedDate }}</span>
    </div>
  </el-card>
</template>

<script setup lang="ts">
import { computed, onMounted, onBeforeUnmount, ref, watch, nextTick } from 'vue';
import * as echarts from 'echarts';
import type { ECharts } from 'echarts';
import type { AnalysisResultItem } from '@/api/smartbi/analysisResults';
import { visibleKpiEntries, localizeKpiKey } from './templateKpis';
import { usePermissionStore } from '@/store/modules/permission';
import { i18n } from '@/i18n';
import { useT } from '@/i18n-pilot/useT';
import { formatLocalizedNumber } from '@/utils/format-number';
import { localizedUnit } from '@/utils/localizedUnit';
import {
  getTemplateTitle,
  getRequiredFields,
} from '../composables/useTemplateMap';

type CardStatus = 'loading' | 'loaded' | 'missing' | 'never';

const props = defineProps<{
  code: string;
  item?: AnalysisResultItem;
  status: CardStatus;
  factsOnly?: boolean;
}>();

// UX P2-10: 空状态 CTA 引导
defineEmits<{
  (e: 'go-upload', code: string): void;
}>();

const { t, zh } = useT();
const locale = i18n.global.locale;
const permissionStore = usePermissionStore();
const canViewPrice = computed(() => permissionStore.canViewPrice);

const chartRef = ref<HTMLElement>();
let chartInstance: ECharts | null = null;

const title = computed(() => getTemplateTitle(props.code));
const requiredFields = computed(() => getRequiredFields(props.code));

const uploadLabel = computed(() => props.item?.uploadLabel);
const formattedDate = computed(() => {
  const d = props.item?.uploadCreatedAt;
  if (!d) return '';
  try {
    return new Date(d).toLocaleDateString(locale.value);
  } catch {
    return d.slice(0, 10);
  }
});

// KPI 英文键 → 中文: 见 ./templateKpis.ts 的 KPI_LABEL_MAP / localizeKpiKey

/** Format a large number with 中式万/亿 units.
 * - |n| >= 1e8 → "X.XX亿"
 * - |n| >= 1e4 → "X.XX万"
 * - otherwise  → 千分位 + 2 decimals
 * Integers <10000 stay as integers (no trailing .00).
 * Percentages (0..100 range-hinted) use plain formatting so "16.79%" stays
 * readable (caller passes the % sign separately if needed). */
function formatTemplateNumber(n: number): string {
  if (!isFinite(n)) return String(n);
  if (!locale.value.startsWith('zh')) return formatLocalizedNumber(n, 2, locale.value);
  const abs = Math.abs(n);
  if (abs >= 1e8) {
    return (n / 1e8).toLocaleString('zh-CN', {
      minimumFractionDigits: 2, maximumFractionDigits: 2,
    }) + '亿';
  }
  if (abs >= 1e4) {
    return (n / 1e4).toLocaleString('zh-CN', {
      minimumFractionDigits: 2, maximumFractionDigits: 2,
    }) + '万';
  }
  return n.toLocaleString('zh-CN', {
    minimumFractionDigits: Number.isInteger(n) ? 0 : 2,
    maximumFractionDigits: 2,
  });
}

/** Keys that represent currency amounts — add ¥ prefix even when value
 * is small enough to stay in 千分位 format. */
const CURRENCY_KEY_RE = /(?:^|[A-Z_])(?:revenue|amount|cost|price|avgorder|avgbill|peakvalue|topvalue|grandamount|topplatformamount|netrevenue|grossrevenue|carddeposit|cardtotal)(?:$|[A-Z_])/i;

function formatKpiValue(value: unknown, key: string, unit: string): { text: string; isLong: boolean } {
  if (value === null || value === undefined) return { text: '—', isLong: false };
  if (typeof value === 'boolean') {
    return { text: t(value ? 'smartbi.template.card.yes' : 'smartbi.template.card.no'), isLong: false };
  }
  if (typeof value === 'number') {
    const isPercent = key ? /Pct|Share|Rate|占比/i.test(key) : false;
    const isCount = key ? /Count|Orders|Bills|Qty|Total$/i.test(key) && Number.isInteger(value) && Math.abs(value) < 1e6 : false;
    // 模板自带 unit 且不是「元」(如产量 kg) 时, peakValue / totalRevenue 不是钱, 不加 ¥
    let text: string;
    if (isPercent) {
      text = value.toLocaleString(locale.value, { minimumFractionDigits: 2, maximumFractionDigits: 2 });
    } else if (isCount) {
      text = value.toLocaleString(locale.value);
    } else {
      text = formatTemplateNumber(value);
    }
    // Prepend ¥ for known currency keys (after 万/亿 unit is already appended
    // by formatTemplateNumber). Skip if value already includes a currency-looking prefix.
    if (unit === '元') text = '¥' + text;
    else if (unit) text += unit === '%' ? '%' : ` ${locale.value.startsWith('zh') ? unit : localizedUnit(unit)}`;
    return { text, isLong: false };
  }
  const text = String(value);
  return { text, isLong: text.length > 10 };
}

const measureData = computed(() => {
  const result = props.item?.analysisResult as { data?: { measure?: string; measureColumn?: string; fullTotal?: number; freq?: string; primaryDim?: string; topRows?: unknown[] } } | null;
  return result?.data;
});
const measureUnit = computed(() => {
  const chart = props.item?.chartConfigs?.[0] as { yAxis?: { name?: string } } | undefined;
  const column = measureData.value?.measure || measureData.value?.measureColumn || chart?.yAxis?.name || '';
  const declaredUnit = column.match(/[（(]\s*(kg|g|千克|公斤|卷|次|箱|袋|元|%)\s*[）)]\s*$/i)?.[1];
  if (declaredUnit) return declaredUnit.toLowerCase();
  if (/金额|营收|销售额|营业额|成本|单价|客单价|revenue|amount|cost|price/i.test(column)) return '元';
  if (/率|占比|百分比/.test(column)) return '%';
  if (/趟次|次数|趟数/.test(column)) return '次';
  if (/箱数|箱$/.test(column)) return '箱';
  if (/卷数|卷$/.test(column)) return '卷';
  if (/kg$|千克|公斤/i.test(column)) return 'kg';
  if (column) {
    // Historical monthly trends defaulted unknown column units to 元.
    const stored = props.item?.kpiValues?.unit;
    return typeof stored === 'string' && stored !== '元' ? stored : '';
  }
  return '';
});

function kpiUnit(key: string): string {
  const normalized = key.replace(/_/g, '').toLowerCase();
  const genericMeasure = /^(topvalue|peakvalue|troughvalue|avgvalue|mean|max|min|std|median)$/.test(normalized)
    || (props.code === 'monthly_trend' && normalized === 'totalrevenue');
  if (genericMeasure) return measureUnit.value;
  return CURRENCY_KEY_RE.test(key) ? '元' : '';
}

const kpis = computed(() => {
  // Defense-in-depth: drop currency-shape KPIs when role lacks canViewPrice.
  // Backend @PriceSensitive already nulls the value, but rendering ¥ + empty
  // (or — placeholder) wastes a slot. Filter so non-money KPIs fill the 4 slots.
  // Context fields (unit / aggregation) are never KPIs — see templateKpis.ts.
  const hideMoney = !canViewPrice.value;
  const shareUnavailable = props.factsOnly && props.code === 'top_n_by_dim'
    && typeof measureData.value?.fullTotal !== 'number';
  return visibleKpiEntries(
    props.item?.kpiValues,
    (key) => (props.item?.amountsHidden === true && props.item.kpiValues?.[key] == null)
      || (shareUnavailable && key === 'topSharePct')
      || (props.factsOnly ? hideMoney && kpiUnit(key) === '元' : hideMoney && CURRENCY_KEY_RE.test(key)),
  )
    .map(([key, value]) => {
      const storedUnit = props.item?.kpiValues?.unit;
      const unit = props.factsOnly ? kpiUnit(key)
        : CURRENCY_KEY_RE.test(key) && (!storedUnit || storedUnit === '元') ? '元' : '';
      const formatted = formatKpiValue(value, key, unit);
      return {
        label: localizeKpiKey(key),
        value: formatted.text,
        isLongText: formatted.isLong,
      };
    });
});

/** Format number for chart axis with 万/亿 units. */
function fmtNum(v: unknown): string {
  if (typeof v !== 'number' || !isFinite(v)) return String(v ?? '');
  return formatTemplateNumber(v);
}

/** Chinese count-category hints in axis/series name. When bar/line
 * series context carries a count semantic (订单/笔/件/人/次/份 etc),
 * keep 千分位 instead of 万/亿. Applies to: series.name, params.name
 * (axis category label), params.seriesName. */
const COUNT_CTX_RE = /(订单|笔数|单数|次数|件数|人次|份数|数量|个数|只数|场次)/;
const CURRENCY_CTX_RE = /(营业额|金额|营收|收入|支出|销售|消费|扣减|票面)/;

function fmtChartLabel(params: any): string {
  const v = params?.value;
  if (typeof v !== 'number' || !isFinite(v)) return String(v ?? '');
  const ctx = [
    typeof params?.name === 'string' ? params.name : '',
    typeof params?.seriesName === 'string' ? params.seriesName : '',
  ].join(' ');
  if (COUNT_CTX_RE.test(ctx)) {
    return v.toLocaleString(locale.value, {
      minimumFractionDigits: Number.isInteger(v) ? 0 : 2,
      maximumFractionDigits: 2,
    });
  }
  // Default (including explicit currency context): 万/亿 format.
  return formatTemplateNumber(v);
}

/** Truncate long labels for axis / legend / pie slices.
 * ECharts doesn't natively handle long Chinese product names — we cut
 * to N chars + … so charts remain readable. */
function truncateLabel(s: unknown, max = 10): string {
  const str = String(s ?? '');
  return str.length > max ? str.slice(0, max) + '…' : str;
}

/** Post-process any chart option to apply number formatters + label
 * truncation. Backend templates don't know client display conventions,
 * so FE enhances here. Non-destructive — only sets what's missing. */
function enhanceChartOption(option: unknown): unknown {
  if (!option || typeof option !== 'object') return option;
  const opt = JSON.parse(JSON.stringify(option)) as Record<string, any>; // deep clone
  if (locale.value !== 'zh-CN') localizeChartText(opt);

  // yAxis formatter (handle single object or array)
  const yAxes = Array.isArray(opt.yAxis) ? opt.yAxis : opt.yAxis ? [opt.yAxis] : [];
  for (const y of yAxes) {
    if (y && typeof y === 'object') {
      y.axisLabel = y.axisLabel || {};
      if (!y.axisLabel.formatter) y.axisLabel.formatter = (v: unknown) => fmtNum(v);
    }
  }

  // Keep dates and period names readable on the trend axis.
  const xAxes = Array.isArray(opt.xAxis) ? opt.xAxis : opt.xAxis ? [opt.xAxis] : [];
  for (const x of xAxes) {
    if (x && typeof x === 'object') {
      x.axisLabel = x.axisLabel || {};
      if (props.code === 'monthly_trend') {
        x.axisLabel.hideOverlap ??= true;
      } else if (x.axisLabel.formatter === undefined) {
        x.axisLabel.formatter = (v: unknown) => truncateLabel(v, 8);
      }
    }
  }

  // tooltip: global value formatter
  if (!opt.tooltip) opt.tooltip = {};
  if (!opt.tooltip.valueFormatter) {
    opt.tooltip.valueFormatter = (v: unknown) => fmtNum(v);
  }

  // R14: auto-hide overlapping bar/line labels (grouped bar charts
  // emit 2+ labels at nearby positions, they collide). hideOverlap
  // keeps the higher-z label and drops the others; tooltip still
  // shows full values on hover.
  if (!opt.labelLayout) {
    opt.labelLayout = { hideOverlap: true };
  }

  // Series-level bar/line label + pie label — truncate + format numbers
  const series = Array.isArray(opt.series) ? opt.series : opt.series ? [opt.series] : [];
  for (const s of series) {
    if (!s || typeof s !== 'object') continue;
    if (s.type === 'pie') {
      s.label = s.label || {};
      if (!s.label.formatter) {
        s.label.formatter = '{b}: {d}%';
      }
      if (s.label.overflow === undefined) s.label.overflow = 'truncate';
      if (s.label.width === undefined) s.label.width = 100;
      // R5-4: avoid label overlap on small/adjacent slices.
      if (s.avoidLabelOverlap === undefined) s.avoidLabelOverlap = true;
    } else if (s.type === 'bar' || s.type === 'line' || s.type === 'scatter') {
      s.label = s.label || {};
      // Context-aware formatter: count-semantic categories keep 千分位,
      // everything else gets 万/亿. See fmtChartLabel.
      s.label.formatter = (p: any) => fmtChartLabel(p);
      if (Array.isArray(s.data)) {
        for (const d of s.data) {
          if (d && typeof d === 'object' && d.label) {
            d.label.formatter = (p: any) => fmtChartLabel(p);
          }
        }
      }
    }
  }

  // legend: truncate long entries + scroll-paginate when too many
  if (opt.legend) {
    const legends = Array.isArray(opt.legend) ? opt.legend : [opt.legend];
    for (const lg of legends) {
      if (lg && typeof lg === 'object') {
        if (!lg.formatter) lg.formatter = (name: string) => truncateLabel(name, 10);
        if (lg.textStyle === undefined) lg.textStyle = { overflow: 'truncate', width: 120 };
        // R15/R16: paginate legend when many series OR when a single pie
        // series has many data slices. Using scroll unconditionally is
        // safe — ECharts auto-falls-back to normal display if entries
        // fit without pagination.
        if (lg.type === undefined) {
          const seriesCount = Array.isArray(opt.series) ? opt.series.length : 0;
          const firstPieData = Array.isArray(opt.series) && opt.series[0] &&
            (opt.series[0] as any).type === 'pie' &&
            Array.isArray((opt.series[0] as any).data)
              ? (opt.series[0] as any).data.length : 0;
          if (seriesCount > 6 || firstPieData > 6) {
            lg.type = 'scroll';
          }
        }
      }
    }
  }

  return opt;
}

// Stored chart options include materialization-time labels. Rebuild the
// generated text from template metadata, leaving category values intact.
function localizeChartText(option: Record<string, any>) {
  const data = measureData.value;
  const series = option.series?.[0];
  const rawMeasure = data?.measure || data?.measureColumn || option.yAxis?.name || series?.name;
  if (typeof rawMeasure !== 'string' || !option.title) return;

  const measure = rawMeasure === zh('smartbi.template.chart.output')
    ? t('smartbi.template.chart.output') : rawMeasure;
  const rawDimension = data?.primaryDim;
  const dimension = rawDimension === zh('smartbi.template.chart.shift')
    ? t('smartbi.template.chart.shift') : rawDimension;
  const { code } = props;
  if (code === 'monthly_trend') {
    const frequency = data?.freq ?? ['D', 'W', 'M'].find(key =>
      option.title.text?.endsWith('(' + zh('smartbi.template.chart.frequency.' + key) + ')'));
    const interval = frequency && ['D', 'W', 'M'].includes(frequency)
      ? t('smartbi.template.chart.frequency.' + frequency) : frequency;
    option.title.text = interval
      ? t('smartbi.template.chart.trend', { measure, interval })
      : t('smartbi.template.chart.trendWithoutFrequency', { measure });
    for (const point of series?.markPoint?.data ?? []) {
      for (const key of ['peak', 'trough']) {
        const labelKey = 'smartbi.template.chart.' + key;
        if (point.name === zh(labelKey)) point.name = t(labelKey);
      }
    }
  } else if (code === 'top_n_by_dim' && dimension) {
    const count = series?.data?.length ?? data?.topRows?.length;
    option.title.text = t('smartbi.template.chart.ranking', { count, dimension, measure });
  } else if (code === 'category_distribution' && dimension) {
    option.title.text = t('smartbi.template.chart.share', { dimension, measure });
  } else {
    return;
  }

  if (option.yAxis?.name === rawMeasure) option.yAxis.name = measure;
  if (series?.name === rawMeasure) series.name = measure;
}

const chartOption = computed(() => {
  if (props.item?.amountsHidden && props.code !== 'category_distribution') return null;
  const configs = props.item?.chartConfigs;
  if (!Array.isArray(configs) || configs.length === 0) return null;
  return enhanceChartOption(configs[0]);
});

// Backend insight templates use 书面 phrases that confuse operators.
// Replace the common ones with 白话 equivalents. Applied last so any
// future frontend-only rewording doesn't require a backend deploy.
const INSIGHT_REPLACEMENTS: Array<[RegExp, string]> = [
  // 维度 Top N 的维度可能是产品/客户/产线等，不能写死「门店」(#1912 复查发现食品厂驾驶舱仍显示「其余门店」)
  [/余下梯队收敛明显/g, '其余各项之间差距不大'],
  [/可复盘成功因素用于复制/g, '可以总结做对了什么再用一次'],
  [/堂食客单价/g, '堂食人均消费'],
  [/人均订单量/g, '人均下单次数'],
  [/到账率/g, '实收比例'],
  [/DoD ↑/g, '日环比 ↑'],
  [/DoD ↓/g, '日环比 ↓'],
  [/YoY \+/g, '同比 +'],
  [/YoY -/g, '同比 -'],
  [/MoM \+/g, '环比 +'],
  [/MoM -/g, '环比 -'],
  [/\bstd\b/g, '标准差'],
  [/\bmean\b/g, '均值'],
  [/\bσ\b/g, '标准差'],
];

/** Normalize big numbers in insight text to 万/亿 to match KPI chip style.
 *
 * Matches: optional ¥ or ￥ prefix, then either thousands-separated
 * "12,345,678" or bare 5+ digit "123456" (treat as currency/count).
 * Optional trailing " 元" / "元".
 *
 * Skips: dates (YYYY-MM-DD / YYYY/MM/DD), percentages (already small),
 * years (4-digit standalone), time ranges (HH:MM).
 *
 * Example: "累计 36,176,041 元" → "累计 3,617.60万 元" (kept 元 for safety)
 *          "峰值 2025-09-29 (894,825)" → untouched date, "(89.48万)"
 */
const BIG_NUMBER_RE = /(¥|￥)?((?:\d{1,3}(?:,\d{3})+(?:\.\d+)?)|(?:\d{5,}(?:\.\d+)?))/g;

/** Chinese count suffixes — when a number is followed by one of these,
 * keep the 千分位 format (count semantics) instead of converting to 万/亿.
 * 元 / 万元 / 亿元 are currency and SHOULD convert. */
const COUNT_SUFFIX_RE = /^\s*[单笔份个条项家只次套道件场人张朵颗]/;

function normalizeInsightNumbers(text: string): string {
  return text.replace(BIG_NUMBER_RE, (match, currency, raw, offset, full) => {
    // Skip if inside a date-like context (preceded by '-' '/' year-month-day).
    const preCtx = full.slice(Math.max(0, offset - 5), offset);
    if (/\d{4}[-/]$/.test(preCtx) || /\d{2}[-/]$/.test(preCtx)) return match;
    // Skip standalone 4-digit year in 1900-2099 (no currency prefix).
    if (raw.length === 4 && !currency && parseInt(raw, 10) >= 1900 && parseInt(raw, 10) <= 2099) return match;

    // R4-3: skip if followed by count suffix (单/笔/份/个 etc).
    // Keep currency-prefixed numbers (¥123456) as amounts even if followed
    // by 单 (rare) — currency prefix is the stronger signal.
    const postCtx = full.slice(offset + match.length);
    if (!currency && COUNT_SUFFIX_RE.test(postCtx)) return match;

    const n = parseFloat(raw.replace(/,/g, ''));
    if (!isFinite(n) || n < 10000) return match;

    const abs = Math.abs(n);
    let out: string;
    if (abs >= 1e8) {
      out = (n / 1e8).toFixed(2) + '亿';
    } else if (abs >= 1e4) {
      out = (n / 1e4).toFixed(2) + '万';
    } else {
      return match;
    }
    return (currency || '') + out;
  });
}

function humanizeInsight(raw: string): string {
  let out = raw;
  for (const [re, repl] of INSIGHT_REPLACEMENTS) {
    out = out.replace(re, repl);
  }
  out = normalizeInsightNumbers(out);
  return out;
}

const insightText = computed(() => {
  if (props.item?.amountsHidden) return t('common.dashboard.procurement.amountsHidden');
  if (props.factsOnly) {
    const values = props.item?.kpiValues;
    if (!values || (!canViewPrice.value && measureUnit.value === '元')) return '';
    const fmt = (value: unknown, key: string) => formatKpiValue(value, key, kpiUnit(key)).text;
    if (props.code === 'monthly_trend' && typeof values.peakValue === 'number' && typeof values.troughValue === 'number'
      && typeof values.peakPeriod === 'string' && typeof values.troughPeriod === 'string') {
      return t('common.templateCard.peakAndTrough', {
        peakPeriod: values.peakPeriod, peakValue: fmt(values.peakValue, 'peakValue'),
        troughPeriod: values.troughPeriod, troughValue: fmt(values.troughValue, 'troughValue'),
      });
    }
    if (props.code === 'top_n_by_dim' && typeof values.topLabel === 'string' && typeof values.topValue === 'number') {
      const total = measureData.value?.fullTotal;
      const rank = { label: values.topLabel, value: fmt(values.topValue, 'topValue') };
      return typeof values.topSharePct === 'number' && typeof total === 'number'
        ? t('common.templateCard.topRankWithShare', {
            ...rank, total: fmt(total, 'topValue'), share: values.topSharePct.toLocaleString(locale.value, { minimumFractionDigits: 2, maximumFractionDigits: 2 }),
          })
        : t('common.templateCard.topRank', rank);
    }
    return '';
  }
  const insights = props.item?.insights;
  if (!Array.isArray(insights) || insights.length === 0) return '';
  const lines = insights
    .map((i) => (typeof i === 'string' ? i : (i as { text?: string }).text || ''))
    .filter(Boolean)
    .map(text => locale.value.startsWith('zh') ? humanizeInsight(text) : text);
  return [...new Set(lines)].join('\n');
});

// R6-1: clamp long insights to 3 lines with expand/collapse toggle
const insightExpanded = ref(false);
const INSIGHT_CLAMP_THRESHOLD = 90; // chars — beyond this, show toggle
const insightIsLong = computed(() => insightText.value.length > INSIGHT_CLAMP_THRESHOLD);

function renderChart() {
  if (!chartRef.value || !chartOption.value) {
    chartInstance?.dispose();
    chartInstance = null;
    return;
  }
  if (!chartInstance) {
    chartInstance = echarts.init(chartRef.value);
  }
  chartInstance.setOption(chartOption.value as echarts.EChartsOption, true);
}

onBeforeUnmount(() => chartInstance?.dispose());

onMounted(() => {
  nextTick(renderChart);
});

watch(
  () => [props.status, chartOption.value],
  () => nextTick(renderChart),
  { deep: true },
);
</script>

<style scoped>
/* N9: card fills grid cell height so empty-chart cards don't shrink.
 * :deep() because el-card wraps the root node. */
.tpl-card {
  margin-bottom: 0;
  height: 100%;
  display: flex;
  flex-direction: column;
}
.tpl-card :deep(.el-card__body) {
  flex: 1;
  display: flex;
  flex-direction: column;
}
.tpl-header {
  display: flex;
  justify-content: space-between;
  align-items: center;
}
.tpl-title {
  font-weight: 600;
  font-size: 14px;
}
.tpl-badge {
  font-size: 12px;
  color: #909399;
}
/* P2-17: card footer 来源日期小字,不挤占标题行 */
.tpl-footer {
  margin-top: 10px;
  padding-top: 8px;
  border-top: 1px dashed #ebeef5;
  font-size: 11px;
  color: #c0c4cc;
  text-align: right;
}
/* R6-2 + R9-1: grid auto-fit with wider min so "¥X,XXX.XX万" fits on one
 * line. 135px min → on typical 400-500px card width → 3-col layout for
 * 4-KPI cards, 2-col for 3-KPI (fills naturally). */
.tpl-kpis {
  display: grid;
  grid-template-columns: repeat(auto-fit, minmax(135px, 1fr));
  gap: 10px;
  margin-bottom: 12px;
}
.tpl-kpi {
  padding: 8px 12px;
  background: #f5f7fa;
  border-radius: 4px;
  min-width: 0;          /* grid handles sizing — let chip shrink if needed */
  overflow: hidden;
}
.tpl-kpi-label {
  font-size: 12px;
  color: #606266;
  white-space: nowrap;
  overflow: hidden;
  text-overflow: ellipsis;
  margin-bottom: 2px;
}
/* R9-1: KPI values must never truncate — critical data. Allow wrap instead
 * of ellipsis, shrink font if extremely long. 2-line max. */
.tpl-kpi-value {
  font-size: 17px;
  font-weight: 600;
  color: #303133;
  line-height: 1.25;
  word-break: break-all;  /* allow break inside long "¥3,617.60万" */
  overflow-wrap: anywhere;
  display: -webkit-box;
  -webkit-line-clamp: 2;
  -webkit-box-orient: vertical;
  overflow: hidden;
}
/* Long string values (e.g. 菜品名 "招牌青花椒鱼(微麻微辣)(一吃)") —
 * smaller font + 2-line clamp so whole name is readable. */
.tpl-kpi-value--long {
  font-size: 13px;
  font-weight: 500;
  white-space: normal;
  line-height: 1.3;
  display: -webkit-box;
  -webkit-line-clamp: 2;
  -webkit-box-orient: vertical;
}
.tpl-chart {
  height: 260px;
  width: 100%;
}
.tpl-insight {
  margin-top: 12px;
  padding: 10px;
  background: #f0f9ff;
  border-left: 3px solid var(--cs-primary);
  font-size: 13px;
}
.tpl-insight-text {
  white-space: pre-wrap;
  line-height: 1.5;
}
/* R6-1: 3-line clamp with fade-out for long insights. */
.tpl-insight-text--clamped {
  display: -webkit-box;
  -webkit-line-clamp: 3;
  -webkit-box-orient: vertical;
  overflow: hidden;
}
.tpl-insight-toggle {
  margin-top: 4px;
  padding: 0;
  background: none;
  border: 0;
  color: var(--cs-primary);
  font-size: 12px;
  cursor: pointer;
}
.tpl-insight-toggle:hover {
  text-decoration: underline;
}
.tpl-empty {
  text-align: center;
  padding: 32px 16px;
  color: #909399;
}
.tpl-empty-icon {
  font-size: 32px;
  margin-bottom: 8px;
}
.tpl-empty-title {
  font-size: 14px;
  color: #606266;
  margin-bottom: 4px;
}
.tpl-empty-hint {
  font-size: 12px;
}
.tpl-empty-cta {
  margin-top: 12px;
}
.tpl-loading {
  padding: 16px;
}
</style>
