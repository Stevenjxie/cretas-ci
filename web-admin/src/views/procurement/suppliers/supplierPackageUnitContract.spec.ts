import { describe, expect, it } from 'vitest';
import type { SystemUnit } from '@/api/systemUnits';
import { supplierPackageUnitOptions } from './supplierPackageUnitContract';

const units: SystemUnit[] = [
  { unitCode: 'kg', unitName: '公斤', category: 'WEIGHT', isActive: true },
  { unitCode: 'cm', unitName: '厘米', category: 'LENGTH', isActive: true },
  { unitCode: 'box', unitName: '盒', category: 'PACKAGE', isActive: true },
  { unitCode: 'pcs', unitName: '件', category: 'COUNT', isActive: true },
  { unitCode: 'old-case', unitName: '旧箱', category: 'LENGTH', isActive: true },
  { unitCode: 'disabled-box', unitName: '停用盒', category: 'PACKAGE', isActive: false },
];

describe('supplier package unit contract', () => {
  it('keeps only PACKAGE/COUNT units for new specifications', () => {
    expect(supplierPackageUnitOptions(units).map((unit) => unit.unitCode)).toEqual(['box', 'pcs']);
  });

  it('keeps an active legacy value for edit display without reopening other dimensions', () => {
    expect(supplierPackageUnitOptions(units, ['old-case']).map((unit) => unit.unitCode))
      .toEqual(['old-case', 'box', 'pcs']);
  });

  it('does not reintroduce inactive legacy values', () => {
    expect(supplierPackageUnitOptions(units, ['disabled-box']).map((unit) => unit.unitCode))
      .toEqual(['box', 'pcs']);
  });
});
