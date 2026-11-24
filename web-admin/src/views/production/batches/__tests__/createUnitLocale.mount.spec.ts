import { afterEach, describe, expect, it, vi } from 'vitest';
import { flushPromises, shallowMount } from '@vue/test-utils';
import { createPinia, setActivePinia } from 'pinia';
import { loadLocaleModule } from '@/i18n';
import { setExplicitLocale } from '@/i18n/preferences';
import { nuxtPilotStubs } from '@/components/compat/testStubs';
import Page from '../list.vue';

const api = vi.hoisted(() => ({ get: vi.fn(), post: vi.fn() }));
vi.mock('@/api/request', () => ({ ...api, default: api }));
vi.mock('@/store/modules/auth', () => ({ useAuthStore: () => ({ factoryId: 'F-1' }) }));
vi.mock('@/store/modules/permission', () => ({
  usePermissionStore: () => ({ canWrite: () => true, canViewPrice: false }),
}));
vi.mock('vue-router', () => ({ useRouter: () => ({ push: vi.fn() }) }));

describe('batch creation units in Italian', () => {
  afterEach(() => setExplicitLocale('zh-CN'));

  it.each([
    ['Scatole', '箱'],
    ['Pezzi', '件'],
    ['Tonnellate', '吨'],
  ])('shows %s and sends the original unit', async (label, original) => {
    api.get.mockReset().mockImplementation(async (url: string) => ({
      success: true,
      data: url.endsWith('/product-types/active') ? [{ id: 'product-1', name: 'SKU-1' }] : { content: [], totalElements: 0 },
    }));
    api.post.mockReset().mockResolvedValue({ success: true });
    setActivePinia(createPinia());
    await loadLocaleModule('production');
    setExplicitLocale('it-IT');
    const page = shallowMount(Page, { global: {
      renderStubDefaultSlot: true,
      stubs: {
        ...nuxtPilotStubs,
        CompatOption: { name: 'CompatOption', props: ['label', 'value'], template: '<span>{{ label }}</span>' },
        ElTable: { template: '<div />' },
        ElTableColumn: { template: '<div />' },
      },
      directives: { loading: () => {} },
    } });
    const vm = page.vm as unknown as {
      handleCreate: () => Promise<void>;
      submitCreate: () => Promise<void>;
      createForm: { productTypeId: string; plannedQuantity: number; unit: string };
    };
    await vm.handleCreate();
    await flushPromises();
    const option = page.findAllComponents({ name: 'CompatOption' }).find(node => node.props('label') === label);
    expect(option).toBeDefined();
    vm.createForm.productTypeId = 'product-1';
    vm.createForm.plannedQuantity = 1;
    vm.createForm.unit = option!.props('value');
    await vm.submitCreate();
    expect(api.post).toHaveBeenCalledWith('/F-1/processing/batches', expect.objectContaining({ unit: original }));
    page.unmount();
  });
});
