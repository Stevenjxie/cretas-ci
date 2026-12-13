import { flushPromises, mount } from '@vue/test-utils';
import ElementPlus from 'element-plus';
import { beforeEach, describe, expect, it, vi } from 'vitest';

const h = vi.hoisted(() => ({ insights: vi.fn(), save: vi.fn() }));
vi.mock('../common', async importOriginal => ({
  ...await importOriginal<typeof import('../common')>(), getFactoryId: () => 'F006',
}));
vi.mock('../upload', () => ({
  getUploadTableData: vi.fn(async () => ({ success: true, data: { data: [{ 产品: '甲', 数量: 10 }, { 产品: '乙', 数量: 20 }] } })),
  getUploadFields: vi.fn(async () => ({ success: true, data: [] })),
}));
vi.mock('../python-service', () => ({
  getCachedAnalysis: vi.fn(async () => null),
  recommendChart: vi.fn(async () => ({ success: false, recommendations: [] })),
  smartRecommendChart: vi.fn(async () => ({ success: false, recommendations: [] })),
  quickSummary: vi.fn(async () => ({ success: true, rowCount: 2, columnCount: 2, columns: [] })),
  batchBuildCharts: vi.fn(async () => ({ success: false, charts: [] })),
  buildChart: vi.fn(async () => ({ success: false })),
  getForecast: vi.fn(async () => ({ success: false })),
  generateInsights: vi.fn(async () => ({ success: false })),
  generateInsightsStream: h.insights,
  saveAnalysisToCache: h.save,
}));

import { enrichSheetAnalysis, getSmartKPIs } from '../analysis';
import { getCachedAnalysis, quickSummary } from '../python-service';
import { getUploadTableData } from '../upload';
import { batchBuildCharts, recommendChart, smartRecommendChart } from '../python-service';
import SheetInfoStrip from '@/views/smart-bi/analysis/SheetInfoStrip.vue';
import { i18n } from '@/i18n';

const insights = { success: true, insights: [{ type: 'trend', text: '数量由10增加到20。' }] };
beforeEach(() => {
  h.insights.mockReset().mockResolvedValue(insights);
  h.save.mockReset().mockResolvedValue(undefined);
});

describe('real enrichment orchestration publication lifecycle', () => {
  // Source counts, rounded row rates and off-plan counts from the October sheets.
  it.each([
    ['日期', [
      [5,4,.8,0], [6,4,.6667,0], [1,1,1,0], [6,4,.6667,0], [6,5,.8333,0],
      [6,4,.6667,0], [6,4,.6667,1], [7,4,.5714,1], [1,1,1,1],
      ...Array.from({ length: 6 }, () => [0,0,null,0]),
      [2,2,1,1], [3,3,1,0], [3,3,1,0], [3,3,1,0], [4,1,.25,1], [1,1,1,0],
      [2,2,1,0], [2,2,1,0], [2,1,.5,2], [4,4,1,1], [4,1,.25,1], [1,1,1,0],
    ]],
    ['周', [[12,9,.75,0], [32,22,.6875,3], [0,0,null,0], [16,13,.8125,2], [15,11,.7333,4]]],
  ] as const)('uses cached totals when quick-summary is blocked (%s, it-IT)', async (dimension, rows) => {
    const locale = i18n.global.locale;
    const previous = locale.value;
    try {
      locale.value = 'it-IT';
      const columns = ['原表计划品项数', '已产出计划品项数', '计划品项达成率', '计划外生产品项数']
        .map((name, index) => ({ name, type: 'float64',
          sum: rows.reduce<number>((total, row) => total + (row[index] ?? 0), 0) }));
      expect(columns.map(c => c.sum).slice(0, 2)).toEqual([75, 55]);
      vi.mocked(getCachedAnalysis).mockResolvedValueOnce({ success: true, cached: true,
        kpiSummary: { rowCount: rows.length, columnCount: 7, columns: [
          { name: dimension, type: 'object' }, ...columns, { name: '备注', type: 'object' },
          { name: '实产良品kg', type: 'float64', sum: 317273.3 },
        ] } });
      vi.mocked(quickSummary).mockResolvedValueOnce({ success: false, rowCount: 0, columnCount: 0, columns: [] });
      const result = await enrichSheetAnalysis(7102);
      expect(quickSummary).toHaveBeenCalledWith([], undefined, 7102);
      const cards = getSmartKPIs(result.kpiSummary!);
      expect(cards.find(c => c.title === '计划品项达成率')).toMatchObject({ value: '73.33', unit: '%', precision: 2 });
    } finally {
      locale.value = previous;
    }
  });

  it('reweights a legacy cached sum from the upload without rerunning insights', async () => {
    const column = { name: '计划品项达成率', type: 'float64' };
    vi.mocked(getCachedAnalysis).mockResolvedValueOnce({ success: true, cached: true,
      kpiSummary: { rowCount: 5, columnCount: 1, columns: [{ ...column, sum: 2.98 }] } });
    vi.mocked(quickSummary).mockResolvedValueOnce({ success: true, rowCount: 5, columnCount: 1,
      columns: [{ ...column, aggStrategy: 'ratio', ratio: 55 / 75 }] });
    const result = await enrichSheetAnalysis(7101);
    expect(quickSummary).toHaveBeenCalledWith([], undefined, 7101);
    expect(getSmartKPIs(result.kpiSummary!)[0].value).toBe('73.33');
    expect(h.insights).not.toHaveBeenCalled();
  });

  it('does not persist a completed old analysis after its view withdrew publication', async () => {
    let resolveInsights!: (value: unknown) => void;
    h.insights.mockImplementationOnce(() => new Promise(resolve => { resolveInsights = resolve; }));
    let epoch = 1;
    const capturedEpoch = epoch;
    const progress = vi.fn();
    const pending = enrichSheetAnalysis(7001, true, progress, () => epoch === capturedEpoch);
    await flushPromises();
    expect(h.insights).toHaveBeenCalledTimes(1);
    epoch += 1;
    const progressBefore = progress.mock.calls.length;
    resolveInsights(insights);
    expect((await pending).success).toBe(false);
    expect(h.save).not.toHaveBeenCalled();
    expect(progress).toHaveBeenCalledTimes(progressBefore);
  });

  it('continues to persist ordinary active analysis', async () => {
    const result = await enrichSheetAnalysis(7002, true);
    expect(result.success).toBe(true);
    expect(h.save).toHaveBeenCalledWith(7002, 'F006', expect.objectContaining({ success: true, aiAnalysis: expect.stringContaining('数量由10增加到20') }));
  });

  it('rechecks the publication guard after the completion callback', async () => {
    let active = true;
    await enrichSheetAnalysis(7003, true, progress => { if (progress.phase === 'complete') active = false; }, () => active);
    expect(h.save).not.toHaveBeenCalled();
  });
});

