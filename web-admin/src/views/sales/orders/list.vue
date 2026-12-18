<script setup lang="ts">
import OrderQuantityField from '@/views/procurement/orders/OrderQuantityField.vue';
import { confirmPastDelivery, quantityIsValid } from '@/views/procurement/orders/orderEntryValidation';
import { defaultFinishedWarehouse, isGramSalesUnit, salesTaxRateIsValid } from './salesOrderEntryFields';
import { CompatAlert, CompatButton, CompatCol, CompatInput, CompatInputNumber, CompatRadioButton, CompatRadioGroup, CompatRow, CompatTag, CompatText, CompatTooltip } from '@/components/compat';

import { CompatDatePicker, CompatDialog, CompatForm, CompatFormItem, CompatOption, CompatSelect, CompatTable, CompatTableColumn } from '@/components/compat';
import { useCompatMessages } from '@/components/compat/messages';
const { ElMessage, ElMessageBox } = useCompatMessages();
import { useT } from '@/i18n-pilot/useT';
const { t, zh } = useT();

import { useAiEntryLink } from '@/composables/useAiEntryLink';
import { ref, computed, onMounted, onBeforeUnmount, watch } from 'vue';
import { SALES_PIN_MIN_WIDTH, salesColumnPinning } from './salesColumnPinning';
import { useRouter, useRoute } from 'vue-router';
import OrderDeliveryDatePicker from './components/OrderDeliveryDatePicker.vue';
const deliveryDatePicker = ref<InstanceType<typeof OrderDeliveryDatePicker>>();
import { useAuthStore } from '@/store/modules/auth';
import { usePermissionStore } from '@/store/modules/permission';
import { PAYABLE_STATUSES } from './salesOrderBillableStatus';
import { useBusinessMode } from '@/composables/useBusinessMode';
import { get, post, put, del } from '@/api/request';
import { getBusinessFileUrl } from '@/api/attachment';
import PrivateFilePreview from '@/components/attachment/PrivateFilePreview.vue';

import { showSingletonNotification } from '@/utils/singletonNotification';
import { Plus } from '@element-plus/icons-vue';
import CsDateField from '@/components/cs/CsDateField.vue';
import { badgeColor } from '@/utils/csBadge';
import type { CsTableColumn as TableColumn } from '@/types/csTable';
import AiEntryDrawer from '@/components/ai-entry/AiEntryDrawer.vue';
import AuditLogDrawer from '@/components/AuditLogDrawer.vue';
import { SALES_ORDER_CONFIG } from '@/components/ai-entry/types';
import { WorkflowBar } from '@/components/workflow';
import { useWorkflowStats } from '@/composables/useWorkflowStats';
import { getBucketPrimaryStatus, getBucketLabel } from '@/types/workflow';
import { formatAmount } from '@/utils/tableFormatters';
import { warehouseDisplayName } from '@/utils/warehouse';
import { resolveReferenceByName } from '@/utils/referenceResolver';
import {
  RowActionMenu,
  ViewModeSwitcher,
  GridView,
  KanbanView,
  TimelinePlaceholder,
  CalendarPlaceholder,
  ListColumnSelector,
  useBusinessTableColumns,
} from '@/components/list';
import { readVisibleColumnKeys } from '@/components/list/businessTableColumns';
// Sprint 6 W3-A — inline 3-chip link counter (文件 / 图片 / 合同).
import LinkChipCell from '@/components/list/LinkChipCell.vue';
import { useLinkChipCounts } from '@/composables/useLinkChipCounts';
import { MergePurchaseDialog } from '@/components/dialog';
// PR #872 (#860 follow-up) — 转发 / 分享链接 dialog.
import ForwardShareDialog from '@/components/dialog/ForwardShareDialog.vue';
// #1290 follow-up — 退货 dead-button fix: wire list-row "退货" action to the
// same CreateReturnOrderDialog already used by procurement/orders/list.vue +
// sales/shipments/list.vue (backend ReturnOrderController, 7 endpoints).
import CreateReturnOrderDialog from '@/components/dialog/CreateReturnOrderDialog.vue';
import request from '@/api/request';
import type { ViewMode } from '@/types/viewMode';
import { computeRowActions } from '@/composables/useRowActions';
import { safePrint } from '@/api/printApi';
import CanvasDynamicFields from '@/components/canvas/CanvasDynamicFields.vue';
import CanvasAwareWrapper from '@/components/canvas/CanvasAwareWrapper.vue';
import ConceptDisambiguationAlert from '@/components/common/ConceptDisambiguationAlert.vue';
import { getFinanceSummary, type FinanceSummary } from '@/api/smartbi/gold';
import { copySalesOrder } from '@/api/orderCopy';
import type { TableRow } from '@/types/api';
import type { RowAction } from '@/types/rowActions';
import { TableFooter } from '@/components/list';
import { useListSummary } from '@/composables/useListSummary';
import { formatSummaryForAI } from '@/utils/aiSummaryContext';
import type { ListSummaryRequest, SummaryStat } from '@/types/listSummary';
import { canonicalUnitCode, canonicalUnitCodeKeepingCount, mergeCanonicalUnitOptions, storageUnitCode } from '@/utils/unitPricing';
import { localizedUnit } from '@/utils/localizedUnit';
import { displayProductSpecification } from '@/utils/productSpecification';
import {
  canonicalSalesOrderItemPayload,
  packagingOptionsForUnit,
  packagingSelectionError,
} from './salesOrderUnitContract';
// 🔒 2026-09-02 Owner 裁定: 「销售订单行不再让人填单价(未税)」—— 复用 new.vue /
// OrderItemsEditor.vue 已用的同一套契约, 不新造第四份实现. initialTaxIncludedUnitPrice
// 用于「选产品/采纳协议价·记忆价」时把已知的未税价折算成含税初值; derivedUntaxedPriceOrNull
// 是含税→未税展示 + 提交口径的唯一算法, 税率未知时返回 null (调用方不许兜底成 0)。
import {
  derivedUntaxedPriceOrNull,
  initialTaxIncludedUnitPrice,
} from './salesOrderNewLineContract';
import { returnUnitOptions, type SalesReturnUnitSnapshot } from './salesReturnUnit';
import {
  MATERIAL_SUPPLY_MODE_OPTIONS,
  CUSTOMER_STOCK_FULFILLMENT_OPTIONS,
  SALES_PROCESSING_MODE_OPTIONS,
  materialSupplyModeLabel,
  newSalesOrderSupplyContract,
  processingModeLabel,
  suppliedMaterialsValidationError,
  customerMaterialCategoryLabel,
  supplyContractValidationError,
  type CustomerSuppliedMaterialRequirement,
  type CustomerStockFulfillmentMode,
  type MaterialSupplyMode,
  type SalesProcessingMode,
} from './salesOrderSupplyContract';
import {
  SALES_ORDER_LIFECYCLE_TABS,
  matchesSalesOrderListFilters,
  salesOrderLifecycleCounts,
  salesOrderPaymentStateOf,
  salesOrderPrimaryActionOf,
  salesOrderShipmentStateOf,
  type SalesOrderLifecycle,
  type SalesOrderPaymentState,
  type SalesOrderShipmentState,
} from './salesOrderListUx';
import { toDateString } from '@/utils/dateFormat';
import { createAutoFullChildShipment, isFullQuickDeliveryPlan } from './deliveryAutoChild';
import { buildQuickDeliveryItems, knownUnitPrice, withKnownUnitPrice } from './deliveryPricePayload';
import { allocationNoticeLines } from './shipmentAllocationNotices';

// Quick action dialogs
const deliveryDialogVisible = ref(false);
const deliveryForm = ref<Record<string, any>>({
  orderId: '', customerId: '', deliveryDate: '', items: [], notes: '',
  // 缺陷40: list 页「创建发货单」没有 detail.vue 那种全量/分批单选, 但仍需要 deliveryMethod +
  // trackingNumber 才能在覆盖全单时自动建子发运单 (isFullQuickDeliveryPlan)。默认物流配送,
  // 与 detail.vue 的默认值一致。
  deliveryMethod: 'LOGISTICS', trackingNumber: '',
});

const paymentDialogVisible = ref(false);
const paymentForm = ref({ orderId: '', counterpartyId: '', amount: 0, paymentMethod: 'BANK_TRANSFER', notes: '' });

// 转录行3650 — 多 SO 合并采购弹窗 (勾选多张 SO → 合并成一张采购单).
const mergePurchaseVisible = ref(false);
const mergePurchaseSos = ref<{ id: string; number: string; customer?: string }[]>([]);

const router = useRouter();
const route = useRoute();
const authStore = useAuthStore();
const permissionStore = usePermissionStore();
const { label } = useBusinessMode();
const factoryId = computed(() => authStore.factoryId);
// Apr 24 2026 P1-10: restaurant tenants 用 POS 账单, 无传统 B2B SO → 显提示代替空表混乱
const isRestaurantTenant = computed(() => authStore.factoryType === 'RESTAURANT');
const canWrite = computed(() => permissionStore.canWrite('sales'));

import { useSalesAmountVisibility } from '@/views/sales/useSalesAmountVisibility';
const canViewPrice = useSalesAmountVisibility();
// 财务写操作仍由 finance 权限控制；销售订单完成后系统自动生成开票待办。
const canWriteFinance = computed(() => permissionStore.canWrite('finance'));
// 开票待办在订单全部发货完成后自动生成；销售列表不再提供手工开票入口。
const FINANCE_WRITE_ACTIONS = new Set(['quick-payment']);
// W6（销售订单精简，DECISIONS 第十八节 / 迁移 P7）：默认 8–9 列。
// 固定列 订单编号、客户、订单状态、出库状态、收款状态、下一步 = 6，再加默认 3 个可选列 = 9（无看价权限时 8）。
// 其余列仍可在列选择器里加回，不删任何一列。
const salesColumnStorage = 'cretas:sales-orders:visible-columns:v2';
const SALES_DEFAULT_COLUMNS = [
  'productSummary',
  'orderDate',
  'totalAmount',
];
const {
  columns: salesColumnOptions,
  visibleKeys: salesVisibleColumns,
  isVisible: salesColumnVisible,
  reset: resetSalesColumns,
} = useBusinessTableColumns({
  storageKey: salesColumnStorage,
  columns: () => [
    { key: 'processingMode', label: t('sales.orders_list.label_c0c2e0296560') },
    { key: 'materialSupply', label: t('sales.orders_list.label_f2ae9e6b4870') },
    { key: 'salesperson', label: t('sales.orders_list.label_5403222964c4') },
    { key: 'orderDate', label: t('sales.orders_list.label_c0fe7b93ff48') },
    ...(canViewPrice.value
      ? [
          { key: 'totalAmount', label: t('sales.orders_list.label_89ba45487097') },
          { key: 'shippingFee', label: t('sales.orders_list.label_03b328540b0c') },
          { key: 'discountAmount', label: t('sales.orders_list.label_ec11d9abcf5a') },
          { key: 'commissionPreview', label: t('sales.orders_list.label_43781b5b1816') },
          { key: 'commissionRate', label: t('sales.orders_list.label_2597bfa1614b') },
        ]
      : []),
    { key: 'invoiceStatus', label: t('sales.orders_list.label_568d56759cba') },
    { key: 'productSummary', label: t('sales.orders_list.label_aea82737cc01') },
    { key: 'attachments', label: t('sales.orders_list.label_c7225dbf105e') },
  ],
  defaults: SALES_DEFAULT_COLUMNS,
  max: 6,
});

// The first render precedes the permission response. Restore the user's saved
// monetary columns once they become eligible, before the storage watcher runs.
watch(canViewPrice, (allowed) => {
  if (allowed) {
    salesVisibleColumns.value = readVisibleColumnKeys(
      salesColumnStorage, salesColumnOptions.value.map(column => column.key), SALES_DEFAULT_COLUMNS, 6,
    );
  }
}, { flush: 'sync' });

// T136 — 产品字典跳转权限门控: system 模块有访问权限才显示「去配置」按钮
// (fool-proof Rule 5: dead-end → next-action navigation, gated on permission)
const canAccessProducts = computed(() => permissionStore.canAccess('system'));

/**
 * T136 — 跳转到产品字典并带 _returnTo 参数，让用户配置完后可回到此页
 * @param productTypeId 可选，目前产品字典不支持直接定位到某产品，预留供未来使用
 */
function goConfigureProduct(_productTypeId?: string) {
  const returnTo = encodeURIComponent(route.fullPath);
  router.push(`/system/products?_returnTo=${returnTo}`);
}

// U-VIEW-1 (Sprint 4 Wave 2 Chat L) — view-mode switcher (5 modes).
// Persistence handled by ViewModeSwitcher via route.name + localStorage.
// W6：视图只留「表格｜看板」。
const SALES_VIEW_MODES: ViewMode[] = ['table', 'kanban'];
const viewMode = ref<ViewMode>('table');
const kanbanColumns = computed(() =>
  Object.entries(statusMap).map(([status, { labelKey }]) => ({ status, label: t(labelKey) }))
);

/**
 * 财务已批准的订单能不能取消: 本厂开了 sales.order.cancel_after_approval 且当前用户有权限 (后端判, 2026-11-11)。
 * 读不到就当不能 —— 不给一个必然 409 的按钮。
 */
const canCancelApproved = ref(false);
async function loadCancelPolicy() {
  if (!factoryId.value) return;
  try {
    const res = await get<{ canCancelApproved: boolean }>(`/${factoryId.value}/sales/orders/cancel-policy`);
    canCancelApproved.value = !!(res?.success && res.data?.canCancelApproved);
  } catch (error) {
    console.error('[SalesOrders] load cancel policy failed:', error);
    canCancelApproved.value = false;
  }
}

/** UX-A2: secondary-action dropdown ("操作 ▾") shown last in row toolbar. */
function rowActionsFor(row: TableRow) {
  const baseActions = computeRowActions(
    'salesOrder',
    { status: String(row.status || ''), id: String(row.id || '') },
    { canViewPrice: canViewPrice.value }
  );
  const status = String(row.status || '').toUpperCase();
  const secondaryActions: RowAction[] = [];

  if (canWrite.value && ['DRAFT', 'FINANCE_REJECTED'].includes(status)) {
    secondaryActions.push({ id: 'edit', icon: '✎', label: t('sales.orders_list.label_549bc603de67'), aiHint: '修改这张销售订单' });
  }
  if (['DRAFT', 'CONFIRMED'].includes(status) || (status === 'FINANCE_APPROVED' && canCancelApproved.value)) {
    secondaryActions.push({
      id: 'cancel', icon: '×', label: t('sales.orders_list.label_0428aab4b444'), danger: true,
      requiresConfirm: true, aiHint: '取消这张销售订单',
    });
  }
  if (PAYABLE_STATUSES.includes(status)) {
    secondaryActions.push({ id: 'quick-payment', icon: '¥', label: t('sales.orders_list.label_8a5cfc88d629'), priceRelated: true });
  }

  const primaryId = salesOrderPrimaryActionOf(row);
  const primaryDuplicates = new Set(
    primaryId === 'submit-review' ? ['submit', 'submit-for-review'] : []
  );
  const deduped = new Map<string, RowAction>();
  [...secondaryActions, ...baseActions]
    .filter((action) => action.id !== 'view-detail' && !primaryDuplicates.has(action.id))
    .filter((action) => !action.priceRelated || canViewPrice.value)
    .filter((action) => !FINANCE_WRITE_ACTIONS.has(action.id) || canWriteFinance.value)
    .forEach((action) => deduped.set(action.id, action));
  return [...deduped.values()];
}

// #1290 follow-up — 退货 dialog state. Mirrors procurement/orders/list.vue +
// sales/shipments/list.vue's wiring of the same CreateReturnOrderDialog
// component (backend ReturnOrderController). Previously the "退货" 更多-menu
// item for COMPLETED/PARTIAL_DELIVERED/SHIPPED rows had no case in
// handleRowActionClick and fell through to the generic info toast below —
// a dead button that looked real but sent no request. The real entry point
// this mirrors is sales/orders/detail.vue's "申请退货" button (openReturnDialog),
// which caps each line's return quantity at deliveredQuantity.
const returnDialogVisible = ref(false);
const returnDialogRow = ref<TableRow | null>(null);
const returnDialogItems = computed(() => {
  const row = returnDialogRow.value;
  if (!row || !Array.isArray(row.items)) return [];
  return (row.items as TableRow[]).map((it) => {
    const delivered = Number(it.deliveredQuantity) || 0;
    return {
      id: it.id,
      materialTypeId: null as string | null,
      productTypeId: it.productTypeId ? String(it.productTypeId) : null,
      itemName: String(it.productName || it.productTypeName || '-'),
      unitPrice: knownUnitPrice(it.unitPrice),
      unit: String(it.unit || ''),
      unitSnapshot: {
        sourceUnit: String(it.unit || ''),
        baseUnit: it.baseUnit || it.inventoryBaseUnitSnapshot || it.productBaseUnit,
        packagingSpecId: it.packagingSpecId || it.packagingSnapshotId,
        packagingFactor: Number(it.packagingFactor ?? it.packageToBaseFactorSnapshot),
      } satisfies SalesReturnUnitSnapshot,
      unitOptions: returnUnitOptions({
        sourceUnit: String(it.unit || ''),
        baseUnit: it.baseUnit || it.inventoryBaseUnitSnapshot || it.productBaseUnit,
        packagingSpecId: it.packagingSpecId || it.packagingSnapshotId,
        packagingFactor: Number(it.packagingFactor ?? it.packageToBaseFactorSnapshot),
      }),
      // Cap at delivered qty (can't refund what was never shipped) — same
      // rule as detail.vue's openReturnDialog.
      maxQuantity: delivered,
      batchNumber: it.batchNumber ? String(it.batchNumber) : null,
    };
  });
});
function openReturnDialog(row: TableRow): void {
  if (!Array.isArray(row.items) || row.items.length === 0) {
    ElMessage.warning(t('sales.orders_list.message_fdf9af86031e'));
    return;
  }
  if (!row.customerId) {
    ElMessage.warning(t('sales.orders_list.message_3c540c377cf0'));
    return;
  }
  returnDialogRow.value = row;
  returnDialogVisible.value = true;
}
function handleReturnSuccess(): void {
  returnDialogVisible.value = false;
  returnDialogRow.value = null;
  void loadData();
}

function handleRowActionClick(actionId: string, row: TableRow) {
  switch (actionId) {
    case 'view-detail': goDetail(String(row.id)); break;
    case 'edit': if (canWrite.value) handleEdit(row); break;
    case 'quick-payment': handleQuickPayment(row); break;
    // T131 Part 1 — 'approve' (DRAFT→CONFIRMED) 仍走 confirm；提交 OA 审批走独立的链式/单次路径。
    case 'approve': handleAction(String(row.id), 'confirm'); break;
    case 'submit': case 'submit-for-review':
      void handleSubmitForReviewRow(row); break;
    case 'cancel': handleAction(String(row.id), 'cancel'); break;
    case 'print-pdf': void safePrint('sales-order', factoryId.value, String(row.id), { fileName: `销售订单_${row.orderNumber || row.id}` }); break;
    case 'copy': void handleCopyOrder(row); break;
    case 'delete': void handleDeleteOrder(row); break;
    case 'return': openReturnDialog(row); break;
    case 'convert-to-production':
      ElMessage.info(t('sales.orders_list.message_d2e4d49a6cf6', { value1: String(row.orderNumber || row.id) }));
      void router.push({
        path: '/production/plans',
        query: { salesOrderId: String(row.id), action: 'create' },
      });
      break;
    // convert-to-purchase / edit-price were listed in rowActionsConfig with no
    // handler here (fell to the generic debug toast below — a real dead-menu
    // item, not the key-mismatch class but the same "menu promises an action
    // with no wiring" symptom). procurement/orders/list.vue has no query-param
    // prefill for a from-SO purchase flow yet, so route to the order detail
    // (same wayfinding pattern already used for edit-price/view-price-history
    // on the purchaseOrder side) rather than leave a dead click.
    case 'convert-to-purchase':
      ElMessage.info(t('sales.orders_list.message_d4f113d42ce7', { value1: String(row.orderNumber || row.id) }));
      goDetail(String(row.id));
      break;
    case 'edit-price':
      ElMessage.info(t('sales.orders_list.message_468f3cdb22f3', { value1: String(row.orderNumber || row.id) }));
      goDetail(String(row.id));
      break;
    default: ElMessage.warning(t('sales.orders_list.message_c90f01ece7d1', { value1: String(actionId) }));
  }
}

// #860 follow-up (2026-05-18): 复制销售订单 → 新草稿. 后端复用客户/品项/价格,
// 不复制审批/发货/收款状态. 错误由 axios interceptor sticky toast 显示.
async function handleCopyOrder(row: TableRow): Promise<void> {
  const orderNumber = String(row.orderNumber || row.id || '');
  try {
    await ElMessageBox.confirm(
      t('sales.orders_list.message_3b137ae08bd2', { value1: String(orderNumber) }),
      t('sales.orders_list.message_94d759c83ef4'),
      { confirmButtonText: t('sales.orders_list.confirmbuttontext_63d90d977348'), cancelButtonText: t('sales.orders_list.cancelbuttontext_2cd0f3be8738'), type: 'info' }
    );
  } catch {
    return; // 用户取消
  }
  const res = await copySalesOrder(factoryId.value, String(row.id));
  if (res?.success && res.data) {
    ElMessage.success(t('sales.orders_list.message_43bcef525fff', { value1: String(res.data.orderNumber) }));
    await loadData();
  }
}
// T129 Part 1 — 删除草稿销售订单 (软删除, 仅 DRAFT).
// Fool-proof Rule 2: confirm dialog carries 订单号 context.
// Fool-proof Rule 4: idempotent — backend 409 if non-DRAFT, handled as sticky error.
async function handleDeleteOrder(row: TableRow): Promise<void> {
  const orderNumber = String(row.orderNumber || row.id || '');
  try {
    await ElMessageBox.confirm(
      t('sales.orders_list.message_603e32fe2ed3', { value1: String(orderNumber) }),
      t('sales.orders_list.message_1dfe58237bbf'),
      { confirmButtonText: t('sales.orders_list.confirmbuttontext_2f9daa828907'), cancelButtonText: t('sales.orders_list.cancelbuttontext_2cd0f3be8738'), type: 'warning' }
    );
  } catch {
    return; // 用户取消
  }
  try {
    const res = await del(`/${factoryId.value}/sales/orders/${row.id}`);
    if (res?.success) {
      ElMessage.success(t('sales.orders_list.message_67b429257fbc', { value1: String(orderNumber) }));
      await loadData();
    } else {
      ElMessage({ message: res?.message || t('sales.orders_list.text_c228558cf257'), type: 'error', duration: 0, showClose: true });
    }
  } catch (e: unknown) {
    const msg = (e as { response?: { data?: { message?: string } } })?.response?.data?.message || t('sales.orders_list.text_c228558cf257');
    ElMessage({ message: msg, type: 'error', duration: 0, showClose: true });
  }
}
function openAiForRow(row: TableRow) {
  // Day 9: open existing AiEntryDrawer with row context. Drawer's seed-message
  // hook is owned by useAiChat — we surface the row id via console for now;
  // full availableActions surfacing waits on Track A AIChat schema.
  console.info('[RowAction AI]', { entityType: 'salesOrder', entityId: row.id, orderNumber: row.orderNumber });
  aiEntryVisible.value = true;
}

// U-NAV-1 业务流程图导航 (Sprint 2 Track G + FU Chat 3 bucket-filter)
const { stats: workflowStats, loading: workflowLoading } = useWorkflowStats(factoryId, 'sales');

// Sprint 6 W3-A — inline 3-chip 链接计数 (文件 / 图片 / 合同).
const { fetchLinkChipCounts, countsFor: linkCountsFor } =
  useLinkChipCounts(factoryId, 'SALES_ORDER');
function handleWorkflowNodeClick(nodeId: string) {
  const primary = getBucketPrimaryStatus('sales', nodeId);
  if (!primary) return;
  statusFilter.value = primary;
  activeLifecycle.value = 'all';
  shipmentFilter.value = 'all';
  paymentFilter.value = 'all';
  pagination.value.page = 1;
  loadData();
  ElMessage.success(t('sales.orders_list.message_690fda545265', { value1: String(getBucketLabel('sales', nodeId)) }));
}

const loading = ref(false);
const tableData = ref<TableRow[]>([]);
const pagination = ref({ page: 1, size: 10, total: 0 });
const statusFilter = ref('');

// T131 Part 1 (F5) — per-row 提审 loading. List 不能用单一共享 ref (多行可并发操作).
const submittingIds = ref<Set<string>>(new Set());

