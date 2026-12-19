<script setup lang="ts">
import OrderQuantityField from '@/views/procurement/orders/OrderQuantityField.vue';
import { confirmPastDelivery, quantityIsValid, isValidDateValue } from '@/views/procurement/orders/orderEntryValidation';
import { CompatDialog } from '@/components/compat';

import { CompatAlert, CompatButton, CompatInput, CompatInputNumber, CompatRadio, CompatRadioGroup, CompatTag, CompatTooltip } from '@/components/compat';

import { CompatDatePicker, CompatForm, CompatFormItem, CompatOption, CompatPagination, CompatSelect } from '@/components/compat';
import { useCompatMessages } from '@/components/compat/messages';
const { ElMessage, ElMessageBox } = useCompatMessages();
import { useT } from '@/i18n-pilot/useT';
import { useAiEntryLink } from '@/composables/useAiEntryLink';
import { ref, computed, onMounted, onBeforeUnmount, watch } from 'vue';
import { useRoute, useRouter } from 'vue-router';
import { useAuthStore } from '@/store/modules/auth';
import { usePermissionStore } from '@/store/modules/permission';
import { useBusinessMode } from '@/composables/useBusinessMode';
import UpstreamMissingHint from '@/components/common/UpstreamMissingHint.vue';
import { useCreateAndReturn } from '@/composables/useCreateAndReturn';
import request, { get, post, put } from '@/api/request';

import { pickPrefilled, readReadinessPrefill } from '@/views/factory-readiness/readinessPrefill';
import AiEntryDrawer from '@/components/ai-entry/AiEntryDrawer.vue';
import { purchaseAiQuoteDifference } from './purchaseAiQuoteGuard';
import AttachmentDropZone from '@/components/attachment/AttachmentDropZone.vue';
import { PURCHASE_ORDER_CONFIG } from '@/components/ai-entry/types';
import { WorkflowBar } from '@/components/workflow';
import { useWorkflowStats } from '@/composables/useWorkflowStats';
import { getBucketPrimaryStatus, getBucketLabel } from '@/types/workflow';
import { formatAmount } from '@/utils/tableFormatters';
import CanvasDynamicFields from '@/components/canvas/CanvasDynamicFields.vue';
import CanvasAwareWrapper from '@/components/canvas/CanvasAwareWrapper.vue';
import ConceptDisambiguationAlert from '@/components/common/ConceptDisambiguationAlert.vue';
import type { TableRow } from '@/types/api';
import type { TableColumn } from '@nuxt/ui/components/Table.vue';
import {
  RowActionMenu,
  TableFooter,
  ViewModeSwitcher,
  GridView,
  KanbanView,
  TimelinePlaceholder,
  CalendarPlaceholder,
  ListColumnSelector,
  useBusinessTableColumns,
} from '@/components/list';
// Sprint 6 W3-A — inline 3-chip link counter (文件 / 图片 / 合同).
import LinkChipCell from '@/components/list/LinkChipCell.vue';
import { useLinkChipCounts } from '@/composables/useLinkChipCounts';
import CreateReturnOrderDialog from '@/components/dialog/CreateReturnOrderDialog.vue';
import { usePurchaseReturnSource, type PurchaseReturnSourceOrder } from './usePurchaseReturnSource';
import { getPurchaseReturnAvailability } from '@/api/returnOrder';
import { copyPurchaseOrder } from '@/api/orderCopy';
import { resolveReferenceByName } from '@/utils/referenceResolver';
// M-10 (2026-08-20 手动测试台账): 精确状态文案 + 展示归类, 与后端
// PurchaseOrderStatus 枚举一一对应 (11 值), TS Record 完全映射防漂移.
import {
  ALL_PURCHASE_ORDER_STATUSES,
  PURCHASE_ORDER_STATUS_LABELS,
  PURCHASE_ORDER_STATUS_TIER_OPTIONS,
  getPurchaseOrderStatusLabel,
  getPurchaseOrderStatusTier,
} from '@/constants/purchaseOrderStatus';
// PR #878 (#860 follow-up) — 转发 / 分享链接 dialog.
import ForwardShareDialog from '@/components/dialog/ForwardShareDialog.vue';
import type { ViewMode } from '@/types/viewMode';
import { computeRowActions } from '@/composables/useRowActions';
import { useListSummary } from '@/composables/useListSummary';
import { formatSummaryForAI } from '@/utils/aiSummaryContext';
import type { ListSummaryRequest } from '@/types/listSummary';
import { canonicalUnitCode, canonicalUnitCodeKeepingCount, pricingAmountPreview } from '@/utils/unitPricing';
import { localizedUnit } from '@/utils/localizedUnit';
import { enumLabel } from '@/utils/enumDisplay';
// R-4 (2026-08-20，HANDOFF 台账): 供应商下拉支持拼音/首字母搜索 (bjfx / beijing / 北京 都要命中).
import { usePinyinFilter } from '@/utils/pinyinSearch';
import { resolveMaterialDropdownEmpty } from './materialDropdownEmptyState';
import { canDownloadSupplyOrder, canSubmitPurchaseOrder, purchaseOrderMoreActions } from './purchaseOrderActionIa';
import {
  isSupplierLockedInEditor,
  matchDraftLinesToSupplierRelations,
  resolveSupplierMaterialRelations,
} from './purchaseOrderEditPrefill';
import {
  purchaseTaxIncludedUnitPrice,
  purchaseUntaxedUnitPrice,
} from './purchaseOrderTaxInclusivePricing';
import { purchaseLineMoney, roundMoney } from './purchaseOrderMoney';
import {
  listSupplierMaterials,
  listSupplierPurchaseSpecs,
  type SupplierMaterialRelation,
  type SupplierPurchaseSpec,
} from '@/api/supplierManagement';
import { nativeDemoState, useNativeDemoAdapters } from '@/demo/f006NativeBridge';
import { commerceAdapter, entityFromResponse } from '@/demo/nativeCommerceSteps';

const { t } = useT();

const router = useRouter();
const route = useRoute();
const authStore = useAuthStore();
const permissionStore = usePermissionStore();
const { label } = useBusinessMode();
const factoryId = computed(() => authStore.factoryId);
const canWrite = computed(() => permissionStore.canWrite('procurement'));
const { goCreate } = useCreateAndReturn();

// S5-12: 采购价按配置的采购读权限 —— 而能进采购单页本身就要采购读, 前端再判一次恒为真 (分支可达性闸会判空转);
// 价格是否下发由后端 PriceVisibility 决定, 被剥的金额是 null, formatAmount 显示「-」。
const canViewPrice = computed(() => true);
const PROCUREMENT_DEFAULT_COLUMNS = ['purchaseType', 'orderDate', 'totalAmount', 'attachments'];
const {
  columns: procurementColumnOptions,
  visibleKeys: procurementVisibleColumns,
  isVisible: procurementColumnVisible,
  reset: resetProcurementColumns,
} = useBusinessTableColumns({
  storageKey: 'cretas:purchase-orders:visible-columns:v1',
  columns: () => [
    { key: 'purchaseType', label: t('procurement.orders_list.label_ba40014ff496') },
    { key: 'orderDate', label: t('procurement.orders_list.label_c0fe7b93ff48') },
    // PROTO-DEMO-PO-TAX: totalAmount 是未税总额 (含税 = totalAmount + taxAmount), 标签照实写。
    ...(canViewPrice.value ? [{ key: 'totalAmount', label: t('procurement.orders_list.label_5443cff8d7ae') }] : []),
    { key: 'attachments', label: t('procurement.orders_list.label_c7225dbf105e') },
  ],
  defaults: PROCUREMENT_DEFAULT_COLUMNS,
  max: 4,
});

// U-VIEW-1 (Sprint 4 Wave 2 Chat L) — view-mode switcher (5 modes).
const viewMode = ref<ViewMode>('table');

const factoryToday = () =>
  new Intl.DateTimeFormat('en-CA', { timeZone: 'Asia/Shanghai' }).format(new Date());
function rowActionsFor(row: TableRow) {
  return computeRowActions(
    'purchaseOrder',
    { status: String(row.status || ''), id: String(row.id || ''), canEdit: canWrite.value },
    { canViewPrice: canViewPrice.value }
  );
}
function moreRowActionsFor(row: TableRow) {
  return purchaseOrderMoreActions(rowActionsFor(row));
}
// 退货 dialog state (#860 follow-up — wires existing backend ReturnOrderController).
const {
  visible: returnDialogVisible, source: returnDialogRow, items: returnDialogItems,
  sourceFactoryId: returnDialogFactoryId, open: openReturnSource, close: closeReturnSource,
} = usePurchaseReturnSource(factoryId, {
  availability: getPurchaseReturnAvailability,
  async order(factory, id) {
    const response = await get<PurchaseReturnSourceOrder>(`/${factory}/purchase/orders/${encodeURIComponent(id)}`);
    if (!response.success || !response.data) throw new Error(t('procurement.orders_list.text_5b9046857f7c'));
    return response.data;
  },
  async baseUnit(factory, id) {
    const material = await get<{ unit?: string }>(`/${factory}/raw-material-types/${encodeURIComponent(id)}`);
    if (!material.success || !material.data?.unit) throw new Error(t('procurement.orders_list.text_5bbe3b01ed11'));
    return material.data.unit;
  },
});
async function openReturnDialog(row: TableRow): Promise<void> {
  try { await openReturnSource(String(row.id)); }
  catch (error: unknown) {
    ElMessage({ type: 'error', message: error instanceof Error ? error.message : t('procurement.orders_list.text_5b9046857f7c'), duration: 0, showClose: true });
  }
}
function handleReturnSuccess(created?: { id: string }): void {
  closeReturnSource();
  if (created?.id) {
    void router.push({ name: 'PurchaseReturns', query: { documentId: created.id } });
    return;
  }
  void loadData();
}

function handleRowActionClick(actionId: string, row: TableRow) {
  switch (actionId) {
    case 'view-detail': goDetail(String(row.id)); break;
    case 'edit':
      router.push({ path: '/procurement/orders', query: { edit: String(row.id) } });
      break;
    case 'submit': handleAction(String(row.id), 'submit'); break;
    case 'cancel': handleAction(String(row.id), 'cancel'); break;
    case 'print-pdf': handleDownloadPdf(row); break;
    case 'copy': void handleCopyOrder(row); break;
    case 'return': openReturnDialog(row); break;
    case 'edit-price':
      ElMessage.info(t('procurement.orders_list.message_a72748ea69d0', { value1: String(row.orderNumber || row.id) }));
      router.push({ path: `/procurement/orders/${row.id}`, query: { action: 'price' } });
      break;
    case 'view-price-history':
      ElMessage.info(t('procurement.orders_list.message_a2e45a001f46', { value1: String(row.orderNumber || row.id) }));
      router.push(`/procurement/orders/${row.id}`);
      break;
    case 'forward':
      forwardEntityId.value = String(row.id || '');
      forwardEntityLabel.value = String(row.orderNumber || row.id || '');
      forwardDialogVisible.value = true;
      break;
    case 'undo-approval':
      ElMessage({
        message: t('procurement.orders_list.message_16ed45c7564d', { value1: String(row.orderNumber || row.id) }),
        type: 'warning',
        duration: 0,
        showClose: true,
      });
      break;
    default: ElMessage.warning(t('procurement.orders_list.message_c90f01ece7d1', { value1: String(actionId) }));
  }
}

// #860 follow-up (2026-05-18): 复制采购订单 → 新草稿. 后端复用供应商/品项/价格,
// 不复制审批/到货状态. 错误由 axios interceptor sticky toast 显示, 不要 try/catch 吞.
async function handleCopyOrder(row: TableRow): Promise<void> {
  const orderNumber = String(row.orderNumber || row.id || '');
  try {
    await ElMessageBox.confirm(
      t('procurement.orders_list.message_ecf26efca3f7', { value1: String(orderNumber) }),
      t('procurement.orders_list.message_7e1af26f6c73'),
      { confirmButtonText: t('procurement.orders_list.confirmbuttontext_63d90d977348'), cancelButtonText: t('procurement.orders_list.cancelbuttontext_2cd0f3be8738'), type: 'info' }
    );
  } catch {
    return; // 用户取消
  }
  const res = await copyPurchaseOrder(factoryId.value, String(row.id));
  if (res?.success && res.data) {
    ElMessage.success(t('procurement.orders_list.message_43bcef525fff', { value1: String(res.data.orderNumber) }));
    await loadData();
  }
}
function openAiForRow(row: TableRow) {
  console.info('[RowAction AI]', { entityType: 'purchaseOrder', entityId: row.id, orderNumber: row.orderNumber });
  aiEntryVisible.value = true;
}

// U-NAV-1 业务流程图导航 (Sprint 2 Track G + FU Chat 3 bucket-filter)
const { stats: workflowStats, loading: workflowLoading } = useWorkflowStats(factoryId, 'purchase');

// Sprint 6 W3-A — inline 3-chip 链接计数 (文件 / 图片 / 合同).
const { fetchLinkChipCounts, countsFor: linkCountsFor } =
  useLinkChipCounts(factoryId, 'PURCHASE_ORDER');

function handleWorkflowNodeClick(nodeId: string) {
  const primary = getBucketPrimaryStatus('purchase', nodeId);
  if (!primary) return;
  statusFilter.value = primary;
  pagination.value.page = 1;
  loadData();
  ElMessage.success(t('procurement.orders_list.message_d4bef3dc7e35', { value1: String(getBucketLabel('purchase', nodeId)), value2: String(primary) }));
}

const loading = ref(false);
const tableData = ref<TableRow[]>([]);
const pagination = ref({ page: 1, size: 10, total: 0 });
const statusFilter = ref('');
const searchKeyword = ref('');
const dateRange = ref<[string, string] | null>(null);
const dialogVisible = ref(false);
interface AttachmentDropZoneExposed {
  uploadQueued: (entityId?: string) => Promise<{ succeeded: number; failed: number }>;
  clear: () => void;
}
const createAttachmentRef = ref<AttachmentDropZoneExposed>();
const createdOrderId = ref('');
const attachmentQueue = ref({ total: 0, pending: 0, failed: 0 });

// U-FOOTER-1: sticky summary stats
const summaryRequest = ref<ListSummaryRequest>({ filterConditions: {} });
const { summary: footerSummary, loading: footerLoading, refresh: refreshFooter } = useListSummary('purchaseOrder', summaryRequest);

interface ProcurementOrderItem {
  materialName?: string;
  supplierMaterialId?: string;
  purchasePackagingSpecId?: string | null;
  materialPackagingSpecId?: string | null;
  materialTypeId: string;
  quantity: number;
  unit: string;
  quantityUnit: string;
  unitPrice: number | null;
  /** 仅供界面录入；输入变化时实时反算为后端既有的未税 unitPrice。 */
  taxIncludedUnitPrice: number | null;
  priceUnit: string;
  priceSource?: string | null;
  lineAmount?: number | null;
  convertedPricingQuantity?: number | null;
  taxRate?: number | string | null;
  /** 行级合同号(如 SAN-16572); 为空时收货侧回落到单头框架合同号 */
  contractNumber?: string;
}

const confirmingTaxRate = ref(false);

