import { findDuplicateUnit, normalizeUnitIdentity, type SystemUnit } from '@/api/systemUnits';

const PACKAGE_CATEGORIES = new Set(['COUNT', 'PACKAGE']);

/** 采购规格只允许计数/包装量纲；编辑时保留当前历史值用于回显。 */
export function supplierPackageUnitOptions(
  units: SystemUnit[],
  currentValues: Array<string | null | undefined> = [],
): SystemUnit[] {
  const result: SystemUnit[] = [];
  const seen = new Set<string>();
  const add = (unit: SystemUnit | null): void => {
    if (!unit || unit.isActive === false || !unit.unitName?.trim()) return;
    const key = normalizeUnitIdentity(unit.unitCode);
    if (seen.has(key)) return;
    seen.add(key);
    result.push(unit);
  };

  for (const value of currentValues) add(findDuplicateUnit(units, [value]));
  for (const unit of units) {
    if (PACKAGE_CATEGORIES.has(String(unit.category || '').trim().toUpperCase())) add(unit);
  }
  return result;
}
