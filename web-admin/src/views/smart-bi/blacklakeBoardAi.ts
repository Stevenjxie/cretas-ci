/**
 * 黑湖固定 BI 页面级「问 AI」与综合分析条目 (B529 / B530)。
 * 问题文本带上焦点（图名、点、数值）和该点原始行摘要，AI 只回答这一个点。
 */
import type { AskAiRequest } from './chartFocus';
import { formatBiValue, type FixedChart } from './blacklakeFixedBi';

type Translate = (key: string, values?: Record<string, string | number>) => string;
const MAX_QUESTION = 1000;

export function askAiSeed(request: AskAiRequest, t: Translate): string {
  const evidence = request.focus?.evidence;
  const text = evidence
    ? `${request.question}\n${t('common.blacklakeFixed.drill.evidence', { rows: evidence })}`
    : request.question;
  return text.slice(0, MAX_QUESTION);
}

export function synthesisItems(findings: readonly string[], notices: readonly string[], charts: readonly FixedChart[]): string[] {
  return [
    ...findings,
    ...notices,
    ...charts.map(chart => `${chart.title}: ${formatBiValue(chart.total, chart.unit).trim()}`),
  ];
}
