import { flushPromises, mount } from '@vue/test-utils';
import ElementPlus from 'element-plus';
import { ref } from 'vue';
import { expect, it, vi } from 'vitest';
import { i18n } from '@/i18n';
import TrendsPage from '../index.vue';

type Tooltip = { formatter: (params: Array<{ value: unknown; axisValue?: string; name?: string; marker: string }>) => string };
const { tooltips, getDailyTrend } = vi.hoisted(() => ({
  tooltips: new Map<string, Tooltip>(),
  getDailyTrend: vi.fn().mockResolvedValue({ points: [] }),
}));

vi.mock('@/utils/echarts', () => ({
  default: {
    init: (el: HTMLElement) => ({
      setOption: (option: { tooltip?: Tooltip }) => {
        if (option.tooltip) tooltips.set(el.id, option.tooltip);
      },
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
vi.mock('@/api/smartbi/common', () => ({
  PYTHON_LLM_TIMEOUT_MS: 1000,
  pythonFetch: vi.fn(async () => ({
    monthlyTrend: [{ month: '2026-01', revenue: null }, { month: '2026-02', revenue: 30000 }],
    weekdayWeekend: { weekdayAvg: null, weekendAvg: 1500, weekdayDays: 20, weekendDays: 8 },
  })),
}));

function mountTrendsPage() {
  tooltips.clear();
  return mount(TrendsPage, {
    attachTo: document.body,
    global: {
      plugins: [ElementPlus],
      stubs: { TemplateGrid: true, ChartInsight: true, CapabilityGate: { template: '<slot />' }, UnlockMoreCTA: true },
    },
  });
}

it('formats unknown line and bar revenue as a dash while retaining known values and true zero', async () => {
  mountTrendsPage();
  await flushPromises();

  const line = tooltips.get('gold-bundle-revenue-chart')?.formatter;
  const bar = tooltips.get('gold-bundle-ww-chart')?.formatter;
  expect(line?.([{ value: null, axisValue: '2026-01', marker: '' }])).toBe('2026-01<br/> 营收: —');
  expect(line?.([{ value: '-', axisValue: '2026-01', marker: '' }])).toBe('2026-01<br/> 营收: —');
  expect(line?.([{ value: 30000, axisValue: '2026-02', marker: '' }])).toBe('2026-02<br/> 营收: ¥3.00万');
  expect(bar?.([{ value: null, name: '工作日', marker: '' }])).toBe('工作日<br/> 日均营收: —');
  expect(bar?.([{ value: 1500, name: '周末', marker: '' }])).toBe('周末<br/> 日均营收: ¥1,500');
  expect(bar?.([{ value: 0, name: '周末', marker: '' }])).toBe('周末<br/> 日均营收: ¥0');
});

it('shows the price restriction instead of charting redacted daily revenue as zero', async () => {
  getDailyTrend.mockResolvedValueOnce({
    amountsHidden: true,
    points: [{ date: '2026-01-01', revenue: null, billCount: 45, avgBillValue: null }],
  });
  const wrapper = mountTrendsPage();
  await flushPromises();
  expect(wrapper.get('#gold-revenue-chart').isVisible()).toBe(false);
  expect(wrapper.text()).toContain(i18n.global.t('common.dashboard.amountsHidden'));
  expect(tooltips.has('gold-revenue-chart')).toBe(false);
});
