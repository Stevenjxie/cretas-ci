import { flushPromises, mount } from '@vue/test-utils';
import ElementPlus, { ElMessage, ElSelect } from 'element-plus';
import { expect, it, vi } from 'vitest';
import { get, post } from '@/api/request';
import UserList from './list.vue';

vi.mock('@/store/modules/auth', () => ({ useAuthStore: () => ({ factoryId: 'F-TEST' }) }));
vi.mock('@/store/modules/permission', () => ({ usePermissionStore: () => ({ canWrite: () => true }) }));
vi.mock('@/api/request', () => ({ get: vi.fn(), post: vi.fn(), put: vi.fn() }));

it('posts an enabled account when an administrator submits the create dialog', async () => {
  vi.mocked(get).mockResolvedValue({ success: true, data: { content: [], totalElements: 0 }, message: '' });
  vi.mocked(post).mockResolvedValue({ success: true, data: {}, message: '' });
  const warn = vi.spyOn(ElMessage, 'warning');

  const wrapper = mount(UserList, { global: { plugins: [ElementPlus] } });
  const clickButton = async (label: string) => {
    const button = wrapper.findAll('button').find(candidate => candidate.text() === label);
    expect(button).toBeDefined();
    await button?.trigger('click');
  };

  await flushPromises();
  await clickButton('添加账号');
  await wrapper.get('input[placeholder="字母、数字、下划线，3-20位"]').setValue('test_operator');
  const passwordInput = wrapper.get('input[placeholder="6-20位密码"]');
  await passwordInput.setValue('      ');
  await wrapper.get('input[placeholder="请输入真实姓名"]').setValue('测试用户');
  const role = wrapper.findAllComponents(ElSelect).find(select => select.props('placeholder') === '请选择角色');
  expect(role).toBeDefined();
  role?.vm.$emit('update:modelValue', 'operator');
  await flushPromises();
  await clickButton('确认创建');
  await flushPromises();
  expect(post).not.toHaveBeenCalled();
  expect(warn).toHaveBeenCalledWith('密码不能全为空白字符');

  await passwordInput.setValue('Example!Pass9');
  await clickButton('确认创建');
  await flushPromises();

  expect(post).toHaveBeenCalledExactlyOnceWith('/F-TEST/users', {
    username: 'test_operator',
    password: 'Example!Pass9',
    fullName: '测试用户',
    phone: undefined,
    roleCode: 'operator',
    isActive: true,
  });
});
