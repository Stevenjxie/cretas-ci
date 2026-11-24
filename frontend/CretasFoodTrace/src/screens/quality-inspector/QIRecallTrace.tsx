import React from 'react';
import { Text, View } from 'react-native';
import { useTranslation } from 'react-i18next';
import type { RecallBatchContext } from '../../services/api/qualityRecallApiClient';
import { shared } from './qualityClosureShared';

export interface RecallScopeFields {
  scopeIncomplete?: boolean;
  scopedBatches?: { id: string; batchNumber: string; unit: string }[];
}

export function QIRecallTrace({ context }: { context: RecallBatchContext & RecallScopeFields }) {
  const { t } = useTranslation('quality');
  const { trace, operationBlockedReason, traceWarning } = context;
  const transfer = trace?.transfer;
  const hasTransferCounts = !!transfer && (transfer.linkedDocuments > 0 || transfer.possibleDocuments > 0 || transfer.traversalLimited);
  const hasTransferWarning = !!transfer && (hasTransferCounts || transfer.reversedDocuments > 0);
  return (
    <View style={shared.card} testID="qi-recall-trace">
      {context.scopeIncomplete && (
        <Text style={shared.note} testID="qi-recall-scope-incomplete">
          {t('recallWork.scopeIncomplete')}
        </Text>
      )}
      {!!context.scopedBatches?.length && (
        <Text style={shared.cardSub}>{t('recallWork.scopedBatches', { batches: context.scopedBatches.map(batch => batch.batchNumber).join(t('recallWork.batchSeparator')) })}</Text>
      )}
      {trace?.reason && <Text style={shared.note}>{trace.reason}</Text>}
      {hasTransferWarning && (
        <>
          {hasTransferCounts && <Text style={shared.note}>
            {t('recall.transferWarning', { linked: transfer.linkedDocuments, possible: transfer.possibleDocuments })}
          </Text>}
          {transfer.reversedDocuments > 0 && (
            <Text style={shared.note}>{t('recall.transferReversed', { count: transfer.reversedDocuments })}</Text>
          )}
          <Text style={shared.cardSub}>{t('recall.transferProvenance')}</Text>
        </>
      )}
      {transfer && (
        <>
          {transfer.shippedWithoutChild > 0 && <Text style={shared.cardSub}>{t('recall.transferShipped', { count: transfer.shippedWithoutChild })}</Text>}
          {transfer.receivedWithoutChild > 0 && <Text style={shared.cardSub}>{t('recall.transferReceived', { count: transfer.receivedWithoutChild })}</Text>}
          {transfer.unresolvedDocuments > 0 && <Text style={shared.cardSub}>{t('recall.transferUnresolved', { count: transfer.unresolvedDocuments })}</Text>}
          {transfer.cancelledDocuments > 0 && <Text style={shared.cardSub}>{t('recall.transferCancelled', { count: transfer.cancelledDocuments })}</Text>}
          {transfer.rejectedDocuments > 0 && <Text style={shared.cardSub}>{t('recall.transferRejected', { count: transfer.rejectedDocuments })}</Text>}
          {transfer.traversalLimited && <Text style={shared.cardSub}>{t('recall.transferLimited')}</Text>}
        </>
      )}
      {!context.scopeIncomplete && !hasTransferWarning && traceWarning && <Text style={shared.note}>{traceWarning}</Text>}
      {!trace?.finishedBatches.length && <Text style={shared.cardSub}>{t('recallWork.inventoryAndShippingUnknown')}</Text>}
      {trace?.finishedBatches.map((batch) => (
        <View key={batch.id} style={{ marginBottom: 8 }}>
          <Text style={shared.cardTitle}>{batch.batchNumber}{batch.productName ? ` · ${batch.productName}` : ''}</Text>
          {batch.basis === 'TRANSFER_CHILD' && (
            <Text style={shared.cardSub}>{t('recall.transferChild')}{batch.transferNumber ? ` · ${batch.transferNumber}` : ''}</Text>
          )}
          {batch.basis === 'HISTORICAL_BATCH' && (
            <Text style={shared.cardSub}>{t('recall.historicalBatch')}{batch.transferNumber ? ` · ${batch.transferNumber}` : ''}</Text>
          )}
          {batch.basis === 'CANDIDATE' ? (
            <Text style={shared.cardSub}>{t('recallWork.candidate', { reason: batch.reason })}</Text>
          ) : (
            <>
              {batch.basis === 'SHARED_LINEAGE' && <Text style={shared.note}>{batch.reason}</Text>}
              <Text style={shared.cardSub}>
                {t('recallWork.remainingInventory', { amount: batch.remainingInventory == null ? t('recallWork.stockUnknown') : `${batch.remainingInventory} ${batch.unit || ''}` })}
              </Text>
              {batch.shipmentCoverage === 'INCOMPLETE'
                ? <Text style={shared.note}>{batch.shipmentReason || t('recall.incompleteShipment')}</Text>
                : batch.shipments.length === 0 && <Text style={shared.cardSub}>{t('recallWork.noShipments')}</Text>}
              {batch.shipments.map((shipment, index) => (
                <Text key={`${shipment.shipmentId}-${index}`} style={shared.cardSub}>
                  {shipment.shipmentNumber}{shipment.customerName ? ` · ${shipment.customerName}` : ''}
                  {t('recallWork.quantityShipped', { quantity: shipment.quantity, unit: shipment.unit || t('recallWork.unitMissing') })}
                  {shipment.status === 'RETURNED' ? t('recallWork.returnedSuffix') : ''}
                </Text>
              ))}
            </>
          )}
        </View>
      ))}
      {operationBlockedReason && <Text style={shared.note}>{operationBlockedReason}</Text>}
    </View>
  );
}
