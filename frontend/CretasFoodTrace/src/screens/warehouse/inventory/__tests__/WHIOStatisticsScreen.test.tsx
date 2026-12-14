import React from 'react';
import { render } from '@testing-library/react-native';
import { createInstance } from 'i18next';
import { I18nextProvider } from 'react-i18next';
import warehouse from '../../../../i18n/locales/zh-CN/warehouse.json';
import { inventoryLedgerApiClient } from '../../../../services/api/inventoryLedgerApiClient';
import { WHIOStatisticsScreen } from '../WHIOStatisticsScreen';

jest.mock('../../../../services/api/inventoryLedgerApiClient', () => ({
  inventoryLedgerApiClient: { getLedger: jest.fn() },
}));
jest.mock('../../../../components/ui/AppDialog', () => ({ appAlert: jest.fn() }));

const known = {
  materialTypeId: 'B', materialName: '正常物料', materialCode: 'B', unit: 'kg',
  openingQty: 10, inboundQty: 19, outboundProductionQty: 3, outboundSalesQty: 4,
  closingQty: 24, adjustQty: 2, transferInQty: 0, transferOutQty: 0,
  openingAmount: null, inboundAmount: null, outboundAmount: null, adjustAmount: null,
  closingAmount: null, movingAvgUnitPrice: null, amountUnknown: true,
};
const unknown = {
  ...known, materialTypeId: 'A', materialName: '异常物料', materialCode: 'A',
  quantityUnknown: true, unknownReason: 'INVALID_SETTLEMENT_REVERSAL',
  openingQty: null, inboundQty: null, outboundProductionQty: null, outboundSalesQty: null,
  closingQty: null, adjustQty: null, transferInQty: null, transferOutQty: null,
};

async function showLedger(lines: Array<typeof known | typeof unknown>) {
  const i18n = createInstance();
  await i18n.init({ lng: 'zh-CN', resources: { 'zh-CN': { warehouse } } });
  jest.mocked(inventoryLedgerApiClient.getLedger).mockResolvedValueOnce({
    factoryId: 'F006', startDate: '2026-03-01', endDate: '2026-03-31', lines,
  });
  const screen = render(<I18nextProvider i18n={i18n}><WHIOStatisticsScreen /></I18nextProvider>);
  await screen.findByText('正常物料');
  return screen;
}

it('marks all six totals and the affected material unknown without hiding known lines', async () => {
  const screen = await showLedger([unknown, known]);
  expect(screen.queryByText('19 kg')).toBeNull();
  expect(screen.getByText('有 1 种物料数量未知，无法计算汇总。')).toBeTruthy();
  expect(screen.getAllByText('—')).toHaveLength(10);
  expect(screen.getByText('净: —')).toBeTruthy();
  expect(screen.getByText(/请核对结算撤回记录/)).toBeTruthy();
  expect(screen.getByText('净: +12 kg')).toBeTruthy();
  expect(screen.queryByText(/净: \+0/)).toBeNull();
});

it('keeps exact quantity totals when only valuation is unknown', async () => {
  const screen = await showLedger([known]);
  for (const value of ['19 kg', '7 kg', '24 kg', '3 kg', '4 kg', '+2 kg']) {
    expect(screen.getAllByText(value).length).toBeGreaterThan(0);
  }
  expect(screen.queryByText(/无法计算汇总/)).toBeNull();
});
