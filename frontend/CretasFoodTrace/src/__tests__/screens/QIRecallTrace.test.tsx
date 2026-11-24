import React from 'react';
import { render, screen } from '@testing-library/react-native';
import { createInstance } from 'i18next';
import { I18nextProvider } from 'react-i18next';
import { QIRecallTrace } from '../../screens/quality-inspector/QIRecallTrace';
import type { RecallBatchContext } from '../../services/api/qualityRecallApiClient';
import englishQuality from '../../i18n/locales/en-US/quality.json';
import chineseQuality from '../../i18n/locales/zh-CN/quality.json';

const chinese = createInstance();
beforeAll(async () => {
  await chinese.init({ lng: 'zh-CN', resources: { 'zh-CN': { quality: chineseQuality } } });
});

function renderChinese(context: RecallBatchContext) {
  return render(<I18nextProvider i18n={chinese}><QIRecallTrace context={context} /></I18nextProvider>);
}

const preview: RecallBatchContext = {
  batchId: 7,
  batchNumber: 'PB-007',
  productName: '召回成品',
  unit: 'kg',
  remainingInventory: 0,
  shipments: [],
};

describe('QI recall read evidence', () => {
  it('localizes the transfer warning and displays stock and customer shipments for the child lot', async () => {
    const i18n = createInstance();
    await i18n.init({ lng: 'en-US', resources: { 'en-US': { quality: englishQuality } } });
    render(
      <I18nextProvider i18n={i18n}>
        <QIRecallTrace context={{
          ...preview,
          traceWarning: 'server fallback',
          trace: {
            status: 'PARTIAL', reason: null, unit: null, remainingInventory: null,
            transfer: {
              linkedDocuments: 2, possibleDocuments: 1, shippedWithoutChild: 1, receivedWithoutChild: 0,
              unresolvedDocuments: 0, cancelledDocuments: 0, rejectedDocuments: 0, reversedDocuments: 1, traversalLimited: false,
            },
            finishedBatches: [{
              id: 'child', batchNumber: 'TRF-FG-007', productName: null, basis: 'TRANSFER_CHILD',
              transferNumber: 'MOVE-007', reason: null, remainingInventory: 4, unit: 'kg',
              shipments: [{ shipmentId: 'sale', shipmentNumber: 'CHILD-DELIVERY', customerName: 'Child buyer', quantity: 3, unit: 'kg' }],
            }],
          },
        }} />
      </I18nextProvider>,
    );
    expect(screen.getByText('Recall trace is incomplete. 2 internal finished goods transfers are linked and 1 more may be related.')).toBeOnTheScreen();
    expect(screen.getByText(/records only its first source batch/)).toBeOnTheScreen();
    expect(screen.getByText('Shipped, child batch missing (1)')).toBeOnTheScreen();
    expect(screen.getByText('Transfer child batch · MOVE-007')).toBeOnTheScreen();
    expect(screen.getByText('Reversed (1). Verify where the goods are.')).toBeOnTheScreen();
    expect(screen.getByText('Remaining stock 4 kg')).toBeOnTheScreen();
    expect(screen.getByText(/CHILD-DELIVERY · Child buyer/)).toBeOnTheScreen();
    expect(screen.queryByText('server fallback')).toBeNull();
  });

  it('shows unknown evidence without falling back to the old zero fields', () => {
    renderChinese({
      ...preview,
      trace: {
        status: 'UNMATCHED', reason: '没查到可确认归属的成品批',
        remainingInventory: null, unit: null, finishedBatches: [],
      },
    });

    expect(screen.getByText('剩余库存没查到 · 出货范围没查到')).toBeOnTheScreen();
    expect(screen.queryByText(/库存\s*0|已发\s*0/)).toBeNull();
  });

  it('shows confirmed zero, each native unit, and the unresolved candidate', () => {
    renderChinese({
      ...preview,
      traceWarning: '可按现有流程处理，成品追溯范围待核对',
      trace: {
        status: 'PARTIAL', reason: '部分成品批待核对', remainingInventory: null, unit: null,
        finishedBatches: [
          {
            id: 'fg-1', batchNumber: 'FG-007', productName: null,
            basis: 'SHARED_LINEAGE', reason: '以下为整批数据',
            remainingInventory: 0, unit: '盒',
            shipmentCoverage: 'INCOMPLETE', shipmentReason: '出货范围不全',
            shipments: [{ shipmentId: 's-7', shipmentNumber: 'SO-007', customerName: null, quantity: 3, unit: '箱' }],
          },
          {
            id: 'fg-2', batchNumber: 'FG-008', productName: null, basis: 'CANDIDATE', reason: '同计划有多个候选',
            remainingInventory: null, unit: '盒', shipments: [],
          },
        ],
      },
    });

    expect(screen.getByText('FG-007')).toBeOnTheScreen();
    expect(screen.getByText('剩余库存 0 盒')).toBeOnTheScreen();
    expect(screen.getByText('SO-007 · 已发 3 箱')).toBeOnTheScreen();
    expect(screen.getByText('FG-008')).toBeOnTheScreen();
    expect(screen.getByText('同计划有多个候选。库存和出货待核对。')).toBeOnTheScreen();
    expect(screen.getByText('以下为整批数据')).toBeOnTheScreen();
    expect(screen.getByText('出货范围不全')).toBeOnTheScreen();
    expect(screen.getByText('可按现有流程处理，成品追溯范围待核对')).toBeOnTheScreen();
  });
});
