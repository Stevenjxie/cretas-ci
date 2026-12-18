import { readFileSync } from 'node:fs';
import { resolve } from 'node:path';
import { describe, expect, it } from 'vitest';

const source = readFileSync(resolve(process.cwd(), 'src/views/system/products/index.vue'), 'utf8');

describe('SKU inventory quantity unit context', () => {
  it('makes the SKU base unit explicit for warning threshold and MOQ', () => {
    expect(source).toContain("key: 'inventoryWarningThreshold'");
    expect(source).toContain("key: 'minimumOrderQuantity'");
    const reset = source.slice(source.indexOf('function resetForm()'), source.indexOf('function handleAdd()'));
    expect(reset).toContain('formData.inventoryWarningThreshold = undefined');
    expect(reset).toContain('formData.minimumOrderQuantity = undefined');
    expect(source).toContain("common.product_inventory.unit_not_set_sys1218");
    expect(source).toContain("common.product_inventory.select_unit_before_quantity_sys1218");
  });

  it('explains that both values use the selected SKU sales unit', () => {
    expect(source).toContain("common.product_inventory.unit_hint_sys1218");
    expect(source).toContain('class="inventory-unit-hint"');
  });
});
