import { flushPromises, mount } from '@vue/test-utils';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import ElementPlus from 'element-plus';
import { i18n } from '@/i18n';
import { nuxtPilotStubs } from '@/components/compat/testStubs';
import Recalls from '../recalls/index.vue';
import Disposition from '../disposition/list.vue';
import Inspections from '../inspections/list.vue';
import Picker from '../ProductionBatchPicker.vue';

const api = vi.hoisted(() => ({ get: vi.fn(), push: vi.fn(), replace: vi.fn() }));
vi.mock('@/api/request', () => ({ get: api.get, post: vi.fn() }));
vi.mock('vue-router', () => ({ useRoute: () => ({ query: {} }), useRouter: () => api }));
vi.mock('@/store/modules/auth', () => ({ useAuthStore: () => ({ factoryId: 'F006', user: { id: 1 } }) }));
vi.mock('@/store/modules/permission', () => ({ usePermissionStore: () => ({ canWrite: () => true }) }));
vi.mock('@/api/factoryRecall', () => ({ listFactoryRecalls: async () => [] }));
vi.mock('@/api/quality-disposition', () => ({
  getAvailableActions: async () => [], getPendingDispositions: async () => [], listHeldGoodsBatches: async () => [],
}));
vi.mock('@/composables/useListSummary', () => ({ useListSummary: () => ({ summary: null, loading: false }) }));
vi.mock('@/composables/useCreateAndReturn', () => ({ useCreateAndReturn: () => ({ goCreate: vi.fn() }) }));

const target = { id: 11446, batchNumber: 'DEMO-20261105-PB-001' };
const endpoint = '/F006/processing/batches-with-clerk-wip';
const global = { plugins: [ElementPlus, i18n], stubs: {
  ...nuxtPilotStubs, CanvasAwareWrapper: { template: '<div><slot /></div>' }, CanvasDynamicFields: true,
  TableFooter: true, UpstreamMissingHint: true, ListEmptyExplain: true,
  USelectMenu: {
    props: ['items'], emits: ['update:searchTerm', 'update:modelValue'],
    template: `<div><input @input="$emit('update:searchTerm', $event.target.value)" />
      <button v-for="item in items" :key="item.value" @click="$emit('update:modelValue', item.value)">{{ item.label }}</button>
      <footer><slot name="content-bottom" /></footer></div>`,
  },
} };
const page = (content: object[], totalPages = 1) => ({ success: true, data: { content, totalPages, totalElements: content.length } });
beforeEach(() => {
  vi.clearAllMocks();
  vi.useFakeTimers({ toFake: ['setTimeout', 'clearTimeout'] });
  api.get.mockImplementation(async (url: string, { params }: { params: Record<string, unknown> } = { params: {} }) => {
    if (url.endsWith('/quality-form')) return { success: true, data: { batchId: target.id, standardRevision: '1', items: [] } };
    if (url !== endpoint) return page([]);
    if (params.batchNumber === target.batchNumber) return page([target]);
    if (params.page === 2) return page([{ id: 2, batchNumber: 'SECOND' }], 2);
    return page([{ id: 1, batchNumber: 'LATEST' }, { id: 3, batchNumber: 'WIP', batchType: 'CLERK_WIP' }], 2);
  });
});
afterEach(() => { vi.useRealTimers(); });

describe('production batch selection beyond page one', () => {
  it('resolves an older disposition row independently of the menu', async () => {
    api.get.mockImplementation(async (url: string, options?: { params: { page: number } }) => {
      if (url.endsWith('/quality/inspections')) return page([{ id: 'qi', productionBatchId: target.id, result: 'FAIL' }]);
      if (url.endsWith('/batches') && options?.params.page === 2) return page([target], 2);
      return page([{ id: 1, batchNumber: 'LATEST' }], 2);
    });
    const wrapper = mount(Disposition, { global });
    try {
      await flushPromises();
      expect(wrapper.text()).toContain(target.batchNumber);
      expect(wrapper.getComponent(Picker).text()).not.toContain(target.batchNumber);
    } finally {
      wrapper.unmount();
    }
  });

  it.each([
    ['recalls', Recalls], ['disposition', Disposition], ['inspections', Inspections],
  ] as const)('%s searches the server and uses the returned ID', async (name, Page) => {
    const wrapper = mount(Page, { global });
    try {
      await flushPromises();
      if (name === 'inspections') {
        await wrapper.findAll('button').find(button => button.text() === '新建质检')!.trigger('click');
        await flushPromises();
      }
      const picker = wrapper.getComponent(Picker);
      expect(picker.text()).toContain('LATEST');
      expect(picker.text()).not.toContain('WIP');
      expect(picker.text()).not.toContain(target.batchNumber);
      await picker.get('footer button').trigger('click');
      await flushPromises();
      expect(picker.text()).toContain('SECOND');
      await picker.get('input').setValue('DEMO');
      await picker.get('input').setValue(target.batchNumber);
      await vi.advanceTimersByTimeAsync(299);
      expect(api.get.mock.calls.filter(([url]) => url === endpoint)).toHaveLength(2);
      await vi.advanceTimersByTimeAsync(1);
      expect(api.get).toHaveBeenCalledWith(endpoint, { params: { batchNumber: target.batchNumber, page: 1, size: 30 } });
      expect(picker.text()).not.toContain('LATEST');
      expect(picker.get('button').text()).toContain(target.batchNumber);
      await picker.get('button').trigger('click');
      await flushPromises();
      if (name === 'inspections') expect(api.get).toHaveBeenCalledWith('/F006/processing/batches/11446/quality-form', { params: { allowUnconfigured: true } });
      else expect(name === 'recalls' ? api.replace : api.push).toHaveBeenCalledWith({ query: { batchId: '11446' } });
    } finally {
      wrapper.unmount();
    }
  });
});
