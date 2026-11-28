import type { ExternalProductionOverview, ExternalProductionRow } from '@/api/smartbi/factoryGold';
import type { Period, Snapshot } from './blacklakeFixedBi';
import { toUtcDateString } from '@/utils/dateFormat';

type Translate = (key: string, values?: Record<string, string | number>) => string;

export function detectBlacklakeDataGaps(rows: ExternalProductionRow[], period: Period, collectedAt: string | null,
  latestReportDate: string | null, now = new Date()) {
  const collectedTime = collectedAt ? Date.parse(collectedAt) : NaN;
  if (!Number.isFinite(collectedTime)) return { missing: [], low: [], unavailable: true, stale: false };
  const counts = new Map<string, number>();
  for (const row of rows) counts.set(row.reportDate, (counts.get(row.reportDate) ?? 0) + (row.reportCount ?? 1));
  const missing: string[] = [], low: string[] = [];
  const days = [...counts.keys()].sort();
  for (let time = Date.parse(`${period[0]}T00:00:00Z`); time <= Date.parse(`${period[1]}T00:00:00Z`); time += 86400000) {
    const day = toUtcDateString(new Date(time));
    const count = counts.get(day);
    if (!count) { missing.push(day); continue; }
    const history = days.filter(d => d < day && (counts.get(d) ?? 0) > 0).slice(-14).map(d => counts.get(d) ?? 0);
    if (history.length === 14 && count < history.reduce((a, b) => a + b, 0) / history.length * 0.2) low.push(day);
  }
  const stale = now.getTime() - collectedTime > 36 * 3600000 ||
    (!!latestReportDate && now.getTime() - Date.parse(`${latestReportDate}T23:59:59+08:00`) > 2 * 86400000);
  return { missing, low, unavailable: false, stale };
}

export function blacklakeSynthesis(snapshot: Snapshot, overview: ExternalProductionOverview | null,
  previous: Period | null, t: Translate, history: ExternalProductionRow[] = snapshot.production?.rows ?? [], historyAvailable = true) {
  const rows = snapshot.production?.rows ?? [];
  const number = (n: number, digits: number) => n.toLocaleString(undefined, { minimumFractionDigits: digits, maximumFractionDigits: digits });
  const findings: string[] = [];
  const finished = new Map<string, number>();
  for (const row of rows) if (row.processName === '成品入库' && row.unit) {
    finished.set(row.unit, (finished.get(row.unit) ?? 0) + row.goodQty);
  }
  if (finished.size) findings.push(t('common.blacklakeFixed.synthesis.finished', {
    values: [...finished].map(([unit, value]) => `${number(value, unit.toUpperCase() === 'KG' ? 1 : 0)} ${unit}`).join(' / '),
  }));
  const cost = snapshot.cost;
  if (cost && !cost.permissionMessage && cost.summary?.totalCost != null) {
    const top = cost.products.filter(p => p.totalCost != null).sort((a, b) => (b.totalCost ?? 0) - (a.totalCost ?? 0))[0];
    findings.push(t('common.blacklakeFixed.synthesis.cost', { total: number(cost.summary.totalCost, 2),
      product: top?.productName || top?.productCode || '—', amount: top?.totalCost == null ? '—' : number(top.totalCost, 2) }));
  }
  const groups = new Map<string, ExternalProductionRow[]>();
  for (const row of rows) if (row.processName && row.unit) {
    const key = JSON.stringify([row.processName, row.unit]);
    groups.set(key, [...(groups.get(key) ?? []), row]);
  }
  const positive = new Set<string>();
  const zero = new Set<string>();
  const quality: string[] = [];
  for (const group of groups.values()) {
    const first = group[0];
    const defect = group.reduce((n, row) => n + row.defectQty, 0);
    const good = group.reduce((n, row) => n + row.goodQty, 0);
    if (defect <= 0) { zero.add(first.processName); continue; }
    positive.add(first.processName);
    const days = new Map<string, {good: number; defect: number}>();
    for (const row of group) {
      const day = days.get(row.reportDate) ?? { good: 0, defect: 0 };
      day.good += row.goodQty; day.defect += row.defectQty; days.set(row.reportDate, day);
    }
    const rate = (d: {good: number; defect: number}) => d.good + d.defect > 0 ? 100 * d.defect / (d.good + d.defect) : 0;
    const peak = [...days].sort((a, b) => rate(b[1]) - rate(a[1]))[0];
    quality.push(t('common.blacklakeFixed.synthesis.quality', { process: first.processName, unit: first.unit,
      rate: number(100 * defect / (good + defect), 1), date: peak[0], peak: number(rate(peak[1]), 1) }));
  }
  for (const name of positive) zero.delete(name);
  if (quality.length) findings.push(quality.join('；'));
  if (zero.size) findings.push(t('common.blacklakeFixed.synthesis.zero', { count: zero.size }));
  const warnings: string[] = [];
  if (overview?.stale || cost?.stale) warnings.push(t('common.blacklakeFixed.synthesis.stale'));
  if (cost?.summary?.overheadMissingCount) warnings.push(t('common.blacklakeFixed.synthesis.overhead'));
  // 只取成本的页面（物料均价等）不加载报工快照，不能据此报「未采到快照」。
  if (snapshot.period && (snapshot.production || !snapshot.cost)) {
    const gap = detectBlacklakeDataGaps(history, snapshot.period, snapshot.production ? snapshot.production.snapshotCollectedAt || overview?.snapshotCollectedAt || null : null, overview?.latestReportDate ?? null);
    if (gap.unavailable) warnings.push(t('common.blacklakeFixed.synthesis.gapUnavailable'));
    else {
      if (gap.missing.length) warnings.push(t('common.blacklakeFixed.synthesis.gapMissing', { dates: gap.missing.join(', ') }));
      if (gap.low.length) warnings.push(t('common.blacklakeFixed.synthesis.gapLow', { dates: gap.low.join(', ') }));
      if (!historyAvailable) warnings.push(t('common.blacklakeFixed.synthesis.historyUnavailable'));
      if (gap.stale) warnings.push(t('common.blacklakeFixed.synthesis.stale'));
    }
  }
  const incomplete = !!previous && (!overview?.earliestActivityDate || previous[0] < overview.earliestActivityDate);
  if (incomplete) warnings.push(t('common.blacklakeFixed.synthesis.incomplete'));
  if (warnings.length) findings.push(warnings.join('；'));
  return { findings: findings.slice(0, 5), warning: warnings.join('；'), incomplete };
}
