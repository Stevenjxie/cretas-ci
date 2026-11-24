import { readdirSync, readFileSync, statSync } from 'node:fs';
import { join } from 'node:path';
import { describe, expect, it } from 'vitest';
import { summarizeFinishedStock } from '@/views/warehouse/inventory-total/finishedGoodsSummary';
import { finishedGoodsAvailable, finishedGoodsPhysical } from '../finishedGoodsBalance';

describe('成品余量口径', () => {
  it('没有抽样字段时和以前一样，有抽样时扣净额', () => {
    const batch = { producedQuantity: '10', shippedQuantity: 3, reservedQuantity: 1 };
    expect(finishedGoodsAvailable(batch)).toBe(6);
    expect(finishedGoodsPhysical({ ...batch, sampleConsumedQuantity: 2 })).toBe(5);
    expect(finishedGoodsAvailable({ ...batch, sampleConsumedQuantity: '2.0000' })).toBe(4);
  });

  it('库存汇总扣抽样', () => {
    const row = { id: 'A', factoryId: 'F', productTypeId: 'P', unit: 'kg', producedQuantity: 10, shippedQuantity: 1,
      reservedQuantity: 2 };
    expect(summarizeFinishedStock([row])[0]).toMatchObject({ quantity: 9, available: 7 });
    expect(summarizeFinishedStock([{ ...row, sampleConsumedQuantity: 4 }])[0]).toMatchObject({ quantity: 5, available: 3 });
  });

  it('页面不再手写「产量减已发货」', () => {
    const offenders: string[] = [];
    let scanned = 0;
    const walk = (dir: string) => {
      for (const name of readdirSync(dir)) {
        const path = join(dir, name);
        if (statSync(path).isDirectory()) {
          if (name !== '__tests__') walk(path);
        } else if (/\.(vue|ts)$/.test(name) && !/\.(spec|test)\.ts$/.test(name)) {
          scanned += 1;
          const text = readFileSync(path, 'utf8');
          if (/producedQuantity[^;{}<>\"']{0,60}?\s-\s[^;{}<>\"']{0,60}?shippedQuantity/.test(text)) offenders.push(path);
        }
      }
    };
    walk(join(process.cwd(), 'src'));
    expect(scanned).toBeGreaterThan(500);
    expect(offenders.map(path => path.replace(/\\/g, '/').split('/src/')[1])).toEqual(['utils/finishedGoodsBalance.ts']);
  });
});
