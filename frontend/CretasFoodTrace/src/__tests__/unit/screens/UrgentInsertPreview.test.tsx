import React from 'react';
import { Alert } from 'react-native';
import { act, fireEvent, render, screen, waitFor } from '@testing-library/react-native';
import { createInstance } from 'i18next';
import { I18nextProvider } from 'react-i18next';
import UrgentInsertScreen from '../../../screens/dispatcher/plan/UrgentInsertScreen';
import { resources } from '../../../i18n/resources';
import { schedulingApiClient } from '../../../services/api/schedulingApiClient';
import { productTypeApiClient } from '../../../services/api/productTypeApiClient';

jest.mock('../../../services/api/schedulingApiClient', () => ({ schedulingApiClient: {
  getAvailableSlots: jest.fn(), createInsertPreview: jest.fn(), confirmUrgentInsert: jest.fn(), forceUrgentInsert: jest.fn(),
} }));
jest.mock('../../../services/api/productTypeApiClient', () => ({ productTypeApiClient: { getProductTypes: jest.fn() } }));
jest.mock('expo-linear-gradient', () => ({ LinearGradient: require('react-native').View }));

const slots = [{ id: 'SLOT', productionLineId: 'LINE', productionLineName: 'actual line',
  startTime: '2027-01-05T09:00:00', endTime: '2027-01-05T11:00:00',
  availableCapacity: 0, recommendScore: 80, impactLevel: 'none' as const,
  requiredWorkers: 0, availableWorkers: 0, switchCostMinutes: 0 }];
const preview = { slotId: 'SLOT', previewId: 'immutable-preview', quantityUnit: 'PIECE' as const,
  plannedUnit: '个', previewQuantity: 17, affectedPlanCount: 0, impactLevel: 'none' as const, impactScore: 0,
  chainImpact: { directConflicts: 0, cascadeDelays: 0, maxDelayMinutes: 0 }, affectedPlans: [],
  resourceImpact: {}, recommendation: '', requiresApproval: false,
  isFeasible: true, resourcesVerified: true, feasibilityStatus: 'FEASIBLE' as const };
const unitWarning = '该产品没设计量单位，产能会显示未验证。请先在产品类型里补上单位。';
const confirmWarning = '确认';

async function renderUrgentInsert(lng = 'zh-CN') {
  const i18n = createInstance();
  await i18n.init({ lng, resources, fallbackLng: false, interpolation: { escapeValue: false } });
  return render(<I18nextProvider i18n={i18n}><UrgentInsertScreen /></I18nextProvider>);
}

async function selectAndLoadSlots() {
  await renderUrgentInsert();
  await waitFor(() => expect(productTypeApiClient.getProductTypes).toHaveBeenCalled());
  fireEvent.press(screen.getByText('请选择产品类型'));
  await waitFor(() => expect(screen.getByText('count product')).toBeTruthy());
  fireEvent.press(screen.getByText('count product'));
  fireEvent.changeText(screen.getByPlaceholderText('请输入数量'), '17');
  fireEvent.changeText(screen.getByPlaceholderText('例：2025-12-29 18:00'), '2027-01-05 18:00');
  fireEvent.changeText(screen.getByPlaceholderText(/请说明紧急插单的原因/), 'test request');
  fireEvent.press(screen.getByText('AI 分析可用时段'));
  await waitFor(() => expect(screen.getByText('actual line')).toBeTruthy());
}

