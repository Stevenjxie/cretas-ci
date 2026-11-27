import { flushPromises, mount } from '@vue/test-utils';
import ElementPlus from 'element-plus';
import { defineComponent } from 'vue';
import { expect, it, vi } from 'vitest';
import { post } from '@/api/request';
import { i18n } from '@/i18n';
import EmployeeList from '../list.vue';

vi.mock('@/store/modules/auth', () => ({ useAuthStore: () => ({ factoryId: 'F006' }) }));
vi.mock('@/store/modules/permission', () => ({ usePermissionStore: () => ({ canWrite: () => true }) }));
vi.mock('@/api/request', () => ({
  get: vi.fn(async (path: string) => ({
    success: true,
    data: path.endsWith('/departments/active') ? [] : { content: [], totalElements: 0 },
  })),
  post: vi.fn(async () => ({ success: true, data: { id: 1 } })),
  put: vi.fn(),
  del: vi.fn(),
}));

it('requires an initial password before submitting the employee add dialog', async () => {
  const wrapper = mount(EmployeeList, {
    global: {
      plugins: [ElementPlus],
      stubs: {
        ElDialog: defineComponent({
          props: { modelValue: Boolean },
          setup: (props, { slots }) => () =>
            props.modelValue ? [...(slots.default?.() ?? []), ...(slots.footer?.() ?? [])] : null,
        }),
      },
    },
  });
  try {
    const button = (label: string) => {
      const match = wrapper.findAll('button').find(element => element.text() === label);
      if (!match) throw new Error(`Missing button: ${label}`);
      return match;
    };
    await button('添加员工').trigger('click');
    await flushPromises();
    await wrapper.get('input[placeholder="请输入姓名"]').setValue('QA Employee');
    await wrapper.get('input[placeholder="请输入用户名"]').setValue('qa_employee');
    const role = wrapper.findAllComponents({ name: 'ElSelect' })
      .find(select => select.props('placeholder') === '请选择角色');
    if (!role) throw new Error('Missing role select');
    role.vm.$emit('update:modelValue', 'operator');
    await flushPromises();

    await button('确定').trigger('click');
    await flushPromises();
    expect(post).not.toHaveBeenCalled();
    await vi.waitFor(() => expect(wrapper.text()).toContain(i18n.global.t('validation.initialPassword.required')));

    const password = 'Example!Pass9';
    await wrapper.get('input[type="password"]').setValue(` ${password}`);
    await button('确定').trigger('click');
    await flushPromises();
    expect(post).not.toHaveBeenCalled();
    await vi.waitFor(() => expect(wrapper.text()).toContain(i18n.global.t('validation.initialPassword.outerWhitespace')));

    await wrapper.get('input[type="password"]').setValue(password);
    await button('确定').trigger('click');
    await flushPromises();
    expect(post).toHaveBeenCalledTimes(1);
    expect(post).toHaveBeenCalledWith('/F006/users', expect.objectContaining({
      username: 'qa_employee',
      password,
    }));
  } finally {
    wrapper.unmount();
  }
});