function isFractionalTaxRate(rate: number): boolean {
  return rate > 0 && rate < 1;
}

async function confirmFractionalTaxRate(rate: number, materialName: string): Promise<number | null> {
  const percent = Number((rate * 100).toPrecision(15));
  if (percent < 1) {
    ElMessage.warning(t('procurement.orders_list.message_ab4cbe844a6e', { value1: String(rate), value2: String(percent) }));
    return null;
  }
  if (confirmingTaxRate.value) return null;
  confirmingTaxRate.value = true;
  try {
    await ElMessageBox.confirm(
      t('procurement.orders_list.message_c3564424b431', { value1: String(rate), value2: String(percent) }),
      materialName ? t('procurement.orders_list.message_7a76b8abc018', { value1: String(materialName) }) : t('procurement.orders_list.message_656e43295c08'),
      { confirmButtonText: t('procurement.orders_list.message_244e6531e203', { value1: String(percent) }), cancelButtonText: t('procurement.orders_list.cancelbuttontext_2cd0f3be8738'), type: 'warning' },
    );
    return percent;
  } catch {
    return null;
  } finally {
    confirmingTaxRate.value = false;
  }
}

function validateTaxRate(rate: unknown): string | null {
  if (rate == null || String(rate).trim() === '') return t('procurement.orders_list.text_25f3954a7646');
  const numeric = Number(rate);
  if (!Number.isFinite(numeric) || numeric < 0 || numeric > 100) {
    return t('procurement.orders_list.text_d24349723475');
  }
  if (isFractionalTaxRate(numeric)) return t('procurement.orders_list.text_e767e18b6c0e');
  return null;
}

function normalizeTaxRateForPayload(rate: unknown): number {
  const message = validateTaxRate(rate);
  if (message) throw new Error(message);
  return Number(rate);
}

const form = ref({
  supplierId: '',
  purchaseType: 'DIRECT',
  expectedDeliveryDate: '',
  remark: '',
  relatedSalesOrderId: '',
  contractNumber: '',       // SP6 合同号（选填，对应纸质/框架合同）
  settlementType: '',       // SP6 结算方式
  invoiceReminderDays: null as number | null,  // SP6 开票提醒天数
  items: [newPurchaseItem()] as ProcurementOrderItem[],
  customFields: {} as TableRow,
});
const editingOrderId = ref('');
const editingVersion = ref<number | null>(null);
const editingOrderDate = ref('');
const isEditing = computed(() => Boolean(editingOrderId.value));
// D-S411R-01: 打开编辑时读到的状态与**已保存**的供应商, 供 isSupplierLockedInEditor 判断。
// ⛔ 不能用 form.supplierId —— 用户选中第一个供应商的瞬间下拉就会锁死。
const editingOrderStatus = ref('');
const editingOriginalSupplierId = ref('');
const supplierLocked = computed(() => isSupplierLockedInEditor({
  isEditing: isEditing.value,
  orderStatus: editingOrderStatus.value,
  originalSupplierId: editingOriginalSupplierId.value,
}));
/** 正在编辑草稿的供应商 (补录或更换) —— 换供应商时保留明细, 按原料重新对应到新供应商。 */
const backfillingDraftSupplier = computed(() => isEditing.value && !supplierLocked.value);
/** 补录供应商后, 该供应商不供应 (或供应关系不唯一) 的草稿原料, 需用户处理。 */
const unmatchedDraftMaterials = ref<string[]>([]);
/** 补录供应商前, 明细行的原料下拉是禁用且空白的 —— 把草稿里有什么原料、多少数量直接说出来。 */
const draftLineSummary = computed(() => form.value.items
  .map((item) => `${item.materialName || item.materialTypeId || t('procurement.orders_list.text_e3c62325f0a3')} ${Number(item.quantity || 0)} ${localizedUnit(item.quantityUnit || item.unit) || ''}`.trim())
  .join('；'));

function itemAmountPreview(item: ProcurementOrderItem) {
  return pricingAmountPreview(item);
}

// PROTO-DEMO-PO-TAX: 与后端同一口径 (行未税先取两位 → 含税 = 未税×(1+税率) 取两位 → 税额 = 差),
// 预览与保存后的详情一分不差。
function itemTaxPreview(item: ProcurementOrderItem): { untaxed: number; tax: number; taxed: number } | null {
  const money = purchaseLineMoney(itemAmountPreview(item).amount, item.taxRate);
  return money ? { untaxed: money.untaxed, tax: money.tax, taxed: money.taxIncluded } : null;
}

/** 表单合计: 未税合计 + 税额合计 = 含税合计; 任一行算不出就不给合计 (⛔ 不把缺价行当 0)。 */
const formMoneyTotal = computed(() => {
  const lines = form.value.items.map(itemTaxPreview);
  if (!lines.length || lines.some((line) => line == null)) return null;
  const untaxed = roundMoney(lines.reduce((sum, line) => sum + (line?.untaxed ?? 0), 0));
  const tax = roundMoney(lines.reduce((sum, line) => sum + (line?.tax ?? 0), 0));
  return { untaxed, tax, taxed: roundMoney(untaxed + tax) };
});

const suppliers = ref<TableRow[]>([]);
// R-4 拼音/首字母搜索: filter-method 场景下 el-select 关掉内建字面过滤,
// 过滤结果必须自己维护 (见 usePinyinFilter 内部注释)。
const supplierFilter = usePinyinFilter(
  () => suppliers.value,
  (s) => [s.shortName as string, s.name as string],
);
const handleSupplierFilter = supplierFilter.handleFilter;
const handleSupplierVisibleChange = supplierFilter.handleVisibleChange;
const filteredSuppliers = supplierFilter.filtered;
const materials = ref<TableRow[]>([]);
const salesOrders = ref<TableRow[]>([]);
const supplierMaterialRelations = ref<SupplierMaterialRelation[]>([]);
// 缺陷 13 第二处 (2026-09-01): 同一页的**供应商**下拉 2026-08-20 就有拼音搜索了,
// 而它旁边的**原料**下拉没有 —— 同一个表单里两个下拉搜索能力不一致。
// 请购单那处 (CreateRequisitionDialog) 修的是同一条, 那边的完整理由写在那个文件里。
// ⛔ 不只修被 owner 点到的那一处 (本仓「改共享结构前先数, 改完再数」)。
// ⚠️ 匹配文本取**原料名 + 供应商料号**: 下拉 label 本来就是这两段拼的,
//    只喂原料名会让「按料号搜」这个既有能力反而变弱。
const materialRelationFilter = usePinyinFilter(
  () => supplierMaterialRelations.value,
  (r) => [r.materialName, r.supplierMaterialCode],
);
const handleMaterialRelationFilter = materialRelationFilter.handleFilter;
const handleMaterialRelationVisibleChange = materialRelationFilter.handleVisibleChange;
const filteredMaterialRelations = materialRelationFilter.filtered;
// 空态判定抽在 ./materialDropdownEmptyState —— 那里逐象限可测,
// 尤其钉住「供应商零原料 + 有搜索词」不得再建议搜索(那是不可能成功的指令)。
const materialRelationEmpty = computed(() => resolveMaterialDropdownEmpty({
  hasSupplier: Boolean(form.value.supplierId),
  // ⚠️ 传**全量**条数, ⛔ 不是 filteredMaterialRelations.length ——
  //    后者在搜不到时也是 0, 会把两个象限重新塌成一个。
  relationCount: supplierMaterialRelations.value.length,
  query: materialRelationFilter.query.value,
}));

const purchaseSpecCache = ref<Record<string, SupplierPurchaseSpec[]>>({});

/**
 * 「去配置供应原料」——⛔ 刻意**不用** router.push。
 *
 * 本下拉在 `<el-dialog fullscreen destroy-on-close>` 里（见本文件 :1406）：
 * 路由跳走会把用户填了一半的采购单**不可恢复**地丢掉。
 * 拿一个「没指路」的缺陷换一个「丢数据」的缺陷，不划算。
 *
 * ⇒ 新标签页打开 + 回焦刷新，形状照 `SeasoningBindingDialog.vue:232-239`
 * （仓里对「弹窗内去配置」这个**同一场景**的既有做法，⛔ 不新发明）。
 *
 * ⚠️ `keyword` 是给 `procurement/suppliers/list.vue` 的 `searchKeyword` 播种用的，
 * 本次一并在那边加了读取 —— ⛔ 传一个目标页不读的参数，就是「产出端发了、消费端不读」，
 * 链接看着能点、落地什么也没发生。
 */
function goConfigureSupplierMaterials(): void {
  const supplierName = String(
    suppliers.value.find((s) => String(s.id) === String(form.value.supplierId))?.name ?? '',
  );
  const target = router.resolve({
    path: '/procurement/suppliers',
    query: {
      _returnTo: route.fullPath,
      ...(supplierName ? { keyword: supplierName } : {}),
    },
  }).href;
  window.open(target, '_blank', 'noopener');
  // 用户配完切回本标签页时重拉供应关系 —— 否则他配好了回来, 下拉还是空的,
  // 会以为「配了没用」。once: true 防止监听器堆积。
  window.addEventListener('focus', refreshSupplierMaterialRelations, { once: true });
}

async function refreshSupplierMaterialRelations(): Promise<void> {
  if (!factoryId.value || !form.value.supplierId) return;
  supplierMaterialRelations.value = await resolveSupplierMaterialRelations(
    factoryId.value,
    form.value.supplierId,
    listSupplierMaterials,
  );
}

const materialSpecCache = ref<Record<string, SupplierPurchaseSpec[]>>({});

function materialTaxRate(value: unknown): number | null {
  if (value == null || value === '') return null;
  const match = String(value).match(/^TAX_(\d+(?:\.\d+)?)$/i);
  const numeric = match ? Number(match[1]) : Number(value);
  return Number.isFinite(numeric) && numeric >= 0 && numeric <= 100 ? numeric : null;
}

async function onSupplierChange(): Promise<void> {
  supplierMaterialRelations.value = await resolveSupplierMaterialRelations(
    factoryId.value,
    form.value.supplierId,
    listSupplierMaterials,
  );
  purchaseSpecCache.value = {};
  materialSpecCache.value = {};
  if (backfillingDraftSupplier.value) {
    // D-S411R-01: 给没有供应商的草稿补录供应商时, ⛔ 不清空明细 —— 草稿里的原料与缺口数量
    // 是系统按缺料算出来的, 清空等于让采购员凭记忆重填。
    await rebindDraftLinesToSupplier();
    return;
  }
  form.value.items = [newPurchaseItem()];
}

/**
 * 把草稿已有明细按原料对应到刚选的供应商的供应关系。
 *
 * - 数量与数量单位**保持草稿原值**, 只补供应关系、原料名、税点与供应商价。
 * - 价格走 applyRelationPrice: 关系价的单位与草稿行单位对不上时它会把价留空 (MISSING),
 *   由采购员手填 —— ⛔ 不在前端做单位换算 (utils/unitPricing.ts 的 fail-closed 约定)。
 * - 对不上的行清掉供应关系并列出来, 提交时既有校验「请选择当前供应商可供的所有原料」会拦住。
 */
async function rebindDraftLinesToSupplier(): Promise<void> {
  const { matched, unmatched } = matchDraftLinesToSupplierRelations(
    form.value.items,
    supplierMaterialRelations.value,
  );
  for (const item of unmatched) {
    item.supplierMaterialId = '';
    item.purchasePackagingSpecId = null;
    item.materialPackagingSpecId = null;
  }
  for (const { line: item, relation } of matched) {
    item.supplierMaterialId = relation.id;
    item.purchasePackagingSpecId = null;
    item.materialPackagingSpecId = null;
    const material = materials.value.find((row) => String(row.id) === relation.materialTypeId);
    if (!relation.materialName && material?.name) relation.materialName = String(material.name);
    item.materialName = item.materialName || relation.materialName || undefined;
    const masterTaxRate = materialTaxRate(material?.taxRate);
    if (masterTaxRate !== null) item.taxRate = masterTaxRate;
    applyRelationPrice(item, relation, item.quantityUnit || item.unit);
    syncTaxIncludedPrice(item);
  }
  unmatchedDraftMaterials.value = form.value.supplierId
    ? unmatched.map((item) => item.materialName || item.materialTypeId || t('procurement.orders_list.text_e3c62325f0a3'))
    : [];
  await Promise.all(matched.flatMap(({ relation }) => [
    loadPurchaseSpecs(relation.id),
    loadMaterialSpecs(relation.materialTypeId, relation.id),
  ]));
}

function newPurchaseItem(): ProcurementOrderItem {
  return {
    supplierMaterialId: '', purchasePackagingSpecId: null, materialPackagingSpecId: null,
    materialTypeId: '', quantity: 0,
    unit: '', quantityUnit: '', unitPrice: null, taxIncludedUnitPrice: null,
    priceUnit: '', priceSource: null, taxRate: null,
    // 行级合同号: 客户实际单据是同一张单两行两个合同号(SAN-16572 / SAN-16562),
    // 单头 form.contractNumber 是框架合同号, 放不下。为空时收货侧回落到单头。
    contractNumber: '',
  };
}

async function loadPurchaseSpecs(relationId: string): Promise<SupplierPurchaseSpec[]> {
  if (!purchaseSpecCache.value[relationId]) {
    purchaseSpecCache.value[relationId] = (
      await listSupplierPurchaseSpecs(factoryId.value, form.value.supplierId, relationId)
    ).filter((row) => row.active !== false);
  }
  return purchaseSpecCache.value[relationId];
}

/**
 * 物料侧包装换算的缓存键必须**带上供应关系** —— 推导出来的采购价是按那条关系算的,
 * 只按 materialTypeId 缓存会让换了供应商之后拿到上一家的价。
 */
function materialSpecKey(materialTypeId: string, supplierMaterialId?: string): string {
  return `${materialTypeId}::${supplierMaterialId || ''}`;
}

async function loadMaterialSpecs(
  materialTypeId: string,
  supplierMaterialId?: string,
): Promise<SupplierPurchaseSpec[]> {
  const key = materialSpecKey(materialTypeId, supplierMaterialId);
  if (!materialSpecCache.value[key]) {
    // 带 supplierMaterialId 时后端会顺便把每条规格对应的采购价推导出来
    // (PurchasePriceDerivation) —— 否则「配了包装换算反而没价了」。
    // ⛔ 前端不做单位换算, 见 utils/unitPricing.ts 的 fail-closed 约定。
    const query = supplierMaterialId
      ? `?supplierMaterialId=${encodeURIComponent(supplierMaterialId)}` : '';
    const response = await get<{
      packagingSpecs?: Array<{
        id: string;
        name: string;
        packageUnit: string;
        baseUnit: string;
        conversionFactor: number;
        defaultSpec?: boolean;
        active?: boolean;
        derivedPrice?: number | string | null;
        derivedPriceUnit?: string | null;
        derivedPriceSource?: string | null;
      }>;
    } | null>(`/${factoryId.value}/material-packaging/by-material/${materialTypeId}${query}`);
    materialSpecCache.value[key] = (response.data?.packagingSpecs || [])
      .filter((row) => row.active !== false)
      .map((row) => ({
        id: `material:${row.id}`,
        supplierMaterialId: supplierMaterialId || '',
        materialTypeId,
        name: row.name,
        purchasePackageUnit: row.packageUnit,
        inventoryBaseUnit: row.baseUnit,
        factor: Number(row.conversionFactor),
        defaultSpec: row.defaultSpec,
        active: row.active,
        // 后端 BigDecimal 序列化后可能是 string —— 统一收成 number, 但 ⛔ 不兜底成 0
        // (0 会被 hasConfiguredPrice 当成一个真实报价带进单据)。
        derivedPrice: hasConfiguredPrice(row.derivedPrice) ? Number(row.derivedPrice) : null,
        derivedPriceUnit: row.derivedPriceUnit ?? null,
        derivedPriceSource: row.derivedPriceSource ?? null,
      }));
  }
  return materialSpecCache.value[key];
}

