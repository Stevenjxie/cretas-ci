import { describe, expect, it } from 'vitest';
import { productCostCell } from '../productCost';

describe('product cost masking', () => {
  const labels = { price: '无权限查看', secret: '已保密' };
  it('shows the returned amount when visible', () => {
    expect(productCostCell(12.34, {}, labels)).toContain('12.34');
    expect(productCostCell(12.3456, {}, labels, true)).toBe('¥12.3456');
    expect(productCostCell(12.3456, {}, labels)).toBe('¥12.35');
  });
  it('keeps both null and unexpected values masked', () => {
    expect(productCostCell(null, { priceMasked: true }, labels)).toBe(labels.price);
    expect(productCostCell(42, { priceMasked: true }, labels)).toBe(labels.price);
    expect(productCostCell(null, { secretMasked: true }, labels)).toBe(labels.secret);
    expect(productCostCell(42, { secretMasked: true }, labels)).toBe(labels.secret);
  });
});
