import type { AnalysisChartContext } from '@/views/smart-bi/components/analysis/analysisBullets';
import { plainNumber, summarizeRows } from '@/views/smart-bi/components/analysis/pageAiChat';
import type { DataIssues, ExternalIntegrationView, MatchState, ReportComparison } from '@/api/externalIntegrations';
import { i18n } from '@/i18n';

export interface ExternalSoftwareAiInput {
  loading: boolean;
  error: string;
  /** 已授权的黑湖接入 (没有 = 本厂未授权外部软件)。 */
  integration: ExternalIntegrationView | null;
  comparison: ReportComparison | null;
  dataIssues: DataIssues | null;
  issueError: string;
  stateLabels: Record<MatchState, string>;
}

function num(v: number | null | undefined, unit?: string | null): string {
  if (v == null) return '没有记录';
  return `${plainNumber(v, 3)}${unit ? ` ${unit}` : ''}`;
}

/** 外部软件对照页「问 AI」上下文: 接入状态 / 报工对照 / 需修正清单, 全是页面上已读到的数。 */
export function buildExternalSoftwareAiContexts(input: ExternalSoftwareAiInput): AnalysisChartContext[] {
  const { integration, comparison, dataIssues } = input;
  if (input.error && !integration) {
    return [{ key: 'external-source', title: i18n.global.t('common.pageAiCtx.externalCompare'), dataSummary: `读取失败：${input.error}`, unavailableMetrics: ['报工对照'] }];
  }
  if (!integration) {
    return [{
      key: 'external-source',
      title: i18n.global.t('common.pageAiCtx.externalCompare'),
      dataSummary: input.loading ? '尚未加载' : '本厂未授权外部软件接口，没有对照数据',
      unavailableMetrics: ['报工对照'],
    }];
  }
  const label = integration.label;
  const sourceSummary = [
    integration.connected
      ? `外部数据时点 ${integration.lastCollectedAt ?? '未知'}（北京时间）${integration.stale ? '，超过 36 小时没有新采集，可能过期' : ''}`
      : (integration.reason ?? '外部数据未接入（找平台）'),
    ...integration.datasets.map((d) => `${d.label} ${d.rowCount} 行汇总，采集于 ${d.collectedAt}`),
  ].join('；');
  const contexts: AnalysisChartContext[] = [{ key: 'external-source', title: i18n.global.t('common.pageAiCtx.sourceData', { source: label }), dataSummary: sourceSummary }];

  if (input.error) {
    contexts.push({ key: 'report-comparison', title: i18n.global.t('common.pageAiCtx.workReportCompare'), dataSummary: `读取失败：${input.error}`, unavailableMetrics: [i18n.global.t('common.pageAiCtx.workReportCompare')] });
  } else if (comparison && comparison.available) {
    const counts: Record<MatchState, number> = { MATCH: 0, DIFF: 0, UNIT_MISMATCH: 0, EXTERNAL_ONLY: 0, CRETAS_ONLY: 0 };
    for (const row of comparison.rows) counts[row.state] += 1;
    const countText = (Object.keys(counts) as MatchState[]).map((s) => `${input.stateLabels[s]} ${counts[s]}`).join('，');
    const attention = comparison.rows.filter((row) => row.state !== 'MATCH');
    const rows = summarizeRows(attention, (row) => `${row.reportDate} ${row.productName} ${row.processName || '工序未填'}：Cretas ${num(row.cretasGoodQty, row.cretasUnit)}，${label} ${num(row.externalGoodQty, row.externalUnit)}，${input.stateLabels[row.state]}`, 8);
    contexts.push({
      key: 'report-comparison',
      title: i18n.global.t('common.pageAiCtx.workReportCompare'),
      dataSummary: `共 ${comparison.rows.length} 行（${countText}）${comparison.cretasTruncated ? '；Cretas 一侧记录过多只比了最近一部分，没列出的不代表一致' : ''}${rows ? `。不一致的行：${rows}` : ''}`,
      dataScope: `报工日 ${comparison.from ?? '?'} 至 ${comparison.to ?? '?'}，外部数据时点 ${comparison.asOf ?? '未知'}`,
    });
  } else if (comparison) {
    contexts.push({ key: 'report-comparison', title: i18n.global.t('common.pageAiCtx.workReportCompare'), dataSummary: comparison.reason ?? '外部数据未接入，对照列暂无数字', unavailableMetrics: [i18n.global.t('common.pageAiCtx.workReportCompare')] });
  }

  if (input.issueError) {
    contexts.push({ key: 'data-issues', title: i18n.global.t('common.pageAiCtx.sourceDataIssues', { source: label }), dataSummary: `读取失败：${input.issueError}`, unavailableMetrics: ['需修正清单'] });
  } else if (dataIssues && dataIssues.available) {
    const byType = dataIssues.counts.filter((c) => c.count > 0).map((c) => `${c.label} ${c.count} 条`).join('，');
    const rows = summarizeRows(dataIssues.issues, (i) => `${i.reportDate} ${i.productName} ${i.processName || '工序未填'}：${i.typeLabel}`, 8);
    contexts.push({
      key: 'data-issues',
      title: i18n.global.t('common.pageAiCtx.sourceDataIssues', { source: label }),
      dataSummary: dataIssues.total === 0 ? '未发现需修正的数据' : `共 ${dataIssues.total} 条（${byType}）。${rows}`,
      dataScope: `${dataIssues.from ?? '?'} 至 ${dataIssues.to ?? '?'}`,
    });
  }
  return contexts;
}
