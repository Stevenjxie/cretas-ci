import { useT } from '@/i18n-pilot/useT';

const stockKeys: Record<string, string> = {
  AVAILABLE: 'available', DEPLETED: 'depleted', EXPIRED: 'expired', FROZEN: 'frozen',
  REVERSED: 'reversed', DEFECTIVE: 'defective', PENDING_INSPECTION: 'pending',
  COMPANY_OWNED: 'company', CUSTOMER_OWNED: 'customer',
};

export function stockKey(code: unknown): string {
  return Object.hasOwn(stockKeys, String(code)) ? stockKeys[String(code)]! : 'unknown';
}

export function useFinishedGoodsDisplay() {
  const { t } = useT();
  function stockLabel(code: unknown) {
    return code ? t('warehouse.fgStock.' + stockKey(code)) : '—';
  }
  function stockHelp(code: unknown) {
    const key = stockKey(code);
    return key === 'available' || key === 'unknown' ? '' : t('warehouse.fgStock.' + key + 'Help');
  }
  return { stockLabel, stockHelp };
}

export interface HeldBatch { batchId: string; batchNumber: string; reason: string; releasePath?: string }

export function heldBatches(response: unknown): HeldBatch[] {
  if (!response || typeof response !== 'object' || !('heldBatches' in response)
      || !Array.isArray(response.heldBatches)) return [];
  return response.heldBatches.filter((row): row is HeldBatch =>
    row && typeof row.batchId === 'string' && typeof row.reason === 'string');
}

export function releaseLink(row?: HeldBatch) {
  if (!row?.releasePath || row.releasePath !== '/quality/release?batchId=' + encodeURIComponent(row.batchId)) return;
  return row.releasePath;
}
