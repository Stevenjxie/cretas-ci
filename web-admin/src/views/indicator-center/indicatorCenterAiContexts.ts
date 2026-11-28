import type { AnalysisChartContext } from '@/views/smart-bi/components/analysis/analysisBullets';
import { summarizeRows } from '@/views/smart-bi/components/analysis/pageAiChat';
import type { IndicatorValueStatus } from '@/api/indicator';
import { i18n } from '@/i18n';

export interface IndicatorCenterAiIndicator {
  code: string;
  name: string;
  unit?: string;
  lastValue?: number | null;
  valueHidden?: boolean;
  status?: IndicatorValueStatus;
}

export interface IndicatorCenterAiInput {
  indicators: readonly IndicatorCenterAiIndicator[];
  stats: { total: number; available: number; missing: number; failed: number; hidden: number };
  periodLabel: string;
  /** 页面显示的期间错误 / 读取失败文字。 */
  periodError: string | null;
  loading: boolean;
}

const STATUS_TEXT: Record<IndicatorValueStatus, string> = {
  AVAILABLE: '可用',
  NO_DATA: '缺数',
  NOT_COMPUTED: '未计算',
  FAILED: '计算失败',
};

function valueText(i: IndicatorCenterAiIndicator): string {
  // 金额类指标无价格权限: 后端不下发数值, 写「无权限查看」, ⛔ 不当成 0 / 未计算
  if (i.valueHidden) return '无权限查看';
  const status = i.status ?? (i.lastValue == null ? 'NOT_COMPUTED' : 'AVAILABLE');
  if (status !== 'AVAILABLE' || i.lastValue == null) return STATUS_TEXT[status];
  return `${i.lastValue}${i.unit ? ` ${i.unit}` : ''}`;
}

/** 指标中心「问 AI」上下文: 汇总卡 + 指标列表里显示的值。 */
export function buildIndicatorCenterAiContexts(input: IndicatorCenterAiInput): AnalysisChartContext[] {
  const dataScope = input.periodLabel;
  if (input.periodError || (input.loading && !input.indicators.length) || !input.indicators.length) {
    const dataSummary = input.periodError ?? (input.loading ? '尚未加载' : '没有指标');
    return [{ key: 'indicator-summary', title: i18n.global.t('common.pageAiCtx.indicatorCenter'), dataSummary, dataScope, unavailableMetrics: input.periodError || input.loading ? ['指标值'] : [] }];
  }
  const s = input.stats;
  const hiddenCodes = input.indicators.filter((i) => i.valueHidden).map((i) => i.name);
  return [
    {
      key: 'indicator-summary',
      title: i18n.global.t('common.pageAiCtx.indicatorCenter'),
      dataSummary: `总指标 ${s.total} 个${s.hidden ? `（其中 ${s.hidden} 个无权限查看）` : ''}；数据可用 ${s.available}；缺数 ${s.missing}；计算失败 ${s.failed}`,
      dataScope,
    },
    {
      key: 'indicator-list',
      title: i18n.global.t('common.pageAiCtx.indicatorList'),
      dataSummary: summarizeRows(input.indicators, (i) => `${i.name}：${valueText(i)}`, 12),
      dataScope,
      unavailableMetrics: hiddenCodes,
    },
  ];
}