// T131 Part 3 — 多选批量操作 (table view only).
const selectedRows = ref<TableRow[]>([]);
const salesBatchMode = ref(false);
function toggleSalesBatchMode(): void {
  salesBatchMode.value = !salesBatchMode.value;
  if (!salesBatchMode.value) selectedRows.value = [];
}
const batchLoading = ref(false);
// 批量提审/确认/取消/删除各自的资格状态集合 (用于 bulk-bar 按钮可见/可用).
const BATCH_SUBMIT_STATUSES = ['DRAFT', 'CONFIRMED', 'FINANCE_REJECTED'];
const BATCH_CONFIRM_STATUSES = ['DRAFT'];
const BATCH_CANCEL_STATUSES = ['DRAFT', 'CONFIRMED'];
const BATCH_DELETE_STATUSES = ['DRAFT', 'FINANCE_REJECTED'];
// el-table type=selection 的 :selectable 用 (写权限 + 至少能进入某个批量操作的状态).
function canSelectRow(row: TableRow): boolean {
  if (!canWrite.value) return false;
  const status = String(row.status || '');
  return BATCH_SUBMIT_STATUSES.includes(status) || BATCH_CANCEL_STATUSES.includes(status);
}
function handleSelectionChange(rows: TableRow[]) {
  selectedRows.value = rows;
}
// bulk-bar 各按钮的可用性 (有任一选中行匹配该操作资格).
const hasBatchSubmittable = computed(() =>
  selectedRows.value.some((r) => BATCH_SUBMIT_STATUSES.includes(String(r.status || '')))
);
const hasBatchConfirmable = computed(() =>
  selectedRows.value.some((r) => BATCH_CONFIRM_STATUSES.includes(String(r.status || '')))
);
const hasBatchCancellable = computed(() =>
  selectedRows.value.some((r) => BATCH_CANCEL_STATUSES.includes(String(r.status || '')))
);
const hasBatchDeletable = computed(() =>
  selectedRows.value.some((r) => BATCH_DELETE_STATUSES.includes(String(r.status || '')))
);

const searchKeyword = ref('');
const dateRange = ref<[string, string] | null>(null);

// U-FOOTER-1: sticky summary stats
const summaryRequest = ref<ListSummaryRequest>({ filterConditions: {} });
const { summary: footerSummary, loading: footerLoading, refresh: refreshFooter } = useListSummary('salesOrder', summaryRequest);

const dialogVisible = ref(false);

// 一级分页只表达互斥订单生命周期；出库和收款是可组合的正交筛选维度。
const activeLifecycle = ref<SalesOrderLifecycle>('all');
const shipmentFilter = ref<SalesOrderShipmentState>('all');
const paymentFilter = ref<SalesOrderPaymentState>('all');
const lifecycleTabs = SALES_ORDER_LIFECYCLE_TABS;
const lifecycleCounts = computed(() => salesOrderLifecycleCounts(
  tableData.value.filter((row) => matchesSalesOrderListFilters(row, {
    lifecycle: 'all',
    shipment: shipmentFilter.value,
    payment: paymentFilter.value,
  }))
));
const hasClientSideFilters = computed(() =>
  activeLifecycle.value !== 'all'
  || shipmentFilter.value !== 'all'
  || paymentFilter.value !== 'all'
);

const filteredTableData = computed(() => {
  return tableData.value.filter((row) => matchesSalesOrderListFilters(row, {
    lifecycle: activeLifecycle.value,
    shipment: shipmentFilter.value,
    payment: paymentFilter.value,
  }));
});
const visibleOrderTotal = computed(() => hasClientSideFilters.value
  ? filteredTableData.value.length
  : pagination.value.total
);
const salesFooterStats = computed<SummaryStat[]>(() => {
  if (salesFooterLoading.value) return [];
  if (!hasLocalFooterCount.value) return footerSummary.value?.stats ?? [];

  return [{
    label: t('sales.orders_list.text_76e547a8fa54'),
    value: hasPageColumnFilters.value ? visibleRows.value.length : visibleOrderTotal.value,
    unit: t('sales.orders_list.text_f004f1d84cf9'),
    format: 'number',
  }];
});
const displayedTableData = computed(() => {
  if (!hasClientSideFilters.value) return filteredTableData.value;
  const start = (pagination.value.page - 1) * pagination.value.size;
  return filteredTableData.value.slice(start, start + pagination.value.size);
});

function lifecycleTabCount(key: SalesOrderLifecycle): number {
  return lifecycleCounts.value[key];
}

function shipmentStateLabel(row: TableRow): string {
  const state = salesOrderShipmentStateOf(row);
  return state === 'SHIPPED' ? t('sales.orders_list.text_64467b42acf7') : state === 'PARTIAL' ? t('sales.orders_list.text_1d53c5ee4419') : t('sales.orders_list.text_4fb381a37768');
}

function shipmentStateTagType(row: TableRow): 'success' | 'warning' | 'info' {
  const state = salesOrderShipmentStateOf(row);
  return state === 'SHIPPED' ? 'success' : state === 'PARTIAL' ? 'warning' : 'info';
}

function paymentStateLabel(row: TableRow): string {
  const state = salesOrderPaymentStateOf(row);
  return state === 'PAID' ? t('sales.orders_list.text_47bdb46b0bb1') : state === 'PARTIAL' ? t('sales.orders_list.text_31751632667a') : t('sales.orders_list.text_a787653501cb');
}

function paymentStateTagType(row: TableRow): 'success' | 'warning' | 'info' {
  const state = salesOrderPaymentStateOf(row);
  return state === 'PAID' ? 'success' : state === 'PARTIAL' ? 'warning' : 'info';
}

function orderItemsFor(row: TableRow): TableRow[] {
  return Array.isArray(row.items) ? row.items as TableRow[] : [];
}

function productSummaryFor(row: TableRow): string {
  const items = orderItemsFor(row);
  if (!items.length) return t('sales.orders_list.text_fdf8db7e9d24');
  const first = items[0];
  const name = String(first.productName || first.productTypeName || first.productTypeId || t('sales.orders_list.text_ea97d46ea6fd'));
  return items.length === 1 ? name : t('sales.orders_list.message_14e247e52b6e', { value1: String(name), value2: String(items.length) });
}

const openProductPopoverKey = ref('');
function productPopoverKey(row: TableRow): string {
  return String(row.id || row.orderNumber || '');
}
function showProductPopover(row: TableRow): void {
  openProductPopoverKey.value = productPopoverKey(row);
}
function hideProductPopover(row: TableRow): void {
  if (openProductPopoverKey.value === productPopoverKey(row)) openProductPopoverKey.value = '';
}

function primaryActionLabel(row: TableRow): string {
  if (!canWrite.value) return t('sales.orders_list.text_a748cc074f78');
  switch (salesOrderPrimaryActionOf(row)) {
    case 'submit-review': return String(row.status || '').toUpperCase() === 'FINANCE_REJECTED' ? t('sales.orders_list.text_24130c41807c') : t('sales.orders_list.text_034829aca81d');
    case 'view-review': return t('sales.orders_list.text_13c2799ecbdd');
    case 'create-delivery': return t('sales.orders_list.text_ab39e50b7364');
    case 'continue-delivery': return t('sales.orders_list.text_ed9ac0e53f0f');
    default: return t('sales.orders_list.text_a748cc074f78');
  }
}

async function handlePrimaryAction(row: TableRow): Promise<void> {
  if (!canWrite.value) {
    goDetail(String(row.id));
    return;
  }
  switch (salesOrderPrimaryActionOf(row)) {
    case 'submit-review':
      if (String(row.status || '').toUpperCase() === 'FINANCE_REJECTED') {
        await handleAction(String(row.id), 'resubmit');
      } else {
        await handleSubmitForReviewRow(row);
      }
      break;
    case 'view-review':
    case 'view-detail':
      goDetail(String(row.id));
      break;
    case 'create-delivery':
    case 'continue-delivery':
      await handleQuickDelivery(row);
      break;
  }
}

interface OrderItem {
  productTypeId: string;
  quantity: number;
  unit: string;
  // 🔒 2026-09-02 Owner 裁定: unitPrice 存储口径不变 (仍是未税, 见
  // SalesOrderItem.getLineAmount()) —— 但它不再是用户直接填的字段, 而是由
  // taxIncludedUnitPrice + taxRate 实时反算 (recalculateUnitPrice), 只在提交/毛利
  // 红线校验时读取。⛔ 不要在模板里给它接 v-model。
  unitPrice: number;
  // 仅供界面录入含税单价; 提交仍是后端既有的未税 unitPrice, 由此值与 taxRate 实时反算
  // (与 OrderItemsEditor.vue / new.vue 同一条契约, 复用 salesOrderNewLineContract.ts)。
  taxIncludedUnitPrice?: number;
  taxRate: number;
  specification?: string;
  boxQuantity?: number | null;
  packagingSpecId?: string;
  packagingSpecName?: string;
  packagingUnit?: string;
  packagingBaseUnit?: string;
  packagingFactor?: number;
  packagingLoadError?: boolean;
  packagingSpecs?: Array<{
    id: string;
    name: string;
    packageUnit: string;
    baseUnit: string;
    conversionFactor: number;
    defaultSpec: boolean;
    active: boolean;
  }>;
  // T4-D1 (issue #525): source warehouse code per line. Persists to sales_order_items.source_warehouse_code.
  // Optional/empty for legacy rows + drafts. UI label via utils/warehouse.ts:warehouseDisplayLabel.
  sourceWarehouseCode?: string;
  // Sprint 4 W2 S-PRICE-1 (R1) — 上次成交价 hint, 不入库 (仅 UI). 由 onProductSelect 异步填.
  priceMemoryHint?: { unitPrice: number; sourceOrderNumber: string; orderDate: string } | null;
  // Issue #793 — 客户协议价 hint, 不入库 (仅 UI). 由 onProductSelect 异步填.
  // source: 'CUSTOMER' (客户专属, 会自动覆盖 unitPrice) | 'GLOBAL' (全局价, 仅提示)
  contractPriceHint?: { price: number; source: string; priceListName: string } | null;
}

const packagingRequestSequence = new WeakMap<OrderItem, number>();

const form = ref({
  customerId: '',
  processingMode: 'STANDARD_SALE' as SalesProcessingMode | '',
  materialSupplyMode: 'FACTORY_SUPPLIED' as MaterialSupplyMode | '',
  customerStockFulfillmentMode: 'ORDER_DRIVEN' as CustomerStockFulfillmentMode,
  requiredDeliveryDate: '',
  deliveryAddress: '',
  remark: '',
  salesperson: '',
  shippingIncluded: false,
  shippingFee: 0,
  extraFees: [] as Array<{ name: string; amount: number; remark: string }>,
  suppliedMaterials: [] as CustomerSuppliedMaterialRequirement[],
  items: [{ productTypeId: '', quantity: 0, unit: '份', unitPrice: 0, taxIncludedUnitPrice: 0, taxRate: 13 }] as OrderItem[],
  contractFileUrl: '' as string | null,
  contractFileName: '' as string | null,
  customFields: {} as TableRow,
  version: null as number | null,  // optimistic lock — server returns 409 on stale
});

// P1-7 合同附件上传 (v1 §2.4.3, 2257s)
async function handleContractUpload(options: { file: File }) {
  if (!factoryId.value) return;
  const fd = new FormData();
  fd.append('file', options.file);
  try {
    const token = localStorage.getItem('cretas_access_token') || '';
    const res = await fetch(`/api/mobile/${factoryId.value}/upload/contract`, {
      method: 'POST',
      headers: token ? { Authorization: `Bearer ${token}` } : {},
      body: fd,
    });
    const json = await res.json();
    if (json.success && json.data) {
      form.value.contractFileUrl = json.data.url;
      form.value.contractFileName = json.data.fileName || options.file.name;
      ElMessage.success(t('sales.orders_list.message_2a497de7292c', { value1: String(options.file.name) }));
    } else {
      ElMessage.error(json.message || t('sales.orders_list.message_5c898f54a3b3'));
    }
  } catch { /* axios interceptor already displayed error toast */ }
}

function clearContract() {
  form.value.contractFileUrl = '';
  form.value.contractFileName = '';
}
const customers = ref<TableRow[]>([]);
const products = ref<TableRow[]>([]);
// 销售订单商品下拉只接受后端 /sellable 返回的成品/半成品；原料只能进入 suppliedMaterials。
const materialIdSet = computed(() => new Set<string>());
const sellableOptions = computed<TableRow[]>(() => products.value);
const salesEmployees = ref<TableRow[]>([]);
const suppliedMaterialOptions = ref<TableRow[]>([]);

async function loadSuppliedMaterialOptions() {
  if (!factoryId.value) return;
  try {
    const res = await get(`/${factoryId.value}/raw-material-types/active`);
    suppliedMaterialOptions.value = Array.isArray(res.data)
      ? res.data
      : Array.isArray((res.data as TableRow | undefined)?.content)
        ? ((res.data as TableRow).content as TableRow[])
        : [];
  } catch {
    suppliedMaterialOptions.value = [];
    ElMessage.error(t('sales.orders_list.message_daa47b5030d0'));
  }
}

function addSuppliedMaterial() {
  form.value.suppliedMaterials.push({
    materialTypeId: '',
    materialName: '',
    expectedQuantity: 0,
    unit: '',
    expectedArrivalAt: '',
    targetWarehouseId: '',
  });
}

function removeSuppliedMaterial(index: number) {
  form.value.suppliedMaterials.splice(index, 1);
}

function onSuppliedMaterialSelect(row: CustomerSuppliedMaterialRequirement) {
  const material = suppliedMaterialOptions.value.find((candidate) => String(candidate.id) === row.materialTypeId);
  row.materialName = String(material?.name || '');
  // KeepingCount: 物料字典里 只/个 是真实计量单位, 普通 canonicalUnitCode 会并成 pcs。
  row.unit = canonicalUnitCodeKeepingCount(material?.unit || material?.measurementUnit || '');
}

function suppliedMaterialCategory(row: CustomerSuppliedMaterialRequirement | TableRow): string {
  const materialTypeId = 'materialTypeId' in row ? row.materialTypeId : row.id;
  const option = suppliedMaterialOptions.value.find((candidate) => String(candidate.id) === String(materialTypeId));
  const mainCategory = 'mainCategory' in row ? row.mainCategory : undefined;
  return customerMaterialCategoryLabel(
    mainCategory || option?.mainCategory,
    row.category || option?.category,
  );
}

function onProcessingModeChange() {
  if (form.value.processingMode === 'STANDARD_SALE'
    && form.value.materialSupplyMode === 'CUSTOMER_SUPPLIED') {
    form.value.materialSupplyMode = 'FACTORY_SUPPLIED';
    form.value.suppliedMaterials = [];
  }
  if (form.value.processingMode !== 'TOLL_PROCESSING') {
    form.value.customerStockFulfillmentMode = 'ORDER_DRIVEN';
  }
}

function onMaterialSupplyModeChange() {
  if (form.value.materialSupplyMode !== 'CUSTOMER_SUPPLIED') {
    form.value.suppliedMaterials = [];
    form.value.customerStockFulfillmentMode = 'ORDER_DRIVEN';
  } else if (form.value.suppliedMaterials.length === 0) {
    addSuppliedMaterial();
  }
}

function onCustomerStockFulfillmentModeChange() {
  if (form.value.customerStockFulfillmentMode === 'PRESTOCKED') {
    form.value.suppliedMaterials = [];
  } else if (form.value.processingMode === 'TOLL_PROCESSING'
    && form.value.materialSupplyMode === 'CUSTOMER_SUPPLIED'
    && form.value.suppliedMaterials.length === 0) {
    addSuppliedMaterial();
  }
}

function suppliedMaterialsPayload(): CustomerSuppliedMaterialRequirement[] {
  return form.value.processingMode === 'TOLL_PROCESSING'
    && form.value.materialSupplyMode === 'CUSTOMER_SUPPLIED'
    && form.value.customerStockFulfillmentMode === 'ORDER_DRIVEN'
    ? form.value.suppliedMaterials.map((row) => {
        const { category: _category, mainCategory: _mainCategory, ...payload } = row;
        return {
          ...payload,
          // 🔴 2026-08-18: 与订单明细同一条判据 —— row.unit 是【前端内部比较键】
          // (onSuppliedMaterialSelect / handleEdit 用 canonicalUnitCodeKeepingCount 存进去的,
          // 物料字典里的「盒」在这里是 `box`)。请求体必须带用户看到的那个字。
          unit: storageUnitCode(row.unit),
          expectedArrivalAt: row.expectedArrivalAt.length === 10
            ? `${row.expectedArrivalAt}T00:00:00`
            : row.expectedArrivalAt.slice(0, 19),
        };
      })
    : [];
}

// 2026-07-02 fix (LIUSHANMEN "同仓库多名字"): 来源仓库下拉之前是硬编码
// "总仓 (WH-LOG)" / "线边仓 (WH-WKS)" 两个选项 — 客户在仓库配置里改了 DB name
// 之后这里仍然显示旧硬编码名字。改为加载真实仓库列表, DB name 为准；
// 加载失败/为空时才 fallback 回旧的两个硬编码选项。
const warehouseList = ref<TableRow[]>([]);
async function loadWarehouses() {
  if (!factoryId.value) return;
  try {
    const res = await get(`/${factoryId.value}/factory/warehouses`, { _silent: true } as never);
    warehouseList.value = Array.isArray(res?.data) ? res.data.filter((w: TableRow) => w.isActive !== false) : [];
  } catch { warehouseList.value = []; }
}
const LEGACY_WAREHOUSE_OPTIONS = computed(() => [
  { label: t('sales.orders_list.label_e6d4fe7765f6'), value: 'WH-LOG' },
  { label: t('sales.orders_list.label_b152432ec5be'), value: 'WH-WKS' },
]);
const warehouseSelectOptions = computed(() => {
  if (!warehouseList.value.length) return LEGACY_WAREHOUSE_OPTIONS.value;
  return warehouseList.value.map((w) => ({
    label: `${warehouseDisplayName(String(w.name || ''), String(w.code || ''))} (${w.code})`,
    value: String(w.code || ''),
  }));
});

const productCategoryLabels: Record<string, string> = {
  get FINISHED_PRODUCT() { return t('sales.orders_list.text_55bf161cae0a'); },
  get RAW_MATERIAL() { return t('sales.orders_list.text_e63280c7ebcc'); },
  get PACKAGING() { return t('sales.orders_list.text_1837b3d86062'); },
  get SEASONING() { return t('sales.orders_list.text_7d2b76daa4c3'); },
  get CUSTOMER_MATERIAL() { return t('sales.orders_list.text_ec84d8cba196'); },
  get CONTRACT_MANUFACTURING() { return t('sales.orders_list.text_49b9e8d3b9ba'); },
};

function textPart(value: unknown): string {
  return typeof value === 'string' ? value.trim() : '';
}

function productCategoryLabel(product: TableRow): string {
  const code = textPart(product.productCategory) || textPart(product.category);
  return productCategoryLabels[code] || code;
}

function productOptionLabel(product: TableRow): string {
  return [
    textPart(product.code),
    textPart(product.name) || textPart(product.productName),
    // 规格串里的英文单位码翻成中文 —— 与 SKU 管理页同一条口径, 别一处翻一处不翻。
    displayProductSpecification(textPart(product.specification) || textPart(product.packageSpec)),
    product.__isMaterial ? t('sales.orders_list.message_cebbb472f096', { value1: String(textPart(product.category) || t('sales.orders_list.text_54b89f901274')) }) : productCategoryLabel(product),
  ].filter(Boolean).join(' / ');
}

// Only a recognized finished warehouse can be prefilled on a new finished-product row.
const warehouseMemoryKey = computed(
  () => `cretas_so_last_warehouse_${authStore.user?.id ?? 'anon'}`
);
function getRememberedWarehouse(): string {
  try {
    return defaultFinishedWarehouse(warehouseList.value, localStorage.getItem(warehouseMemoryKey.value) || '');
  } catch {
    return defaultFinishedWarehouse(warehouseList.value);
  }
}
function rememberWarehouse(code: string) {
  // 只在用户主动选择时持久化 (template @change 调用), 不在程序赋值时触发.
  if (!code) return;
  try {
    localStorage.setItem(warehouseMemoryKey.value, code);
  } catch { /* localStorage 不可用 — 记忆是 nice-to-have, 不阻塞 */ }
}

// T130 Feature C+D — 统一空明细行工厂. 单位默认 '份' (D: 份=下单主单位),
// 来源仓库取操作员记忆 (C). addItem / ensureTrailingEmptyRow / handleEdit / openCreateDialog 全走这里.
function emptyOrderItem(): OrderItem {
  return {
    productTypeId: '',
    quantity: 0,
    unit: '份',
    unitPrice: 0,
    taxIncludedUnitPrice: 0,
    taxRate: 13,
    specification: '',
    boxQuantity: null,
    packagingSpecId: '',
    packagingSpecs: [],
    packagingLoadError: false,
    sourceWarehouseCode: '',
    priceMemoryHint: null,
    contractPriceHint: null,
  };
}

// T130 Feature A — 自动加行: 保证末尾恰有一个空行 (无 productTypeId) 供继续录入.
// 去重多余的尾部空行 (product-clear 后不累积), 若末行已填则追加一个新空行.
function ensureTrailingEmptyRow() {
  const items = form.value.items;
  // 移除中间出现的"全空"行只在末尾保留一个 — 这里仅处理末尾: 砍掉多余的尾部空行.
  while (
    items.length > 1 &&
    !items[items.length - 1].productTypeId &&
    !items[items.length - 2].productTypeId
  ) {
    items.pop();
  }
  const last = items[items.length - 1];
  if (!last || last.productTypeId) {
    items.push(emptyOrderItem());
  }
}

// T130 Feature A — 提交时只取已选产品的行, 忽略末尾空行 (不入 payload).
function getSubmittableItems(): OrderItem[] {
  return form.value.items.filter((i) => Boolean(i.productTypeId));
}

// T130 Feature B — 业务员是否被用户手动改过 (改过则不再自动预填覆盖).
const salespersonTouched = ref(false);

// T130 Feature D6 — 下单数量列的 el-input-number ref 集合, 供 Tab 跨行跳转.
const quantityRefs = ref<Array<{ focus: () => void } | null>>([]);

const statusMap: Record<string, { labelKey: string; type: string }> = {
  DRAFT: { labelKey: 'sales.orders_list.label_2a2fd29bd27a', type: 'info' },
  CONFIRMED: { labelKey: 'sales.orders_list.label_d56a511f498f', type: '' },
  PENDING_FINANCE_REVIEW: { labelKey: 'sales.orders_list.label_8c69abe78f72', type: 'warning' },
  FINANCE_APPROVED: { labelKey: 'sales.orders_list.label_1e8bd5729cd8', type: 'success' },
  FINANCE_REJECTED: { labelKey: 'sales.orders_list.label_cc58efa15041', type: 'danger' },
  PROCESSING: { labelKey: 'sales.orders_list.label_694b71bc8013', type: 'warning' },
  PARTIAL_DELIVERED: { labelKey: 'sales.orders_list.label_ec28c4c8704a', type: 'warning' },
  COMPLETED: { labelKey: 'sales.orders_list.label_f28461bb49c8', type: 'success' },
  CANCELLED: { labelKey: 'sales.orders_list.label_a37778f17c5f', type: 'danger' },
  SHORT_CLOSED: { labelKey: 'sales.orders_list.label_458b3d69003c', type: 'info' },
};

const processingModeFilters = SALES_PROCESSING_MODE_OPTIONS.map(({ value, label }) => ({ value, text: label }));
const materialSupplyModeFilters = MATERIAL_SUPPLY_MODE_OPTIONS.map(({ value, label }) => ({ value, text: label }));
const invoiceStatusFilters = [
  { value: 'NOT_INVOICED', get text() { return t('sales.orders_list.text_199ce577ba63'); } },
  { value: 'PARTIAL_INVOICED', get text() { return t('sales.orders_list.text_5e328cbfaf08'); } },
  { value: 'FULLY_INVOICED', get text() { return t('sales.orders_list.text_6dcfa5deeb48'); } },
];
const salesStatusFilters = computed(() => Object.entries(statusMap).map(([value, config]) => ({
  value,
  text: t(config.labelKey),
})));

function salesStatusLabel(status: string): string {
  const key = statusMap[status]?.labelKey;
  return key ? t(key) : '';
}

function filterSalesColumn(value: unknown, row: TableRow, column: { property?: string }): boolean {
  const property = column.property;
  if (!property) return false;
  return String(row[property as keyof TableRow] ?? '') === String(value);
}

function compareText(left: unknown, right: unknown): number {
  return String(left ?? '').localeCompare(String(right ?? ''), 'zh-CN', { numeric: true });
}

function compareCustomer(left: TableRow, right: TableRow): number {
  return compareText(
    left.customerName || left.customer?.name || left.customerId,
    right.customerName || right.customer?.name || right.customerId,
  );
}

// ── Nuxt UI 版列表: 选项 / 列定义 / 排序 / 展开 / 勾选 ──────────────────────────────
type SelectItem = { label: string; value: string };
const lifecycleItems = computed<{ label: string; value: SalesOrderLifecycle }[]>(() =>
  lifecycleTabs.map((tab) => ({ label: `${tab.label}（${lifecycleTabCount(tab.key)}）`, value: tab.key })),
);
const SHIPMENT_FILTER_ITEMS = computed<{ label: string; value: SalesOrderShipmentState }[]>(() => [
  { label: t('sales.orders_list.label_117c2289a030'), value: 'all' },
  { label: t('sales.orders_list.label_4fb381a37768'), value: 'UNSHIPPED' },
  { label: t('sales.orders_list.label_1d53c5ee4419'), value: 'PARTIAL' },
  { label: t('sales.orders_list.label_64467b42acf7'), value: 'SHIPPED' },
]);
const PAYMENT_FILTER_ITEMS = computed<{ label: string; value: SalesOrderPaymentState }[]>(() => [
  { label: t('sales.orders_list.label_59120819b760'), value: 'all' },
  { label: t('sales.orders_list.label_a787653501cb'), value: 'UNPAID' },
  { label: t('sales.orders_list.label_31751632667a'), value: 'PARTIAL' },
  { label: t('sales.orders_list.label_47bdb46b0bb1'), value: 'PAID' },
]);
const PAGE_SIZE_ITEMS = computed(() => [10, 20, 50].map((n) => ({ label: t('sales.orders_list.message_267bca123794', { value1: String(n) }), value: n })));
const DELIVERY_METHOD_ITEMS = computed(() => [
  { label: t('sales.orders_list.label_a9f48dcc47d2'), value: 'LOGISTICS' },
  { label: t('sales.orders_list.label_06a9874bf767'), value: 'SELF_DELIVERY' },
  { label: t('sales.orders_list.label_c7dc8c393179'), value: 'SELF_PICKUP' },
]);
const PAYMENT_METHOD_ITEMS = computed<SelectItem[]>(() => [
  { label: t('sales.orders_list.label_597b930d5c89'), value: 'BANK_TRANSFER' },
  { label: t('sales.orders_list.label_118f18e68405'), value: 'CASH' },
  { label: t('sales.orders_list.label_5bc99e270d61'), value: 'CHECK' },
]);

