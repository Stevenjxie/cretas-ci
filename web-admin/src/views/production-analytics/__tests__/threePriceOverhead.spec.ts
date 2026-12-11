import { describe, expect, it } from 'vitest';
import { readFileSync } from 'node:fs';
import { resolve } from 'node:path';
import { overheadMonthLabel, overheadNote } from '../threePriceOverhead';

describe('三价对比: 标准成本旁的制费说明 (B520)', () => {
  it('默认月 (上一个已结束月) 无完工时说「上月」并带出月份, 不显示成 ¥0.00', () => {
    const note = overheadNote({
      unit: '盒', overheadUnitCost: null, overheadStatus: 'NO_COMPLETIONS',
      overheadMonth: '2026-11', overheadMonthBasis: 'LAST_CLOSED_MONTH',
    });
    expect(note).toEqual({ text: '上月（2026-11）无完工，制费无法分摊', tone: 'warn' });
    expect(note?.text).not.toContain('0.00');
    expect(note?.text).not.toContain('本月');
  });

  it('默认月但后端没带月份时仍说「上月无完工，制费无法分摊」', () => {
    expect(overheadNote({ overheadStatus: 'NO_COMPLETIONS', overheadMonthBasis: 'LAST_CLOSED_MONTH' })?.text)
      .toBe('上月无完工，制费无法分摊');
  });

  it('调用方指定的月份直接写月份, 不说「上月」', () => {
    const note = overheadNote({ overheadStatus: 'NO_COMPLETIONS', overheadMonth: '2026-08', overheadMonthBasis: 'REQUESTED' });
    expect(note?.text).toBe('2026-08 无完工，制费无法分摊');
    expect(overheadMonthLabel({ overheadMonth: '2026-08', overheadMonthBasis: 'REQUESTED' })).toBe('2026-08');
  });

  it('已分摊时单列制费和含制费合计, 写明所用月份且不计入偏差', () => {
    expect(overheadNote({
      unit: '盒', overheadUnitCost: 5, standardCostWithOverhead: 15, overheadStatus: 'ALLOCATED',
      overheadMonth: '2026-11', overheadMonthBasis: 'LAST_CLOSED_MONTH',
    })).toEqual({
      text: '制费 ¥5.00/盒，含制费合计 ¥15.00/盒（按上月（2026-11）分摊，不计入偏差）',
      tone: 'info',
    });
  });

  it('已分摊但标准成本口径不全 (没有含制费合计) 时只列制费, 不编合计', () => {
    expect(overheadNote({
      unit: '盒', overheadUnitCost: 5, standardCostWithOverhead: null, overheadStatus: 'ALLOCATED',
      overheadMonth: '2026-11', overheadMonthBasis: 'LAST_CLOSED_MONTH',
    })?.text).toBe('制费 ¥5.00/盒（按上月（2026-11）分摊，不计入偏差）');
  });

  it('无价格权限时不显示任何制费信息, 即使误带了金额', () => {
    expect(overheadNote({ unit: '盒', overheadUnitCost: null, overheadStatus: 'HIDDEN_BY_PERMISSION', overheadMonth: '2026-11' })).toBeNull();
    expect(overheadNote({ unit: '盒', overheadUnitCost: 5, standardCostWithOverhead: 15, overheadStatus: 'HIDDEN_BY_PERMISSION' })).toBeNull();
  });

  it('未配置 / 不适用 / 旧后端无字段时不显示', () => {
    expect(overheadNote({ overheadStatus: 'NOT_CONFIGURED' })).toBeNull();
    expect(overheadNote({ overheadStatus: 'NOT_APPLICABLE' })).toBeNull();
    expect(overheadNote({})).toBeNull();
  });

  it('状态是已分摊但金额缺失时不编一个数', () => {
    expect(overheadNote({ overheadStatus: 'ALLOCATED', overheadUnitCost: null })).toBeNull();
  });

  it('三种语言的制费词条齐全, 插值参数一致 (月份和金额不写死在文案里)', () => {
    const keys = [
      'overheadAllocated', 'overheadAllocatedWithTotal', 'overheadNoCompletions', 'overheadNoCompletionsInMonth',
      'overheadUnitMissing', 'overheadBasisLastClosed', 'overheadBasisLastClosedUnknown', 'overheadBasisUnknown',
    ].map(key => 'common.bizHub.cost.' + key);
    const load = (code: string): Record<string, string> =>
      JSON.parse(readFileSync(resolve(__dirname, '../../../locales', code, 'common.json'), 'utf8'));
    const params = (text: string) => [...text.matchAll(/\{(\w+)\}/g)].map(match => match[1]).sort();
    const zh = load('zh-CN');
    for (const code of ['en-US', 'it-IT']) {
      const other = load(code);
      for (const key of keys) {
        expect(zh[key], key).toBeTruthy();
        expect(other[key], code + ' ' + key).toBeTruthy();
        expect(other[key], code + ' ' + key).not.toMatch(/\p{Script=Han}/u);
        expect(params(other[key]), code + ' ' + key).toEqual(params(zh[key]));
      }
    }
    expect(params(zh['common.bizHub.cost.overheadAllocatedWithTotal'])).toEqual(['amount', 'basis', 'total']);
    expect(params(zh['common.bizHub.cost.overheadNoCompletionsInMonth'])).toEqual(['month']);
  });

  it('页面在标准成本列里真的用了这段说明, 标准成本列仍显示不含制费的 standardCost', () => {
    const page = readFileSync(resolve(__dirname, '../ThreePriceComparison.vue'), 'utf-8');
    expect(page).toContain("from './threePriceOverhead'");
    expect(page).toMatch(/overheadNote\(row\)/);
    expect(page).toMatch(/money\(row\.standardCost, row\.unit\)/);
    expect(page).not.toMatch(/money\(row\.standardCostWithOverhead/);
  });
});
