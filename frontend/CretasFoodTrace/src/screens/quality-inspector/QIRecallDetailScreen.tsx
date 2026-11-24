/**
 * 质检员 App · 召回详情: 看每家客户出货 / 已退 / 待退、是否已联系; 记录客户联系、登记退货、结案。
 * 能否结案、卡在哪里由后端 canClose / blockers 给出, App 只展示 (UX F9: 不满足时按钮禁用并列出原因)。
 * 写按钮按 quality:read_write 判, 与后端同一门槛。
 */
import type { TFunction } from 'i18next';
import { DEFAULT_LANGUAGE } from '../../i18n/locales';
import React, { useCallback, useState } from 'react';
import { useTranslation } from 'react-i18next';
import { RefreshControl, ScrollView, StyleSheet, Text, TextInput, View } from 'react-native';
import { Button } from 'react-native-paper';
import { Ionicons } from '@expo/vector-icons';
import { useFocusEffect, useRoute, type RouteProp } from '@react-navigation/native';

import { appAlert, appPrompt } from '../../components/ui/AppDialog';
import {
  isRecallClosed,
  qualityRecallAPI,
  type FactoryRecallDetail,
  type RecallShipmentSummary,
} from '../../services/api/qualityRecallApiClient';
import { useAuthStore } from '../../store/authStore';
import { QI_COLORS, type QualityInspectorStackParamList } from '../../types/qualityInspector';
import { getErrorMsg } from '../../utils/errorHandler';
import { getFactoryId } from '../../utils/factoryIdHelper';
import { canWriteQualityClosure } from '../../utils/qualityClosurePermissions';
import { ErrorBlock, LoadingBlock, shared } from './qualityClosureShared';
import { QIRecallTrace, type RecallScopeFields } from './QIRecallTrace';

type Route = RouteProp<QualityInspectorStackParamList, 'QIRecallDetail'>;
type ScopedShipment = RecallShipmentSummary & { returnShipmentId?: string; finishedBatchNumber?: string };
type ScopedDetail = Omit<FactoryRecallDetail, 'shipments' | 'blockers'> & RecallScopeFields & {
  shipments: ScopedShipment[];
  blockers: (FactoryRecallDetail['blockers'][number] & { finishedBatchNumber?: string })[];
};

/** 退货数量是否在可退范围内 (fool-proof Rule 1: 上限先显示, 超了提交按钮禁用)。 */
function returnQuantityError(input: string, remaining: number, t: TFunction<'quality'>): string {
  const text = input.trim();
  if (!text) return t('recallWork.qtyRequired');
  const n = Number(text);
  if (!Number.isFinite(n) || n <= 0) return t('recallWork.qtyPositive');
  if (n > remaining) return t('recallWork.qtyExceeds', { remaining });
  return '';
}

