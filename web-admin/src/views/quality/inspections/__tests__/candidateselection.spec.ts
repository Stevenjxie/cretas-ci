import { flushPromises, mount } from '@vue/test-utils';
import ElementPlus from 'element-plus';
import { expect, it, vi } from 'vitest';
import { nuxtPilotStubs } from '@/components/compat/testStubs';
import Page from '../list.vue';

const get = vi.hoisted(() => vi.fn());
vi.mock('vue-router', () => ({ useRoute: () => ({ query: {} }), useRouter: () => ({}) }));
vi.mock('@/store/modules/auth', () => ({ useAuthStore: () => ({ factoryId: 'F006' }) }));
vi.mock('@/store/modules/permission', () => ({ usePermissionStore: () => ({ canWrite: () => true }) }));
vi.mock('@/api/request', () => ({ get, post: vi.fn() }));
vi.mock('@/composables/useListSummary', () => ({ useListSummary: () => ({ summary: null, loading: false }) }));
vi.mock('@/composables/useCreateAndReturn', () => ({ useCreateAndReturn: () => ({ goCreate: vi.fn() }) }));

it('keeps a remote material selection after search resets and clears it on stage change', async () => {
  const material = { id: 'lot-101', type: 'MATERIAL_BATCH', number: 'QA-101' };
  get.mockImplementation(async (url, config) => {
    const { stage, keyword } = config?.params ?? {};
    const data = url.endsWith('/inspection-objects')
      ? stage === 'INCOMING' && keyword === 'QA' ? [material] : []
      : url.endsWith('/inspections') ? { content: [], totalElements: 0 } : [];
    return { success: true, data };
  });
  const page = mount(Page, { global: { plugins: [ElementPlus], stubs: {
    ...nuxtPilotStubs, CanvasAwareWrapper: { template: '<div><slot /></div>' }, CanvasDynamicFields: true,
    TableFooter: true, UpstreamMissingHint: true, ProductionBatchPicker: true,
  } } });
  try {
    await flushPromises();
    await page.findAll('button').find(b => b.text() === '新建质检')!.trigger('click');
    const stage = () => page.get('[data-testid="inspection-entry-stage"] select');
    const picker = () => page.get('[data-testid="inspection-object-picker"] select');
    await stage().setValue('INCOMING');
    await flushPromises();
    const menu = () => page.getComponent('[data-testid="inspection-object-picker"]');
    const filter = async (keyword: string) => {
      (menu().props('filterMethod') as (value: string) => void)(keyword);
      await new Promise(resolve => setTimeout(resolve, 300));
      await flushPromises();
    };
    await filter('QA');
    expect(picker().text()).toContain(material.number);
    await picker().setValue(material.id);
    await filter('');
    expect(page.get('[data-testid="inspection-object-selected"]').text()).toContain(material.number);
    expect(picker().text()).toContain(material.number);
    await stage().setValue('OUTBOUND');
    await flushPromises();
    expect(page.find('[data-testid="inspection-object-selected"]').exists()).toBe(false);
    expect(picker().text()).not.toContain(material.number);
    expect(get).toHaveBeenCalledWith('/F006/processing/quality/inspection-objects',
      { params: { stage: 'OUTBOUND', type: 'SALES_DELIVERY' } });
  } finally {
    page.unmount();
  }
});
