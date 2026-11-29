/**
 * 「生产数据分析」页交给「问 AI」抽屉的图表上下文 (B525) + 产品筛选 (B526)。
 * 只用页面已加载、正在展示的数字；没加载 / 没数据如实写，不补 0。
 */
import type { KPIItem } from '@/api/productionAnalytics';
import type { ProductCostItem, YieldTrendPoint } from '@/api/smartbi/factoryGold';
import type { AnalysisChartContext } from '@/views/smart-bi/components/analysis/analysisBullets';
import { summarizeRows } from '@/views/smart-bi/components/analysis/pageAiChat';
import type { ProcessPie } from './processPieByUnit';
import { i18n } from '@/i18n';

export const productLabel = (p: Pick<ProductCostItem, 'productTypeId' | 'productName'>): string =>
  p.productName?.trim() || p.productTypeId;

/** 产品多选：空选择 = 全部产品。 */
export function filterProducts(products: readonly ProductCostItem[], selected: readonly string[]): ProductCostItem[] {
  if (!selected.length) return [...products];
  const keep = new Set(selected);
  return products.filter((p) => keep.has(p.productTypeId));
}

export interface ProductionAnalysisAiInput {
  startDate: string;
  endDate: string;
  loading: boolean;
  kpis: KPIItem[] | null;
  trend: YieldTrendPoint[] | null;
  /** 已按产品筛选过的产品行 */
  products: ProductCostItem[];
  /** 选中的产品名称 (空 = 全部) */
  selectedProductLabels: string[];
  processPie: ProcessPie;
}

const num = (v: number | null | undefined, digits = 1): string | null => (v == null ? null : v.toFixed(digits));

export function buildProductionAnalysisAiContexts(input: ProductionAnalysisAiInput): AnalysisChartContext[] {
  const pending = input.loading ? '正在加载' : '该期暂无数据';
  const period = `${input.startDate} 至 ${input.endDate}`;
  const productScope = input.selectedProductLabels.length
    ? `只看所选产品：${input.selectedProductLabels.join('、')}`
    : '全部产品';
  const factoryScope = `${period}，全厂合计（产品筛选不作用于此图）`;

  const kpiSummary = summarizeRows(input.kpis, (k) => `${k.label} ${k.value}${k.unit}（环比 ${k.change.toFixed(1)}%）`);

  const trend = input.trend ?? [];
  const trendSummary = summarizeRows(
    trend.filter((p) => p.totalActualQty != null || p.totalGoodQty != null),
    (p) => `${p.statDate} 实际 ${num(p.totalActualQty) ?? '未报'}kg / 良品 ${num(p.totalGoodQty) ?? '未报'}kg`,
    14,
  );
  const yieldSummary = summarizeRows(
    trend.filter((p) => p.avgYieldRate != null),
    (p) => `${p.statDate} ${num(p.avgYieldRate)}%`,
    14,
  );

  const productSummary = summarizeRows(
    input.products,
    (p) => `${productLabel(p)} 实际产出 ${num(p.totalActualQty) ?? '未报'}kg，良品 ${num(p.totalGoodQty) ?? '未报'}kg，`
      + `良品率 ${p.avgYieldRate == null ? '无数据' : `${num(p.avgYieldRate)}%`}，${p.batchCount} 批`,
    10,
  );

  const pie = input.processPie;
  const processSummary = pie.slices.length
    ? summarizeRows(pie.slices, (s) => `${s.name} ${s.value}${pie.unit ?? ''}`)
      + (pie.otherUnits.length ? `；${pie.otherUnits.join('、')} 单位的产出未计入` : '')
    : '';

  return [
    { key: 'kpi', title: i18n.global.t('common.pageAiCtx.productionKpi'), dataSummary: kpiSummary || pending, dataScope: `${period}，本系统报工` },
    { key: 'trend', title: i18n.global.t('common.pageAiCtx.dailyOutputTrend'), dataSummary: trendSummary || pending, dataScope: factoryScope },
    { key: 'yield', title: i18n.global.t('common.pageAiCtx.yieldTrend'), dataSummary: yieldSummary || pending, dataScope: factoryScope },
    {
      key: 'product', title: i18n.global.t('common.pageAiCtx.productOutputCompare'), dataSummary: productSummary || pending,
      dataScope: `${period}，${productScope}`, unavailableMetrics: ['不良数量'],
    },
    {
      key: 'process', title: i18n.global.t('common.pageAiCtx.processOutput'), dataSummary: processSummary || pending,
      dataScope: `${period}，全厂${pie.unit ? `，单位 ${pie.unit}` : ''}（产品筛选不作用于此图）`,
    },
  ];
}
