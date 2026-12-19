import { flushPromises, mount } from '@vue/test-utils';
import ElementPlus from 'element-plus';
import { expect, it, vi } from 'vitest';
import { get, post } from '@/api/request';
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

it.each([
  ['kg', 9, false], ['箱', 0.9, false], ['kg', 8, true], ['箱', 0.8, true],
  ['kg', 1, false, 'missing'], ['箱', 1, true, 'refund'],
] as const)('checks %s %s against physical returns (%s, %s)', async (unit, quantity, allowed, mode) => {
  await loadLocaleModule('sales');
  vi.mocked(post).mockClear().mockResolvedValue({ success: true, data: {} });
  const history = [20, 20, 2, 30, 30];
  vi.mocked(get).mockImplementation(async (path: string) => {
    let data: unknown = [];
    if (path.endsWith('/sales/orders/SO1')) data = { id: 'SO1', status: 'PARTIAL_DELIVERED', items: [
      { productTypeId: 'P1', productName: 'Sample', deliveredQuantity: 5, unit: '箱',
        packagingBaseUnit: 'kg', packagingSpecId: 'BOX', packagingFactor: 10, unitPrice: 100 },
    ] };
    if (path.endsWith('/document-trace')) data = { anchorId: 'SO1', anchorType: 'SALES_ORDER',
      documents: history.map((_, i) => ({ documentType: 'SALES_RETURN', documentId: String(i) })) };
    if (path.includes('/return-orders/')) {
      const i = Number(path.split('/').pop());
      data = { id: String(i), sourceOrderId: 'SO1', factoryId: 'TEST-A', returnType: 'SALES_RETURN',
        withGoods: i !== 3, status: i === 4 ? 'REJECTED' : i === 2 ? 'DRAFT' : 'COMPLETED',
        items: mode === 'missing' ? null : [{ productTypeId: 'P1', quantity: history[i] }] };
    }
    return { success: true, data };
  });
  const page = mountDetail();
  try {
    await flushPromises();
    const vm = page.vm as unknown as {
      openReturnDialog(): void;
      handleCreateReturn(): Promise<void>;
      returnForm: { items: object[] };
    };
    vm.openReturnDialog();
    Object.assign(vm.returnForm, { reason: '包装破损', reasonCategory: '包装破损', withGoods: mode !== 'refund' });
    Object.assign(vm.returnForm.items[0], { selectedUnit: unit, quantity });
    await vm.handleCreateReturn();
    expect(post).toHaveBeenCalledTimes(allowed ? 1 : 0);
    if (allowed) {
      expect(post).toHaveBeenCalledWith('/TEST-A/return-orders', expect.objectContaining({
        items: [{ productTypeId: 'P1', itemName: 'Sample', quantity: mode === 'refund' ? 1 : 0.8, unitPrice: 100, reason: '' }],
      }));
    }
  } finally {
    page.unmount();
  }
});
