/**
 * SEC-CREDIT-WRITE-AMOUNT-1202: 编辑供应商时, 被金额门隐藏的信用额度 (读回 null) 不提交。
 *
 * 后端 CounterpartyAmountWriteGate 把「与库内现值不同」的额度当成写, 无往来金额权限的账号写额度一律 403
 * 整单不存。原来的 `creditLimit || 0` 会把隐藏额度回传成 0, 无权账号改电话之类的也被 403。
 * 断言落在真正发出去的 updateSupplier 请求体上; 带一条「读得到额度时照原值回传」的阳性对照,
 * 否则「从不提交额度」也会让阴性那条全绿。⚠️ 与 Java 同批发布。
 */
import React from 'react';
import { render, fireEvent, waitFor } from '@testing-library/react-native';
import SupplierManagementScreen, {
  supplierEditForm,
} from '../../../screens/management/SupplierManagementScreen';
import { supplierApiClient } from '../../../services/api/supplierApiClient';
import { useAuthStore } from '../../../store/authStore';

jest.mock('react-i18next', () => ({
  useTranslation: () => ({ t: (key: string) => key }),
}));

jest.mock('../../../store/authStore', () => ({ useAuthStore: jest.fn() }));

jest.mock('@react-navigation/native', () => ({
  useNavigation: () => ({ navigate: jest.fn(), goBack: jest.fn() }),
}));

jest.mock('react-native-safe-area-context', () => {
  const { View } = require('react-native');
  return { SafeAreaView: ({ children, ...p }: any) => <View {...p}>{children}</View> };
});

jest.mock('../../../services/api/supplierApiClient', () => ({
  supplierApiClient: {
    getSuppliers: jest.fn(),
    searchSuppliers: jest.fn(),
    createSupplier: jest.fn(),
    updateSupplier: jest.fn(),
    deleteSupplier: jest.fn(),
    toggleSupplierStatus: jest.fn(),
  },
}));

jest.mock('../../../utils/errorHandler', () => ({
  handleError: jest.fn(),
  getErrorMsg: jest.fn(() => 'err'),
}));

const HIDDEN = {
  id: 's1',
  name: '李四水产',
  supplierCode: 'S001',
  phone: '13800000000',
  isActive: true,
  creditLimit: null,
  arApAmountNotice: '没有查看全厂往来余额的权限',
};
const SHOWN = { ...HIDDEN, id: 's2', supplierCode: 'S002', creditLimit: 500, arApAmountNotice: undefined };

beforeEach(() => {
  jest.clearAllMocks();
  (useAuthStore as unknown as jest.Mock).mockReturnValue({
    user: { userType: 'factory', factoryId: 'F1', factoryUser: { role: 'procurement_manager' }, roleCode: 'procurement_manager' },
  });
  (supplierApiClient.getSuppliers as jest.Mock).mockResolvedValue({ data: [HIDDEN, SHOWN] });
  (supplierApiClient.updateSupplier as jest.Mock).mockResolvedValue({ success: true });
});

async function saveAfterEditing(id: string) {
  const screen = render(<SupplierManagementScreen />);
  fireEvent.press(await waitFor(() => screen.getByTestId(`supplier-edit-btn-${id}`)));
  fireEvent.press(await waitFor(() => screen.getByTestId('supplier-save-btn')));
  await waitFor(() => expect(supplierApiClient.updateSupplier).toHaveBeenCalledTimes(1));
  const [sentId, body] = (supplierApiClient.updateSupplier as jest.Mock).mock.calls[0];
  return { sentId, body: body as Record<string, unknown> };
}

describe('SupplierManagementScreen 编辑保存 —— 隐藏的信用额度', () => {
  it('额度读回 null (被金额门隐藏) 时, 保存请求里没有 creditLimit 这个键', async () => {
    const { sentId, body } = await saveAfterEditing(HIDDEN.id);
    expect(sentId).toBe(HIDDEN.id);
    expect(body.name).toBe(HIDDEN.name);
    expect(Object.prototype.hasOwnProperty.call(body, 'creditLimit')).toBe(false);
  });

  it('阳性对照: 读得到额度时照原值回传 (与库内相同, 后端不算写)', async () => {
    const { sentId, body } = await saveAfterEditing(SHOWN.id);
    expect(sentId).toBe(SHOWN.id);
    expect(body.creditLimit).toBe(500);
  });

  it('表单初值函数: null / undefined 都不带 creditLimit, 0 照原样带', () => {
    expect('creditLimit' in supplierEditForm(HIDDEN as any)).toBe(false);
    expect('creditLimit' in supplierEditForm({ ...HIDDEN, creditLimit: undefined } as any)).toBe(false);
    expect(supplierEditForm({ ...HIDDEN, creditLimit: 0 } as any).creditLimit).toBe(0);
  });
});