function specsForItem(item: ProcurementOrderItem): SupplierPurchaseSpec[] {
  const supplierSpecs = item.supplierMaterialId
    ? (purchaseSpecCache.value[item.supplierMaterialId] ?? []) : [];
  return supplierSpecs.length > 0
    ? supplierSpecs
    : (materialSpecCache.value[materialSpecKey(item.materialTypeId, item.supplierMaterialId)] ?? []);
}

function hasConfiguredPrice(value: unknown): boolean {
  return value !== null && value !== undefined && value !== '' && Number.isFinite(Number(value));
}

function applyRelationPrice(
  item: ProcurementOrderItem,
  relation: SupplierMaterialRelation,
  expectedPriceUnit: string,
): void {
  // 硬约束 8 (2026-09-02): 这三处原先都是 canonicalUnitCode, 把 只/个 折成 pcs 再比较。
  // item.priceUnit 由本函数写出 (513/519/524 行), 折叠过的值经 canonicalUnitCodeKeepingCount
  // 也救不回来 —— 到了 :893 提交时 i.priceUnit 已经是 'pcs', KeepingCount 对它无效。
  // 后端 PurchaseServiceImpl:3905-3908 (PURCHASE_PRICE_UNIT_RELATION_MISMATCH) 会拿
  // priceUnit 与供应关系采购单位做**精确**比较 —— 'pcs' 归一到「件」而物料字典单位是
  // 「个」/「只」时两者不等, 触发这条 400, 与 :3294 的 422 是同一类阻断的另一个入口。
  const expectedUnit = canonicalUnitCodeKeepingCount(expectedPriceUnit);
  const effectiveUnit = canonicalUnitCodeKeepingCount(relation.effectivePriceUnit);
  const relationUnit = canonicalUnitCodeKeepingCount(relation.purchaseUnit || relation.baseUnit);
  if (hasConfiguredPrice(relation.effectivePurchasePrice) && effectiveUnit === expectedUnit) {
    item.unitPrice = Number(relation.effectivePurchasePrice);
    item.priceUnit = effectiveUnit;
    item.priceSource = relation.priceSource || 'MATERIAL_REFERENCE';
    return;
  }
  if (hasConfiguredPrice(relation.defaultPurchasePrice) && relationUnit === expectedUnit) {
    item.unitPrice = Number(relation.defaultPurchasePrice);
    item.priceUnit = relationUnit;
    item.priceSource = 'SUPPLIER_RELATION';
    return;
  }
  item.unitPrice = null;
  item.priceUnit = expectedUnit;
  item.priceSource = 'MISSING';
}

function priceSourceLabel(source: string | null | undefined): string {
  const labels: Record<string, string> = {
    SUPPLIER_SPEC: t('procurement.orders_list.text_c8245eaa3c40'),
    SUPPLIER_RELATION: t('procurement.orders_list.text_916d2ad28002'),
    // 换算过的必须说出来 —— 采购员看到的数字不是他在供应商页面填的那个, 得知道它从哪来。
    SUPPLIER_RELATION_CONVERTED: t('procurement.orders_list.text_16a99f5a2ed4'),
    MATERIAL_REFERENCE: t('procurement.orders_list.text_b80c62102fa3'),
    MANUAL: t('procurement.orders_list.text_5d07413fb8cb'),
    ORDER_SNAPSHOT: t('procurement.orders_list.text_cc7e5a7226a8'),
    MISSING: t('procurement.orders_list.text_5df5d3849c7c'),
  };
  return labels[String(source || '')] || t('procurement.orders_list.text_41bf9e615634');
}

function syncTaxIncludedPrice(item: ProcurementOrderItem): void {
  item.taxIncludedUnitPrice = purchaseTaxIncludedUnitPrice(item.unitPrice, item.taxRate);
}

function onTaxIncludedPriceEdited(item: ProcurementOrderItem): void {
  item.unitPrice = purchaseUntaxedUnitPrice(item.taxIncludedUnitPrice, item.taxRate);
  item.lineAmount = null;
  item.priceSource = hasConfiguredPrice(item.taxIncludedUnitPrice) && item.unitPrice !== null
    ? 'MANUAL' : 'MISSING';
}

async function onTaxRateInput(item: ProcurementOrderItem, event: Event): Promise<void> {
  const input = event.target as HTMLInputElement;
  const text = input.value.trim().replace(',', '.');
  const numeric = Number(text);
  await onTaxRateEdited(item, !text ? null : Number.isFinite(numeric) ? numeric : text);
  input.value = String(item.taxRate ?? '');
}

async function onTaxRateEdited(item: ProcurementOrderItem, rate: number | string | null): Promise<void> {
  if (confirmingTaxRate.value) return;
  if (isFractionalTaxRate(Number(rate))) {
    rate = await confirmFractionalTaxRate(Number(rate), item.materialName || '');
    if (rate === null || !dialogVisible.value || !form.value.items.includes(item)) return;
  }
  item.taxRate = rate;
  // 默认价和规格报价以未税价为准，不能用已舍入的含税展示价反算。
  const fromQuote = item.priceSource === 'SUPPLIER_RELATION'
    || item.priceSource === 'SUPPLIER_RELATION_CONVERTED'
    || item.priceSource === 'SUPPLIER_SPEC'
    || item.priceSource === 'MATERIAL_REFERENCE';
  if ((fromQuote || item.taxIncludedUnitPrice == null) && hasConfiguredPrice(item.unitPrice)) {
    syncTaxIncludedPrice(item);
    item.lineAmount = null;
    return;
  }
  // 改税率: 含税单价是用户录的, 保持不变; 未税单价按新税率反算, 税额/含税金额随之重算。
  item.unitPrice = purchaseUntaxedUnitPrice(item.taxIncludedUnitPrice, item.taxRate);
  item.lineAmount = null;
  // 先录含税价、后选税率时, 录价那一刻算不出未税价, priceSource 被记成 MISSING;
  // 选了税率算出来了就要改回来, 否则提示仍说「未配置采购价」。
  if (item.priceSource === 'MISSING' && item.unitPrice !== null && hasConfiguredPrice(item.taxIncludedUnitPrice)) {
    item.priceSource = 'MANUAL';
  }
}

async function onSupplierMaterialChange(item: ProcurementOrderItem): Promise<void> {
  const relation = supplierMaterialRelations.value.find((row) => row.id === item.supplierMaterialId);
  if (!relation) return;
  item.materialTypeId = relation.materialTypeId;
  item.purchasePackagingSpecId = null;
  item.materialPackagingSpecId = null;
  // 2026-09-02 阻断性缺陷修复: 字典单位「个」/「只」的物料一律建不了采购单 (422)。
  // 根因: 这里把「个」/「只」折成 'pcs' 写进 item.unit, 提交时 :891 的
  // canonicalUnitCodeKeepingCount 够不着 —— 值已经在这里被换成 'pcs' 了, 是「先破坏
  // 后守卫」的顺序问题(守卫本身没错)。改用 KeepingCount 让「个」/「只」原样走到底。
  const purchaseUnit = canonicalUnitCodeKeepingCount(relation.purchaseUnit || relation.baseUnit);
  item.unit = purchaseUnit;
  item.quantityUnit = purchaseUnit;
  const material = materials.value.find((row) => String(row.id) === relation.materialTypeId);
  if (!relation.materialName && material?.name) relation.materialName = String(material.name);
  item.materialName = relation.materialName || undefined;
  item.taxRate = materialTaxRate(material?.taxRate);
  applyRelationPrice(item, relation, purchaseUnit);
  syncTaxIncludedPrice(item);
  const [supplierSpecs, materialSpecs] = await Promise.all([
    loadPurchaseSpecs(relation.id),
    loadMaterialSpecs(relation.materialTypeId, relation.id),
  ]);
  const specs = supplierSpecs.length > 0 ? supplierSpecs : materialSpecs;
  const defaultSpec = specs.find((row) => row.defaultSpec);
  if (defaultSpec) {
    item.purchasePackagingSpecId = defaultSpec.id;
    onPurchaseSpecChange(item);
  }
}

function onPurchaseSpecChange(item: ProcurementOrderItem): void {
  const spec = specsForItem(item).find((row) => row.id === item.purchasePackagingSpecId);
  const relation = supplierMaterialRelations.value.find((row) => row.id === item.supplierMaterialId);
  if (!relation) return;
  // 同上 (applyRelationPrice 附近的说明) —— 这一路也直接写 item.unit/quantityUnit/priceUnit。
  const unit = canonicalUnitCodeKeepingCount(
    spec?.purchasePackageUnit || relation.purchaseUnit || relation.baseUnit);
  item.materialPackagingSpecId = spec?.id.startsWith('material:')
    ? spec.id.slice('material:'.length) : null;
  item.unit = unit;
  item.quantityUnit = unit;
  item.priceUnit = unit;
  if (hasConfiguredPrice(spec?.quotedPrice)) {
    item.unitPrice = Number(spec?.quotedPrice);
    item.priceSource = 'SUPPLIER_SPEC';
  } else if (hasConfiguredPrice(spec?.derivedPrice)) {
    // 客户 2026-07-30 (Sheet 第 38 行):「设完换算规格后不再自动填入供应商配好的采购单价」。
    // 该规格没有自己的报价, 但后端已用这一行声明的「1 箱 = N kg」把关系价折到了包装单位。
    // 换算是后端做的 —— 前端只搬数, 不碰单位数学 (utils/unitPricing.ts 的三种权威口径)。
    item.unitPrice = Number(spec?.derivedPrice);
    item.priceUnit = canonicalUnitCodeKeepingCount(spec?.derivedPriceUnit || unit);
    item.priceSource = spec?.derivedPriceSource === 'SUPPLIER_RELATION_CONVERTED'
      ? 'SUPPLIER_RELATION_CONVERTED' : 'SUPPLIER_RELATION';
  } else {
    applyRelationPrice(item, relation, unit);
  }
  syncTaxIncludedPrice(item);
}

function inventoryQuantityPreview(item: ProcurementOrderItem): string {
  const spec = specsForItem(item).find((row) => row.id === item.purchasePackagingSpecId);
  const relation = supplierMaterialRelations.value.find((row) => row.id === item.supplierMaterialId);
  const quantity = Number(item.quantity || 0);
  const baseUnit = spec?.inventoryBaseUnit || relation?.baseUnit || relation?.purchaseUnit;
  const inventoryQuantity = spec ? quantity * Number(spec.factor) : quantity;
  return quantity > 0 && baseUnit ? `${Number(inventoryQuantity.toFixed(4))} ${localizedUnit(baseUnit)}` : '-';
}

function requiresPurchaseSpec(item: ProcurementOrderItem): boolean {
  return specsForItem(item).length > 0 && !item.purchasePackagingSpecId;
}

// M-10: 旧版这里手写了一份只有 7 项的 statusMap (漏了 4 个审批环节状态), 现改为
// 从 @/constants/purchaseOrderStatus 取「展示归类」—— 采购员只想知道「批了没/货到没」,
// 11 个后端精确状态在列表页折叠成 7 档 (3 档是多状态并集, 其余 4 档是需要单独区分的
// 终态)。精确状态仍保留在 detail.vue。
const purchaseTypeColumnFilters = [
  { get text() { return t('procurement.orders_list.text_ba6852c021fe'); }, value: 'DIRECT' },
  { get text() { return t('procurement.orders_list.text_aabb4cc1b44a'); }, value: 'UNIFIED' },
  { get text() { return t('procurement.orders_list.text_3560617612dd'); }, value: 'URGENT' },
];
const purchaseStatusColumnFilters = computed(() => PURCHASE_ORDER_STATUS_TIER_OPTIONS.map((tier) => ({
  text: tier.tierLabel,
  value: tier.tierKey,
})));
function filterPurchaseType(value: string, row: TableRow): boolean {
  return String(row.purchaseType || '') === value;
}
function filterPurchaseStatus(value: string, row: TableRow): boolean {
  return getPurchaseOrderStatusTier(String(row.status || ''))?.tierKey === value;
}

const purchaseSortColumns = ['orderNumber', 'supplierName', 'orderDate', 'totalAmount'] as const;
function purchaseSortIcon(direction: false | 'asc' | 'desc'): string {
  if (direction === 'asc') return 'i-lucide-arrow-up';
  if (direction === 'desc') return 'i-lucide-arrow-down';
  return 'i-lucide-arrow-up-down';
}
const purchaseColumnFilters = computed(() => ({
  purchaseType: purchaseTypeColumnFilters,
  status: purchaseStatusColumnFilters.value,
}));
const purchaseTablePinning = { right: ['actions'] };
const purchaseTableSorting = ref<{ id: string; desc: boolean }[]>([]);
const purchaseTableFilters = ref<{ id: string; value: unknown }[]>([]);

function purchaseTableColumn(
  key: string,
  labelKey: string,
  width: number,
  align: 'left' | 'center' | 'right' = 'left',
): TableColumn<TableRow> {
  const style = { width: `${width}px`, minWidth: `${width}px`, textAlign: align };
  return {
    accessorKey: key,
    header: t(labelKey),
    size: width,
    meta: { style: { th: style, td: { textAlign: align } } },
    enableSorting: purchaseSortColumns.some(column => column === key),
    sortDescFirst: false,
    sortUndefined: false,
    sortingFn: (a, b, id) => {
      const left = a.original[id];
      const right = b.original[id];
      return left < right ? -1 : left > right ? 1 : 0;
    },
  };
}

const purchaseTableColumns = computed<TableColumn<TableRow>[]>(() => [
  purchaseTableColumn('orderNumber', 'procurement.orders_list.label_fbcefbb4c11a', 170),
  purchaseTableColumn('supplierName', 'procurement.orders_list.label_033ed5945254', 150),
  ...(procurementColumnVisible('purchaseType') ? [{
    ...purchaseTableColumn('purchaseType', 'procurement.orders_list.label_ba40014ff496', 120, 'center'),
    filterFn: (row: { original: TableRow }, _id: string, value: string) => filterPurchaseType(value, row.original),
  }] : []),
  ...(procurementColumnVisible('orderDate') ? [
    purchaseTableColumn('orderDate', 'procurement.orders_list.label_c0fe7b93ff48', 120),
  ] : []),
  // The price gate applies to the entire column, including its header.
  ...(canViewPrice.value && procurementColumnVisible('totalAmount') ? [
    purchaseTableColumn('totalAmount', 'procurement.orders_list.label_5443cff8d7ae', 130, 'right'),
  ] : []),
  {
    ...purchaseTableColumn('status', 'procurement.orders_list.label_6320b4a8722a', 120, 'center'),
    filterFn: (row, _id, value: string) => filterPurchaseStatus(value, row.original),
  },
  ...(procurementColumnVisible('attachments') ? [
    purchaseTableColumn('attachments', 'procurement.orders_list.label_c7225dbf105e', 200, 'center'),
  ] : []),
  purchaseTableColumn('actions', 'procurement.orders_list.label_ed31fbb483ee', 260, 'center'),
]);

