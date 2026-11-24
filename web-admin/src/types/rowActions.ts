import { useT } from '@/i18n-pilot/useT';

const { t } = useT();

/**
 * Row action types — mirrors frontend/CretasFoodTrace/src/types/rowActions.ts.
 * Web-admin keeps a parallel copy because the two projects don't share a
 * package; useRowActions composables on each side consume the same shape.
 *
 * UX-A2: 列表行末"操作 ▾" 下拉收纳次要动作 (Sprint 2 Track H).
 */

export type EntityType =
  | 'salesOrder'
  | 'purchaseOrder'
  | 'productionPlan'
  | 'processTask'
  | 'inventory'
  | 'whInbound'
  | 'whOutbound'
  | 'returnOrder'
  | 'transfer'
  | 'wastage'
  | 'sample'
  | 'sampleBom';

export interface RowAction {
  /** Stable id used as `command` for el-dropdown and key in RN list. */
  id: string;
  /** Emoji or icon name. Renderer treats string as emoji. */
  icon: string;
  /** Localized label shown to user. */
  label: string;
  /** Render in destructive style (red text). */
  danger?: boolean;
  /** Render greyed-out, ignore taps. */
  disabled?: boolean;
  /** Shown when user hovers/long-presses a disabled action. */
  disabledReason?: string;
  /** Natural-language hint exposed to AIChat as `availableActions[].aiHint`. */
  aiHint?: string;
  /** Caller is expected to show a confirm dialog before invoking the action. */
  requiresConfirm?: boolean;
  /**
   * Price-related action. Filtered out by useRowActions when the current role
   * is not in PRICE_VIEW_ROLES (mirrors backend `procurement:price:view`).
   */
  priceRelated?: boolean;
  /**
   * Feature is defined but its backing API is not implemented yet. Renderers
   * MUST treat as disabled + append " (开发中)" suffix to the label so the user
   * sees roadmap signal but can't click into a "待接 API" stub toast.
   *
   * 2026-05-18: applied to COPY / RETURN / VIEW_PRICE_HISTORY based on F006
   * admin feedback. Remove the flag when the API ships.
   */
  pending?: boolean;
}

export interface RowActionAIContext {
  entityType: EntityType;
  entityId: string;
  factoryId?: string;
  /** Subset of actions to seed AIChat suggestions. */
  availableActions: Array<Pick<RowAction, 'id' | 'label' | 'aiHint'>>;
}

/**
 * Common action catalog. Concrete entity status-machines pick subsets from here
 * (see composables/useRowActions.ts). New actions go here, not inline at call site.
 */
export const COMMON_ACTIONS = {
  CONVERT_TO_PRODUCTION: {
    id: 'convert-to-production',
 icon: '',
    get label() { return t('common.row_actions.convert_to_production_303b4eb3b012'); },
    aiHint: '我要把这单转成生产',
  },
  CONVERT_TO_PURCHASE: {
    id: 'convert-to-purchase',
 icon: '',
    get label() { return t('common.row_actions.convert_to_purchase_38ad1a0c7d34'); },
    aiHint: '我要采购这些料',
  },
  CONVERT_TO_OUTSOURCE: {
    id: 'convert-to-outsource',
 icon: '',
    get label() { return t('common.row_actions.convert_to_outsource_a9b5e07f94db'); },
    aiHint: '我要找外购',
  },
  RETURN: { id: 'return', icon: '↩️', get label() { return t('common.row_actions.return_28ea9851fa65'); }, aiHint: '我要退这单' },
 TRANSFER: { id: 'transfer', icon: '', get label() { return t('common.row_actions.transfer_aa967b319af6'); }, aiHint: '我要调拨' },
 PRINT_PDF: { id: 'print-pdf', icon: '', get label() { return t('common.row_actions.print_pdf_230698262cef'); }, aiHint: '打印这单' },
 COPY: { id: 'copy', icon: '', get label() { return t('common.row_actions.copy_63d90d977348'); }, aiHint: '复制这单' },
 LOCK: { id: 'lock', icon: '', get label() { return t('common.row_actions.lock_ff9872a023e3'); }, aiHint: '锁住这单不让人改' },
 UNLOCK: { id: 'unlock', icon: '', get label() { return t('common.row_actions.unlock_70fba17fffb7'); }, aiHint: '解锁这单' },
 EDIT: { id: 'edit', icon: '️', get label() { return t('common.row_actions.edit_051836569928'); }, aiHint: '修改这单' },
 SUBMIT: { id: 'submit', icon: '', get label() { return t('common.row_actions.submit_034829aca81d'); }, aiHint: '提交审核' },
 SUBMIT_FOR_REVIEW: { id: 'submit-for-review', icon: '', get label() { return t('common.row_actions.submit_for_review_de050a2d9f81'); }, aiHint: '按审批配置自动判定这张销售单' },
 APPROVE: { id: 'approve', icon: '', get label() { return t('common.row_actions.approve_1e9f2561b7cf'); }, aiHint: '审批通过' },
  REJECT: {
    id: 'reject',
 icon: '',
    get label() { return t('common.row_actions.reject_089e6ed3f55f'); },
    danger: true,
    aiHint: '驳回这单',
  },
  UNDO_APPROVAL: {
    id: 'undo-approval',
    icon: '↩️',
    get label() { return t('common.row_actions.undo_approval_e975f9f0b213'); },
    danger: true,
    requiresConfirm: true,
    aiHint: '撤销这单的审批',
  },
  CANCEL: {
    id: 'cancel',
 icon: '',
    get label() { return t('common.row_actions.cancel_0428aab4b444'); },
    danger: true,
    requiresConfirm: true,
    aiHint: '取消这单',
  },
  DELETE: {
    id: 'delete',
 icon: '️',
    get label() { return t('common.row_actions.delete_2f9daa828907'); },
    danger: true,
    requiresConfirm: true,
    aiHint: '删除这条',
  },
  EDIT_PRICE: {
    id: 'edit-price',
 icon: '',
    get label() { return t('common.row_actions.edit_price_2f6fa8f5eee6'); },
    priceRelated: true,
    aiHint: '改这单的价格',
  },
  VIEW_PRICE_HISTORY: {
    id: 'view-price-history',
 icon: '',
    get label() { return t('common.row_actions.view_price_history_f3291ee1fe33'); },
    priceRelated: true,
    aiHint: '看这单价格历史',
    // 2026-05-18: GET /customer-price-history endpoint shipped (#860 follow-up),
    // PriceHistoryDialog wired in 成品库存视图. Other entityTypes (salesOrder PENDING_APPROVAL,
    // purchaseOrder SUBMITTED/PENDING_APPROVAL) still pending wiring.
  },
 VIEW_DETAIL: { id: 'view-detail', icon: '', get label() { return t('common.row_actions.view_detail_a748cc074f78'); }, aiHint: '看这单详情' },
  ADJUST_INVENTORY: {
    id: 'adjust-inventory',
    icon: '⚖️',
    get label() { return t('common.row_actions.adjust_inventory_b63c06715b87'); },
    requiresConfirm: false,
    aiHint: '手动调整这批次的可用库存数量',
  },
  VOID_BATCH: {
    id: 'void-batch',
    icon: '🚫',
    get label() { return t('common.row_actions.void_batch_cb4c8f5e70fb'); },
    danger: true,
    requiresConfirm: true,
    aiHint: '作废这个成品批次 (不可逆)',
  },
} as const satisfies Record<string, Omit<RowAction, never>>;

export type CommonActionId = (typeof COMMON_ACTIONS)[keyof typeof COMMON_ACTIONS]['id'];
