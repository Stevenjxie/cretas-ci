import { describe, expect, it } from 'vitest';
import { addInventoryQuantities } from './inventoryQuantity';
import { readFileSync } from 'node:fs';
import { resolve } from 'node:path';

describe('inventory quantity adjustment', () => {
  it('retains six decimal places without floating point residue', () => {
    expect(addInventoryQuantities(10.123456, -0.000001)).toBe(10.123455);
    expect(addInventoryQuantities(0.1, 0.2)).toBe(0.3);
  });

  it('wires adjustment and wastage inputs to six-decimal steps', () => {
    const inventory = readFileSync(resolve(__dirname, 'index.vue'), 'utf8');
    const wastage = readFileSync(resolve(__dirname, '../wastage-reports/index.vue'), 'utf8');
    expect(inventory).toContain('addInventoryQuantities(current, delta)');
    expect(inventory).toMatch(/v-model\.number="adjustForm\.adjustQuantity"[^>]*step="0\.000001"/);
    expect(wastage).toMatch(/v-model\.number="createForm\.wastageQty"[^>]*:min="0\.000001"[^>]*step="0\.000001"/);
  });
});
