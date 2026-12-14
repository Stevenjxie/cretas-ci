/**
 * B150 选 A (BI-PRICE-R3-1209): 上传表分析页 — 原始行预览 / KPI 摘要 / 字段筛选。
 * 无价格权限: 金额显示「按权限不显示」, 不显示空白或 0, 不进 KPI 求和/平均, 不作为筛选字段。
 * 有价格权限: 原值照常 (阳性对照)。
 */
import { beforeEach, describe, expect, it, vi } from 'vitest';
import { flushPromises, mount } from '@vue/test-utils';
import ElementPlus from 'element-plus';

const mocks = vi.hoisted(() => ({ table: vi.fn() }));
vi.mock('@/api/smartbi', async (orig) => ({
  ...(await orig<typeof import('@/api/smartbi')>()),
  getUploadTableData: mocks.table,
}));

import DataPreviewDialog from '../analysis/DataPreviewDialog.vue';
import { getSmartKPIs } from '@/api/smartbi';
import type { ColumnSummary } from '@/api/smartbi';
import { PRICE_MASKED_TEXT, maskedKpis, maskedSummaryColumns, withoutMaskedFields } from '@/utils/priceMask';

const HEADERS = ['产品', '数量', '销售额'];

async function openPreview(payload: Record<string, unknown>) {
  mocks.table.mockResolvedValue({ success: true, data: payload });
  const w = mount(DataPreviewDialog, {
    props: { getColumnLabel: (c: string) => c },
    global: { plugins: [ElementPlus], stubs: { teleport: true, ElDialog: { template: '<div><slot /></div>' } } },
  });
  await (w.vm as unknown as { open: (s: { uploadId: number; sheetName: string }) => Promise<void> })
    .open({ uploadId: 9, sheetName: '一月' });
  await flushPromises();
  return w.text();
}

describe('uploads/{id}/data 原始行预览', () => {
  beforeEach(() => { mocks.table.mockReset(); });

  it('无价格权限: 金额列显示「按权限不显示」, 非金额列照常, 不出现 0', async () => {
    const text = await openPreview({
      headers: HEADERS, data: [{ 产品: '鸡腿', 数量: 120, 销售额: null }], total: 1, totalPages: 1,
      maskedColumns: ['销售额'], priceRestricted: true,
    });
    expect(text).toContain(PRICE_MASKED_TEXT);
    expect(text).toContain('鸡腿');
    expect(text).toContain('120');
    expect(text).not.toMatch(/(^|\D)0(\D|$)/);
  });

  it('同一列仅遮蔽被置空的单元格', async () => {
    const text = await openPreview({
      headers: ['客户'], data: [{ 客户: '一号店' }, { 客户: null }], total: 2, totalPages: 1,
      maskedColumns: ['客户'], priceRestricted: true,
    });
    expect(text).toContain('一号店');
    expect(text.split(PRICE_MASKED_TEXT)).toHaveLength(2);
  });

  it('有价格权限: 金额原值显示, 不出现「按权限不显示」', async () => {
    const text = await openPreview({
      headers: HEADERS, data: [{ 产品: '鸡腿', 数量: 120, 销售额: 3200.5 }], total: 1, totalPages: 1,
      maskedColumns: [], priceRestricted: false,
    });
    expect(text).toContain('3200.5');
    expect(text).not.toContain(PRICE_MASKED_TEXT);
  });
});

const QTY: ColumnSummary = { name: '数量', type: 'int64', sum: 200, mean: 100, min: 80, max: 120, aggStrategy: 'sum' };
const MASKED: ColumnSummary = {
  name: '销售额', type: 'masked', masked: true,
  sum: undefined, mean: undefined, min: undefined, max: undefined,
};

describe('quick-summary KPI', () => {
  it('无价格权限: 遮盖列出「按权限不显示」卡, 真实 getSmartKPIs 不把它当 0 求和或平均', () => {
    const summary = { rowCount: 2, columnCount: 2, columns: [QTY, { ...MASKED, sum: null, mean: null } as unknown as ColumnSummary] };
    const numeric = getSmartKPIs(summary);
    expect(numeric.some(k => k.title.includes('销售额'))).toBe(false);
    const cards = maskedKpis(summary);
    expect(cards).toEqual([expect.objectContaining({ title: '销售额', value: PRICE_MASKED_TEXT, sparklineData: [] })]);
    expect(numeric.some(k => k.value === 0 || k.value === '0')).toBe(false);
  });

  it('有价格权限: 没有遮盖卡, 金额列按真实数值进 KPI', () => {
    const summary = { rowCount: 2, columnCount: 2, columns: [QTY, { name: '销售额', type: 'float64', sum: 144444.33, aggStrategy: 'sum' } as ColumnSummary] };
    expect(maskedKpis(summary)).toEqual([]);
    expect(getSmartKPIs(summary).some(k => k.title.includes('销售额'))).toBe(true);
  });
});

describe('字段筛选', () => {
  it('无价格权限: 遮盖的金额列不作为筛选字段 (值与统计都不出现)', () => {
    const summary = { columns: [QTY, MASKED] };
    expect(maskedSummaryColumns(summary)).toEqual(['销售额']);
    expect(withoutMaskedFields(HEADERS, maskedSummaryColumns(summary))).toEqual(['产品', '数量']);
  });

  it('有价格权限: 字段原样可选', () => {
    expect(withoutMaskedFields(HEADERS, maskedSummaryColumns({ columns: [QTY] }))).toEqual(HEADERS);
  });
});
