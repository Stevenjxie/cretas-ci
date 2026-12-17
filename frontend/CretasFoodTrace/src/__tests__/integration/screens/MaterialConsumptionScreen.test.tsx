import React from 'react';
import { fireEvent, render, waitFor } from '@testing-library/react-native';
import { MaterialConsumptionScreen } from '../../../screens/workshop-supervisor/batches/MaterialConsumptionScreen';
import { processingApiClient } from '../../../services/api/processingApiClient';
import { createApiMock, resetApiMock } from '../../utils/mockApiClient';

jest.mock('uuid', () => ({ v4: () => `test-${++mockUuidCounter}` }));
let mockUuidCounter = 0;

jest.mock('@react-navigation/native', () => ({
  useNavigation: () => ({}),
  useRoute: () => ({ params: { batchId: 42 } }),
}));
jest.mock('react-i18next', () => ({ useTranslation: () => ({ t: (key: string) => key }) }));
jest.mock('../../../components/ui/AppDialog', () => ({ appAlert: jest.fn() }));
jest.mock('../../../services/api/materialConsumptionApiClient', () => ({
  materialConsumptionApiClient: {
    getIssueRecipe: async () => ({ success: true, data: { items: [
      { materialTypeId: 'bag', materialName: 'Bag', standardQuantity: 1, unit: 'pc' },
    ] } }),
    getConsumptionsByBatch: async () => ({ success: true, data: [] }),
    getBatchConsumptionSummary: async () => ({ success: false }),
  },
}));
jest.mock('../../../services/api/materialBatchApiClient', () => ({
  materialBatchApiClient: {
    getFefoBatches: async () => ({ success: true, data: ['A', 'B'].map(id => ({
      id, batchNumber: 'Lot ' + id, materialTypeId: 'bag', status: 'AVAILABLE',
      currentQuantity: 10, quantityUnit: 'pc',
    })) }),
  },
}));

it('submits the changed lot through processingApiClient as a one-element JSON array', async () => {
  const http = createApiMock();
  const path = '/api/mobile/CRETAS_2024_001/processing/batches/42';
  http.onGet(path).reply(200, { success: true, data: {
    productTypeId: 'product', selectedBomRecipeIdsByProduct: { product: 'recipe' }, plannedQuantity: 5,
  } });
  http.onPost(path + '/material-consumption').reply(200, { success: true });
  const record = jest.spyOn(processingApiClient, 'recordMaterialConsumption');
  try {
    const view = render(<MaterialConsumptionScreen />);
    fireEvent.press(await view.findByText('Bag (pc)'));
    fireEvent.press(await view.findByText('materialIssue.change'));
    fireEvent.press(view.getByText('Lot B'));
    fireEvent.changeText(view.getByPlaceholderText('materialIssue.quantity'), '3');
    fireEvent.press(view.getByText('materialIssue.confirm'));
    await waitFor(() => expect(http.history.post).toHaveLength(1));
    const item = { materialBatchId: 'B', quantity: 3 };
    expect(record).toHaveBeenCalledTimes(1);
    expect(record).toHaveBeenCalledWith('42', item, undefined, expect.any(String));
    expect(http.history.post[0]!.url).toBe(path + '/material-consumption');
    expect(JSON.parse(http.history.post[0]!.data)).toStrictEqual([item]);
  } finally {
    record.mockRestore();
    resetApiMock(http);
  }
});

it('reuses the key after a timeout and replaces it after an edit and success', async () => {
  const http = createApiMock();
  const path = '/api/mobile/CRETAS_2024_001/processing/batches/42';
  http.onGet(path).reply(200, { success: true, data: {
    productTypeId: 'product', selectedBomRecipeIdsByProduct: { product: 'recipe' }, plannedQuantity: 5,
  } });
  http.onPost(path + '/material-consumption').timeoutOnce();
  http.onPost(path + '/material-consumption').timeoutOnce();
  http.onPost(path + '/material-consumption').reply(200, { success: true });
  const record = jest.spyOn(processingApiClient, 'recordMaterialConsumption');
  try {
    const view = render(<MaterialConsumptionScreen />);
    fireEvent.press(await view.findByText('Bag (pc)'));
    const quantity = await view.findByPlaceholderText('materialIssue.quantity');
    fireEvent.changeText(quantity, '3');
    fireEvent.press(view.getByText('materialIssue.confirm'));
    fireEvent.press(await view.findByText('common.retry'));
    await waitFor(() => expect(http.history.post).toHaveLength(2));
    await view.findByText('materialIssue.failed');
    expect(record.mock.calls[1]?.[3]).toBe(record.mock.calls[0]?.[3]);
    fireEvent.changeText(quantity, '4');
    fireEvent.press(view.getByText('common.retry'));
    await waitFor(() => expect(http.history.post).toHaveLength(3));
    expect(record.mock.calls[2]?.[3]).not.toBe(record.mock.calls[1]?.[3]);
    fireEvent.press(await view.findByText('Bag (pc)'));
    fireEvent.changeText(await view.findByPlaceholderText('materialIssue.quantity'), '2');
    fireEvent.press(view.getByText('materialIssue.confirm'));
    await waitFor(() => expect(http.history.post).toHaveLength(4));
    expect(record.mock.calls[3]?.[3]).not.toBe(record.mock.calls[2]?.[3]);
    expect(http.history.post[0]?.headers?.['Idempotency-Key']).toBe(record.mock.calls[0]?.[3]);
  } finally {
    record.mockRestore();
    resetApiMock(http);
  }
});
