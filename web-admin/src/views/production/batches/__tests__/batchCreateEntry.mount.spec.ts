import { afterEach, describe, expect, it, vi } from 'vitest';
import { flushPromises, mount } from '@vue/test-utils';
import { createPinia, setActivePinia } from 'pinia';
import { loadLocaleModule } from '@/i18n';
import { setExplicitLocale } from '@/i18n/preferences';
import { nuxtPilotStubs } from '@/components/compat/testStubs';
import BatchesList from '../list.vue';

const mocks = vi.hoisted(() => ({
  get: vi.fn(),
  post: vi.fn(),
  push: vi.fn(),
  canWrite: vi.fn(),
}));

vi.mock('vue-router', () => ({ useRouter: () => ({ push: mocks.push }) }));
vi.mock('@/store/modules/auth', () => ({ useAuthStore: () => ({ factoryId: 'F-1' }) }));
vi.mock('@/store/modules/permission', () => ({
  usePermissionStore: () => ({ canWrite: mocks.canWrite, canViewPrice: false }),
}));
vi.mock('@/api/request', () => ({ get: mocks.get, post: mocks.post }));
vi.mock('@/api/printApi', () => ({ safePrint: vi.fn() }));

async function mountList(locale: string, canWrite = true) {
  vi.clearAllMocks();
  mocks.canWrite.mockReturnValue(canWrite);
  mocks.get.mockResolvedValue({ success: true, data: { content: [], totalElements: 0 } });
  setActivePinia(createPinia());
  await loadLocaleModule('production');
  setExplicitLocale(locale);

  const wrapper = mount(BatchesList, {
    global: {
      renderStubDefaultSlot: true,
      stubs: {
        ...nuxtPilotStubs,
        ConceptDisambiguationAlert: true,
        CompatButton: { template: '<button><slot /></button>' },
        CompatInput: true,
        CompatSelect: true,
        CompatPagination: true,
        ElTable: { template: '<div />' },
        ElTableColumn: { template: '<div />' },
      },
      directives: { loading: () => {} },
    },
  });
  await flushPromises();
  return wrapper;
}

afterEach(() => setExplicitLocale(undefined));

describe('production batch creation entry', () => {
  it.each([
    ['zh-CN', '前往生产计划建批'],
    ['en-US', 'Create batch from a production plan'],
    ['it-IT', 'Crea lotto da un piano di produzione'],
  ])('opens Production Plans without posting a batch in %s', async (locale, label) => {
    const wrapper = await mountList(locale);
    try {
      const button = wrapper.findAll('button').find((candidate) => candidate.text() === label);
      expect(button).toBeDefined();
      await button!.trigger('click');
      await flushPromises();

      expect(mocks.get).toHaveBeenCalledWith('/F-1/processing/batches-with-clerk-wip', expect.any(Object));
      expect(mocks.push).toHaveBeenCalledExactlyOnceWith('/production/plans');
      expect(mocks.post).not.toHaveBeenCalled();
    } finally {
      wrapper.unmount();
    }
  });

  it('only offers the create entry to users with production write permission', async () => {
    const wrapper = await mountList('zh-CN', false);
    try {
      expect(wrapper.text()).not.toContain('前往生产计划建批');
      expect(mocks.canWrite).toHaveBeenCalledWith('production');
    } finally {
      wrapper.unmount();
    }
  });
});