describe('urgent insert immutable preview UI', () => {
  beforeEach(() => {
    jest.clearAllMocks();
    jest.spyOn(Alert, 'alert').mockImplementation(() => {});
    jest.mocked(productTypeApiClient.getProductTypes).mockResolvedValue({
      data: [{ id: 'PRODUCT', name: 'count product', unit: '个', factoryId: 'F006', productCode: 'COUNT',
        isActive: true, createdAt: '2027-01-01T00:00:00' }],
    });
    jest.mocked(schedulingApiClient.getAvailableSlots).mockResolvedValue({ success: true, message: 'ok', data: slots });
    jest.mocked(schedulingApiClient.createInsertPreview).mockResolvedValue({ success: true, message: 'ok', data: preview });
    jest.mocked(schedulingApiClient.confirmUrgentInsert).mockRejectedValue(new Error('test terminal response'));
    jest.mocked(schedulingApiClient.forceUrgentInsert).mockRejectedValue(new Error('test terminal response'));
  });

  afterEach(() => jest.restoreAllMocks());

  it.each(['个', '盒'])('uses the server capacity decision and displays the product unit %s', async unit => {
    jest.mocked(productTypeApiClient.getProductTypes).mockResolvedValue({
      data: [{ id: 'PRODUCT', name: 'count product', unit, factoryId: 'F006', productCode: 'COUNT',
        isActive: true, createdAt: '2027-01-01T00:00:00' }],
    });
    jest.mocked(schedulingApiClient.createInsertPreview).mockResolvedValue({
      success: true, message: 'ok', data: { ...preview, plannedUnit: unit },
    });
    await selectAndLoadSlots();
    expect(screen.getByText(`数量 (${unit})`, { exact: false })).toBeTruthy();
    expect(screen.queryByText(unitWarning)).toBeNull();
    expect(jest.mocked(schedulingApiClient.getAvailableSlots).mock.calls[0]?.[2])
      .not.toHaveProperty('quantityUnit');
    fireEvent.press(screen.getByText('actual line'));
    await waitFor(() => expect(screen.getByText('资源已核对，可行')).toBeTruthy());
    expect(jest.mocked(schedulingApiClient.createInsertPreview).mock.calls[0]?.[1])
      .not.toHaveProperty('quantityUnit');
    fireEvent.press(screen.getByText('确认插单'));
    fireEvent.press(screen.getByText('确认'));
    await waitFor(() => expect(schedulingApiClient.confirmUrgentInsert).toHaveBeenCalledWith(expect.objectContaining({
      previewId: 'immutable-preview', slotId: 'SLOT', productTypeId: 'PRODUCT', plannedQuantity: 17,
      quantityUnit: 'PIECE', requestedDeadline: '2027-01-05T18:00',
    })));
  });

  it('shows the localized unit hint after choosing a product without a unit', async () => {
    jest.mocked(productTypeApiClient.getProductTypes).mockResolvedValue({
      data: [{ id: 'PRODUCT', name: 'count product', unit: '', factoryId: 'F006', productCode: 'COUNT',
        isActive: true, createdAt: '2027-01-01T00:00:00' }],
    });
    await renderUrgentInsert();
    expect(screen.queryByText(unitWarning)).toBeNull();
    fireEvent.press(screen.getByText('请选择产品类型'));
    fireEvent.press(await screen.findByText('count product'));
    expect(screen.getByText(unitWarning)).toBeTruthy();
  });

  it('clears a loaded preview when the quantity changes', async () => {
    await selectAndLoadSlots();
    fireEvent.press(screen.getByText('actual line'));
    await waitFor(() => expect(screen.getByText('资源已核对，可行')).toBeTruthy());
    fireEvent.changeText(screen.getByPlaceholderText('请输入数量'), '18');
    expect(screen.queryByText('确认插单')).toBeNull();
    expect(schedulingApiClient.confirmUrgentInsert).not.toHaveBeenCalled();
  });

  it.each(['high', 'critical', 'low'] as const)('uses preview %s/approval authority even when the generic slot had no impact', async impactLevel => {
    jest.mocked(schedulingApiClient.createInsertPreview).mockResolvedValue({
      success: true, message: 'ok', data: { ...preview, impactLevel, requiresApproval: true },
    });
    await selectAndLoadSlots();
    fireEvent.press(screen.getByText('actual line'));
    await waitFor(() => expect(screen.getByText('资源已核对，可行')).toBeTruthy());
    fireEvent.press(screen.getByText('确认插单'));
    const buttons = jest.mocked(Alert.alert).mock.calls.at(-1)?.[2];
    act(() => { buttons?.find(button => button.text === confirmWarning)?.onPress?.(); });
    fireEvent.press(screen.getByText('确认'));
    await waitFor(() => expect(schedulingApiClient.forceUrgentInsert).toHaveBeenCalledWith(expect.objectContaining({
      previewId: 'immutable-preview', forceInsert: true,
    })));
    expect(schedulingApiClient.confirmUrgentInsert).not.toHaveBeenCalled();
  });

  it('ignores an in-flight preview response for the previous form values', async () => {
    let finish: ((value: Awaited<ReturnType<typeof schedulingApiClient.createInsertPreview>>) => void) | undefined;
    jest.mocked(schedulingApiClient.createInsertPreview).mockImplementationOnce(() => new Promise(resolve => { finish = resolve; }));
    await selectAndLoadSlots();
    fireEvent.press(screen.getByText('actual line'));
    fireEvent.changeText(screen.getByPlaceholderText('请输入数量'), '18');
    await act(async () => { finish?.({ success: true, message: 'ok', data: preview }); });
    expect(screen.queryByText('资源已核对，可行')).toBeNull();
    expect(screen.queryByText('确认插单')).toBeNull();
    expect(schedulingApiClient.confirmUrgentInsert).not.toHaveBeenCalled();
  });

  it('renders the Italian form and analyzes slots without changing the product name', async () => {
    await renderUrgentInsert('it-IT');
    fireEvent.press(screen.getByText('Seleziona il tipo di prodotto', { exact: true }));
    fireEvent.press(await screen.findByText('count product'));
    fireEvent.changeText(screen.getByPlaceholderText('Inserisci la quantità'), '17');
    fireEvent.changeText(screen.getByPlaceholderText('Esempio: 2025-12-29 18:00'), '2027-01-05 18:00');
    fireEvent.press(screen.getByText('Analizza le fasce disponibili con AI'));
    await screen.findByText('actual line');
    expect(screen.getByText('count product')).toBeOnTheScreen();
    expect(screen.getByText('Quantità (个)', { exact: false })).toBeOnTheScreen();
    expect(screen.queryAllByText(/(?!个)\p{Script=Han}/u)).toHaveLength(0);
  });
});
