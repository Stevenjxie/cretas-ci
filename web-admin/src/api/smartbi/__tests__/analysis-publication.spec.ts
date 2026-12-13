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

const insights = { success: true, insights: [{ type: 'trend', text: '数量由10增加到20。' }] };
beforeEach(() => {
  h.insights.mockReset().mockResolvedValue(insights);
  h.save.mockReset().mockResolvedValue(undefined);
});

describe('real enrichment orchestration publication lifecycle', () => {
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
