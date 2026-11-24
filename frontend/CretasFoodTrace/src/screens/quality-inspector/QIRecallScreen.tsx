/**
 * 质检员 App · 批次召回 (列表)
 *
 * 与网页 /quality/recalls 同一组接口 (/quality-recalls)。进行中在前, 已结案在后。
 * 「发起召回」按 quality:read_write 显示 (后端同一门槛), ⛔ 不按岗位名。
 */
import React, { useCallback, useMemo, useState } from 'react';
import { useTranslation } from 'react-i18next';
import { RefreshControl, ScrollView, Text, View } from 'react-native';
import { Button, TouchableRipple } from 'react-native-paper';
import { Ionicons } from '@expo/vector-icons';
import { useFocusEffect, useNavigation } from '@react-navigation/native';
import type { NativeStackNavigationProp } from '@react-navigation/native-stack';

import {
  isRecallClosed,
  qualityRecallAPI,
  type FactoryRecallSummary,
} from '../../services/api/qualityRecallApiClient';
import { useAuthStore } from '../../store/authStore';
import { QI_COLORS, type QualityInspectorStackParamList } from '../../types/qualityInspector';
import { getErrorMsg } from '../../utils/errorHandler';
import { getFactoryId } from '../../utils/factoryIdHelper';
import { canWriteQualityClosure } from '../../utils/qualityClosurePermissions';
import { EmptyBlock, ErrorBlock, LoadingBlock, shared } from './qualityClosureShared';

type Nav = NativeStackNavigationProp<QualityInspectorStackParamList>;

export default function QIRecallScreen() {
  const { t } = useTranslation('quality');
  const navigation = useNavigation<Nav>();
  const user = useAuthStore((s) => s.user);
  const factoryId = getFactoryId();
  const canWrite = canWriteQualityClosure(user);

  const [rows, setRows] = useState<FactoryRecallSummary[]>([]);
  const [loading, setLoading] = useState(true);
  const [refreshing, setRefreshing] = useState(false);
  const [error, setError] = useState('');

  const load = useCallback(async (mode: 'initial' | 'refresh' = 'initial') => {
    if (!factoryId) {
      setError(t('recallWork.factoryMissing'));
      setLoading(false);
      return;
    }
    if (mode === 'refresh') setRefreshing(true); else setLoading(true);
    try {
      setRows(await qualityRecallAPI.list(factoryId));
      setError('');
    } catch (e) {
      setError(getErrorMsg(e) || t('recallWork.listFailed'));
    } finally {
      setLoading(false);
      setRefreshing(false);
    }
  }, [factoryId, t]);

  useFocusEffect(useCallback(() => { void load(); }, [load]));

  const sorted = useMemo(
    () => [...rows].sort((a, b) => Number(isRecallClosed(a.status)) - Number(isRecallClosed(b.status))),
    [rows],
  );

  return (
    <ScrollView
      style={shared.screen}
      contentContainerStyle={shared.content}
      refreshControl={<RefreshControl refreshing={refreshing} onRefresh={() => { void load('refresh'); }} />}
      testID="qi-recall-screen"
    >
      {canWrite && (
        <Button
          mode="contained"
          icon="alert-octagon-outline"
          buttonColor={QI_COLORS.danger}
          style={[shared.primaryButton, { marginTop: 0, marginBottom: 14 }]}
          contentStyle={shared.primaryButtonContent}
          onPress={() => navigation.navigate('QIRecallCreate')}
          testID="qi-recall-create"
        >
          {t('recallWork.create')}
        </Button>
      )}

      {loading ? <LoadingBlock text={t('recallWork.loading')} /> : error ? <ErrorBlock retryLabel={t('recallWork.retry')} retryHint={t('recallWork.retryHint')} message={error} onRetry={() => { void load(); }} />
        : sorted.length === 0 ? (
          <EmptyBlock
            text={t('recallWork.empty')}
            hint={canWrite ? t('recallWork.emptyWriteHint') : t('recallWork.emptyReadHint')}
          />
        ) : sorted.map((row) => {
          const closed = isRecallClosed(row.status);
          return (
            <TouchableRipple
              key={String(row.id)}
              style={shared.card}
              onPress={() => navigation.navigate('QIRecallDetail', { recallId: String(row.id) })}
              accessibilityRole="button"
              accessibilityLabel={t('recallWork.rowLabel', { code: row.eventCode, batch: row.batchNumber })}
              testID={`qi-recall-row-${row.id}`}
            >
              <View>
                <View style={shared.titleRow}>
                  <Text style={[shared.cardTitle, shared.titleInRow]} numberOfLines={2}>{row.batchNumber}</Text>
                  <View style={[shared.tag, shared.tagInRow, { backgroundColor: closed ? '#EDF7EE' : '#FFF1E6' }]}>
                    <Text style={[shared.tagText, { color: closed ? '#1B8A3A' : '#C05621' }]}>{t('recallStatus.' + (row.status || 'unknown').toUpperCase(), { defaultValue: row.status?.toUpperCase() || t('recallStatus.unknown') })}</Text>
                  </View>
                </View>
                <Text style={shared.cardSub}>{t('recallWork.record', { product: row.productName, code: row.eventCode })}</Text>
                <Text style={shared.cardSub} numberOfLines={2}>{t('recallWork.reason', { reason: row.reason })}</Text>
                {row.trace?.reason && <Text style={shared.note}>{row.trace.reason}</Text>}
                <View style={[shared.row, { marginTop: 8 }]}>
                  <Text style={{ color: QI_COLORS.primary, fontWeight: '700', fontSize: 15 }}>{closed ? t('recallWork.view') : t('recallWork.progress')}</Text>
                  <Ionicons name="chevron-forward" size={18} color={QI_COLORS.primary} />
                </View>
              </View>
            </TouchableRipple>
          );
        })}
    </ScrollView>
  );
}
