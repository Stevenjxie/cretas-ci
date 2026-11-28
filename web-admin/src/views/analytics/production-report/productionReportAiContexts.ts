/**
 * 车间实时生产报表 → 页面「问 AI」上下文 (B525)。纯函数，只用页面已加载的数据，不发请求、不编数字。
 */
import type { AnalysisChartContext } from '@/views/smart-bi/components/analysis/analysisBullets';
import { summarizeRows } from '@/views/smart-bi/components/analysis/pageAiChat';

export interface ProductionReportRow {
  productName: string;
  totalQuantity: number;
  unit: string;
}

export interface ProductionReportAiInput {
  rows: readonly ProductionReportRow[];
  /** 至少完成过一次加载 */
  loaded: boolean;
  loadError: string;
  periodLabel: string;
  /** 实际展示的数据区间 (回退时为回退后的区间) */
  window: { start: string; end: string } | null;
  windowNotice: string;
}

const unitOf = (u: string | null | undefined) => (u && u.trim()) || '件';
const qty = (v: number) => v.toLocaleString('zh-CN');

export function buildProductionReportAiContexts(input: ProductionReportAiInput): AnalysisChartContext[] {
  const dataScope = [
    input.window ? `${input.window.start} 至 ${input.window.end}` : '',
    input.periodLabel,
    '已完成报工产量',
    input.windowNotice,
  ].filter(Boolean).join('，');
  const notReady = input.loadError ? `加载失败：${input.loadError}` : (input.loaded ? '' : '尚未加载');
  if (notReady) {
    return [
      { key: 'production-by-product', title: '产品生产统计', dataSummary: notReady, dataScope, unavailableMetrics: ['各产品产量'] },
      { key: 'production-summary', title: '数据汇总', dataSummary: notReady, dataScope, unavailableMetrics: ['产品种类', '总产量', '最高产量产品'] },
    ];
  }
  if (!input.rows.length) {
    const empty = '所选时间段没有生产记录 (没有已完成报工的产量)';
    return [
      { key: 'production-by-product', title: '产品生产统计', dataSummary: empty, dataScope },
      { key: 'production-summary', title: '数据汇总', dataSummary: empty, dataScope },
    ];
  }
  const byUnit = new Map<string, number>();
  for (const row of input.rows) {
    const unit = unitOf(row.unit);
    byUnit.set(unit, (byUnit.get(unit) ?? 0) + row.totalQuantity);
  }
  const totals = [...byUnit.entries()].map(([unit, q]) => `${qty(q)} ${unit}`).join(' + ');
  const top = input.rows[0];
  return [
    {
      key: 'production-by-product',
      title: '产品生产统计',
      dataSummary: `共 ${input.rows.length} 种产品，按产量降序：${summarizeRows(input.rows, (r) => `${r.productName} ${qty(r.totalQuantity)} ${unitOf(r.unit)}`, 10)}`,
      dataScope,
    },
    {
      key: 'production-summary',
      title: '数据汇总',
      dataSummary: `产品种类 ${input.rows.length} 种；总产量 ${totals}${byUnit.size > 1 ? ' (单位不同，分单位合计)' : ''}；最高产量产品 ${top.productName} (${qty(top.totalQuantity)} ${unitOf(top.unit)})`,
      dataScope,
    },
  ];
}
