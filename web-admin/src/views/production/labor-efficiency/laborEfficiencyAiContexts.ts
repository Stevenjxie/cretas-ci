/**
 * 人效对比分析 → 页面「问 AI」上下文 (B525)。纯函数。
 * 金额字段对非财务角色是 null (@PriceSensitive)：如实列为不可用，⛔ 不当 0、不重算。
 */
import type { AnalysisChartContext } from '@/views/smart-bi/components/analysis/analysisBullets';
import { summarizeRows } from '@/views/smart-bi/components/analysis/pageAiChat';
import type { LaborEfficiencyCompareDTO } from '@/api/laborEfficiency';
import { i18n } from '@/i18n';

export interface LaborEfficiencyAiInput {
  rows: readonly LaborEfficiencyCompareDTO[];
  startDate: string;
  endDate: string;
  productName: string;
  loaded: boolean;
  loadError: string;
}

const STATUS_TEXT: Record<string, string> = { OK: '正常', NORMAL: '正常', WARNING: '预警', CRITICAL: '严重超支' };
const money = (v: number | null | undefined) => (v == null ? '—' : `¥${v.toFixed(2)}`);

export function buildLaborEfficiencyAiContexts(input: LaborEfficiencyAiInput): AnalysisChartContext[] {
  const dataScope = `${input.startDate} 至 ${input.endDate}，${input.productName || '全部产品'}，实际 vs 报价人工成本`;
  const base = { key: 'labor-cost-compare', title: i18n.global.t('common.pageAiCtx.batchLaborCost'), dataScope };
  if (input.loadError) return [{ ...base, dataSummary: `加载失败：${input.loadError}`, unavailableMetrics: ['人工成本偏差'] }];
  if (!input.loaded) return [{ ...base, dataSummary: '尚未加载', unavailableMetrics: ['人工成本偏差'] }];
  if (!input.rows.length) return [{ ...base, dataSummary: '所选日期范围没有可对比的批次' }];

  const counts = new Map<string, number>();
  for (const r of input.rows) {
    const label = STATUS_TEXT[r.varianceStatus] ?? String(r.varianceStatus);
    counts.set(label, (counts.get(label) ?? 0) + 1);
  }
  const unavailable: string[] = [];
  if (input.rows.every((r) => r.actualLaborCostPerKg == null && r.actualLaborCostPerBox == null)) {
    unavailable.push('报价/实际人工成本 (当前账号无价格权限或无数据)');
  }
  if (input.rows.every((r) => r.varianceRate == null)) unavailable.push('偏差率');
  // 偏差最大的在前，未知偏差排最后
  const sorted = [...input.rows].sort((a, b) => (b.varianceRate ?? -Infinity) - (a.varianceRate ?? -Infinity));
  const statusText = [...counts.entries()].map(([k, n]) => `${k} ${n}`).join('、');
  return [{
    ...base,
    dataSummary: `共 ${input.rows.length} 个批次 (${statusText})。按偏差率降序：${summarizeRows(sorted, (r) => {
      const rate = r.varianceRate == null ? '偏差率 —' : `偏差率 ${r.varianceRate > 0 ? '+' : ''}${r.varianceRate.toFixed(2)}%`;
      return `${r.batchNumber}(${r.productName}) 报价 ${money(r.quotedLaborCostPerKg)}/kg、实际 ${money(r.actualLaborCostPerKg)}/kg，报价 ${money(r.quotedLaborCostPerBox)}/箱、实际 ${money(r.actualLaborCostPerBox)}/箱，${rate}，${STATUS_TEXT[r.varianceStatus] ?? r.varianceStatus}`;
    }, 8)}`,
    unavailableMetrics: unavailable,
  }];
}
