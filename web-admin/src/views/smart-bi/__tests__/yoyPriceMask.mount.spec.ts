/**
 * B150 选 A (BI-PRICE-R3-1209 二审 R3): 同比分析 (YoYDialog, SmartBIAnalysis 真实使用的组件)。
 * 无价格权限: 金额行显示「按权限不显示」, 不进图、不画成 0; 数量行照常。
 * 有价格权限: 金额照常进图 (阳性对照)。
 */
import { beforeEach, describe, expect, it, vi } from 'vitest';
import { flushPromises, mount } from '@vue/test-utils';
import ElementPlus from 'element-plus';

const mocks = vi.hoisted(() => ({ yoy: vi.fn() }));
vi.mock('echarts-wordcloud', () => ({}));
vi.mock('@/utils/echarts', () => ({ default: { init: vi.fn(), getInstanceByDom: vi.fn(), graphic: { LinearGradient: vi.fn() } } }));
vi.mock('@/api/smartbi', async (orig) => ({
  ...(await orig<typeof import('@/api/smartbi')>()),
  yoyComparison: mocks.yoy,
}));
vi.mock('@/components/smartbi/YoYMoMComparisonChart.vue', () => ({
  __esModule: true,
  default: {
    name: 'YoYMoMComparisonChart', props: ['data', 'metric', 'unit'],
    template: '<pre class="chart-stub" :data-metric="metric" :data-unit="unit">{{ JSON.stringify(data) }}</pre>',
  },
}));

import YoYDialog from '../analysis/YoYDialog.vue';
import { PRICE_MASKED_TEXT } from '@/utils/priceMask';

const QTY = { label: '销量 (KG)', currentValue: 120, previousValue: 100, yoyGrowth: 20,
  category: 'other', masked: false, measureKind: 'quantity', unit: 'KG' };

async function show(comparison: unknown[], extra: Record<string, unknown> = {}) {
  mocks.yoy.mockResolvedValue({ success: true, currentUploadId: 9, compareUploadId: 8, comparison, ...extra });
  const w = mount(YoYDialog, {
    props: { availableSheets: [{ uploadId: 9, sheetName: '利润表' }] as never, getSheetDisplayName: () => '利润表' },
    global: { plugins: [ElementPlus], stubs: { teleport: true, ElDialog: { template: '<div><slot /></div>' } } },
  });
  (w.vm as unknown as { open: () => void }).open();
  await flushPromises();
  await w.get('.yoy-sheet-selector button').trigger('click');
  await vi.dynamicImportSettled();
  for (let i = 0; i < 5; i++) await flushPromises();
  return w;
}

describe('同比分析 按价格权限', () => {
  beforeEach(() => mocks.yoy.mockReset());

  it('无价格权限: 金额行显示「按权限不显示」, 不进图、不出现 0', async () => {
    const w = await show([
      { label: '营业收入', currentValue: null, previousValue: null, yoyGrowth: null, category: 'revenue', masked: true },
      { label: '净利润', currentValue: null, previousValue: null, yoyGrowth: null, category: 'net_profit', masked: true },
      QTY,
    ], { priceRestricted: true, summary: { revenue_current: null } });
    const note = w.get('[data-testid="yoy-price-masked"]').text();
    expect(note).toContain(`营业收入：${PRICE_MASKED_TEXT}`);
    expect(note).toContain(`净利润：${PRICE_MASKED_TEXT}`);
    const renderedChart = w.get('.chart-stub');
    expect(renderedChart.attributes('data-metric')).toBe('数量');
    expect(renderedChart.attributes('data-unit')).toBe('KG');
    const chart = JSON.parse(renderedChart.text());
    expect(chart.map((row: { period: string }) => row.period)).toEqual(['销量 (KG)']);
    expect(chart[0]).toMatchObject({ current: 120, lastYearSame: 100 });
  });

  it('有价格权限: 金额照常进图, 没有「按权限不显示」', async () => {
    const w = await show([
      { label: '营业收入', currentValue: 98765.43, previousValue: 87654.32, yoyGrowth: 12.68, category: 'revenue', masked: false },
      QTY,
    ]);
    expect(w.find('[data-testid="yoy-price-masked"]').exists()).toBe(false);
    expect(w.text()).not.toContain(PRICE_MASKED_TEXT);
    const chart = JSON.parse(w.get('.chart-stub').text());
    expect(chart[0]).toMatchObject({ period: '营业收入', current: 98765.43, lastYearSame: 87654.32 });
    expect(w.findAll('.chart-stub').map(item => item.attributes('data-unit'))).toEqual(['元', 'KG']);
  });
});
