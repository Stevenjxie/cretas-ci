import { describe, expect, it } from 'vitest';
import type { ExternalMaterialIssue } from '@/api/smartbi/factoryGold';
import { blacklakeMaterialTrends } from '../blacklakeMaterialTrend';

const issue = (code: string, name: string, amount: number, price: number, unit = 'KG'): ExternalMaterialIssue => ({
  lineId: code, issueDate: '2026-11-14', workOrderCode: null, materialCode: code, materialName: name,
  unit, quantity: amount / price, issueCost: amount, effectiveUnitPrice: price, priceSource: 'reported',
});
describe('Blacklake material trends', () => {
  it('orders by amount and warns for semi-finished and unusually low meat prices', () => {
    const rows = blacklakeMaterialTrends([
      issue('A', '51厂牛腩', 1192249, 47), issue('BCP2', '盒马牛腩块', 993784.32, 43),
      issue('C', '巴西/504厂牛腩', 553779.27, 28), issue('BCP1', '缓化料', 11405.02, 0.15),
      issue('D', '牛肉', 500, 1), issue('D', '牛肉', 500, 45), issue('E', '牛肉', 300, 45),
    ], '2026-11');
    expect(rows.slice(0, 3).map(row => row.code)).toEqual(['A', 'BCP2', 'C']);
    expect(rows.find(row => row.code === 'BCP1')?.warning).toBe(true);
    expect(rows.find(row => row.code === 'D')?.warning).toBe(true);
    expect(rows.find(row => row.code === 'A')?.warning).toBe(false);
    expect(rows.find(row => row.code === 'BCP2')?.warning).toBe(false);
    expect(blacklakeMaterialTrends([issue('X', '牛肉', 1, 20)], '2026-10')).toEqual([]);
  });
});