export default function QIRecallDetailScreen() {
  const { t } = useTranslation('quality');
  const { recallId } = useRoute<Route>().params;
  const user = useAuthStore((s) => s.user);
  const factoryId = getFactoryId();
  const canWrite = canWriteQualityClosure(user);

  const [detail, setDetail] = useState<ScopedDetail | null>(null);
  const [loading, setLoading] = useState(true);
  const [refreshing, setRefreshing] = useState(false);
  const [error, setError] = useState('');
  const [busy, setBusy] = useState(false);
  const [returnFor, setReturnFor] = useState<string | null>(null);
  const [returnQty, setReturnQty] = useState('');

  const load = useCallback(async (mode: 'initial' | 'refresh' = 'initial') => {
    if (!factoryId) {
      setError(t('recallWork.factoryMissing'));
      setLoading(false);
      return;
    }
    if (mode === 'refresh') setRefreshing(true); else setLoading(true);
    try {
      setDetail(await qualityRecallAPI.get(factoryId, recallId));
      setError('');
    } catch (e) {
      setError(getErrorMsg(e) || t('recallWork.detailFailed'));
    } finally {
      setLoading(false);
      setRefreshing(false);
    }
  }, [factoryId, recallId, t]);

  useFocusEffect(useCallback(() => { void load(); }, [load]));

  const run = async (label: string, fn: () => Promise<unknown>, okText: string) => {
    const dismiss = [{ text: t('recallWork.dismiss') }];
    setBusy(true);
    try {
      await fn();
      appAlert(okText, undefined, dismiss);
      setReturnFor(null);
      setReturnQty('');
      await load('refresh');
    } catch (e) {
      appAlert(t('recallWork.actionFailed', { action: label }), t('recallWork.retryError', { error: getErrorMsg(e) }), dismiss);
    } finally {
      setBusy(false);
    }
  };

  const onAck = (s: RecallShipmentSummary) => {
    if (!factoryId || !detail) return;
    appPrompt(
      t('recallWork.contactTitle', { customer: s.customerName }),
      t('recallWork.contactPrompt', { number: s.shipmentNumber, quantity: s.quantity, unit: s.unit }),
      (note) => { void run(t('recallWork.contact'), () => qualityRecallAPI.acknowledge(factoryId, detail.id, { shipmentId: s.shipmentId, note }), t('recallWork.contactDone')); },
      { placeholder: t('recallWork.contactExample'), testID: 'qi-recall-ack-note', confirmText: t('recallWork.confirm'), cancelText: t('recallWork.cancel') },
    );
  };

  const onReturn = (s: ScopedShipment) => {
    if (!factoryId || !detail) return;
    const qty = Number(returnQty.trim());
    appAlert(
      t('recallWork.returnTitle', { customer: s.customerName }),
      t('recallWork.returnPrompt', { shipment: t('recallWork.shipment', { number: s.shipmentNumber }),
        batch: s.finishedBatchNumber ? ` · ${t('recallWork.finishedBatch', { batch: s.finishedBatchNumber })}` : '',
        quantity: qty, unit: s.unit, remaining: s.remainingReturnQuantity }),
      [
        { text: t('recallWork.reviewAgain'), style: 'cancel' },
        {
          text: t('recallWork.confirmRecord'),
          onPress: () => {
            void run(t('recallWork.registerReturn'), () => qualityRecallAPI.createReturn(factoryId, detail.id, {
              shipmentId: s.returnShipmentId ?? s.shipmentId,
              quantity: qty,
              reason: t('recallWork.storedReturnReason', { reason: detail.reason, lng: DEFAULT_LANGUAGE }),
            }), t('recallWork.returnDone'));
          },
        },
      ],
    );
  };

  const onClose = () => {
    if (!factoryId || !detail || !detail.canClose) return;
    appPrompt(
      t('recallWork.closeTitle', { batch: detail.batchNumber }),
      detail.scopeIncomplete ? t('recallWork.closeIncomplete')
        : t('recallWork.closePrompt'),
      (note) => { void run(t('recallWork.close'), () => qualityRecallAPI.close(factoryId, detail.id, note), t('recallWork.closeDone')); },
      { placeholder: t('recallWork.closeExample'), testID: 'qi-recall-close-note', confirmText: t('recallWork.confirm'), cancelText: t('recallWork.cancel') },
    );
  };

  if (loading) return <View style={shared.screen}><LoadingBlock text={t('recallWork.loading')} /></View>;
  if (error || !detail) {
    return <View style={shared.screen}><ErrorBlock retryLabel={t('recallWork.retry')} retryHint={t('recallWork.retryHint')} message={error || t('recallWork.detailFailed')} onRetry={() => { void load(); }} /></View>;
  }

  const closed = isRecallClosed(detail.status);

  return (
    <ScrollView
      style={shared.screen}
      contentContainerStyle={shared.content}
      keyboardShouldPersistTaps="handled"
      refreshControl={<RefreshControl refreshing={refreshing} onRefresh={() => { void load('refresh'); }} />}
      testID="qi-recall-detail-screen"
    >
      <View style={shared.card}>
        <View style={shared.titleRow}>
          <Text style={[shared.cardTitle, shared.titleInRow]}>{detail.batchNumber}</Text>
          <View style={[shared.tag, shared.tagInRow, { backgroundColor: closed ? '#EDF7EE' : '#FFF1E6' }]}>
            <Text style={[shared.tagText, { color: closed ? '#1B8A3A' : '#C05621' }]}>{t('recallStatus.' + (detail.status || 'unknown').toUpperCase(), { defaultValue: detail.status?.toUpperCase() || t('recallStatus.unknown') })}</Text>
          </View>
        </View>
        <Text style={shared.cardSub}>{t('recallWork.record', { product: detail.productName, code: detail.eventCode })}</Text>
        <Text style={shared.cardSub}>{t('recallWork.reason', { reason: detail.reason })}</Text>
      </View>

      <Text style={shared.sectionTitle}>{t('recallWork.inventoryShipments')}</Text>
      <QIRecallTrace context={detail} />
      {detail.shipments.length > 0 && <Text style={shared.sectionTitle}>{t('recallWork.inScopeShipments')}</Text>}
      {detail.shipments.map((s) => {
        const key = s.returnShipmentId ?? s.shipmentId;
        const qtyError = returnFor === key ? returnQuantityError(returnQty, s.remainingReturnQuantity, t) : '';
        return (
          <View key={key} style={shared.card} testID={`qi-recall-shipment-${key}`}>
            <View style={[shared.row, { justifyContent: 'space-between' }]}>
              <Text style={[shared.cardTitle, { fontSize: 17, flex: 1 }]} numberOfLines={1}>{s.customerName}</Text>
              <View style={shared.row}>
                <Ionicons
                  name={s.acknowledged ? 'checkmark-circle' : 'alert-circle-outline'}
                  size={18}
                  color={s.acknowledged ? '#1B8A3A' : '#C05621'}
                />
                <Text style={{ marginLeft: 4, color: s.acknowledged ? '#1B8A3A' : '#C05621', fontWeight: '700' }}>
                  {s.acknowledged ? t('recallWork.contacted') : t('recallWork.notContacted')}
                </Text>
              </View>
            </View>
            <Text style={shared.cardSub}>{t('recallWork.shipment', { number: s.shipmentNumber })}</Text>
            {s.finishedBatchNumber && <Text style={shared.cardSub}>{t('recallWork.finishedBatch', { batch: s.finishedBatchNumber })}</Text>}
            <Text style={shared.cardSub}>
              {t('recallWork.shipmentTotals', { quantity: s.quantity, unit: s.unit, returned: s.returnedQuantity,
                pending: s.pendingReturnQuantity, remaining: s.remainingReturnQuantity })}
            </Text>

            {canWrite && !closed && (
              <View style={[shared.row, { marginTop: 12, gap: 10, flexWrap: 'wrap' }]}>
                {!s.acknowledged && (
                  <Button mode="outlined" disabled={busy} onPress={() => onAck(s)} style={styles.smallBtn} testID={`qi-recall-ack-${key}`}>
                    {t('recallWork.contact')}
                  </Button>
                )}
                {s.remainingReturnQuantity > 0 && returnFor !== key && (
                  <Button
                    mode="outlined"
                    disabled={busy}
                    onPress={() => { setReturnFor(key); setReturnQty(''); }}
                    style={styles.smallBtn}
                    testID={`qi-recall-return-open-${key}`}
                  >
                    {t('recallWork.registerReturn')}
                  </Button>
                )}
              </View>
            )}

            {returnFor === key && (
              <View style={styles.returnBox} testID={`qi-recall-return-box-${key}`}>
                <Text style={styles.limitText}>{t('recallWork.returnLimit', { quantity: s.quantity, returned: s.returnedQuantity + s.pendingReturnQuantity,
                  remaining: s.remainingReturnQuantity, unit: s.unit })}</Text>
                <TextInput
                  style={styles.qtyInput}
                  value={returnQty}
                  onChangeText={setReturnQty}
                  keyboardType="numeric"
                  placeholder={t('recallWork.returnPlaceholder', { remaining: s.remainingReturnQuantity })}
                  testID={`qi-recall-return-qty-${key}`}
                />
                {qtyError ? <Text style={styles.errText}>{qtyError}</Text> : null}
                <View style={[shared.row, { gap: 10, marginTop: 10 }]}>
                  <Button mode="text" onPress={() => setReturnFor(null)} disabled={busy}>{t('recallWork.cancel')}</Button>
                  <Button
                    mode="contained"
                    buttonColor={QI_COLORS.primary}
                    disabled={!!qtyError || busy}
                    loading={busy}
                    onPress={() => onReturn(s)}
                    testID={`qi-recall-return-submit-${key}`}
                  >
                    {t('recallWork.confirmQty')}
                  </Button>
                </View>
              </View>
            )}
          </View>
        );
      })}

      {!closed && (
        <>
          <Text style={shared.sectionTitle}>{t('recallWork.close')}</Text>
          {detail.blockers.length > 0 && (
            <View style={[shared.card, { backgroundColor: '#FFF8E6' }]} testID="qi-recall-blockers">
              <Text style={{ fontWeight: '700', color: '#8A5A00', marginBottom: 4 }}>{t('recallWork.cannotClose')}</Text>
              {detail.blockers.map((b, i) => (
                <Text key={`${b.code}-${i}`} style={{ color: '#8A5A00', lineHeight: 20 }}>
                  · {b.finishedBatchNumber ? `${b.finishedBatchNumber} · ` : ''}{b.message}
                </Text>
              ))}
            </View>
          )}
          {canWrite && (
            <Button
              mode="contained"
              buttonColor={QI_COLORS.primary}
              style={shared.primaryButton}
              contentStyle={shared.primaryButtonContent}
              disabled={!detail.canClose || busy}
              onPress={onClose}
              testID="qi-recall-close"
            >
              {t('recallWork.confirmClose')}
            </Button>
          )}
        </>
      )}
    </ScrollView>
  );
}

const styles = StyleSheet.create({
  smallBtn: { borderRadius: 10 },
  returnBox: { marginTop: 12, padding: 12, borderRadius: 12, backgroundColor: '#F5F9FF' },
  limitText: { fontSize: 14, fontWeight: '700', color: QI_COLORS.secondary },
  qtyInput: {
    marginTop: 8,
    minHeight: 52,
    paddingHorizontal: 12,
    fontSize: 24,
    borderRadius: 10,
    borderWidth: 1,
    borderColor: QI_COLORS.border,
    backgroundColor: QI_COLORS.card,
  },
  errText: { marginTop: 6, color: QI_COLORS.danger, fontSize: 13 },
});
