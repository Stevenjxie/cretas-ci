import type { AnalysisChartContext } from '@/views/smart-bi/components/analysis/analysisBullets';
import { summarizeRows } from '@/views/smart-bi/components/analysis/pageAiChat';
import { i18n } from '@/i18n';

export interface DataCompletenessAiModule {
  entityType: string;
  overallCompleteness: number;
  totalRecords: number;
  fieldCompleteness: Record<string, number>;
}

export interface DataCompletenessAiInput<T extends DataCompletenessAiModule = DataCompletenessAiModule> {
  modules: readonly T[];
  selected: T | null;
  loading: boolean;
  /** 页面显示的错误文字 (含接口返回失败)。 */
  error: string;
  serviceAvailable: boolean;
  entityLabel: (type: string) => string;
  fieldLabel: (field: string) => string;
  /** 模块卡上的附加说明 (POS 日期范围 / 菜品数), 没有返回空串。 */
  moduleMeta: (m: T) => string;
}

/** 数据完整度页「问 AI」上下文: 总览 + 各模块 + 当前选中模块的字段完整度 (低的在前)。 */
export function buildDataCompletenessAiContexts<T extends DataCompletenessAiModule>(input: DataCompletenessAiInput<T>): AnalysisChartContext[] {
  const notReady = !input.serviceAvailable ? '数据完整度服务暂不可用'
    : input.error ? `读取失败：${input.error}`
      : (input.loading && !input.modules.length) ? '尚未加载' : '';
  if (notReady) {
    return [{ key: 'completeness-overview', title: i18n.global.t('common.pageAiCtx.dataCompleteness'), dataSummary: notReady, unavailableMetrics: ['完整度'] }];
  }
  if (!input.modules.length) {
    return [{ key: 'completeness-overview', title: i18n.global.t('common.pageAiCtx.dataCompleteness'), dataSummary: '没有可检测的业务模块数据', unavailableMetrics: ['完整度'] }];
  }
  const avg = Math.round(input.modules.reduce((sum, m) => sum + m.overallCompleteness, 0) / input.modules.length * 10) / 10;
  const records = input.modules.reduce((sum, m) => sum + m.totalRecords, 0);
  const contexts: AnalysisChartContext[] = [
    {
      key: 'completeness-overview',
      title: i18n.global.t('common.pageAiCtx.dataCompleteness'),
      dataSummary: `平均完整度 ${avg}%；${input.modules.length} 个模块；共 ${records} 条记录`,
    },
    {
      key: 'completeness-modules',
      title: i18n.global.t('common.pageAiCtx.moduleCompleteness'),
      dataSummary: summarizeRows(input.modules, (m) => {
        const meta = input.moduleMeta(m);
        return `${input.entityLabel(m.entityType)} ${m.overallCompleteness.toFixed(1)}%（${m.totalRecords} 条${meta ? `，${meta}` : ''}）`;
      }, 10),
    },
  ];
  if (input.selected) {
    const fields = Object.entries(input.selected.fieldCompleteness).sort((a, b) => a[1] - b[1]);
    contexts.push({
      key: 'completeness-fields',
      title: i18n.global.t('common.pageAiCtx.fieldCompleteness', { name: input.entityLabel(input.selected.entityType) }),
      dataSummary: summarizeRows(fields, ([field, v]) => `${input.fieldLabel(field)} ${v.toFixed(1)}%`, 12) || '没有字段数据',
      dataScope: `${input.selected.totalRecords} 条记录，按完整度从低到高`,
    });
  }
  return contexts;
}
