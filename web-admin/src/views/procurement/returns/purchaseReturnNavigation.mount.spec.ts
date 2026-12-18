import { describe, expect, it, vi } from 'vitest';
import { flushPromises, shallowMount } from '@vue/test-utils';
import { reactive } from 'vue';
import PurchaseReturns from './list.vue';

const api = vi.hoisted(() => ({
  getReturnOrder: vi.fn(), listReturnOrders: vi.fn(), error: vi.fn(),
}));
const route = reactive({ query: { documentId: 'R1' } });
vi.mock('vue-router', () => ({ useRoute: () => route, useRouter: () => ({ replace: vi.fn() }) }));
vi.mock('@/store/modules/auth', () => ({ useAuthStore: () => ({ factoryId: 'F1' }) }));
vi.mock('@/store/modules/permission', () => ({ usePermissionStore: () => ({ canWrite: () => false }) }));
vi.mock('@/i18n-pilot/useT', () => ({ useT: () => ({ t: (key: string) => key }) }));
vi.mock('element-plus', () => ({ ElMessage: api.error, ElMessageBox: {} }));
vi.mock('@/api/returnOrder', () => api);

describe('purchase return navigation', () => {
  it('loads the exact purchase return and clears it when the route changes to a foreign document', async () => {
    const order = { id: 'R1', factoryId: 'F1', returnType: 'PURCHASE_RETURN' };
    api.getReturnOrder.mockResolvedValueOnce(order).mockResolvedValueOnce({ ...order, id: 'R2', factoryId: 'F2' });
    api.listReturnOrders.mockResolvedValueOnce({ content: [], totalElements: 0 });
    const wrapper = shallowMount(PurchaseReturns, { global: { stubs: {
      UTable: { props: ['data'], template: '<div class="rows">{{ data }}</div>' },
      UButton: true, UAlert: true, USelect: true, UPagination: true, UBadge: true,
    } } });
    await flushPromises();
    expect(api.getReturnOrder).toHaveBeenCalledWith('F1', 'R1');
    expect(wrapper.get('.rows').text()).toContain('R1');
    route.query.documentId = 'R2';
    await flushPromises();
    expect(api.error).toHaveBeenCalled();
    expect(wrapper.get('.rows').text()).toBe('[]');
    route.query.documentId = '';
    await flushPromises();
    expect(api.listReturnOrders).toHaveBeenCalledWith('F1', expect.objectContaining({ returnType: 'PURCHASE_RETURN' }));
    wrapper.unmount();
  });
});
