import { useT } from '@/i18n-pilot/useT';
const { t } = useT();
import { isAnyProcessSecretHidden } from '@/utils/processSecretField';

export interface BatchCostEvidence {
  finishedBatchNumber?: string | null;
  hasData?: boolean;
  costComplete?: boolean;
  priceMasked?: boolean;
  calculationStatus?: string;
  rawMaterialCost?: number | null;
  laborCost?: number | null;
  seasoningCost?: number | null;
  packagingCost?: number | null;
  equipmentCost?: number | null;
  otherCost?: number | null;
  semiFeedCost?: number | null;
  totalCost?: number | null;
  perBoxCost?: number | null;
  knownCostSubtotal?: number | null;
  knownPerBoxCost?: number | null;
  byproductCredit?: number | null;
  sellablePerBoxCost?: number | null;
  costDenominatorUnit?: string | null;
  outputUnit?: string | null;
  missingCostItems?: string[] | null;
}
const amountKeys = ['rawMaterialCost', 'laborCost', 'seasoningCost', 'packagingCost', 'equipmentCost', 'otherCost',
  'semiFeedCost', 'totalCost', 'perBoxCost', 'knownCostSubtotal', 'knownPerBoxCost', 'byproductCredit', 'sellablePerBoxCost'] as const;
export function readBatchCostEvidence(value: unknown, batchNumber: string): BatchCostEvidence | null {
  if (value == null) return null;
  if (typeof value !== 'object' || Array.isArray(value)) throw new Error(t('production.batches_batchcostevidence.text_f07e21456f65'));
  const row = value as Record<string, unknown>;
  if (typeof row.hasData !== 'boolean') throw new Error(t('production.batches_batchcostevidence.text_d2c07ef05047'));
  if (row.hasData && row.finishedBatchNumber !== batchNumber) throw new Error(t('production.batches_batchcostevidence.text_a2ba61e1b8a1'));
  if (amountKeys.some(key => row[key] != null && (typeof row[key] !== 'number' || !Number.isFinite(row[key])))) {
    throw new Error(t('production.batches_batchcostevidence.text_ee894358d57d'));
  }
  if (row.missingCostItems != null && (!Array.isArray(row.missingCostItems) || row.missingCostItems.some(v => typeof v !== 'string'))) {
    throw new Error(t('production.batches_batchcostevidence.text_da7f8abcb340'));
  }
  return row as unknown as BatchCostEvidence;
}
const missingLabels: Record<string, string> = {
  get EQUIPMENT_COST() { return t('production.batches_batchcostevidence.text_8334d00ff0c7'); },
  get OTHER_COST() { return t('production.batches_batchcostevidence.text_d91321cafd0f'); },
  get LABOR_COST_UNKNOWN() { return t('production.batches_batchcostevidence.text_def32eb1f74c'); },
  get LABOR_TIME_DETAIL_MISSING() { return t('production.batches_batchcostevidence.text_c91e102ab27f'); },
  get LABOR_RATE_OR_TIME() { return t('production.batches_batchcostevidence.text_ba3b03b4a162'); },
  get PINNED_BOM_SNAPSHOT_MISSING() { return t('production.batches_batchcostevidence.text_780d9f2148cd'); },
  get SEMI_FINISHED_OR_FINISHED_FEED_PRICE() { return t('production.batches_batchcostevidence.text_f5c781f3f5ba'); },
  get RAW_MATERIAL_PRICE() { return t('production.batches_batchcostevidence.text_61ef4434dba1'); },
  get PACKAGING_PRICE() { return t('production.batches_batchcostevidence.text_409087ab0d1a'); },
  get SEASONING_PRICE() { return t('production.batches_batchcostevidence.text_d013d0f227ac'); },
  get NO_COST_COLLECTED() { return t('production.batches_batchcostevidence.text_3b5226c87827'); },
  get BOM_VERSION_MIXED() { return t('production.batches_batchcostevidence.text_bc7628b8b298'); },
  get ESTIMATED_AUX_RATIO_MISSING() { return t('production.batches_batchcostevidence.text_fe72e5af6f12'); },
  get ESTIMATED_AUX_PRICE_MISSING() { return t('production.batches_batchcostevidence.text_05b6801fafdf'); },
};
export function missingBatchCostLabels(items?: string[] | null): string[] {
  return [...new Set((items || []).map(item => missingLabels[item.split(':')[0] || ''] || t('production.batches_batchcostevidence.text_404381ea539e')))];
}
export function batchCostState(data: BatchCostEvidence | null, loading: boolean, error: string,
  actor?: { currentRole?: string | null },
  access?: { canViewPurchasePrice: boolean; hasFullAccess: (module: 'finance') => boolean },
) {
  if (loading) return 'LOADING';
  if (error) return 'ERROR';
  if (data?.priceMasked) return 'MASKED';
  // 工艺保密: 保密产品的成本合计对无授权账号是 null, ⛔ 不能落进「待核对」让人去查报工
  if (data && isAnyProcessSecretHidden(data, ['totalCost', 'knownCostSubtotal', 'perBoxCost'])) return 'SECRET';
  if (!data?.hasData || data.calculationStatus === 'NO_DATA') return 'NO_DATA';
  if (typeof data.priceMasked !== 'boolean') return 'UNVERIFIED';
  if (data.calculationStatus === 'PARTIAL' && data.costComplete === false) return 'PARTIAL';
  if (data.calculationStatus === 'PARTIAL' && data.costComplete === true
    && data.totalCost != null && Number.isFinite(data.totalCost) && data.totalCost >= 0
    && data.perBoxCost != null && Number.isFinite(data.perBoxCost) && data.perBoxCost >= 0
    && data.missingCostItems?.length && data.missingCostItems.every(item =>
      ['EQUIPMENT_COST', 'OTHER_COST'].includes(item.split(':')[0] || ''))) {
    if (!access?.canViewPurchasePrice || !actor?.currentRole
      || (actor.currentRole === 'production_manager' && !access.hasFullAccess('finance'))) return 'MASKED';
    return 'OPTIONAL_MISSING';
  }
  if (data.calculationStatus === 'COMPLETE' && data.costComplete === true && data.totalCost != null && data.totalCost >= 0) return 'COMPLETE';
  return 'UNVERIFIED';
}
