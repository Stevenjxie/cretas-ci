/**
 * BOM 用量对比 → 页面「问 AI」上下文 (B525)。纯函数，只用页面已加载的批次与 KPI；算不出的不写成 0。
 */
import type { AnalysisChartContext } from '@/views/smart-bi/components/analysis/analysisBullets';
import { summarizeRows } from '@/views/smart-bi/components/analysis/pageAiChat';
import { i18n } from '@/i18n';

export interface BomAchievementAiRow {
  batchNumber: string;
  productName?: string;
  productTypeName?: string;
  plannedTotal?: number;
  actualTotal?: number | null;
  achievementRate?: number;
}

export interface BomAchievementAiInput {
  rows: readonly BomAchievementAiRow[];
  kpi: { total: number; avgRate: number | null; overConsumptionCount: number; minRate: number | null };
  /** 页面上 KPI 下方那行口径说明 */
  caliber: string;
  dateRange: readonly [string, string] | null;
  loaded: boolean;
  loadError: string;
}

const rateText = (r: number | null | undefined) => (r == null ? '算不出 (无计划数据)' : `${r}%`);

export function buildBomAchievementAiContexts(input: BomAchievementAiInput): AnalysisChartContext[] {
  const dataScope = `${input.dateRange?.[0] ? `${input.dateRange[0]} 至 ${input.dateRange[1]}` : '全部日期'}，已完成批次，用量比=实际÷BOM理论`;
  const notReady = input.loadError ? `加载失败：${input.loadError}` : (input.loaded ? '' : '尚未加载');
  if (notReady) {
    return [
      { key: 'bom-kpi', title: i18n.global.t('common.pageAiCtx.usageRatioKpis'), dataSummary: notReady, dataScope, unavailableMetrics: ['总批次数', '平均用量比', '用量偏差批次数', '最低用量比'] },
      { key: 'bom-batches', title: i18n.global.t('common.pageAiCtx.batchUsageRatio'), dataSummary: notReady, dataScope, unavailableMetrics: ['各批次用量比'] },
    ];
  }
  if (!input.rows.length) {
    const empty = '所选时间段没有已完成批次';
    return [
      { key: 'bom-kpi', title: i18n.global.t('common.pageAiCtx.usageRatioKpis'), dataSummary: empty, dataScope },
      { key: 'bom-batches', title: i18n.global.t('common.pageAiCtx.batchUsageRatio'), dataSummary: empty, dataScope },
    ];
  }
  const k = input.kpi;
  const unavailable: string[] = [];
  if (k.avgRate == null) unavailable.push('平均用量比');
  if (k.minRate == null) unavailable.push('最低用量比');
  // 偏离 100% 最多的放前面；算不出的排最后。
  const sorted = [...input.rows].sort((a, b) => {
    const da = a.achievementRate == null ? -1 : Math.abs(a.achievementRate - 100);
    const db = b.achievementRate == null ? -1 : Math.abs(b.achievementRate - 100);
    return db - da;
  });
  return [
    {
      key: 'bom-kpi',
      title: i18n.global.t('common.pageAiCtx.usageRatioKpis'),
      dataSummary: `总批次数 ${k.total}；平均用量比 ${rateText(k.avgRate)}；用量偏差批次数 (偏离计划 >5%) ${k.overConsumptionCount}；最低用量比 ${rateText(k.minRate)}${input.caliber ? `；口径：${input.caliber}` : ''}`,
      dataScope,
      unavailableMetrics: unavailable,
    },
    {
      key: 'bom-batches',
      title: i18n.global.t('common.pageAiCtx.batchUsageRatio'),
      dataSummary: `按偏离程度排序：${summarizeRows(sorted, (r) => {
        const actual = r.actualTotal == null ? '实际含工艺保密物料未合计' : `实际 ${r.actualTotal}`;
        return `${r.batchNumber}(${r.productName || r.productTypeName || '未命名产品'}) 计划 ${r.plannedTotal ?? '—'} / ${actual}，用量比 ${rateText(r.achievementRate)}`;
      }, 10)}`,
      dataScope,
    },
  ];
}
