import { flushPromises, mount } from '@vue/test-utils';
import { expect, it, vi } from 'vitest';
import SupplierList from '../list.vue';
import { nuxtUiStubs } from './nuxtUiStubs';

const auth = vi.hoisted(() => ({ factoryId: 'F006', user: { id: 1 } }));
vi.mock('@/store/modules/auth', () => ({ useAuthStore: () => auth }));
vi.mock('@/store/modules/permission', () => ({ usePermissionStore: () => ({ canWrite: () => false }) }));
vi.mock('vue-router', () => ({ useRoute: () => ({ query: {} }) }));
vi.mock('../SupplierDetailDrawer.vue', () => ({ default: { template: '<div />' } }));
vi.mock('../SupplierImportDialog.vue', () => ({ default: { template: '<div />' } }));
vi.mock('@/api/supplierManagement', () => ({
  listSuppliers: async () => [
    { id: 'a', name: 'QA-A', contactPerson: 'Shared', address: 'QA-A-address' },
    { id: 'b', name: 'QA-B', contactPerson: 'Shared', address: 'QA-B-address' },
    { id: 'c', name: 'QA-C', contactPerson: 'Other', address: 'QA-C-address' },
  ],
  createSupplier: vi.fn(), downloadSupplierTemplate: vi.fn(), updateSupplierStatus: vi.fn(),
}));

const render = () => mount(SupplierList, {
  global: { stubs: { ...nuxtUiStubs, ConceptDisambiguationAlert: true, UPagination: true } },
});

it('restores the named view through the supplier list after remount, scoped to the current account', async () => {
  const first = render();
  await flushPromises();
  await first.get('input[placeholder="搜索供应商名称/简称/编号/联系人"]').setValue('Shared');
  await first.get('[data-testid="list-view-configure"]').trigger('click');
  await first.get('input[type="checkbox"][value="address"]').setValue(false);
  await first.get('[data-testid="list-view-sort"]').setValue('name-desc');
  await first.get('[data-testid="list-view-name"]').setValue('QA-view');
  await first.get('[data-testid="list-view-save"]').trigger('click');
  first.unmount();
  const reopened = render();
  await flushPromises();
  expect(reopened.get('[data-col="地址"]').text()).toContain('QA-C-address');
  await reopened.get('[data-testid="list-view-select"]').setValue('saved:QA-view');
  expect(reopened.find('[data-col="地址"]').exists()).toBe(false);
  const names = reopened.findAll('[data-col="供应商名称"] .cell').map(cell => cell.text());
  expect(names).toHaveLength(2);
  expect(names[0]).toContain('QA-B');
  expect(names[1]).toContain('QA-A');
  await reopened.get('[data-testid="list-view-select"]').setValue('');
  expect(reopened.get('[data-col="地址"]').text()).toContain('QA-C-address');
  reopened.unmount();
  auth.user.id = 2;
  const other = render();
  expect(other.find('option[value="saved:QA-view"]').exists()).toBe(false);
  auth.user.id = 1;
});