watch([purchaseTableColumns, viewMode], ([columns, mode]) => {
  const activeKeys = new Set(columns.map(column => 'accessorKey' in column ? column.accessorKey : column.id));
  purchaseTableSorting.value = purchaseTableSorting.value.filter(sort => mode === 'table' && activeKeys.has(sort.id));
  purchaseTableFilters.value = purchaseTableFilters.value.filter(filter => mode === 'table' && activeKeys.has(filter.id));
});

// Kanban 视图按精确 row.status 分组 (KanbanView 内部是严格字符串匹配), 之前直接把
// 只有 7 项的旧 statusMap 塞给它当 columns —— 意味着落在缺的 4 个状态上的行会被
// discoveredColumns 判定为"不在已知列里"而整行从看板消失 (M-10 的又一个受害面, 不只是
// 筛选器)。改成: 给每行算出归类 tierKey 当分组字段, columns 用同一份 7 档归类,
// 与表格/筛选器口径保持一致, 且天然不会再漏行。
/*
 * ⚠️ 返回类型必须显式写成 Record<string, any>[]，⛔ 不能让它自己推。
 *
 * `row` 是 any，展开 any **不会**给对象字面量贡献任何已知键，于是 TS 把元素类型
 * 推成**恰好** `{ __statusTierKey: string }`。KanbanView 的 props 是
 * `statusField: keyof T` / `titleField?: keyof T`，T 一旦被绑成那个单键类型，
 * `keyof T` 就只有 `"__statusTierKey"` 一个值 ——
 * 于是 title-field="orderNumber" / subtitle-field="supplierName" / row-key="id"
 * 三个全部 TS2322。
 *
 * 🔴 这个错**在 `vue-tsc --noEmit` 下看不见**：本仓根 tsconfig 是
 * `{files: [], references: [...]}`，裸跑 --noEmit 检查 **0 个文件**，必然 exit 0。
 * 权威命令是 `vue-tsc -b`（package.json 的 build:check 用的就是它）。
 */
const kanbanRows = computed<Record<string, any>[]>(() =>
  tableData.value.map((row) => ({
    ...row,
    __statusTierKey: getPurchaseOrderStatusTier(String(row.status || ''))?.tierKey || String(row.status || ''),
  }))
);
const kanbanStatusColumns = computed(() => PURCHASE_ORDER_STATUS_TIER_OPTIONS.map((tier) => ({
  status: tier.tierKey,
  label: tier.tierLabel,
})));

// D13: Dirty form guard — warn user before leaving with unsaved changes
const isDirty = ref(false);
watch(dialogVisible, (val) => { isDirty.value = val; });
function handleBeforeUnload(e: BeforeUnloadEvent) {
  if (isDirty.value) { e.preventDefault(); e.returnValue = ''; }
}
onMounted(() => {
  loadData();
  loadSuppliers();
  loadMaterials();
  loadSalesOrders();
  const editId = String(route.query.edit || '');
  if (editId) launchEditDialog(editId);
  else void applyReadinessPrefill();
  window.addEventListener('beforeunload', handleBeforeUnload);
});

// 建厂就绪页「新建第一张采购单」: 打开新建对话框并带入供应商; 供应商已不可选就明说。
async function applyReadinessPrefill(): Promise<void> {
  const prefill = readReadinessPrefill(route.query, ['supplierId', 'materialTypeId']);
  if (!prefill) return;
  openCreateDialog();
  await refreshDropdownSources();
  const supplier = pickPrefilled(suppliers.value, prefill.supplierId);
  if (!supplier) {
    ElMessage.warning(t('procurement.orders_list.message_8f104ecc2c67'));
    return;
  }
  form.value.supplierId = String(supplier.id);
  await onSupplierChange();
  const { fromReadiness: _a, supplierId: _b, materialTypeId: _c, ...rest } = route.query as Record<string, unknown>;
  await router.replace({ path: route.path, query: rest as Record<string, string> });
}

// 这个入口坏过两次, 两次的症状都是「地址栏变了但什么也没发生」: 先是 watch 缺失, 后是
// openEditDialog 内部抛异常而 `void` 把 rejection 丢掉. 任何未处理的异常都会复现同一症状,
// 所以统一从这里进, 失败必须变成看得见的错误.
function launchEditDialog(orderId: string): void {
  void openEditDialog(orderId).catch(async (error: unknown) => {
    // 清 query 会触发路由守卫清理消息；必须等导航结束后再展示本次错误。
    await clearEditQuery();
    ElMessage({
      message: (error as Error)?.message || t('procurement.orders_list.text_457dbee68e93'),
      type: 'error',
      duration: 0,
      showClose: true,
    });
  });
}

// 点「编辑」时用户已经在 /procurement/orders 上, router.push 只改 query 不换路由 → Vue 复用同一个
// 组件实例, onMounted 不会二次执行. 旧代码只在 onMounted 读一次 route.query.edit, 于是地址栏多出
// ?edit=xxx 而编辑弹窗永远不打开 —— 即客户反馈的「点击后仅会在域名后新增字符且无响应」.
watch(() => route.query.edit, (value) => {
  const editId = String(value || '');
  if (editId) launchEditDialog(editId);
});
onBeforeUnmount(() => { window.removeEventListener('beforeunload', handleBeforeUnload); });

async function loadData() {
  if (!factoryId.value) return;
  loading.value = true;
  try {
    const url = statusFilter.value
      ? `/${factoryId.value}/purchase/orders/by-status`
      : `/${factoryId.value}/purchase/orders`;
    const params: TableRow = { page: pagination.value.page, size: pagination.value.size };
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
    const response = await get(url, { params });
    if (response.success && response.data) {
      const rows = response.data.content || [];
      tableData.value = rows;
      pagination.value.total = response.data.totalElements || 0;

      // Sprint 6 W3-A — fire-and-forget batch 3-chip counts (文件/图片/合同).
      // List itself is unaffected by chip request failure; chip falls back to "-".
      void fetchLinkChipCounts(rows.map((r: TableRow) => String(r.id)).filter(Boolean));
    } else if (response.success === false) {
      ElMessage.error(response.message || t('procurement.orders_list.message_d1abfa54a4ac'));
    }
  } catch (error) {
    // Interceptor shows specific toast; dedupe fallback
    console.error('[失败]', error);
  } finally {
    loading.value = false;
  }
}

async function loadSuppliers() {
  if (!factoryId.value) return;
  try {
    const res = await get(`/${factoryId.value}/suppliers`, { params: { page: 1, size: 100 } });
    if (res.success && res.data) suppliers.value = res.data.content || [];
  } catch { /* axios interceptor already displayed error toast */ }
}

async function loadMaterials() {
  if (!factoryId.value) return;
  try {
    // Bug B3 fix: use /active endpoint (unpaginated, same source as BOM and warehouse)
    const res = await get(`/${factoryId.value}/raw-material-types/active`);
    if (res.success && res.data) materials.value = Array.isArray(res.data) ? res.data : res.data.content || [];
  } catch { /* axios interceptor already displayed error toast */ }
}

async function loadSalesOrders() {
  if (!factoryId.value) return;
  try {
    const res = await get(`/${factoryId.value}/sales/orders`, { params: { page: 1, size: 100 } });
    if (res.success && res.data) salesOrders.value = res.data.content || [];
  } catch { /* optional field, ignore errors */ }
}

/**
 * 三个下拉的数据源刷新 —— **不阻塞弹窗显示**。
 *
 * 2026-08-21 owner 实测「点新建采购订单要 2~3 秒才有反应」。成因不是网络慢，是
 * `openCreateDialog` / `openEditDialog` 都把 `await Promise.all([三个 loader])` 放在
 * `dialogVisible = true` **前面** —— 弹窗要等三个请求全回来才显示。
 *
 * ⚠️ 本文件已经有过两次同一结构的 prod 事故 (2026-08-04「点了没反应」: 其中一个请求
 * 404 抛出, 在 `dialogVisible = true` 之前就断了)。
 * ▎「永远打不开」和「2 秒才打开」是同一个结构缺陷的两个刻度 —— 之前只修了失败那一刻度。
 * ⇒ 根治是**先显示弹窗, 再取数**, 让「取数」在结构上不可能再影响「弹窗出不出来」。
 *
 * ⛔ 保留 2026-04-28 张权反馈那条修复的**意图**(每次打开强制刷新, 防止 dropdown 用旧
 *    cache): 改的是「阻塞地刷新」, 不是「不刷新」。三个 loader 自己 catch 不会 reject,
 *    刷新期间 select 挂 `:loading` 让用户看得见「还在更新」。
 */
const dropdownsRefreshing = ref(false);
function refreshDropdownSources(): Promise<void> {
  dropdownsRefreshing.value = true;
  return Promise.all([loadSuppliers(), loadMaterials(), loadSalesOrders()])
    .then((): void => undefined)
    // ⚠️ 显式 `: void` 不是啰嗦: 缺了它 vue-tsc 报 TS7011(隐式 any 返回值)。
    //    2026-08-21 实测漏网 —— 那次提交只跑了 vitest, ⛔ 没跑 vue-tsc -b --force,
    //    而本仓 `vue-tsc --noEmit` 检查 0 个文件、vitest 也不做类型检查, 于是一路溜到 prod。
    .finally((): void => {
      dropdownsRefreshing.value = false;
    });
}

function addItem() {
  form.value.items.push(newPurchaseItem());
}

function removeItem(index: number) {
  if (form.value.items.length > 1) form.value.items.splice(index, 1);
}

const submitting = ref(false);

async function handleCreate() {
  if (submitting.value || confirmingTaxRate.value) return;
  if (createdOrderId.value) {
    submitting.value = true;
    try {
      const result = await createAttachmentRef.value?.uploadQueued(createdOrderId.value);
      if ((result?.failed ?? 0) > 0) {
        ElMessage.error(t('procurement.orders_list.message_df1193adf643'));
        return;
      }
      ElMessage.success(t('procurement.orders_list.message_a171ef03bc11'));
      dialogVisible.value = false;
      resetForm();
      loadData();
    } finally {
      submitting.value = false;
    }
    return;
  }
  if (!form.value.supplierId) return ElMessage.warning(t('procurement.orders_list.message_ade9f5ce860c'));
  if (!Array.isArray(form.value.items) || form.value.items.length === 0) {
    return ElMessage.warning(t('procurement.orders_list.message_3907c70c9e30'));
  }
  if (form.value.items.some(i => !i.supplierMaterialId || !i.materialTypeId)) return ElMessage.warning(t('procurement.orders_list.message_123b3448cfd6'));
  const missingSpecIndex = form.value.items.findIndex(requiresPurchaseSpec);
  if (missingSpecIndex >= 0) return ElMessage.warning(t('procurement.orders_list.message_06c151dc27ac', { value1: String(missingSpecIndex + 1) }));
  const invalidQtyIndex = form.value.items.findIndex(i => !quantityIsValid(i.quantity));
  if (invalidQtyIndex >= 0) {
    return ElMessage.warning(t('validation.order.rowMinimumQuantity', { row: invalidQtyIndex + 1 }));
  }
  if (form.value.items.some(i => !i.unit)) return ElMessage.warning(t('procurement.orders_list.message_166b103cb567'));
  const invalidTaxRateIndex = form.value.items.findIndex((i) => validateTaxRate(i.taxRate));
  if (invalidTaxRateIndex >= 0) {
    return ElMessage.warning(t('procurement.orders_list.message_a48d15c522ab', { value1: String(invalidTaxRateIndex + 1), value2: String(validateTaxRate(form.value.items[invalidTaxRateIndex].taxRate)) }));
  }
  const missingPriceIndex = form.value.items.findIndex((i) =>
    !hasConfiguredPrice(i.taxIncludedUnitPrice) || i.unitPrice === null);
  if (missingPriceIndex >= 0) {
    return ElMessage.warning(t('procurement.orders_list.message_068ab7caca9c', { value1: String(missingPriceIndex + 1) }));
  }
  // 硬约束 8 登记 (故意不改): 纯粹的「是否为空」判断, canonicalUnitCode 与
  // canonicalUnitCodeKeepingCount 对任何非空输入都返回非空字符串(KeepingCount 只是
  // 把「个」/「只」的返回值从 'pcs' 换成原字面), !x 的真值结果对所有输入完全一致 ——
  // 换了没有任何行为差异, 不引入无意义 diff。
  if (form.value.items.some(i => !canonicalUnitCode(i.priceUnit))) {
    return ElMessage.warning(t('procurement.orders_list.message_a12f2bac9536'));
  }
  submitting.value = true;
  try {
    if (!isValidDateValue(form.value.expectedDeliveryDate, false)) {
      ElMessage.warning(t('common.mergepurchasedialog.text_purchase_date_invalid_sys1218'));
      return;
    }
    if (!await confirmPastDelivery(form.value.expectedDeliveryDate, ElMessageBox.confirm)) return;
    // W-12 fix (Round 15): previously relatedSalesOrderId was stripped from payload
    // and only embedded as "[关联销售订单: SO-XXX]" in remark. Now that the backend has
    // a proper sales_order_id column + filter (V20260424_03 + PurchaseService fix),
    // pass it through as salesOrderId. Keep the remark text for backward-compat
    // readability — users who view old POs will still see the ref.
    let remark = form.value.remark || '';
    const salesOrderId = form.value.relatedSalesOrderId || null;
    if (form.value.relatedSalesOrderId) {
      const so = salesOrders.value.find((o: TableRow) => o.id === form.value.relatedSalesOrderId);
      const soRef = so ? `[关联销售订单: ${so.orderNumber}]` : '';
      remark = soRef ? (remark ? (nativeDemoState.value?.runKey === remark ? `${remark} ${soRef}` : `${soRef} ${remark}`) : soRef) : remark;
    }
    const { relatedSalesOrderId: _unused, items, ...formData } = form.value;
    const payload = {
      ...formData,
      items: items.map(({ taxIncludedUnitPrice: _taxIncludedUnitPrice, ...i }) => ({
        ...i,
        // 含税单价或税点变化时已实时反算；提交只发送当时可见状态对应的未税快照。
        unitPrice: i.unitPrice,
        purchasePackagingSpecId: i.purchasePackagingSpecId?.startsWith('material:')
          ? null : i.purchasePackagingSpecId,
        materialPackagingSpecId: i.purchasePackagingSpecId?.startsWith('material:')
          ? i.purchasePackagingSpecId.slice('material:'.length)
          : i.materialPackagingSpecId || null,
        unit: canonicalUnitCodeKeepingCount(i.quantityUnit || i.unit),
        quantityUnit: canonicalUnitCodeKeepingCount(i.quantityUnit || i.unit),
        priceUnit: canonicalUnitCodeKeepingCount(i.priceUnit),
        taxRate: normalizeTaxRateForPayload(i.taxRate),
      })),
      remark,
      salesOrderId,
      orderDate: isEditing.value ? editingOrderDate.value : factoryToday(),
      ...(isEditing.value ? { version: editingVersion.value } : {}),
    };
    const res = isEditing.value
      ? await put(`/${factoryId.value}/purchase/orders/${editingOrderId.value}`, payload)
      : await post(`/${factoryId.value}/purchase/orders`, payload);
    if (res.success) {
      const savedOrderId = String((res.data as TableRow | undefined)?.id || editingOrderId.value || '');
      if (!isEditing.value && attachmentQueue.value.total > 0) {
        if (!savedOrderId) {
          ElMessage.error(t('procurement.orders_list.message_4dd69b5bc441'));
          return;
        }
        createdOrderId.value = savedOrderId;
        const uploadResult = await createAttachmentRef.value?.uploadQueued(savedOrderId);
        if ((uploadResult?.failed ?? 0) > 0) {
          ElMessage.error(t('procurement.orders_list.message_1f0822dd5555'));
          return;
        }
      }
      ElMessage.success(isEditing.value ? t('procurement.orders_list.message_baf213ff1798') : t('procurement.orders_list.message_da4b34c48ef4'));
      dialogVisible.value = false;
      resetForm();
      await clearEditQuery();
      loadData();
    } else {
      ElMessage.error(res.message || t('procurement.orders_list.message_7e6a71efbf63'));
    }
  } catch (error) {
    // Interceptor shows specific toast; dedupe fallback
    console.error('[失败]', error);
  } finally {
    submitting.value = false;
  }
}