it('shows the no-chart message in the sheet even when there is no AI insight', async () => {
  const message = '这组数据不适合画图，请查看原始表格。';
  vi.mocked(smartRecommendChart).mockResolvedValueOnce({
    success: true, method: 'no_chart', recommendations: [], error: message,
  });
  vi.mocked(recommendChart).mockClear();
  vi.mocked(batchBuildCharts).mockClear();
  h.insights.mockResolvedValueOnce({ success: false });
  const result = await enrichSheetAnalysis(7004, true);
  expect(result.success).toBe(true);
  expect(result.chartNotice).toBe(message);
  expect(result.rawData).toHaveLength(2);
  expect(result.charts).toBeUndefined();
  expect(recommendChart).not.toHaveBeenCalled();
  expect(batchBuildCharts).not.toHaveBeenCalled();
  expect(h.save).not.toHaveBeenCalled();
  const wrapper = mount(SheetInfoStrip, {
    props: { chartNotice: result.chartNotice, recommendedChartType: 'bar', description: '', savedRows: 2 },
    global: { plugins: [ElementPlus] },
  });
  expect(wrapper.text()).toContain(message);
  expect(wrapper.get('.el-tag--info').text()).toBe(message);
  await wrapper.setProps({ chartNotice: undefined });
  expect(wrapper.get('.el-tag--success').text()).toBe('bar');
});

it.each([true, false])('keeps the local 12-month line on no_chart (label=%s)', async hasLabel => {
  const values = Array.from({ length: 12 }, (_, i) => (i + 1) * 10);
  const row = { ...(hasLabel ? { 科目: '销售额' } : {}), ...Object.fromEntries(values.map((v, i) => [`${i + 1}月`, v])) };
  vi.mocked(getUploadTableData).mockResolvedValueOnce({
    success: true, data: { headers: Object.keys(row), data: [row], total: 1, page: 0, size: 50, totalPages: 1 },
  });
  vi.mocked(smartRecommendChart).mockResolvedValueOnce({
    success: true, method: 'no_chart', recommendations: [], error: '请查看原始表格',
  });
  vi.mocked(batchBuildCharts).mockImplementationOnce(async plans => ({
    success: true,
    charts: plans.map(p => ({
      success: true, chartType: p.chartType,
      config: { series: [{ data: p.data.map(r => r[p.yFields[0]]) }] },
    })),
  }));
  const result = await enrichSheetAnalysis(7005, true);
  expect(result.charts?.find(c => c.chartType === 'line')?.config.series).toEqual([{ data: values }]);
  expect(result.chartNotice).toBeUndefined();
});
