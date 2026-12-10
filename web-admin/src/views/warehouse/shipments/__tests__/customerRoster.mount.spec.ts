import { flushPromises, mount } from '@vue/test-utils';
import ElementPlus from 'element-plus';
import { reactive } from 'vue';
import { beforeEach, describe, expect, it, vi } from 'vitest';
import ShipmentList from '../list.vue';

const api = vi.hoisted(() => ({ get: vi.fn(), post: vi.fn() }));
const auth = reactive({ factoryId: 'F006' });

vi.mock('@/api/request', () => ({
  get: (...args: unknown[]) => api.get(...args),
  post: (...args: unknown[]) => api.post(...args),
}));
vi.mock('@/store/modules/auth', () => ({ useAuthStore: () => auth }));
vi.mock('@/store/modules/permission', () => ({
  usePermissionStore: () => ({ canWrite: () => true, canViewPrice: true }),
}));

// 渲染真实页面提供的表格单元格和确认框内容。
const stubs = {
  UTable: {
    props: ['data'],
    template: `<div class="tbl"><div v-for="r in data" :key="r.id" :data-row="r.id">
      <slot name="customer-cell" :row="{ original: r }">{{ r.customerName }}</slot>
      <span data-testid="shipment-creator"><slot name="creator-cell" :row="{ original: r }" /></span>
      <slot name="actions-cell" :row="{ original: r }" />
    </div></div>`,
  },
  UModal: { props: ['open'], template: '<div v-if="open" role="dialog"><slot name="body" /></div>' },
  UButton: { template: '<button><slot /></button>' },
  UTabs: {
    props: ['modelValue', 'items'],
    emits: ['update:modelValue'],
    template: `<div><button v-for="t in items" :key="t.value" role="tab" @click="$emit('update:modelValue', t.value)">{{ t.label }}</button></div>`,
  },
};

describe('warehouse shipment customer labels', () => {
  beforeEach(() => {
    api.get.mockReset();
    api.post.mockReset();
    auth.factoryId = 'F006';
    api.get.mockImplementation(async (url: string) => {
      if (url.endsWith('/warehouse/deliveries/pending')) {
        return {
          success: true,
          data: {
            content: [{
              id: 'DEL-1',
              deliveryNumber: 'DEL-1',
              customerName: '待确认客户',
              status: 'PENDING_WAREHOUSE_CONFIRM',
            }],
            totalElements: 1,
          },
        };
      }
      if (url.endsWith('/shipments')) {
        return {
          success: true,
          data: {
            content: [{
              id: 'SHIP-1',
              shipmentNumber: 'SHIP-1',
              customerName: '历史客户',
              status: 'SHIPPED',
            }],
            totalElements: 1,
          },
        };
      }
      return { success: true, data: [] };
    });
  });

  it('mounts without the unrestricted customer roster and keeps row-scoped names', async () => {
    const wrapper = mount(ShipmentList, { global: { plugins: [ElementPlus], stubs } });
    await flushPromises();

    expect(wrapper.text()).toContain('待确认客户');
    expect(api.get.mock.calls.map(([url]) => url)).not.toContain('/F006/customers');

    const legacyTab = wrapper.findAll('[role="tab"]').find((tab) => tab.text().includes('历史'));
    expect(legacyTab).toBeDefined();
    await legacyTab!.trigger('click');
    await flushPromises();

    expect(wrapper.text()).toContain('历史客户');
    expect(api.get.mock.calls.map(([url]) => url)).not.toContain('/F006/customers');
    wrapper.unmount();
  });

  it.each([
    ['张示范', '张示范'],
    [undefined, '未知用户'],
  ])('displays the shipment creator in the pending row and confirmation dialog (%j)', async (shippedByName, expected) => {
    const delivery = {
      id: 'DEL-1', deliveryNumber: 'DEL-1', customerName: '待确认客户',
      status: 'PENDING_WAREHOUSE_CONFIRM', shippedBy: 1309, shippedByName, items: [],
    };
    api.get.mockImplementation(async (url: string) => {
      if (url.endsWith('/warehouse/deliveries/pending')) {
        return { success: true, data: { content: [delivery], totalElements: 1 } };
      }
      if (url.endsWith('/sales/deliveries/DEL-1')) return { success: true, data: delivery };
      return { success: true, data: [] };
    });
    const wrapper = mount(ShipmentList, { global: { plugins: [ElementPlus], stubs } });
    await flushPromises();
    expect(wrapper.get('[data-testid="shipment-creator"]').text()).toBe(expected);
    await wrapper.get('[data-testid="shipments-open-confirm"]').trigger('click');
    await flushPromises();
    const creator = wrapper.get('[role="dialog"]').findAll('dt').find(label => label.text() === '销售创建人');
    expect(creator?.element.nextElementSibling?.textContent).toBe(expected);
    expect(api.post).not.toHaveBeenCalled();
  });
});
