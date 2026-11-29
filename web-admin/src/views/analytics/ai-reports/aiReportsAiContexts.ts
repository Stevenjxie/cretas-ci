/**
 * AI 经营报告 → 页面「问 AI」上下文 (B525)。纯函数。
 * 打开了某份报告时交这份报告的类型/期间/正文要点 (截断)；否则交报告列表概况。标题由页面传入 (i18n)。
 */
import type { AnalysisChartContext } from '@/views/smart-bi/components/analysis/analysisBullets';
import { summarizeRows } from '@/views/smart-bi/components/analysis/pageAiChat';
import { markdownToPlainSummary } from '@/utils/markdownPlain';
import type { AIReportDetail, AIReportSummary } from '@/api/aiReports';

export interface AiReportsAiInput {
  titles: { list: string; detail: string; latestArchive: string };
  typeLabels: Record<string, string>;
  filterLabel: string;
  reports: readonly AIReportSummary[];
  loaded: boolean;
  listError: string;
  /** 当前打开的报告详情 (弹窗开着才传) */
  opened: AIReportDetail | null;
  openedError: string;
  latestArchived: { detail: AIReportDetail; summary: string } | null;
}

const OPENED_BODY_LIMIT = 700;
const ARCHIVE_BODY_LIMIT = 400;

const period = (r: Pick<AIReportSummary, 'periodStart' | 'periodEnd'> | undefined) =>
  (r && (r.periodStart || r.periodEnd) ? `${r.periodStart || '—'} 至 ${r.periodEnd || '—'}` : '期间未知');

function bodyOf(detail: AIReportDetail): string {
  return detail.reportAnalysis ?? detail.analysis ?? '';
}

export function buildAiReportsAiContexts(input: AiReportsAiInput): AnalysisChartContext[] {
  const contexts: AnalysisChartContext[] = [];

  if (input.openedError) {
    contexts.push({ key: 'opened-report', title: input.titles.detail, dataSummary: `报告读取失败：${input.openedError}` });
  } else if (input.opened) {
    const meta = input.reports.find((r) => r.id === input.opened?.reportId);
    const type = meta ? (input.typeLabels[meta.reportType] ?? meta.reportType) : '报告';
    const failed = input.opened.generationStatus === 'FAILED' || !input.opened.success;
    const body = markdownToPlainSummary(bodyOf(input.opened), OPENED_BODY_LIMIT);
    contexts.push({
      key: 'opened-report',
      title: input.titles.detail,
      dataSummary: failed
        ? `${type} #${input.opened.reportId} 生成失败：${input.opened.errorMessage || '无原因'}`
        : `${type} #${input.opened.reportId}，生成于 ${input.opened.generatedAt || '—'}。正文要点：${body || '正文为空'}`,
      dataScope: period(meta),
    });
  }

  if (input.latestArchived) {
    const text = markdownToPlainSummary(input.latestArchived.summary || bodyOf(input.latestArchived.detail), ARCHIVE_BODY_LIMIT);
    contexts.push({
      key: 'latest-archive',
      title: input.titles.latestArchive,
      dataSummary: text || '归档报告正文为空',
    });
  }

  const listBase = { key: 'report-list', title: input.titles.list, dataScope: `类型筛选：${input.filterLabel}` };
  if (input.listError) {
    contexts.push({ ...listBase, dataSummary: `报告列表读取失败：${input.listError}` });
  } else if (!input.loaded) {
    contexts.push({ ...listBase, dataSummary: '报告列表尚未加载' });
  } else if (!input.reports.length) {
    contexts.push({ ...listBase, dataSummary: '还没有生成过报告' });
  } else {
    // 有报告正文占篇幅时，列表只列 4 条，整页留在面板 ~1900 字上限内。
    contexts.push({
      ...listBase,
      dataSummary: `共 ${input.reports.length} 份：${summarizeRows(input.reports, (r) => {
        const status = r.generationStatus === 'FAILED' ? `失败 (${r.failureReason || '无原因'})` : '已生成';
        const brief = markdownToPlainSummary(r.financialSummaryText || r.summaryText, 40);
        return `#${r.id} ${input.typeLabels[r.reportType] ?? r.reportType} ${period(r)} ${status}${brief ? `：${brief}` : ''}`;
      }, input.opened || input.latestArchived ? 4 : 8)}`,
    });
  }
  return contexts;
}
