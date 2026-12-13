import { flushPromises, mount } from '@vue/test-utils';
import ElementPlus from 'element-plus';
import { beforeEach, expect, it, vi } from 'vitest';
import { get } from '@/api/request';
import DashboardFinance from '../DashboardFinance.vue';

vi.mock('@/api/request', () => ({ get: vi.fn() }));
vi.mock('@/store/modules/auth', () => ({ useAuthStore: () => ({ factoryId: 'F006' }) }));
vi.mock('vue-router', () => ({ useRouter: () => ({ push: vi.fn() }) }));

beforeEach(() => vi.clearAllMocks());

it.each([
  { cost: 20000, hidden: false, expected: ['3.0 万元', '2.0 万元', '1.0 万元', '33.3 %'] },
  { cost: null, hidden: false, expected: ['3.0 万元', '—', '—', '—'] },
  { cost: 20000, hidden: true, expected: ['—', '—', '—', '—'] },
])('renders the profit report amounts (cost=$cost, hidden=$hidden)', async ({ cost, hidden, expected }) => {
  vi.mocked(get).mockResolvedValueOnce({
    success: true,
    data: {
      amountsHidden: hidden,
      trendChart: { data: [{ period: '2026-11', revenue: 30000, cost }] },
      metrics: [
        { metricCode: 'GROSS_PROFIT', value: 10000 },
        { metricCode: 'GROSS_MARGIN', value: 33.33 },
      ],
    },
  });
  const wrapper = mount(DashboardFinance, { global: { plugins: [ElementPlus] } });
  await flushPromises();
  expect(get).toHaveBeenCalledWith('/F006/smart-bi/analysis/finance', expect.objectContaining({
    params: expect.objectContaining({ analysisType: 'profit' }),
  }));
  expect(wrapper.findAll('.stat-value').map(value => value.text().replace(/\s+/g, ' '))).toEqual(expected);
  expect(wrapper.find('[data-testid="cost-only-periods-note"]').exists()).toBe(false);
  wrapper.unmount();
});

it.each([
  { points: [], value: null, expected: ['—', '—', '—', '—'] },
  { points: [{ period: '2026-11', revenue: 7833.47, cost: null }], value: null, expected: ['0.8 万元', '—', '—', '—'] },
  { points: [{ period: '2026-11', revenue: 10000, cost: 10000 }], value: null, expected: ['1.0 万元', '1.0 万元', '—', '—'] },
  { points: [{ period: '2026-11', revenue: 10000, cost: 10000 }], value: 0, expected: ['1.0 万元', '1.0 万元', '0.0 万元', '0.0 %'] },
])('distinguishes unavailable profit from break-even ($expected)', async ({ points, value, expected }) => {
  vi.mocked(get).mockResolvedValueOnce({
    success: true,
    data: {
      trendChart: { data: points },
      metrics: ['GROSS_PROFIT', 'GROSS_MARGIN', 'ROI'].map(metricCode => ({ metricCode, value })),
    },
  });
  const wrapper = mount(DashboardFinance, { global: { plugins: [ElementPlus] } });
  await flushPromises();
  expect(wrapper.findAll('.stat-value').map(el => el.text().replace(/\s+/g, ' '))).toEqual(expected);
  if (!points.length) expect(wrapper.get('.revenue-overview').text()).toContain('暂无本月收支数据');
  else expect(wrapper.get('.profit .value').text()).toBe(value === null ? '—' : '¥0');
  wrapper.unmount();
});

it.each([false, true])('shows the excluded month only when amounts are visible (hidden=%s)', async (hidden) => {
  vi.mocked(get).mockResolvedValueOnce({
    success: true,
    data: {
      amountsHidden: hidden,
      trendChart: { data: [
        { period: '2026-10', revenue: 30000, cost: 20000 },
        { period: '2026-11', revenue: null, cost: 5000 },
      ] },
      metrics: [{ metricCode: 'GROSS_PROFIT', value: 10000 }],
    },
  });
  const wrapper = mount(DashboardFinance, { global: { plugins: [ElementPlus] } });
  await flushPromises();
  const note = wrapper.find('[data-testid="cost-only-periods-note"]');
  expect(note.exists()).toBe(!hidden);
  if (!hidden) {
    expect(note.text()).toContain('2026-11');
    expect(note.text()).not.toContain('2026-10');
    expect(wrapper.findAll('.stat-value')[2].text().replace(/\s+/g, ' ')).toBe('1.0 万元');
  }
  wrapper.unmount();
});
