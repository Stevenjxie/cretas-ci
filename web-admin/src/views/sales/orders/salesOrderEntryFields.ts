import { canonicalUnitCodeKeepingCount } from '@/utils/unitPricing';

export function isGramSalesUnit(unit: unknown): boolean {
  return typeof unit === 'string' && canonicalUnitCodeKeepingCount(unit) === 'g';
}

export function defaultFinishedWarehouse(
  warehouses: ReadonlyArray<{ code?: unknown; type?: unknown; isActive?: unknown }>,
  rememberedCode = '',
): string {
  const choices = warehouses
    .filter(warehouse => warehouse.isActive !== false && String(warehouse.type).toUpperCase() === 'FINISHED')
    .map(warehouse => typeof warehouse.code === 'string' ? warehouse.code : '')
    .filter(Boolean);
  if (choices.includes(rememberedCode)) return rememberedCode;
  return choices.length === 1 ? choices[0]! : '';
}

export function salesTaxRateIsValid(value: unknown): boolean {
  return typeof value === 'number' && Number.isFinite(value) && value >= 0 && value <= 100;
}
