import React from 'react';
import { StyleSheet, Text, View } from 'react-native';
import { useTranslation } from 'react-i18next';
import { LABEL_CHECK_FIELDS, type LabelChecksSnapshot } from '../../types/labelQc';
import { QI_COLORS } from '../../types/qualityInspector';

export function LabelQcChecksReadback({ snapshot }: { snapshot?: LabelChecksSnapshot | null }) {
  const { t } = useTranslation('quality');
  if (!snapshot) return <Text style={styles.label}>{t('labelChecks.legacy')}</Text>;
  return (
    <View style={styles.list} testID="qi-label-qc-checks-readback">
      <View style={styles.row}>
        <Text style={styles.label}>{t('labelChecks.result')}</Text>
        <Text style={styles.result}>{t(`labelChecks.${snapshot.result}`)}</Text>
      </View>
      {LABEL_CHECK_FIELDS.map((field) => (
        <View key={field} style={styles.row}>
          <Text style={styles.label}>{t(`labelChecks.${field}`)}</Text>
          <Text style={styles.value}>{t(`labelChecks.${snapshot.answers[field]}`)}</Text>
        </View>
      ))}
      {snapshot.inboundBatchNumber && (
        <View style={styles.row}>
          <Text style={styles.label}>{t('labelChecks.inboundReadback')}</Text>
          <Text style={styles.value}>{snapshot.inboundBatchNumber}</Text>
        </View>
      )}
    </View>
  );
}

const styles = StyleSheet.create({
  list: { gap: 8 },
  row: { flexDirection: 'row', justifyContent: 'space-between', alignItems: 'flex-start', gap: 12 },
  label: { flexShrink: 1, color: QI_COLORS.text },
  value: { flexShrink: 1, color: QI_COLORS.textSecondary, textAlign: 'right' },
  result: { color: QI_COLORS.text, fontWeight: '700' },
});
