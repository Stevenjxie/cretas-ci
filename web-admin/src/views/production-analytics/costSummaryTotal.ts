import { useT } from '@/i18n-pilot/useT';
import { isAnyProcessSecretHidden } from '@/utils/processSecretField';

const { t } = useT();

export interface CostStatus {
  costComplete?: boolean;
  missingCostItems?: string[] | null;
  costNote?: string | null;
}

export interface CostSummaryRow extends CostStatus {
  totalCost?: number | null;
  knownCostSubtotal?: number | null;
  priceMasked?: boolean;
}

export function costReasons(row: CostStatus): string[] {
  const labels = (row.missingCostItems ?? []).map(item => {
    const key = 'production.costStatus.' + item.split(':')[0];
    const label = t(key);
    return label === key ? item : label;
  });
  if (row.costNote) labels.push(row.costNote);
  return [...new Set(labels)];
}

export function incompleteCost(row: CostStatus, extra: string[] = []): string {
  return [t('production.costStatus.incomplete'), ...new Set([...costReasons(row), ...extra])].join(' · ');
}

export const costHidden = (row: CostSummaryRow) =>
  isAnyProcessSecretHidden(row, ['totalCost', 'knownCostSubtotal']);

export function needsCost(row: CostSummaryRow): boolean {
  return !row.priceMasked && !costHidden(row) && (row.costComplete === false || row.totalCost == null);
}

export function costSummaryTotal(rows: readonly CostSummaryRow[], money: (v?: number | null) => string): string {
  let total: number | null = null;
  let partial = false;
  let unknown = 0;
  let secret = 0;
  const reasons = new Set<string>();
  for (const row of rows) {
    if (costHidden(row)) {
      secret += 1;
      continue;
    }
    if (row.priceMasked) return '—';
    const amount = row.totalCost ?? row.knownCostSubtotal;
    if (amount != null) total = (total ?? 0) + amount;
    if (needsCost(row)) {
      if (amount == null) unknown++;
      partial = true;
      costReasons(row).forEach(reason => reasons.add(reason));
    }
  }
  const notes: string[] = [];
  if (unknown) notes.push(t('production.costStatus.unknown', { count: unknown }));
  else if (partial) notes.push(t('production.costStatus.partial'));
  if (secret) notes.push(t('production.costStatus.excluded', { count: secret }));
  notes.push(...reasons);
  return notes.length ? `${money(total)}（${notes.join('，')}）` : money(total);
}
