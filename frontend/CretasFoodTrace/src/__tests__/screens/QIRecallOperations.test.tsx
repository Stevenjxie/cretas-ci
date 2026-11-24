import React from 'react';
import { act, fireEvent, render, screen } from '@testing-library/react-native';
import QIRecallCreateScreen from '../../screens/quality-inspector/QIRecallCreateScreen';
import QIRecallDetailScreen from '../../screens/quality-inspector/QIRecallDetailScreen';
import i18n from '../../i18n';
import { appAlert } from '../../components/ui/AppDialog';
import { qualityRecallAPI, type FactoryRecallDetail } from '../../services/api/qualityRecallApiClient';

jest.mock('@react-navigation/native', () => ({
  useNavigation: () => ({ replace: jest.fn(), goBack: jest.fn() }),
  useRoute: () => ({ params: { recallId: 'event-7' } }),
  useFocusEffect: (effect: React.EffectCallback) => require('react').useEffect(effect, [effect]),
}));
jest.mock('@expo/vector-icons', () => ({ Ionicons: () => null }));
jest.mock('../../store/authStore', () => ({ useAuthStore: () => null }));
jest.mock('../../utils/factoryIdHelper', () => ({ getFactoryId: () => 'QA-RECALL' }));
jest.mock('../../utils/qualityClosurePermissions', () => ({ canWriteQualityClosure: () => true }));
jest.mock('../../components/ui/AppDialog', () => ({ appAlert: jest.fn(), appPrompt: jest.fn() }));
jest.mock('../../services/api/qualityRecallApiClient', () => ({
  ...jest.requireActual('../../services/api/qualityRecallApiClient'),
  qualityRecallAPI: { listBatchOptions: jest.fn(), preview: jest.fn(), create: jest.fn(), get: jest.fn() },
}));

const event: FactoryRecallDetail = {
  id: 'event-7', batchId: 7, eventCode: 'RC-7', batchNumber: 'PB-7', productName: '演练成品',
  reason: '产品问题', status: 'FROZEN', canClose: true, blockers: [], unit: 'kg', remainingInventory: 5,
  traceWarning: '发现其他出货凭据，追溯范围待核对',
  shipments: [{
    shipmentId: 'shipment-7', shipmentNumber: 'DLV-7', customerName: '演练客户', quantity: 2,
    unit: 'kg', returnedQuantity: 0, pendingReturnQuantity: 0, remainingReturnQuantity: 2,
    acknowledged: false, returnOrders: [],
  }],
};

beforeEach(() => jest.clearAllMocks());

it.each([null, '该批次没有可量化的已发货记录'])('uses the real create blocker (%s) rather than the trace warning', async reason => {
  jest.mocked(qualityRecallAPI.listBatchOptions).mockResolvedValue([{ id: 7, batchNumber: 'PB-7', productName: '演练成品' }]);
  jest.mocked(qualityRecallAPI.preview).mockResolvedValue({ ...event, operationBlockedReason: reason });
  render(<QIRecallCreateScreen />);

  fireEvent.press(await screen.findByTestId('qi-recall-batch-7'));
  fireEvent.press(await screen.findByTestId('qi-recall-reason-产品质量异常'));
  expect(screen.getByText(event.traceWarning!)).toBeOnTheScreen();
  const submit = screen.getByTestId('qi-recall-submit');
  // The repo's Paper double forwards the disabled prop without synthesizing accessibilityState.
  expect(submit.props.disabled).toBe(!!reason);
  fireEvent.press(submit);
  expect(appAlert).toHaveBeenCalledTimes(reason ? 0 : 1);
});

it.each([true, false])('keeps customer and return actions available independently of canClose=%s', async canClose => {
  jest.mocked(qualityRecallAPI.get).mockResolvedValue({
    ...event, canClose, operationBlockedReason: canClose ? null : '尚未收回货物',
  });
  render(<QIRecallDetailScreen />);

  expect(await screen.findByText(event.traceWarning!)).toBeOnTheScreen();
  expect(screen.getByTestId('qi-recall-ack-shipment-7').props.disabled).toBe(false);
  expect(screen.getByTestId('qi-recall-return-open-shipment-7').props.disabled).toBe(false);
  expect(screen.getByTestId('qi-recall-close').props.disabled).toBe(!canClose);
});

