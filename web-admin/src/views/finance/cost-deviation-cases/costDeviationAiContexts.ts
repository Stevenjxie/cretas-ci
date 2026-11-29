import type { AnalysisChartContext } from '@/views/smart-bi/components/analysis/analysisBullets';
import { summarizeRows } from '@/views/smart-bi/components/analysis/pageAiChat';
import type { CostDeviationCase, CostDeviationThresholds } from '@/api/costDeviationCases';
import { i18n } from '@/i18n';

export interface CostDeviationAiInput {
  cases: readonly CostDeviationCase[];
  thresholds: CostDeviationThresholds;
  openOnly: boolean;
  loading: boolean;
  /** 异常列表读取失败的原因; 失败时列表为空 ⛔ 不能说成「没有异常」。 */
  error: string;
}

/** 与页面「差异金额」列同一口径: 无权限写「无权查看」, 算不出写「未知」, ⛔ 不补 0。 */
export function costDeviationAmountText(c: Pick<CostDeviationCase, 'priceMasked' | 'amountVariance' | 'sourceType'>): string {
  if (c.priceMasked) return '无权查看';
  if (c.amountVariance == null) return '未知';
  return c.sourceType === 'MATERIAL_BALANCE' ? `约 ¥${c.amountVariance}（估）` : `¥${c.amountVariance}`;
}

const pct = (v: number | null) => (v == null ? '未配置' : `${v}%`);

/** 成本损耗异常页「问 AI」上下文: 阈值配置 + 当前列表里的异常。 */
export function buildCostDeviationAiContexts(input: CostDeviationAiInput): AnalysisChartContext[] {
  const dataScope = input.openOnly ? '只看未处理' : '全部（含已处理）';
  const thresholdText = `成本差异阈值 ${pct(input.thresholds.variancePct)}，物料损耗阈值 ${pct(input.thresholds.balancePct)}`
    + (input.thresholds.variancePct == null && input.thresholds.balancePct == null ? '；未配置告警阈值，本厂不会生成异常' : '');
  let dataSummary: string;
  const unavailableMetrics: string[] = [];
  if (input.error) {
    dataSummary = `读取失败：${input.error}`;
    unavailableMetrics.push('异常列表');
  } else if (input.loading && !input.cases.length) {
    dataSummary = '尚未加载';
    unavailableMetrics.push('异常列表');
  } else if (!input.cases.length) {
    dataSummary = '没有异常';
  } else {
    dataSummary = `共 ${input.cases.length} 条。` + summarizeRows(input.cases, (c) =>
      `${c.sourceLabel} ${c.planNumber ?? '未知计划'} ${c.productName ?? '未知'}：${c.summary}，差异金额 ${costDeviationAmountText(c)}，负责人 ${c.ownerName ?? '未指定'}，${c.stageLabel}`, 8);
  }
  return [
    { key: 'deviation-thresholds', title: i18n.global.t('common.pageAiCtx.alertThreshold'), dataSummary: thresholdText },
    { key: 'deviation-cases', title: i18n.global.t('common.pageAiCtx.costDeviation'), dataSummary, dataScope, unavailableMetrics },
  ];
}
