import { flushPromises, shallowMount } from '@vue/test-utils';
import { defineComponent, h } from 'vue';
import { expect, it, vi } from 'vitest';
import MyList from '../my-list.vue';
import List from '../list.vue';
import Detail from '../detail.vue';

const fixture = vi.hoisted(() => ({
  role: 'restaurant_manager', level: 'r',
  row: { id: 'PR1', requesterId: 41, requisitionNumber: 'PR-411', status: 'DRAFT', requestedItems: [] },
}));
vi.mock('@/store/modules/auth', () => ({
  useAuthStore: () => ({ currentRole: fixture.role, factoryId: 'F006', factoryType: 'RESTAURANT', user: { id: 41 } }),
}));
vi.mock('@/store/modules/permission', () => ({
  usePermissionStore: () => ({
    canAccess: () => true,
    canWrite: (module: string) => module === 'procurement' && ['w', 'rw'].includes(fixture.level),
    hasFullAccess: (module: string) => module === 'procurement' && fixture.level === 'rw',
  }),
}));
vi.mock('vue-router', () => ({ useRouter: () => ({}), useRoute: () => ({ params: { id: 'PR1' } }) }));
vi.mock('@/api/request', () => ({ get: vi.fn() }));
vi.mock('@/composables/useUserDirectory', () => ({
  useUserDirectory: () => ({ load: vi.fn(), personLabel: () => '申请人', personDepartment: () => '采购' }),
}));
vi.mock('@/api/purchaseRequisition', () => ({
  REQUISITION_STATUS_MAP: {},
  listRequisitions: async () => ({ success: true, data: { content: [fixture.row], totalElements: 1 } }),
  getRequisition: async () => ({ success: true, data: fixture.row }),
  getApprovalHistory: async () => ({ success: true, data: [] }),
}));

const passthrough = defineComponent({ setup: (_, { slots }) => () => h('div', slots.default?.()) });
const table = defineComponent({
  props: ['data'],
  setup: (props, { slots }) => () => h('div', props.data.map((original: unknown) => slots['actions-cell']?.({ row: { original } }))),
});
const global = {
  directives: { loading: vi.fn() },
  stubs: {
    UTable: table, UButton: passthrough, ElButton: passthrough, ElCard: passthrough,
    ElTable: true, ElDialog: true, ElDescriptions: true, ElPageHeader: true, ElDivider: true,
    ElTag: true, UBadge: true, USelect: true, UPagination: true, ListEmptyExplain: true,
  },
};

it.each([
  ['restaurant_manager', 'r'], ['warehouse_manager', 'r'], ['finance_manager', 'r'],
  ['department_admin', 'r'], ['department_admin', 'rw'], ['restaurant_manager', 'rw'],
  ['procurement_manager', 'w'], ['viewer', 'r'],
] as const)('%s procurement=%s controls draft actions', async (role, level) => {
  Object.assign(fixture, { role, level });
  const writable = level === 'rw';
  fixture.row.status = 'DRAFT';
  for (const component of [MyList, List]) {
    const list = shallowMount(component, { global });
    await flushPromises();
    expect(list.text()).toContain('详情');
    for (const label of component === MyList ? ['新建报货单', '提交采购计划', '删除'] : ['新建请购单', '删除']) {
      expect(list.text().includes(label), label).toBe(writable);
    }
    list.unmount();
  }
  for (const status of ['DRAFT', 'REJECTED']) {
    fixture.row.status = status;
    const detail = shallowMount(Detail, { global });
    await flushPromises();
    expect(detail.text()).toContain('PR-411');
    const actions = detail.get('.header-actions').text();
    for (const label of ['提交采购计划', '保存数量修改', '删除', '重开并修改']) {
      expect(actions.includes(label), label).toBe(writable && (status === 'DRAFT' ? label !== '重开并修改' : label === '重开并修改'));
    }
    detail.unmount();
  }
});
