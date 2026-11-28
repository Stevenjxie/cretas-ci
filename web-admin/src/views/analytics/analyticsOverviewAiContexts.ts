/**
 * 数据分析中心 (分析概览) → 页面「问 AI」上下文 (B525)。纯函数。
 * 读数三态：null = 还没问到或读取失败 (印「—」)；数字 = 真读数 (含 0)。⛔ null 不翻成 0。
 */
import type { AnalysisChartContext } from '@/views/smart-bi/components/analysis/analysisBullets';
import { i18n } from '@/i18n';

type Reading = number | null;

export interface AnalyticsOverviewAiInput {
  loaded: boolean;
  failed: { production: boolean; quality: boolean; warehouse: boolean; equipment: boolean };
  production: { todayOutput: Reading; completedBatches: Reading };
  quality: { totalInspections: Reading; passRate: Reading; pendingCount: Reading };
  warehouse: { totalMaterialBatches: Reading; lowStockCount: Reading };
  equipment: { totalEquipments: Reading; alertCount: Reading };
}

function card(
  key: string,
  title: string,
  loaded: boolean,
  failed: boolean,
  metrics: Array<[string, Reading, string?]>,
  dataScope: string,
): AnalysisChartContext {
  if (!loaded) return { key, title, dataSummary: '尚未加载', dataScope, unavailableMetrics: metrics.map(([n]) => n) };
  if (failed) return { key, title, dataSummary: '读取失败，页面显示「—」', dataScope, unavailableMetrics: metrics.map(([n]) => n) };
  const missing = metrics.filter(([, v]) => v == null).map(([n]) => n);
  return {
    key,
    title,
    dataSummary: metrics.map(([n, v, unit]) => `${n} ${v == null ? '—' : `${v}${unit ?? ''}`}`).join('；'),
    dataScope,
    unavailableMetrics: missing,
  };
}

export function buildAnalyticsOverviewAiContexts(input: AnalyticsOverviewAiInput): AnalysisChartContext[] {
  const q = input.quality;
  const qualityCtx = card('overview-quality', '质量', input.loaded, input.failed.quality, [
    ['合格率', q.passRate, '%'], ['待检', q.pendingCount],
  ], '质量看板当前口径');
  // 没有检验记录时页面不印合格率 (0 次检验的 0% 不是读数)
  if (input.loaded && !input.failed.quality && q.totalInspections === 0) {
    qualityCtx.dataSummary = `检验 0 次，合格率无法计算；待检 ${q.pendingCount ?? '—'}`;
    qualityCtx.unavailableMetrics = ['合格率'];
  }
  return [
    card('overview-production', '生产', input.loaded, input.failed.production, [
      ['今日产量', input.production.todayOutput], ['完成批次', input.production.completedBatches],
    ], '今日'),
    qualityCtx,
    card('overview-warehouse', '仓储', input.loaded, input.failed.warehouse, [
      ['原料批次', input.warehouse.totalMaterialBatches], ['低库存', input.warehouse.lowStockCount],
    ], '当前库存'),
    card('overview-equipment', '设备', input.loaded, input.failed.equipment, [
      ['设备总数', input.equipment.totalEquipments], ['告警', input.equipment.alertCount],
    ], '当前设备状态'),
    {
      key: 'overview-sales-cost',
      title: i18n.global.t('common.pageAiCtx.salesCost'),
      dataSummary: '这两张卡没有接数据来源，页面显示「—」，不是 0',
      unavailableMetrics: ['出货记录', '待发货', '今日成本', '平均成本'],
    },
  ];
}
