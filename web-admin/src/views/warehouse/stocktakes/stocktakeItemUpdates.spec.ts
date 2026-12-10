import { describe, expect, it } from 'vitest';
import { buildStocktakeItemUpdates } from './stocktakeItemUpdates';

describe('buildStocktakeItemUpdates', () => {
  it('keeps counted zero quantities and omits untouched rows', () => {
    expect(buildStocktakeItemUpdates([
      { id: 'counted', actualQty: 0, notes: '盘亏清零' },
      { id: 'untouched', actualQty: null, notes: '' },
      { id: 'positive', actualQty: 2.5, notes: '' },
    ])).toEqual([
      { itemId: 'counted', actualQty: 0, notes: '盘亏清零' },
      { itemId: 'positive', actualQty: 2.5, notes: '' },
    ]);
  });

  it('submits all six decimal places', () => {
    expect(buildStocktakeItemUpdates([{ id: 'raw', actualQty: 10.123456, notes: '' }]))
      .toEqual([{ itemId: 'raw', actualQty: 10.123456, notes: '' }]);
  });
});
