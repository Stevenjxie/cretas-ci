import { flushPromises, mount } from '@vue/test-utils';
import ElementPlus from 'element-plus';
import { beforeEach, describe, expect, it, vi } from 'vitest';
import { loadLocaleModule } from '@/i18n';
import FinishedGoodsDetail from '../detail.vue';

const requests = vi.hoisted(() => ({ get: vi.fn() }));
vi.mock('@/api/request', () => ({ get: requests.get, post: vi.fn(), put: vi.fn() }));
vi.mock('vue-router', () => ({
  useRoute: () => ({ params: { id: 'QA-FG' } }),
  useRouter: () => ({ push: vi.fn() }),
}));
vi.mock('@/store/modules/auth', () => ({ useAuthStore: () => ({ factoryId: 'F006' }) }));
vi.mock('@/store/modules/permission', () => ({
  usePermissionStore: () => ({ canViewPrice: false, canWrite: () => false }),
}));
vi.mock('../useFinishedGoodsOwnership', () => ({
  useFinishedGoodsOwnership: () => ({
    loadOwnerCustomers: vi.fn(),
    presentation: () => ({ ownershipLabel: '自有', customerLabel: '' }),
  }),
}));

const detailPath = '/F006/sales/finished-goods/QA-FG';

beforeEach(async () => {
  await loadLocaleModule('sales');
  requests.get.mockReset();
  requests.get.mockResolvedValueOnce({
    success: true,
    data: { id: 'QA-FG', batchNumber: 'QA-FG', producedQuantity: 5.5, unit: 'kg' },
  });
});

describe('成品批次调整历史', () => {
  it('reads and shows the signed adjustment and saved reason', async () => {
    requests.get.mockResolvedValueOnce({ success: true, data: [{
      id: 1, adjustmentQuantity: -2.5, beforeProduced: 8, afterProduced: 5.5,
      reason: 'QA-count', createdAt: '2026-11-26T15:20:00',
    }] });
    const wrapper = mount(FinishedGoodsDetail, { global: { plugins: [ElementPlus] } });
    try {
      await flushPromises();
      expect(requests.get).toHaveBeenNthCalledWith(2, `${detailPath}/adjustments`, { _silent: true });
      expect(wrapper.text()).toContain('QA-count');
      expect(wrapper.text()).toContain('-2.5');
    } finally {
      wrapper.unmount();
    }
  });

  it('shows a load error when the adjustment endpoint fails', async () => {
    requests.get.mockRejectedValueOnce(new Error('offline'));
    const wrapper = mount(FinishedGoodsDetail, { global: { plugins: [ElementPlus] } });
    try {
      await flushPromises();
      expect(wrapper.text()).toContain('无法读取调整历史');
      expect(wrapper.text()).not.toContain('暂无调整记录');
    } finally {
      wrapper.unmount();
    }
  });
});
