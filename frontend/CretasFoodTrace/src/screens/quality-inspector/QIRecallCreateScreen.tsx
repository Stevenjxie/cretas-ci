/**
 * 质检员 App · 发起批次召回: 选批次 → 看服务端预览 (库存 / 出货客户) → 选原因 → 确认。
 * 召回范围与剩余成品隔离由后端 POST /quality-recalls 计算并执行; 原因选项与网页一致。
 */
import React, { useCallback, useEffect, useMemo, useState } from 'react';
import { ScrollView, StyleSheet, Text, TextInput, View } from 'react-native';
import { Button, TouchableRipple } from 'react-native-paper';
import { useTranslation } from 'react-i18next';
import { useNavigation } from '@react-navigation/native';
import type { NativeStackNavigationProp } from '@react-navigation/native-stack';

import { appAlert } from '../../components/ui/AppDialog';
import {
  qualityRecallAPI,
  type RecallBatchContext,
  type RecallBatchOption,
} from '../../services/api/qualityRecallApiClient';
import { useAuthStore } from '../../store/authStore';
import { QI_COLORS, type QualityInspectorStackParamList } from '../../types/qualityInspector';
import { getErrorMsg } from '../../utils/errorHandler';
import { getFactoryId } from '../../utils/factoryIdHelper';
import { canWriteQualityClosure } from '../../utils/qualityClosurePermissions';
import { EmptyBlock, ErrorBlock, LoadingBlock, shared } from './qualityClosureShared';
import { QIRecallTrace, type RecallScopeFields } from './QIRecallTrace';

type Nav = NativeStackNavigationProp<QualityInspectorStackParamList>;

const RECALL_REASONS = ['productQuality', 'labelOrBatch', 'customerComplaint', 'other'] as const;
type RecallReason = (typeof RECALL_REASONS)[number];