// 原 el-table 表头筛选 → 工具栏下拉: 只筛当前已加载的这一页, 不改分页总数 (与旧行为一致)。
const columnFilters = ref({ processingMode: 'all', materialSupplyMode: 'all', invoiceStatus: 'all', status: 'all' });
const hasPageColumnFilters = computed(() => Object.values(columnFilters.value).some(value => value !== 'all'));
const hasLocalFooterCount = computed(() => hasClientSideFilters.value || hasPageColumnFilters.value);
const salesFooterLoading = computed(() => loading.value || (!hasLocalFooterCount.value && footerLoading.value));
const processingModeFilterItems = computed<SelectItem[]>(() => [{ label: t('sales.orders_list.label_bc42eb1fd3c0'), value: 'all' }, ...processingModeFilters.map((f) => ({ label: f.text, value: f.value }))]);
const materialSupplyFilterItems = computed<SelectItem[]>(() => [{ label: t('sales.orders_list.label_4a26d97a1862'), value: 'all' }, ...materialSupplyModeFilters.map((f) => ({ label: f.text, value: f.value }))]);
const invoiceStatusFilterItems = computed<SelectItem[]>(() => [{ label: t('sales.orders_list.label_656549bf3ef5'), value: 'all' }, ...invoiceStatusFilters.map((f) => ({ label: f.text, value: f.value }))]);
const orderStatusFilterItems = computed<SelectItem[]>(() => [{ label: t('sales.orders_list.label_a283d9166be0'), value: 'all' }, ...salesStatusFilters.value.map((f) => ({ label: f.text, value: f.value }))]);
const visibleRows = computed<TableRow[]>(() => {
  const f = columnFilters.value;
  return displayedTableData.value.filter((row) =>
    (f.processingMode === 'all' || String(row.processingMode ?? '') === f.processingMode)
    && (f.materialSupplyMode === 'all' || String(row.materialSupplyMode ?? '') === f.materialSupplyMode)
    && (f.invoiceStatus === 'all' || String(row.invoiceStatus ?? '') === f.invoiceStatus)
    && (f.status === 'all' || String(row.status ?? '') === f.status),
  );
});

function orderStatusColor(status: unknown) {
  // statusMap 里 type 为 '' 的是默认蓝(已确认), 在 Nuxt UI 里落到 primary
  return badgeColor((statusMap[String(status ?? '')]?.type || 'primary') as Parameters<typeof badgeColor>[0]);
}
function customerNameOf(row: TableRow): string {
  return String(row.customerName || row.customer?.name || row.customerId || '—');
}
function productDetailTitle(row: TableRow): string {
  const items = orderItemsFor(row);
  if (!items.length) return t('sales.orders_list.text_fdf8db7e9d24');
  return items
    .map((item) => `${item.productName || item.productTypeName || item.productTypeId || t('sales.orders_list.text_ea97d46ea6fd')} · ${Number(item.quantity || 0)} ${localizedUnit(item.unit || '')}`)
    .join('\n');
}
function orderRowId(row: TableRow, index: number): string {
  return String(row.id ?? row.orderNumber ?? index);
}

const SORTABLE_COLUMN_LABELS: Record<string, string> = {
  get orderNumber() { return t('sales.orders_list.text_fbcefbb4c11a'); }, get customer() { return t('sales.orders_list.text_ad4af312dbc2'); }, get processingMode() { return t('sales.orders_list.text_c0c2e0296560'); }, get materialSupply() { return t('sales.orders_list.text_f2ae9e6b4870'); }, get salesperson() { return t('sales.orders_list.text_5403222964c4'); },
  get orderDate() { return t('sales.orders_list.text_c0fe7b93ff48'); }, get totalAmount() { return t('sales.orders_list.text_89ba45487097'); }, get shippingFee() { return t('sales.orders_list.text_03b328540b0c'); }, get discountAmount() { return t('sales.orders_list.text_ec11d9abcf5a'); }, get invoiceStatus() { return t('sales.orders_list.text_568d56759cba'); },
  get commissionPreview() { return t('sales.orders_list.text_e10df11183f4'); }, get commissionRatePct() { return t('sales.orders_list.text_2597bfa1614b'); }, get status() { return t('sales.orders_list.text_dd27be078659'); },
};
const SORTABLE_COLUMN_IDS = Object.keys(SORTABLE_COLUMN_LABELS);
const sorting = ref<{ id: string; desc: boolean }[]>([]);
const expanded = ref<Record<string, boolean>>({});
const viewportWidth = ref(typeof window === 'undefined' ? SALES_PIN_MIN_WIDTH : window.innerWidth);
const onSalesResize = () => { viewportWidth.value = window.innerWidth; };
onMounted(() => window.addEventListener('resize', onSalesResize));
onBeforeUnmount(() => window.removeEventListener('resize', onSalesResize));
const columnPinning = computed({
  get: () => salesColumnPinning(viewportWidth.value),
  set: () => { /* 固定列由视口宽度决定，不接受表格回写 */ },
});

const R = { class: { th: 'text-right', td: 'text-right' } };
const sortText = (a: { getValue: (id: string) => unknown }, b: { getValue: (id: string) => unknown }, id: string) =>
  compareText(a.getValue(id), b.getValue(id));
const salesTableColumns = computed<TableColumn<TableRow>[]>(() => {
  const price = canViewPrice.value;
  const vis = salesColumnVisible;
  const cols: (TableColumn<TableRow> | false)[] = [
    salesBatchMode.value && { id: 'select' },
    { id: 'expand' },
    { id: 'orderNumber', accessorKey: 'orderNumber', header: t('sales.orders_list.text_fbcefbb4c11a'), sortingFn: sortText },
    { id: 'customer', accessorFn: customerNameOf, header: t('sales.orders_list.text_ad4af312dbc2'), sortingFn: sortText },
    vis('productSummary') && { id: 'productSummary', header: t('sales.orders_list.text_aea82737cc01'), enableSorting: false },
    vis('processingMode') && { id: 'processingMode', accessorFn: (r) => processingModeLabel(r.processingMode), header: t('sales.orders_list.text_c0c2e0296560'), sortingFn: sortText },
    vis('materialSupply') && { id: 'materialSupply', accessorFn: (r) => String(r.materialSupplyMode ?? ''), header: t('sales.orders_list.text_f2ae9e6b4870'), sortingFn: sortText },
    vis('salesperson') && { id: 'salesperson', accessorKey: 'salesperson', header: t('sales.orders_list.text_5403222964c4'), sortingFn: sortText },
    vis('orderDate') && { id: 'orderDate', accessorKey: 'orderDate', header: t('sales.orders_list.text_c0fe7b93ff48'), sortingFn: sortText },
    price && vis('totalAmount') && { id: 'totalAmount', accessorFn: (r) => (r.totalAmount == null ? null : Number(r.totalAmount)), header: t('sales.orders_list.text_89ba45487097'), meta: R },
    price && vis('shippingFee') && { id: 'shippingFee', accessorFn: (r) => Number(r.shippingFee || 0), header: t('sales.orders_list.text_03b328540b0c'), meta: R },
    price && vis('discountAmount') && { id: 'discountAmount', accessorFn: (r) => Number(r.discountAmount || 0), header: t('sales.orders_list.text_ec11d9abcf5a'), meta: R },
    vis('invoiceStatus') && { id: 'invoiceStatus', accessorFn: (r) => String(r.invoiceStatus ?? ''), header: t('sales.orders_list.text_568d56759cba'), sortingFn: sortText },
    price && vis('commissionPreview') && { id: 'commissionPreview', accessorFn: (r) => (r.commissionPreview == null ? null : Number(r.commissionPreview)), header: t('sales.orders_list.text_e10df11183f4'), meta: R },
    price && vis('commissionRate') && { id: 'commissionRatePct', accessorFn: (r) => (r.commissionRatePct == null ? null : Number(r.commissionRatePct)), header: t('sales.orders_list.text_2597bfa1614b'), meta: R },
    { id: 'status', accessorFn: (r) => {
      const key = statusMap[String(r.status ?? '')]?.labelKey;
      return key ? zh(key) : '';
    }, header: t('sales.orders_list.text_dd27be078659'), sortingFn: sortText },
    { id: 'shipment', header: t('sales.orders_list.text_8773900415a5'), enableSorting: false },
    { id: 'payment', header: t('sales.orders_list.text_935b420fa94c'), enableSorting: false },
    vis('attachments') && { id: 'attachments', header: t('sales.orders_list.text_c7225dbf105e'), enableSorting: false },
    { id: 'actions', header: t('sales.orders_list.text_acfc4e74a650'), enableSorting: false, meta: { class: { th: 'text-center', td: 'text-center' } } },
  ];
  return cols.filter((c): c is TableColumn<TableRow> => c !== false);
});

// 批量勾选 (原 el-table type=selection): 只有 canSelectRow 通过的行可勾; 勾选结果写回 selectedRows。
const selectableRows = computed(() => visibleRows.value.filter(canSelectRow));
const allSelectableChecked = computed(() =>
  selectableRows.value.length > 0 && selectableRows.value.every((r) => isRowChecked(r)),
);
function isRowChecked(row: TableRow): boolean {
  return selectedRows.value.some((r) => r.id === row.id);
}
function toggleRowChecked(row: TableRow, checked: boolean): void {
  if (!canSelectRow(row)) return;
  const rest = selectedRows.value.filter((r) => r.id !== row.id);
  handleSelectionChange(checked ? [...rest, row] : rest);
}
function toggleAllSelectable(checked: boolean): void {
  const ids = new Set(selectableRows.value.map((r) => r.id));
  const rest = selectedRows.value.filter((r) => !ids.has(r.id));
  handleSelectionChange(checked ? [...rest, ...selectableRows.value] : rest);
}

// D13: Dirty form guard — warn user before leaving with unsaved changes
const isDirty = ref(false);
watch(dialogVisible, (val) => { isDirty.value = val; });
function handleBeforeUnload(e: BeforeUnloadEvent) {
  if (isDirty.value) { e.preventDefault(); e.returnValue = ''; }
}
// v1.2 Week 9: POS summary card — hides auto when Silver has no data (manufacturing tenants).
// Tries YTD first, falls back to last calendar year when YTD is empty so restaurant tenants
// whose POS feed is seeded with historical data still see a non-empty demo.
const goldSummary = ref<FinanceSummary | null>(null);
const goldSummaryRangeLabel = ref<string>('');
async function loadGoldSummary() {
  if (!isRestaurantTenant.value || !factoryId.value || authStore.isFactoryViewReadOnly) return;
  const year = new Date().getFullYear();
  const today = toDateString(new Date());
  const ranges: Array<{ start: string; end: string; label: string }> = [
    { start: `${year}-01-01`, end: today, label: `${year} YTD` },
    { start: `${year - 1}-01-01`, end: `${year - 1}-12-31`, label: t('sales.orders_list.message_67b424bf0f79', { value1: String(year - 1) }) },
  ];
  for (const rng of ranges) {
    try {
      const r = await getFinanceSummary({
        factoryId: factoryId.value, startDate: rng.start, endDate: rng.end, topNStores: 3,
      });
      if (r && r.billCount > 0) {
        goldSummary.value = r;
        goldSummaryRangeLabel.value = rng.label;
        return;
      }
    } catch { /* try next range */ }
  }
  goldSummary.value = null;
}

onMounted(() => {
  loadData(); loadCustomers(); loadProducts(); loadSalesEmployees();
  loadGoldSummary(); loadWarehouses(); loadSuppliedMaterialOptions(); loadCancelPolicy();
  window.addEventListener('beforeunload', handleBeforeUnload);
});
onBeforeUnmount(() => { window.removeEventListener('beforeunload', handleBeforeUnload); });

async function loadData() {
  if (!factoryId.value) return;
  loading.value = true;
  // T131 Part 3 — 每次刷新/翻页/筛选清空选择, 避免跨页 stale selection (mirror finance/adjustments).
  selectedRows.value = [];
  try {
    const url = statusFilter.value
      ? `/${factoryId.value}/sales/orders/by-status`
      : `/${factoryId.value}/sales/orders`;
    // 生命周期/出库/收款组合筛选目前由前端在已加载结果上组合；激活时扩大工作集。
    const effectiveSize = hasClientSideFilters.value ? 200 : pagination.value.size;
    const params: TableRow = { page: pagination.value.page, size: effectiveSize };
    const status = statusFilter.value || undefined;
    const keyword = searchKeyword.value.trim() || undefined;
    const [dateFrom, dateTo] = dateRange.value ?? [];
    Object.assign(params, { status, keyword, startDate: dateFrom, endDate: dateTo });
    const previous = summaryRequest.value;
    if (previous.dateFrom === dateFrom && previous.dateTo === dateTo
      && previous.filterConditions?.status === status && previous.filterConditions?.keyword === keyword) {
      void refreshFooter();
    } else {
      summaryRequest.value = { filterConditions: { status, keyword }, dateFrom, dateTo };
    }
    const res = await get(url, { params });
    if (res.success && res.data) {
      const rows = res.data.content || [];
      tableData.value = rows;
      pagination.value.total = res.data.totalElements || 0;

      // Sprint 6 W3-A — fire-and-forget batch 3-chip counts (文件/图片/合同).
      // List itself is unaffected by chip request failure; chip falls back to "-".
      void fetchLinkChipCounts(rows.map((r: TableRow) => String(r.id)).filter(Boolean));
    } else if (res.success === false) {
      ElMessage.error(res.message || t('sales.orders_list.message_3ea5cd971870'));
    }
  } catch { /* axios interceptor already displayed error toast */ }
  finally { loading.value = false; }
}

function handleOrderSearch() {
  pagination.value.page = 1;
  loadData();
}

function handleLifecycleTabChange() {
  // 生命周期切换时扩大工作集，再从同一批 rows 派生分页计数与列表。
  statusFilter.value = '';
  pagination.value.page = 1;
  loadData();
}

async function loadCustomers() {
  if (!factoryId.value) return;
  try {
    const res = await get(`/${factoryId.value}/customers`, { params: { page: 1, size: 100 }, _silent: true } as never);
    if (res.success && res.data) customers.value = res.data.content || [];
  } catch { /* dropdown optional — fail silently for roles without customer read permission */ }
}

// ⚠️ 用 /sellable 不是 /active。/sellable 是销售订单专用的成品/半成品白名单。
function unwrapList(data: unknown): TableRow[] {
  if (Array.isArray(data)) return data as TableRow[];
  const content = (data as { content?: TableRow[] } | undefined)?.content;
  return Array.isArray(content) ? content : [];
}

async function loadProducts() {
  if (!factoryId.value) return;
  try {
    const res = await get(`/${factoryId.value}/product-types/sellable`, { _silent: true } as never);
    if (res.success && res.data) products.value = Array.isArray(res.data) ? res.data : res.data.content || [];
  } catch { /* dropdown optional — fail silently for roles without product read permission */ }
}

const salesRoles = ['sales_manager', 'factory_super_admin'];

async function loadSalesEmployees() {
  if (!factoryId.value) return;
  // Apr 24 2026: 无 hr 读权限的角色 (如 warehouse_manager) 不必调 /users 下拉.
  // 之前 _silent:true + try/catch 已经吞错了, 但 console 仍有 403 log 噪音.
  // 前置 canAccess 检查减少无效请求.
  // 🔴 2026-08-22: 改调 /users/directory(只读名录), 并**删掉前端那道 hr 闸**。
  //   原来是 canAccess('hr') 直接 return —— 后端就算放开, 这一行也会继续挡着。
  //   ▎「后端改对了」和「这条路通了」是两件事。
  //   名录只返回 id/姓名/部门/角色, 不含手机邮箱 ⇒ 不需要 hr 权限。
  try {
    const res = await get(`/${factoryId.value}/users/directory`, { _silent: true } as never);
    if (res.success && res.data) {
      // ⚠️ 名录返回**数组**, 不是分页壳 —— 照抄 .content 会恒为空数组(且不报错)
      const allUsers = Array.isArray(res.data) ? res.data : (res.data.content || []);
      salesEmployees.value = allUsers.filter(
        (u: TableRow) => salesRoles.includes(String(u.roleCode || u.role || ''))
          || String(u.departmentName || u.department || '').includes('销售')
      );
      // If no employees matched the filter, show all active employees as fallback
      if (salesEmployees.value.length === 0) {
        salesEmployees.value = allUsers.filter((u: TableRow) => u.isActive !== false);
      }
    }
  } catch { /* silently fail — user can still type manually */ }
}

function addItem() { form.value.items.push(emptyOrderItem()); }
function removeItem(idx: number) {
  if (form.value.items.length > 1) form.value.items.splice(idx, 1);
  // T130 Feature A — 删行后仍保证末尾一个空行可继续录入.
  ensureTrailingEmptyRow();
}

/**
 * 🔒 2026-09-02 Owner 裁定: unitPrice (提交给后端的未税单价) 不再是用户直接填的字段,
 * 由 taxIncludedUnitPrice + taxRate 实时反算。税率未知/非法时 derivedUntaxedPriceOrNull
 * 返回 null —— 落到 0 (而不是原样回显含税价), 让既有的"单价必须为正"校验(handleCreate /
 * handleSave 各一处)挡住提交, 而不是把一个算不出来的数悄悄当真发给后端。
 */
function recalculateUnitPrice(item: OrderItem) {
  const derived = derivedUntaxedPriceOrNull(item.taxIncludedUnitPrice, item.taxRate);
  item.unitPrice = derived === null ? 0 : derived;
}

function onProductSelect(item: TableRow, productId: string) {
  const p = sellableOptions.value.find((x: TableRow) => x.id === productId);
  if (p) {
    if (!editingOrderId.value && !p.__isMaterial && !item.sourceWarehouseCode) {
      item.sourceWarehouseCode = getRememberedWarehouse();
    }
    item.specification = p.specification || p.packageSpec || '';
    // 销售单位继承 SKU 基本单位。包装单位（箱等）是额外可选换算，不能把「盒」改写为「份」。
    // 🔴 2026-08-13: 用 KeepingCount 版本 —— 普通 canonicalUnitCode 会把 只/个 都并成 pcs,
    // 于是订单行把「2 只黄油鸡」显示成「2 件」。名单(DISTINCT_COUNT_LABELS)早就有,
    // 只是没接到这条路上; 后端 crossLanguageCode 本来就保留这两个标签。
    const pu = canonicalUnitCodeKeepingCount(p.unit || '份');
    item.unit = pu || item.unit || '份';
    // 🔒 2026-09-02: 录入字段是含税单价 —— 用产品自带的含税价(或未税价×产品自己的税率)
    // 做初值 (复用 salesOrderNewLineContract.ts, 与 new.vue addProduct() 同一条公式)。
    // 只在用户还没填过时预填 (与改动前 "只在 unitPrice 为空/0 时才覆盖" 同一条件)。
    if ((p.unitPrice != null || p.taxIncludedUnitPrice != null)
      && (item.taxIncludedUnitPrice == null || item.taxIncludedUnitPrice === 0)) {
      item.taxIncludedUnitPrice = initialTaxIncludedUnitPrice(p);
    }
    recalculateUnitPrice(item as OrderItem);
    // P1-3: spec 自动填后立即调 calcBox, 抄码品会清空 boxQuantity (内部判断).
    // T130: calcBox 现支持两分支 (份→qty/coeff, 箱→qty), 总是重算箱数 (只读列).
    calcBox(item);
    void loadPackagingSpecs(item as OrderItem, productId);
  } else {
    // T130 Feature A — 用户清空产品 → 该行变回空行; 收口尾部空行, 不累积重复空行.
    ensureTrailingEmptyRow();
  }
  // Issue #793 — 客户协议价 lookup. Customer + product 都选好后查协议价, 命中即覆盖 unitPrice.
  // Priority: 协议价 (合同) > 上次成交价 > BOM 默认价. 用户仍可手动覆盖.
  fetchContractPrice(item as OrderItem, productId);
  // Sprint 4 W2 S-PRICE-1 (R1) — 上次成交价 hint:
  // 选完产品立即异步查记忆价, 显在 unitPrice 输入框下. 用户**预先看到**, 不是输完后再被告知偏离.
  fetchPriceMemory(item, productId);
  // T130 Feature A — 选好产品后保证末尾仍有空行可继续录入.
  if (productId) ensureTrailingEmptyRow();
}

async function loadPackagingSpecs(item: OrderItem, productId: string) {
  const requestSequence = (packagingRequestSequence.get(item) || 0) + 1;
  packagingRequestSequence.set(item, requestSequence);
  item.packagingSpecId = item.packagingSpecId || '';
  item.packagingLoadError = false;
  // 🔴 2026-08-12 真机 E2E 抓到: 物料行会拿【物料的 id】去查【成品的箱规接口】——
  //   GET /product-types/RMT_xxx/packaging-specs → 404
  // → 弹「包装规格加载失败, 请重试后再创建订单」, 而 packagingLoadError 正是创建按钮的
  //   拦截条件(见 selectedItems.some(i => i.packagingLoadError)) —— 于是【选了物料就建不了单】。
  //
  // 箱规是【成品】的概念(product_packaging_specs 按 product_type_id 建), 物料本来就没有、
  // 也不该有 —— 实测那个物料在该表 0 行, 404 是正确响应, 错的是去查它。
  //
  // 与「物料行不查成品批次」是同一条判据: 物料不参与任何成品侧的从属数据。
  if (materialIdSet.value.has(String(productId))) {
    item.packagingSpecs = [];
    item.packagingSpecId = '';
    return;
  }
  const historicalSpec = item.packagingSpecId && item.packagingUnit
      && item.packagingBaseUnit && Number(item.packagingFactor) > 0
    ? {
        id: item.packagingSpecId,
        name: item.packagingSpecName || '历史箱规',
        packageUnit: item.packagingUnit,
        baseUnit: item.packagingBaseUnit,
        conversionFactor: Number(item.packagingFactor),
        defaultSpec: false,
        active: true,
      }
    : null;
  item.packagingSpecs = [];
  if (!factoryId.value || !productId) return;
  try {
    const response = await get<OrderItem['packagingSpecs']>(
      `/${factoryId.value}/product-types/${productId}/packaging-specs`,
      { _silent: true } as never,
    );
    if (packagingRequestSequence.get(item) !== requestSequence
      || item.productTypeId !== productId) return;
    if (!response.success || !Array.isArray(response.data)) {
      throw new Error(response.message || t('sales.orders_list.text_a4726db2468e'));
    }
    item.packagingSpecs = response.data.filter((spec) => spec.active !== false);
    if (historicalSpec && !item.packagingSpecs.some((spec) => spec.id === historicalSpec.id)) {
      item.packagingSpecs.push(historicalSpec);
    }
    onOrderUnitChange(item);
  } catch {
    if (packagingRequestSequence.get(item) !== requestSequence
      || item.productTypeId !== productId) return;
    item.packagingSpecs = [];
    item.packagingLoadError = true;
    ElMessage({ message: t('sales.orders_list.message_f9e0d0e38f26'), type: 'error', duration: 0, showClose: true });
  }
}

function packagingOptions(item: OrderItem) {
  return packagingOptionsForUnit<NonNullable<OrderItem['packagingSpecs']>[number]>(item);
}

function requiresPackagingSelection(item: OrderItem): boolean {
  return packagingOptions(item).length > 1;
}

function packagingOptionLabel(spec: NonNullable<OrderItem['packagingSpecs']>[number]): string {
  return `1${localizedUnit(spec.packageUnit)}=${Number(spec.conversionFactor)}${localizedUnit(spec.baseUnit)}`;
}

function onOrderUnitChange(item: OrderItem) {
  const options = packagingOptions(item);
  if (options.length === 1) item.packagingSpecId = options[0].id;
  else if (!options.some((spec) => spec.id === item.packagingSpecId)) item.packagingSpecId = '';
  calcBox(item as TableRow);
}

/**
 * Issue #793: 查询客户协议价 (合同价). price-lists/lookup 返回的 price 口径与
 * SalesOrderItem.unitPrice 一致 (未税, 见 PriceListItem.standardPrice 直接落 unitPrice
 * 的既有用法) —— 命中时不能再直接赋给 unitPrice(它现在是派生字段), 要折成含税单价
 * 写回 taxIncludedUnitPrice(录入字段), 再触发 recalculateUnitPrice 反算回未税。
 * - 命中客户专属价格 → 自动覆盖 taxIncludedUnitPrice + 显示 "协议价 (来自 X)" 提示
 * - 命中全局价格 → 设置 hint 但不强制覆盖 (因 BOM/product.taxIncludedUnitPrice 已带入)
 * - 都不命中 → 清空 hint
 *
 * 用户可在 含税单价 输入框手动修改, 协议价提示不阻塞.
 */
