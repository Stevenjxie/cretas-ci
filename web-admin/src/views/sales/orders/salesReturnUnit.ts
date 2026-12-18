export interface SalesReturnUnitSnapshot {
  sourceUnit: string;
  baseUnit?: string;
  packagingSpecId?: string;
  packagingFactor?: number;
}

export function returnUnitOptions(snapshot: SalesReturnUnitSnapshot): string[] {
  const source = snapshot.sourceUnit.trim();
  const base = String(snapshot.baseUnit || '').trim();
  const factor = Number(snapshot.packagingFactor);
  if (!source) return [];
  if (!base || !snapshot.packagingSpecId || !Number.isFinite(factor) || factor <= 0 || source === base) return [source];
  return [source, base];
}

export function returnQuantityInSourceUnit(quantity: number, selectedUnit: string, snapshot: SalesReturnUnitSnapshot): number | null {
  const value = Number(quantity);
  const source = snapshot.sourceUnit.trim();
  const base = String(snapshot.baseUnit || '').trim();
  const factor = Number(snapshot.packagingFactor);
  if (!Number.isFinite(value) || value <= 0 || !source || !returnUnitOptions(snapshot).includes(selectedUnit)) return null;
  if (selectedUnit === source) return Number(value.toFixed(6));
  if (selectedUnit === base && Number.isFinite(factor) && factor > 0) return Number((value / factor).toFixed(6));
  return null;
}

export function returnQuantityLimitInSelectedUnit(maxSourceQuantity: number, selectedUnit: string, snapshot: SalesReturnUnitSnapshot): number {
  const max = Number(maxSourceQuantity);
  const factor = Number(snapshot.packagingFactor);
  if (!Number.isFinite(max) || max < 0) return 0;
  if (selectedUnit === snapshot.baseUnit && Number.isFinite(factor) && factor > 0) return Number((max * factor).toFixed(6));
  return Number(max.toFixed(6));
}