useNativeDemoAdapters('procurement-orders-list', [
  commerceAdapter('purchase-create', () => canWrite.value, async ({ state, ui }) => {
    const response = await ui.capture({ method: 'POST', path: '/purchase/orders' }, () => ui.click('[data-testid="purchase-create-submit"]', '原生保存采购草稿'));
    await ui.hold('采购草稿保存后');
    const created = entityFromResponse(response);
    if (!created?.id) throw new Error('原生采购保存响应缺少订单 ID');
    const order = entityFromResponse(await ui.read(`/purchase/orders/${created.id}`));
    if (order) ui.remember('purchaseOrder', order);
    return order;
  }, async ({ state, context, ui }) => {
    openCreateDialog();
    await ui.fill('供应商', () => { form.value.supplierId = String(context.supplier.id) });
    await onSupplierChange();
    const materialRelation = supplierMaterialRelations.value.find(row => String(row.materialTypeId) === String(context.material.id));
    const packagingRelation = supplierMaterialRelations.value.find(row => String(row.materialTypeId) === String(context.packaging.id));
    if (!materialRelation || !packagingRelation) throw new Error('演示供应商缺少原料或包材供应关系');
    await ui.fill('主原料', () => { form.value.items[0].supplierMaterialId = String(materialRelation.id) });
    await onSupplierMaterialChange(form.value.items[0]);
    form.value.items[0].quantity = context.rawQuantity;
    form.value.items[0].unitPrice = Number(context.material.unitPrice);
    form.value.items[0].taxIncludedUnitPrice = Number(context.material.unitPrice);
    form.value.items[0].taxRate = 0;
    if (form.value.items.length < 2) addItem();
    await ui.fill('包材', () => { form.value.items[1].supplierMaterialId = String(packagingRelation.id) });
    await onSupplierMaterialChange(form.value.items[1]);
    form.value.items[1].quantity = context.finishedQuantity;
    form.value.items[1].unitPrice = Number(context.packaging.unitPrice);
    form.value.items[1].taxIncludedUnitPrice = Number(context.packaging.unitPrice);
    form.value.items[1].taxRate = 0;
    form.value.remark = state.runKey;
  }),
  commerceAdapter('purchase-link-sales', () => canWrite.value, async ({ state, ui }) => {
    const response = await ui.capture({ method: 'PUT', path: /\/purchase\/orders\/[^/]+$/ }, () => ui.click('[data-testid="purchase-link-sales-submit"]', '原生保存采购关联销售订单'));
    await ui.hold('采购关联保存后');
    const saved = entityFromResponse(response);
    if (!saved?.id || String(saved.salesOrderId) !== String(state.entities.salesOrder?.id)) throw new Error('采购关联响应未返回本次销售订单 ID');
    const entity = entityFromResponse(await ui.read(`/purchase/orders/${saved.id}`));
    if (entity) ui.remember('purchaseOrder', entity);
    return entity;
  }, async ({ state, ui }) => {
    const purchaseId = state.entities.purchaseOrder?.id;
    const salesId = state.entities.salesOrder?.id;
    if (!purchaseId || !salesId) throw new Error('缺少本次采购单或销售单 ID，不能建立关联');
    await openEditDialog(String(purchaseId));
    await ui.fill('关联销售订单', () => { form.value.relatedSalesOrderId = String(salesId) });
    form.value.remark = state.runKey;
  }),
])

function resetForm() {
  editingOrderId.value = '';
  editingVersion.value = null;
  editingOrderDate.value = '';
  editingOrderStatus.value = '';
  editingOriginalSupplierId.value = '';
  unmatchedDraftMaterials.value = [];
  form.value = { supplierId: '', purchaseType: 'DIRECT', expectedDeliveryDate: '', remark: '', relatedSalesOrderId: '', contractNumber: '', settlementType: '', invoiceReminderDays: null, items: [newPurchaseItem()], customFields: {} as TableRow };
  supplierMaterialRelations.value = [];
  purchaseSpecCache.value = {};
  createdOrderId.value = '';
  attachmentQueue.value = { total: 0, pending: 0, failed: 0 };
  createAttachmentRef.value?.clear();
}

// 张权 Apr 28 反馈: "基础数据已经新建了 但是采购订单 下拉没有选项"
// — 用户先打开本页, dropdown 已加载; 然后跳到基础数据页新建供应商/原料;
// 切回本页打开新建对话框时, dropdown 仍是旧 cache. 修复: 每次打开对话框
// 强制刷新 3 个 dropdown 数据源.
function openCreateDialog() {
  resetForm();
  // ⚠️ 顺序是判据的一部分: 先显示, 再取数。反过来写就是本轮修的那个缺陷。
  dialogVisible.value = true;
  void refreshDropdownSources();
}

async function clearEditQuery() {
  if (!route.query.edit) return;
  const query = { ...route.query };
  delete query.edit;
  await router.replace({ path: route.path, query });
}

async function closeOrderEditor() {
  if (createdOrderId.value && (attachmentQueue.value.pending > 0 || attachmentQueue.value.failed > 0)) {
    try {
      await ElMessageBox.confirm(
        t('procurement.orders_list.message_7e38a19bc8f7'),
        t('procurement.orders_list.message_a7fb4a0a1864'),
        { type: 'warning', confirmButtonText: t('procurement.orders_list.confirmbuttontext_5e7c85092474'), cancelButtonText: t('procurement.orders_list.cancelbuttontext_272a062f3921') },
      );
    } catch { return; }
  }
  dialogVisible.value = false;
  resetForm();
  await clearEditQuery();
}

async function openEditDialog(orderId: string) {
  resetForm();
  // 三个下拉与单据读取**并行**, 且不 await —— 它们只喂 el-option 的 label,
  // 预填只用到 id (form.supplierId = order.supplierId), 不依赖列表先到。
  // ⛔ 不能像新建那样「先开弹窗」: 下面的草稿判定不通过时**根本不该开**,
  //    先开再关会闪一下, 比慢更糟。所以这里只能减少要等的来回数 (6 → 3)。
  void refreshDropdownSources();
  // 编辑入口在清 query 后统一显示错误，避免请求层的异步 toast 与页面重复提示。
  const response = await get<TableRow>(`/${factoryId.value}/purchase/orders/${orderId}`, { _silent: true });
  if (!response.success || !response.data) {
    // 静默 return 会让用户第二次看到「点了没反应」, 且地址栏已经变了 —— 读不到单子必须说清楚.
    await clearEditQuery();
    ElMessage({
      message: response.message || t('procurement.orders_list.text_a02b005286d7'),
      type: 'error',
      duration: 0,
      showClose: true,
    });
    return;
  }
  const order = response.data;
  if (String(order.status) !== 'DRAFT') {
    // 同函数内其它拒绝分支都是 sticky 的, 只有这一条是 3 秒即散的 warning ——
    // 而它恰恰是最像「点了没反应」的那条 (地址栏已经变了, 弹窗不开, 提示又一闪而过).
    // 按防呆规范「4 位一体」: 具体原因 + sticky + 下一步动作.
    await clearEditQuery();
    ElMessage({
      message: t('procurement.orders_list.message_9a10bbeaad3a', { value1: String(getPurchaseOrderStatusLabel(String(order.status))?.text || enumLabel(String(order.status))) })
        + t('procurement.orders_list.text_b33812f3d474'),
      type: 'warning',
      duration: 0,
      showClose: true,
    });
    return;
  }
  editingOrderId.value = orderId;
  editingVersion.value = Number(order.version);
  editingOrderDate.value = String(order.orderDate || factoryToday());
  const orderSupplierId = String(order.supplierId || '');
  editingOrderStatus.value = String(order.status || '');
  editingOriginalSupplierId.value = orderSupplierId;
  form.value.supplierId = orderSupplierId;
  // 「开始采购」按销售订单自动生成的草稿单没有供应商 (Sheet 第 22 行), 而编辑入口正是
  // 为「事后补录供应商」而加的. 这里必须容许空 supplierId —— 空 id 直接拼进
  // /{factoryId}/suppliers/{supplierId}/materials 会得到 /suppliers//materials 并 404,
  // 把整个 openEditDialog 打断在 dialogVisible=true 之前, 复现「点了没反应」.
  supplierMaterialRelations.value = await resolveSupplierMaterialRelations(
    factoryId.value,
    orderSupplierId,
    listSupplierMaterials,
  );
  await Promise.all(supplierMaterialRelations.value.flatMap((relation) => [
    loadPurchaseSpecs(relation.id),
    loadMaterialSpecs(relation.materialTypeId, relation.id),
  ]));
  form.value = {
    supplierId: orderSupplierId,
    purchaseType: String(order.purchaseType || 'DIRECT'),
    expectedDeliveryDate: String(order.expectedDeliveryDate || ''),
    remark: String(order.remark || ''),
    relatedSalesOrderId: String(order.salesOrderId || order.relatedSalesOrderId || ''),
    contractNumber: String(order.contractNumber || ''),
    settlementType: String(order.settlementType || ''),
    invoiceReminderDays: order.invoiceReminderDays == null ? null : Number(order.invoiceReminderDays),
    items: (Array.isArray(order.items) ? order.items : []).map((raw) => {
      const item = raw as TableRow;
      // openEditDialog 把已保存的单据读回表单 —— 这里若折叠, 保存下来的「个」/「只」
      // 会在打开编辑时被换成 'pcs', 用户不改任何东西直接重新提交也会复现同一个 422/400
      // (:891 的 KeepingCount 救不回已经在这里被换掉的值)。
      const quantityUnit = canonicalUnitCodeKeepingCount(item.quantityUnit || item.unit);
      return {
        supplierMaterialId: String(item.supplierMaterialId || supplierMaterialRelations.value.find((relation) => relation.materialTypeId === String(item.materialTypeId || ''))?.id || ''),
        purchasePackagingSpecId: item.purchasePackagingSpecId
          ? String(item.purchasePackagingSpecId)
          : item.materialPackagingSpecId
            ? `material:${String(item.materialPackagingSpecId)}`
            : null,
        materialPackagingSpecId: item.materialPackagingSpecId ? String(item.materialPackagingSpecId) : null,
        materialTypeId: String(item.materialTypeId || ''),
        materialName: item.materialName == null ? undefined : String(item.materialName),
        quantity: Number(item.quantity || 0),
        unit: quantityUnit,
        quantityUnit,
        unitPrice: item.unitPrice == null ? null : Number(item.unitPrice),
        taxIncludedUnitPrice: purchaseTaxIncludedUnitPrice(item.unitPrice, item.taxRate),
        priceUnit: canonicalUnitCodeKeepingCount(item.priceUnit || item.unit),
        priceSource: String(item.priceSource || 'ORDER_SNAPSHOT'),
        lineAmount: item.lineAmount == null ? null : Number(item.lineAmount),
        convertedPricingQuantity: item.convertedPricingQuantity == null ? null : Number(item.convertedPricingQuantity),
        taxRate: item.taxRate == null ? null : Number(item.taxRate),
        contractNumber: String(item.contractNumber || ''),
      };
    }),
    customFields: (order.customFields as TableRow) || {},
  };
  if (!form.value.items.length) addItem();
  dialogVisible.value = true;
}

async function handleAction(orderId: string, action: string) {
  const actionMap: Record<string, { label: string; url: string }> = {
    submit: { label: t('procurement.orders_list.label_08a85f4ab4ba'), url: `/${factoryId.value}/purchase/orders/${orderId}/submit` },
    cancel: { label: t('procurement.orders_list.label_2cd0f3be8738'), url: `/${factoryId.value}/purchase/orders/${orderId}/cancel` },
  };
  const a = actionMap[action];
  if (!a) return;
  // 防呆 Rule2 (fool-proof-design): 确认框必带身份信息 (单号/供应商/金额),
  // 不用泛泛的"确认审批此采购订单？" —— 低技术素养用户需明确知道在操作哪一单。
  const row = tableData.value.find((r) => String(r.id) === String(orderId));
  const ctx = row
    ? `${row.orderNumber || ''}${row.supplierName ? ' · ' + row.supplierName : ''}` +
      `${row.totalAmount != null ? ' · ¥' + Number(row.totalAmount).toLocaleString('zh-CN', { minimumFractionDigits: 2 }) : ''}`
    : '';
  try {
    await ElMessageBox.confirm(
      ctx ? t('procurement.orders_list.message_c44a831e3dbf', { value1: String(a.label), value2: String(ctx) }) : t('procurement.orders_list.message_a92ec2e3a0ac', { value1: String(a.label), value2: String(label('purchaseOrder')) }),
      t('procurement.orders_list.message_04e1b06543c8', { value1: String(a.label) }),
      { type: 'warning', confirmButtonText: t('procurement.orders_list.message_c447e931aca1', { value1: String(a.label) }), cancelButtonText: t('procurement.orders_list.cancelbuttontext_2cd0f3be8738') },
    );
    const res = await post(a.url);
    if (res.success) {
      ElMessage.success(t('procurement.orders_list.message_b0512b6d34b3', { value1: String(a.label) }));
      loadData();
    } else {
      ElMessage.error(res.message || t('procurement.orders_list.message_4e76f5cc2546', { value1: String(a.label) }));
    }
  } catch (error) { if (error !== 'cancel') ElMessage.error(t('procurement.orders_list.message_4e76f5cc2546', { value1: String(a.label) })); }
}

function goDetail(id: string) {
  router.push(`/procurement/orders/${id}`);
}