export default function QIRecallCreateScreen() {
  const { t, i18n } = useTranslation('quality');
  // Persist the existing reason values and retain the test IDs derived from them.
  const storedReasonText = i18n.getFixedT('zh-CN', 'quality');
  const navigation = useNavigation<Nav>();
  const user = useAuthStore((s) => s.user);
  const factoryId = getFactoryId();
  const canWrite = canWriteQualityClosure(user);

  const [batches, setBatches] = useState<RecallBatchOption[]>([]);
  const [loading, setLoading] = useState(true);
  const [error, setError] = useState<string | null>(null);
  const [keyword, setKeyword] = useState('');
  const [picked, setPicked] = useState<RecallBatchOption | null>(null);
  const [preview, setPreview] = useState<(RecallBatchContext & RecallScopeFields) | null>(null);
  const [previewLoading, setPreviewLoading] = useState(false);
  const [previewError, setPreviewError] = useState<string | null>(null);
  const [reason, setReason] = useState<RecallReason | ''>('');
  const [extra, setExtra] = useState('');
  const [submitting, setSubmitting] = useState(false);

  const loadBatches = useCallback(async () => {
    if (!factoryId) {
      setLoading(false);
      return;
    }
    setLoading(true);
    try {
      setBatches(await qualityRecallAPI.listBatchOptions(factoryId));
      setError(null);
    } catch (e) {
      setError(getErrorMsg(e, i18n.t('errors:general.unknownError')));
    } finally {
      setLoading(false);
    }
  }, [factoryId, i18n]);

  useEffect(() => { void loadBatches(); }, [loadBatches]);

  const loadPreview = useCallback(async (batch: RecallBatchOption) => {
    if (!factoryId) return;
    setPicked(batch);
    setPreview(null);
    setPreviewError(null);
    setPreviewLoading(true);
    try {
      setPreview(await qualityRecallAPI.preview(factoryId, Number(batch.id)));
    } catch (e) {
      setPreviewError(getErrorMsg(e, i18n.t('errors:general.unknownError')));
    } finally {
      setPreviewLoading(false);
    }
  }, [factoryId, i18n]);

  const filtered = useMemo(() => {
    const k = keyword.trim().toLowerCase();
    if (!k) return batches.slice(0, 50);
    return batches.filter((b) => `${b.batchNumber ?? ''} ${b.productName ?? ''}`.toLowerCase().includes(k)).slice(0, 50);
  }, [batches, keyword]);

  const trimmedExtra = extra.trim();
  const reasonKey = reason && reason !== 'other' ? `recallCreate.${reason}` : null;
  const hasReason = !!reasonKey || trimmedExtra.length > 0;
  const canSubmit = canWrite && !!preview && !preview.operationBlockedReason
    && hasReason && !submitting;

  const doCreate = async () => {
    if (!factoryId || !preview || !canSubmit) return;
    const storedReason = reasonKey ? String(storedReasonText(reasonKey)) : '';
    const finalReason = storedReason && trimmedExtra
      ? String(storedReasonText('recallCreate.reasonWithExtra', { reason: storedReason, extra: trimmedExtra }))
      : storedReason || trimmedExtra;
    setSubmitting(true);
    try {
      const created = await qualityRecallAPI.create(factoryId, { batchId: preview.batchId, reason: finalReason });
      navigation.replace('QIRecallDetail', { recallId: String(created.id) });
    } catch (e) {
      appAlert(t('recallCreate.submitFailed'), t('recallCreate.submitFailedDetail', { error: getErrorMsg(e, i18n.t('errors:general.unknownError')) }));
    } finally {
      setSubmitting(false);
    }
  };

  const onSubmit = () => {
    if (!canSubmit || !preview) return;
    const batches = preview.scopedBatches;
    const inventory = batches?.length
      ? t('recallCreate.isolateBatches', { batches: batches.map(batch => batch.batchNumber).join(t('recallWork.batchSeparator')) })
      : t('recallCreate.isolateStock', { quantity: preview.remainingInventory, unit: preview.unit });
    const shipmentCount = new Set(preview.shipments.map(shipment => shipment.shipmentId)).size;
    const displayReason = reasonKey ? t(reasonKey) : '';
    const fullReason = displayReason && trimmedExtra
      ? t('recallCreate.reasonWithExtra', { reason: displayReason, extra: trimmedExtra })
      : displayReason || trimmedExtra;
    const message = [
      String(preview.productName),
      inventory,
      t('recallCreate.shipmentCount', { count: shipmentCount }),
      ...(preview.scopeIncomplete ? [t('recallCreate.scopeWarning')] : []),
      t('recallWork.reason', { reason: fullReason }),
    ].join('\n');
    appAlert(
      t('recallCreate.confirmTitle', { batch: preview.batchNumber }),
      message,
      [
        { text: t('recallWork.reviewAgain'), style: 'cancel' },
        { text: t('recallCreate.confirm'), style: 'destructive', onPress: () => { void doCreate(); } },
      ],
    );
  };

  if (!canWrite) {
    return (
      <View style={shared.screen} testID="qi-recall-create-forbidden">
        <EmptyBlock text={t('recallCreate.forbidden')} hint={t('recallCreate.forbiddenHint')} actionText={t('recallCreate.back')} onAction={() => navigation.goBack()} />
      </View>
    );
  }

  return (
    <ScrollView style={shared.screen} contentContainerStyle={shared.content} keyboardShouldPersistTaps="handled" testID="qi-recall-create-screen">
      <Text style={shared.sectionTitle}>{t('recallCreate.selectBatch')}</Text>
      {picked ? (
        <View style={[shared.card, styles.picked]}>
          <Text style={shared.cardTitle}>{picked.batchNumber || t('recallCreate.batchFallback', { id: picked.id })}</Text>
          <Text style={shared.cardSub}>{picked.productName || ''}</Text>
          <Button mode="text" textColor={QI_COLORS.secondary} onPress={() => { setPicked(null); setPreview(null); setReason(''); setExtra(''); }} testID="qi-recall-change-batch">
            {t('recallCreate.changeBatch')}
          </Button>
        </View>
      ) : (
        <>
          <TextInput
            style={styles.search}
            value={keyword}
            onChangeText={setKeyword}
            placeholder={t('recallCreate.batchSearch')}
            testID="qi-recall-batch-search"
          />
          {loading ? <LoadingBlock text={t('recallWork.loading')} /> : !factoryId || error !== null ? <ErrorBlock message={!factoryId ? t('recallWork.factoryMissing') : error || t('recallCreate.batchLoadFailed')} retryLabel={t('recallWork.retry')} retryHint={t('recallWork.retryHint')} onRetry={() => { void loadBatches(); }} />
            : filtered.length === 0 ? <EmptyBlock text={t('recallCreate.noBatches')} hint={t('recallCreate.noBatchesHint')} />
              : filtered.map((b) => (
                <TouchableRipple
                  key={String(b.id)}
                  style={[shared.card, { paddingVertical: 12 }]}
                  onPress={() => { void loadPreview(b); }}
                  accessibilityRole="button"
                  testID={`qi-recall-batch-${b.id}`}
                >
                  <View>
                    <Text style={[shared.cardTitle, { fontSize: 16 }]}>{b.batchNumber || t('recallCreate.batchFallback', { id: b.id })}</Text>
                    <Text style={shared.cardSub}>{b.productName || t('recallCreate.productMissing')}</Text>
                  </View>
                </TouchableRipple>
              ))}
        </>
      )}

      {picked && (previewLoading ? <LoadingBlock text={t('recallCreate.previewLoading')} />
        : previewError !== null ? <ErrorBlock message={previewError || t('recallCreate.previewFailed')} retryLabel={t('recallWork.retry')} retryHint={t('recallWork.retryHint')} onRetry={() => { void loadPreview(picked); }} />
          : preview ? (
            <>
              <Text style={shared.sectionTitle}>{t('recallCreate.reviewScope')}</Text>
              <View testID="qi-recall-preview">
                <QIRecallTrace context={preview} />
              </View>

              <Text style={shared.sectionTitle}>{t('recallCreate.selectReason')}</Text>
              <View style={styles.chips}>
                {RECALL_REASONS.map((r) => (
                  <TouchableRipple
                    key={r}
                    style={[styles.chip, reason === r && styles.chipActive]}
                    onPress={() => setReason(r)}
                    accessibilityRole="radio"
                    accessibilityState={{ selected: reason === r }}
                    testID={`qi-recall-reason-${storedReasonText(`recallCreate.${r}`)}`}
                  >
                    <Text style={[styles.chipText, reason === r && styles.chipTextActive]}>{t(`recallCreate.${r}`)}</Text>
                  </TouchableRipple>
                ))}
              </View>
              {reason !== '' && (
                <TextInput
                  style={styles.input}
                  value={extra}
                  onChangeText={setExtra}
                  placeholder={t(reason === 'other' ? 'recallCreate.reasonRequired' : 'recallCreate.reasonOptional')}
                  multiline
                  testID="qi-recall-reason-text"
                />
              )}
              <Button
                mode="contained"
                buttonColor={QI_COLORS.danger}
                style={[shared.primaryButton, { marginTop: 18 }]}
                contentStyle={shared.primaryButtonContent}
                disabled={!canSubmit}
                loading={submitting}
                onPress={onSubmit}
                testID="qi-recall-submit"
              >
                {t('recallCreate.submit')}
              </Button>
              {!preview.operationBlockedReason && !hasReason && (
                <Text style={[shared.note, { textAlign: 'center', marginTop: 8 }]}>{t('recallCreate.submitHint')}</Text>
              )}
            </>
          ) : null)}
    </ScrollView>
  );
}