async function fetchContractPrice(item: OrderItem, productTypeId: string) {
  if (!form.value.customerId || !productTypeId || !factoryId.value) {
    item.contractPriceHint = null;
    return;
  }
  try {
    const res = await get<{ found: boolean; price: number | null; source: string | null; priceListName: string | null }>(
      `/${factoryId.value}/price-lists/lookup`,
      { params: { customerId: form.value.customerId, productTypeId } },
    );
    if (res.success && res.data?.found && res.data.price != null) {
      item.contractPriceHint = {
        price: Number(res.data.price),
        source: String(res.data.source || ''),
        priceListName: String(res.data.priceListName || ''),
      };
      // Customer-specific 协议价命中时, 主动覆盖含税录入值 (用户仍可手动改).
      // 全局价仅作提示, 不覆盖 BOM/product 默认价 (那个已在 onProductSelect 前段填好).
      if (res.data.source === 'CUSTOMER') {
        item.taxIncludedUnitPrice = initialTaxIncludedUnitPrice({
          unitPrice: Number(res.data.price),
          taxRate: item.taxRate,
        });
        recalculateUnitPrice(item);
      }
    } else {
      item.contractPriceHint = null;
    }
  } catch {
    // 静默失败 — hint 是 UX nice-to-have, 不阻塞下单. 后端会在 createOrder 时仍 auto-apply.
    item.contractPriceHint = null;
  }
}

async function fetchPriceMemory(item: TableRow, productTypeId: string) {
  if (!form.value.customerId || !productTypeId || !factoryId.value) {
    item.priceMemoryHint = null;
    return;
  }
  try {
    const res = await get<{ unitPrice: number; sourceOrderNumber: string; orderDate: string } | null>(
      `/${factoryId.value}/customers/${form.value.customerId}/price-memory`,
      { params: { productTypeId } },
    );
    item.priceMemoryHint = (res.success && res.data && res.data.unitPrice != null) ? res.data : null;
  } catch {
    // 静默失败 — hint 是 UX nice-to-have, 不阻塞下单
    item.priceMemoryHint = null;
  }
}

// Sprint 4 W2 S-PRICE-1 (R1) — "采用上次成交价" 一键按钮 handler.
// priceMemoryHint.unitPrice 口径与 SalesOrderItem.unitPrice 一致 (未税, 见
// CustomerPriceMemoryServiceImpl.recordFromSalesOrder 直接落 item.getUnitPrice()) ——
// 折成含税单价写回录入字段, 再反算未税, 不直接赋给已是派生字段的 unitPrice。
function applyPriceMemory(item: OrderItem) {
  if (item.priceMemoryHint?.unitPrice != null) {
    item.taxIncludedUnitPrice = initialTaxIncludedUnitPrice({
      unitPrice: Number(item.priceMemoryHint.unitPrice),
      taxRate: item.taxRate,
    });
    recalculateUnitPrice(item);
  }
}

// 🔒 2026-09-02: contractPriceHint.price / priceMemoryHint.unitPrice 都是未税口径
// (见各自函数上方注释), 但录入字段现在是含税 —— 展示 chip 时折成含税, 让「看到的数」
// 和「点了会填进哪个数」永远一致, 不需要用户心算换算。
function contractHintTaxIncludedPrice(item: OrderItem): number {
  return item.contractPriceHint
    ? initialTaxIncludedUnitPrice({ unitPrice: item.contractPriceHint.price, taxRate: item.taxRate })
    : 0;
}
function priceMemoryHintTaxIncludedPrice(item: OrderItem): number {
  return item.priceMemoryHint
    ? initialTaxIncludedUnitPrice({ unitPrice: item.priceMemoryHint.unitPrice, taxRate: item.taxRate })
    : 0;
}
// "全局价" chip 的点击采纳 (CUSTOMER 命中已在 fetchContractPrice 里自动应用)。
function applyContractPriceHint(item: OrderItem): void {
  if (!item.contractPriceHint) return;
  item.taxIncludedUnitPrice = contractHintTaxIncludedPrice(item);
  recalculateUnitPrice(item);
}

// 🔒 2026-09-02: 未税单价只读展示 —— 税率未知/非法时 derivedUntaxedPriceOrNull 返回
// null, 这里必须显式转成 '-' (⛔ 不能 `?? 0`/`|| 0`, 那会把"算不出来"悄悄显示成 0)。
function displayUntaxedUnitPrice(item: OrderItem): string {
  const derived = derivedUntaxedPriceOrNull(item.taxIncludedUnitPrice, item.taxRate);
  return derived === null ? '-' : derived.toFixed(2);
}

// U-SP5: 毛利红线 check — 单价 blur 时调后端 check-margin 端点
// GrossMarginCheckResult: { belowRedline: boolean | null, warningMessage: string | null }
// belowRedline=true  → sticky 红色警告 (不卡死提交, fool-proof)
// belowRedline=null  → 未配置毛利红线, 静默
// belowRedline=false → 合格, 静默
// 🔒 2026-09-02: quotedPrice 必须是未税 —— 后端 checkMargin() 用 standardCost 直接比较
// resolvedUnitPrice (同一条比较也发生在建单时的 SalesServiceImpl, 两处同一基准)。
// 录入的是含税单价, 这里读的 item.unitPrice 是 recalculateUnitPrice() 反算出的未税值,
// 不能改读 item.taxIncludedUnitPrice —— 那会把含税数字喂进一个按未税标准成本算的比较,
// 产出一个「看起来合理」但基准错误的假警告/假放行。
async function checkMarginOnBlur(item: OrderItem) {
  if (!factoryId.value || !item.productTypeId || item.unitPrice == null || item.unitPrice <= 0) return;
  try {
    const res = await post<{ belowRedline: boolean | null; warningMessage: string | null }>(
      `/${factoryId.value}/sales/check-margin`,
      { productTypeId: item.productTypeId, quotedPrice: item.unitPrice },
    );
    if (res.success && res.data?.belowRedline === true && res.data?.warningMessage) {
      ElMessage({
        message: res.data.warningMessage,
        type: 'warning',
        duration: 0,
        showClose: true,
      });
    }
    // belowRedline=false or null → 静默 (未配置 or 合格)
  } catch {
    // 静默失败 — 红线 check 是 advisory, 不阻塞下单
  }
}

/**
 * P1-3 (audio May 7 客户通话): 抄码品识别.
 * 抄码 = 餐饮/食品行业称重商品 (每箱重量不一致, 不能按箱计).
 * 双轨说明: LEGACY 实现; CANVAS 等 Phase B C-6 框架落地, 见
 * docs/superpowers/specs/2026-05-09-canvas-c6-reactive-default-framework.md
 */
/**
 * R2 fix #3: 精确匹配 trim() === '抄码', 不用 includes (避免误报).
 * 与 procurement/orders/list.vue isAbacaItem 同模式 (M-1 follow-up 抽 composable).
 */
function isAbacaItem(item: TableRow): boolean {
  return String(item.specification || '').trim() === '抄码';
}

function calcBox(item: TableRow) {
  if (isAbacaItem(item)) {
    item.boxQuantity = null;  // 抄码品: 不算箱数
    return;
  }
  const p = sellableOptions.value.find((x: TableRow) => x.id === item.productTypeId);
  if (!p) return;
  // 未配置箱规 → 箱数 null (模板会提示去产品字典维护, fool-proof Rule 5).
  if (!p.boxConversionCoefficient || Number(p.boxConversionCoefficient) <= 0) {
    item.boxQuantity = null;
    return;
  }
  const selectedSpec = (item.packagingSpecs as OrderItem['packagingSpecs'] | undefined)
    ?.find((spec) => spec.id === item.packagingSpecId);
  const coeff = selectedSpec
    ? Number(selectedSpec.conversionFactor)
    : Number(p.boxConversionCoefficient);
  const qty = Number(item.quantity || 0);
  if (qty <= 0) return;
  // T130 Feature D — 两分支口径:
  //   一级单位 (份, 或与产品单位一致) → 箱数 = 数量 / 箱规系数
  //   二级单位 (箱)                   → 箱数 = 数量本身 (用户直接按箱下单)
  const unit = canonicalUnitCode(item.unit);
  const pu = canonicalUnitCode(p.unit || '份');
  if (!unit || unit === pu || unit === canonicalUnitCode('份')) {
    item.boxQuantity = Math.round((qty / coeff) * 100) / 100;
  } else if (unit === canonicalUnitCode(selectedSpec?.packageUnit || p.level1Unit || '箱')) {
    item.boxQuantity = qty;
  }
  // 其他单位 → 不动 (defensive)
}

// T130 Feature D — 产品是否未配置箱规 (模板用来显警告 + 决定箱数列是否可显数字).
function isBoxUnconfigured(item: TableRow): boolean {
  if (!item.productTypeId || isAbacaItem(item)) return false;
  const p = sellableOptions.value.find((x: TableRow) => x.id === item.productTypeId);
  if (!p) return false;
  return !p.boxConversionCoefficient || Number(p.boxConversionCoefficient) <= 0;
}

// T130 Feature D — 该行规格展示 (只读): 产品字典 specification / packageSpec.
function specDisplay(item: TableRow): string {
  if (item.specification) return displayProductSpecification(String(item.specification));
  const p = sellableOptions.value.find((x: TableRow) => x.id === item.productTypeId);
  return displayProductSpecification(String(p?.specification || p?.packageSpec || ''));
}

// 单位下拉先使用 SKU 基本单位，再追加该 SKU 的包装单位；仅未选 SKU 时保留旧的「份」占位。
function unitOptions(item: TableRow): string[] {
  const p = sellableOptions.value.find((x: TableRow) => x.id === item.productTypeId);
  const baseUnit = canonicalUnitCode(p?.unit || item.unit || '份');
  const sources: unknown[] = [baseUnit];
  if (p && Number(p.boxConversionCoefficient) > 0) {
    sources.push(p.level1Unit || '箱');
  }
  for (const spec of ((item.packagingSpecs || []) as NonNullable<OrderItem['packagingSpecs']>)) {
    sources.push(spec.packageUnit);
  }
  return mergeCanonicalUnitOptions(sources);
}

// T130 Feature B — 客户选择 → 智能预填业务员 (frontend-only).
// 优先级: ① 上一单业务员 (DEFER, 需后端 last-order 查询) → ② 客户归属业务员 (CustomerDTO.assignedSalesUserName)
//          → ③ 当前登录用户. salespersonTouched=true (用户手动改过) 则不覆盖.
// TODO(T130 priority ①): 接后端 "该客户最近一单业务员" 端点后, 在 ② 之前插入 last-order 优先级.
function onCustomerSelect(customerId: string) {
  // Option A (Steve-confirmed): 换客户即重算业务员 → 重置 touched 后立即按优先级预填.
  // 用户之后仍可在业务员下拉手动覆盖 (那会再次置 touched=true).
  // 其他客户相关 hint (协议价/记忆价) 由各行 onProductSelect 在用户选产品时查, 这里不动.
  salespersonTouched.value = false;
  let prefill = '';
  // ② 客户归属业务员 — 但必须在 salesEmployees 选项中存在 (否则 el-select 显空白) 才用, 否则落到 ③.
  const cust = customers.value.find((c) => String(c.id) === String(customerId));
  const assigned = cust ? String((cust as TableRow).assignedSalesUserName || '') : '';
  if (assigned && salesEmployees.value.some((e) => String(e.fullName || '') === assigned)) {
    prefill = assigned;
  }
  // ③ 当前登录用户
  if (!prefill) {
    prefill = String(authStore.user?.fullName || authStore.user?.username || '');
  }
  form.value.salesperson = prefill;
}

// T130 Feature D6 — Tab 跨行跳到下一行下单数量; Shift+Tab 跳上一行; 末行 Tab → 创建按钮.
// 只把"下单数量"列纳入 Tab 链 (录入热路径). inline 实现, 不抽 composable.
const submitButtonRef = ref<{ ref?: HTMLElement } | { $el?: HTMLElement } | null>(null);
function handleQuantityTab(e: KeyboardEvent, idx: number) {
  e.preventDefault();
  if (e.shiftKey) {
    quantityRefs.value[idx - 1]?.focus();
    return;
  }
  const next = quantityRefs.value[idx + 1];
  if (next) {
    next.focus();
  } else {
    // 末行 Tab → 聚焦"创建/保存"按钮 (Steve-default).
    const btn = submitButtonRef.value as { ref?: HTMLElement; $el?: HTMLElement } | null;
    const el = btn?.ref || btn?.$el;
    el?.focus?.();
  }
}

function toOrderItemPayload(items: OrderItem[]): Array<Record<string, unknown>> {
  return items.map(canonicalSalesOrderItemPayload);
}

async function handleCreate() {
  if (!form.value.customerId) return ElMessage.warning(t('sales.orders_list.message_4dbaecc55e14'));
  const supplyContractError = supplyContractValidationError(form.value);
  if (supplyContractError) return ElMessage.warning(supplyContractError);
  const suppliedMaterialError = suppliedMaterialsValidationError(form.value, form.value.suppliedMaterials);
  if (suppliedMaterialError) return ElMessage.warning(suppliedMaterialError);
  // T130 Feature A — 只校验/提交"已选产品"的行, 忽略末尾自动空行 (不再因尾部空行报"请为所有明细选择产品").
  const selectedItems = getSubmittableItems();
  if (selectedItems.length === 0) return ElMessage.warning(t('sales.orders_list.message_b957291ca008'));
  // 数量校验: 已选产品行不允许0或负数 (有产品但数量空 → 报错, 不静默丢弃)
  const invalidQtyIndex = form.value.items.findIndex(i => i.productTypeId && !quantityIsValid(i.quantity));
  if (invalidQtyIndex >= 0) return ElMessage.warning(t('validation.order.rowMinimumQuantity', { row: invalidQtyIndex + 1 }));
  if (selectedItems.some(i => !salesTaxRateIsValid(i.taxRate))) return ElMessage.warning(t('validation.order.salesTaxRange'));
  // 单位校验
  if (selectedItems.some((i) => !i.unit)) return ElMessage.warning(t('sales.orders_list.message_166b103cb567'));
  if (selectedItems.some((i) => i.packagingLoadError)) {
    return ElMessage.warning(t('sales.orders_list.message_f9e0d0e38f26'));
  }
  const incompatiblePackaging = selectedItems.find((i) => packagingSelectionError(i));
  if (incompatiblePackaging) {
    return ElMessage.warning(packagingSelectionError(incompatiblePackaging) || t('sales.orders_list.message_655c448073eb'));
  }
  if (selectedItems.some((i) => requiresPackagingSelection(i) && !i.packagingSpecId)) {
    return ElMessage.warning(t('sales.orders_list.message_5c4e0324e352'));
  }
  // 销售单价校验
  if (selectedItems.some((i) => i.unitPrice == null || Number(i.unitPrice) <= 0)) return ElMessage.warning(t('sales.orders_list.message_d16ac340d4d3'));
  // SKU 重复校验 (只看已选行)
  const productIds = selectedItems.map((i) => i.productTypeId).filter(Boolean);
  if (new Set(productIds).size !== productIds.length) return ElMessage.warning(t('sales.orders_list.message_58edb4b12141'));
  try {
    if (!await confirmPastDelivery(form.value.requiredDeliveryDate, ElMessageBox.confirm)) return;
    // 提交体只带已选行, 末尾空行永不发后端.
    const res = await post(`/${factoryId.value}/sales/orders`, {
      ...form.value,
      suppliedMaterials: suppliedMaterialsPayload(),
      items: toOrderItemPayload(selectedItems),
    });
    if (res.success) { ElMessage.success(t('sales.orders_list.message_1ab62884f4ee')); dialogVisible.value = false; loadData(); }
    else { ElMessage.error(res.message || t('sales.orders_list.message_7e6a71efbf63')); }
  } catch (e: unknown) {
    // 2026-05-22 hotfix (Steve P0): 409 dedup / 乐观锁 was being silently swallowed.
    // axios interceptor for vanilla 409 (no actionHint) suppresses toast on assumption
    // caller handles it — but this catch was empty. Now: surface message + reload list
    // so user knows what's happening.
    // Per fool-proof-design.md Rule 4 (写操作幂等防重复) + 4 位一体 (d): 必含 next action.
    const err = e as { status?: number; message?: string; response?: { status?: number; data?: { message?: string; actionHint?: string } } };
    const status = err.status || err.response?.status;
    if (status === 409) {
      const msg = err.message || err.response?.data?.message || t('sales.orders_list.text_53c74e555244');
      ElMessage({
        message: msg,
        type: 'warning',
        duration: 0,
        showClose: true,
      });
      loadData();
    }
    // 其他 status — axios interceptor already displayed (per existing behavior)
  }
}

async function handleAction(orderId: string, action: string) {
  // E-FP-2 (fool-proof Rule 3): 取消改走标准原因采集 dialog, 不用裸 confirm.
  if (action === 'cancel') {
    openCancelDialog([orderId]);
    return;
  }
  const map: Record<string, { label: string; url: string }> = {
    confirm: { label: t('sales.orders_list.label_36f33adaf094'), url: `/${factoryId.value}/sales/orders/${orderId}/confirm` },
    cancel: { label: t('sales.orders_list.label_2cd0f3be8738'), url: `/${factoryId.value}/sales/orders/${orderId}/cancel` },
    // R23-Pre3: FINANCE_REJECTED → resubmit for finance review (backend already
    // supports CONFIRMED || FINANCE_REJECTED → PENDING_FINANCE_REVIEW transition).
    resubmit: { label: t('sales.orders_list.label_24130c41807c'), url: `/${factoryId.value}/sales/orders/${orderId}/submit-for-review` },
    // T131 Part 1 — CONFIRMED/FINANCE_REJECTED 单次提交 OA 审批（与 resubmit 同端点，文案不同）。
    'submit-for-review': { label: t('sales.orders_list.label_34be9e568933'), url: `/${factoryId.value}/sales/orders/${orderId}/submit-for-review` },
  };
  const a = map[action];
  if (!a) return;
  try {
    await ElMessageBox.confirm(t('sales.orders_list.message_a92ec2e3a0ac', { value1: String(a.label), value2: String(label('salesOrder')) }), t('sales.orders_list.message_eb3355268f3b'));
    const res = await post(a.url);
    if (res.success) { ElMessage.success(t('sales.orders_list.message_b0512b6d34b3', { value1: String(a.label) })); loadData(); }
    else { ElMessage.error(res.message || t('sales.orders_list.message_4e76f5cc2546', { value1: String(a.label) })); }
  } catch (error) { if (error !== 'cancel') ElMessage.error(t('sales.orders_list.message_4e76f5cc2546', { value1: String(a.label) })); }
}

// ==================== T131 提交 OA 审批（链式）+ 多选批量 ====================
//
// 后端状态机 (不变):
//   confirm:              DRAFT → CONFIRMED
//   submit-for-review:    CONFIRMED | FINANCE_REJECTED → PENDING_FINANCE_REVIEW
// DRAFT 行“提交 OA 审批”需链式：先 confirm 再 submit-for-review。
//
// 链式部分失败语义 (审计 #1 风险):
//   confirm OK + submit-for-review 失败 → 订单停在 CONFIRMED (可对"已确认"行重试提审, 可恢复).
//   必须用 'confirmed_only' 桶 / sticky toast 与彻底失败区分.

type SubmitOutcome = 'success' | 'pending_review' | 'auto_approved' | 'confirmed_only' | 'failed';

type SalesOrderActionResponse = {
  success?: boolean;
  message?: string;
  data?: {
    status?: unknown;
  };
};

function responseOrderStatus(response: unknown): string {
  const res = response as SalesOrderActionResponse;
  return typeof res.data?.status === 'string' ? res.data.status : '';
}

function outcomeMessage(orderNumber: string, outcome: SubmitOutcome): string {
  if (outcome === 'auto_approved') return t('sales.orders_list.message_064d1ef78b5a', { value1: String(orderNumber) });
  if (outcome === 'pending_review') return t('sales.orders_list.message_086ea55b2eec', { value1: String(orderNumber) });
  return t('sales.orders_list.message_1d142b54eb5a', { value1: String(orderNumber) });
}

function approvalDecisionHint(row: TableRow): string {
  const amount = Number(row.totalAmount || 0);
  const safeAmount = Number.isFinite(amount) ? amount : 0;
  return t('sales.orders_list.message_459db5feb242', { value1: String(formatAmount(safeAmount)) });
}

/** 取后端错误信息 (api-response-handling: error.response.data.message). */
function extractErrMessage(e: unknown, fallback: string): string {
  const err = e as { response?: { data?: { message?: string } }; message?: string };
  return err?.response?.data?.message || err?.message || fallback;
}

/**
 * 提交 OA 审批底层 helper。不弹 toast / 不 loadData，由调用方（单行/批量）统一处理结果。
 * @returns 'success' (DRAFT 链式两步都成 或 非 DRAFT 单次成) /
 *          'confirmed_only' (DRAFT 已 confirm 但 submit 失败) /
 *          抛错 (confirm 本身失败, 由调用方 catch → 'failed').
 */
async function submitOrderForFinanceReview(
  orderId: string,
  opts: { fromDraft: boolean }
): Promise<SubmitOutcome> {
  if (opts.fromDraft) {
    // 链式: confirm → submit-for-review.
    const confirmRes = await post(`/${factoryId.value}/sales/orders/${orderId}/confirm`);
    if (!confirmRes?.success) {
      // confirm 失败 → 订单仍 DRAFT, 当彻底失败抛出.
      throw new Error(confirmRes?.message || t('sales.orders_list.text_1027ae5dd1ac'));
    }
    const confirmedStatus = responseOrderStatus(confirmRes);
    if (confirmedStatus === 'PENDING_FINANCE_REVIEW') return 'pending_review';
    if (confirmedStatus === 'FINANCE_APPROVED') return 'auto_approved';
    if (confirmedStatus && confirmedStatus !== 'CONFIRMED') return 'success';
    try {
      const submitRes = await post(`/${factoryId.value}/sales/orders/${orderId}/submit-for-review`);
      if (!submitRes?.success) {
        throw new Error(submitRes?.message || t('sales.orders_list.text_c20a9fd71a2a'));
      }
      const submittedStatus = responseOrderStatus(submitRes);
      if (submittedStatus === 'PENDING_FINANCE_REVIEW') return 'pending_review';
      if (submittedStatus === 'FINANCE_APPROVED') return 'auto_approved';
      return 'success';
    } catch (e) {
      // confirm OK 但 submit 失败 → 订单现为 CONFIRMED, 可恢复. 标 confirmed_only.
      const err = new Error(extractErrMessage(e, t('sales.orders_list.text_c20a9fd71a2a'))) as Error & { confirmedOnly?: boolean };
      err.confirmedOnly = true;
      throw err;
    }
  }
  // 非 DRAFT (CONFIRMED / FINANCE_REJECTED) — 单次.
  const res = await post(`/${factoryId.value}/sales/orders/${orderId}/submit-for-review`);
  if (!res?.success) {
    throw new Error(res?.message || t('sales.orders_list.text_c20a9fd71a2a'));
  }
  const submittedStatus = responseOrderStatus(res);
  if (submittedStatus === 'PENDING_FINANCE_REVIEW') return 'pending_review';
  if (submittedStatus === 'FINANCE_APPROVED') return 'auto_approved';
  return 'success';
}

/** 单行提交 OA 入口：显示订单身份与金额，路由结果完全以后端已发布规则为准。 */
async function handleSubmitForReviewRow(row: TableRow): Promise<void> {
  const orderId = String(row.id || '');
  const orderNumber = String(row.orderNumber || row.id || '');
  const status = String(row.status || '');
  const fromDraft = status === 'DRAFT';
  if (submittingIds.value.has(orderId)) return; // 防重复点击
  // 确认框只陈述后端已发布 OA 规则会接管，不在前端预测阈值分支。
  const confirmMsg = fromDraft
    ? t('sales.orders_list.message_09433f59b9a4', { value1: String(orderNumber), value2: String(approvalDecisionHint(row)) })
    : t('sales.orders_list.message_60dd62822c60', { value1: String(orderNumber), value2: String(approvalDecisionHint(row)) });
  try {
    await ElMessageBox.confirm(confirmMsg, t('sales.orders_list.message_207dc7a06c50'), {
      confirmButtonText: t('sales.orders_list.confirmbuttontext_ae83498038a9'),
      cancelButtonText: t('sales.orders_list.cancelbuttontext_2cd0f3be8738'),
      type: 'info',
    });
  } catch {
    return; // 用户取消
  }
  submittingIds.value.add(orderId);
  try {
    const outcome = await submitOrderForFinanceReview(orderId, { fromDraft });
    ElMessage.success(outcomeMessage(orderNumber, outcome));
    await loadData();
  } catch (e) {
    const err = e as Error & { confirmedOnly?: boolean };
    if (err.confirmedOnly) {
      // 链式部分失败 — sticky toast 明示"已确认但提审失败", 引导对已确认行重试.
      ElMessage({
        message: t('sales.orders_list.message_24e9dc972e27', { value1: String(orderNumber), value2: String(err.message) }),
        type: 'error',
        duration: 0,
        showClose: true,
      });
    } else {
      // confirm 本身失败 (订单仍 DRAFT) — 标准错误 toast.
      ElMessage({ message: t('sales.orders_list.message_260a4c57136c', { value1: String(orderNumber), value2: String(err.message) }), type: 'error', duration: 0, showClose: true });
    }
    await loadData();
  } finally {
    submittingIds.value.delete(orderId);
  }
}

// ---- T131 Part 3 批量操作 (v1 前端循环 Promise.allSettled) ----
// TODO(v2): 若批量规模常 >10, 改后端批量端点减少 N 次往返.

