import { flushPromises, shallowMount } from '@vue/test-utils';
import { defineComponent, h } from 'vue';
import { expect, it, vi } from 'vitest';
import CreateRequisitionDialog from '../CreateRequisitionDialog.vue';

const io = vi.hoisted(() => ({ create: vi.fn(), confirm: vi.fn() }));
vi.mock('@/store/modules/auth', () => ({ useAuthStore: () => ({ factoryId: 'F006', factoryType: 'RESTAURANT' }) }));
vi.mock('@/api/request', () => ({ get: vi.fn() }));
vi.mock('@/api/purchaseRequisition', () => ({ createRequisition: io.create }));
vi.mock('element-plus', () => ({ ElMessage: { warning: vi.fn(), success: vi.fn() } }));
vi.mock('@/components/compat/messages', () => ({ useCompatMessages: () => ({ ElMessageBox: { confirm: io.confirm } }) }));

const modal = defineComponent({
  setup: (_props, { slots }) => () => h('section', [slots.body?.(), slots.footer?.()]),
});
const button = defineComponent({
  setup: (_props, { slots }) => () => h('button', slots.default?.()),
});

it('requisition preserves a minus sign, prevents the request and accepts a confirmed past date', async () => {
  const wrapper = shallowMount(CreateRequisitionDialog, {
    props: { modelValue: true },
    global: { stubs: { UModal: modal, UButton: button, OrderQuantityField: false } },
  });
  const { form } = wrapper.vm as unknown as {
    form: { expectedDate: string; items: { materialTypeId: string; unit: string }[] };
  };
  Object.assign(form.items[0]!, { materialTypeId: 'M1', unit: 'kg' });
  form.expectedDate = '2020-01-01';
  await flushPromises();

  const input = wrapper.get<HTMLInputElement>('input[inputmode="decimal"]');
  const submit = wrapper.findAll('button').find(candidate => candidate.text() === '创建报货草稿')!;
  await input.setValue('-5');
  await submit.trigger('click');
  expect(input.element.value).toBe('-5');
  expect(wrapper.get('[role="alert"]').text()).toContain('大于 0');
  expect(io.create).not.toHaveBeenCalled();

  await input.setValue('0.125');
  io.confirm.mockRejectedValueOnce(new Error('cancel'));
  await submit.trigger('click');
  await flushPromises();
  expect(io.confirm).toHaveBeenCalledOnce();
  expect(io.create).not.toHaveBeenCalled();

  io.confirm.mockResolvedValueOnce('confirm');
  io.create.mockResolvedValueOnce({ success: true, data: { requisitionNumber: 'REQ1' } });
  await submit.trigger('click');
  await flushPromises();
  expect(io.create).toHaveBeenCalledWith('F006', expect.objectContaining({
    expectedDate: '2020-01-01',
    requestedItems: [expect.objectContaining({ quantity: 0.125 })],
  }));
  wrapper.unmount();
});

it('uses one shared grid for the requisition header and input rows', async () => {
  const source = await import('node:fs/promises').then(fs => fs.readFile(
    `${process.cwd()}/src/views/procurement/requisitions/CreateRequisitionDialog.vue`, 'utf8',
  ));
  expect(source).toContain('grid-template-columns: minmax(180px, 240px)');
  expect(source).toContain('.item-row > * { min-width: 0; width: 100%; }');
  expect(source).toContain('<span class="c-material">');
  expect(source).toContain('class="c-material"');
});
