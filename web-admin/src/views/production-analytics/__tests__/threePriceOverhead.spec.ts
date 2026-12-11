import { describe, expect, it } from 'vitest';
import { readFileSync } from 'node:fs';
import { resolve } from 'node:path';
import { overheadNote, OVERHEAD_NO_COMPLETIONS_TEXT } from '../threePriceOverhead';

describe('三价对比: 标准成本的制费说明 (B520)', () => {
  it('当月无完工时显示原因, 不显示成 ¥0.00', () => {
    const note = overheadNote({ unit: '盒', overheadUnitCost: null, overheadStatus: 'NO_COMPLETIONS', overheadMonth: '2026-12' });
    expect(note).toEqual({ text: '本月无完工，制费无法分摊', tone: 'warn' });
    expect(OVERHEAD_NO_COMPLETIONS_TEXT).toBe('本月无完工，制费无法分摊');
    expect(note?.text).not.toContain('0.00');
  });

  it('已分摊时显示单位制费、单位和所用月份', () => {
    expect(overheadNote({ unit: '盒', overheadUnitCost: 5, overheadStatus: 'ALLOCATED', overheadMonth: '2026-11' }))
      .toEqual({ text: '含制费 ¥5.00/盒（2026-11）', tone: 'info' });
  });

  it('无价格权限时不显示任何制费信息, 即使误带了金额', () => {
    expect(overheadNote({ unit: '盒', overheadUnitCost: null, overheadStatus: 'HIDDEN_BY_PERMISSION', overheadMonth: '2026-11' })).toBeNull();
    expect(overheadNote({ unit: '盒', overheadUnitCost: 5, overheadStatus: 'HIDDEN_BY_PERMISSION' })).toBeNull();
  });

  it('未配置 / 不适用 / 旧后端无字段时不显示', () => {
    expect(overheadNote({ overheadStatus: 'NOT_CONFIGURED' })).toBeNull();
    expect(overheadNote({ overheadStatus: 'NOT_APPLICABLE' })).toBeNull();
    expect(overheadNote({})).toBeNull();
  });

  it('状态是已分摊但金额缺失时不编一个数', () => {
    expect(overheadNote({ overheadStatus: 'ALLOCATED', overheadUnitCost: null })).toBeNull();
  });

  it('页面在标准成本列里真的用了这段说明', () => {
    const page = readFileSync(resolve(__dirname, '../ThreePriceComparison.vue'), 'utf-8');
    expect(page).toContain("from './threePriceOverhead'");
    expect(page).toMatch(/overheadNote\(row\)/);
  });
});
