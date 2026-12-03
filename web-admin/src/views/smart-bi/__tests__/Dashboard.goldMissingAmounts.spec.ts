import { flushPromises, mount } from '@vue/test-utils';
import { afterEach, expect, it, vi } from 'vitest';
import Dashboard from '../Dashboard.vue';

const { getKpiSummary, setOption } = vi.hoisted(() => ({
  getKpiSummary: vi.fn(),
  setOption: vi.fn(),
}));

vi.mock('@/api/smartbi/gold', () => ({
  getKpiSummary,
  getTrendBundle: vi.fn(async () => ({ dailyTrend: [
    { date: '2026-01-05', revenue: null },
    { date: '2026-01-06' },
    { date: '2026-01-07', revenue: 0 },
    { date: '2026-01-08', revenue: 50 },
  ] })),
}));
vi.mock('@/api/smartbi/dataRange', () => ({
  getGoldDataRange: vi.fn(async () => ({ minDate: '2026-01-05', maxDate: '2026-01-08', dayCount: 4 })),
}));
vi.mock('@/api/request', () => ({ get: vi.fn(async () => ({ success: true, data: { data: [] } })) }));
vi.mock('@/api/smartbi', () => ({ getUploadHistory: vi.fn(async () => ({ success: true, data: [] })) }));
vi.mock('@/store/modules/auth', () => ({ useAuthStore: () => ({ factoryId: 'POS-MISSING-AMOUNTS', factoryType: 'RESTAURANT' }) }));
vi.mock('@/store/modules/permission', () => ({ usePermissionStore: () => ({ canWrite: () => true, canViewPrice: true }) }));
vi.mock('vue-router', () => ({ useRouter: () => ({ push: vi.fn() }) }));
vi.mock('@/composables/useCapability', () => ({
  useCapability: () => ({ fetchCapability: vi.fn(), hasAll: () => true, available: { value: new Set() } }),
}));
vi.mock('@/utils/echarts', () => ({
  default: {
    init: () => ({ setOption, resize: vi.fn(), dispose: vi.fn() }),
    connect: vi.fn(),
    graphic: { LinearGradient: class {} },
  },
}));
vi.mock('@/composables/useChartResize', () => ({ useChartResize: () => ({ observe: vi.fn(), disconnect: vi.fn() }) }));
vi.mock('element-plus', () => ({ ElMessage: { warning: vi.fn(), error: vi.fn() } }));
vi.mock('../components/TemplateGrid.vue', () => ({ default: {} }));
vi.mock('../components/ChartInsightProvider.vue', () => ({ default: {} }));

afterEach(() => {
  setOption.mockClear();
  vi.unstubAllGlobals();
});

it.each([
  { avgBillValue: null, display: '—' },
  { avgBillValue: undefined, display: '—' },
  { avgBillValue: 0, display: '¥0' },
])('renders Gold average bill amount $avgBillValue as $display', async ({ avgBillValue, display }) => {
  getKpiSummary.mockResolvedValueOnce({
    startDate: '2026-01-05', endDate: '2026-01-08',
    dayCount: 4, revenue: 50, billCount: 12, storeCount: 1, avgBillValue,
  });
  vi.stubGlobal('fetch', vi.fn(async () => new Response('data: {"type":"done"}\n\n', {
    headers: { 'Content-Type': 'text/event-stream' },
  })));
  const wrapper = mount(Dashboard, {
    global: {
      directives: { loading: () => undefined },
      stubs: {
        CapabilityGate: { props: ['force'], template: '<section :data-forced="force"><slot /></section>' },
        ChartInsightProvider: true,
        RestaurantGoldGrid: true, TemplateGrid: true, UnlockMoreCTA: true,
        ElCard: { template: '<section><slot name="header" /><slot /></section>' },
        ElRow: { template: '<div><slot /></div>' }, ElCol: { template: '<div><slot /></div>' },
        ElTooltip: { template: '<div><slot /></div>' },
        ElAlert: true, ElButton: true, ElDatePicker: true, ElEmpty: true, ElIcon: true,
        ElRadioGroup: true, ElRadioButton: true, ElTag: true, ElSkeleton: true,
      },
    },
  });
  await flushPromises();
  expect(wrapper.get('[data-forced="true"] .kpi-card.profit .kpi-value').text()).toBe(display);
  expect(wrapper.find('.kpi-card.revenue .kpi-sparkline').exists()).toBe(false);
  const chart = setOption.mock.calls.map(([option]) => option).find(option => option.series?.[0]?.name === '营收');
  expect(chart?.xAxis.data).toEqual(['2026-01-05', '2026-01-06', '2026-01-07', '2026-01-08']);
  expect(chart?.series[0].data).toEqual([null, null, 0, 50]);
  expect(chart?.tooltip.valueFormatter(null)).toBe('—');
  expect(chart?.tooltip.valueFormatter(0)).toBe('¥0');
});
