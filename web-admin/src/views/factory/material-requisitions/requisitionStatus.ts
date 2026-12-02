import { useT } from '@/i18n-pilot/useT';

const { t } = useT();

export type RequisitionStatusTagType = 'info' | 'warning' | 'success' | 'danger' | '';

export interface RequisitionStatusMeta {
  text: string;
  type: RequisitionStatusTagType;
}

/**
 * 领料单状态 (后端 FactoryMaterialRequisition.Status) → 文案/标签色的唯一来源。
 * 列表列、详情弹窗、状态筛选下拉都从这里取, 避免各处各写一份漏掉 DRAFT。
 * 文案用 getter, 切语言后重新取值。
 */
export const REQUISITION_STATUS_MAP: Record<string, RequisitionStatusMeta> = {
  DRAFT: { get text() { return t('common.enum_display.material_requisition_status_labels.draft_2a2fd29bd27a'); }, type: 'info' },
  PENDING: { get text() { return t('factory.material_requisitions_list.display_3ad431ab7210'); }, type: 'warning' },
  PICKING: { get text() { return t('factory.material_requisitions_list.display_10728add2f1c'); }, type: 'warning' },
  TRANSFERRED: { get text() { return t('factory.material_requisitions_list.display_6a1dfa028f91'); }, type: '' },
  ISSUED: { get text() { return t('factory.material_requisitions_list.display_ce5b2e0c1dad'); }, type: 'success' },
  IN_USE: { get text() { return t('factory.material_requisitions_list.display_efc42eb363bc'); }, type: 'success' },
  CLOSED: { get text() { return t('factory.material_requisitions_list.display_52ceca523b45'); }, type: 'info' },
  CANCELLED: { get text() { return t('factory.material_requisitions_list.display_a37778f17c5f'); }, type: 'danger' },
};

/** 筛选下拉的选项顺序 (含 DRAFT)。 */
export const REQUISITION_STATUS_FILTER_ORDER = [
  'DRAFT', 'PENDING', 'PICKING', 'TRANSFERRED', 'ISSUED', 'IN_USE', 'CLOSED', 'CANCELLED',
] as const;

/**
 * 取展示用 {text,type}。未登记的状态: 先用后端 statusDisplayName, 再用「未知状态」, 绝不显示原始枚举。
 */
export function resolveRequisitionStatus(
  status: unknown,
  statusDisplayName?: string | null,
): RequisitionStatusMeta {
  const known = typeof status === 'string' ? REQUISITION_STATUS_MAP[status] : undefined;
  if (known) return known;
  const display = (statusDisplayName ?? '').trim();
  return {
    text: display || t('factory.material_requisitions_list.display_ec0d9bdb00a4'),
    type: 'info',
  };
}
