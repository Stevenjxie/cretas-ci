/**
 * 工序级投入产出对比 → 页面「问 AI」上下文 (B525)。纯函数；只交当前页签上展示的数据。
 * 标题由页面传入 (页面已有的 i18n 文案)，摘要正文是给 AI 的数字，不进界面。
 */
import type { AnalysisChartContext } from '@/views/smart-bi/components/analysis/analysisBullets';
import { summarizeRows } from '@/views/smart-bi/components/analysis/pageAiChat';
import type { ProcessYieldAgg, SummaryKpi } from './processIoSummary';

export interface ProcessIoBalanceRow {
  processName: string;
  level: string;
  unit: string | null;
  input: number | null;
  output: number | null;
  unexplained: number | null;
  unexplainedPct: number | null;
}

export interface ProcessIoBalancePlan {
  planNumber: string | null;
  productName: string | null;
  rows: ProcessIoBalanceRow[];
}

export interface ProcessIoAiInput {
  activeTab: 'summary' | 'balance';
  titles: { summary: string; balance: string };
  rows: readonly ProcessYieldAgg[];
  kpi: SummaryKpi;
  dateRange: readonly [string, string] | null;
  productName: string;
  loaded: boolean;
  loadError: string;
  balance: { warnPct: number; redPct: number; plans: readonly ProcessIoBalancePlan[] };
  balanceDate: string;
  balanceLoaded: boolean;
  balanceError: string;
}

const pct = (v: number | null | undefined) => (v == null ? '算不出' : `${v}%`);
const q = (v: number | null | undefined, unit: string | null | undefined) => (v == null ? '—' : `${v}${unit ? ` ${unit}` : ''}`);

const LEVEL_TEXT: Record<string, string> = {
  BALANCED: '平衡', WARN: '预警', RED: '超差', UNIT_INCOMPARABLE: '单位不可比', NO_INPUT: '无投入',
};

function summaryContext(input: ProcessIoAiInput): AnalysisChartContext {
  const dataScope = `${input.dateRange?.[0] ? `${input.dateRange[0]} 至 ${input.dateRange[1]}` : '全部日期'}，${input.productName || '全部产品'}`;
  const base = { key: 'process-io-summary', title: input.titles.summary, dataScope };
  if (input.loadError) return { ...base, dataSummary: `加载失败：${input.loadError}`, unavailableMetrics: ['工序转化率', '损耗率'] };
  if (!input.loaded) return { ...base, dataSummary: '尚未加载', unavailableMetrics: ['工序转化率', '损耗率'] };
  if (!input.rows.length) return { ...base, dataSummary: '所选范围没有工序投入产出记录' };
  const k = input.kpi;
  const unavailable: string[] = [];
  if (k.avgConversion == null) unavailable.push('平均转化率');
  if (k.avgWastage == null) unavailable.push('平均损耗率');
  const rows = summarizeRows(input.rows, (r) => {
    const rate = r.conversionRate == null ? '转化率算不出 (单位不可比或缺投入/产出)' : `转化率 ${r.conversionRate}%，损耗率 ${pct(r.wastageRate)}`;
    return `${r.processName} 投入 ${q(r.inputQuantity, r.inputUnit ?? r.unit)} → 产出 ${q(r.outputQuantity, r.outputUnit ?? r.unit)}，${rate}，${r.batchCount} 批`;
  }, 10);
  return {
    ...base,
    dataSummary: `工序 ${k.processCount} 道 (${k.comparableCount} 道可计算)；平均转化率 ${pct(k.avgConversion)}；平均损耗率 ${pct(k.avgWastage)}；低效工序 (<80%) ${k.lowEfficiencyCount} 道。明细：${rows}`,
    unavailableMetrics: unavailable,
  };
}

function balanceContext(input: ProcessIoAiInput): AnalysisChartContext {
  const dataScope = `${input.balanceDate}，未解释差异 >${input.balance.warnPct}% 预警、>${input.balance.redPct}% 超差`;
  const base = { key: 'process-material-balance', title: input.titles.balance, dataScope };
  if (input.balanceError) return { ...base, dataSummary: `加载失败：${input.balanceError}`, unavailableMetrics: ['物料平衡'] };
  if (!input.balanceLoaded) return { ...base, dataSummary: '尚未加载', unavailableMetrics: ['物料平衡'] };
  if (!input.balance.plans.length) return { ...base, dataSummary: '当天没有可做物料平衡的生产计划' };
  const lines = input.balance.plans.flatMap((plan) => plan.rows.map((row) => ({ plan, row })));
  return {
    ...base,
    dataSummary: `${input.balance.plans.length} 个计划：${summarizeRows(lines, ({ plan, row }) =>
      `${plan.productName ?? '未命名产品'}(${plan.planNumber ?? '—'}) ${row.processName} 投入 ${q(row.input, row.unit)} 产出 ${q(row.output, row.unit)} 未解释 ${q(row.unexplained, row.unit)}${row.unexplainedPct == null ? '' : ` (${row.unexplainedPct}%)`} ${LEVEL_TEXT[row.level] ?? row.level}`, 10)}`,
  };
}

export function buildProcessIoAiContexts(input: ProcessIoAiInput): AnalysisChartContext[] {
  return [input.activeTab === 'balance' ? balanceContext(input) : summaryContext(input)];
}
