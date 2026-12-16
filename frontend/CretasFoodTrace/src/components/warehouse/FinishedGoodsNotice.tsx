import React from 'react';
import { Linking, Pressable, Text } from 'react-native';
import { useTranslation } from 'react-i18next';
import { API_BASE_URL } from '../../constants/config';
import { handleError } from '../../utils/errorHandler';

const stockKeys: Record<string, string> = {
  AVAILABLE: 'available', DEPLETED: 'depleted', EXPIRED: 'expired', FROZEN: 'frozen',
  REVERSED: 'reversed', DEFECTIVE: 'defective', PENDING_INSPECTION: 'pending',
  COMPANY_OWNED: 'company', CUSTOMER_OWNED: 'customer',
};

export function stockKey(code: unknown): string {
  return Object.prototype.hasOwnProperty.call(stockKeys, String(code)) ? stockKeys[String(code)]! : 'unknown';
}

export interface HeldBatch { batchId: string; batchNumber: string; reason: string; releasePath?: string }

export function ReleaseLinks({ rows }: { rows?: HeldBatch[] }) {
  const { t } = useTranslation('warehouse');
  return <>{rows?.map(row => {
    if (!row.releasePath || row.releasePath !== '/quality/release?batchId=' + encodeURIComponent(row.batchId)) return null;
    const origin = new URL(API_BASE_URL).origin;
    const web = ['https://www.cretaceousfuture.com', 'https://api.cretaceousfuture.com'].includes(origin)
      ? 'https://admin.cretaceousfuture.com' : origin.replace(/:11010$/, ':13010').replace(/:10010$/, ':5173');
    const url = web + row.releasePath;
    return <Pressable accessibilityRole="link" key={row.batchId} style={{ minHeight: 44, justifyContent: 'center', marginTop: 8 }}
      onPress={() => { Linking.openURL(url).catch(error => handleError(error, { title: t('fgStock.release') })); }}>
      <Text style={{ color: '#1556a8' }}>{t('fgStock.release')} · {row.batchNumber}</Text>
    </Pressable>;
  })}</>;
}
