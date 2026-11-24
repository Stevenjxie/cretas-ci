import { describe, expect, it } from 'vitest';
import { defaultFinishedWarehouse, isGramSalesUnit, salesTaxRateIsValid } from './salesOrderEntryFields';

describe('sales order entry fields', () => {
  it('ignores remembered raw and inactive warehouses', () => {
    const fixtures = [
      { code: 'RAW', type: 'RAW', isActive: true },
      { code: 'OLD', type: 'FINISHED', isActive: false },
      { code: 'FG', type: 'FINISHED', isActive: true },
    ];
    expect(defaultFinishedWarehouse(fixtures, 'RAW')).toBe('FG');
    expect(defaultFinishedWarehouse(fixtures.slice(0, 2), 'OLD')).toBe('');
    expect(defaultFinishedWarehouse([...fixtures, { code: 'FG2', type: 'FINISHED' }])).toBe('');
    expect(defaultFinishedWarehouse([...fixtures, { code: 'FG2', type: 'FINISHED' }], 'FG2')).toBe('FG2');
  });

  it('shows the net-content prompt for gram units without changing the order unit', () => {
    expect(isGramSalesUnit('g')).toBe(true);
    expect(isGramSalesUnit('克')).toBe(true);
    expect(isGramSalesUnit('kg')).toBe(false);
    expect(isGramSalesUnit('盒')).toBe(false);
  });

  it('allows directly entered decimal tax points within the inclusive range', () => {
    for (const rate of [0, 9.75, 100]) expect(salesTaxRateIsValid(rate)).toBe(true);
    for (const rate of [-1, 100.01, undefined, NaN]) expect(salesTaxRateIsValid(rate)).toBe(false);
  });
});
