/**
 * 成品出厂核算 → 页面「问 AI」上下文 (B525)。纯函数，只用页面已算好的读数；
 * 未归集 / 不可计算的成本与出成率如实写明并列入 unavailableMetrics，⛔ 不当 0。
 */
import type { AnalysisChartContext } from '@/views/smart-bi/components/analysis/analysisBullets';
import { summarizeRows } from '@/views/smart-bi/components/analysis/pageAiChat';
import { i18n } from '@/i18n';

export interface M67StepInput {
  processName: string;
  totalInput: number;
  totalOutput: number;
  inputUnit?: string;
  outputUnit?: string;
  /** 0-1 */
  avgYieldRate: number | null;
}

export interface M67CostRowInput {
  name: string;
  amount: number | null;
  perBox: number | null;
  /** 归集状态文案 (已归集 / 已确认 0 / 未归集…) */
  collectionLabel: string;
  complete: boolean;
}

export interface M67YieldCostAiInput {
  /** 订单号或批次号；未选择时为空 */
  target: string;
  mode: 'order' | 'batch';
  loading: boolean;
  error: string;
  costError: string;
  hasData: boolean;
  overallYield: { value: string | number; unit: string; subtitle: string };
  singleBoxCost: number | null;
  singleBoxLaborCost: number | null;
  /** null: 产出不是盒、又缺克重换算，算不出盒数 */
  boxCount: number | null;
  steps: readonly M67StepInput[];
  costRows: readonly M67CostRowInput[];
  totalCost: number | null;
  missingCostItemCount: number;
  recon: { warnMessages: string[]; auxOverCostTotal: number | null; overFeedRate: number | null } | null;
}

const money = (v: number | null) => (v == null ? '未归集' : `¥${v.toFixed(2)}`);
const num1 = (v: number) => Number(v.toFixed(1));

export function buildM67YieldCostAiContexts(input: M67YieldCostAiInput): AnalysisChartContext[] {
  const dataScope = input.target ? `${input.mode === 'batch' ? '批次' : '业务订单'} ${input.target}` : '未选择订单或批次';
  const notReady = input.error
    ? `加载失败：${input.error}`
    : input.loading ? '加载中' : (!input.target || !input.hasData) ? '尚未选择订单或批次，还没有核算数据' : '';
  if (notReady) {
    return [
      { key: 'm67-kpi', title: i18n.global.t('common.pageAiCtx.costingKpis'), dataSummary: notReady, dataScope, unavailableMetrics: ['整批出成率', '单盒成本', '单盒人工', '产出盒数'] },
    ];
  }

  const kpiUnavailable: string[] = [];
  const yieldText = typeof input.overallYield.value === 'number'
    ? `${num1(input.overallYield.value)}${input.overallYield.unit}`
    : `${input.overallYield.value} (${input.overallYield.subtitle})`;
  if (typeof input.overallYield.value !== 'number') kpiUnavailable.push('整批出成率');
  if (input.singleBoxCost == null) kpiUnavailable.push('单盒成本');
  if (input.singleBoxLaborCost == null) kpiUnavailable.push('单盒人工');
  if (input.boxCount == null) kpiUnavailable.push('产出盒数');

  const contexts: AnalysisChartContext[] = [
    {
      key: 'm67-kpi',
      title: i18n.global.t('common.pageAiCtx.costingKpis'),
      dataSummary: `整批出成率 ${yieldText}；单盒成本 ${input.singleBoxCost == null ? `未归集 (${input.missingCostItemCount} 项待处理)` : `${input.singleBoxCost.toFixed(2)} 元/盒`}；单盒人工 ${input.singleBoxLaborCost == null ? '未归集' : `${input.singleBoxLaborCost.toFixed(2)} 元/盒`}；产出盒数 ${input.boxCount == null ? '算不出 (缺克重换算)' : `${num1(input.boxCount)} 盒`}`,
      dataScope,
      unavailableMetrics: kpiUnavailable,
    },
    {
      key: 'm67-step-yield',
      title: i18n.global.t('common.pageAiCtx.stepYield'),
      dataSummary: input.steps.length
        ? summarizeRows(input.steps, (s) => `${s.processName} ${s.totalInput} ${s.inputUnit || 'kg'} → ${s.totalOutput} ${s.outputUnit || 'kg'}，出成率 ${s.avgYieldRate == null ? '算不出' : `${(s.avgYieldRate * 100).toFixed(1)}%`}`, 10)
        : '没有报工工序记录',
      dataScope,
    },
  ];

  const costUnavailable = input.costRows.filter((r) => !r.complete).map((r) => r.name);
  contexts.push({
    key: 'm67-box-cost',
    title: i18n.global.t('common.pageAiCtx.boxCostBreakdown'),
    dataSummary: input.costError
      ? `成本加载失败：${input.costError}`
      : `总成本 ${input.totalCost == null ? `未归集完整 (${input.missingCostItemCount} 项待处理)` : `¥${input.totalCost.toFixed(2)}`}；${input.costRows
        .map((r) => `${r.name} ${r.complete ? `${money(r.amount)}${r.perBox == null ? '' : ` (${r.perBox.toFixed(2)} 元/盒)`}` : r.collectionLabel}`)
        .join('；')}`,
    dataScope,
    unavailableMetrics: input.costError ? ['成本拆解'] : costUnavailable,
  });

  if (input.recon) {
    const r = input.recon;
    contexts.push({
      key: 'm67-aux-recon',
      title: i18n.global.t('common.pageAiCtx.auxPriceRecon'),
      dataSummary: [
        r.overFeedRate == null ? '' : `首道多投率 ${(r.overFeedRate * 100).toFixed(1)}%`,
        r.auxOverCostTotal == null ? '' : `辅料超标成本 ¥${r.auxOverCostTotal.toFixed(2)}`,
        r.warnMessages.length ? `预警：${r.warnMessages.slice(0, 5).join('；')}` : '无预警',
      ].filter(Boolean).join('；'),
      dataScope,
    });
  }
  return contexts;
}
