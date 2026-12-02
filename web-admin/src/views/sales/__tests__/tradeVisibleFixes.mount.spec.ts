import { defineComponent, h, type Component } from 'vue';
import { flushPromises, shallowMount } from '@vue/test-utils';
import { beforeEach, describe, expect, it, vi } from 'vitest';
import SalesOrders from '../orders/list.vue';
import SalesOrderDetail from '../orders/detail.vue';
import PurchaseOrders from '@/views/procurement/orders/list.vue';
import PaymentRequests from '../payment-requests/list.vue';
import MaterialTypes from '@/views/warehouse/material-types/list.vue';

const api = vi.hoisted(() => ({ get: vi.fn(), post: vi.fn(), canReadProduction: false }));
vi.mock('@/api/request', () => ({
  get: api.get, post: api.post, put: vi.fn(), del: vi.fn(),
  default: { get: api.get, post: api.post },
}));
vi.mock('@/store/modules/auth', () => ({ useAuthStore: () => ({ factoryId: 'F006', user: { id: 8 } }) }));
vi.mock('@/store/modules/permission', () => ({
  usePermissionStore: () => ({
    canAccess: (module: string) => module === 'production' && api.canReadProduction,
    canWrite: () => false, canRead: () => true, hasPermission: () => false,
  }),
}));
vi.mock('@/composables/useBusinessMode', () => ({ useBusinessMode: () => ({ label: (label: string) => label }) }));
vi.mock('vue-router', () => ({
  useRoute: () => ({ path: '/sales/orders', fullPath: '/sales/orders', query: {}, params: { id: 'S1' } }),
  useRouter: () => ({ push: vi.fn(), replace: vi.fn(), resolve: () => ({ href: '' }) }),
}));

const pass = defineComponent({ setup(_, { slots }) { return () => h('div', slots.default?.()); } });
const tabs = defineComponent({
  props: { items: { type: Array<{ value: string; label: string }>, default: () => [] } },
  setup(props, { slots }) {
    return () => h('div', props.items.map(item => h('span', { key: item.value }, slots.default?.({ item }))));
  },
});
const footer = defineComponent({
  props: ['stats'],
  setup(props) { return () => h('output', { 'data-testid': 'fixture-summary-count' }, String(props.stats?.[0]?.value ?? '')); },
});
const dictionaryColumn = defineComponent({
  props: ['prop'],
  setup(props, { slots }) {
    const rows = [
      { category: 'RAW_MATERIAL', storageType: 'dry' },
      { category: 'PACKAGING', storageType: 'DRY' },
      { category: 'CUSTOM_CODE', storageType: '自定义仓区' },
    ];
    return () => ['category', 'storageType'].includes(props.prop)
      ? h('div', { 'data-column': props.prop }, rows.map(row => h('span', slots.default?.({ row }))))
      : null;
  },
});

function mountPage(component: Component) {
  return shallowMount(component, {
    global: {
      directives: { loading: () => undefined },
      stubs: {
        UCard: pass, UTabs: tabs, CanvasAwareWrapper: pass, TableFooter: footer, ElTable: true, ElTableColumn: true,
        ...(component === MaterialTypes ? { CompatTable: pass, CompatTableColumn: dictionaryColumn } : {}),
      },
    },
  });
}

interface OrderSearch {
  dateRange: [string, string] | null;
  searchKeyword: string;
  statusFilter: string;
  handleSearch?: () => void;
  handleOrderSearch?: () => void;
  handleRefresh: () => void;
}
const ok = (data: unknown) => ({ success: true, data });

describe('贸易页面可见问题', () => {
  beforeEach(() => {
    api.get.mockReset();
    api.post.mockReset();
    api.canReadProduction = false;
    api.get.mockImplementation(async (path: string, options?: { params?: { keyword?: string } }) => {
      if (path.endsWith('/sales/orders/S1')) return ok({ id: 'S1', status: 'DRAFT', items: [] });
      if (path.includes('/production-plans/by-sales-order/')) return ok([]);
      if (path.includes('/orders/by-status') || /\/(purchase|sales)\/orders$/.test(path)) {
        return ok({ content: [], totalElements: options?.params?.keyword ? 0 : 101 });
      }
      return ok([]);
    });
    api.post.mockImplementation(async (_path: string, body: { filterConditions?: { keyword?: string } }) =>
      ok({ stats: [{ value: body?.filterConditions?.keyword ? 0 : 101 }] }));
  });

  it.each([
    ['采购', PurchaseOrders, 'purchase', 'purchaseOrder'],
    ['销售', SalesOrders, 'sales', 'salesOrder'],
  ] as const)('%s订单列表和页脚使用同一组已提交筛选条件', async (_label, component, domain, summaryType) => {
    const wrapper = mountPage(component);
    await flushPromises();
    const summaryPath = '/F006/list-summary/' + summaryType;
    expect(wrapper.get('[data-testid="fixture-summary-count"]').text()).toBe('101');

    const vm = wrapper.vm as unknown as OrderSearch;
    vm.searchKeyword = '  找不到  ';
    await flushPromises();
    expect(wrapper.get('[data-testid="fixture-summary-count"]').text()).toBe('101');

    vm.statusFilter = 'DRAFT';
    vm.dateRange = ['2026-11-01', '2026-11-24'];
    (vm.handleSearch ?? vm.handleOrderSearch)?.();
    await flushPromises();
    expect(api.get).toHaveBeenCalledWith('/F006/' + domain + '/orders/by-status', {
      params: expect.objectContaining({ page: 1, status: 'DRAFT', keyword: '找不到', startDate: '2026-11-01', endDate: '2026-11-24' }),
    });
    expect(api.post).toHaveBeenCalledWith(summaryPath, {
      filterConditions: { status: 'DRAFT', keyword: '找不到' }, dateFrom: '2026-11-01', dateTo: '2026-11-24',
    });
    expect(wrapper.get('[data-testid="fixture-summary-count"]').text()).toBe('0');

    vm.handleRefresh();
    await flushPromises();
    expect(wrapper.get('[data-testid="fixture-summary-count"]').text()).toBe('101');
    wrapper.unmount();
  });

  it.each([false, true])('详情加载按现有生产模块访问权限决定是否读取关联生产计划（%s）', async (allowed) => {
    api.canReadProduction = allowed;
    const wrapper = mountPage(SalesOrderDetail);
    await flushPromises();
    expect(api.get).toHaveBeenCalledWith('/F006/sales/orders/S1');
    expect(api.get.mock.calls.some(([path]) => path === '/F006/production-plans/by-sales-order/S1')).toBe(allowed);
    wrapper.unmount();
  });

  it('付款申请首屏说明使用中文业务用语', () => {
    const wrapper = mountPage(PaymentRequests);
    expect(wrapper.get('.page-subtitle').text()).toBe('向客户付款，用于退款、返利或销售费用');
    wrapper.unmount();
  });

  it('原料字典兼容旧枚举大小写并沿用未知状态词条', () => {
    const wrapper = mountPage(MaterialTypes);
    expect(wrapper.findAll('[data-column="category"] span').map(cell => cell.text()))
      .toEqual(['原料', '包材', '未知状态（CUSTOM_CODE）']);
    expect(wrapper.findAll('[data-column="storageType"] span').map(cell => cell.text()))
      .toEqual(['干货', '干货', '自定义仓区']);
    wrapper.unmount();
  });
});