// P0 (六扇门 May 7 transcript): 列表行内直接下载 PDF 供货单
const pdfDownloadingIds = ref<Set<string>>(new Set());
async function handleDownloadPdf(row: TableRow) {
  if (!factoryId.value || !row.id) return;
  const id = String(row.id);
  if (pdfDownloadingIds.value.has(id)) return;
  pdfDownloadingIds.value.add(id);
  try {
    const response = await request.get(
      `/${factoryId.value}/purchase/orders/${id}/pdf`,
      {
        params: { external: true },
        responseType: 'blob',
      }
    );
    const blob = new Blob([response.data], { type: 'application/pdf' });
    const url = URL.createObjectURL(blob);
    const link = document.createElement('a');
    link.href = url;
    link.download = `供货单_${row.orderNumber || id}.pdf`;
    document.body.appendChild(link);
    link.click();
    document.body.removeChild(link);
    URL.revokeObjectURL(url);
    ElMessage.success(t('procurement.orders_list.message_f133eb3c65f4'));
  } catch (e) {
    console.error('[PDF 下载失败]', e);
    ElMessage.error(t('procurement.orders_list.message_a0e81cb79614'));
  } finally {
    pdfDownloadingIds.value.delete(id);
  }
}

function handlePageChange(page: number) { pagination.value.page = page; loadData(); }
function handleSizeChange(size: number) { pagination.value.size = size; pagination.value.page = 1; loadData(); }
function handleStatusChange() { pagination.value.page = 1; loadData(); }
function handleSearch() { pagination.value.page = 1; loadData(); }
function handleRefresh() {
  statusFilter.value = '';
  searchKeyword.value = '';
  dateRange.value = null;
  pagination.value.page = 1;
  loadData();
}

// ==================== AI Entry ====================
const aiEntryVisible = ref(false);
const aiEntryInitialInput = useAiEntryLink(aiEntryVisible, canWrite, () => ({ factoryId: factoryId.value || '', actorId: String(authStore.user?.id || '') }));

// ==================== Forward Share Dialog (PR #872) ====================
// State for ForwardShareDialog — scoped to the row clicked via 转发 inline chip.
const forwardDialogVisible = ref(false);
const forwardEntityId = ref('');
const forwardEntityLabel = ref('');

function guardPurchaseAiQuote(params: TableRow): string | null {
  if (!Array.isArray(params.items)) return null;
  for (const [index, item] of (params.items as TableRow[]).entries()) {
    const match = resolveReferenceByName(String(item.materialName || ''), materials.value);
    if (match.status !== 'MATCHED') continue; // Existing reference checks handle this.
    const material = materials.value.find((row) => String(row.id) === match.id);
    const configuredRate = materialTaxRate(material?.taxRate);
    const suppliedRate = materialTaxRate(item.taxRate);
    // 歧义税率由填单动作确认，确认后再校验档案税率和报价。
    if (suppliedRate !== null && isFractionalTaxRate(suppliedRate)) continue;
    if (configuredRate !== null && suppliedRate !== null && suppliedRate !== configuredRate) {
      return t('procurement.orders_list.message_f0d6b0e8102e', { value1: String(index + 1), value2: String(suppliedRate), value3: String(configuredRate) });
    }
    const price = item.taxIncludedUnitPrice ?? item.unitPrice;
    if (price == null || price === '') continue;
    const rate = configuredRate ?? suppliedRate;
    if (rate === null) continue;
    const rawQuantityUnit = item.quantityUnit || item.unit;
    const rawPriceUnit = item.priceUnit || item.unit;
    if (!rawQuantityUnit || !rawPriceUnit) continue;
    const quantityUnit = canonicalUnitCodeKeepingCount(rawQuantityUnit);
    const priceUnit = canonicalUnitCodeKeepingCount(rawPriceUnit);
    const materialUnit = canonicalUnitCodeKeepingCount(material?.unit);
    // Only compare an explicitly supplied quote in this material's maintained base unit.
    // Other units/conversions remain governed by the existing native form/server checks.
    if (!materialUnit || quantityUnit !== materialUnit || priceUnit !== materialUnit) continue;
    const difference = purchaseAiQuoteDifference(Number(item.quantity), Number(price), rate);
    if (difference) return t('procurement.orders_list.message_bcbc19f229c3', { value1: String(index + 1), value2: String(difference.quoted), value3: String(difference.stored) });
  }
  return null;
}

async function handleAiFill(params: TableRow) {
  if (confirmingTaxRate.value) return;
  if (Array.isArray(params.items)) {
    const confirmedItems: TableRow[] = [];
    for (const item of params.items as TableRow[]) {
      const suppliedRate = materialTaxRate(item.taxRate);
      if (suppliedRate === null || !isFractionalTaxRate(suppliedRate)) {
        confirmedItems.push(item);
        continue;
      }
      const confirmed = await confirmFractionalTaxRate(suppliedRate, String(item.materialName || ''));
      if (confirmed === null) return;
      confirmedItems.push({ ...item, taxRate: confirmed });
    }
    params = { ...params, items: confirmedItems };
  }
  const quoteWarning = guardPurchaseAiQuote(params);
  if (quoteWarning) { ElMessage.warning(quoteWarning); return; }
  resetForm();
  // Match supplierName to supplierId
  const supplierName = String(params.supplierName || '');
  const supplierResolution = resolveReferenceByName(supplierName, suppliers.value);
  if (supplierResolution.status !== 'MATCHED') {
    ElMessage.warning(supplierResolution.status === 'AMBIGUOUS'
      ? t('procurement.orders_list.message_a52c8b9d9edb', { value1: String(supplierName) })
      : t('procurement.orders_list.message_c85393d3fc82', { value1: String(supplierName) }));
    return;
  }
  form.value.supplierId = supplierResolution.id;
  form.value.purchaseType = String(params.purchaseType || 'DIRECT');
  form.value.expectedDeliveryDate = String(params.expectedDeliveryDate || '');
  form.value.remark = String(params.remark || '');

  if (Array.isArray(params.items) && params.items.length > 0) {
    try {
      await refreshSupplierMaterialRelations();
      form.value.items = (params.items as TableRow[]).map((item) => {
      // Try to match materialName to materialTypeId
      const matName = String(item.materialName || '');
      const materialResolution = resolveReferenceByName(matName, materials.value);
      if (materialResolution.status !== 'MATCHED') {
        throw new Error(t('procurement.orders_list.message_1ce61a90f98e', { value1: String(matName), value2: String(materialResolution.status === 'AMBIGUOUS' ? t('procurement.orders_list.text_cfc46d6a621a') : t('procurement.orders_list.text_12129b289261')) }));
      }
      const relation = supplierMaterialRelations.value.find((row) => String(row.materialTypeId) === materialResolution.id && row.active !== false);
      if (!relation) throw new Error(t('procurement.orders_list.message_d633a533ca31', { value1: String(supplierName), value2: String(matName) }));
      const material = materials.value.find((row) => String(row.id) === materialResolution.id);
      const taxRate = materialTaxRate(material?.taxRate) ?? materialTaxRate(item.taxRate);
      return {
        ...newPurchaseItem(),
        supplierMaterialId: relation.id,
        materialTypeId: materialResolution.id,
        materialName: matName,
        quantity: Number(item.quantity || 0),
        unit: canonicalUnitCodeKeepingCount(item.quantityUnit || item.unit || 'kg'),
        quantityUnit: canonicalUnitCodeKeepingCount(item.quantityUnit || item.unit || 'kg'),
        unitPrice: purchaseUntaxedUnitPrice(item.taxIncludedUnitPrice ?? item.unitPrice, taxRate),
        taxIncludedUnitPrice: item.taxIncludedUnitPrice == null && item.unitPrice == null
          ? null : Number(item.taxIncludedUnitPrice ?? item.unitPrice),
        priceUnit: canonicalUnitCodeKeepingCount(item.priceUnit || item.unit || 'kg'),
        priceSource: item.taxIncludedUnitPrice == null && item.unitPrice == null ? 'MISSING' : 'MANUAL',
        taxRate,
      };
      });
    } catch (error) {
      ElMessage.warning(error instanceof Error ? error.message : t('procurement.orders_list.message_2f07481ebc2a'));
      return;
    }
  }

  dialogVisible.value = true;
}
</script>