/** 弹批量确认框, 列前 5 个订单号 + "等共 N 条". 返回 true=确认 / false=取消. */
async function confirmBatch(actionLabel: string, rows: TableRow[], shouldShowApprovalPreview = false): Promise<boolean> {
  const nums = rows.map((r) => String(r.orderNumber || r.id || ''));
  const preview = nums.slice(0, 5).join('、');
  const approvalPreview = shouldShowApprovalPreview
    ? t('sales.orders_list.text_bbc6a3fa5d2c')
    : '';
  try {
    await ElMessageBox.confirm(t(nums.length > 5 ? 'sales.orders_list.message_c2480a7ef8e2' : 'sales.orders_list.message_b9c122dc6023', {
      value1: preview, value2: nums.length, value3: actionLabel, value4: approvalPreview,
    }), t('sales.orders_list.message_6c9d3fd7967e', { value1: String(actionLabel) }), {
      confirmButtonText: shouldShowApprovalPreview ? t('sales.orders_list.text_ae83498038a9') : t('sales.orders_list.text_32c8d373afe0'),
      cancelButtonText: t('sales.orders_list.cancelbuttontext_2cd0f3be8738'),
      type: 'warning',
    });
    return true;
  } catch {
    return false;
  }
}

/** 批量提交审批判定 — three-bucket (success / confirmed_only / failed). */
async function handleBatchSubmitForReview(): Promise<void> {
  const eligible = selectedRows.value.filter((r) => BATCH_SUBMIT_STATUSES.includes(String(r.status || '')));
  if (eligible.length === 0) {
    ElMessage.warning(t('sales.orders_list.message_3fecd052fffd'));
    return;
  }
  if (!(await confirmBatch(t('sales.orders_list.text_207dc7a06c50'), eligible, true))) return;
  batchLoading.value = true;
  try {
    const results = await Promise.allSettled(
      eligible.map((r) =>
        submitOrderForFinanceReview(String(r.id), { fromDraft: String(r.status || '') === 'DRAFT' })
          .then((outcome) => ({ row: r, outcome }))
      )
    );
    let success = 0;
    let pendingReview = 0;
    let autoApproved = 0;
    let confirmedOnly = 0;
    let failed = 0;
    const failedList: string[] = [];
    for (let i = 0; i < results.length; i++) {
      const res = results[i];
      const orderNumber = String(eligible[i].orderNumber || eligible[i].id || '');
      if (res.status === 'fulfilled') {
        if (res.value.outcome === 'confirmed_only') confirmedOnly++;
        else if (res.value.outcome === 'pending_review') pendingReview++;
        else if (res.value.outcome === 'auto_approved') autoApproved++;
        else success++;
      } else {
        const err = res.reason as Error & { confirmedOnly?: boolean };
        if (err?.confirmedOnly) {
          confirmedOnly++;
        } else {
          failed++;
          failedList.push(`${orderNumber}: ${err?.message || t('sales.orders_list.text_1440c7e23865')}`);
        }
      }
    }
    const msg = t('sales.orders_list.message_22e65c7ab9c7', {
      value1: success, value2: pendingReview, value3: autoApproved, value4: confirmedOnly,
      value5: failed, value6: confirmedOnly > 0 ? t('sales.orders_list.text_fba3d1f55d97') : '',
    });
    showSingletonNotification({
      title: t('sales.orders_list.title_60e304b796ea'),
      message: msg,
      type: failed > 0 ? 'warning' : 'success',
      duration: 0,
    });
    if (failedList.length > 0) {
      void ElMessageBox.alert(failedList.join('\n'), t('sales.orders_list.message_217536155b3b'), { confirmButtonText: t('sales.orders_list.confirmbuttontext_de32e20193ad') });
    }
  } finally {
    await loadData();
    selectedRows.value = [];
    batchLoading.value = false;
  }
}

/** 批量执行单步操作 (确认/取消/删除) — two-bucket (success / failed). */
async function runBatchSimple(
  actionLabel: string,
  eligibleStatuses: string[],
  doOne: (row: TableRow) => Promise<void>
): Promise<void> {
  const eligible = selectedRows.value.filter((r) => eligibleStatuses.includes(String(r.status || '')));
  if (eligible.length === 0) {
    ElMessage.warning(t('sales.orders_list.message_600efce7f17d', { value1: String(actionLabel) }));
    return;
  }
  if (!(await confirmBatch(actionLabel, eligible))) return;
  batchLoading.value = true;
  try {
    const results = await Promise.allSettled(eligible.map((r) => doOne(r)));
    let success = 0;
    let failed = 0;
    const failedList: string[] = [];
    for (let i = 0; i < results.length; i++) {
      const res = results[i];
      const orderNumber = String(eligible[i].orderNumber || eligible[i].id || '');
      if (res.status === 'fulfilled') success++;
      else {
        failed++;
        failedList.push(`${orderNumber}: ${extractErrMessage(res.reason, t('sales.orders_list.message_4e76f5cc2546', { value1: actionLabel }))}`);
      }
    }
    showSingletonNotification({
      title: t('sales.orders_list.message_1e80a34dfd86', { value1: String(actionLabel) }),
      message: t('sales.orders_list.message_ac9a04424eda', { value1: String(success), value2: String(failed) }),
      type: failed > 0 ? 'warning' : 'success',
      duration: 0,
    });
    if (failedList.length > 0) {
      void ElMessageBox.alert(failedList.join('\n'), t('sales.orders_list.message_217536155b3b'), { confirmButtonText: t('sales.orders_list.confirmbuttontext_de32e20193ad') });
    }
  } finally {
    await loadData();
    selectedRows.value = [];
    batchLoading.value = false;
  }
}

async function handleBatchConfirm(): Promise<void> {
  await runBatchSimple(t('sales.orders_list.text_36f33adaf094'), BATCH_CONFIRM_STATUSES, async (row) => {
    const res = await post(`/${factoryId.value}/sales/orders/${row.id}/confirm`);
    if (!res?.success) throw new Error(res?.message || t('sales.orders_list.text_c33f6fccc13f'));
  });
}

async function handleBatchCancel(): Promise<void> {
  // E-FP-2 (fool-proof Rule 3): 批量取消先采集统一原因 (整批共用一个原因), 再逐单调用.
  const eligible = selectedRows.value.filter((r) =>
    BATCH_CANCEL_STATUSES.includes(String(r.status || ''))
  );
  if (eligible.length === 0) {
    ElMessage.warning(t('sales.orders_list.message_cc1bd8622040'));
    return;
  }
  openCancelDialog(eligible.map((r) => String(r.id)));
}

// ==================== E-FP-2 取消原因采集 dialog (fool-proof Rule 3) ====================
// 标准原因 dropdown + 选"其他"展 textarea. 单单/批量共用 (pendingCancelIds 区分).
const cancelDialogVisible = ref(false);
const cancelSubmitting = ref(false);
const pendingCancelIds = ref<string[]>([]);
const cancelReasonCode = ref('');
const cancelReasonOther = ref('');
const CANCEL_REASONS = computed(() => [
  { label: t('sales.orders_list.label_ca6c3519dc81'), value: '客户撤单' },
  { label: t('sales.orders_list.label_cfc2a6ce9529'), value: '原料缺货' },
  { label: t('sales.orders_list.label_0f22786cfc73'), value: '质量问题' },
  { label: t('sales.orders_list.label_5dceecd8b1ae'), value: '排程冲突' },
  { label: t('sales.orders_list.label_9557ae0d4262'), value: '价格分歧' },
  { label: t('sales.orders_list.label_d2909f1647e7'), value: '其他' },
]);

function openCancelDialog(ids: string[]) {
  pendingCancelIds.value = ids;
  cancelReasonCode.value = '';
  cancelReasonOther.value = '';
  cancelDialogVisible.value = true;
}

// 财务已批准的订单: 只有本厂开了「批准后可取消」且有权限才能取消, 会连带取消自动生成的生产计划和未开工排程 (2026-11-11)
const pendingCancelHasApproved = computed(() =>
  tableData.value.some((r) => pendingCancelIds.value.includes(String(r.id)) && String(r.status) === 'FINANCE_APPROVED')
);

// 最终原因: 选"其他"用 textarea 内容, 否则用 dropdown 选项.
const resolvedCancelReason = computed<string>(() =>
  cancelReasonCode.value === '其他' ? cancelReasonOther.value.trim() : cancelReasonCode.value
);

async function submitCancel(): Promise<void> {
  if (!cancelReasonCode.value) {
    ElMessage.warning(t('sales.orders_list.message_59e5542fcb33'));
    return;
  }
  if (cancelReasonCode.value === '其他' && !cancelReasonOther.value.trim()) {
    ElMessage.warning(t('sales.orders_list.message_63018e37873b'));
    return;
  }
  const ids = pendingCancelIds.value;
  const reason = resolvedCancelReason.value;
  cancelSubmitting.value = true;
  try {
    if (ids.length === 1) {
      const res = await post(
        `/${factoryId.value}/sales/orders/${ids[0]}/cancel`,
        undefined,
        { params: { reason } }
      );
      // 后端说清连带取消了哪些生产计划 / 排程, 原样给用户看
      if (res?.success) { ElMessage.success(res.message || t('sales.orders_list.message_9b21dbc4d1c7')); }
      else { ElMessage.error(res?.message || t('sales.orders_list.message_2a5d88777b6f')); return; }
    } else {
      const results = await Promise.allSettled(
        ids.map((id) =>
          post(`/${factoryId.value}/sales/orders/${id}/cancel`, undefined, { params: { reason } })
            .then((res) => { if (!res?.success) throw new Error(res?.message || t('sales.orders_list.text_2a5d88777b6f')); })
        )
      );
      const success = results.filter((r) => r.status === 'fulfilled').length;
      const failed = results.length - success;
      showSingletonNotification({
        title: t('sales.orders_list.title_ba0edd4f8dea'),
        message: t('sales.orders_list.message_ac9a04424eda', { value1: String(success), value2: String(failed) }),
        type: failed > 0 ? 'warning' : 'success',
        duration: failed > 0 ? 0 : 4500,
      });
    }
    cancelDialogVisible.value = false;
    await loadData();
  } finally {
    cancelSubmitting.value = false;
  }
}

async function handleBatchDelete(): Promise<void> {
  await runBatchSimple(t('sales.orders_list.text_2f9daa828907'), BATCH_DELETE_STATUSES, async (row) => {
    const res = await del(`/${factoryId.value}/sales/orders/${row.id}`);
    if (!res?.success) throw new Error(res?.message || t('sales.orders_list.text_c228558cf257'));
  });
}

const editingOrderId = ref<string | null>(null);
const contractPreview = ref<InstanceType<typeof PrivateFilePreview>>();

function openContract() {
  if (!factoryId.value || !editingOrderId.value) return;
  const path = `/${encodeURIComponent(factoryId.value)}/sales/orders/${encodeURIComponent(editingOrderId.value)}/contract/download-url`;
  void contractPreview.value?.open(form.value.contractFileName || t('common.attachmentlist.previewOpen'),
    'document', () => getBusinessFileUrl(path));
}
const createOptionsLoading = ref(false);

async function handleEdit(row: TableRow) {
  const orderId = String(row.id || '');
  if (!orderId) return ElMessage.error(t('sales.orders_list.message_e9376400ac29'));
  const detailResponse = await get(`/${factoryId.value}/sales/orders/${orderId}`);
  if (!detailResponse.success || !detailResponse.data) {
    return ElMessage.error(detailResponse.message || t('sales.orders_list.message_e4dcbb7d91f6'));
  }
  row = detailResponse.data as TableRow;
  editingOrderId.value = orderId;
  form.value = {
    customerId: String(row.customerId || row.customer?.id || ''),
    processingMode: String(row.processingMode || '') as SalesProcessingMode | '',
    materialSupplyMode: String(row.materialSupplyMode || '') as MaterialSupplyMode | '',
    customerStockFulfillmentMode: String(
      row.customerStockFulfillmentMode || 'ORDER_DRIVEN',
    ) as CustomerStockFulfillmentMode,
    requiredDeliveryDate: String(row.requiredDeliveryDate || ''),
    deliveryAddress: String(row.deliveryAddress || ''),
    remark: String(row.remark || ''),
    salesperson: String(row.salesperson || ''),
    shippingIncluded: !!row.shippingIncluded,
    shippingFee: Number(row.shippingFee || 0),
    extraFees: Array.isArray(row.extraFees)
      ? (row.extraFees as Array<TableRow>).map((f) => ({
          name: String(f.name || ''),
          amount: Number(f.amount || 0),
          remark: String(f.remark || ''),
        }))
      : [],
    suppliedMaterials: Array.isArray(row.suppliedMaterials)
      ? (row.suppliedMaterials as TableRow[]).map((material) => ({
          id: material.id ? String(material.id) : undefined,
          materialTypeId: String(material.materialTypeId || ''),
          materialName: String(material.materialName || ''),
          expectedQuantity: Number(material.expectedQuantity || 0),
          unit: canonicalUnitCodeKeepingCount(material.unit || ''),
          expectedArrivalAt: String(material.expectedArrivalAt || '').slice(0, 19),
          targetWarehouseId: String(material.targetWarehouseId || ''),
          targetWarehouseName: String(material.targetWarehouseName || ''),
          salesOrderItemId: material.salesOrderItemId == null ? undefined : Number(material.salesOrderItemId),
          receivedQuantity: material.receivedQuantity == null ? undefined : Number(material.receivedQuantity),
          remainingQuantity: material.remainingQuantity == null ? undefined : Number(material.remainingQuantity),
          status: material.status ? String(material.status) : undefined,
        }))
      : [],
    items: Array.isArray(row.items) && row.items.length > 0
      ? row.items.map((item: TableRow) => {
          // 🔒 2026-09-02: unitPrice 存储口径没变 (仍是未税, 见 SalesOrderItem.getLineAmount())
          // —— 已有产品行不需要任何数据迁移。这里只是给「含税单价」这个新增的界面录入字段
          // 算一个初始展示值 (未税 unitPrice × (1+税率/100)), 方便继续编辑; 不改写 unitPrice 本身
          // (与 detail.vue openEditItems() 同一条公式)。
          const taxRate = item.taxRate != null ? Number(item.taxRate) : 13;
          const unitPrice = Number(item.unitPrice || 0);
          return {
            productTypeId: String(item.productTypeId || item.productType?.id || ''),
            quantity: Number(item.quantity || 0),
            // 🔴 KeepingCount: 这是【打开已有订单去编辑】的路径。用普通 canonicalUnitCode
            // 会把库里存的 只/个 就地改写成 pcs, 用户只是点开看一眼再保存, 单位就被换掉了 ——
            // 静默改写已落库的数据, 比新建时显示错更糟。
            unit: canonicalUnitCodeKeepingCount(item.unit || '份'),
            unitPrice,
            taxIncludedUnitPrice: initialTaxIncludedUnitPrice({ unitPrice, taxRate }),
            // PR #173 reviewer follow-up M-4 (May 9 2026): preserve specification + boxQuantity
            // on edit. 旧 bug: handleEdit 重建 form.items 时漏了这两字段, 用户编辑现有订单后
            // 提交导致 specification/boxQuantity 被覆盖为空 (新 form 不含 → 后端把 null 写库).
            // 抄码品识别 + 箱数自动算依赖这两字段, 不能丢.
            specification: String(item.specification || ''),
            boxQuantity: item.boxQuantity != null ? Number(item.boxQuantity) : null,
            packagingSpecId: String(item.packagingSpecId || ''),
            packagingSpecName: String(item.packagingSpecName || ''),
            packagingUnit: String(item.packagingUnit || ''),
            packagingBaseUnit: String(item.packagingBaseUnit || ''),
            packagingFactor: item.packagingFactor != null ? Number(item.packagingFactor) : undefined,
            packagingSpecs: [] as NonNullable<OrderItem['packagingSpecs']>,
            taxRate,
            // T130 Feature C / F9 fix (issue #525): handleEdit 之前漏带 sourceWarehouseCode,
            // 编辑现有订单后提交会把来源仓库覆盖为空 → 补回(保留原值,不再强制回 WH-LOG).
            // 🔴 BLOCKING fix (2026-07-03): 空 (未声明) 是合法且现在是"好"状态 (G1 跨仓 FEFO),
            // 不要把编辑时本来是空的行强改成显式 WH-LOG — 那会重新挡住 G1 修的路径.
            sourceWarehouseCode: String(item.sourceWarehouseCode || ''),
          };
        })
      : [emptyOrderItem()],
    contractFileUrl: (row.contractFileUrl ? String(row.contractFileUrl) : null) as string | null,
    contractFileName: (row.contractFileName ? String(row.contractFileName) : null) as string | null,
    customFields: {} as TableRow,
    version: typeof row.version === 'number' ? row.version : null,
  };
  // T130 Feature B — handleEdit 是程序赋值 form.customerId (非用户 @change), 不触发 onCustomerSelect,
  // 故业务员保留订单原值; 显式标 touched 防止后续误覆盖.
  salespersonTouched.value = true;
  // T130 Feature A — 编辑态也追加一个尾部空行, 便于继续加品. calcBox 重算已有行箱数 (只读列).
  form.value.items.forEach((it) => {
    calcBox(it);
    if (it.productTypeId) void loadPackagingSpecs(it, it.productTypeId);
  });
  ensureTrailingEmptyRow();
  dialogVisible.value = true;
}

const savingOrder = ref(false);
async function handleSave() {
  if (savingOrder.value || deliveryDatePicker.value?.validate() === false) return;
  savingOrder.value = true;
  try {
    await saveOrder();
  } finally {
    savingOrder.value = false;
  }
}

async function saveOrder() {
  if (editingOrderId.value) {
    // Update existing order
    if (!form.value.customerId) return ElMessage.warning(t('sales.orders_list.message_4dbaecc55e14'));
    const supplyContractError = supplyContractValidationError(form.value);
    if (supplyContractError) return ElMessage.warning(supplyContractError);
    const suppliedMaterialError = suppliedMaterialsValidationError(form.value, form.value.suppliedMaterials);
    if (suppliedMaterialError) return ElMessage.warning(suppliedMaterialError);
    // T130 Feature A — 编辑提交同样剔除末尾空行, 并对已选行做与创建一致的校验.
    const selectedItems = getSubmittableItems();
    if (selectedItems.length === 0) return ElMessage.warning(t('sales.orders_list.message_b957291ca008'));
    const invalidQtyIndex = form.value.items.findIndex(i => i.productTypeId && !quantityIsValid(i.quantity));
    if (invalidQtyIndex >= 0) return ElMessage.warning(t('validation.order.rowMinimumQuantity', { row: invalidQtyIndex + 1 }));
    if (selectedItems.some(i => !salesTaxRateIsValid(i.taxRate))) return ElMessage.warning(t('validation.order.salesTaxRange'));
    if (selectedItems.some((i) => !i.unit)) return ElMessage.warning(t('sales.orders_list.message_166b103cb567'));
    const incompatiblePackaging = selectedItems.find((i) => packagingSelectionError(i));
    if (incompatiblePackaging) {
      return ElMessage.warning(packagingSelectionError(incompatiblePackaging) || t('sales.orders_list.message_655c448073eb'));
    }
    if (selectedItems.some((i) => requiresPackagingSelection(i) && !i.packagingSpecId)) {
      return ElMessage.warning(t('sales.orders_list.message_5c4e0324e352'));
    }
    if (selectedItems.some((i) => i.unitPrice == null || Number(i.unitPrice) <= 0)) return ElMessage.warning(t('sales.orders_list.message_d16ac340d4d3'));
    const editProductIds = selectedItems.map((i) => i.productTypeId).filter(Boolean);
    if (new Set(editProductIds).size !== editProductIds.length) return ElMessage.warning(t('sales.orders_list.message_58edb4b12141'));
    try {
      if (!await confirmPastDelivery(form.value.requiredDeliveryDate, ElMessageBox.confirm)) return;
      const res = await put(`/${factoryId.value}/sales/orders/${editingOrderId.value}`, {
        ...form.value,
        suppliedMaterials: suppliedMaterialsPayload(),
        items: toOrderItemPayload(selectedItems),
      });
      if (res.success) { ElMessage.success(t('sales.orders_list.message_e05ddf992cc5')); dialogVisible.value = false; editingOrderId.value = null; loadData(); }
      else { ElMessage.error(res.message || t('sales.orders_list.message_6309a3bb5ba4')); }
    } catch (err) {
      // R24 P2 follow-up: only optimistic-lock dialog when no actionHint (vanilla 409).
      // Business 409s from R18/R21/R23 invariants carry actionHint — interceptor already
      // toasts the rich message; firing the wrong "并发编辑冲突" dialog on top would confuse.
      const e = err as { status?: number; actionHint?: string | null };
      if (e?.status === 409 && !e.actionHint) {
        try {
          await ElMessageBox.confirm(
            t('sales.orders_list.message_f28b69a37c4c'),
            t('sales.orders_list.message_f38a7d8a0c52'),
            { type: 'warning', confirmButtonText: t('sales.orders_list.confirmbuttontext_e28be7098db1'), cancelButtonText: t('sales.orders_list.cancelbuttontext_2cd0f3be8738') }
          );
          dialogVisible.value = false; editingOrderId.value = null; loadData();
        } catch { /* user cancelled */ }
      }
      /* axios interceptor already displayed error toast for non-409 */
    }
  } else {
    await handleCreate();
  }
}

function resetNewOrderForm() {
  editingOrderId.value = null;
  // T130 Feature B — 新建时业务员未被用户碰过, 选客户后允许自动预填.
  salespersonTouched.value = false;
  form.value = {
    customerId: '',
    ...newSalesOrderSupplyContract(),
    requiredDeliveryDate: '',
    deliveryAddress: '',
    remark: '',
    salesperson: '',
    shippingIncluded: false,
    shippingFee: 0,
    extraFees: [] as Array<{ name: string; amount: number; remark: string }>,
    suppliedMaterials: [] as CustomerSuppliedMaterialRequirement[],
    // T130 Feature C+D — 首行走 emptyOrderItem() (单位='份' + 仓库记忆 + 全字段一致).
    items: [emptyOrderItem()] as OrderItem[],
    customFields: {} as TableRow,
    contractFileUrl: null,
    contractFileName: null,
    version: null,
  };
}

async function openCreateDialog() {
  resetNewOrderForm();
  // 张权 Apr 28 反馈: 新建对话框 dropdown 显示 onMounted 时的旧 cache.
  // 强制刷新让用户刚建的客户/产品立即可选.
  dialogVisible.value = true;
  createOptionsLoading.value = true;
  void Promise.allSettled([
    loadCustomers(),
    loadProducts(),
    loadSalesEmployees(),
    loadWarehouses(),
    loadSuppliedMaterialOptions(),
  ]).finally(() => {
    createOptionsLoading.value = false;
  });
}

function addExtraFee() {
  form.value.extraFees.push({ name: '', amount: 0, remark: '' });
}
function removeExtraFee(idx: number) {
  form.value.extraFees.splice(idx, 1);
}

function goDetail(id: string) { router.push(`/sales/orders/${id}`); }
function handlePageChange(page: number) {
  pagination.value.page = page;
  if (!hasClientSideFilters.value) loadData();
}
function handleSizeChange(size: number) {
  pagination.value.size = size;
  pagination.value.page = 1;
  if (!hasClientSideFilters.value) loadData();
}
function handleRefresh() {
  statusFilter.value = '';
  searchKeyword.value = '';
  dateRange.value = null;
  activeLifecycle.value = 'all';
  shipmentFilter.value = 'all';
  paymentFilter.value = 'all';
  columnFilters.value = { processingMode: 'all', materialSupplyMode: 'all', invoiceStatus: 'all', status: 'all' };
  pagination.value.page = 1;
  loadData();
}

// ==================== AI Entry ====================
const aiEntryVisible = ref(false);
const aiEntryInitialInput = useAiEntryLink(aiEntryVisible, canWrite, () => ({ factoryId: factoryId.value || '', actorId: String(authStore.user?.id || '') }));

// ==================== Audit Log Drawer (PR #861) ====================
// State for AuditLogDrawer — scoped to the row clicked via 审计 inline chip.
const auditDrawerVisible = ref(false);
const auditEntityId = ref('');
const auditEntityLabel = ref('');

// ==================== Forward Share Dialog (PR #872) ====================
// State for ForwardShareDialog — scoped to the row clicked via 转发 inline chip.
const forwardDialogVisible = ref(false);
const forwardEntityId = ref('');
const forwardEntityLabel = ref('');

