/**
 * B150 选 A (BI-PRICE-R3-1209) 终审 F3/F4: 按权限置空的金额不能在统计或财务 KPI 里变成 0。
 */
import { describe, expect, it, vi } from 'vitest';

vi.mock('echarts-wordcloud', () => ({}));
vi.mock('@/utils/echarts', () => ({ default: { init: vi.fn(), getInstanceByDom: vi.fn(), graphic: { LinearGradient: vi.fn() } } }));
import { flushPromises, mount } from '@vue/test-utils';
import ElementPlus from 'element-plus';
import { readFileSync } from 'node:fs';
import { resolve } from 'node:path';

import StatisticalDialog from '../analysis/StatisticalDialog.vue';
import { useSmartBIStatistical } from '../composables/useSmartBIStatistical';
import type { StatisticalResult } from '@/api/smartbi';

const stats = (distributions: Record<string, unknown>, comparisons: Record<string, unknown> = {}) =>
  ({ success: true, distributions, comparisons }) as unknown as StatisticalResult;

describe('统计分析: 缺失 (按权限置空) 的统计量 (F4)', () => {
  it('无价格权限: 置空列的均值/中位数/标准差/极值/变异系数显示「—」, 不是 0', () => {
    const s = useSmartBIStatistical({ sheetRawDataCache: new Map() });
    s.statisticalResult.value = stats({ 销售额: { mean: null, median: null, std: null, min: null, max: null, coefficientOfVariation: null } });
    const [row] = s.distributionTableData.value;
    expect([row.mean, row.median, row.std, row.min, row.max, row.cv]).toEqual(['—', '—', '—', '—', '—', '—']);
  });

  it('有价格权限: 真实数值照常显示, 真实的 0 仍是 0 (阳性对照)', () => {
    const s = useSmartBIStatistical({ sheetRawDataCache: new Map() });
    s.statisticalResult.value = stats({ 销售额: { mean: 1600.25, median: 1600, std: 10, min: 0, max: 3200.5, coefficientOfVariation: 12.34 } });
    const [row] = s.distributionTableData.value;
    expect(row.max).toBe((3200.5).toLocaleString(undefined, { maximumFractionDigits: 2 }));
    expect(row.min).toBe('0');
    expect(row.cv).toBe('12.3%');
  });

  async function mountStats(comp: Record<string, unknown>) {
    const w = mount(StatisticalDialog, {
      props: {
        visible: true, loading: false, result: stats({}, { 门店: comp }), distributionTableData: [],
        distributionTypeLabel: (t: string) => t, availableSheets: [], getSheetDisplayName: () => '',
      },
      global: { plugins: [ElementPlus], stubs: { teleport: true, ElDialog: { template: '<div><slot /></div>' } } },
    });
    await flushPromises();
    return w.text();
  }

  it('无价格权限: 集中度卡 CR3/CR5/基尼/帕累托 缺失显示「—」(挂载真实 StatisticalDialog)', async () => {
    const text = await mountStats({ cr3: null, cr5: null, giniCoefficient: null, paretoCount: null, totalItems: null, paretoRatio: null });
    expect(text).toContain('集中度分析');
    expect(text).toContain('—');
    expect(text).not.toMatch(/0\.0%|0\.000|0 \/ 0/);
  });

  it('有价格权限: 集中度真实数值显示', async () => {
    const text = await mountStats({ cr3: 61.234, cr5: 80, giniCoefficient: 0.4567, paretoCount: 3, totalItems: 10, paretoRatio: 30 });
    expect(text).toContain('61.2%');
    expect(text).toContain('0.457');
    expect(text).toContain('3 / 10');
  });
});

describe('FinanceAnalysis 不按 Number(null)=0 汇总上传原始行 (F3)', () => {
  it('没有读取上传原始行并求和的路径 (computeKpiFromRawData 是从未被调用的死代码, 已删除)', () => {
    const src = readFileSync(resolve(__dirname, '../FinanceAnalysis.vue'), 'utf-8');
    expect(src).toContain('getDynamicAnalysis'); // positive control: this is the real page source
    expect(src).not.toMatch(/getUploadTableData|computeKpiFromRawData/);
    expect(src).not.toMatch(/sum \+= val/);
  });
});
