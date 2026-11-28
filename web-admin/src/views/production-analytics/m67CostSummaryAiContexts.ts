import type { AnalysisChartContext } from '@/views/smart-bi/components/analysis/analysisBullets';
import { summarizeRows } from '@/views/smart-bi/components/analysis/pageAiChat';
import { PROCESS_SECRET_LABEL, isAnyProcessSecretHidden, isProcessSecretHidden } from '@/utils/processSecretField';
import { costMoney } from './costMoney';
import { costSummaryTotal } from './costSummaryTotal';
import { i18n } from '@/i18n';

export interface M67CostSummaryAiRow {
  orderNumber?: string;
  productName?: string;
  skuCode?: string;
  overallYieldRate?: number | null;
  totalCost?: number | null;
  knownCostSubtotal?: number | null;
}

export interface M67CostSummaryAiInput {
  rows: readonly M67CostSummaryAiRow[];
  range: readonly [string, string] | null | undefined;
  loading: boolean;
  error: string;
  /** 页面同一判定: 有行的总成本为 null (无价格权限或成本未采集齐)。 */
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
    dataSummary = input.masked ? '无价格查看权限或区间内无订单' : '该区间无含生产批次的订单';
  } else {
    const list = summarizeRows(input.rows, (row) => {
      const yieldText = isProcessSecretHidden(row, 'overallYieldRate') ? `出成率${PROCESS_SECRET_LABEL}`
        : row.overallYieldRate == null ? '出成率 —' : `出成率 ${(row.overallYieldRate * 100).toFixed(1)}%`;
      const costText = isAnyProcessSecretHidden(row, ['totalCost', 'knownCostSubtotal']) ? `总成本${PROCESS_SECRET_LABEL}`
        : row.totalCost != null ? `总成本 ${costMoney(row.totalCost)}`
          : row.knownCostSubtotal != null ? `已知成本 ${costMoney(row.knownCostSubtotal)}（待补）` : '总成本 —';
      return `${row.orderNumber ?? '—'} ${row.productName || row.skuCode || '—'}：${yieldText}，${costText}`;
    }, 10);
    const hasAnyCost = input.rows.some((row) => row.totalCost != null || row.knownCostSubtotal != null);
    if (!hasAnyCost) unavailableMetrics.push('总成本（无价格权限或未采集）');
    const total = hasAnyCost ? `，合计总成本 ${costSummaryTotal([...input.rows], costMoney)}` : '';
    dataSummary = `${input.rows.length} 张订单${total}。${list}`;
  }
  return [{ key: 'cost-summary-table', title: i18n.global.t('common.pageAiCtx.costSummary'), dataSummary, dataScope, unavailableMetrics }];
}
