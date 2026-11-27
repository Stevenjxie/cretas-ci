import { flushPromises, mount } from '@vue/test-utils';
import ElementPlus from 'element-plus';
import { beforeEach, expect, it, vi } from 'vitest';
import { readFileSync } from 'node:fs';
import BlacklakeCostOverview from '../BlacklakeCostOverview.vue';
const api = vi.hoisted(() => ({ getExternalCost: vi.fn() }));
vi.mock('@/api/smartbi/factoryGold', () => api);

beforeEach(() => api.getExternalCost.mockReset());
it('uses all-time totals and divides monthly costs separately by output unit', async () => {
  api.getExternalCost.mockResolvedValue({ success: true, data: {
    costCollectedAt: '2026-12-01T08:03:48+08:00', permissionMessage: null,
    summary: { totalCost: 7458221.97, workOrderCount: 300 },
    products: [{ productCode: 'P', productName: '牛肉', totalCost: 100 }, { productCode: 'T', productName: '测试产品', totalCost: 21430 }],
    workOrders: [
      { workOrderCode: 'GD202611040010', productCode: 'T', costDate: '2026-11-04', outputUnit: '箱', outputQty: 1000, totalCost: 21430 },
      { workOrderCode: 'A', productCode: 'P', costDate: '2026-11-10', outputUnit: 'KG', outputQty: 10, totalCost: 243.535 },
      { workOrderCode: 'B', productCode: 'P', costDate: '2026-10-01', outputUnit: 'KG', outputQty: 100, totalCost: 500 },
      { workOrderCode: 'C', productCode: 'P', costDate: '2026-11-11', outputUnit: 'KG', outputQty: 100, totalCost: null },
    ],
  } });
  const page = mount(BlacklakeCostOverview, { props: { factoryId: 'LIUSHANMEN', canViewPrice: true }, global: { plugins: [ElementPlus] } });
  await flushPromises();
  expect(api.getExternalCost).toHaveBeenCalledWith({ factoryId: 'LIUSHANMEN' }, true);
  expect(page.text()).toContain('7,458,221.97');
  expect(page.text()).toContain('工单 300');
  expect(page.text()).toContain('2026-11');
  const units = page.get('[data-testid="blacklake-unit-summary"]').text();
  expect(units).toContain('24.3535');
  expect(units).toContain('21.4300');
  const products = page.get('[data-testid="blacklake-overview-products"]').findAll('tbody tr');
  expect(products.at(-1)?.text()).toContain('测试产品');
  expect(products.at(-1)?.text()).toContain('黑湖测试单');
});

it.skipIf(!process.env.BLACKLAKE_LOCAL_SNAPSHOT)('renders the local read-only snapshot without mixing output units', async () => {
  const snapshot = JSON.parse(readFileSync(process.env.BLACKLAKE_LOCAL_SNAPSHOT!, 'utf8')) as {
    cost: Array<{ work_order_code: string; product_code: string; product_name: string; cost_date: string;
      output_unit: string; output_qty: number; total_cost: number }>;
  };
  const products = new Map(snapshot.cost.map(row => [row.product_code,
    { productCode: row.product_code, productName: row.product_name, totalCost: row.total_cost }]));
  api.getExternalCost.mockResolvedValue({ success: true, data: {
    costCollectedAt: '2026-11-27T08:03:48+08:00', permissionMessage: null,
    summary: { totalCost: snapshot.cost.reduce((sum, row) => sum + row.total_cost, 0), workOrderCount: snapshot.cost.length },
    products: [...products.values()],
    workOrders: snapshot.cost.map(row => ({ workOrderCode: row.work_order_code, productCode: row.product_code,
      costDate: row.cost_date, outputUnit: row.output_unit, outputQty: row.output_qty, totalCost: row.total_cost })),
  } });
  const page = mount(BlacklakeCostOverview, { props: { factoryId: 'LIUSHANMEN', canViewPrice: true }, global: { plugins: [ElementPlus] } });
  await flushPromises();
  expect(page.text()).toContain('7,458,221.97');
  expect(page.text()).toContain('工单 300');
  expect(products.size).toBe(60);
  const units = page.get('[data-testid="blacklake-unit-summary"]').findAll('tbody tr').map(row => row.text());
  for (const [unit, cost] of [['KG', '24.3535'], ['包', '57.4224'], ['盒', '9.5687'], ['箱', '21.4300'], ['袋', '0.1673']]) {
    expect(units.some(row => row.includes(unit) && row.includes(cost))).toBe(true);
  }
});
