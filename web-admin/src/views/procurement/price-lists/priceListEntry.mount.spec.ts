import { flushPromises, shallowMount } from '@vue/test-utils';
import { defineComponent, h } from 'vue';
import { expect, it, vi } from 'vitest';
import { toDateString } from '@/utils/dateFormat';
import PriceList from './list.vue';

const io = vi.hoisted(() => ({
  post: vi.fn(),
  get: vi.fn().mockResolvedValue({ success: true, data: { content: [], totalElements: 0 } }),
  canViewPrice: false,
  canViewPurchasePrice: true,
}));
vi.mock('@/store/modules/auth', () => ({ useAuthStore: () => ({ factoryId: 'F006' }) }));
vi.mock('@/store/modules/permission', () => ({ usePermissionStore: () => ({
  canWrite: () => true,
  canViewPrice: io.canViewPrice,
  canViewPurchasePrice: io.canViewPurchasePrice,
}) }));
vi.mock('@/api/request', () => ({
  get: io.get,
  post: io.post,
  del: vi.fn(),
}));
vi.mock('element-plus', () => ({
  ElMessage: { success: vi.fn(), error: vi.fn() },
  ElMessageBox: {},
}));

const modal = defineComponent({
  props: ['open'],
  setup: (props, { slots }) => () => props.open ? h('section', [slots.body?.(), slots.footer?.()]) : null,
});
const pass = defineComponent({ setup: (_props, { slots }) => () => h('div', slots.default?.()) });
const button = defineComponent({ setup: (_props, { slots }) => () => h('button', slots.default?.()) });
const input = defineComponent({
  props: ['modelValue'],
  emits: ['update:modelValue'],
  setup: (props, { emit }) => () => h('input', {
    value: props.modelValue,
    onInput: (event: Event) => emit('update:modelValue', (event.target as HTMLInputElement).value),
  }),
});

it('opens with today, provides missing-field feedback, and sends keyboard-entered dates', async () => {
  const wrapper = shallowMount(PriceList, {
    global: { stubs: { UModal: modal, UFormField: pass, UButton: button, UInput: input,
      OrderDeliveryDatePicker: false, ElInput: input, ElDatePicker: true } },
  });
  const open = wrapper.findAll('button').find(candidate => candidate.text() === '新建价格表')!;
  await open.trigger('click');
  const from = wrapper.get<HTMLInputElement>('input[aria-label="生效日期"]');
  const to = wrapper.get<HTMLInputElement>('input[aria-label="失效日期"]');
  expect(from!.element.value).toBe(toDateString(new Date()));
  const submit = wrapper.findAll('button').find(candidate => candidate.text() === '创建')!;
  await submit.trigger('click');
  expect(wrapper.get('[role="alert"]').text()).toBe('请输入价格表名称');
  expect(io.post).not.toHaveBeenCalled();

  const { form } = wrapper.vm as unknown as { form: { name: string; items: { itemName: string; standardPrice?: number }[] } };
  form.name = '原料采购价';
  await from!.setValue('20260230');
  await submit.trigger('click');
  expect(wrapper.findAll('[role="alert"]').map(alert => alert.text())).toContain('请输入正确日期（YYYY-MM-DD）');
  await from!.setValue('20261001');
  await to!.setValue('2026-12-31');
  await submit.trigger('click');
  expect(wrapper.get('[role="alert"]').text()).toBe('请填写第 1 行项目名称');
  form.items[0]!.itemName = '原料';
  await submit.trigger('click');
  expect(io.post).not.toHaveBeenCalled();
  expect(wrapper.get('[role="alert"]').text()).toBe('请填写第 1 行标准价');

  form.items[0]!.standardPrice = 0;
  io.post.mockResolvedValue({ success: true });
  await submit.trigger('click');
  await flushPromises();
  expect(io.post).toHaveBeenCalledWith('/F006/price-lists', expect.objectContaining({
    effectiveFrom: '2026-10-01', effectiveTo: '2026-12-31',
    items: [expect.objectContaining({ standardPrice: 0 })],
  }));
  wrapper.unmount();
});

it('blocks price-list loading after configured purchase read is revoked', async () => {
  io.get.mockClear();
  io.canViewPrice = true;
  io.canViewPurchasePrice = false;
  const wrapper = shallowMount(PriceList);
  await flushPromises();
  expect(wrapper.text()).toContain('您没有查看价格数据的权限');
  expect(io.get).not.toHaveBeenCalled();
  wrapper.unmount();
});
