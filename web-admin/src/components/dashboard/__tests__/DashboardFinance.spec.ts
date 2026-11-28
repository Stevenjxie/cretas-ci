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
  { cost: null, hidden: false, expected: ['3.0 万元', '--', '--', '--'] },
  { cost: 20000, hidden: true, expected: ['--', '--', '--', '--'] },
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
