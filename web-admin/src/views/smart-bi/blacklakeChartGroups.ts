import type { FixedBiModule, FixedChart } from './blacklakeFixedBi';
import type { ExternalMaterialIssue } from '@/api/smartbi/factoryGold';

export interface IssueFindingInput { total: number; peak: string; highest: number; missing: number }

export function issueValueChart(rows: ExternalMaterialIssue[], daily: boolean, title: string, basis: string,
  describe?: (input: IssueFindingInput) => string): FixedChart | null {
  const values = new Map<string, number>();
  let missing = 0;
  for (const row of rows) {
    if (row.issueCost == null) { missing += 1; continue; }
    const label = daily ? row.issueDate : (row.materialName || row.materialCode);
    values.set(label, (values.get(label) ?? 0) + row.issueCost);
  }
  if (!values.size) return null;
  const points = [...values].map(([label, value]) => ({ label, value })).sort(daily ? (a, b) => a.label.localeCompare(b.label) : (a, b) => b.value - a.value).slice(0, daily ? undefined : 10);
  const total = [...values.values()].reduce((sum, value) => sum + value, 0);
  const highest = points.reduce((high, point) => point.value > high.value ? point : high);
  const finding = describe ? describe({ total, peak: highest.label, highest: highest.value, missing }) : basis;
  return { key: daily ? 'issues-daily' : 'issues-value', title, unit: '元', kind: daily ? 'line' : 'bar', points,
    total: points.reduce((sum, point) => sum + point.value, 0), previous: null, finding, basis };
}

export type ChartGroup = 'finished' | 'cost' | 'quality' | 'stage' | 'issues';
export const chartGroups: ChartGroup[] = ['finished', 'cost', 'quality', 'stage', 'issues'];
export function chartGroup(key: string): ChartGroup | null {
  if (key.startsWith('finished-') || key.startsWith('products-')) return 'finished';
  if (key.startsWith('cost-')) return 'cost';
  if (key.startsWith('quality-')) return 'quality';
  if (key.startsWith('stage-')) return 'stage';
  if (key.startsWith('issues-') || key.startsWith('issue-price-')) return 'issues';
  return null;
}
export function chartsForModule(charts: FixedChart[], module: FixedBiModule): FixedChart[] {
  if (module === 'kpi' || module === 'indicator' || module === 'cost') return [];
  if (module === 'finance' || module === 'costVariance' || module === 'costExceptions') return charts.filter(c => chartGroup(c.key) === 'cost');
  if (module === 'production') return charts.filter(c => ['quality', 'stage'].includes(chartGroup(c.key) ?? ''));
  if (module === 'trend') return charts.filter(c => c.key.startsWith('finished-') || c.key === 'cost-daily' || c.key === 'issues-daily');
  return charts;
}
export function featuredCharts(charts: FixedChart[], module: FixedBiModule): FixedChart[] {
  const groups = chartGroups.map(group => charts.filter(c => chartGroup(c.key) === group));
  const preferred = groups.map((items, index) => items.find(c => index === 0 ? c.key === 'finished-KG' : index === 1 ? c.key === 'cost-product' : index === 2 ? c.key.includes('砍排修油') && c.total > 0 : index === 3 ? c.key.includes('出料') : c.key === 'issues-value' || c.key === 'issues-daily') ?? items[0]).filter((c): c is FixedChart => !!c);
  return preferred.slice(0, module === 'report' ? 3 : 6);
}
