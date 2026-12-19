import { flushPromises, mount } from '@vue/test-utils';
import ElementPlus from 'element-plus';
import { expect, it, vi } from 'vitest';
import { nuxtPilotStubs } from '@/components/compat/testStubs';
import { CompatInputNumber } from '@/components/compat';
import Page from '../list.vue';

const get = vi.hoisted(() => vi.fn());
vi.mock('vue-router', () => ({ useRoute: () => ({ query: {} }), useRouter: () => ({}) }));
vi.mock('@/store/modules/auth', () => ({ useAuthStore: () => ({ factoryId: 'F006' }) }));
vi.mock('@/store/modules/permission', () => ({ usePermissionStore: () => ({ canWrite: () => true }) }));
vi.mock('@/api/request', () => ({ get, post: vi.fn() }));
vi.mock('@/composables/useListSummary', () => ({ useListSummary: () => ({ summary: null, loading: false }) }));
vi.mock('@/composables/useCreateAndReturn', () => ({ useCreateAndReturn: () => ({ goCreate: vi.fn() }) }));

async function openInspection() {
  get.mockResolvedValue({ success: true, data: { content: [], totalElements: 0 } });
  const page = mount(Page, { global: { plugins: [ElementPlus], stubs: {
    ...nuxtPilotStubs, CanvasAwareWrapper: { template: '<div><slot /></div>' }, CanvasDynamicFields: true,
    TableFooter: true, UpstreamMissingHint: true, ProductionBatchPicker: true,
  } } });
  await flushPromises();
  await page.findAll('button').find(b => b.text() === '新建质检')!.trigger('click');
  const unit = page.get('[data-testid="inspection-sample-unit"] select');
  const fields = page.findAllComponents(CompatInputNumber);
  const set = (index: number, value: number) => fields[index].get('input').setValue(String(value));
  const values = () => fields.map(field => field.props('modelValue'));
  return { page, unit, set, values };
}

it.each([
  ['kg', 0, 2.5, 1, 2.4, [2.5, 2.4, 0.1]],
  ['g', 1, 2.4, 0, 2.5, [2.5, 2.4, 0.1]],
  ['L', 0, 0.3, 2, 0.1, [0.3, 0.2, 0.1]],
  ['mL', 2, 0.1, 0, 0.3, [0.3, 0.2, 0.1]],
  ['kg', 1, 0.1, 2, 0.2, [0.3, 0.1, 0.2]],
  ['t', 2, 0.2, 1, 0.1, [0.3, 0.1, 0.2]],
  ['件', 0, 5, 1, 3.1, [5, 3, 2]],
] as const)('balances %s after fields %i=%f and %i=%f', async (name, first, a, second, b, expected) => {
  const { page, unit, set, values } = await openInspection();
  try {
    await unit.setValue(name);
    await set(first, a);
    await set(second, b);
    expect(values()).toEqual(expected);
    expect(page.text()).toContain('数字一致');
  } finally {
    page.unmount();
  }
});

it('rejects a real excess of 0.01 kg', async () => {
  const { page, unit, set } = await openInspection();
  try {
    await unit.setValue('kg');
    await set(0, 2.5);
    await set(1, 2.51);
    expect(page.text()).toContain('2.51 > 抽样 2.5');
  } finally {
    page.unmount();
  }
});
it('blocks fractional amounts left over when switching to counts', async () => {
  const { page, unit, set } = await openInspection();
  try {
    await unit.setValue('kg');
    await set(0, 2.5);
    await set(1, 2.4);
    await unit.setValue('个');
    expect(page.text()).toContain('计数单位仅支持整数');
  } finally {
    page.unmount();
  }
});
