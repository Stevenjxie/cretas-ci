import type { ExternalMaterialIssue } from '@/api/smartbi/factoryGold';

export const LOW_PRICE_RATIO = 0.1;
export function blacklakeMaterialTrends(issues: ExternalMaterialIssue[], month: string) {
  const rows = issues.filter(row => row.issueDate.startsWith(month));
  const meatPrices = rows.filter(row => /牛|猪|羊|鸡|肉/.test(row.materialName ?? '') && row.unit?.toUpperCase() === 'KG')
    .map(row => row.effectiveUnitPrice).filter((price): price is number => price != null && price > 0).sort((a, b) => a - b);
  const middle = Math.floor(meatPrices.length / 2);
  const median = meatPrices.length ? (meatPrices[middle] + meatPrices[Math.floor((meatPrices.length - 1) / 2)]) / 2 : null;
  const groups = new Map<string, { code: string; name: string; unit: string; amount: number; points: ExternalMaterialIssue[] }>();
  for (const row of rows) {
    const key = `${row.materialCode}\u0000${row.unit ?? ''}`;
    const group = groups.get(key) ?? { code: row.materialCode, name: row.materialName || row.materialCode, unit: row.unit ?? '', amount: 0, points: [] };
    group.amount += row.issueCost ?? 0;
    if (row.effectiveUnitPrice != null && row.effectiveUnitPrice > 0) group.points.push(row);
    groups.set(key, group);
  }
  return [...groups.values()].sort((a, b) => b.amount - a.amount).map(group => ({
    ...group,
    points: group.points.sort((a, b) => a.issueDate.localeCompare(b.issueDate)),
    warning: /半成品|缓化料/.test(group.name) || (median != null && group.unit.toUpperCase() === 'KG'
      && group.points.some(row => row.effectiveUnitPrice! < median * LOW_PRICE_RATIO)),
  }));
}
