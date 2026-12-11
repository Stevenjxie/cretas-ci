import { afterEach, expect, it, vi } from 'vitest';
import { mount, flushPromises } from '@vue/test-utils';
import { i18n, loadLocaleModule } from '@/i18n';
import { enhanceChartDefaults } from '@/composables/useChartEnhancer';
import type { AnalysisResultItem } from '@/api/smartbi/analysisResults';
import TemplateGrid from '../TemplateGrid.vue';
import RegionSalesList from '../RegionSalesList.vue';

const { getAnalysisResults, setOption } = vi.hoisted(() => ({
  getAnalysisResults: vi.fn(),
  setOption: vi.fn(),
}));
vi.mock('@/api/smartbi/analysisResults', () => ({ getAnalysisResults }));
vi.mock('@/store/modules/auth', () => ({ useAuthStore: () => ({ businessDomain: 'FACTORY' }) }));
vi.mock('@/store/modules/permission', () => ({ usePermissionStore: () => ({ canViewPrice: true }) }));
vi.mock('vue-router', () => ({ useRouter: () => ({ push: vi.fn() }) }));
vi.mock('echarts', () => ({ init: () => ({ setOption, dispose: vi.fn() }) }));

afterEach(() => {
  i18n.global.locale.value = 'zh-CN';
  vi.clearAllMocks();
});

function item(
  templateCode: string, data: object, kpiValues: Record<string, unknown>, chart?: object,
): AnalysisResultItem {
  return {
    templateCode, uploadId: 1, domain: 'FACTORY', analysisType: 'materialized',
    analysisResult: { data }, kpiValues, chartConfigs: chart ? [chart] : [],
    insights: [], createdAt: null, uploadLabel: null, uploadCreatedAt: null,
  };
}

const trend = {
  title: { text: '产量 时间趋势 (按日)' },
  yAxis: { name: '产量' },
  series: [{
    type: 'line', name: '产量', data: [30000, 45000],
    markPoint: { data: [{ name: '峰' }, { name: '谷' }] },
  }],
};
function results(shift: string) {
  return [
    item('monthly_trend', { freq: 'D' },
      { peakValue: 45000, peakPeriod: '2026-12-11', periodCount: 2, troughValue: 30000,
        troughPeriod: '2026-12-10' }, trend),
    item('top_n_by_dim', { primaryDim: '班次', measure: '产量', fullTotal: 90000 },
      { dimCount: 1, topLabel: shift, topValue: 45000, topSharePct: 50 },
      { title: { text: 'Top 1 班次 (按 产量)' }, xAxis: { data: [shift] },
        series: [{ type: 'bar', name: '产量', data: [45000] }] }),
    item('category_distribution', { primaryDim: '班次', measure: '产量' },
      { categoryCount: 1 },
      { title: { text: '班次 占比 (按 产量)' },
        series: [{ type: 'pie', name: '产量', data: [{ name: shift, value: 45000 }] }] }),
    item('anomaly_detection', { measure: '产量' }, { max: 10, min: 2, std: 1, mean: 6 }),
  ];
}

async function mountGrid(shift: string) {
  getAnalysisResults.mockResolvedValue({ items: results(shift) });
  const grid = mount(TemplateGrid, {
    props: { pageKey: 'dashboard', factoryId: 'FACTORY-FIXTURE' },
    global: { stubs: { ElCard: { template: '<div><slot name="header" /><slot /></div>' },
      ElButton: { template: '<button><slot /></button>' }, ElIcon: true } },
  });
  await flushPromises();
  return grid;
}

it('renders en-US template chrome and ECharts options without Chinese', async () => {
  i18n.global.locale.value = 'en-US';
  await Promise.all([loadLocaleModule('smartbi'), loadLocaleModule('common')]);
  const grid = await mountGrid('Morning shift');
  const text = grid.text();
  expect(text).not.toMatch(/[\u4e00-\u9fff]/u);
  expect(text).toContain('AI generated 4 analyses for this upload');
  expect(text).toContain('Refresh');
  expect(text).toContain('Peak date');
  expect(text).toContain('Standard deviation');
  expect(text).toContain('45K');

  const options = setOption.mock.calls.map(([option]) => option);
  expect(options).toHaveLength(3);
  expect(JSON.stringify(options)).not.toMatch(/[\u4e00-\u9fff]/u);
  expect(options.map(option => option.title.text)).toEqual([
    'Production output trend (daily)', 'Top 1 by Shift (Production output)', 'Production output share by Shift',
  ]);
  expect(options[0].series[0].markPoint.data.map((point: { name: string }) => point.name)).toEqual(['Peak', 'Trough']);
  expect(options[0].yAxis.axisLabel.formatter(45000)).toBe('45K');
  grid.unmount();
});

it('switches chart text to it-IT and preserves shift names and stored chart options', async () => {
  const grid = await mountGrid('早班');
  setOption.mockClear();
  i18n.global.locale.value = 'it-IT';
  await Promise.all([loadLocaleModule('smartbi'), loadLocaleModule('common')]);
  await flushPromises();

  expect(grid.text()).toContain('Analisi predefinite');
  expect(grid.text()).toContain('早班');
  expect(grid.text().replaceAll('早班', '')).not.toMatch(/[\u4e00-\u9fff]/u);
  const bar = setOption.mock.calls.map(([option]) => option).reverse().find(option => option.series[0].type === 'bar');
  expect(bar.title.text).toBe('Primi 1 per Turno (Produzione)');
  expect(bar.xAxis.data).toEqual(['早班']);
  expect(trend.title.text).toBe('产量 时间趋势 (按日)');
  grid.unmount();
});

it('renders regional sales amounts in the active locale and keeps region names', async () => {
  const list = mount(RegionSalesList, {
    props: { items: [{ name: 'DEMO工厂华北', value: 49000 }] },
  });
  expect(list.get('.value').text()).toBe('4.9万');
  i18n.global.locale.value = 'en-US';
  await loadLocaleModule('smartbi');
  await flushPromises();
  expect(list.get('.value').text()).toBe('49K');
  expect(list.text()).toContain('DEMO工厂华北');
  list.unmount();
});

it('localizes dashboard sales trend annotations in the ECharts option', async () => {
  i18n.global.locale.value = 'en-US';
  await loadLocaleModule('smartbi');
  const option = { series: [{ type: 'line', data: [10000, 20000, 30000, 40000, 45000, 50000] }] };
  enhanceChartDefaults(option);
  const json = JSON.stringify(option);
  expect(json).toContain('6 periods ↑');
  expect(json).toContain('Mean: 32.5K');
  expect(json).not.toMatch(/[\u4e00-\u9fff]/u);
});
