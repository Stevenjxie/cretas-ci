import type { IssueIngredient, MaterialConsumption } from '../../../services/api/materialConsumptionApiClient';

export interface IssueLine {
  materialTypeId: string;
  materialName: string;
  unit: string;
  planned: number | null;
  consumed: number;
  remaining: number | null;
}

type Actual = Pick<MaterialConsumption, 'quantity' | 'materialTypeId' | 'unit'>;
const rounded = (value: number) => Number(value.toFixed(8));

export function mergeIssueLines(items: IssueIngredient[], units: number, actuals: Actual[]): IssueLine[] {
  const rows = new Map<string, IssueLine>();
  for (const { materialTypeId, materialName, unit, standardQuantity } of items) {
    if (!materialTypeId) continue;
    const key = JSON.stringify([materialTypeId, unit]);
    const prior = rows.get(key);
    const planned = standardQuantity == null || units <= 0 || prior?.planned === null
      ? null : rounded((prior?.planned ?? 0) + standardQuantity * units);
    rows.set(key, { materialTypeId, materialName, unit, planned, consumed: 0, remaining: null });
  }
  for (const actual of actuals) {
    const row = rows.get(JSON.stringify([actual.materialTypeId, actual.unit]));
    if (row) row.consumed = rounded(row.consumed + actual.quantity);
  }
  return Array.from(rows.values(), row => ({
    ...row, remaining: row.planned == null ? null : Math.max(0, rounded(row.planned - row.consumed)),
  }));
}

interface StockLot {
  id: string;
  batchNumber: string;
  materialTypeId: string;
  status: string;
  quantityUnit?: string;
  currentQuantity?: number;
  remainingQuantity?: number;
  expireDate?: string | null;
}

export function availableLots(lots: StockLot[], line: Pick<IssueLine, 'materialTypeId' | 'unit'>, today: string) {
  // Keep MaterialBatchRepository.findAvailableBatchesFEFO order, including undated lots.
  return lots.map(lot => ({ ...lot, available: lot.currentQuantity ?? lot.remainingQuantity ?? 0 }))
    .filter(lot => lot.id && lot.materialTypeId === line.materialTypeId && lot.quantityUnit === line.unit
      && lot.status.toUpperCase() === 'AVAILABLE' && lot.available > 0
      && (!lot.expireDate || lot.expireDate >= today));
}