<template>
  <CanvasAwareWrapper module-code="purchase_order">
  <div class="page-wrapper">
    <!-- U-NAV-1 业务流程图导航 (Sprint 2 Track G) -->
    <WorkflowBar
      :nodes="workflowStats?.nodes ?? []"
      :loading="workflowLoading"
      :title="t('procurement.orders_list.title_a46a618608d9')"
      :ai-trigger-enabled="true"
      @node-click="handleWorkflowNodeClick"
      @ai-trigger="aiEntryVisible = true"
    />
    <ConceptDisambiguationAlert
      :here-name="t('procurement.orders_list.here_name_f000dd828332')"
      :here="t('procurement.orders_list.here_85e23e977064')"
      :other-name="t('procurement.orders_list.other_name_317f330575a2')"
      :other="t('procurement.orders_list.other_984991874bac')"
      other-path="/sales/orders"
    />
    <UCard class="page-card" :ui="{ header: 'px-5 py-4', body: 'flex flex-1 flex-col p-5' }">
      <template #header>
        <div class="card-header">
          <div class="header-left">
            <span class="page-title">{{ t('procurement.orders_list.managementTitle', { order: label('purchaseOrder') }) }}</span>
            <span class="data-count">{{ t('procurement.orders_list.text_76e547a8fa54') }} {{ pagination.total }} {{ t('procurement.orders_list.text_6016bf63b0ff') }}</span>
          </div>
          <div class="header-right">
            <UButton color="neutral" variant="outline" @click="router.push({ name: 'PurchaseReturns' })">
              {{ t('common.create_return.text_efbdd19252f4') }}
            </UButton>
            <UButton v-if="canWrite" color="success" icon="i-lucide-message-circle" @click="aiEntryVisible = true">
              {{ t('procurement.orders_list.action_43f57b81b263') }}
            </UButton>
            <UButton v-if="canWrite" color="primary" icon="i-lucide-plus" @click="openCreateDialog">
              {{ t('procurement.orders_list.createOrder', { order: label('purchaseOrder') }) }}
            </UButton>
          </div>
        </div>
      </template>

      <div class="search-bar">
        <CompatInput
          v-model="searchKeyword"
          :placeholder="t('procurement.orders_list.placeholder_15a4b9dd53fc')"
          clearable
          style="width: 220px"
          @keyup.enter="handleSearch"
          @clear="handleSearch"
        />
        <CompatDatePicker
          v-model="dateRange"
          type="daterange"
          :range-separator="t('procurement.orders_list.range_separator_65edbf9f1c67')"
          :start-placeholder="t('procurement.orders_list.start_placeholder_3865d3e91785')"
          :end-placeholder="t('procurement.orders_list.end_placeholder_227208c5328e')"
          value-format="YYYY-MM-DD"
          class="date-filter"
          @change="handleSearch"
        />
        <CompatSelect v-model="statusFilter" :placeholder="t('procurement.orders_list.placeholder_df92cab4c6f3')" clearable style="width: 160px" @change="handleStatusChange">
          <CompatOption
            v-for="s in ALL_PURCHASE_ORDER_STATUSES"
            :key="s"
            :label="PURCHASE_ORDER_STATUS_LABELS[s].text"
            :value="s"
          />
        </CompatSelect>
        <UButton color="primary" @click="handleSearch">{{ t('procurement.orders_list.action_44ce7ae909bb') }}</UButton>
        <UButton color="neutral" variant="outline" icon="i-lucide-refresh-cw" @click="handleRefresh">{{ t('procurement.orders_list.action_cb5d682bac3d') }}</UButton>
        <ListColumnSelector
          v-model="procurementVisibleColumns"
          :columns="procurementColumnOptions"
          :max="4"
          :fixed-summary="t('procurement.orders_list.fixed_summary_34860ff1a960')"
          @reset="resetProcurementColumns"
        />
        <!-- U-VIEW-1 view-mode switcher (Sprint 4 Wave 2 Chat L) -->
        <div style="margin-left: auto">
          <ViewModeSwitcher v-model="viewMode" />
        </div>
      </div>

      <GridView
        v-if="viewMode === 'grid'"
        :rows="tableData"
        title-field="orderNumber"
        subtitle-field="supplierName"
        status-field="status"
        row-key="id"
      />
      <KanbanView
        v-else-if="viewMode === 'kanban'"
        :rows="kanbanRows"
        status-field="__statusTierKey"
        title-field="orderNumber"
        subtitle-field="supplierName"
        :columns="kanbanStatusColumns"
        row-key="id"
      />
      <TimelinePlaceholder v-else-if="viewMode === 'timeline'" />
      <CalendarPlaceholder v-else-if="viewMode === 'calendar'" />
      <UTable
        v-else
        v-model:sorting="purchaseTableSorting"
        v-model:column-filters="purchaseTableFilters"
        :data="tableData"
        :columns="purchaseTableColumns"
        :column-pinning="purchaseTablePinning"
        :sorting-options="{ enableMultiSort: false }"
        :loading="loading"
        :inert="loading"
        :aria-busy="loading"
        :empty="t('procurement.orders_list.empty_text_497c85690c4c')"
        class="purchase-table business-list-table"
        :ui="{ base: 'table-fixed w-full', th: 'px-3 py-2', td: 'px-3 py-2', tr: 'even:bg-elevated/50' }"
      >
        <template v-for="key in purchaseSortColumns" :key="key" #[`${key}-header`]="{ column }">
          <UButton
            color="neutral"
            variant="ghost"
            size="xs"
            :trailing-icon="purchaseSortIcon(column.getIsSorted())"
            @click="column.toggleSorting()"
          >{{ column.columnDef.header }}</UButton>
        </template>
        <template v-for="(filters, key) in purchaseColumnFilters" :key="key" #[`${key}-header`]="{ column }">
          <UDropdownMenu :items="[
            { label: t('procurement.orders_list.action_cb5d682bac3d'), onSelect: () => column.setFilterValue(undefined) },
            ...filters.map(filter => ({
              label: filter.text,
              icon: column.getFilterValue() === filter.value ? 'i-lucide-check' : undefined,
              onSelect: () => column.setFilterValue(filter.value),
            })),
          ]">
            <UButton :color="column.getIsFiltered() ? 'primary' : 'neutral'" variant="ghost" size="xs" trailing-icon="i-lucide-filter">
              {{ column.columnDef.header }}
            </UButton>
          </UDropdownMenu>
        </template>
        <template #supplierName-cell="{ row: { original: row } }">
          <span class="block supplier-name" :title="row.supplierName || row.supplier?.name || row.supplierId || '-'">
            {{ row.supplierName || row.supplier?.name || row.supplierId || '-' }}
          </span>
        </template>
        <template #purchaseType-cell="{ row: { original: row } }">
            <CompatTag size="small" :type="row.purchaseType === 'URGENT' ? 'danger' : ''">
              {{ row.purchaseType === 'DIRECT' ? t('procurement.orders_list.text_3f995fd2410c') : row.purchaseType === 'URGENT' ? t('procurement.orders_list.text_0efa477b24b1') : t('procurement.orders_list.text_a1108b489091') }}
            </CompatTag>
        </template>
        <template #totalAmount-cell="{ row: { original: row } }">
            <span v-if="row.totalAmount != null">{{ formatAmount(row.totalAmount) }}</span>
            <span v-else class="price-masked">—</span>
        </template>
        <template #status-cell="{ row: { original: row } }">
            <CompatTag :type="(getPurchaseOrderStatusTier(row.status)?.tagType) || 'info'" size="small">
              {{ getPurchaseOrderStatusTier(row.status)?.tierLabel || enumLabel(row.status) }}
            </CompatTag>
        </template>
        <!--
          Sprint 6 W3-A — 行内 3-chip 链接计数 (文件 / 图片 / 合同).
          数据源: POST /attachments/batch-3chip-counts (batch, 避免 N+1).
          EntityType=PURCHASE_ORDER 由 useLinkChipCounts composable 锁定.
        -->
        <template #attachments-header>
            <span style="display: inline-flex; align-items: center; gap: 4px;">
              {{ t('procurement.orders_list.text_c7225dbf105e') }}
              <CompatTooltip placement="top">
                <template #content>
                  <div style="line-height: 1.6;">
                    <div><b>{{ t('procurement.orders_list.text_39932f24fe11') }}</b>{{ t('procurement.orders_list.text_65fa9a98700e') }}</div>
                    <div><b>{{ t('procurement.orders_list.text_d24c10d37db0') }}</b>{{ t('procurement.orders_list.text_2a8890cfe701') }}</div>
                    <div><b>{{ t('procurement.orders_list.text_06c891807ee3') }}</b>{{ t('procurement.orders_list.text_4e73d1ccee22') }}</div>
                    <div style="margin-top: 4px; color: var(--text-color-secondary);">{{ t('procurement.orders_list.text_937588fcf8ac') }}</div>
                  </div>
                </template>
                <UIcon name="i-lucide-circle-help" class="size-3 cursor-help text-muted" />
              </CompatTooltip>
            </span>
        </template>
        <template #attachments-cell="{ row: { original: row } }">
            <LinkChipCell :counts="linkCountsFor(row.id)" />
        </template>
        <template #actions-cell="{ row: { original: row } }">
            <div class="business-action-row">
              <UButton color="primary" variant="link" size="sm" @click="goDetail(row.id)">{{ t('procurement.orders_list.action_979a332955c8') }}</UButton>
              <!-- P0 (六扇门 May 7 transcript): 下载 PDF 供货单 (含 Code128 + QR 条码) -->
              <!-- M-3 (2026-08-20): DRAFT 还没提交/审批, 不能先把对外供货单发出去 -->
              <UButton v-if="canDownloadSupplyOrder(row.status)" color="info" variant="link" size="sm" icon="i-lucide-download"
                :loading="pdfDownloadingIds.has(String(row.id))"
                @click="handleDownloadPdf(row)">{{ t('procurement.orders_list.action_2e38b5feb804') }}</UButton>
              <UButton v-if="canSubmitPurchaseOrder(row.status, canWrite)" color="warning" variant="link" size="sm" @click="handleAction(row.id, 'submit')">{{ t('procurement.orders_list.action_08a85f4ab4ba') }}</UButton>
              <RowActionMenu
                :actions="moreRowActionsFor(row)"
                :button-label="t('procurement.orders_list.button_label_38844b135cf7')"
                @action-click="(id: string) => handleRowActionClick(id, row)"
                @ai-trigger="() => openAiForRow(row)"
              />
            </div>
        </template>
        <template #loading>{{ t('common.status.loading') }}</template>
      </UTable>

      <TableFooter
        price-gate="purchase"
        :stats="loading || footerLoading ? [] : footerSummary?.stats ?? []"
        :loading="loading || footerLoading"
        :show-export="false"
        @ai-analyze="() => ElMessage.info({ message: t('procurement.orders_list.message_6993764e4d25', { value1: String(formatSummaryForAI(footerSummary, { filter: { status: statusFilter } })) }), duration: 8000, showClose: true })"
      />

      <div class="pagination-wrapper">
        <CompatPagination v-model:current-page="pagination.page" v-model:page-size="pagination.size"
          :page-sizes="[10, 20, 50]" :total="pagination.total"
          layout="total, sizes, prev, pager, next, jumper"
          @current-change="handlePageChange" @size-change="handleSizeChange" />
      </div>
    </UCard>

    <!-- May 7 2026 用户反馈: "新建采购订单需要把页面放大,要不然很多明细的话是很小的".
         改全屏 dialog (full-screen modal),明细行有充足空间. -->
    <CompatDialog :model-value="dialogVisible" :title="isEditing ? t('procurement.orders_list.editDraft', { order: label('purchaseOrder') }) : t('procurement.orders_list.createOrder', { order: label('purchaseOrder') })" fullscreen destroy-on-close @update:model-value="(open: boolean) => { if (!open) closeOrderEditor() }">
      <CompatForm :model="form" label-width="100px">
        <CompatFormItem :label="label('supplier')" required>
          <CompatSelect
            v-model="form.supplierId"
            :placeholder="t('procurement.orders_list.placeholder_bb51358fc7b9')"
            filterable
            :filter-method="handleSupplierFilter"
            :disabled="supplierLocked"
            :loading="dropdownsRefreshing"
            :loading-text="t('procurement.orders_list.loading_text_a46aa2a58722')"
            data-testid="purchase-supplier-select"
            style="width: 100%"
            @change="onSupplierChange"
            @visible-change="handleSupplierVisibleChange"
          >
            <!-- 简称优先: 全称太长时下拉认不出来, 这是客户提简称的原始诉求 -->
            <!-- R-4 (2026-08-20): 自定义 filter-method 接拼音/首字母搜索 (见 handleSupplierFilter),
                 v-for 改成喂 filteredSuppliers 而不是原始 suppliers —— filter-method 场景下
                 el-select 内建的字面正则过滤会被整个关掉, 过滤结果必须由调用方自己维护. -->
            <CompatOption
              v-for="s in filteredSuppliers"
              :key="s.id"
              :label="s.shortName ? `${s.shortName}（${s.name}）` : s.name"
              :value="s.id"
            />
          </CompatSelect>
          <UpstreamMissingHint
            v-if="suppliers.length === 0"
            :description="t('procurement.orders_list.description_43e4597fea53')"
            target-module="procurement"
            require-write
            :action-text="t('procurement.orders_list.action_text_36887b2ce017')"
            :contact-text="t('procurement.orders_list.contact_text_313a73bd5a48')"
            @action="goCreate('/procurement/suppliers')"
          />
          <!-- D-S411R-01: 缺料自动生成的草稿没有供应商; 告诉采购员这里能补、补了明细不会丢。 -->
          <CompatAlert
            v-if="backfillingDraftSupplier && !form.supplierId"
            data-testid="purchase-draft-supplier-backfill-hint"
            type="info"
            :closable="false"
            show-icon
            :title="t('procurement.orders_list.message_c284e79cca4b', { value1: String(draftLineSummary) })"
            style="margin-top: 8px"
          />
          <CompatAlert
            v-if="backfillingDraftSupplier && form.supplierId && unmatchedDraftMaterials.length > 0"
            data-testid="purchase-draft-supplier-unmatched"
            type="warning"
            :closable="false"
            show-icon
            :title="t('procurement.orders_list.message_73a87557fa63', { value1: String(unmatchedDraftMaterials.join('、')) })"
            style="margin-top: 8px"
          />
        </CompatFormItem>
        <CompatFormItem :label="t('procurement.orders_list.label_de15b8bf38f4')">
          <CompatRadioGroup v-model="form.purchaseType">
            <CompatRadio value="DIRECT">{{ t('procurement.orders_list.text_ba6852c021fe') }}</CompatRadio>
            <CompatRadio value="HQ_UNIFIED">{{ t('procurement.orders_list.text_8b53dd35dea5') }}</CompatRadio>
            <CompatRadio value="URGENT">{{ t('procurement.orders_list.text_3560617612dd') }}</CompatRadio>
          </CompatRadioGroup>
        </CompatFormItem>
        <CompatFormItem :label="t('procurement.orders_list.label_bb3f0d3c2355')">
          <CompatSelect v-model="form.relatedSalesOrderId" :placeholder="t('procurement.orders_list.placeholder_b59956f513d9')" filterable clearable :loading="dropdownsRefreshing" :loading-text="t('procurement.orders_list.loading_text_21d422ae1c1e')" style="width: 100%">
            <CompatOption
              v-for="so in salesOrders"
              :key="so.id"
              :label="`${so.orderNumber} - ${so.customerName || so.customer?.name || ''}`"
              :value="so.id"
            />
          </CompatSelect>
        </CompatFormItem>
        <CompatFormItem :label="t('procurement.orders_list.label_d57fee96cba3')">
          <UInput v-model="form.expectedDeliveryDate" type="date" min="0001-01-01" max="9999-12-31" />
        </CompatFormItem>
        <CompatFormItem :label="t('procurement.orders_list.label_a9d0edf1196c')">
          <CompatInput
            v-model="form.contractNumber"
            :placeholder="t('procurement.orders_list.placeholder_be41dc7930b7')"
            :maxlength="100"
            clearable
            style="width: 100%"
          />
        </CompatFormItem>
        <CompatFormItem :label="t('procurement.orders_list.label_f9566f7ae4b4')">
          <CompatSelect v-model="form.settlementType" :placeholder="t('procurement.orders_list.placeholder_93d2a458006c')" clearable style="width: 100%">
            <CompatOption :label="t('procurement.orders_list.label_7d408814c09e')" value="PREPAID" />
            <CompatOption :label="t('procurement.orders_list.label_00ec98b6f366')" value="CREDIT_FIRST" />
            <CompatOption :label="t('procurement.orders_list.label_f2bd678ab386')" value="NO_INVOICE" />
            <CompatOption :label="t('procurement.orders_list.label_a9c723716612')" value="MONTHLY" />
            <CompatOption :label="t('procurement.orders_list.label_09b3b6651f3c')" value="CREDIT_PERIOD" />
            <CompatOption :label="t('procurement.orders_list.label_53bb7e4df73d')" value="IMMEDIATE" />
          </CompatSelect>
        </CompatFormItem>
        <CompatFormItem :label="t('procurement.orders_list.label_fed85d90aa29')">
          <CompatInputNumber
            v-model="form.invoiceReminderDays"
            :min="0"
            :max="365"
            :placeholder="t('procurement.orders_list.placeholder_e607e34b7faa')"
            style="width: 200px"
          />
          <span style="margin-left: 8px; color: #909399; font-size: 13px">{{ t('procurement.orders_list.text_34d5797b088b') }}</span>
        </CompatFormItem>
        <CompatFormItem :label="t('procurement.orders_list.label_daede9881787')">
          <CompatInput v-model="form.remark" type="textarea" :rows="2" />
        </CompatFormItem>
        <CanvasDynamicFields v-model="form.customFields" module-code="purchase_order" />
        <template v-if="!isEditing">
          <USeparator>{{ t('procurement.orders_list.text_c7225dbf105e') }}</USeparator>
          <CompatAlert
            v-if="createdOrderId"
            type="warning"
            :closable="false"
            show-icon
            :title="t('procurement.orders_list.title_3bcf0ec2fad4')"
            style="margin-bottom: 10px"
          />
          <AttachmentDropZone
            ref="createAttachmentRef"
            entity-type="PURCHASE_ORDER"
            :entity-id="createdOrderId"
            :factory-id="factoryId"
            business-tag="PURCHASE_DOC"
            :auto-upload="false"
            @queue-change="attachmentQueue = $event"
          />
        </template>
        <USeparator>{{ t('procurement.orders_list.itemDetails', { item: label('rawMaterial') }) }}</USeparator>
        <CompatAlert
          v-if="form.supplierId && supplierMaterialRelations.length === 0"
          type="warning"
          :closable="false"
          show-icon
          :title="t('procurement.orders_list.title_0d601a5591ff')"
          style="margin-bottom: 12px"
        />
        <div class="item-detail-scroll">
        <div class="item-row item-header">
          <!-- May 7 2026 用户反馈: 数量/单价/箱数 input-number 控件 -/+ 占两端,
               value 字段被挤压看不到数字. fullscreen dialog 1200px+ 有充足空间,
               把所有列加宽确保 3 位以上数字 + 小数点 + -/+ 控件都能完整显示.
               Aug 20 2026 反馈: 未税单价/税率两列把派生数字堆在控件下方, 撑成三行,
               右侧大片空白闲置 —— 拆成独立列, 行高压回一行 (M-2).
               Aug 20 2026 反馈2: 采购数量(5位数+precision=3)/未税单价(6位数+precision=2)
               仍会被两端 -/+ 控件遮挡 —— 改用 controls-position="right" 把控件收到右侧
               单侧, 并按实测(真实 el-input-number DOM, controls-position=right 时
               padding 开销固定 57px)再加宽: 采购数量 120→140px, 未税单价输入框
               112→130px(price-input-cell 容器同步 140→158px, 含 tooltip 图标).
               ⚠️ 表头 span 宽度与输入框/容器宽度是两处, 改宽度必须同步改, 只改一处会错位.
               Sep 1 2026 反馈 (缺陷 20): 12 列共 1498px + 11 个 8px 间隔, 1080p 下右侧
               列被挤出可视区, 必须横向滚动才看得到合同号和删除 —— 而滚出去的那几列里
               有 * 必填的税点. 修法: 把【系统算出来的只读列】(折合入库量/未税金额/
               税额/含税金额, 合计 410px) 从主行移到本行下方的次要行, 主行只留可编辑列
               8 列 1088px, 首屏放得下.
               ⚠️ 只读列没有消失, 4 个读数一个不少 —— 只是换了位置, 见 .item-derived. -->
          <span style="width: 210px"><span class="req-star">*</span>{{ t('procurement.orders_list.text_e2151456d1f6') }}</span>
          <span style="width: 170px"><span class="req-star">*</span>{{ t('procurement.orders_list.text_2014e78d64d0') }}</span>
          <span style="width: 140px"><span class="req-star">*</span>{{ t('procurement.orders_list.text_0388491a3039') }}</span>
          <span style="width: 90px">{{ t('procurement.orders_list.text_7023dd8f558a') }}</span>
          <span style="width: 158px">{{ t('procurement.orders_list.text_b1c9b1474367') }}</span>
          <span style="width: 110px"><span class="req-star">*</span>{{ t('procurement.orders_list.text_ff337a8d557c') }}</span>
          <span style="width: 150px">{{ t('procurement.orders_list.text_a9d0edf1196c') }}</span>
          <span style="width: 60px">{{ t('procurement.orders_list.text_ed31fbb483ee') }}</span>
        </div>
        <div v-for="(item, idx) in form.items" :key="idx" class="item-block">
        <div class="item-row">
          <!-- 缺陷 13 第二处: 拼音/首字母搜索 (与本页供应商下拉口径一致)。
               filter-method 关掉内建过滤 ⇒ v-for 走 filteredMaterialRelations。 -->
          <CompatSelect
            v-model="item.supplierMaterialId"
            :placeholder="t('procurement.orders_list.placeholder_32754003b885')"
            filterable
            :filter-method="handleMaterialRelationFilter"
            :loading="dropdownsRefreshing"
            :disabled="!form.supplierId"
            popper-class="material-relation-select-popper"
            class="item-select"
            style="width: 210px"
            @change="onSupplierMaterialChange(item)"
            @visible-change="handleMaterialRelationVisibleChange"
          >
            <CompatOption
              v-for="relation in filteredMaterialRelations"
              :key="relation.id"
              :label="`${relation.materialName}${relation.supplierMaterialCode ? ` · ${relation.supplierMaterialCode}` : ''}`"
              :value="relation.id"
            />
            <!-- ⚠️ #loading 必须单独给: el-select 内部是「loading || 无选项 → 渲染 #empty」,
                 不给的话加载中也会显示空态文案, 用户会截图「它说这家供应商没有原料」——
                 而那家其实有一堆(见 ProcessDataTable.vue:3502 同形教训)。 -->
            <template #loading>
              <div class="material-relation-empty">{{ t('procurement.orders_list.text_853f228a1cdc') }}</div>
            </template>
            <!-- 缺陷: 空态原来只能挂 no-data-text 字符串 ⇒ (a) 塞不下动作,
                 (b) 210px 宽的下拉里被截断。改用 #empty 插槽自己控制 markup:
                 换行 + 加宽 popper(见 <style> 里 .material-relation-select-popper)。
                 ⛔ 不靠删字解决截断 —— 那是拿信息去迁就宽度。 -->
            <template #empty>
              <div class="material-relation-empty">
                <p class="material-relation-empty__text">{{ materialRelationEmpty.text }}</p>
                <p
                  v-if="materialRelationEmpty.suggestSearchTips"
                  class="material-relation-empty__hint"
                >
                  {{ t('procurement.orders_list.text_a5e2889f974c') }}
                </p>
                <!-- ⛔ 不用 router.push: 本下拉在 fullscreen + destroy-on-close 的弹窗里,
                     跳走会把填了一半的采购单不可恢复地丢掉。
                     新标签页打开 + 回焦刷新, 形状照 SeasoningBindingDialog.vue:232-239。 -->
                <UButton
                  v-if="materialRelationEmpty.showConfigureAction"
                  color="primary"
                  variant="link"
                  class="material-relation-empty__action"
                  @click="goConfigureSupplierMaterials"
                >
                  {{ t('procurement.orders_list.action_b186da676207') }}
                </UButton>
              </div>
            </template>
          </CompatSelect>
          <CompatSelect
            v-model="item.purchasePackagingSpecId"
            :placeholder="specsForItem(item).length > 0 ? t('procurement.orders_list.placeholder_5828fdf4112f') : t('procurement.orders_list.placeholder_b95ca25b9550')"
            :disabled="!item.supplierMaterialId || specsForItem(item).length === 0"
            class="item-select"
            style="width: 170px"
            @change="onPurchaseSpecChange(item)"
          >
            <CompatOption
              v-for="spec in specsForItem(item)"
              :key="spec.id"
              :label="`${spec.name} · 1${localizedUnit(spec.purchasePackageUnit)}=${spec.factor}${localizedUnit(spec.inventoryBaseUnit)}`"
              :value="spec.id"
            />
          </CompatSelect>
          <OrderQuantityField v-model="item.quantity" style="width: 140px" />
          <CompatInput :model-value="localizedUnit(item.unit) || '-'" disabled style="width: 90px" />
          <div class="price-input-cell" style="width: 158px">
            <CompatInputNumber
              v-model="item.taxIncludedUnitPrice"
              :min="0"
              :precision="2"
              :placeholder="t('procurement.orders_list.placeholder_ad1564f69aee')"
              controls-position="right"
              style="width: 130px"
              @update:model-value="onTaxIncludedPriceEdited(item)"
            />
            <CompatTooltip placement="top">
              <template #content>
                {{ priceSourceLabel(item.priceSource) }} {{ t('procurement.orders_list.text_e5cf618beb9a') }}
                {{ item.unitPrice == null ? '-' : item.unitPrice }} {{ t('procurement.orders_list.text_b8adbb848752') }}{{ localizedUnit(item.priceUnit) || '-' }}
              </template>
              <span :class="['price-source-icon', { 'price-source-icon--missing': item.priceSource === 'MISSING' }]"><UIcon name="i-lucide-circle-help" /></span>
            </CompatTooltip>
          </div>
          <div class="tax-select-cell" style="width: 110px">
            <CompatTooltip :disabled="!validateTaxRate(item.taxRate)" :content="validateTaxRate(item.taxRate) || ''" placement="top">
              <UInput
                :model-value="item.taxRate"
                :placeholder="t('procurement.orders_list.placeholder_dda4ec5efe8b')"
                inputmode="decimal"
                class="w-full"
                :aria-invalid="Boolean(validateTaxRate(item.taxRate))"
                @change="onTaxRateInput(item, $event)"
              />
            </CompatTooltip>
            <small>{{ t('validation.order.purchaseTaxRange') }}</small>
          </div>
          <UInput
            v-model="item.contractNumber"
            maxlength="64"
            :placeholder="t('procurement.orders_list.placeholder_be1af7555d1c')"
            style="width: 150px"
          />
          <UButton color="error" variant="link" @click="removeItem(idx)" :disabled="form.items.length <= 1" style="width: 60px">{{ t('procurement.orders_list.action_2f9daa828907') }}</UButton>
        </div>
        <!-- 系统算出来的只读读数 —— 从主行移下来 (缺陷 20)。四个读数一个不少,
             各自带标签, 所以不需要跟表头对齐, 也就不再占主行的横向预算。 -->
        <div class="item-derived">
          <span class="derived-cell"><em>{{ t('procurement.orders_list.text_7bdc1283688b') }}</em>{{ inventoryQuantityPreview(item) }}</span>
          <span class="derived-cell">
            <em>{{ t('procurement.orders_list.text_f58a43633141') }}</em>
            <template v-if="itemAmountPreview(item).amount != null">{{ itemAmountPreview(item).amount?.toFixed(2) }}</template>
            <span v-else class="amount-cell--pending">{{ itemAmountPreview(item).message }}</span>
          </span>
          <span class="derived-cell"><em>{{ t('procurement.orders_list.text_6b7628bb89b8') }}</em>{{ itemTaxPreview(item) ? itemTaxPreview(item)?.tax.toFixed(2) : '-' }}</span>
          <span class="derived-cell"><em>{{ t('procurement.orders_list.text_bd4bee32ac89') }}</em>{{ itemTaxPreview(item) ? itemTaxPreview(item)?.taxed.toFixed(2) : '-' }}</span>
        </div>
        </div>
        <div v-if="formMoneyTotal" class="item-money-total" data-testid="po-form-money-total">
          <span>{{ t('procurement.orders_list.text_17e1c38a68f6') }} <strong data-testid="po-form-untaxed">{{ formMoneyTotal.untaxed.toFixed(2) }}</strong></span>
          <span>{{ t('procurement.orders_list.text_265a5a504b1a') }} <strong data-testid="po-form-tax">{{ formMoneyTotal.tax.toFixed(2) }}</strong></span>
          <span>{{ t('procurement.orders_list.text_44e2738ea40f') }} <strong data-testid="po-form-tax-included">{{ formMoneyTotal.taxed.toFixed(2) }}</strong></span>
        </div>
        <UButton color="neutral" variant="outline" style="width: 100%; margin-top: 8px" @click="addItem">{{ t('procurement.orders_list.action_a27f5e856e12') }}</UButton>
        </div>
      </CompatForm>
      <template #footer>
        <UButton color="neutral" variant="outline" @click="closeOrderEditor">{{ t('procurement.orders_list.action_2cd0f3be8738') }}</UButton>
        <UButton :data-testid="isEditing ? 'purchase-link-sales-submit' : 'purchase-create-submit'" color="primary" :loading="submitting" :disabled="confirmingTaxRate" @click="handleCreate">
          {{ createdOrderId ? (attachmentQueue.failed ? t('procurement.orders_list.text_5cf264614b94') : t('procurement.orders_list.text_c0b3fbff51cc')) : (isEditing ? t('procurement.orders_list.text_991bb7cfe5a8') : t('procurement.orders_list.text_cde2cd071d25')) }}
        </UButton>
      </template>
    </CompatDialog>

    <!-- AI 对话录入 -->
    <AiEntryDrawer
      v-model="aiEntryVisible"
      :config="PURCHASE_ORDER_CONFIG"
      :initial-input="aiEntryInitialInput"
      :confirm-guard="guardPurchaseAiQuote"
      @fill-form="handleAiFill"
    />

    <!-- PR #872 (#860 follow-up) — 转发分享链接 dialog (replaces (开发中) chip). -->
    <ForwardShareDialog
      v-model:visible="forwardDialogVisible"
      :factory-id="factoryId"
      entity-type="PurchaseOrder"
      :entity-type-label="t('procurement.orders_list.entity_type_label_d38021f36b77')"
      :entity-id="forwardEntityId"
      :entity-label="forwardEntityLabel"
    />

    <!-- PR #866 (#860 follow-up) — 退货 dialog. Wires existing ReturnOrderController. -->
    <CreateReturnOrderDialog
      v-if="returnDialogRow"
      v-model="returnDialogVisible"
      :factory-id="returnDialogFactoryId"
      return-type="PURCHASE_RETURN"
      :source-order-id="String(returnDialogRow.id)"
      :source-order-number="String(returnDialogRow.orderNumber || returnDialogRow.id)"
      :counterparty-id="String(returnDialogRow.supplierId || '')"
      :counterparty-name="String(returnDialogRow.supplierName || (returnDialogRow.supplier as TableRow)?.name || returnDialogRow.supplierId || '-')"
      :items="returnDialogItems"
      @success="handleReturnSuccess"
    />
  </div>
  </CanvasAwareWrapper>
