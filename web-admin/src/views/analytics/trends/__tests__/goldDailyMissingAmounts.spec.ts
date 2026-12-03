import { flushPromises, mount } from '@vue/test-utils';
import { ref } from 'vue';
import { afterEach, expect, it, vi } from 'vitest';
import TrendsPage from '../index.vue';

type GoldDailyOption = {
  series: Array<{ name: string; data: Array<number | null> }>;
  tooltip: {
    formatter: (points: Array<{ seriesName: string; value: unknown; axisValue: string; marker: string }>) => string;
  };
};

const { options, getDailyTrend } = vi.hoisted(() => ({
  options: new Map<string, GoldDailyOption>(),
  getDailyTrend: vi.fn(),
}));

vi.mock('@/utils/echarts', () => ({
  default: {
    init: (element: HTMLElement) => ({
      setOption: (option: GoldDailyOption) => options.set(element.id, option),
      dispose: vi.fn(),
    }),
  },
}));
vi.mock('@/store/modules/auth', () => ({ useAuthStore: () => ({ factoryId: 'POS', factoryType: 'RESTAURANT' }) }));
vi.mock('@/store/modules/permission', () => ({ usePermissionStore: () => ({ canViewPrice: true }) }));
vi.mock('@/composables/useCapability', () => ({ useCapability: () => ({ fetchCapability: vi.fn() }) }));
vi.mock('@/composables/useChartInsight', () => ({ useChartInsight: () => ({ insight: ref(null), loading: ref(false) }) }));
vi.mock('@/api/request', () => ({ get: vi.fn(async () => ({ data: {} })) }));
vi.mock('@/api/smartbi/dataRange', () => ({ getGoldDataRange: vi.fn(async () => null) }));
vi.mock('@/api/smartbi/gold', () => ({ getDailyTrend }));
vi.mock('@/api/smartbi/common', () => ({ PYTHON_LLM_TIMEOUT_MS: 1000, pythonFetch: vi.fn(async () => ({})) }));
vi.mock('element-plus', () => ({ ElMessage: { error: vi.fn() } }));
vi.mock('@/views/smart-bi/components/ChartInsight.vue', () => ({ default: {} }));

async function renderDailyChart(points: Array<{ date: string; revenue?: number | null; billCount: number; avgBillValue?: number | null }>) {
  getDailyTrend.mockResolvedValueOnce({ points });
  localStorage.setItem('trends.secondMetric.v1', 'avg');
  mount(TrendsPage, {
    attachTo: document.body,
    global: {
      directives: { loading: () => undefined },
      stubs: {
        ChartInsight: true, CapabilityGate: { template: '<slot />' }, UnlockMoreCTA: true,
        ElCard: { template: '<section><slot name="header" /><slot /></section>' },
        ElRow: { template: '<div><slot /></div>' }, ElCol: { template: '<div><slot /></div>' },
        ElButton: true, ElEmpty: true, ElIcon: true, ElOption: true, ElRadioButton: true,
        ElRadioGroup: true, ElSelect: true, ElTag: true,
      },
    },
  });
  await flushPromises();
  const option = options.get('gold-revenue-chart');
  expect(option).toBeDefined();
  return option!;
}

afterEach(() => {
  options.clear();
  localStorage.removeItem('trends.secondMetric.v1');
});

it('renders missing daily amounts as dashes and retains currency formatting for observed zeros', async () => {
  const chart = await renderDailyChart([
    { date: '2026-01-05', revenue: null, billCount: 3, avgBillValue: null },
    { date: '2026-01-06', billCount: 2 },
    { date: '2026-01-07', revenue: 0, billCount: 4, avgBillValue: 0 },
  ]);
  expect(chart.series.map(series => series.data)).toEqual([[null, null, 0], [null, null, 0]]);

  const tooltip = (value: unknown) => chart.tooltip.formatter(chart.series.map(({ name }) => ({
    seriesName: name, value, axisValue: '2026-01', marker: '',
  })));
  expect(tooltip(null)).toBe('2026-01<br/> 营收: —<br/> 客单价: —');
  expect(tooltip(undefined)).toBe(tooltip(null));
  expect(tooltip(NaN)).toBe(tooltip(null));
  expect(tooltip(0)).toBe('2026-01<br/> 营收: ¥0<br/> 客单价: ¥0.00');
});

it('leaves an incomplete weekly amount unknown and retains known zero and nonzero totals', async () => {
  const firstMonday = Date.UTC(2026, 0, 5);
  const chart = await renderDailyChart(Array.from({ length: 91 }, (_, index) => {
    const revenue = index === 0 ? null : index === 1 ? 12 : index === 14 ? 10 : index === 15 ? 20 : 0;
    return {
      date: new Date(firstMonday + index * 86_400_000).toISOString().slice(0, 10),
      revenue, billCount: 1, avgBillValue: revenue,
    };
  }));
  expect(chart.series[0].data.slice(0, 3)).toEqual([null, 0, 30]);
  expect(chart.series[1].data.slice(0, 3)).toEqual([null, 0, 30 / 7]);
});
