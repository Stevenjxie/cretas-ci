import { flushPromises, mount } from '@vue/test-utils';
import ElementPlus from 'element-plus';
import { beforeEach, expect, it, vi } from 'vitest';
import BlacklakeCostOverview from '../BlacklakeCostOverview.vue';
const api = vi.hoisted(() => ({ getExternalCost: vi.fn() }));
vi.mock('@/api/smartbi/factoryGold', () => api);

beforeEach(() => api.getExternalCost.mockReset());
it('uses all-time totals and divides monthly costs separately by output unit', async () => {
  api.getExternalCost.mockResolvedValue({ success: true, data: {
    costCollectedAt: '2026-11-27T08:03:48+08:00', permissionMessage: null,
    summary: { totalCost: 7458221.97, workOrderCount: 300 },
    products: [{ productCode: 'P', productName: '牛肉', totalCost: 100 }, { productCode: 'T', productName: '测试产品', totalCost: 21430 }],
    workOrders: [
      { workOrderCode: 'GD202611040010', productCode: 'T', costDate: '2026-11-04', outputUnit: '箱', outputQty: 1000, totalCost: 21430 },
      { workOrderCode: 'A', productCode: 'P', costDate: '2026-11-10', outputUnit: 'KG', outputQty: 10, totalCost: 243.535 },
      { workOrderCode: 'B', productCode: 'P', costDate: '2026-10-01', outputUnit: 'KG', outputQty: 100, totalCost: 500 },
    ],
  } });
  const page = mount(BlacklakeCostOverview, { props: { factoryId: 'LIUSHANMEN', canViewPrice: true }, global: { plugins: [ElementPlus] } });
  await flushPromises();
  expect(api.getExternalCost).toHaveBeenCalledWith({ factoryId: 'LIUSHANMEN' }, true);
  expect(page.text()).toContain('7,458,221.97');
  expect(page.text()).toContain('工单 300');
  const units = page.get('[data-testid="blacklake-unit-summary"]').text();
  expect(units).toContain('24.3535');
  expect(units).toContain('21.4300');
  const products = page.get('[data-testid="blacklake-overview-products"]').findAll('tbody tr');
  expect(products.at(-1)?.text()).toContain('测试产品');
  expect(products.at(-1)?.text()).toContain('黑湖测试单');
});
