/** 后端按价格权限去掉金额: 说明权限, 人数和占比照常, 平均客单价不显示成 ¥0; 真实的 0 仍显示。 */
import React from 'react';
import { Text, View } from 'react-native';
import { act, render } from '@testing-library/react-native';
import { CustomerRFMScreen } from '../../../screens/smartbi/CustomerRFMScreen';
import zhCommon from '../../../i18n/locales/zh-CN/common.json';
import enCommon from '../../../i18n/locales/en-US/common.json';

const mockGetRFM = jest.fn();
jest.mock('../../../services/api/smartbi', () => ({ smartBIApiClient: { getRFMAnalysis: () => mockGetRFM() } }));
const mockAuth = { getFactoryId: () => 'F006' };
jest.mock('../../../store/authStore', () => ({ useAuthStore: () => mockAuth }));
jest.mock('@react-navigation/native', () => {
  const ReactLib = require('react') as typeof import('react');
  return {
    useNavigation: () => ({ goBack: jest.fn() }),
    useFocusEffect: (callback: () => void) => { ReactLib.useEffect(() => callback(), [callback]); },
  };
});
let mockLocale: Record<string, unknown> = {};
jest.mock('react-i18next', () => {
  const t = (key: string, options?: { ns?: string }) =>
    (options?.ns === 'common' && typeof mockLocale[key] === 'string' ? mockLocale[key] as string : key);
  return { useTranslation: () => ({ t }) };
});
jest.mock('react-native-safe-area-context', () => ({ SafeAreaView: ({ children }: { children?: React.ReactNode }) => <View>{children}</View> }));
jest.mock('@expo/vector-icons', () => ({ MaterialCommunityIcons: () => null }));
jest.mock('react-native-paper', () => {
  const Native = require('react-native') as typeof import('react-native');
  const Box = ({ children }: { children?: React.ReactNode }) => <Native.View>{children}</Native.View>;
  return { Text: Native.Text, Card: Object.assign(Box, { Content: Box }), Surface: Box, ActivityIndicator: Box, Divider: () => null };
});

const segment = { name: '高价值客户', nameEn: 'Champions', count: 4, percentage: 40, avgRecency: 12, avgFrequency: 3, avgMonetary: null as number | null, suggestion: '维护关系' };

async function show(data: unknown) {
  mockGetRFM.mockResolvedValue({ success: true, data });
  const screen = render(<CustomerRFMScreen />);
  await act(async () => { await Promise.resolve(); await Promise.resolve(); });
  return screen;
}

const textOf = (screen: ReturnType<typeof render>) => screen.UNSAFE_root.findAllByType(Text)
  .map((node: { props: { children?: unknown } }) => [node.props.children].flat(5).filter((child) => typeof child === 'string' || typeof child === 'number').join(''))
  .join(' | ');

beforeEach(() => { mockGetRFM.mockReset(); mockLocale = zhCommon as Record<string, unknown>; });

describe('CustomerRFMScreen amountsHidden', () => {
  it.each([[zhCommon, '当前权限下不显示金额'], [enCommon, 'Amounts are not shown with your current permissions']])(
    'explains the permission and keeps names, counts and shares', async (locale, note) => {
      mockLocale = locale as Record<string, unknown>;
      const screen = await show({ amountsHidden: true, segments: [segment] });
      expect(screen.getByText(note)).toBeTruthy();
      const body = textOf(screen);
      expect(body).toContain('高价值客户');
      expect(body).toContain('40%');
      expect(body).not.toContain('¥');
      expect(body).not.toContain('rfm.avg_customer_value');
      expect(body).not.toContain('rfm.not_available_message');
    });

  it('without any segment it still only names the permission', async () => {
    const screen = await show({ amountsHidden: true });
    expect(screen.getByText('当前权限下不显示金额')).toBeTruthy();
    expect(textOf(screen)).not.toContain('rfm.not_available_message');
  });

  it('control: a real zero is shown, an unknown is a dash, and nothing is said about permissions', async () => {
    const zero = await show({ segments: [{ ...segment, avgMonetary: 0 }] });
    expect(textOf(zero)).toContain('¥0');
    expect(zero.queryByTestId('rfm-amounts-hidden')).toBeNull();
    zero.unmount();
    const unknown = await show({ segments: [segment] });
    expect(textOf(unknown)).not.toContain('¥');
    expect(textOf(unknown)).toContain('rfm.avg_customer_value');
  });
});
