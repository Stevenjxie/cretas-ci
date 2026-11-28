/**
 * 生产异常预警 → 页面「问 AI」上下文 (B525)。纯函数。
 * 汇总读取失败或字段缺失时如实标为不可用，⛔ 不当 0 (页面卡片印 0 是另一回事)。
 */
import type { AnalysisChartContext } from '@/views/smart-bi/components/analysis/analysisBullets';
import { summarizeRows } from '@/views/smart-bi/components/analysis/pageAiChat';
import { i18n } from '@/i18n';

export interface AlertSummaryInput {
  criticalCount?: number;
  warningCount?: number;
  activeCount?: number;
  resolvedToday?: number;
}

export interface AlertRowInput {
  level: string;
  alertType: string;
  metricName: string;
  description: string;
  currentValue: number | null;
  baselineValue: number | null;
  deviationPercent: number | null;
  status: string;
  productName?: string;
  createdAt: string;
}

export interface AlertDashboardAiInput {
  summary: AlertSummaryInput;
  summaryLoaded: boolean;
  summaryError: string;
  alerts: readonly AlertRowInput[];
  totalAlerts: number;
  alertsLoaded: boolean;
  alertsError: string;
  /** 已翻成中文的筛选条件 (空 = 全部) */
  filterStatusLabel: string;
  filterLevelLabel: string;
  page: number;
  labels: {
    level: (v: string) => string;
    status: (v: string) => string;
    alertType: (v: string) => string;
    metric: (v: string) => string;
  };
}

const SUMMARY_FIELDS: Array<[keyof AlertSummaryInput, string]> = [
  ['criticalCount', '严重告警'], ['warningCount', '警告'], ['activeCount', '待处理'], ['resolvedToday', '今日已解决'],
];

export function buildAlertDashboardAiContexts(input: AlertDashboardAiInput): AnalysisChartContext[] {
  let summaryCtx: AnalysisChartContext;
  const summaryBase = { key: 'alert-summary', title: i18n.global.t('common.pageAiCtx.alertSummary'), dataScope: '全部告警的当前状态' };
  if (input.summaryError) {
    summaryCtx = { ...summaryBase, dataSummary: `汇总读取失败：${input.summaryError}`, unavailableMetrics: SUMMARY_FIELDS.map(([, n]) => n) };
  } else if (!input.summaryLoaded) {
    summaryCtx = { ...summaryBase, dataSummary: '尚未加载', unavailableMetrics: SUMMARY_FIELDS.map(([, n]) => n) };
  } else {
    const missing = SUMMARY_FIELDS.filter(([k]) => input.summary[k] == null).map(([, n]) => n);
    summaryCtx = {
      ...summaryBase,
      dataSummary: SUMMARY_FIELDS.map(([k, n]) => `${n} ${input.summary[k] ?? '—'}`).join('；'),
      unavailableMetrics: missing,
    };
  }

  const listBase = {
    key: 'alert-list',
    title: i18n.global.t('common.pageAiCtx.alertList'),
    dataScope: `状态：${input.filterStatusLabel || '全部'}，级别：${input.filterLevelLabel || '全部'}，第 ${input.page} 页`,
  };
  let listCtx: AnalysisChartContext;
  if (input.alertsError) {
    listCtx = { ...listBase, dataSummary: `列表读取失败：${input.alertsError}` };
  } else if (!input.alertsLoaded) {
    listCtx = { ...listBase, dataSummary: '尚未加载' };
  } else if (!input.alerts.length) {
    listCtx = { ...listBase, dataSummary: '当前筛选下没有生产异常预警' };
  } else {
    const L = input.labels;
    listCtx = {
      ...listBase,
      dataSummary: `共 ${input.totalAlerts} 条，本页 ${input.alerts.length} 条：${summarizeRows(input.alerts, (a) => {
        const values = a.currentValue == null ? '' : `，当前 ${a.currentValue}${a.baselineValue == null ? '' : ` / 基线 ${a.baselineValue}`}${a.deviationPercent == null ? '' : ` (偏离 ${a.deviationPercent}%)`}`;
        return `[${L.level(a.level)}·${L.status(a.status)}] ${L.alertType(a.alertType)}${a.productName ? ` ${a.productName}` : ''} ${L.metric(a.metricName)}${values}，${a.createdAt}`;
      }, 8)}`,
    };
  }
  return [summaryCtx, listCtx];
}
