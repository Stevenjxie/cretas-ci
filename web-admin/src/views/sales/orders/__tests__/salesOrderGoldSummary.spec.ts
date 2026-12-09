import { flushPromises, mount } from '@vue/test-utils';
import { expect, it, vi } from 'vitest';
import zh from '@/locales/zh-CN/common.json';
import SalesOrderList from '../list.vue';

const { getFinanceSummary, get } = vi.hoisted(() => ({
  getFinanceSummary: vi.fn(),
  get: vi.fn(async () => ({ data: [] })),
}));

vi.mock('@/api/smartbi/gold', () => ({ getFinanceSummary }));
vi.mock('@/api/request', () => ({ default: { get }, get, post: vi.fn(), put: vi.fn(), del: vi.fn() }));
vi.mock('@/store/modules/auth', () => ({ useAuthStore: () => ({ factoryId: 'POS', factoryType: 'RESTAURANT' }) }));
vi.mock('@/store/modules/permission', () => ({ usePermissionStore: () => ({ canWrite: () => false, canAccess: () => false }) }));
vi.mock('@/composables/useBusinessMode', () => ({ useBusinessMode: () => ({ label: (value: string) => value }) }));
vi.mock('@/i18n-pilot/useT', () => ({
  useT: () => ({ t: (key: keyof typeof zh) => zh[key] ?? key }),
}));
vi.mock('vue-router', () => ({ useRoute: () => ({ query: {} }), useRouter: () => ({ push: vi.fn() }) }));

it.each([
  { amountsHidden: true, totalRevenue: 7833.47, avgBillValue: 174.08, shown: ['—', '—'], note: true },
  { amountsHidden: false, totalRevenue: null, avgBillValue: null, shown: ['—', '—'], note: false },
  { amountsHidden: false, totalRevenue: 7833.47, avgBillValue: null, shown: ['¥7833.47', '—'], note: false },
  { amountsHidden: false, totalRevenue: 7833.47, avgBillValue: 174.08, shown: ['¥7833.47', '¥174.08'], note: false },
  { amountsHidden: false, totalRevenue: 0, avgBillValue: 0, shown: ['¥0.00', '¥0.00'], note: false },
])('renders the POS summary for $totalRevenue / $avgBillValue (hidden: $amountsHidden)', async ({ shown, note, ...amounts }) => {
  getFinanceSummary.mockResolvedValue({ ...amounts, billCount: 45, storeCount: 3 });
  const wrapper = mount(SalesOrderList, {
    shallow: true,
    global: { directives: { loading: () => {} } },
  });
  await flushPromises();
  const stats = wrapper.get('.gold-stats');
  expect(stats.findAll('dd').map(cell => cell.text())).toEqual([shown[0], '45', shown[1], '3']);
  expect(stats.element.parentElement?.textContent?.includes(zh['common.dashboard.amountsHidden'])).toBe(note);
});