const styles = StyleSheet.create({
  picked: { borderLeftWidth: 4, borderLeftColor: QI_COLORS.danger },
  search: {
    minHeight: 48,
    marginBottom: 12,
    paddingHorizontal: 14,
    fontSize: 16,
    borderRadius: 12,
    borderWidth: 1,
    borderColor: QI_COLORS.border,
    backgroundColor: QI_COLORS.card,
  },
  chips: { flexDirection: 'row', flexWrap: 'wrap', gap: 10 },
  chip: {
    minHeight: 44,
    paddingHorizontal: 14,
    justifyContent: 'center',
    borderRadius: 22,
    borderWidth: 1.5,
    borderColor: QI_COLORS.border,
    backgroundColor: QI_COLORS.card,
  },
  chipActive: { borderColor: QI_COLORS.danger, backgroundColor: '#FDECEC' },
  chipText: { fontSize: 15, color: QI_COLORS.text },
  chipTextActive: { color: QI_COLORS.danger, fontWeight: '700' },
  input: {
    marginTop: 12,
    minHeight: 72,
    padding: 12,
    fontSize: 16,
    borderRadius: 12,
    borderWidth: 1,
    borderColor: QI_COLORS.border,
    backgroundColor: QI_COLORS.card,
    textAlignVertical: 'top',
  },
});
