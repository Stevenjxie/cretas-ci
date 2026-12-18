import { readFileSync } from 'node:fs';
import { resolve } from 'node:path';
import { describe, expect, it } from 'vitest';

const source = readFileSync(resolve(__dirname, '../detail.vue'), 'utf8');

describe('sales return source-unit evidence', () => {
  it('uses the delivered line unit and packaging snapshot locally, without extra DTO fields', () => {
    expect(source).toContain("unit: String(it.unit || '')");
    expect(source).toContain("packagingSpecId: it.packagingSpecId");
    expect(source).toContain("packagingFactor: it.packagingFactor");
    expect(source).toContain('header: \'退货单位\'');
    expect(source).toContain('quantity: returnQuantityInSourceUnit');
    const payloadStart = source.indexOf('items: selectedItems.map');
    const payloadItems = source.slice(payloadStart, source.indexOf('      })),', payloadStart));
    expect(payloadItems).not.toContain('unit: it.unit');
  });
});
