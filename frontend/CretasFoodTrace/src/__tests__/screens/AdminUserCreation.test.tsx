import React from 'react';
import { Alert } from 'react-native';
import { Button, FAB } from 'react-native-paper';
import { fireEvent, render, waitFor } from '@testing-library/react-native';
import type MockAdapter from 'axios-mock-adapter';
import { createInstance } from 'i18next';
import { I18nextProvider } from 'react-i18next';
import StaffAddScreen from '../../screens/hr/staff/StaffAddScreen';
import UserManagementScreen from '../../screens/management/UserManagementScreen';
import UserCreateScreen from '../../screens/platform/user/UserCreateScreen';
import { createApiMock } from '../utils/mockApiClient';
import zhHR from '../../i18n/locales/zh-CN/hr.json';
import enHR from '../../i18n/locales/en-US/hr.json';

jest.mock('../../store/authStore', () => ({ useAuthStore: () => ({ user: null }) }));
jest.mock('../../utils/permissionHelper', () => ({
  canManageUsers: () => true,
  getFactoryId: () => 'F-TEST',
  getPermissionDebugInfo: () => ({}),
}));
jest.mock('../../services/api/platformApiClient', () => ({
  platformAPI: { getFactories: async () => ({
    success: true,
    data: [{ id: 'F-QA', factoryName: 'QA Factory' }, { id: 'F-OTHER', factoryName: 'Other Factory' }],
  }) },
}));
jest.mock('../../services/api/departmentApiClient', () => ({
  departmentApiClient: { getDepartments: async () => ({ success: true, data: { content: [] } }) },
}));
jest.mock('expo-linear-gradient', () => ({ LinearGradient: require('react-native').View }));
jest.mock('@expo/vector-icons', () => ({ MaterialCommunityIcons: require('react-native').View }));

const managedUsersUrl = '/api/mobile/F-TEST/users';
const defaultUsersUrl = '/api/mobile/CRETAS_2024_001/users';
const password = 'Example!Pass9';
const blankPassword = '      ';
let mock: MockAdapter;
const i18n = createInstance();

beforeAll(async () => {
  await i18n.init({
    lng: 'zh-CN',
    ns: ['hr', 'management', 'platform'],
    resources: { 'zh-CN': { hr: zhHR }, 'en-US': { hr: enHR } },
  });
});

beforeEach(() => {
  jest.clearAllMocks();
  mock = createApiMock();
  mock.onGet(managedUsersUrl).reply(200, { data: { content: [] } });
  mock.onPost().reply(200, { data: { id: 12 } });
});

afterEach(() => mock.restore());

function renderScreen(screen: React.ReactElement) {
  return render(<I18nextProvider i18n={i18n}>{screen}</I18nextProvider>);
}

async function expectCreateRequest(url: string, fields: Record<string, unknown>) {
  await waitFor(() => expect(mock.history.post).toHaveLength(1));
  const request = mock.history.post[0];
  expect(request?.url).toBe(url);
  const payload: unknown = JSON.parse(request?.data ?? 'null');
  expect(payload).toEqual(expect.objectContaining(fields));
  expect(payload).not.toHaveProperty('realName');
  expect(payload).not.toHaveProperty('role');
  return payload;
}

it('requests an enabled account from the factory user management screen', async () => {
  const screen = renderScreen(<UserManagementScreen />);
  await waitFor(() => expect(screen.UNSAFE_getByType(FAB)).toBeTruthy());
  fireEvent.press(screen.UNSAFE_getByType(FAB));
  fireEvent.changeText(screen.getByPlaceholderText('userManagement.form.usernamePlaceholder'), 'factory_user');
  const passwordInput = screen.getByPlaceholderText('userManagement.form.passwordPlaceholder');
  fireEvent.changeText(passwordInput, blankPassword);
  fireEvent.changeText(screen.getByPlaceholderText('userManagement.form.realNamePlaceholder'), 'Factory User');
  fireEvent.press(screen.getByText('common.create'));
  expect(Alert.alert).toHaveBeenCalledWith('common.error', 'userManagement.messages.passwordRequired');
  expect(mock.history.post).toHaveLength(0);

  fireEvent.changeText(passwordInput, password);
  fireEvent.press(screen.getByText('common.create'));

  await expectCreateRequest(managedUsersUrl, {
    username: 'factory_user', fullName: 'Factory User', roleCode: 'operator', isActive: true,
  });
});