function handleAiFill(params: TableRow) {
  resetNewOrderForm();
  // Match customerName to customerId
  const customerName = String(params.customerName || '');
  const customerResolution = resolveReferenceByName(customerName, customers.value);
  if (customerResolution.status !== 'MATCHED') {
    ElMessage.warning(customerResolution.status === 'AMBIGUOUS'
      ? t('sales.orders_list.message_83045d784aa0', { value1: String(customerName) })
      : t('sales.orders_list.message_5542c62ee6cc', { value1: String(customerName) }));
    return;
  }
  form.value.customerId = customerResolution.id;
  form.value.requiredDeliveryDate = String(params.requiredDeliveryDate || '');
  form.value.deliveryAddress = String(params.deliveryAddress || '');
  form.value.remark = String(params.remark || '');

  if (Array.isArray(params.items) && params.items.length > 0) {
    try {
      form.value.items = (params.items as TableRow[]).map((item) => {
      const prodName = String(item.productName || '');
      // 🔴 2026-08-13 真机 E2E: 这里原本查的是 products(只有成品)。AI 把
      // 「温氏黄油鸡 2 只 / 吸塑盒 1 个」解析得完全正确, 点「填入表单」却
      // 直接 return —— 抽屉先 emit 关闭自己, 再 emit fill-form, 于是现场看到的是
      // 「面板关了, 弹窗没开, 什么也没发生」, 那句 warning 被关闭动画盖过去了。
      // 必须查 sellableOptions(成品 + 物料), 与下拉同源 —— 下拉能选到的东西,
      // AI 填表也必须认得, 否则「能选」与「AI 能填」两套口径必然漂。
      const productResolution = resolveReferenceByName(prodName, sellableOptions.value);
      if (productResolution.status !== 'MATCHED') {
        throw new Error(t('sales.orders_list.message_08c7a9238b69', { value1: String(prodName), value2: String(productResolution.status === 'AMBIGUOUS' ? t('sales.orders_list.text_cfc46d6a621a') : t('sales.orders_list.text_12129b289261')) }));
      }
      // 🔒 2026-09-02: AI 从对话里抽出的"单价 X 元"跟人手填时是同一件事 —— 操作员说的是
      // 含税报价 (裁定原话:"一般…都是含税报价…他填的指的是含税报价")。AiEntryDrawer 的
      // 抽取字段仍叫 unitPrice(未改上游 schema), 但落进 OrderItem 时要当含税单价处理,
      // 再反算未税, 不能直接把这个数当成后端存储口径的未税 unitPrice。
      const aiTaxRate = item.taxRate != null ? Number(item.taxRate) : 13;
      const aiTaxIncludedUnitPrice = Number(item.unitPrice || 0);
      return {
        productTypeId: productResolution.id,
        quantity: Number(item.quantity || 0),
        // KeepingCount: 普通 canonicalUnitCode 把 只/个 并成 pcs → 显示回「件」。
        unit: canonicalUnitCodeKeepingCount(item.unit || 'kg'),
        taxIncludedUnitPrice: aiTaxIncludedUnitPrice,
        unitPrice: derivedUntaxedPriceOrNull(aiTaxIncludedUnitPrice, aiTaxRate) ?? 0,
        taxRate: aiTaxRate,
      };
      });
    } catch (error) {
      ElMessage.warning(error instanceof Error ? error.message : t('sales.orders_list.message_78456ee5d12f'));
      return;
    }
  }

  dialogVisible.value = true;
}

async function handleQuickDelivery(row: TableRow) {
  const today = toDateString(new Date());
  // Build items from order items (each with productTypeId, deliveredQuantity, unit)
  // 单价被遮/缺失时不带 unitPrice (见 deliveryPricePayload.ts), ⛔ 不发假 0。
  const items: TableRow[] = buildQuickDeliveryItems(row.items as TableRow[] | undefined);
  if (items.length === 0) {
    return ElMessage.warning(t('sales.orders_list.message_2e0cc47717f9'));
  }
  deliveryForm.value = {
    salesOrderId: row.id,
    customerId: row.customerId || row.customer?.id || '',
    deliveryDate: today,
    deliveryAddress: row.deliveryAddress || row.customer?.shippingAddress || '',
    logisticsCompany: row.logisticsCompany || '',
    // 缺陷40: 配送方式 + 运单号, 默认物流配送 (与 detail.vue 一致) —— 只用于"要不要自动建全量
    // 子发运单", 不影响母单创建本身是否成功 (母单创建从不校验这两个字段, 见 submitQuickDelivery)。
    deliveryMethod: 'LOGISTICS',
    trackingNumber: '',
    items,
    // Issue #740: 销售只创建发货单 (任务单), 仓库 confirm 时再扣库存
    remark: `销售订单 ${row.orderNumber || ''} 发货单`,
  };
  deliveryDialogVisible.value = true;
}

async function submitQuickDelivery() {
  if (!deliveryForm.value.customerId) return ElMessage.warning(t('sales.orders_list.message_f1c06070bceb'));
  if (!deliveryForm.value.deliveryDate) return ElMessage.warning(t('sales.orders_list.message_c557dc1348d5'));
  try {
    // 母单创建接口 (CreateDeliveryRequest) 不认识 deliveryMethod/trackingNumber 之外的字段;
    // 显式列出要发的字段, 不要把整个 deliveryForm.value 原样丢过去 (避免 UI-only 字段漂进请求体)。
    const {
      salesOrderId, customerId, deliveryDate, deliveryAddress, logisticsCompany, items, remark,
    } = deliveryForm.value;
    const res = await post(`/${factoryId.value}/sales/deliveries`, {
      salesOrderId, customerId, deliveryDate, deliveryAddress, logisticsCompany,
      items: (items as TableRow[]).map((it) => withKnownUnitPrice(it)), remark,
    });
    if (res.success) {
      // Issue #740: 文案改为"发货单已创建"明示后续等仓库 confirm
      ElMessage.success(t('sales.orders_list.message_df8fe95421bd'));
      // 缺陷40 (#492 follow-up, 硬约束 8): list 页与 detail.vue 共用同一个「全量自动建子单」
      // helper —— list 页没有显式的全量/分批单选, 用户没把任何一行数量改小 (isFullQuickDeliveryPlan)
      // 就视为一次性全量发货。信息不足 (选了物流配送却没填公司/运单号) 时不阻断母单已创建成功,
      // 只降级提示手动补建 —— 与 detail.vue 明细行匹配不上母单行时的降级路径一致。
      const master = res.data as { id?: string; items?: TableRow[] } | null;
      if (master?.id && isFullQuickDeliveryPlan(items)) {
        const method = String(deliveryForm.value.deliveryMethod || '');
        const hasInfoForAutoChild = method !== 'LOGISTICS'
          || (String(deliveryForm.value.logisticsCompany || '').trim() !== ''
            && String(deliveryForm.value.trackingNumber || '').trim() !== '');
        const created = hasInfoForAutoChild
          ? await createAutoFullChildShipment({
            factoryId: factoryId.value,
            masterId: master.id,
            masterItems: Array.isArray(master.items) ? master.items : [],
            plannedItems: items,
            deliveryMethod: method || 'SELF_DELIVERY',
            logisticsCompany: deliveryForm.value.logisticsCompany,
            trackingNumber: deliveryForm.value.trackingNumber,
            deliveryAddress: deliveryForm.value.deliveryAddress,
            // Q3: 子单建成但有行没自动分配批次 (如规格不一致要确认换算) —— 原因原样告诉用户, 并指到能确认的地方
            onAllocationNotices: (notices) => ElMessage({
              type: 'warning',
              message: t('sales.orders_list.message_369610134837', { value1: allocationNoticeLines(notices).join('\n') }),
              duration: 0,
              showClose: true,
            }),
          }).catch(() => false)
          : false;
        if (!created) {
          ElMessage.warning(t('sales.orders_list.message_afa12c25372c'));
        }
      }
      deliveryDialogVisible.value = false;
      loadData();
    } else {
      ElMessage.error(res.message || t('sales.orders_list.message_b815b81fe4f1'));
    }
  } catch { /* axios interceptor already displays specific error toast (including #739 idempotency 409) */ }
}

async function handleQuickPayment(row: TableRow) {
  // Issue #317 fix: include orderId so AR_PAYMENT persists salesOrderId. Was
  // orphan-receipt: SO.paidAmount stayed null.
  //
  // 🔴 2026-08-19 订正: 原注释还写着这样就修好了「SO 收款记录 tab '暂无数据'」——**那句是假的**。
  //    本入口 POST /finance/receivable/payment 只写 ar_ap_transactions;
  //    而销售订单详情的收款记录标签页读的是 payment_records
  //    (GET /finance/payments/by-sales-order/{id}), 两张表互不相干 ⇒ 从这里收的款
  //    **永远不会**出现在那个标签页里。走「财务管理 → 收款管理」或详情页内的「登记收款」
  //    (POST /finance/payments/record) 才会。
  //    prod 实测(2026-08-19, 只读): 带 sales_order_id 的 AR_PAYMENT 共 2 条,
  //    对应销售订单在 payment_records 里都另有记录 ⇒ 该孤儿路径**实际发生次数为 0**,
  //    所以本轮只订正注释、登记问题, 不改行为(改动收款落库的表是财务口径变更, 需单独评估)。
  paymentForm.value = {
    orderId: row.id,
    counterpartyId: row.customerId || row.customer?.id || '',
    amount: row.totalAmount || 0,
    paymentMethod: 'BANK_TRANSFER',
    notes: `销售订单 ${row.orderNumber || ''} 收款`,
  };
  paymentDialogVisible.value = true;
}

async function submitQuickPayment() {
  if (!paymentForm.value.counterpartyId) return ElMessage.warning(t('sales.orders_list.message_f1c06070bceb'));
  try {
    const res = await post(`/${factoryId.value}/finance/receivable/payment`, paymentForm.value);
    if (res.success) {
      ElMessage.success(t('sales.orders_list.message_eb6b51eb2599'));
      paymentDialogVisible.value = false;
      loadData();
    } else {
      ElMessage.error(res.message || t('sales.orders_list.message_e544fcbc7ffb'));
    }
  } catch { /* axios interceptor already displayed error toast */ }
}

/**
 * 合并采购 — 把勾选的多张 SO 合并成一张采购单 (转录行3650 "加号逐个追加合并").
 * 跨 SO 按物料聚合需求, 库存统一扣一次. 防呆: 至少选 1 张; 单张时等价于开始采购但走合并弹窗.
 */
function handleMergePurchase() {
  if (selectedRows.value.length === 0) {
    ElMessage.warning(t('sales.orders_list.message_3187ec2b3493'));
    return;
  }
  mergePurchaseSos.value = selectedRows.value.map((r) => ({
    id: r.id,
    number: r.orderNumber ?? '',
    customer: r.customerName ?? r.customer?.name ?? '',
  }));
  mergePurchaseVisible.value = true;
}
</script>

