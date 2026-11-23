import { flushPromises, mount } from '@vue/test-utils';
import ElementPlus from 'element-plus';
import { describe, expect, it, vi } from 'vitest';
import { get } from '@/api/request';
import SupplyChainOverview from '../SupplyChainOverview.vue';
import receiptResponse from './material-receipt-f006.fixture.json';

vi.mock('@/api/request', () => ({ get: vi.fn() }));
vi.mock('@/store/modules/auth', () => ({ useAuthStore: () => ({ factoryId: 'F006' }) }));
vi.mock('@/store/modules/permission', () => ({
  usePermissionStore: () => ({
    canAccess: () => false,
    canViewPrice: false,
    canViewPurchasePrice: false,
  }),
}));
vi.mock('@/utils/echarts', () => ({
  default: { init: () => ({ setOption: vi.fn(), resize: vi.fn(), dispose: vi.fn() }) },
}));

describe('SupplyChainOverview 入库记录', () => {
  it('用 material-batches 真实字段显示名称、入库数量、单位和日期', async () => {
    vi.mocked(get).mockImplementation(async (url) => url === '/F006/material-batches'
      ? { ...receiptResponse, message: '' }
      : { success: true, data: { content: [], totalElements: 0 }, message: '' });
    const view = mount(SupplyChainOverview, {
      global: { plugins: [ElementPlus], stubs: { ChartInsightProvider: true } },
    });
    try {
      await flushPromises();
      expect(get).toHaveBeenCalledWith('/F006/material-batches', {
        params: { page: 1, size: 10 }, _silent: true,
      });
      const cells = view.get('#pane-receive').findAll('tbody tr:first-child td');
      expect(cells[1].text()).toBe('演示·250g食品盒');
      expect(cells[2].text()).toBe('2 个');
      expect(cells[4].text()).toBe('2026-11-10');
    } finally {
      view.unmount();
    }
  });
});