it('requests an enabled account from the platform user creation screen', async () => {
  const screen = renderScreen(<UserCreateScreen />);
  fireEvent.changeText(await screen.findByPlaceholderText('用户名 *'), 'platform_user');
  const passwordInput = screen.getByPlaceholderText('密码 *');
  const confirmInput = screen.getByPlaceholderText('确认密码 *');
  fireEvent.changeText(passwordInput, blankPassword);
  fireEvent.changeText(confirmInput, blankPassword);
  fireEvent.changeText(screen.getByPlaceholderText('真实姓名 *'), 'Platform User');
  fireEvent.press(screen.getByText('请选择用户角色'));
  fireEvent.press(screen.getByText('操作员'));
  const confirmRole = screen.UNSAFE_getAllByType(Button).find(button =>
    Array.isArray(button.props.children) && button.props.children.includes(1));
  if (!confirmRole) throw new Error('Missing role confirmation button');
  fireEvent.press(confirmRole);
  const [, submit] = screen.getAllByText('创建用户');
  if (!submit) throw new Error('Missing platform user creation button');
  fireEvent.press(submit);
  expect(Alert.alert).toHaveBeenCalledWith('表单错误', '请检查并修正表单中的错误');
  expect(mock.history.post).toHaveLength(0);

  fireEvent.changeText(passwordInput, password);
  fireEvent.changeText(confirmInput, password);
  fireEvent.press(submit);

  expect(mock.history.post).toHaveLength(0);

  fireEvent.press(screen.getAllByText('选择工厂')[0]!);
  fireEvent.press(await screen.findByText('Other Factory'));
  fireEvent.press(screen.getByText('QA Factory'));
  const confirmFactory = screen.UNSAFE_getAllByType(Button).find(button =>
    Array.isArray(button.props.children) && button.props.children.includes(1));
  if (!confirmFactory) throw new Error('Missing factory confirmation button');
  fireEvent.press(confirmFactory);
  fireEvent.press(submit);

  await expectCreateRequest('/api/mobile/F-QA/users', {
    username: 'platform_user', fullName: 'Platform User', roleCode: 'operator', isActive: true,
  });
});

it.each([
  ['zh-CN', '员工已添加。账号尚未启用，请到账号管理启用后再登录。'],
  ['en-US', 'Employee added. The account is inactive. Enable it in Account Management before signing in.'],
])('keeps the HR account inactive and shows the next step in %s', async (language, message) => {
  await i18n.changeLanguage(language);
  const t = i18n.getFixedT(language, 'hr');
  const screen = renderScreen(<StaffAddScreen />);
  fireEvent.changeText(screen.getByPlaceholderText(t('staff.add.fields.username')), 'hr_user');
  fireEvent.changeText(screen.getByPlaceholderText(t('staff.add.fields.fullName')), 'HR User');
  fireEvent.changeText(screen.getByPlaceholderText(t('staff.add.fields.phone')), '13800000000');
  fireEvent.press(screen.getByText(t('staff.add.submit')));
  expect(screen.getByText(t('staff.add.validation.passwordRequired'))).toBeTruthy();
  expect(mock.history.post).toHaveLength(0);

  const passwordInput = screen.getByPlaceholderText(t('staff.add.fields.password'));
  expect(passwordInput.props.secureTextEntry).toBe(true);
  fireEvent.changeText(passwordInput, ` ${password}`);
  fireEvent.press(screen.getByText(t('staff.add.submit')));
  expect(screen.getByText(t('staff.add.validation.passwordOuterWhitespace'))).toBeTruthy();
  expect(mock.history.post).toHaveLength(0);

  fireEvent.changeText(passwordInput, password);
  fireEvent.press(screen.getByText(t('staff.add.submit')));

  const payload = await expectCreateRequest(defaultUsersUrl, {
    username: 'hr_user', fullName: 'HR User', roleCode: 'operator', password,
  });
  expect(payload).not.toHaveProperty('isActive');
  await waitFor(() => expect(Alert.alert).toHaveBeenCalledWith(t('messages.success'), message, expect.any(Array)));
});