</template>

<!-- ⚠️ 这一块**不能** scoped: el-select 的下拉面板被 teleport 到 body,
     scoped 的属性选择器够不到它, 样式会静默不生效(截断照旧)。
     所以单开一个非 scoped 块, 并用 .material-relation-select-popper 这个
     专属 popper-class 把作用域限死在这一个下拉上, ⛔ 不影响别处的 el-select。 -->
<style lang="scss">
.material-relation-select-popper {
  /* 缺陷: 210px 的下拉装不下空态文案, 一行被截断。
     ⛔ 修法不是删字(那是拿信息迁就宽度), 是让面板在空态时能变宽。 */
  min-width: 300px !important;
  max-width: 360px;
}

.material-relation-empty {
  padding: 10px 12px;
  color: #909399;
  font-size: 12px;
  line-height: 1.6;
  /* 关键: 允许换行。el-select 空态默认 nowrap, 这正是截断的直接原因。 */
  white-space: normal;
  word-break: break-word;
  text-align: left;
}

.material-relation-empty__text {
  margin: 0;
  color: #606266;
}

.material-relation-empty__hint {
  margin: 4px 0 0;
}

.material-relation-empty__action {
  margin-top: 6px;
  padding: 0;
  height: auto;
  font-size: 12px;
}
</style>

<style lang="scss" scoped>
.purchase-table { width: 100%; min-width: 0; overflow-x: auto; }
.supplier-name {
  white-space: normal;
  overflow-wrap: anywhere;
}
/* Scope through the native wrapper. UTable renders its own scroll container. */
.page-wrapper :deep(.purchase-table th),
.item-header {
  font-size: var(--cs-font-small);
  font-weight: 500;
  color: var(--cs-muted);
  white-space: normal;
  overflow-wrap: anywhere;
}
.page-wrapper :deep(.purchase-table th button) {
  font-size: inherit;
  font-weight: inherit;
  white-space: inherit;
}
.page-wrapper :deep(.purchase-table th button:not(:hover):not(.text-primary)) { color: inherit; }
.page-wrapper :deep(.purchase-table td[data-pinned="right"]) {
  background-color: var(--cs-surface);
  box-shadow: -1px 0 var(--ui-border);
}
.page-wrapper :deep(.purchase-table th),
.page-wrapper :deep(.purchase-table tr:nth-child(even) > [data-pinned="right"]) {
  background-color: var(--cs-surface-subtle);
}
.purchase-table :deep(.business-action-row) { flex-wrap: nowrap; }
.page-wrapper { height: 100%; width: 100%; min-width: 0; display: flex; flex-direction: column; }
.page-card { flex: 1; min-width: 0; display: flex; flex-direction: column; }
.card-header { display: flex; justify-content: space-between; align-items: center;
  .header-right { display: flex; gap: 8px; }
  .header-left { display: flex; align-items: baseline; gap: 12px;
    .page-title { font-size: 16px; font-weight: 600; color: #303133; }
    .data-count { font-size: 13px; color: #909399; }
  }
}
.search-bar { display: flex; align-items: center; gap: 12px; margin-bottom: 16px; flex-wrap: wrap; }
.date-filter { width: 332px; }
.pagination-wrapper { display: flex; justify-content: flex-end; padding-top: 16px; border-top: 1px solid #ebeef5; margin-top: 16px; }
.item-detail-scroll { overflow-x: auto; padding-bottom: 4px; }
/* 一行明细 = 可编辑主行 + 只读派生行 (缺陷 20)。整块加左侧色条与底部分隔,
   免得两行看起来像两条明细。 */
.item-header, .item-block {
  border-left: 2px solid transparent;
  padding-left: 8px;
}
.item-block {
  width: max-content; min-width: 100%;
  border-left-color: #ebeef5; margin-bottom: 10px;
}
.item-block:hover { border-left-color: var(--ui-primary); }
.item-row { display: flex; gap: 8px; align-items: center; margin-bottom: 8px; width: max-content; min-width: 100%; }
.item-select :deep(button[data-slot="base"]) { width: 100%; min-width: 0; }
/* 只读派生读数: 折合入库量 / 未税金额 / 税额 / 含税金额。
   ⚠️ 它们不与表头对齐 —— 每个自带标签, 所以不吃主行的横向预算。 */
.item-derived {
  display: flex; flex-wrap: wrap; gap: 4px 18px; align-items: baseline;
  font-size: 12px; color: #606266; padding: 0 0 2px 2px;
}
.derived-cell {
  font-variant-numeric: tabular-nums; font-feature-settings: 'tnum';
  em { font-style: normal; color: #909399; margin-right: 4px; }
}
/* 表单合计: 未税合计 + 税额合计 = 含税合计 (与销售订单同口径)。 */
.item-money-total {
  display: flex; justify-content: flex-end; gap: 18px; padding: 6px 2px 0;
  font-size: 13px; color: #606266; font-variant-numeric: tabular-nums;
  strong { color: #303133; margin-left: 4px; }
}
.price-input-cell { display: flex; align-items: center; gap: 4px; }
.price-source-icon { color: #909399; font-size: 14px; cursor: help; flex-shrink: 0; }
.price-source-icon--missing { color: #e6a23c; }
.amount-cell {
  text-align: right; font-size: 13px; color: #303133; padding-right: 6px;
  font-variant-numeric: tabular-nums; font-feature-settings: 'tnum';
}
.amount-cell--pending { color: #909399; font-size: 12px; }
.inventory-preview { color: #303133; font-size: 13px; text-align: center; }
.tax-select-cell :deep(input[aria-invalid="true"]) { box-shadow: 0 0 0 1px var(--ui-error) inset; }
.item-header { margin-bottom: 4px;
  span { text-align: center; display: inline-block; }
}
.req-star { color: #f56c6c; margin-right: 2px; }
</style>
