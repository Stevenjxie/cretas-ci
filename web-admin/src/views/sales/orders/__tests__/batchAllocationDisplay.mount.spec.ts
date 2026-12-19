import { flushPromises, mount } from '@vue/test-utils';
import ElementPlus from 'element-plus';
import { expect, it, vi } from 'vitest';
import { get } from '@/api/request';
import { loadLocaleModule } from '@/i18n';
import SalesOrderDetail from '../detail.vue';

vi.mock('@/api/request', () => ({
  get: vi.fn(), post: vi.fn(), put: vi.fn(),
  default: { get: vi.fn(), post: vi.fn() },
}));
vi.mock('@/store/modules/auth', () => ({ useAuthStore: () => ({ factoryId: 'TEST-A', user: { id: 1 } }) }));
vi.mock('@/store/modules/permission', () => ({
  usePermissionStore: () => ({ canWrite: () => true, canAccess: () => true }),
}));
vi.mock('@/composables/useBusinessMode', () => ({ useBusinessMode: () => ({ label: (key: string) => key }) }));
vi.mock('vue-router', () => ({
  useRoute: () => ({ params: { id: 'SO1' }, query: {}, path: '/sales/orders/SO1' }),
  useRouter: () => ({ push: vi.fn(), replace: vi.fn() }),
}));

function mountDetail() {
  return mount(SalesOrderDetail, {
    global: {
      plugins: [ElementPlus],
      stubs: {
        DocumentTraceDrawer: true, UTabs: true, UModal: true, UButton: true, UBadge: true,
        UEmpty: true, UAlert: true, UTable: true, UIcon: true, UInput: true, UFormField: true,
        URadioGroup: true, UInputNumber: true, UTextarea: true, USelectMenu: true, UCheckbox: true,
      },
    },
  });
}

async function openDialog(page: ReturnType<typeof mountDetail>) {
  await flushPromises();
  const vm = page.vm as unknown as { openBatchAllocDialog(id: string, number: string): Promise<void> };
  await vm.openBatchAllocDialog('D1', 'SHIP-1');
  await flushPromises();
  const dialog = page.findAll('[role="dialog"]').find(node => node.text().includes('成品批次分配'));
  expect(dialog).toBeDefined();
  return dialog!;
}

it.each([
  { lineId: undefined, sku: 'P1', expected: 'Delivery SKU' },
  { lineId: 11, sku: 'P1', expected: 'Delivery SKU' },
  { lineId: '22', sku: 'P1', expected: 'Second SKU' },
  { lineId: null, sku: 'P2', expected: 'Unique SKU' },
])('resolves $sku without borrowing another product name (line $lineId)', async ({ lineId, sku, expected }) => {
  await loadLocaleModule('sales');
  vi.mocked(get).mockImplementation(async (path: string) => {
    let data: unknown = [];
    if (path.endsWith('/sales/orders/SO1')) data = { id: 'SO1', status: 'APPROVED', items: [
      { productTypeId: 'OTHER', productName: 'Unlinked SKU' },
      { id: 11, productTypeId: 'OTHER', productName: 'Wrong SKU' },
      { id: 21, productTypeId: 'P1', productName: 'First SKU' },
      { id: 22, productTypeId: 'P1', productName: 'Second SKU' },
      { id: 31, productTypeId: 'P2', productName: 'Unique SKU' },
    ] };
    if (path.endsWith('/sales/deliveries/D1')) data = { items: [
      { id: 'I1', salesOrderItemId: lineId, productTypeId: sku, productName: 'Delivery SKU', deliveredQuantity: 2, unit: 'kg' },
    ] };
    return { success: true, data };
  });
  const page = mountDetail();
  try {
    const dialog = await openDialog(page);
    expect(dialog.text()).toContain(expected);
    expect(dialog.text()).not.toMatch(/Unlinked SKU|Wrong SKU|First SKU|未命名产品/);
  } finally {
    page.unmount();
  }
});

const heldReason = 'LOT-QC 100 box — awaiting inspection. Request QC release.';
it.each(['available', 'held', 'empty'])('allocation drawer shows the actual stock state (%s)', async (state) => {
  await loadLocaleModule('sales');
  vi.mocked(get).mockImplementation(async (path: string) => {
    let data: unknown = [];
    if (path.endsWith('/sales/orders/SO1')) data = { id: 'SO1', status: 'APPROVED', items: [] };
    if (path.endsWith('/product-types/sellable')) data = [{ id: 'P1', name: 'Catalog SKU' }];
    if (path.endsWith('/sales/deliveries/D1')) data = { items: [
      { id: 'I1', productTypeId: 'P1', deliveredQuantity: 2, unit: '盒' },
      { id: 'I2', productTypeId: 'P2', productName: 'Stored SKU', deliveredQuantity: 3, unit: 'kg' },
    ] };
    if (path.endsWith('/I2/batch-allocations')) data = [
      { finishedGoodsBatchId: 'B2', batchNumber: 'LOT-OLD', productionDate: '2026-11-24', allocatedQty: 3, unit: 'kg', eligible: true },
      { finishedGoodsBatchId: 'B3', batchNumber: 'LOT-UNDATED', allocatedQty: 1, unit: 'kg', eligible: true },
    ];
    if (path.includes('/I1/batch-allocations/recommend-fifo?') && state !== 'available') {
      return { success: true, data: [], message: '', actionHint: state === 'held' ? heldReason : undefined };
    }
    if (path.includes('/I1/batch-allocations/recommend-fifo?')) data = [
      { batchId: 'B1', batchNumber: 'LOT-NEW', productionDate: '2026-11-26', availableQuantity: 7, recommendedQuantity: 2, unit: '盒' },
    ];
    return { success: true, data };
  });
  const page = mountDetail();
  try {
    const dialog = await openDialog(page);
    expect(dialog!.text()).toContain('Catalog SKU');
    expect(dialog!.text()).toContain('Stored SKU');
    if (state !== 'available') {
      expect(dialog!.findAll('table')).toHaveLength(1);
      expect(dialog!.text().includes(heldReason)).toBe(state === 'held');
      expect(dialog!.text().includes('请先完成生产入库')).toBe(state === 'empty');
      return;
    }
    const [recommended, stored] = dialog!.findAll('table');
    expect(recommended!.findAll('thead th').map(cell => cell.text()))
      .toEqual(['批次号', '生产日期', '可用数量', '分配数量']);
    expect(recommended!.findAll('tbody td').slice(0, 3).map(cell => cell.text()))
      .toEqual(['LOT-NEW', '2026-11-26', '7盒']);
    expect(stored!.findAll('tbody td').slice(0, 3).map(cell => cell.text()))
      .toEqual(['LOT-OLD', '2026-11-24', '—']);
    expect(stored!.findAll('tbody tr')[1]!.findAll('td').slice(0, 3).map(cell => cell.text()))
      .toEqual(['LOT-UNDATED', '—', '—']);
    expect(stored!.get('input').attributes('aria-valuemax')).toBe('3');
  } finally {
    page.unmount();
  }
});
