import { flushPromises, shallowMount } from '@vue/test-utils';
import { afterEach, expect, it, vi } from 'vitest';
import Dashboard from '../Dashboard.vue';

const { get, permission } = vi.hoisted(() => ({
  get: vi.fn(),
  permission: { canWrite: () => true, canViewPrice: true },
}));

vi.mock('@/api/request', () => ({ get }));
vi.mock('@/api/smartbi/dataRange', () => ({
  getGoldDataRange: vi.fn(async () => ({ minDate: '2026-12-01', maxDate: '2026-12-10', dayCount: 10 })),
}));
vi.mock('@/api/smartbi/upload', () => ({
  getUploadHistory: vi.fn(async () => ({ success: true, data: [] })),
}));
vi.mock('@/demo/tour/frame', () => ({ isTourFrame: () => true }));
vi.mock('@/store/modules/auth', () => ({
  useAuthStore: () => ({ factoryId: 'F006', factoryType: 'MANUFACTURING', isFactoryViewReadOnly: false }),
}));
vi.mock('@/store/modules/permission', () => ({ usePermissionStore: () => permission }));
vi.mock('vue-router', () => ({ useRouter: () => ({ push: vi.fn() }) }));
vi.mock('@/composables/useCapability', () => ({
  useCapability: () => ({ fetchCapability: vi.fn(), hasAll: () => true, available: { value: new Set() } }),
}));
vi.mock('@/composables/useBlacklakeOverview', () => ({
  useBlacklakeOverview: () => ({ showNative: false }),
}));
vi.mock('@/composables/useChartResize', () => ({
  useChartResize: () => ({ observe: vi.fn(), disconnect: vi.fn() }),
}));
vi.mock('@/utils/echarts', () => ({
  default: { init: () => ({ resize: vi.fn(), dispose: vi.fn() }), connect: vi.fn() },
}));
vi.mock('element-plus', () => ({ ElMessage: { warning: vi.fn(), error: vi.fn() } }));

afterEach(() => {
  get.mockReset();
  localStorage.clear();
});

it.each([
  { batchCount: 3, pricedBatchCount: 2, unpricedBatchCount: 1, amount: 360, hidden: false, salesHidden: true, display: '¥360' },
  { batchCount: 3, pricedBatchCount: 2, unpricedBatchCount: 1, amount: null, hidden: true, salesHidden: false, display: '按权限不显示' },
  { batchCount: 0, pricedBatchCount: 0, unpricedBatchCount: 0, amount: null, hidden: false, salesHidden: false, display: '当前区间暂无采购数据' },
  { batchCount: 3, pricedBatchCount: 0, unpricedBatchCount: 3, amount: null, hidden: false, salesHidden: false, display: '暂无有价批次' },
  { batchCount: 1, pricedBatchCount: 1, unpricedBatchCount: 0, amount: 0, hidden: false, salesHidden: false, display: '¥0' },
])('renders procurement state $display from the executive response', async ({
  batchCount, pricedBatchCount, unpricedBatchCount, amount, hidden, salesHidden, display,
}) => {
  permission.canViewPrice = !salesHidden;
  get.mockResolvedValue({
    success: true,
    data: {
      amountsHidden: salesHidden,
      kpiCards: [],
      charts: {},
      procurement: {
        batchCount, pricedBatchCount, unpricedBatchCount, totalAmount: amount,
        averageBatchAmount: amount === null ? null : amount / pricedBatchCount, amountsHidden: hidden,
      },
    },
  });

  const wrapper = shallowMount(Dashboard, {
    global: {
      directives: { loading: () => undefined },
      renderStubDefaultSlot: true,
      stubs: { ElCard: { template: '<section><slot name="header" /><slot /></section>' } },
    },
  });
  try {
    await flushPromises();
    expect(get).toHaveBeenCalledWith('/F006/smart-bi/dashboard/executive/custom?startDate=2026-12-01&endDate=2026-12-10');
    const procurement = wrapper.get('[aria-label="采购概览"]');
    expect(procurement.text()).toContain(display);
    if (batchCount > 0) {
      expect(procurement.get('[data-testid="priced-batch-count"]').text()).toBe(String(pricedBatchCount));
      expect(procurement.get('[data-testid="unpriced-batch-count"]').text()).toBe(String(unpricedBatchCount));
    }
    if (hidden) expect(procurement.text()).not.toContain('¥');
  } finally {
    wrapper.unmount();
  }
});
