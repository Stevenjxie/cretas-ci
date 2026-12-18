import { describe, expect, it } from 'vitest';
import { returnQuantityInSourceUnit, returnQuantityLimitInSelectedUnit, returnUnitOptions } from '../salesReturnUnit';

const snapshot = { sourceUnit: '箱', baseUnit: '盒', packagingSpecId: 'spec-1', packagingFactor: 10 };

describe('sales return unit conversion', () => {
  it('allows only the source and valid snapshot base unit', () => {
    expect(returnUnitOptions(snapshot)).toEqual(['箱', '盒']);
    expect(returnUnitOptions({ sourceUnit: '箱', baseUnit: '盒', packagingFactor: 10 })).toEqual(['箱']);
  });

  it('converts selected base quantity back to the order unit with fixed precision', () => {
    expect(returnQuantityInSourceUnit(25, '盒', snapshot)).toBe(2.5);
    expect(returnQuantityInSourceUnit(2.55555555, '箱', snapshot)).toBe(2.555556);
    expect(returnQuantityLimitInSelectedUnit(3, '盒', snapshot)).toBe(30);
  });

  it('fails closed for unsupported units, invalid factors and non-positive values', () => {
    expect(returnQuantityInSourceUnit(10, '袋', snapshot)).toBeNull();
    expect(returnQuantityInSourceUnit(10, '盒', { ...snapshot, packagingFactor: 0 })).toBeNull();
    expect(returnQuantityInSourceUnit(0, '盒', snapshot)).toBeNull();
  });
});