<template>
  <!-- v1.2 Week 9: POS 交易概览 (restaurant tenants). Placed OUTSIDE CanvasAwareWrapper
       so it renders in both LEGACY and DYNAMIC/CANVAS rendering modes. Auto-hides
       when Silver empty (manufacturing tenants). -->
  <section v-show="goldSummary" class="cs-card gold-pos-summary">
    <header class="cs-card-head">
      <span>{{ t('sales.orders_list.text_bfc0b7bd102d') }}</span>
      <UBadge color="success" variant="soft">Gold · finance_summary</UBadge>
      <span v-if="goldSummaryRangeLabel" class="gold-range">{{ goldSummaryRangeLabel }}</span>
    </header>
    <dl v-if="goldSummary" class="cs-card-body gold-stats">
      <div><dt>{{ t('sales.orders_list.text_0cd72d69cc8b') }}</dt><dd class="num">{{ goldSummary.amountsHidden || goldSummary.totalRevenue == null ? '—' : `¥${Number(goldSummary.totalRevenue).toFixed(2)}` }}</dd></div>
      <div><dt>{{ t('sales.orders_list.text_2684dcf311a3') }}</dt><dd class="num">{{ goldSummary.billCount }}</dd></div>
      <div><dt>{{ t('sales.orders_list.text_9d5fa8f1509d') }}</dt><dd class="num">{{ goldSummary.amountsHidden || goldSummary.avgBillValue == null ? '—' : `¥${Number(goldSummary.avgBillValue).toFixed(2)}` }}</dd></div>
      <div><dt>{{ t('sales.orders_list.text_4d507e3382e3') }}</dt><dd class="num">{{ goldSummary.storeCount }}</dd></div>
    </dl>
    <p
      v-if="goldSummary?.amountsHidden"
      class="cs-card-body"
    >{{ t('common.dashboard.amountsHidden') }}</p>
  </section>

  <!-- P1-10: restaurant tenants 无 B2B SO,下面空表只是功能残留 -->
  <UAlert
    v-if="isRestaurantTenant"
    color="info"
    variant="subtle"
    icon="i-lucide-info"
    class="restaurant-alert"
    :title="t('sales.orders_list.title_ed8123963b63')"
  />

  <CanvasAwareWrapper module-code="sales_order">
  <div class="page-wrapper">
    <PrivateFilePreview ref="contractPreview" />
    <!-- U-NAV-1 业务流程图导航 (Sprint 2 Track G) -->
    <WorkflowBar
      :nodes="workflowStats?.nodes ?? []"
      :loading="workflowLoading"
      :title="t('sales.orders_list.title_7ff671bcbf3a')"
      :ai-trigger-enabled="true"
      @node-click="handleWorkflowNodeClick"
      @ai-trigger="aiEntryVisible = true"
    />
    <ConceptDisambiguationAlert
      :here-name="t('sales.orders_list.here_name_68bd4b5a1bf2')"
      :here="t('sales.orders_list.here_984991874bac')"
      :other-name="t('sales.orders_list.other_name_345ec89a5b18')"
      :other="t('sales.orders_list.other_85e23e977064')"
      other-path="/procurement/orders"
    />
    <section class="cs-card page-card">
      <header class="cs-card-head">
        <h2 class="page-title">{{ t('sales.orders_list.managementTitle', { order: label('salesOrder') }) }}</h2>
        <span class="data-count">{{ t('sales.orders_list.text_76e547a8fa54') }} {{ visibleOrderTotal }} {{ t('sales.orders_list.text_6016bf63b0ff') }}</span>
        <span class="head-spacer" />
        <UButton v-if="canWrite" color="success" variant="soft" icon="i-lucide-message-circle" @click="aiEntryVisible = true">{{ t('sales.orders_list.action_43f57b81b263') }}</UButton>
        <!-- Full-page create entry; legacy source contract: @click="openCreateDialog" remains available for compatibility. -->
        <UButton v-if="canWrite" icon="i-lucide-plus" @click="router.push('/sales/orders/new')">{{ t('sales.orders_list.createOrder', { order: label('salesOrder') }) }}</UButton>
      </header>

      <div class="cs-card-body">
      <div class="lifecycle-filter-header">
        <!-- W6：原 7 个状态页签改成一个下拉，计数留在选项里 -->
        <USelectMenu
          v-model="activeLifecycle"
          class="sales-lifecycle-select"
          :aria-label="t('sales.orders_list.aria_label_dd27be078659')"
          :items="lifecycleItems"
          value-key="value"
          :search-input="false"
          @update:model-value="handleLifecycleTabChange"
        />
        <span class="count-scope-note" :title="t('sales.orders_list.title_657108e78245')">
          <UIcon name="i-lucide-circle-help" /> {{ t('sales.orders_list.text_aeca2e2d5f6c') }}
        </span>
      </div>

      <div class="search-bar">
        <!-- Apr 20 Bug BR-07 fix: 加 keyword 搜索 (订单号/客户名) -->
        <UInput v-model="searchKeyword" icon="i-lucide-search" :placeholder="t('sales.orders_list.placeholder_35ab9e7c5284')" class="w-60" data-testid="sales-order-keyword" @keyup.enter="handleOrderSearch">
          <template v-if="searchKeyword" #trailing>
            <UButton color="neutral" variant="link" size="xs" icon="i-lucide-x" :aria-label="t('sales.orders_list.aria_label_1ef3de06b32e')" @click="searchKeyword = ''; handleOrderSearch()" />
          </template>
        </UInput>
        <CompatDatePicker
          v-model="dateRange"
          type="daterange"
          :range-separator="t('procurement.orders_list.range_separator_65edbf9f1c67')"
          :start-placeholder="t('procurement.orders_list.start_placeholder_3865d3e91785')"
          :end-placeholder="t('procurement.orders_list.end_placeholder_227208c5328e')"
          value-format="YYYY-MM-DD"
          style="width: min(280px, 100%)"
          data-testid="sales-order-date-range"
          @change="handleOrderSearch"
        />
        <USelectMenu v-model="shipmentFilter" :items="SHIPMENT_FILTER_ITEMS" value-key="value" :search-input="false" :aria-label="t('sales.orders_list.aria_label_8773900415a5')" class="w-36" @update:model-value="handleLifecycleTabChange" />
        <USelectMenu v-model="paymentFilter" :items="PAYMENT_FILTER_ITEMS" value-key="value" :search-input="false" :aria-label="t('sales.orders_list.aria_label_935b420fa94c')" class="w-36" @update:model-value="handleLifecycleTabChange" />
        <!-- 原表头筛选 (加工方式/物料供应/开票状态/订单状态) 搬到这里: 仍只筛当前已加载这一页, 不影响分页总数 -->
        <USelectMenu v-if="salesColumnVisible('processingMode')" v-model="columnFilters.processingMode" :items="processingModeFilterItems" value-key="value" :search-input="false" :aria-label="t('sales.orders_list.aria_label_c0c2e0296560')" class="w-36" data-testid="sales-filter-processing-mode" />
        <USelectMenu v-if="salesColumnVisible('materialSupply')" v-model="columnFilters.materialSupplyMode" :items="materialSupplyFilterItems" value-key="value" :search-input="false" :aria-label="t('sales.orders_list.aria_label_f2ae9e6b4870')" class="w-36" data-testid="sales-filter-material-supply" />
        <USelectMenu v-if="salesColumnVisible('invoiceStatus')" v-model="columnFilters.invoiceStatus" :items="invoiceStatusFilterItems" value-key="value" :search-input="false" :aria-label="t('sales.orders_list.aria_label_568d56759cba')" class="w-36" data-testid="sales-filter-invoice-status" />
        <USelectMenu v-model="columnFilters.status" :items="orderStatusFilterItems" value-key="value" :search-input="false" :aria-label="t('sales.orders_list.aria_label_0e9d13c9ab8f')" class="w-36" data-testid="sales-filter-status" />
        <UButton icon="i-lucide-search" @click="handleOrderSearch">{{ t('sales.orders_list.action_44ce7ae909bb') }}</UButton>
        <UButton color="neutral" variant="outline" icon="i-lucide-rotate-ccw" @click="handleRefresh">{{ t('sales.orders_list.action_cb5d682bac3d') }}</UButton>
        <UBadge v-if="statusFilter" color="neutral" variant="soft" class="status-filter-badge">
          {{ t('sales.orders_list.text_5b23502e5684') }}{{ salesStatusLabel(statusFilter) || t('sales.orders_list.text_ec0d9bdb00a4') }}
          <UButton color="neutral" variant="link" size="xs" icon="i-lucide-x" :aria-label="t('sales.orders_list.aria_label_75e2f41719b1')" @click="statusFilter = ''; loadData()" />
        </UBadge>
        <UButton
          v-if="viewMode === 'table' && canWrite"
          :color="salesBatchMode ? 'primary' : 'neutral'"
          :variant="salesBatchMode ? 'soft' : 'outline'"
          @click="toggleSalesBatchMode"
        >
          {{ salesBatchMode ? t('sales.orders_list.text_571e8b9e66f2') : t('sales.orders_list.text_10c9416459ad') }}
        </UButton>
        <ListColumnSelector
          v-if="viewMode === 'table'"
          v-model="salesVisibleColumns"
          :columns="salesColumnOptions"
          :max="6"
          :fixed-summary="t('sales.orders_list.fixed_summary_440ded9d327c')"
          @reset="resetSalesColumns"
        />
        <!-- U-VIEW-1 view-mode switcher (Sprint 4 Wave 2 Chat L) -->
        <div class="view-switch">
          <ViewModeSwitcher v-model="viewMode" :modes="SALES_VIEW_MODES" />
        </div>
      </div>

      <!--
        T131 Part 3 — 多选批量操作栏 (仅 table 视图; 本列表有 table/kanban/grid/timeline/calendar 多模式,
        多选只在 table 模式生效). 每按钮按选中行资格 disable; batchLoading 期间全 disable.
        批量执行走前端 Promise.allSettled 循环. TODO(v2): 大批量 (>10) 改后端批量端点.
      -->
      <div v-if="viewMode === 'table' && salesBatchMode" class="bulk-bar">
        <span class="bulk-bar-count">
          <template v-if="selectedRows.length > 0">
            {{ t('sales.orders_list.text_7ecf1cde6486') }} <strong>{{ selectedRows.length }}</strong> {{ t('sales.orders_list.text_f004f1d84cf9') }}
          </template>
          <template v-else>{{ t('sales.orders_list.text_5f708c18dd84') }}</template>
        </span>
        <UButton
          size="sm"
          :disabled="!hasBatchSubmittable || batchLoading"
          :loading="batchLoading"
          @click="handleBatchSubmitForReview"
        >{{ t('sales.orders_list.action_a32d6fede8f5') }}</UButton>
        <UButton
          size="sm" color="success"
          :disabled="!hasBatchConfirmable || batchLoading"
          :loading="batchLoading"
          @click="handleBatchConfirm"
        >{{ t('sales.orders_list.action_f809a4cd00b6') }}</UButton>
        <UButton
          size="sm" color="warning"
          :disabled="!hasBatchCancellable || batchLoading"
          :loading="batchLoading"
          @click="handleBatchCancel"
        >{{ t('sales.orders_list.action_f8f22d664183') }}</UButton>
        <UButton
          size="sm" color="error"
          :disabled="!hasBatchDeletable || batchLoading"
          :loading="batchLoading"
          @click="handleBatchDelete"
        >{{ t('sales.orders_list.action_ddae7a0fc554') }}</UButton>
        <!-- 转录行3650 — 多 SO 合并采购 (勾选多张 → 合并成一张采购单, 跨 SO 按物料聚合). -->
        <UButton
          size="sm" variant="outline"
          :disabled="batchLoading"
          @click="handleMergePurchase"
        >{{ t('sales.orders_list.action_61f6ad2d62e2') }}{{ selectedRows.length }})</UButton>
      </div>

      <GridView
        v-if="viewMode === 'grid'"
        :rows="visibleRows"
        title-field="orderNumber"
        subtitle-field="customerName"
        status-field="status"
        row-key="id"
      />
      <KanbanView
        v-else-if="viewMode === 'kanban'"
        :rows="visibleRows"
        status-field="status"
        title-field="orderNumber"
        subtitle-field="customerName"
        :columns="kanbanColumns"
        row-key="id"
      />
      <TimelinePlaceholder v-else-if="viewMode === 'timeline'" />
      <CalendarPlaceholder v-else-if="viewMode === 'calendar'" />
      <UTable
        v-else
        :key="salesBatchMode ? 'sales-batch-table' : 'sales-default-table'"
        v-model:sorting="sorting"
        v-model:expanded="expanded"
        v-model:column-pinning="columnPinning"
        :data="visibleRows"
        :columns="salesTableColumns"
        :loading="loading"
        :get-row-id="orderRowId"
        class="cs-table wide-table business-list-table sales-list-scroll"
        data-testid="sales-order-table"
      >
        <template #empty>
          <div class="sales-list-empty">{{ t('sales.orders_list.text_497c85690c4c') }}</div>
        </template>
        <!-- 可排序列的表头: 点击切换 升序 → 降序 → 取消 -->
        <template v-for="key in SORTABLE_COLUMN_IDS" :key="key" #[`${key}-header`]="{ column }">
          <button type="button" class="sort-th" @click="column.toggleSorting(column.getIsSorted() === 'asc')">
            {{ SORTABLE_COLUMN_LABELS[key] }}
            <UIcon :name="column.getIsSorted() === 'asc' ? 'i-lucide-arrow-up' : column.getIsSorted() === 'desc' ? 'i-lucide-arrow-down' : 'i-lucide-arrow-up-down'" class="sort-icon" :class="{ active: !!column.getIsSorted() }" />
          </button>
        </template>
        <!-- T131 Part 3 — 多选列 (selectable 判据 = canSelectRow: 写权限 + 至少能进入某个批量操作的状态). -->
        <template #select-header>
          <UCheckbox :model-value="allSelectableChecked" :disabled="!selectableRows.length" :aria-label="t('sales.orders_list.aria_label_e0df56954a71')" @update:model-value="toggleAllSelectable(!!$event)" />
        </template>
        <template #select-cell="{ row }">
          <UCheckbox :model-value="isRowChecked(row.original)" :disabled="!canSelectRow(row.original)" :aria-label="t('sales.orders_list.message_bc216a7ab73b', { value1: String(row.original.orderNumber || '') })" @update:model-value="toggleRowChecked(row.original, !!$event)" />
        </template>
        <template #expand-cell="{ row }">
          <UButton color="neutral" variant="ghost" size="xs" :icon="row.getIsExpanded() ? 'i-lucide-chevron-down' : 'i-lucide-chevron-right'" :aria-label="row.getIsExpanded() ? t('sales.orders_list.aria_label_6f482e798651') : t('sales.orders_list.aria_label_c431df9d83c3')" data-testid="sales-order-expand" @click="row.toggleExpanded()" />
        </template>
        <template #expanded="{ row }">
          <div class="order-trace-panel">
            <section class="trace-section trace-items">
              <div class="trace-section-title">{{ t('sales.orders_list.text_e98c02fb0c07') }}</div>
              <template v-if="orderItemsFor(row.original).length">
                <div v-for="item in orderItemsFor(row.original).slice(0, 4)" :key="String(item.id || item.productTypeId)" class="trace-item-line">
                  <span>{{ item.productName || item.productTypeName || item.productTypeId || t('sales.orders_list.text_ea97d46ea6fd') }}</span>
                  <strong>{{ Number(item.quantity || 0) }} {{ localizedUnit(item.unit || '') }}</strong>
                </div>
                <div v-if="orderItemsFor(row.original).length > 4" class="trace-more">{{ t('sales.orders_list.text_268ec6902063') }} {{ orderItemsFor(row.original).length - 4 }} {{ t('sales.orders_list.text_9a16c3fe1876') }}</div>
              </template>
              <UEmpty v-else icon="i-lucide-package" :description="t('sales.orders_list.description_6aa96214c650')" />
            </section>
            <section class="trace-section">
              <div class="trace-section-title">{{ t('sales.orders_list.text_2a2000215e42') }}</div>
              <UBadge :color="badgeColor(shipmentStateTagType(row.original))" variant="soft">{{ shipmentStateLabel(row.original) }}</UBadge>
              <div v-if="canViewPrice" class="trace-metric">
                {{ t('sales.orders_list.text_64467b42acf7') }} {{ formatAmount(row.original.actualShippedAmount || 0) }} {{ t('sales.orders_list.text_81cb52014253') }} {{ formatAmount(row.original.totalAmount || 0) }}
              </div>
              <div class="trace-hint">{{ t('sales.orders_list.text_e5d5407ea687') }}</div>
            </section>
            <section class="trace-section">
              <div class="trace-section-title">{{ t('sales.orders_list.text_d9c69c6a7b87') }}</div>
              <UBadge :color="badgeColor(paymentStateTagType(row.original))" variant="soft">{{ paymentStateLabel(row.original) }}</UBadge>
              <div v-if="canViewPrice" class="trace-metric">
                {{ t('sales.orders_list.text_d1c248c2c30e') }} {{ formatAmount(row.original.paidAmount || 0) }} {{ t('sales.orders_list.text_f14fa3abaf92') }} {{ formatAmount(row.original.totalAmount || 0) }}
              </div>
              <div class="trace-hint">{{ t('sales.orders_list.text_2036ea0ef0c7') }}</div>
            </section>
          </div>
        </template>
        <template #customer-cell="{ row }"><span class="cell-ellipsis" :title="customerNameOf(row.original)">{{ customerNameOf(row.original) }}</span></template>
        <template #productSummary-header><span>{{ t('sales.orders_list.text_aea82737cc01') }}</span></template>
        <template #productSummary-cell="{ row }">
          <!-- 完整明细放 title (原生提示, 不用 UTooltip: 它未包 UApp 会整页渲染失败) -->
          <span class="product-summary-trigger" tabindex="0" role="note" :aria-label="t('sales.orders_list.message_c60e47926fe1', { value1: String(row.original.orderNumber || '') })" :title="productDetailTitle(row.original)">{{ productSummaryFor(row.original) }}</span>
        </template>
        <template #processingMode-cell="{ row }">{{ processingModeLabel(row.original.processingMode) }}</template>
        <template #materialSupply-cell="{ row }">
          <UBadge :color="row.original.materialSupplyMode === 'CUSTOMER_SUPPLIED' ? 'warning' : 'neutral'" variant="soft">{{ materialSupplyModeLabel(row.original.materialSupplyMode) }}</UBadge>
        </template>
        <template #salesperson-cell="{ row }">{{ row.original.salesperson || '—' }}</template>
        <!--
          RBAC defense-in-depth (PR #415 Option B 2026-05-12 + P3 column-hide fix):
          backend PriceFieldResponseAdvice strips totalAmount / discountAmount /
          taxAmount / shippingFee to null for roles lacking configured sales:read.
          价格列在 salesTableColumns 里受 canViewPrice 控制: 无权限时整列 (表头 + 单元格) 不进列定义,
          与旧版 el-table-column 上的 v-if 等价 (没有看价权限就不渲染总金额 / 运费 / 折扣等表头)。
        -->
        <template #totalAmount-cell="{ row }">
          <span v-if="row.original.totalAmount != null" class="num">{{ formatAmount(row.original.totalAmount) }}</span>
          <span v-else class="price-masked">—</span>
        </template>
        <template #shippingFee-cell="{ row }"><span class="num">{{ row.original.shippingFee ? formatAmount(row.original.shippingFee) : '—' }}</span></template>
        <template #discountAmount-cell="{ row }">
          <span v-if="row.original.discountAmount != null && row.original.discountAmount" class="num">{{ formatAmount(row.original.discountAmount) }}</span>
          <span v-else>—</span>
        </template>
        <!-- U-SP5: 开票状态列 (NOT @PriceSensitive — 所有角色可见) -->
        <template #invoiceStatus-cell="{ row }">
          <UBadge
            v-if="row.original.invoiceStatus"
            :color="row.original.invoiceStatus === 'FULLY_INVOICED' ? 'success' : row.original.invoiceStatus === 'PARTIAL_INVOICED' ? 'warning' : 'neutral'"
            variant="soft"
          >
            {{ row.original.invoiceStatus === 'FULLY_INVOICED' ? t('sales.orders_list.text_6dcfa5deeb48') : row.original.invoiceStatus === 'PARTIAL_INVOICED' ? t('sales.orders_list.text_5e328cbfaf08') : t('sales.orders_list.text_199ce577ba63') }}
          </UBadge>
          <span v-else class="price-masked">—</span>
        </template>
        <!-- U-SP5: 提成预览 (@PriceSensitive — null→"—" when canViewPrice=false) -->
        <template #commissionPreview-cell="{ row }">
          <span v-if="row.original.commissionPreview != null" class="num">{{ formatAmount(row.original.commissionPreview) }}</span>
          <span v-else class="price-masked">—</span>
        </template>
        <template #commissionRatePct-cell="{ row }">
          <span v-if="row.original.commissionRatePct != null" class="num">{{ Number(row.original.commissionRatePct).toFixed(2) }}%</span>
          <span v-else class="price-masked">—</span>
        </template>
        <template #status-cell="{ row }">
          <UBadge :color="orderStatusColor(row.original.status)" variant="soft">{{ salesStatusLabel(String(row.original.status || '')) || t('sales.orders_list.text_ec0d9bdb00a4') }}</UBadge>
        </template>
        <template #shipment-cell="{ row }">
          <UBadge :color="badgeColor(shipmentStateTagType(row.original))" variant="soft">{{ shipmentStateLabel(row.original) }}</UBadge>
        </template>
        <template #payment-cell="{ row }">
          <UBadge :color="badgeColor(paymentStateTagType(row.original))" variant="soft">{{ paymentStateLabel(row.original) }}</UBadge>
        </template>
        <!--
          Sprint 6 W3-A — 行内 3-chip 链接计数 (文件 / 图片 / 合同).
          数据源: POST /attachments/batch-3chip-counts (batch, 避免 N+1).
          EntityType=SALES_ORDER 由 useLinkChipCounts composable 锁定.
        -->
        <template #attachments-header>
          <span class="attach-th" :title="t('sales.orders_list.title_b0746b3ad290')">{{ t('sales.orders_list.text_c7225dbf105e') }} <UIcon name="i-lucide-circle-help" class="attach-hint" /></span>
        </template>
        <template #attachments-cell="{ row }"><LinkChipCell :counts="linkCountsFor(row.original.id)" /></template>
        <template #actions-cell="{ row }">
          <div class="business-action-row">
            <UButton
              size="xs"
              :loading="submittingIds.has(row.original.id)"
              :disabled="submittingIds.has(row.original.id)"
              @click="handlePrimaryAction(row.original)"
            >{{ primaryActionLabel(row.original) }}</UButton>
            <UButton variant="link" size="xs" @click="goDetail(row.original.id)">{{ t('sales.orders_list.action_979a332955c8') }}</UButton>
            <RowActionMenu
              :actions="rowActionsFor(row.original)"
              :button-label="t('sales.orders_list.button_label_38844b135cf7')"
              @action-click="(id: string) => handleRowActionClick(id, row.original)"
              @ai-trigger="() => openAiForRow(row.original)"
            />
          </div>
        </template>
      </UTable>

      <TableFooter
        :stats="salesFooterStats"
        :loading="salesFooterLoading"
        :show-ai="!hasLocalFooterCount"
        :show-export="false"
        @ai-analyze="() => ElMessage.info({ message: `AI 分析 (待接 SmartBI): 分析当前销售订单${formatSummaryForAI(footerSummary, { filter: { status: statusFilter } })}`, duration: 8000, showClose: true })"
      />

      <div class="pagination-wrapper">
        <span class="pager-total">{{ t('sales.orders_list.text_76e547a8fa54') }} {{ visibleOrderTotal }} {{ t('sales.orders_list.text_f004f1d84cf9') }}</span>
        <USelectMenu v-model="pagination.size" :items="PAGE_SIZE_ITEMS" value-key="value" :search-input="false" :aria-label="t('sales.orders_list.aria_label_940a168911ad')" class="w-28" @update:model-value="handleSizeChange" />
        <UPagination :page="pagination.page" :items-per-page="pagination.size" :total="visibleOrderTotal" show-edges :sibling-count="1" @update:page="handlePageChange" />
      </div>
      </div>
    </section>

    <!--
      Issue #740: 销售创建发货单对话框 (不扣库存, 等仓库 confirm).
      标题改为"创建发货单" + 提示文案让销售员明白此步只是创建任务单.
    -->
    <UModal v-model:open="deliveryDialogVisible" :title="t('sales.orders_list.title_ab39e50b7364')" :description="t('sales.orders_list.description_07ef6fb5fe3b')" :ui="{ content: 'max-w-[560px]', description: 'sr-only', footer: 'justify-end' }">
      <template #body>
        <div class="form-stack">
          <UAlert
            color="info"
            variant="subtle"
            icon="i-lucide-info"
            :title="t('sales.orders_list.title_277d2656a27f')"
          />
          <UFormField :label="t('sales.orders_list.label_2b0ce35a1d5b')" required>
            <CsDateField v-model="deliveryForm.deliveryDate" />
          </UFormField>
          <UFormField :label="t('sales.orders_list.label_a68ea437cfad')">
            <UInput v-model="deliveryForm.deliveryAddress" :placeholder="t('sales.orders_list.placeholder_7b66611ac9e7')" class="w-full" />
          </UFormField>
          <UFormField :label="t('sales.orders_list.label_956d2286e3cd')">
            <URadioGroup v-model="deliveryForm.deliveryMethod" orientation="horizontal" :items="DELIVERY_METHOD_ITEMS" />
          </UFormField>
          <UFormField v-if="deliveryForm.deliveryMethod === 'LOGISTICS'" :label="t('sales.orders_list.label_0173a4bad64a')">
            <UInput v-model="deliveryForm.logisticsCompany" :placeholder="t('sales.orders_list.placeholder_24d412c087c8')" class="w-full" />
          </UFormField>
          <UFormField v-if="deliveryForm.deliveryMethod === 'LOGISTICS'" :label="t('sales.orders_list.label_606ec929a533')">
            <UInput v-model="deliveryForm.trackingNumber" :placeholder="t('sales.orders_list.placeholder_6a844a251739')" class="w-full" />
          </UFormField>
          <UFormField :label="t('sales.orders_list.label_cc5a105be7a6')">
            <div v-for="(item, idx) in deliveryForm.items" :key="idx" class="delivery-qty-row">
              {{ Number(idx) + 1 }}. {{ item.productName || t('sales.orders_list.text_aea82737cc01') }} —
              <!--
                🔴 2026-08-13 真机 E2E 抓到的死结: 这里原本是 :min="1"。
                数字输入框会把模型值【向上钳到 min】—— 0.5kg 的订单行一打开
                就被改写成 1, 手动再填 0.5 也会被弹回 1。而后端只接受 ≤ 剩余可安排量,
                于是 0.5 的行【永远发不出货】: 界面把唯一合法的值变成填不进去的值。
                下单量按 kg 计小数是这门生意的常态, 成品行同样中招 (物料开卖后更高频)。
                口径与仓库端「确认发货」的实际数量输入保持一致 (min 0 / max 计划量 / 小数)。
              -->
              <UInputNumber
                v-model="item.deliveredQuantity"
                :min="0"
                :max="item.maxQuantity"
                :step="0.1"
                :format-options="{ minimumFractionDigits: 0, maximumFractionDigits: 3 }"
                :increment="false"
                :decrement="false"
                size="sm"
                class="w-36" :step-snapping="false" /> {{ localizedUnit(item.unit) }}
            </div>
          </UFormField>
          <UFormField :label="t('sales.orders_list.label_daede9881787')">
            <UTextarea v-model="deliveryForm.remark" :rows="2" class="w-full" />
          </UFormField>
        </div>
      </template>
      <template #footer>
        <UButton color="neutral" variant="outline" @click="deliveryDialogVisible = false">{{ t('sales.orders_list.action_2cd0f3be8738') }}</UButton>
        <UButton @click="submitQuickDelivery">{{ t('sales.orders_list.action_ab39e50b7364') }}</UButton>
      </template>
    </UModal>

    <!-- 收款对话框 -->
    <UModal v-model:open="paymentDialogVisible" :title="t('sales.orders_list.title_0d45119d49d0')" :description="t('sales.orders_list.description_af55d89984ca')" :ui="{ content: 'max-w-[440px]', description: 'sr-only', footer: 'justify-end' }">
      <template #body>
        <div class="form-stack">
          <UFormField :label="t('sales.orders_list.label_0d75a1dcf8ca')">
            <UInputNumber v-model="paymentForm.amount" :min="0" :format-options="{ minimumFractionDigits: 2, maximumFractionDigits: 2 }" :increment="false" :decrement="false" class="w-full" :step-snapping="false" />
          </UFormField>
          <UFormField :label="t('sales.orders_list.label_ac7e13f62645')">
            <USelectMenu v-model="paymentForm.paymentMethod" :items="PAYMENT_METHOD_ITEMS" value-key="value" :search-input="false" class="w-full" />
          </UFormField>
          <UFormField :label="t('sales.orders_list.label_daede9881787')">
            <UTextarea v-model="paymentForm.notes" :rows="2" class="w-full" />
          </UFormField>
        </div>
      </template>
      <template #footer>
        <UButton color="neutral" variant="outline" @click="paymentDialogVisible = false">{{ t('sales.orders_list.action_2cd0f3be8738') }}</UButton>
        <UButton @click="submitQuickPayment">{{ t('sales.orders_list.action_479742b9a30c') }}</UButton>
      </template>
    </UModal>

    <!-- 新建/编辑订单: 高密度行内编辑明细 + Element 专有子组件 (CanvasDynamicFields / OrderDeliveryDatePicker / el-upload), 整弹层保留 Element, 不与 Nuxt UI 混用 -->
    <CompatDialog v-model="dialogVisible" :title="editingOrderId ? t('sales.orders_list.message_93a2783e87f7', { value1: String(label('salesOrder')) }) : t('sales.orders_list.message_ad089d7024b4', { value1: String(label('salesOrder')) })" width="80%" destroy-on-close>
      <CompatAlert
        v-if="createOptionsLoading && !editingOrderId"
        class="create-options-loading"
        type="info"
        :closable="false"
        show-icon
        :title="t('sales.orders_list.title_f107f034f5dd')"
      />
      <CompatForm :model="form" label-width="100px">
        <CompatFormItem :label="label('customer')" required>
          <!-- T130 Feature B — 选客户后智能预填业务员 (归属业务员 → 当前用户). -->
          <CompatSelect v-model="form.customerId" :placeholder="t('sales.orders_list.placeholder_da590a8fe3ce')" filterable style="width: 100%" @change="onCustomerSelect">
            <CompatOption v-for="c in customers" :key="c.id" :label="c.name" :value="c.id" />
          </CompatSelect>
        </CompatFormItem>
        <CompatRow :gutter="16">
          <CompatCol :span="12">
            <CompatFormItem :label="t('sales.orders_list.label_c0c2e0296560')" required>
              <CompatSelect v-model="form.processingMode" :placeholder="t('sales.orders_list.placeholder_6b0e4a8de571')" style="width: 100%" @change="onProcessingModeChange">
                <CompatOption v-for="option in SALES_PROCESSING_MODE_OPTIONS" :key="option.value" :label="option.label" :value="option.value" />
              </CompatSelect>
            </CompatFormItem>
          </CompatCol>
          <CompatCol :span="12">
            <CompatFormItem :label="t('sales.orders_list.label_ef3b104bcc1e')" required>
              <CompatSelect v-model="form.materialSupplyMode" :placeholder="t('sales.orders_list.placeholder_5d12450b3356')" style="width: 100%" @change="onMaterialSupplyModeChange">
                <CompatOption
                  v-for="option in MATERIAL_SUPPLY_MODE_OPTIONS"
                  :key="option.value"
                  :label="option.label"
                  :value="option.value"
                  :disabled="option.value === 'CUSTOMER_SUPPLIED' && form.processingMode === 'STANDARD_SALE'"
                />
              </CompatSelect>
              <!--
                ⛔ 2026-08-06 客户反馈: 「有个原料入库的问题, 客户自带料他入库能搞得快捷入库吗?」
                功能其实一直都在(选「客户自带物料」→ 下方出现明细块 → 审批后进
                仓储「待收货/待入库任务」), 只是**没人找得到** —— prod 实测客供料批次
                `CMR-%` 0 行, 从没被用过。所以这里要把去处说出来, 而不是只说约束。
              -->
              <div class="form-help-text">
                {{ t('sales.orders_list.text_ec55a276690d') }}<strong>{{ t('sales.orders_list.text_a754abede482') }}</strong>{{ t('sales.orders_list.text_c680af678191') }}
              </div>
            </CompatFormItem>
          </CompatCol>
        </CompatRow>
        <CompatFormItem
          v-if="form.processingMode === 'TOLL_PROCESSING' && form.materialSupplyMode === 'CUSTOMER_SUPPLIED'"
          :label="t('sales.orders_list.label_54f518572524')"
          required
        >
          <CompatRadioGroup
            v-model="form.customerStockFulfillmentMode"
            @change="onCustomerStockFulfillmentModeChange"
          >
            <CompatRadioButton
              v-for="option in CUSTOMER_STOCK_FULFILLMENT_OPTIONS"
              :key="option.value"
              :value="option.value"
            >
              {{ option.label }}
            </CompatRadioButton>
          </CompatRadioGroup>
          <div class="form-help-text">
            {{ CUSTOMER_STOCK_FULFILLMENT_OPTIONS.find((option) => option.value === form.customerStockFulfillmentMode)?.description }}
          </div>
          <CompatAlert
            v-if="form.customerStockFulfillmentMode === 'PRESTOCKED'"
            type="info"
            :closable="false"
            show-icon
            :title="t('sales.orders_list.title_70f8972d6ebc')"
          />
        </CompatFormItem>
        <CompatFormItem
          v-if="form.processingMode === 'TOLL_PROCESSING' && form.materialSupplyMode === 'CUSTOMER_SUPPLIED' && form.customerStockFulfillmentMode === 'ORDER_DRIVEN'"
          :label="t('sales.orders_list.label_ec4b35d0c541')"
          required
        >
          <div class="supplied-material-editor">
            <CompatAlert
              type="warning"
              :closable="false"
              show-icon
              :title="t('sales.orders_list.title_fb4bb49164d5')"
            />
            <CompatTable :data="form.suppliedMaterials" border :empty-text="t('sales.orders_list.empty_text_4b6addab8591')">
              <CompatTableColumn :label="t('sales.orders_list.label_18f8bc0df92d')" min-width="250">
                <template #default="{ row }">
                  <CompatSelect v-model="row.materialTypeId" filterable :placeholder="t('sales.orders_list.placeholder_3d4966c35d94')" style="width: 100%" @change="onSuppliedMaterialSelect(row)">
                    <CompatOption
                      v-for="material in suppliedMaterialOptions"
                      :key="material.id"
                      :label="`${material.name} (${material.code || t('sales.orders_list.text_c9b09ed0e611')}) · ${suppliedMaterialCategory(material)}`"
                      :value="String(material.id)"
                    />
                  </CompatSelect>
                </template>
              </CompatTableColumn>
              <CompatTableColumn :label="t('sales.orders_list.label_b14f8e201e77')" width="180">
                <template #default="{ row }">
                  <CompatInputNumber v-model="row.expectedQuantity" :min="0.0001" :precision="4" :controls="false" style="width: 112px" />
                  <span class="supplied-unit">{{ localizedUnit(row.unit) || t('sales.orders_list.text_80a57e03f071') }}</span>
                </template>
              </CompatTableColumn>
              <CompatTableColumn :label="t('sales.orders_list.label_7be3a09d9bba')" width="220">
                <template #default="{ row }"><CompatDatePicker v-model="row.expectedArrivalAt" type="datetime" value-format="YYYY-MM-DDTHH:mm:ss" format="YYYY-MM-DD HH:mm" style="width: 190px" /></template>
              </CompatTableColumn>
              <CompatTableColumn :label="t('sales.orders_list.label_f36e3e4c50b6')" min-width="190">
                <template #default="{ row }">
                  <CompatSelect v-model="row.targetWarehouseId" filterable :placeholder="t('sales.orders_list.placeholder_1c25426ef7e8')" style="width: 100%">
                    <CompatOption v-for="warehouse in warehouseList" :key="warehouse.id" :label="`${warehouse.name} (${warehouse.code})`" :value="String(warehouse.id)" />
                  </CompatSelect>
                </template>
              </CompatTableColumn>
              <CompatTableColumn :label="t('sales.orders_list.label_ed31fbb483ee')" width="80">
                <template #default="{ $index }"><UButton color="error" variant="link" @click="removeSuppliedMaterial($index)">{{ t('sales.orders_list.action_6135d4159e89') }}</UButton></template>
              </CompatTableColumn>
            </CompatTable>
            <CompatButton :icon="Plus" class="supplied-material-add" @click="addSuppliedMaterial">{{ t('sales.orders_list.action_2f4ee699973a') }}</CompatButton>
          </div>
        </CompatFormItem>
        <CompatFormItem :label="t('sales.orders_list.label_baa39a8e6fc5')"><OrderDeliveryDatePicker ref="deliveryDatePicker" v-model="form.requiredDeliveryDate" /></CompatFormItem>
        <CompatFormItem :label="t('sales.orders_list.label_f74ba5c54ab2')"><UInput v-model="form.deliveryAddress" /></CompatFormItem>
        <CompatFormItem :label="t('sales.orders_list.label_5403222964c4')">
          <!-- T130 Feature B — 用户手动改业务员 → touched=true, 不再被客户切换自动覆盖. -->
          <CompatSelect v-model="form.salesperson" :placeholder="t('sales.orders_list.placeholder_c94dca033f38')" filterable allow-create style="width: 100%" @change="salespersonTouched = true">
            <CompatOption v-for="emp in salesEmployees" :key="emp.id" :label="emp.fullName" :value="emp.fullName" />
          </CompatSelect>
        </CompatFormItem>
        <CompatFormItem :label="t('sales.orders_list.label_69b328b3368b')">
          <USwitch v-model="form.shippingIncluded" />
          <CompatInputNumber v-if="form.shippingIncluded" v-model="form.shippingFee" :min="0" :precision="2" :placeholder="t('sales.orders_list.placeholder_f3217ab9150f')" style="width: 180px; margin-left: 12px" />
        </CompatFormItem>
        <CompatFormItem :label="t('sales.orders_list.label_053741ae1fb0')">
          <div style="width: 100%">
            <div v-for="(fee, idx) in form.extraFees" :key="idx" style="display: flex; gap: 8px; margin-bottom: 6px">
              <UInput v-model="fee.name" :placeholder="t('sales.orders_list.placeholder_91ebc0bd6827')" style="width: 200px" />
              <CompatInputNumber v-model="fee.amount" :min="0" :precision="2" :placeholder="t('sales.orders_list.placeholder_ffc624300de8')" style="width: 140px" />
              <UInput v-model="fee.remark" :placeholder="t('sales.orders_list.placeholder_daede9881787')" style="flex: 1" />
              <UButton color="error" variant="link" @click="removeExtraFee(idx)">{{ t('sales.orders_list.action_2f9daa828907') }}</UButton>
            </div>
            <UButton color="neutral" variant="outline" size="sm" @click="addExtraFee">{{ t('sales.orders_list.action_0d5b2a8f3371') }}</UButton>
          </div>
        </CompatFormItem>
        <CompatFormItem :label="t('sales.orders_list.label_daede9881787')"><CompatInput v-model="form.remark" type="textarea" :rows="2" /></CompatFormItem>
        <CompatFormItem :label="t('sales.orders_list.label_a23e92ae6ae8')">
          <!-- P1-7 合同附件上传 (v1 §2.4.3, 客户 2257s) -->
          <div v-if="form.contractFileUrl" style="display:flex;gap:8px;align-items:center">
            <UBadge variant="soft" color="success" size="sm">{{ t('sales.orders_list.text_20c4f069405e') }} {{ form.contractFileName }}</UBadge>
            <el-button v-if="editingOrderId" link type="primary" @click="openContract">
              {{ t('common.attachmentlist.previewOpen') }}
            </el-button>
            <UButton size="sm" color="error" variant="link" @click="clearContract">{{ t('sales.orders_list.action_6135d4159e89') }}</UButton>
          </div>
          <el-upload
            v-else
            :auto-upload="true"
            :http-request="handleContractUpload as any"
            :limit="1"
            :show-file-list="false"
            accept=".pdf,.jpg,.jpeg,.png,.doc,.docx"
          >
            <UButton color="neutral" variant="outline" size="sm">{{ t('sales.orders_list.action_a35024215263') }}</UButton>
          </el-upload>
        </CompatFormItem>
        <CanvasDynamicFields v-model="form.customFields" module-code="sales_order" />
        <USeparator>{{ t('sales.orders_list.itemDetails', { item: label('product') }) }}</USeparator>
        <!--
          ⛔ 2026-08-06 客户在这里搜「五花」只搜到成品 SKU, 以为是缺陷。
          Steve 拍板: **销售订单卖的是成品** —— 品名下拉只列成品/半成品(product-types),
          原料在另一张表, 不进销售明细。这不是缺陷, 但页面此前没有任何一句话说明,
          用户只能反复搜。把口径和两个去处写出来。
        -->
        <div class="form-help-text order-items-scope-hint">
          {{ t('sales.orders_list.text_b37a786fc1d1') }}<strong>{{ t('sales.orders_list.text_0a2152e69e98') }}</strong>{{ t('sales.orders_list.text_5daf9a9b68f7') }}
          <template v-if="form.processingMode === 'TOLL_PROCESSING'">
            {{ t('sales.orders_list.text_039b50d92853') }}<strong>{{ t('sales.orders_list.text_6446454e8e36') }}</strong>{{ t('sales.orders_list.text_e93866f4b1bf') }}<strong>{{ t('sales.orders_list.text_ec4b35d0c541') }}</strong>{{ t('sales.orders_list.text_df0cf4bbff70') }}
          </template>
        </div>
        <div class="order-items-scroll" role="region" :aria-label="t('sales.orders_list.aria_label_b957615a2dd0')" tabindex="0">
          <div class="order-items-grid">
        <div class="item-row item-header">
          <span class="sticky-col sticky-product" style="width: 200px">{{ t('sales.orders_list.text_7d432cf3863b') }}</span>
          <span class="sticky-col sticky-spec" style="width: 120px">{{ t('sales.orders_list.text_381879e1e191') }}</span>
          <span class="sticky-col sticky-quantity" style="width: 130px">{{ t('sales.orders_list.text_7404fd5c4fa8') }}</span>
          <span class="sticky-col sticky-unit" style="width: 80px">{{ t('sales.orders_list.text_80b19d68b149') }}</span>
          <span style="width: 150px">{{ t('sales.orders_list.text_64a1c7faddfb') }}</span>
          <!-- 🔒 2026-09-02 Owner 裁定("一般…都是含税报价…他填的指的是含税报价"): 含税单价
               才是录入项; 未税单价/含税小计派生只读, 用户填含税+税率, 后两列自动显示. -->
          <span style="width: 130px">{{ t('sales.orders_list.text_b1c9b1474367') }}</span>
          <span style="width: 130px">{{ t('sales.orders_list.text_5eabef94bff7') }}</span>
          <span style="width: 130px">{{ t('sales.orders_list.text_ea10a3e60eb1') }}</span>
          <span style="width: 130px">{{ t('sales.orders_list.text_e9722902ed67') }}</span>
          <span style="width: 90px" :title="t('sales.orders_list.title_6d529c3bd047')">{{ t('sales.orders_list.text_b6d5aef1f6a5') }}</span>
          <!-- T4-D1 (issue #525): 来源仓库 — F006 客户反馈 "成品会调回总仓, 总仓再安排发货".
               Customer wants to record per-line source warehouse (WH-LOG 总仓 / WH-WKS 线边仓). -->
          <span style="width: 110px">{{ t('sales.orders_list.text_f43284b82073') }}</span>
          <span style="width: 40px">{{ t('sales.orders_list.text_ed31fbb483ee') }}</span>
        </div>
        <div v-for="(item, idx) in form.items" :key="idx" class="item-row">
          <CompatSelect v-model="item.productTypeId" class="sticky-col sticky-product" :placeholder="t('sales.orders_list.placeholder_8c2224e3daf9')" filterable clearable style="width: 200px" @change="(v: string) => onProductSelect(item, v)">
            <CompatOption v-for="p in sellableOptions" :key="p.id" :label="productOptionLabel(p)" :value="p.id" />
          </CompatSelect>
          <!-- T130 Feature D — 规格只读: 取产品字典 specification/packageSpec, 抄码品由 onProductSelect 识别. -->
          <CompatInput :model-value="specDisplay(item)" class="sticky-col sticky-spec" :placeholder="t('sales.orders_list.placeholder_381879e1e191')" style="width: 120px" disabled />
          <!-- T130 Feature D6 — 下单数量纳入 Tab 链; Tab/Shift+Tab 跨行跳, 末行 Tab → 创建按钮. -->
          <OrderQuantityField
            v-model="item.quantity"
            :show-error="Boolean(item.productTypeId)"
            class="sticky-col sticky-quantity"
            :ref="(el: any) => { quantityRefs[idx] = el; }"
            style="width: 130px"
            @change="() => calcBox(item)"
            @keydown.tab="(e: KeyboardEvent) => handleQuantityTab(e, idx)"
          />
          <!-- T130 Feature D — 单位下拉: 份 + (产品配箱规才给 箱). NO allow-create. 默认 份. -->
          <CompatSelect v-model="item.unit" class="sticky-col sticky-unit" filterable style="width: 80px" @change="() => onOrderUnitChange(item)">
            <CompatOption v-for="u in unitOptions(item)" :key="u" :label="localizedUnit(u)" :value="u" />
          </CompatSelect>
          <small v-if="isGramSalesUnit(item.unit)" class="text-warning">{{ t('sales.orderEntry.gramNetContentHint') }}</small>
          <div v-if="item.packagingLoadError" style="width: 150px; text-align: center;">
            <UButton color="error" variant="link" size="sm" @click="loadPackagingSpecs(item, item.productTypeId)">
              {{ t('sales.orders_list.action_48f52f6837bc') }}
            </UButton>
          </div>
          <CompatSelect
            v-else-if="packagingOptions(item).length > 0"
            v-model="item.packagingSpecId"
            :placeholder="requiresPackagingSelection(item) ? t('sales.orders_list.placeholder_fa38c8132dd4') : t('sales.orders_list.placeholder_41ec051701e5')"
            style="width: 150px"
            @change="() => calcBox(item)"
          >
            <CompatOption
              v-for="spec in packagingOptions(item)"
              :key="spec.id"
              :label="packagingOptionLabel(spec)"
              :value="spec.id"
            />
          </CompatSelect>
          <CompatText v-else type="info" size="small" style="width: 150px; text-align: center;">{{ t('sales.orders_list.text_3be3e5c41625') }}</CompatText>
          <!-- Sprint 4 W2 S-PRICE-1 R1: taxIncludedUnitPrice + 上次成交价 hint chip (一键采纳) -->
          <!-- Issue #793: 客户协议价 hint (CUSTOMER 自动覆盖, GLOBAL 仅提示) -->
          <!-- 🔒 2026-09-02: 两个 hint 的原始数字口径是未税 (price-lists/lookup 的
               standardPrice、customer-price-history 的 unitPrice 都直接落
               SalesOrderItem.unitPrice) —— 展示/采纳时都折成含税, 与录入字段同一基准,
               点了就是这个数, 不需要用户再心算换算 (见 contractHintTaxIncludedPrice /
               priceMemoryHintTaxIncludedPrice)。 -->
          <div class="unit-price-wrap">
            <!-- U-SP5: @blur 触发毛利红线 check (advisory, 不卡死提交; checkMarginOnBlur
                 内部读 recalculateUnitPrice 反算出的未税 item.unitPrice). -->
            <CompatInputNumber
              v-model="item.taxIncludedUnitPrice"
              :min="0"
              :precision="2"
              style="width: 130px"
              @update:model-value="() => recalculateUnitPrice(item)"
              @blur="() => checkMarginOnBlur(item)"
            />
            <CompatTooltip
              v-if="item.contractPriceHint"
              :content="t(item.contractPriceHint.source === 'CUSTOMER' ? 'sales.orders_list.message_fffd65c87dec' : 'sales.orders_list.message_cf92fead5bb8', { value1: contractHintTaxIncludedPrice(item).toFixed(2), value2: item.contractPriceHint.price, value3: item.contractPriceHint.priceListName })"
              placement="top"
            >
              <CompatTag
                :type="item.contractPriceHint.source === 'CUSTOMER' ? 'primary' : 'info'"
                effect="plain"
                size="small"
                class="contract-price-chip"
                @click="applyContractPriceHint(item)"
              >
                {{ item.contractPriceHint.source === 'CUSTOMER' ? t('sales.orders_list.text_ab2f31f30acf') : t('sales.orders_list.text_a1108b489091') }} ¥{{ contractHintTaxIncludedPrice(item).toFixed(2) }}
              </CompatTag>
            </CompatTooltip>
            <CompatTooltip
              v-if="item.priceMemoryHint"
              :content="t('sales.orders_list.message_4893b98f72f4', { value1: priceMemoryHintTaxIncludedPrice(item).toFixed(2), value2: item.priceMemoryHint.unitPrice, value3: item.priceMemoryHint.orderDate, value4: item.priceMemoryHint.sourceOrderNumber })"
              placement="top"
            >
              <UBadge
                color="success"
                variant="outline"
                size="sm"
                class="price-memory-chip"
                @click="applyPriceMemory(item)"
              >
                ↻ ¥{{ priceMemoryHintTaxIncludedPrice(item).toFixed(2) }}
              </UBadge>
            </CompatTooltip>
          </div>
          <!-- 🔒 2026-09-02: 未税单价 = 含税单价 ÷ (1 + 税率/100), 只读派生, 不提交后端.
               税率未知/非法时不渲染任何数字 (⛔ 不是 0, 不是原样回显含税价) ——
               derivedUntaxedPriceOrNull 严格区分"算出来是 0"和"算不出来"
               (salesOrderNewLineContract.ts)。 -->
          <CompatTooltip :content="t('sales.orders_list.content_f6759c695961')" placement="top">
            <CompatInput
              :model-value="displayUntaxedUnitPrice(item)"
              disabled
              style="width: 130px"
            />
          </CompatTooltip>
          <!-- 🔒 2026-09-02: 含税小计 = 含税单价 × 数量 —— 含税单价本身已是录入值, 不再
               需要税率参与这一步 (与旧版"未税×(1+税率)×数量"数学等价, 但不再依赖未税
               中间值)。 -->
          <CompatTooltip :content="t('sales.orders_list.content_564a13665fda')" placement="top">
            <CompatInput
              :model-value="item.taxIncludedUnitPrice != null && item.quantity != null
                ? (item.taxIncludedUnitPrice * (item.quantity as number)).toFixed(2)
                : '-'"
              disabled
              style="width: 130px"
            />
          </CompatTooltip>
          <!-- P1-3 R2 fix: el-tag 替换 inline-styled div, 跟随 Element Plus 主题 -->
          <!-- T130 Feature D — 箱数只读 (由数量×箱规自动计算, 非第二销售单位); 抄码品/未配置箱规分别提示. -->
          <UBadge v-if="isAbacaItem(item)" color="warning" variant="soft" size="md" style="width: 130px; text-align: center;">{{ t('sales.orders_list.text_22e46bca11ea') }}</UBadge>
          <!-- T136: 未配置箱规 → 权限门控跳转 (fool-proof Rule 5). 有 system 权限显示「去配置」按钮，无权限仅显文案 -->
          <div v-else-if="isBoxUnconfigured(item)" style="width: 130px; line-height: 1.4;">
            <CompatText type="warning" size="small">{{ t('sales.orders_list.text_26d75e8562bb') }}</CompatText>
            <UButton
              v-if="canAccessProducts"
              variant="link"
              color="primary"
              size="sm"
              style="padding: 0; font-size: 12px;"
              @click.stop="goConfigureProduct(item.productTypeId as string | undefined)"
            >{{ t('sales.orders_list.action_c4791f28d54f') }}</UButton>
          </div>
          <CompatTooltip v-else :content="t('sales.orders_list.content_bbe7536f16f0')" placement="top">
            <CompatInputNumber v-model="item.boxQuantity" :min="0" :precision="2" disabled style="width: 130px" :placeholder="t('sales.orders_list.placeholder_702dff992262')" />
          </CompatTooltip>
          <!-- 🔒 2026-09-02: 税率变了, 未税单价 (item.unitPrice, 提交/毛利红线校验用)
               必须跟着重算 —— @change 触发 recalculateUnitPrice, 与含税单价输入框的
               @update:model-value 走同一个反算函数。 -->
          <div style="width: 90px">
            <CompatInputNumber v-model="item.taxRate" :controls="false" :aria-label="t('sales.orders_list.placeholder_9401d14fdcb4')"
              @change="() => recalculateUnitPrice(item)" />
            <small>{{ t('validation.order.salesTaxRange') }}</small>
          </div>
          <!-- T4-D1 (issue #525): 来源仓库 select.
               2026-07-02 fix: options come from the real warehouse list (DB name
               authoritative) instead of hardcoded 总仓/线边仓 — falls back to the
               legacy 2 options only if the list fails to load. -->
          <!-- T130 Feature C — 用户选仓库即记忆 (按操作员), 下次新行预填. -->
          <CompatSelect v-model="item.sourceWarehouseCode" :placeholder="t('sales.orders_list.placeholder_c11330b85234')" clearable style="width: 110px" size="default" @change="(v: string) => rememberWarehouse(v)">
            <CompatOption
              v-for="opt in warehouseSelectOptions"
              :key="opt.value"
              :label="opt.label"
              :value="opt.value"
            />
          </CompatSelect>
          <UButton color="error" variant="link" @click="removeItem(idx)" :disabled="form.items.length <= 1">{{ t('sales.orders_list.action_2f9daa828907') }}</UButton>
        </div>
        <UButton color="neutral" variant="outline" style="width: 100%; margin-top: 8px" @click="addItem">{{ t('sales.orders_list.action_a27f5e856e12') }}</UButton>
          </div>
        </div>
      </CompatForm>
      <template #footer>
        <UButton color="neutral" variant="outline" @click="dialogVisible = false">{{ t('sales.orders_list.action_2cd0f3be8738') }}</UButton>
        <!-- T130 Feature D6 — 末行下单数量 Tab 跳到此按钮. -->
        <UButton ref="submitButtonRef" color="primary" :loading="savingOrder" @click="handleSave">{{ editingOrderId ? t('sales.orders_list.text_a3030bf8f16d') : t('sales.orders_list.text_cde2cd071d25') }}</UButton>
      </template>
    </CompatDialog>

    <!-- AI 对话录入 -->
    <AiEntryDrawer
      v-model="aiEntryVisible"
      :config="SALES_ORDER_CONFIG"
      :initial-input="aiEntryInitialInput"
      @fill-form="handleAiFill"
    />

    <!-- 合并采购弹窗 — 多张 SO 合并成一张采购单 (转录行3650 "加号逐个追加合并") -->
    <MergePurchaseDialog
      v-model="mergePurchaseVisible"
      :factory-id="factoryId"
      :sales-orders="mergePurchaseSos"
      @created="(poId: string) => { ElMessage.success(t('sales.orders_list.message_b1905278797f', { value1: String(poId) })); loadData(); }"
    />

    <!-- PR #861: per-row operation log timeline (replaces the disabled "审计" chip). -->
    <AuditLogDrawer
      v-model:visible="auditDrawerVisible"
      entity-type="SalesOrder"
      :entity-type-label="t('sales.orders_list.entity_type_label_68bd4b5a1bf2')"
      :entity-id="auditEntityId"
      :entity-label="auditEntityLabel"
    />

    <!-- PR #872 (#860 follow-up) — 转发分享链接 dialog (replaces (开发中) chip). -->
    <ForwardShareDialog
      v-model:visible="forwardDialogVisible"
      :factory-id="factoryId"
      entity-type="SalesOrder"
      :entity-type-label="t('sales.orders_list.entity_type_label_68bd4b5a1bf2')"
      :entity-id="forwardEntityId"
      :entity-label="forwardEntityLabel"
    />

    <!-- #1290 follow-up — 退货 dialog (fixes dead "退货" 更多-menu item for
         COMPLETED/PARTIAL_DELIVERED/SHIPPED rows; wires existing backend
         ReturnOrderController, same component as procurement/orders/list.vue
         + sales/shipments/list.vue). -->
    <CreateReturnOrderDialog
      v-if="returnDialogRow"
      v-model="returnDialogVisible"
      :factory-id="factoryId || ''"
      return-type="SALES_RETURN"
      :source-order-id="String(returnDialogRow.id)"
      :source-order-number="String(returnDialogRow.orderNumber || returnDialogRow.id)"
      :counterparty-id="String(returnDialogRow.customerId || '')"
      :counterparty-name="String(returnDialogRow.customerName || returnDialogRow.customer?.name || returnDialogRow.customerId || '-')"
      :items="returnDialogItems"
      @success="handleReturnSuccess"
    />

    <!-- E-FP-2 取消原因采集 dialog (fool-proof Rule 3): 标准原因 dropdown + "其他"展 textarea -->
    <UModal
      v-model:open="cancelDialogVisible"
      :title="pendingCancelIds.length > 1 ? t('sales.orders_list.message_feef83aa8067', { value1: String(pendingCancelIds.length) }) : t('sales.orders_list.title_9c9665fe6a57')"
      :description="t('sales.orders_list.description_50d0d183fe01')"
      :ui="{ content: 'max-w-[480px]', description: 'sr-only', footer: 'justify-end' }"
    >
      <template #body>
        <div class="form-stack">
          <UAlert
            v-if="pendingCancelHasApproved"
            color="warning"
            variant="subtle"
            icon="i-lucide-triangle-alert"
            :title="t('sales.orders_list.title_bcb9d8266a0f')"
          />
          <UFormField :label="t('sales.orders_list.label_b73005b16d22')" required>
            <USelectMenu v-model="cancelReasonCode" :items="CANCEL_REASONS" value-key="value" :search-input="false" :placeholder="t('sales.orders_list.placeholder_59e5542fcb33')" class="w-full" />
          </UFormField>
          <UFormField v-if="cancelReasonCode === '其他'" :label="t('sales.orders_list.label_6f3ebd2d3e87')" required>
            <UTextarea v-model="cancelReasonOther" :rows="2" :placeholder="t('sales.orders_list.placeholder_f8f660b70738')" :maxlength="200" class="w-full" />
          </UFormField>
        </div>
      </template>
      <template #footer>
        <UButton color="neutral" variant="outline" @click="cancelDialogVisible = false">{{ t('sales.orders_list.action_572cf45ba436') }}</UButton>
        <UButton
          color="error"
          :loading="cancelSubmitting"
          :disabled="!cancelReasonCode || (cancelReasonCode === '其他' && !cancelReasonOther.trim())"
          @click="submitCancel"
        >{{ t('sales.orders_list.action_b741efb628be') }}</UButton>
      </template>
    </UModal>
  </div>
  </CanvasAwareWrapper>
</template>

<style lang="scss" scoped>
.page-wrapper { height: 100%; width: 100%; display: flex; flex-direction: column; }
.gold-pos-summary { margin: 12px; border-top: 3px solid var(--cs-success); }
.gold-range { margin-left: auto; color: var(--cs-muted); font-size: var(--cs-font-small); font-weight: 400; }
.gold-stats { display: grid; grid-template-columns: repeat(4, minmax(0, 1fr)); gap: var(--cs-space-4); margin: 0; }
.gold-stats dt { font-size: var(--cs-font-small); color: var(--cs-muted); }
.gold-stats dd { margin: 4px 0 0; font-size: 20px; font-weight: 600; color: var(--cs-text); }
.restaurant-alert { margin: 0 12px 12px; }
.product-summary-trigger {
  display: inline-block;
  color: var(--cs-primary);
  cursor: default;
  text-align: left;
  max-width: 180px;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
  vertical-align: bottom;
}
.product-summary-trigger:focus-visible { outline: 2px solid var(--cs-primary); outline-offset: 2px; }
.cell-ellipsis { display: inline-block; max-width: 200px; overflow: hidden; text-overflow: ellipsis; white-space: nowrap; vertical-align: bottom; }
.page-card { flex: 1; display: flex; flex-direction: column; }
.page-card .cs-card-body { flex: 1; display: flex; flex-direction: column; }
.page-title { margin: 0; font-size: var(--cs-type-title); font-weight: 650; color: var(--cs-text); }
.data-count { font-size: var(--cs-font-small); color: var(--cs-muted); font-weight: 400; }
.head-spacer { flex: 1; }
.sales-lifecycle-select { width: 208px; }
.lifecycle-filter-header { display: flex; align-items: center; gap: 16px; margin-bottom: 12px; }
.count-scope-note {
  display: inline-flex;
  align-items: center;
  gap: 4px;
  color: var(--cs-muted);
  font-size: 12px;
  white-space: nowrap;
  cursor: help;
}
.search-bar { display: flex; align-items: center; gap: 10px; margin-bottom: 16px; flex-wrap: wrap; }
.view-switch { margin-left: auto; }
.status-filter-badge { gap: 4px; }
.form-stack { display: flex; flex-direction: column; gap: var(--cs-space-4); }
.delivery-qty-row { margin-bottom: 6px; display: flex; align-items: center; gap: 6px; flex-wrap: wrap; }
.sort-th { border: 0; background: transparent; padding: 0; display: inline-flex; align-items: center; gap: 4px; font: inherit; color: inherit; cursor: pointer; }
.sort-icon { width: 12px; height: 12px; color: var(--cs-muted); opacity: 0.6; }
.sort-icon.active { color: var(--cs-primary); opacity: 1; }
.attach-th { display: inline-flex; align-items: center; gap: 4px; cursor: help; }
.attach-hint { width: 12px; height: 12px; color: var(--cs-muted); }
.price-masked { color: var(--cs-muted); }
.order-trace-panel {
  position: sticky;
  left: 0;
  display: grid;
  grid-template-columns: minmax(260px, 1.35fr) minmax(220px, 1fr) minmax(220px, 1fr);
  gap: 12px;
  box-sizing: border-box;
  width: min(1180px, calc(100vw - 280px));
  padding: 14px 18px 16px 62px;
  background: var(--cs-surface-subtle);
}
.trace-section {
  min-width: 0;
  padding: 13px 14px;
  border: 1px solid var(--cs-border);
  border-radius: var(--cs-radius);
  background: var(--cs-surface);
}
.trace-section-title { margin-bottom: 10px; color: var(--cs-text); font-weight: 600; }
.trace-item-line { display: flex; justify-content: space-between; gap: 12px; padding: 4px 0; color: var(--cs-text); }
.trace-item-line span { overflow: hidden; text-overflow: ellipsis; white-space: nowrap; }
.trace-item-line strong { flex-shrink: 0; font-weight: 500; }
.trace-more, .trace-hint { margin-top: 8px; color: var(--cs-muted); font-size: 12px; line-height: 1.5; }
.trace-metric { margin-top: 10px; color: var(--cs-text); line-height: 1.5; }
.business-action-row { display: flex; align-items: center; justify-content: center; gap: 4px; flex-wrap: nowrap; }
@media (max-width: 1366px) {
  .order-trace-panel { grid-template-columns: 1fr 1fr; padding-left: 54px; }
  .trace-items { grid-column: 1 / -1; }
}
.form-help-text { margin-top: 4px; color: var(--el-text-color-secondary); font-size: 12px; line-height: 1.5; }
.order-items-scope-hint { margin: 0 0 10px; padding: 8px 12px; background: #f5f7fa; border: 1px solid #ebeef5; border-radius: 4px; }
.supplied-material-editor { width: 100%; }
.supplied-material-editor :deep(.el-alert) { margin-bottom: 10px; }
.supplied-material-add { margin-top: 10px; min-height: 36px; }
.supplied-unit { margin-left: 6px; color: var(--el-text-color-secondary); }
/* T131 Part 3 — 多选批量操作栏 */
.bulk-bar { display: flex; align-items: center; gap: 8px; flex-wrap: wrap;
  margin-bottom: 12px; padding: 8px 12px; background: var(--cs-primary-soft); border: 1px solid var(--cs-border); border-radius: var(--cs-radius-sm);
  .bulk-bar-count { font-size: 13px; color: var(--cs-text); margin-right: 4px; strong { color: var(--cs-primary); } }
}
.pagination-wrapper { display: flex; justify-content: flex-end; align-items: center; gap: 12px; padding-top: 16px; border-top: 1px solid var(--cs-border); margin-top: 16px; }
.pager-total { color: var(--cs-muted); font-size: var(--cs-font-small); }
:deep(.cs-table td:has(.order-trace-panel)) { padding: 0; height: auto; }
.order-items-scroll {
  width: 100%;
  overflow-x: auto;
  overscroll-behavior-inline: contain;
  padding-bottom: 8px;
  scrollbar-gutter: stable;
}
.order-items-scroll:focus-visible {
  outline: 2px solid var(--el-color-primary);
  outline-offset: 2px;
}
.order-items-grid { min-width: 1580px; }
.item-row { display: flex; gap: 8px; align-items: center; margin-bottom: 8px; }
.sticky-col { position: sticky; z-index: 3; flex-shrink: 0; background: var(--el-bg-color, #fff); }
.sticky-product { left: 0; }
.sticky-spec { left: 208px; }
.sticky-quantity { left: 336px; }
.sticky-unit { left: 474px; box-shadow: 8px 0 10px -10px rgb(32 46 66 / 45%); }
.item-header .sticky-col { z-index: 4; background: var(--el-fill-color-light, #f5f7fa); }
/* Sprint 4 W2 S-PRICE-1 R1: unitPrice + 上次成交价 chip 垂直堆 */
.unit-price-wrap { display: flex; flex-direction: column; gap: 2px; align-items: stretch; }
.price-memory-chip { cursor: pointer; font-size: 11px; line-height: 1.2; padding: 1px 4px; }
.price-memory-chip:hover { opacity: 0.85; }
/* Issue #793: 客户协议价 hint chip */
.contract-price-chip { cursor: pointer; font-size: 11px; line-height: 1.2; padding: 1px 4px; }
.contract-price-chip:hover { opacity: 0.85; }
.item-header { font-size: 13px; font-weight: 600; color: #606266; margin-bottom: 4px;
  span { text-align: center; display: inline-block; }
}
</style>
