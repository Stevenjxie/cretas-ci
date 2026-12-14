import type { AnalysisChartContext } from '@/views/smart-bi/components/analysis/analysisBullets';
import { summarizeRows } from '@/views/smart-bi/components/analysis/pageAiChat';
import type { CostVarianceReport } from '@/api/costVariance';
import { money, rate, reworkVarianceText, signedMoney } from './costVarianceFormat';
import { i18n } from '@/i18n';

export interface CostVarianceAiInput {
  report: CostVarianceReport | null;
  range: readonly [string, string];
  loading: boolean;
  error: string;
}

/**
 * 成本差异页「问 AI」上下文。金额用页面同一套格式化 (costVarianceFormat):
 * Distinguish permission masking from missing data without substituting zero.
 */
export function buildCostVarianceAiContexts(input: CostVarianceAiInput): AnalysisChartContext[] {
  const dataScope = `${input.range[0]} 至 ${input.range[1]}`;
  const r = input.report;
  if (!r) {
    const dataSummary = input.error ? `读取失败：${input.error}` : (input.loading ? '尚未加载' : '尚未加载（请点查询）');
    return [{ key: 'cost-variance-summary', title: i18n.global.t('common.pageAiCtx.costVariance'), dataSummary, dataScope, unavailableMetrics: ['标准成本', '差异'] }];
  }
  const unavailableMetrics = ([
    ['标准成本', r.totalBomCost], ['差异', r.totalVariance], ['价格差', r.priceVariance], ['用量差', r.usageVariance],
    ['替代料差', r.substituteVariance], ['人工差', r.laborVariance], ['期间实际总成本', r.totalActualCost],
  ] as const).filter(([, v]) => r.amountsHidden || v == null).map(([name]) => name);
  const notice = i18n.global.t('common.costVariance.cost');
  const summary = r.amountsHidden ? notice : [
    `标准成本（可比部分）${money(r.totalBomCost)}`,
    `差异 ${signedMoney(r.totalVariance)}（${rate(r.totalVarianceRate)}）`,
    `价格差 ${signedMoney(r.priceVariance)}`,
    `用量差 ${signedMoney(r.usageVariance)}`,
    `替代料差 ${signedMoney(r.substituteVariance)}`,
    `人工差 ${signedMoney(r.laborVariance)}`,
    `回料差 ${reworkVarianceText(r.reworkVariance, r.reworkStatus)}`,
    `期间实际总成本（全部批次）${money(r.totalActualCost)}`,
    `可比计划 ${r.comparedPlanCount ?? '未知'} · 无法比较 ${r.incomparablePlanCount ?? '未知'}`,
  ].join('；') + (r.comparabilityReason ? `。说明：${r.comparabilityReason}` : '');
  const plans = r.planVariances ?? [];
  const planText = summarizeRows(plans, (p) => {
    const label = `${p.planNumber || p.planId} ${p.productName || '—'}：`;
    if (r.amountsHidden || p.amountsHidden) return label + notice;
    return label + `标准 ${money(p.standardCost)}，实际 ${money(p.actualCost)}，差异 ${signedMoney(p.totalVariance)}（${rate(p.varianceRate)}）`;
  }, 8);
  return [
    { key: 'cost-variance-summary', title: i18n.global.t('common.pageAiCtx.costVarianceSummary'), dataSummary: summary, dataScope, unavailableMetrics },
    { key: 'cost-variance-plans', title: i18n.global.t('common.pageAiCtx.planCostVariance'), dataSummary: planText || '所选期间没有生产计划', dataScope },
  ];
}
