import { describe, expect, it } from 'vitest';
import { costSummaryTotal, incompleteCost } from '../costSummaryTotal';
import zh from '@/locales/zh-CN/production.json';
import en from '@/locales/en-US/production.json';
import itCatalog from '@/locales/it-IT/production.json';
import { secretAwareCell } from '@/utils/processSecretField';
import { batchCostState, type BatchCostEvidence } from '@/views/production/batches/batchCostEvidence';

const money = (v?: number | null) => (v == null ? '—' : '¥' + Number(v).toFixed(2));
const secretRow = {
  totalCost: null,
  knownCostSubtotal: null,
  seasoningCost: null,
  processSecret: { visibility: 'TOTALS_ONLY', hiddenFields: ['totalCost', 'knownCostSubtotal', 'seasoningCost'] },
};

describe('成本汇总: 工艺保密隐藏的成本', () => {
  it('counts both pending orders including zero and positive subtotals', () => {
    const rows = [0, 6.4925].map(knownCostSubtotal => ({ totalCost: null, costComplete: false, knownCostSubtotal }));
    expect(costSummaryTotal(rows, money)).toBe('¥6.49（含 2 单待补成本）');
    expect(costSummaryTotal([...rows, { totalCost: null }, secretRow], money))
      .toBe('¥6.49（含 3 单待补成本，不含 1 单已保密）');
  });

  it('translates hover reasons without exposing codes or internal details', () => {
    expect(incompleteCost({ missingCostItems: [
      'PINNED_BOM_OUTPUT_BASIS_UNVERIFIABLE:id:v3', 'NO_COST_COLLECTED', 'PACKAGING_PRICE:RMT_123',
      'PACKAGING_PRICE:RMT_456', 'NEW_CODE:private',
    ] })).toBe('成本不完整 · 无法核实锁定配方的标准产量 · 尚未归集成本 · 包材缺少单价 · 请核对缺失的成本记录');
  });

  it('has all cost reason labels in each supported production catalog', () => {
    const codes = [
      'EQUIPMENT_COST', 'OTHER_COST', 'LABOR_COST_UNKNOWN', 'LABOR_TIME_DETAIL_MISSING', 'LABOR_RATE_OR_TIME',
      'PINNED_BOM_SNAPSHOT_MISSING', 'SEMI_FINISHED_OR_FINISHED_FEED_PRICE',
      'fallback', 'RAW_MATERIAL_PRICE', 'PACKAGING_PRICE',
      'SEASONING_PRICE', 'NO_COST_COLLECTED', 'SETTLEMENT_SEMI_TRANSFER_COST',
      'SETTLEMENT_MANUAL_SEMI_COST_BATCH_MISSING', 'BOM_VERSION_MIXED', 'PINNED_BOM_SNAPSHOT_UNAVAILABLE',
      'PINNED_BOM_OUTPUT_BASIS_UNVERIFIABLE', 'PINNED_BOM_ITEMS_MISSING', 'ESTIMATED_AUX_RATIO_MISSING',
      'ESTIMATED_AUX_PRICE_MISSING', 'ESTIMATED_AUX_RAW_BASIS_UNVERIFIABLE', 'AUX_ESTIMATED',
      'AUX_PARTIALLY_RECORDED', 'PACKAGING_REFERENCE_PRICE', 'PRODUCTION_REPORT_INCOMPLETE',
      'QUALITY_COUNT_UNVERIFIED', 'OUTPUT_WEIGHT_UNVERIFIED', 'JOINT_OUTPUT_UNVERIFIED',
      'JOINT_ALLOCATION_UNVERIFIED', 'COST_TOTAL_UNVERIFIED', 'COST_MASKED',
    ];
    for (const catalog of [zh, en, itCatalog] as Record<string, string>[]) {
      for (const code of codes) {
        const key = 'production.costStatus.' + code;
        expect(catalog[key], key).toMatch(/\S/);
        expect(catalog[key]).not.toBe(code);
      }
    }
  });

  it('does not invent a zero when every cost is unknown', () => {
    const missing = { totalCost: null, knownCostSubtotal: null, costComplete: false, costNote: 'B2' };
    expect(costSummaryTotal([missing], money)).toBe('—（含 1 单待补成本，B2）');
    expect(costSummaryTotal([{ totalCost: 0 }, missing], money)).toBe('¥0.00（含 1 单待补成本，B2）');
    expect(costSummaryTotal([{ totalCost: 20 }, { totalCost: null }], money)).toBe('¥20.00（含 1 单待补成本）');
  });

  it('合计不把已保密的行当 0 悄悄加进去, 而是标出不含几单', () => {
    expect(costSummaryTotal([{ totalCost: 100 }, secretRow, { totalCost: 50 }], money))
      .toBe('¥150.00（不含 1 单已保密）');
  });

  it('待补和已保密同时出现时两个都标', () => {
    expect(costSummaryTotal([{ totalCost: null, knownCostSubtotal: 30 }, secretRow], money))
      .toBe('¥30.00（含 1 单待补成本，不含 1 单已保密）');
  });

  it('成本没采集齐的保密行 (完整成本本来就是 null, 只有已知合计被隐藏) 也算已保密', () => {
    const partialSecret = {
      totalCost: null,
      knownCostSubtotal: null,
      processSecret: { visibility: 'TOTALS_ONLY', hiddenFields: ['knownCostSubtotal'] },
    };
    expect(costSummaryTotal([{ totalCost: 100 }, partialSecret], money)).toBe('¥100.00（不含 1 单已保密）');
    expect(batchCostState({ hasData: true, priceMasked: false, calculationStatus: 'PARTIAL', costComplete: false,
      ...partialSecret } as BatchCostEvidence, false, '')).toBe('SECRET');
  });

  it('阴性对照: 没有保密行时合计照旧', () => {
    expect(costSummaryTotal([{ totalCost: 100 }, { totalCost: 50 }], money)).toBe('¥150.00');
  });

  it('单元格: 被隐藏的显示已保密, 没价格的仍是 —', () => {
    expect(secretAwareCell(secretRow, 'seasoningCost', (v) => money(v as number | null))).toBe('已保密');
    expect(secretAwareCell({ seasoningCost: null }, 'seasoningCost', (v) => money(v as number | null))).toBe('—');
    expect(secretAwareCell({ seasoningCost: 12.5 }, 'seasoningCost', (v) => money(v as number | null))).toBe('¥12.50');
  });
});