it('confirms the selected finished lots and counts one document shared by two batches once', async () => {
  const preview = {
    ...event,
    scopeIncomplete: true,
    scopedBatches: [{ id: 'a', batchNumber: 'FG-A', unit: 'kg' }, { id: 'b', batchNumber: 'FG-B', unit: 'kg' }],
    shipments: [event.shipments[0]!, { ...event.shipments[0]!, finishedBatchNumber: 'FG-B' }],
  };
  jest.mocked(qualityRecallAPI.listBatchOptions).mockResolvedValue([{ id: 7, batchNumber: 'PB-7', productName: '演练成品' }]);
  jest.mocked(qualityRecallAPI.preview).mockResolvedValue(preview);
  render(<QIRecallCreateScreen />);

  fireEvent.press(await screen.findByTestId('qi-recall-batch-7'));
  fireEvent.press(await screen.findByTestId('qi-recall-reason-产品质量异常'));
  expect(screen.getByTestId('qi-recall-scope-incomplete')).toBeOnTheScreen();
  fireEvent.press(screen.getByTestId('qi-recall-submit'));
  expect(appAlert).toHaveBeenCalledWith(expect.any(String), expect.stringContaining('FG-A、FG-B'), expect.any(Array));
  expect(appAlert).toHaveBeenCalledWith(expect.any(String), expect.stringContaining('已关联 1 张出货单'), expect.any(Array));
});

it('renders the recall preview, reasons and confirmation in Italian', async () => {
  try {
    await i18n.changeLanguage('it-IT');
    jest.mocked(qualityRecallAPI.listBatchOptions).mockResolvedValue([{ id: 7, batchNumber: 'PB-7', productName: 'QA lot' }]);
    jest.mocked(qualityRecallAPI.preview).mockResolvedValue({
      ...event, productName: 'QA lot', traceWarning: undefined,
      trace: {
        status: 'MATCHED', reason: null, remainingInventory: 5, unit: 'kg',
        finishedBatches: [{
          id: 'finished-7', batchNumber: 'FG-7', productName: 'QA lot', basis: 'LINEAGE',
          reason: null, remainingInventory: 5, unit: 'kg',
          shipments: [{ ...event.shipments[0]!, customerName: 'QA customer', status: 'RETURNED' }],
        }],
      },
    });
    render(<QIRecallCreateScreen />);

    fireEvent.press(await screen.findByTestId('qi-recall-batch-7'));
    expect(await screen.findByText('Avvia richiamo e isola i prodotti rimanenti')).toBeOnTheScreen();
    const reason = screen.getByTestId('qi-recall-reason-产品质量异常');
    expect(screen.getByText('Problema di qualità del prodotto')).toBeOnTheScreen();
    expect(screen.getByText(/DLV-7.*Reso/)).toBeOnTheScreen();
    expect(screen.queryByText(/\p{Script=Han}/u)).toBeNull();
    fireEvent.press(reason);
    fireEvent.changeText(screen.getByTestId('qi-recall-reason-text'), 'Nota QA');
    fireEvent.press(screen.getByTestId('qi-recall-submit'));
    expect(appAlert).toHaveBeenCalledWith(
      'Conferma richiamo — PB-7',
      expect.stringContaining('Problema di qualità del prodotto'),
      expect.any(Array),
    );
    const [, message, buttons] = jest.mocked(appAlert).mock.calls[0]!;
    expect(message).not.toMatch(/\p{Script=Han}/u);
    jest.mocked(qualityRecallAPI.create).mockResolvedValue(event);
    await act(async () => buttons?.[1]?.onPress?.());
    expect(qualityRecallAPI.create).toHaveBeenCalledWith(
      'QA-RECALL', { batchId: 7, reason: '产品质量异常：Nota QA' },
    );
  } finally {
    await i18n.changeLanguage('zh-CN');
  }
});
