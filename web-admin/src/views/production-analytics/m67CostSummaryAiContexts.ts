import type { AnalysisChartContext } from '@/views/smart-bi/components/analysis/analysisBullets';
import { summarizeRows } from '@/views/smart-bi/components/analysis/pageAiChat';
import { PROCESS_SECRET_LABEL, isAnyProcessSecretHidden, isProcessSecretHidden } from '@/utils/processSecretField';
import { costMoney } from './costMoney';
import { useT } from '@/i18n-pilot/useT';
import { costSummaryTotal, needsCost, incompleteCost, costHidden, type CostSummaryRow } from './costSummaryTotal';
import { i18n } from '@/i18n';

export interface M67CostSummaryAiRow extends CostSummaryRow {
  orderNumber?: string;
  productName?: string;
  skuCode?: string;
  overallYieldRate?: number | null;
}

export interface M67CostSummaryAiInput {
  rows: readonly M67CostSummaryAiRow[];
  range: readonly [string, string] | null | undefined;
  loading: boolean;
  error: string;

  masked: boolean;
}

/** 成本汇总 (M67) 页「问 AI」上下文: 只交页面上那张表; 金额按后端脱敏 (null) 照实写「—」, 不补 0。 */
export function buildM67CostSummaryAiContexts(input: M67CostSummaryAiInput): AnalysisChartContext[] {
  const dataScope = input.range?.length ? `下单日 ${input.range[0]} 至 ${input.range[1]}` : '未选区间';
  const unavailableMetrics: string[] = [];
  let dataSummary: string;
  if (input.error) {
    dataSummary = `读取失败：${input.error}`;
    unavailableMetrics.push('总成本', '出成率');
  } else if (input.loading && !input.rows.length) {
    dataSummary = '尚未加载';
    unavailableMetrics.push('总成本', '出成率');
  } else if (!input.rows.length) {
    dataSummary = '该区间无含生产批次的订单';
  } else {
    const { t } = useT();
    const rows = input.rows.map(row => input.masked || row.priceMasked
      ? { ...row, priceMasked: true, totalCost: null, knownCostSubtotal: null } : row);
    const list = summarizeRows(rows, (row) => {
      const yieldText = isProcessSecretHidden(row, 'overallYieldRate') ? `出成率${PROCESS_SECRET_LABEL}`
        : row.overallYieldRate == null ? '出成率 —' : `出成率 ${(row.overallYieldRate * 100).toFixed(1)}%`;
      const costText = isAnyProcessSecretHidden(row, ['totalCost', 'knownCostSubtotal']) ? `总成本${PROCESS_SECRET_LABEL}`
        : row.totalCost != null ? `总成本 ${costMoney(row.totalCost)}`
          : row.knownCostSubtotal != null ? `已知成本 ${costMoney(row.knownCostSubtotal)}（待补）` : '总成本 —';
      return `${row.orderNumber ?? '—'} ${row.productName || row.skuCode || '—'}：${yieldText}，${costText}${needsCost(row) ? ` · ${incompleteCost(row)}` : ''}`;
    }, 10);
    const partial = rows.some(needsCost);
    const hasAnyCost = rows.some(row => !costHidden(row) && (row.totalCost != null || row.knownCostSubtotal != null));
    if (partial) unavailableMetrics.push(t('production.costStatus.incomplete'));
    else if (!hasAnyCost) unavailableMetrics.push('总成本（无价格权限或未采集）');
    const total = partial
      ? ` · costComplete=false · ${t('production.costStatus.subtotal')} ${costSummaryTotal(rows, costMoney)}`
      : hasAnyCost ? `，合计总成本 ${costSummaryTotal(rows, costMoney)}` : '';
    dataSummary = `${input.rows.length} 张订单${total}。${list}`;
  }
  return [{ key: 'cost-summary-table', title: i18n.global.t('common.pageAiCtx.costSummary'), dataSummary, dataScope, unavailableMetrics }];
}
