import type { ExternalProductionOverview } from '@/api/smartbi/factoryGold';
import { toUtcDateString } from '@/utils/dateFormat';

const DAY_MS = 86400000;
const SHANGHAI_OFFSET_MS = 8 * 3600000;

export interface BlacklakeGapDays {
  /** 快照已覆盖、但报工条数为 0 的日子 —— 才算「没有报工」。 */
  missing: string[];
  low: string[];
  /** 快照采集当天及之后：快照还没覆盖，显示「尚未同步」，不算没有报工。 */
  pending: string[];
}

/** 快照采集时刻的北京时间日期（报工日期按北京时间记）。 */
export function collectedBusinessDate(collectedAt: string): string | null {
  const time = Date.parse(collectedAt);
  return Number.isFinite(time) ? toUtcDateString(new Date(time + SHANGHAI_OFFSET_MS)) : null;
}

/**
 * B524：近七天报工缺口。dailyReportCounts 是 GROUP BY 结果，没有行的日子会缺；
 * weekEnd 是业务今天，可能晚于最后一次同步。与 Python factory_charts/blacklake_gaps.classify 同口径：
 * 采集当天及之后的日子快照还没覆盖（pending），只有已覆盖且条数为 0 的才算没有报工。
 */
export function blacklakeGapDays(data: ExternalProductionOverview): BlacklakeGapDays | null {
  if (!data.snapshotCollectedAt || !data.dailyReportCounts) return null;
  const collectedDay = collectedBusinessDate(data.snapshotCollectedAt);
  const end = Date.parse(`${data.weekEnd}T00:00:00Z`);
  if (!collectedDay || !Number.isFinite(end)) return null;
  const counts = [...data.dailyReportCounts].sort((a, b) => a.date.localeCompare(b.date));
  const result: BlacklakeGapDays = { missing: [], low: [], pending: [] };
  for (let offset = 6; offset >= 0; offset--) {
    const date = toUtcDateString(new Date(end - offset * DAY_MS));
    if (data.earliestActivityDate && date < data.earliestActivityDate) continue;
    if (date >= collectedDay) { result.pending.push(date); continue; }
    const count = counts.find(row => row.date === date)?.count ?? 0;
    const prior = counts.filter(row => row.date < date && row.count > 0).slice(-14);
    if (!count) result.missing.push(date);
    else if (prior.length && count < prior.reduce((sum, row) => sum + row.count, 0) / prior.length * 0.2) result.low.push(date);
  }
  return result;
}
