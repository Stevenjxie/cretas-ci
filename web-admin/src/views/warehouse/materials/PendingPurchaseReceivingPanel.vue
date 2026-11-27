<script setup lang="ts">
import { useWorkspaceListRefresh } from '@/composables/useWorkspaceListRefresh';
import { useT } from '@/i18n-pilot/useT';
const { t, zh } = useT();
import { computed, onMounted, ref, watch } from 'vue';
import { useRoute } from 'vue-router';
import { ElMessage, ElMessageBox, type FormInstance, type FormRules } from 'element-plus';
import { Refresh, WarningFilled } from '@element-plus/icons-vue';
import { get, post, put } from '@/api/request';
import {
  createCustomerSuppliedReceipt,
  createCustomerMaterialArrivalReceipt,
  closePurchaseReceivingTask,
  getPendingWarehouseReceivingTasks,
  getPurchaseInboundDefaultWarehouse,
  type CustomerSuppliedReceivingTask,
  type CustomerMaterialArrivalTask,
  type PurchaseReceivingTask,
  type PurchaseReceivingTaskItem,
  type PurchaseReceivingCloseReason,
  type WarehouseReceivingTask,
} from '@/api/purchaseReceive';
import { listManufacturers, type ManufacturerRegistry } from '@/api/manufacturer';
import {
  listWarehouses,
  WAREHOUSE_TYPE_LABELS,
  type FactoryWarehouse,
} from '@/api/factoryWarehouse';
import AttachmentList from '@/components/attachment/AttachmentList.vue';
import AttachmentDropZone from '@/components/attachment/AttachmentDropZone.vue';
import { localizedUnit } from '@/utils/localizedUnit';
import { fmtQty } from '@/utils/tableFormatters';
import { expiredDays, expiredHint, expiredReasonError } from './expiredBatch';
import {
  defaultPurchaseReceiveWarehouseId,
  purchaseReceiveWarehouseOptions,
} from '@/views/procurement/receives/purchaseReceiveWarehouse';
import {
  filterReceivingTasks,
  receivingLifecycleCounts,
  receivingLifecycleLabel,
  type ReceivingLifecycleCounts,
  type ReceivingTaskFilter,
} from './warehouseInboundLifecycle';
import { useNativeDemoAdapters } from '@/demo/f006NativeBridge';
import { commerceAdapter, entityFromResponse } from '@/demo/nativeCommerceSteps';

const props = withDefaults(defineProps<{
  factoryId: string;
  canWrite: boolean;
  statusFilter?: ReceivingTaskFilter;
  showHeading?: boolean;
}>(), {
  statusFilter: 'ALL',
  showHeading: true,
});
const emit = defineEmits<{
  refreshed: [];
  countsChanged: [counts: ReceivingLifecycleCounts];
}>();
const route = useRoute();

interface ReceiveItemForm {
  purchaseOrderItemId?: number;
  materialTypeId: string;
  materialName: string;
  receivedQuantity: number;
  unit: string;
  materialPackagingSpecId?: string;
  packagingKey: string;
  inventoryBaseUnit: string;
  packageToBaseFactor: number;
  packagingOptions: PackagingOption[];
}

interface PackagingOption {
  key: string;
  id?: string;
  name: string;
  packageUnit: string;
  baseUnit: string;
  factor: number;
}

interface PurchaseReceiptDetail {
  id: string;
  receiveNumber: string;
  status: 'DRAFT' | 'PENDING_QC' | 'CONFIRMED' | 'REJECTED' | 'CANCELLED';
  purchaseOrderId: string;
  supplierId: string;
  warehouseId?: string | null;
  receiveDate: string;
  items: ReceiveItemForm[];
}

const loading = ref(false);
const tasks = ref<WarehouseReceivingTask[]>([]);
const filteredTasks = computed(() => filterReceivingTasks(tasks.value, props.statusFilter));
const taskCounts = computed(() => receivingLifecycleCounts(tasks.value));

watch(taskCounts, (counts) => emit('countsChanged', counts), { immediate: true });
const dialogVisible = ref(false);
const openingTaskId = ref('');
const submitting = ref(false);
const confirming = ref(false);
const formRef = ref<FormInstance>();
const selectedTask = ref<PurchaseReceivingTask | null>(null);
const receipt = ref<PurchaseReceiptDetail | null>(null);
const warehouseOptions = ref<FactoryWarehouse[]>([]);
const attachmentRefreshKey = ref(0);
const attachmentQueue = ref({ pending: 0, failed: 0 });
/**
 * 已上传的凭证条数。
 *
 * 🔴 2026-08-03: 「确认收货入库」按钮此前<b>没有任何 disabled 绑定</b> —— 附件数为 0 也能点,
 * 点完还要再过一次二次确认弹窗, 才由服务端返回「409 确认收货前必须上传供应商供货单或收货凭证」。
 * 校验本身没错, 错在<b>太晚</b>: 用户已经点了两次才被告知一件进门就能看出来的事。
 * 与「实际产出至少选 1 项」那处对齐 —— 按钮禁用 + title 说清为什么。
 */
const attachmentCount = ref(0);
const receiptBlockReason = computed(() => {
  if (attachmentCount.value <= 0) return t('warehouse.pendingpurchasereceivingpanel.text_86ffbadf136a');
  if (attachmentQueue.value.pending > 0) return t('warehouse.pendingpurchasereceivingpanel.text_40e6d6a3eed9');
  if (attachmentQueue.value.failed > 0) return t('warehouse.pendingpurchasereceivingpanel.text_fa043afa34ad');
  return '';
});
/**
 * M-14 (2026-08-20): 一屏做完收货 —— 尚未创建收货单草稿时, 供货凭证先落在这个「暂存区」
 * (auto-upload=false, 不带 entity-id, 文件只留在浏览器里), 点「确认收货入库」时才连续调
 * create → uploadQueued(新 receiptId) → confirm, 对用户是一次点击。
 * 「仅保存草稿」仍保留作为可选的中途退出出口 (见 createReceipt), 不强制走一屏流程。
 */
interface AttachmentDropZoneExposed {
  uploadQueued: (entityId?: string) => Promise<{ succeeded: number; failed: number }>;
  clear: () => void;
}
const stagingAttachmentRef = ref<AttachmentDropZoneExposed>();
const stagingQueue = ref({ total: 0, pending: 0, failed: 0 });
const createBlockReason = computed(() => {
  if (stagingQueue.value.total <= 0) return t('warehouse.pendingpurchasereceivingpanel.text_edbf9c03ed8a');
  return '';
});
/** M-15 (2026-08-20): 草稿作废中 loading 态, 与 confirming/submitting 分开互不干扰。 */
const cancelling = ref(false);
const customerDialogVisible = ref(false);
const selectedCustomerTask = ref<CustomerSuppliedReceivingTask | null>(null);
const customerConfirming = ref(false);
const customerAttachmentRefreshKey = ref(0);
const customerAttachmentQueue = ref({ pending: 0, failed: 0 });
const customerIdempotencyKey = ref('');
const arrivalDialogVisible = ref(false);
const selectedArrivalTask = ref<CustomerMaterialArrivalTask | null>(null);
const arrivalConfirming = ref(false);
const materialOptions = ref<Array<{ id: string; name: string; code?: string; unit?: string; measurementUnit?: string }>>([]);
const arrivalForm = ref({
  materialTypeId: '',
  materialName: '',
  warehouseId: '',
  receivedQuantity: 0,
  unit: '',
  productionDate: '',
  expireDate: '',
  externalBatchNumber: '',
  contractNumber: '',
  factoryNumber: '',
  boxCount: undefined as number | undefined,
  originPlace: '',
  notes: '',
  // P5 R35：到期日已过仍要入库的原因（记在批次上）
  expiredReason: '',
  completeNotice: true,
  idempotencyKey: '',
});
// 厂号沿用手工入库那套「选厂商登记 → 自动带产地」, 不新造自由文本口径
// (materials/list.vue#handleManufacturerChange)。allow-create 保留现场临时录入。
const manufacturerOptions = ref<ManufacturerRegistry[]>([]);

async function loadManufacturerOptions(): Promise<void> {
  if (!props.factoryId) return;
  try {
    const res = await listManufacturers(props.factoryId, true);
    if (res.success && Array.isArray(res.data)) manufacturerOptions.value = res.data;
  } catch { /* 下拉可选, 拿不到不阻断收货 */ }
}

function onFactoryNumberChange(row: { factoryNumber?: string; originPlace?: string }): void {
  const matched = manufacturerOptions.value.find((item) => item.code === row.factoryNumber);
  if (matched?.originPlace) row.originPlace = matched.originPlace;
}

/** 客供料表单同样「选厂号 → 自动带产地」, 与采购收货一致。 */
function onCustomerFactoryNumberChange(): void {
  onFactoryNumberChange(customerForm.value);
}

/** 空串转 undefined —— 免得把「没填」写成一个空字符串, 之后分不清「填过空」和「没填」。 */
function blankToUndefined(value: unknown): string | undefined {
  const text = String(value ?? '').trim();
  return text === '' ? undefined : text;
}

const closeDialogVisible = ref(false);
const selectedCloseTask = ref<PurchaseReceivingTask | null>(null);
const closingTask = ref(false);
const closeForm = ref<{
  reasonCode: PurchaseReceivingCloseReason | '';
  notes: string;
}>({
  reasonCode: '',
  notes: '',
});
const closeReasonOptions: Array<{ value: PurchaseReceivingCloseReason; label: string }> = [
  { value: 'SUPPLIER_SHORT_SHIPMENT', get label() { return t('warehouse.pendingpurchasereceivingpanel.text_0a67921f39ca'); } },
  { value: 'QUALITY_REJECTION', get label() { return t('warehouse.pendingpurchasereceivingpanel.text_99a8fd744fc7'); } },
  { value: 'PURCHASE_BALANCE_CANCELLED', get label() { return t('warehouse.pendingpurchasereceivingpanel.text_2b9281af2991'); } },
  { value: 'DEMAND_CHANGED', get label() { return t('warehouse.pendingpurchasereceivingpanel.text_64122a54091d'); } },
  { value: 'OTHER', get label() { return t('warehouse.pendingpurchasereceivingpanel.text_e1144b690ef5'); } },
];
const selectedCustomerLine = computed(() => selectedCustomerTask.value
  ? customerTaskItem(selectedCustomerTask.value)
  : null);
const customerForm = ref({
  receivedQuantity: 0,
  externalBatchNumber: '',
  // 与采购收货同一套可追溯字段 —— 客供料与采购来料没有理由只有一边能记
  // (客户台账「原辅材进出库明细」不区分来料是买的还是客户送的)。
  contractNumber: '',
  factoryNumber: '',
  boxCount: undefined as number | undefined,
  productionDate: '',
  expireDate: '',
  originPlace: '',
  notes: '',
  // P5 R35：到期日已过仍要入库的原因（记在批次上）
  expiredReason: '',
});
const form = ref({
  purchaseOrderId: '',
  supplierId: '',
  receiveDate: '',
  warehouseId: '',
  remark: '',
  items: [] as ReceiveItemForm[],
});

const rules: FormRules = {
  warehouseId: [{ required: true, get message() { return t('warehouse.pendingpurchasereceivingpanel.text_91684156f375'); }, trigger: 'change' }],
  receiveDate: [{ required: true, get message() { return t('warehouse.pendingpurchasereceivingpanel.text_082a3010e717'); }, trigger: 'change' }],
};

const exactPurchaseOrderId = computed(() => String(route.query.purchaseOrderId || '').trim());
const exactOrderNumber = computed(() => String(route.query.orderNo || route.query.orderNumber || '').trim());
const highlightedOrder = computed(() => exactOrderNumber.value || exactPurchaseOrderId.value);
const exactSalesOrderId = computed(() => String(route.query.salesOrderId || '').trim());
const exactSalesOrderNumber = computed(() => String(route.query.salesOrderNo || route.query.salesOrderNumber || '').trim());
const exactArrivalNoticeId = computed(() => String(route.query.arrivalNoticeId || '').trim());
const requestedSourceType = computed(() => {
  const sourceType = String(route.query.sourceType || '').trim().toUpperCase();
  return sourceType === 'SALES_ORDER_CUSTOMER_SUPPLIED'
    ? 'SALES_ORDER_CUSTOMER_SUPPLIED' as const
    : sourceType === 'CUSTOMER_MATERIAL_ARRIVAL'
      ? 'CUSTOMER_MATERIAL_ARRIVAL' as const
    : sourceType === 'PURCHASE'
      ? 'PURCHASE' as const
      : undefined;
});
const highlightedSource = computed(() => highlightedOrder.value
  || exactSalesOrderNumber.value || exactSalesOrderId.value || exactArrivalNoticeId.value);

function isPurchaseTask(task: WarehouseReceivingTask): task is PurchaseReceivingTask {
  return task.sourceType === 'PURCHASE';
}

function isCustomerSuppliedTask(task: WarehouseReceivingTask): task is CustomerSuppliedReceivingTask {
  return task.sourceType === 'SALES_ORDER_CUSTOMER_SUPPLIED';
}

function isCustomerMaterialArrivalTask(task: WarehouseReceivingTask): task is CustomerMaterialArrivalTask {
  return task.sourceType === 'CUSTOMER_MATERIAL_ARRIVAL';
}

function localDateText(): string {
  const now = new Date();
  const year = now.getFullYear();
  const month = String(now.getMonth() + 1).padStart(2, '0');
  const day = String(now.getDate()).padStart(2, '0');
  return `${year}-${month}-${day}`;
}

function unitGroups(
  task: WarehouseReceivingTask,
  field: 'orderedQuantity' | 'receivedQuantity' | 'activeDraftAllocatedQuantity' | 'remainingReceivableQuantity',
) {
  const groups = new Map<string, number>();
  for (const item of task.items || []) {
    const unit = localizedUnit(item.unit) || t('warehouse.pendingpurchasereceivingpanel.text_80a57e03f071');
    groups.set(unit, (groups.get(unit) || 0) + Number(item[field] || 0));
  }
  return Array.from(groups.entries())
    .map(([unit, quantity]) => `${fmtQty(quantity)}${unit}`)
    .join(' + ') || '—';
}

function shortfallForItem(item: PurchaseReceivingTaskItem): number {
  return Math.max(Number(item.orderedQuantity || 0) - Number(item.receivedQuantity || 0), 0);
}

function confirmedShortfallGroups(task: WarehouseReceivingTask): string {
  const groups = new Map<string, number>();
  for (const item of task.items || []) {
    const unit = localizedUnit(item.unit) || t('warehouse.pendingpurchasereceivingpanel.text_80a57e03f071');
    groups.set(unit, (groups.get(unit) || 0) + shortfallForItem(item));
  }
  return Array.from(groups.entries())
    .map(([unit, quantity]) => `${fmtQty(quantity)}${unit}`)
    .join(' + ') || '—';
}

function materialSummary(task: WarehouseReceivingTask): string {
  return (task.items || [])
    .map((item) => `${item.materialName} ${fmtQty(shortfallForItem(item))}${localizedUnit(item.unit)}`)
    .join('；');
}

function isOverdue(task: PurchaseReceivingTask): boolean {
  return Boolean(task.expectedDeliveryDate && task.expectedDeliveryDate < localDateText());
}

async function loadTasks() {
  if (!props.factoryId) return;
  loading.value = true;
  try {
    const response = await getPendingWarehouseReceivingTasks(props.factoryId, {
          purchaseOrderId: exactPurchaseOrderId.value || undefined,
          orderNumber: exactPurchaseOrderId.value ? undefined : exactOrderNumber.value || undefined,
          salesOrderId: exactSalesOrderId.value || undefined,
          salesOrderNo: exactSalesOrderId.value ? undefined : exactSalesOrderNumber.value || undefined,
          arrivalNoticeId: exactArrivalNoticeId.value || undefined,
          sourceType: requestedSourceType.value,
        });
    const rows = response.success && Array.isArray(response.data) ? response.data : [];
    tasks.value = rows.filter((task) => {
      if (requestedSourceType.value && task.sourceType !== requestedSourceType.value) return false;
      if (isCustomerSuppliedTask(task) && exactSalesOrderId.value && task.salesOrderId !== exactSalesOrderId.value) return false;
      if (isCustomerSuppliedTask(task) && !exactSalesOrderId.value && exactSalesOrderNumber.value
        && task.salesOrderNo !== exactSalesOrderNumber.value) return false;
      if (isCustomerMaterialArrivalTask(task) && exactArrivalNoticeId.value
        && task.sourceId !== exactArrivalNoticeId.value) return false;
      return true;
    });
  } finally {
    loading.value = false;
  }
}

function notifyTaskDataChanged(): void {
  emit('refreshed');
  window.dispatchEvent(new CustomEvent('cretas:task-badges-refresh'));
}

async function loadMaterialOptions() {
  const response = await get(`/${props.factoryId}/raw-material-types/active`, { _silent: true } as never);
  materialOptions.value = Array.isArray(response.data)
    ? response.data
    : Array.isArray((response.data as { content?: unknown[] } | undefined)?.content)
      ? (response.data as { content: typeof materialOptions.value }).content
      : [];
}

async function loadWarehouses() {
  const [warehouses, defaultWarehouse] = await Promise.all([
    listWarehouses(props.factoryId),
    getPurchaseInboundDefaultWarehouse(props.factoryId).catch((): {
      success: boolean;
      data: FactoryWarehouse | null;
    } => ({ success: false, data: null })),
  ]);
  const configuredDefault = defaultWarehouse.data || null;
  warehouseOptions.value = purchaseReceiveWarehouseOptions(warehouses.data || [], configuredDefault);
  if (!form.value.warehouseId) {
    form.value.warehouseId = defaultPurchaseReceiveWarehouseId(
      warehouseOptions.value,
      configuredDefault,
    );
  }
}

async function loadExistingReceipt(receiptId: string) {
  const response = await get<PurchaseReceiptDetail>(`/${props.factoryId}/warehouse/receiving/receipts/${receiptId}`);
  if (!response.success || !response.data) throw new Error(t('warehouse.pendingpurchasereceivingpanel.text_2a7e631ec4e2'));
  receipt.value = response.data;
}

async function openReceive(task: PurchaseReceivingTask) {
  if (openingTaskId.value) return;
  if (task.receiptConflict) {
    ElMessage.error(task.activeReceiptCount > 1
      ? t('warehouse.pendingpurchasereceivingpanel.message_6c9ec74467fe', { value1: String(task.activeReceiptCount) })
      : t('warehouse.pendingpurchasereceivingpanel.text_bcbbd3c2a22c'));
    return;
  }
  openingTaskId.value = task.purchaseOrderId;
  try {
    selectedTask.value = task;
    receipt.value = null;
    attachmentRefreshKey.value = 0;
    attachmentQueue.value = { pending: 0, failed: 0 };
    stagingQueue.value = { total: 0, pending: 0, failed: 0 };
    stagingAttachmentRef.value?.clear();
    form.value = {
      purchaseOrderId: task.purchaseOrderId,
      supplierId: task.supplierId,
      receiveDate: localDateText(),
      warehouseId: task.warehouseId || '',
      remark: '',
      items: task.items
        .filter((item) => Number(item.remainingReceivableQuantity) > 0)
        .map((item) => ({
          ...(() => {
            const orderOption: PackagingOption = {
              key: '__ORDER__',
              id: item.materialPackagingSpecId || undefined,
              name: t('warehouse.pendingpurchasereceivingpanel.text_ee395d5505ba'),
              packageUnit: item.unit,
              baseUnit: item.inventoryBaseUnit || item.unit,
              factor: Number(item.packageToBaseFactor || 1),
            };
            const masterOptions: PackagingOption[] = (item.packagingSpecs || []).map((spec) => ({
              key: spec.id,
              id: spec.id,
              name: spec.name,
              packageUnit: spec.packageUnit,
              baseUnit: spec.baseUnit,
              factor: Number(spec.conversionFactor),
            }));
            const selected = masterOptions.find((option) => option.id === item.materialPackagingSpecId)
              || masterOptions.find((option) =>
                option.packageUnit === item.unit
                && option.baseUnit === item.inventoryBaseUnit
                && option.factor === Number(item.packageToBaseFactor || 1))
              || orderOption;
            const options = selected.key === '__ORDER__'
              ? [orderOption, ...masterOptions]
              : masterOptions;
            return {
              materialPackagingSpecId: selected.id,
              packagingKey: selected.key,
              inventoryBaseUnit: selected.baseUnit,
              packageToBaseFactor: selected.factor,
              packagingOptions: options,
              unit: selected.packageUnit,
            };
          })(),
          purchaseOrderItemId: item.purchaseOrderItemId,
          materialTypeId: item.materialTypeId,
          materialName: item.materialName,
          receivedQuantity: Number(item.remainingReceivableQuantity),
        })),
    };
    await loadWarehouses();
    if (task.activeReceiptId) await loadExistingReceipt(task.activeReceiptId);
    dialogVisible.value = true;
  } catch (error) {
    ElMessage.error(error instanceof Error ? error.message : t('warehouse.pendingpurchasereceivingpanel.text_7af68a5f30d8'));
    selectedTask.value = null;
    receipt.value = null;
  } finally {
    openingTaskId.value = '';
  }
}

/** 还差多少**收齐**（不含超收余量）—— 用于「默认填满余量」，⛔ 不要拿它当输入上限。 */
function outstandingQuantity(row: ReceiveItemForm): number {
  const line = selectedTask.value?.items.find((item) =>
    item.purchaseOrderItemId === row.purchaseOrderItemId);
  const orderFactor = Number(line?.packageToBaseFactor || 1);
  const selectedFactor = Number(row.packageToBaseFactor || 1);
  return Number(line?.remainingReceivableQuantity || 0) * orderFactor / selectedFactor;
}

/**
 * 「本次实收」输入框的上限 —— **必须是后端执行侧那个超收上限**，不是待收量。
 *
 * <p>⚠️ 2026-08-25 修：这里原来返回 `remainingReceivableQuantity`（还差多少收齐），
 * 于是下单 100 箱、供应商送 105 箱时仓管员**根本输不进 105**，界面把货挡在门口，
 * 而后端此刻允许超收。展示与执行必须读同一个值。
 *
 * <p>`maxReceivableQuantity == null` = 后端不限制超收 → 输入框也不设上限（`Infinity`）。
 * ⛔ 不许在 null 时回落到待收量，那就是把缺陷装回去。
 */
function remainingLimit(row: ReceiveItemForm): number {
  const line = selectedTask.value?.items.find((item) =>
    item.purchaseOrderItemId === row.purchaseOrderItemId);
  const cap = line?.maxReceivableQuantity;
  if (cap === null || cap === undefined) return Infinity;
  const orderFactor = Number(line?.packageToBaseFactor || 1);
  const selectedFactor = Number(row.packageToBaseFactor || 1);
  return Number(cap) * orderFactor / selectedFactor;
}

/**
 * M-15 (2026-08-20): 已存在草稿时, 「本次实收」的可调上限。
 * `selectedTask` 的 `maxReceivableQuantity` 已经把这张草稿自己占的量刨掉了
 * (见后端 toReceivingTask 的 activeDraftAllocatedQuantity 语义), 所以这一行能调到的
 * 上限 = 当前真正空闲的可收量 + 这一行草稿目前已占的量 (调小/调大都在这个范围内)。
 * 草稿的包装规格创建后不再改, 不需要像 remainingLimit 那样做换算系数换算。
 *
 * <p>⚠️ 2026-08-25 修：基数从 `remainingReceivableQuantity`(还差多少收齐) 换成
 * `maxReceivableQuantity`(后端执行侧真正允许收到多少)。null = 不限制超收 → 不设上限。
 */
function remainingLimitForReceiptRow(row: ReceiveItemForm): number {
  const line = selectedTask.value?.items.find((item) =>
    item.purchaseOrderItemId === row.purchaseOrderItemId);
  const cap = line?.maxReceivableQuantity;
  if (cap === null || cap === undefined) return Infinity;
  return Number(cap) + Number(row.receivedQuantity || 0);
}

function onPackagingChange(row: ReceiveItemForm) {
  const selected = row.packagingOptions.find((option) => option.key === row.packagingKey);
  if (!selected) return;
  row.materialPackagingSpecId = selected.id;
  row.unit = selected.packageUnit;
  row.inventoryBaseUnit = selected.baseUnit;
  row.packageToBaseFactor = selected.factor;
  // 默认填「还差多少收齐」，⛔ 不是上限 —— 上限可能是 Infinity(不限制超收)，
  // Infinity.toFixed() 会把输入框填成 Infinity。
  row.receivedQuantity = Number(outstandingQuantity(row).toFixed(4));
}

function baseQuantityPreview(row: ReceiveItemForm): string {
  const quantity = Number(row.receivedQuantity || 0) * Number(row.packageToBaseFactor || 1);
  return `${fmtQty(quantity)}${localizedUnit(row.inventoryBaseUnit)}`;
}

/**
 * 表单态明细行 → 建单/改单共用的行 payload。
 * M-16 (2026-08-20): owner 现场核对后收窄 —— 合同号/供应商批次号/厂号/产地/件数这 5 个
 * 可追溯字段从采购收货表格里整体拿掉, 不再随本 payload 提交(后端字段仍是选填,
 * 合同号缺失时按既有逻辑回落到采购单头; 其余 4 项本就选填, 不传即可)。
 */
function buildReceiveItemPayload(item: ReceiveItemForm) {
  return {
    purchaseOrderItemId: item.purchaseOrderItemId,
    materialTypeId: item.materialTypeId,
    materialName: item.materialName,
    receivedQuantity: item.receivedQuantity,
    unit: item.unit,
    materialPackagingSpecId: item.materialPackagingSpecId,
  };
}

/** 校验「本次实收」逐行必须 > 0, 共用于创建 / 一键确认 / 改草稿数量三条路径。 */
function firstInvalidQuantityLine(items: Array<{ materialName: string; receivedQuantity: number }>) {
  return items.find((item) => !(Number(item.receivedQuantity) > 0));
}

/** 仅创建草稿（不传附件、不确认）—— M-14 保留的「可选」中途退出出口。 */
async function createReceipt() {
  if (!formRef.value || !await formRef.value.validate().catch(() => false)) return;
  const invalidLine = firstInvalidQuantityLine(form.value.items);
  if (invalidLine) {
    ElMessage.error(t('warehouse.pendingpurchasereceivingpanel.message_16ed31d93a3e', { value1: String(invalidLine.materialName) }));
    return;
  }
  submitting.value = true;
  try {
    const payload = { ...form.value, items: form.value.items.map(buildReceiveItemPayload) };
    const response = await post<PurchaseReceiptDetail>(`/${props.factoryId}/warehouse/receiving/receipts`, payload);
    if (response.success && response.data) {
      receipt.value = response.data;
      ElMessage.success(t('warehouse.pendingpurchasereceivingpanel.text_f86a00504353'));
      await loadTasks();
    }
  } finally {
    submitting.value = false;
  }
}

/** 确认入库的公共尾段：安全确认弹窗 → POST confirm → 收尾提示与刷新。
 *  createAndConfirmReceipt / updateAndConfirmReceipt 共用, 避免两条路径各写一份、以后漂开。 */
async function doConfirmReceive(): Promise<void> {
  if (!receipt.value) return;
  const lines = (receipt.value.items || [])
    .map((item) => `• ${item.materialName}：${fmtQty(item.receivedQuantity)}${localizedUnit(item.unit)}`)
    .join('\n');
  await ElMessageBox.confirm(
    t('warehouse.pendingpurchasereceivingpanel.message_97a66b297d4d', { value1: String(lines) }),
    t('warehouse.pendingpurchasereceivingpanel.message_f435a1c9475b', { value1: String(receipt.value.receiveNumber) }),
    { type: 'warning', confirmButtonText: t('warehouse.pendingpurchasereceivingpanel.text_36b5983ac355'), cancelButtonText: t('warehouse.pendingpurchasereceivingpanel.text_d2bd032084bf') },
  );
  const confirmedOrderId = selectedTask.value?.purchaseOrderId;
  await post(`/${props.factoryId}/warehouse/receiving/receipts/${receipt.value.id}/confirm`);
  dialogVisible.value = false;
  await loadTasks();
  const automaticallyCompleted = Boolean(confirmedOrderId
    && !tasks.value.some((task) =>
      isPurchaseTask(task) && task.purchaseOrderId === confirmedOrderId));
  ElMessage.success(automaticallyCompleted
    ? t('warehouse.pendingpurchasereceivingpanel.text_3f831efee8c1')
    : t('warehouse.pendingpurchasereceivingpanel.text_7c1a8c4fa1bd'));
  notifyTaskDataChanged();
}

/**
 * M-14 (2026-08-20): 尚未创建收货单草稿时的「确认收货入库」—— 一次点击内连续完成
 * create → 上传暂存区里的凭证 → confirm, 对用户是一屏一次提交。
 *
 * 附件必须先于 `receipt.value` 赋值前上传：一旦 receipt 有值, 模板会切到「已有草稿」分支,
 * 挂着 stagingAttachmentRef 的暂存区组件随之卸载, 那之后再想调它的 uploadQueued 就拿不到了。
 * 所以这里创建成功后先用局部变量 `created` 完成上传, 最后才写回 receipt.value。
 */
async function createAndConfirmReceipt(): Promise<void> {
  if (!formRef.value || !await formRef.value.validate().catch(() => false)) return;
  const invalidLine = firstInvalidQuantityLine(form.value.items);
  if (invalidLine) {
    ElMessage.error(t('warehouse.pendingpurchasereceivingpanel.message_16ed31d93a3e', { value1: String(invalidLine.materialName) }));
    return;
  }
  if (stagingQueue.value.total <= 0) {
    ElMessage.warning(t('warehouse.pendingpurchasereceivingpanel.text_bd3f3f5a235e'));
    return;
  }
  if (confirming.value) return;
  confirming.value = true;
  try {
    const payload = { ...form.value, items: form.value.items.map(buildReceiveItemPayload) };
    const response = await post<PurchaseReceiptDetail>(`/${props.factoryId}/warehouse/receiving/receipts`, payload);
    if (!response.success || !response.data) return;
    const created = response.data;
    const uploadResult = await stagingAttachmentRef.value?.uploadQueued(created.id);
    if ((uploadResult?.failed ?? 0) > 0) {
      // 草稿已经建好了、部分附件传失败 —— 不回滚, 切到「已有草稿」分支让用户在那边重试补传
      // (M-15 之后草稿本身可编辑、可作废, 不再是死胡同)。
      receipt.value = created;
      attachmentCount.value = uploadResult?.succeeded ?? 0;
      await loadTasks();
      ElMessage.error(t('warehouse.pendingpurchasereceivingpanel.text_422d16fd588b'));
      return;
    }
    receipt.value = created;
    attachmentCount.value = uploadResult?.succeeded ?? 0;
    await loadTasks();
    await doConfirmReceive();
  } finally {
    confirming.value = false;
  }
}

/**
 * M-15 (2026-08-20): 已有草稿时的「确认收货入库」—— 先把本屏改过的数量落到后端
 * (PUT .../items), 再确认入库。分批收货（比如 1200kg 先收 200 再收 1000）走的就是这条路。
 */
async function updateAndConfirmReceipt(): Promise<void> {
  if (!receipt.value || confirming.value) return;
  const invalidLine = firstInvalidQuantityLine(receipt.value.items);
  if (invalidLine) {
    ElMessage.error(t('warehouse.pendingpurchasereceivingpanel.message_16ed31d93a3e', { value1: String(invalidLine.materialName) }));
    return;
  }
  confirming.value = true;
  try {
    const payload = { items: receipt.value.items.map(buildReceiveItemPayload) };
    const response = await put<PurchaseReceiptDetail>(
      `/${props.factoryId}/warehouse/receiving/receipts/${receipt.value.id}/items`, payload);
    if (!response.success || !response.data) return;
    receipt.value = response.data;
    await doConfirmReceive();
  } finally {
    confirming.value = false;
  }
}

useNativeDemoAdapters('pending-purchase-receiving', [
  commerceAdapter('purchase-receive', () => props.canWrite, async ({ state, ui }) => {
    const response = await ui.capture({ method: 'POST', path: '/warehouse/receiving/receipts' }, () => ui.click('[data-testid="purchase-receive-save"]', '原生保存收货草稿'));
    await ui.hold('收货草稿保存后');
    const created = entityFromResponse(response);
    if (!created?.id) throw new Error('原生收货草稿响应缺少收货单 ID');
    const entity = entityFromResponse(await ui.read(`/warehouse/receiving/receipts/${created.id}`));
    if (entity) ui.remember('purchaseReceipt', entity);
    return entity;
  }, async ({ state, context, ui }) => {
    const taskId = state.entities.purchaseOrder?.id || '';
    const task = tasks.value.find((item): item is PurchaseReceivingTask =>
      item.sourceType === 'PURCHASE' && String(item.purchaseOrderId) === String(taskId));
    if (!task) throw new Error('未找到本次采购单对应的原生收货任务');
    await openReceive(task);
    await ui.fill('收货日期', () => { form.value.receiveDate = localDateText() });
    await ui.fill('入库仓库', () => { form.value.warehouseId = String(context.rawWarehouse.id) });
    await ui.fill('本次实收', () => { for (const item of form.value.items) item.receivedQuantity = Number(item.receivedQuantity) });
  }),
  commerceAdapter('purchase-receive-confirm', () => props.canWrite, async ({ state, ui }) => {
    await ui.upload('[data-testid="purchase-receive-file"]', await ui.receiptFile(String(state.entities.purchaseOrder?.orderNumber || '')));
    await ui.until(() => attachmentCount.value > 0 && String(receipt.value?.id) === String(state.entities.purchaseReceipt?.id), '本轮收货凭证上传并真实回读', 90000);
    const response = await ui.capture({ method: 'POST', path: /\/warehouse\/receiving\/receipts\/[^/]+\/confirm/ }, async () => {
      await ui.click('[data-testid="purchase-receive-confirm"]', '原生确认收货入库');
      await ui.click('.el-message-box__btns .el-button--primary', '确认收货入库');
    });
    await ui.hold('收货确认后');
    const confirmed = entityFromResponse(response);
    const entity = entityFromResponse(await ui.read(`/warehouse/receiving/receipts/${confirmed?.id || state.entities.purchaseReceipt?.id || receipt.value?.id || ''}`));
    if (entity) ui.remember('purchaseReceipt', entity);
    return entity;
  }, async ({ state }) => {
    const receiptId = state.entities.purchaseReceipt?.id;
    if (!receiptId) throw new Error('缺少本次收货单 ID');
    const task = tasks.value.find((item): item is PurchaseReceivingTask =>
      item.sourceType === 'PURCHASE' && String(item.activeReceiptId) === String(receiptId));
    if (!task) throw new Error('未找到本次收货草稿任务');
    await openReceive(task);
    if (!receipt.value || String(receipt.value.id) !== String(receiptId)) throw new Error('原生收货草稿未打开');
  }),
])

/**
 * M-15 (2026-08-20): 作废一张建错/不再需要的草稿 —— 释放它占用的预留量,
 * 使该采购单可以重新创建收货单（解开"建错→改不了→删不掉"的死锁）。
 */
async function cancelDraftReceipt(): Promise<void> {
  if (!receipt.value || cancelling.value) return;
  const receiptToCancel = receipt.value;
  try {
    await ElMessageBox.confirm(
      t('warehouse.pendingpurchasereceivingpanel.message_0688126d3bba', { value1: String(receiptToCancel.receiveNumber) }),
      t('warehouse.pendingpurchasereceivingpanel.text_3d3492370d40'),
      { type: 'warning', confirmButtonText: t('warehouse.pendingpurchasereceivingpanel.text_663d9eca3ea4'), cancelButtonText: t('warehouse.pendingpurchasereceivingpanel.text_0eb66cb4283f') },
    );
  } catch {
    return; // 用户点了「再想想」
  }
  cancelling.value = true;
  try {
    const response = await post<PurchaseReceiptDetail>(
      `/${props.factoryId}/warehouse/receiving/receipts/${receiptToCancel.id}/cancel`);
    if (!response.success) return;
    ElMessage.success(t('warehouse.pendingpurchasereceivingpanel.text_d3592c17ad20'));
    dialogVisible.value = false;
    await loadTasks();
    notifyTaskDataChanged();
  } finally {
    cancelling.value = false;
  }
}

function openShortClose(task: PurchaseReceivingTask) {
  if (task.activeReceiptCount > 0 || task.activeReceiptId) {
    ElMessage.warning(t('warehouse.pendingpurchasereceivingpanel.text_e0efeffddc08'));
    return;
  }
  selectedCloseTask.value = task;
  closeForm.value = { reasonCode: '', notes: '' };
  closeDialogVisible.value = true;
}

async function submitShortClose() {
  const task = selectedCloseTask.value;
  if (!task || closingTask.value) return;
  if (!closeForm.value.reasonCode) {
    ElMessage.warning(t('warehouse.pendingpurchasereceivingpanel.text_5972925b0401'));
    return;
  }
  const notes = closeForm.value.notes.trim();
  if (closeForm.value.reasonCode === 'OTHER' && !notes) {
    ElMessage.warning(t('warehouse.pendingpurchasereceivingpanel.text_fcd8d39943f4'));
    return;
  }
  closingTask.value = true;
  try {
    const response = await closePurchaseReceivingTask(props.factoryId, task.purchaseOrderId, {
      reasonCode: closeForm.value.reasonCode,
      notes: notes || undefined,
    });
    if (!response.success) return;
    closeDialogVisible.value = false;
    selectedCloseTask.value = null;
    await loadTasks();
    ElMessage.success(response.message || t('warehouse.pendingpurchasereceivingpanel.text_012286a7a777'));
    notifyTaskDataChanged();
  } finally {
    closingTask.value = false;
  }
}

function customerTaskItem(task: CustomerSuppliedReceivingTask): PurchaseReceivingTaskItem | null {
  return task.items?.[0] || null;
}

async function openCustomerReceive(task: CustomerSuppliedReceivingTask) {
  if (openingTaskId.value) return;
  const line = customerTaskItem(task);
  if (!line) {
    ElMessage.error(t('warehouse.pendingpurchasereceivingpanel.text_953881078188'));
    return;
  }
  if (!(Number(line.remainingReceivableQuantity) > 0)) {
    ElMessage.warning(t('warehouse.pendingpurchasereceivingpanel.text_07fa8339452c'));
    return;
  }
  openingTaskId.value = task.taskId;
  try {
    selectedCustomerTask.value = task;
    customerAttachmentRefreshKey.value = 0;
    customerAttachmentQueue.value = { pending: 0, failed: 0 };
    // 🔴 2026-08-07 走客供料全流程时撞到的硬阻断: 后端 @Size(max = 64), 而原来这里是
    //   `warehouse-customer-receipt-` (28) + taskId(UUID 36) + `-` (1) + Date.now() (13) = 78
    //   —— taskId 恒为 UUID, 所以**每一次**客户来料收货都必然 400「幂等键不能超过64个字符」,
    //   这条路上没有任何人收得了货。(前端零校验, 后端拒得也晚, 用户只看到一个红字。)
    // 改法: 前缀缩短 + 只取 taskId 去掉横线的后 24 位(仍足够唯一) + 时间戳转 36 进制。
    //   'wcr-' (4) + 24 + '-' (1) + ≤9 = 38 字符, 稳在 64 内; 同一次弹窗内保持不变 → 幂等仍成立。
    customerIdempotencyKey.value =
      `wcr-${String(task.taskId).replace(/-/g, '').slice(-24)}-${Date.now().toString(36)}`;
    customerForm.value = {
      receivedQuantity: Number(line.remainingReceivableQuantity),
      externalBatchNumber: '',
      contractNumber: '',
      factoryNumber: '',
      boxCount: undefined,
      productionDate: '',
      expireDate: '',
      originPlace: '',
      notes: '',
      expiredReason: '',
    };
    customerDialogVisible.value = true;
  } catch (error) {
    ElMessage.error(error instanceof Error ? error.message : t('warehouse.pendingpurchasereceivingpanel.text_236e14eda661'));
    selectedCustomerTask.value = null;
  } finally {
    openingTaskId.value = '';
  }
}

async function confirmCustomerReceipt() {
  const task = selectedCustomerTask.value;
  const line = task ? customerTaskItem(task) : null;
  if (!task || !line || customerConfirming.value) return;
  const quantity = Number(customerForm.value.receivedQuantity);
  if (!(quantity > 0)) return ElMessage.warning(t('warehouse.pendingpurchasereceivingpanel.text_0ccebaad05bb'));
  if (quantity > Number(line.remainingReceivableQuantity)) {
    return ElMessage.error(t('warehouse.pendingpurchasereceivingpanel.message_ec932c33b928', { value1: String(fmtQty(line.remainingReceivableQuantity)), value2: String(localizedUnit(line.unit)) }));
  }
  if (customerAttachmentQueue.value.pending > 0) {
    ElMessage.warning(t('warehouse.pendingpurchasereceivingpanel.text_456ea8d7f23e'));
    return;
  }
  if (customerAttachmentQueue.value.failed > 0) {
    ElMessage.error(t('warehouse.pendingpurchasereceivingpanel.text_9cc1bc19a516'));
    return;
  }
  customerExpiredTouched.value = true;
  if (customerExpiredErr.value) return ElMessage.warning(customerExpiredErr.value);
  customerConfirming.value = true;
  try {
    await ElMessageBox.confirm(
      t('warehouse.pendingpurchasereceivingpanel.message_daa171703d15', { value1: String(task.salesOrderNo), value2: String(task.customerName), value3: String(line.materialName), value4: String(fmtQty(quantity)), value5: String(localizedUnit(line.unit)), value6: String(expiredConfirmLine(customerForm.value)) }),
      t('warehouse.pendingpurchasereceivingpanel.text_420cd1a45c65'),
      { type: 'warning', confirmButtonText: t('warehouse.pendingpurchasereceivingpanel.text_420cd1a45c65'), cancelButtonText: t('warehouse.pendingpurchasereceivingpanel.text_d2bd032084bf') },
    );
    const response = await createCustomerSuppliedReceipt(props.factoryId, task.taskId, {
      ...customerForm.value,
      expiredReason: expiredReasonToSend(customerForm.value),
      unit: line.unit,
      idempotencyKey: customerIdempotencyKey.value,
    });
    if (!response.success) return;
    ElMessage.success(t('warehouse.pendingpurchasereceivingpanel.text_23941bcb9468'));
    customerDialogVisible.value = false;
    await loadTasks();
    notifyTaskDataChanged();
  } finally {
    customerConfirming.value = false;
  }
}

async function openArrivalReceive(task: CustomerMaterialArrivalTask) {
  if (openingTaskId.value) return;
  openingTaskId.value = task.taskId;
  try {
    selectedArrivalTask.value = task;
    await Promise.all([loadWarehouses(), loadMaterialOptions()]);
    arrivalForm.value = {
      materialTypeId: '', materialName: '',
      warehouseId: defaultPurchaseReceiveWarehouseId(warehouseOptions.value, null),
      receivedQuantity: 0, unit: '', productionDate: '', expireDate: '',
      externalBatchNumber: '', contractNumber: '', factoryNumber: '',
      boxCount: undefined, originPlace: '', notes: '', expiredReason: '', completeNotice: true,
      idempotencyKey: `arrival-${task.taskId}-${Date.now().toString(36)}`,
    };
    arrivalDialogVisible.value = true;
  } finally {
    openingTaskId.value = '';
  }
}

// ── P5 R35：到期日已过的批次允许入库，但要确认并写原因（服务端同口径兜底 409）──
const expiredReasonKeys = [
  'warehouse.pendingpurchasereceivingpanel.label_cb62cee5fea1',
  'warehouse.pendingpurchasereceivingpanel.label_b2b96c5904a0',
  'warehouse.pendingpurchasereceivingpanel.label_c3fd8570a138',
  'warehouse.pendingpurchasereceivingpanel.label_a5b5c4a8177d',
] as const;
const arrivalExpiredTouched = ref(false);
const customerExpiredTouched = ref(false);
const arrivalExpiredErr = computed(() => (arrivalExpiredTouched.value
  ? expiredReasonError(arrivalForm.value.expireDate, arrivalForm.value.expiredReason, new Date()) : ''));
const customerExpiredErr = computed(() => (customerExpiredTouched.value
  ? expiredReasonError(customerForm.value.expireDate, customerForm.value.expiredReason, new Date()) : ''));
watch(arrivalDialogVisible, (v) => { if (v) arrivalExpiredTouched.value = false; });
watch(customerDialogVisible, (v) => { if (v) customerExpiredTouched.value = false; });
function expiredConfirmLine(f: { expireDate: string; expiredReason: string }): string {
  const d = expiredDays(f.expireDate, new Date());
  const reason = f.expiredReason.trim();
  const preset = expiredReasonKeys.find(key => zh(key) === reason);
  return d > 0 ? t('warehouse.pendingpurchasereceivingpanel.message_c4ecc56c39ad', { value1: String(f.expireDate), value2: String(d), value3: preset ? t(preset) : reason }) : '';
}
/** 没过期不传原因（服务端也不存）。 */
function expiredReasonToSend(f: { expireDate: string; expiredReason: string }): string | undefined {
  return expiredDays(f.expireDate, new Date()) > 0 ? f.expiredReason.trim() : undefined;
}

function onArrivalMaterialChange() {
  const material = materialOptions.value.find((option) => option.id === arrivalForm.value.materialTypeId);
  arrivalForm.value.materialName = material?.name || '';
  arrivalForm.value.unit = String(material?.unit || material?.measurementUnit || '');
}

function arrivalReasonLabel(task: CustomerMaterialArrivalTask): string {
  const labels: Record<CustomerMaterialArrivalTask['inboundReason'], string> = {
    CUSTOMER_MATERIAL: t('warehouse.pendingpurchasereceivingpanel.text_e180e691f08b'),
    GIFT: t('warehouse.pendingpurchasereceivingpanel.text_55e8301649e1'),
    OTHER: t('warehouse.pendingpurchasereceivingpanel.text_0490ce5e2091'),
  };
  return labels[task.inboundReason || 'CUSTOMER_MATERIAL'];
}

function arrivalOwnershipLabel(task: CustomerMaterialArrivalTask): string {
  return task.inboundReason === 'CUSTOMER_MATERIAL'
    ? t('warehouse.pendingpurchasereceivingpanel.message_1be7d9a621dc', { value1: String(task.customerName || t('warehouse.pendingpurchasereceivingpanel.text_5bc337f17c0b')) })
    : t('warehouse.pendingpurchasereceivingpanel.text_d3b685bdfc04');
}

async function confirmArrivalReceipt() {
  const task = selectedArrivalTask.value;
  if (!task || arrivalConfirming.value) return;
  if (!arrivalForm.value.materialTypeId) return ElMessage.warning(t('warehouse.pendingpurchasereceivingpanel.text_8dfcfb3c73c0'));
  if (!arrivalForm.value.warehouseId) return ElMessage.warning(t('warehouse.pendingpurchasereceivingpanel.text_91684156f375'));
  if (!(Number(arrivalForm.value.receivedQuantity) > 0)) return ElMessage.warning(t('warehouse.pendingpurchasereceivingpanel.text_0ccebaad05bb'));
  arrivalExpiredTouched.value = true;
  if (arrivalExpiredErr.value) return ElMessage.warning(arrivalExpiredErr.value);
  arrivalConfirming.value = true;
  try {
    await ElMessageBox.confirm(
      t('warehouse.pendingpurchasereceivingpanel.message_5e01d84f269e', { value1: String(task.sourceNumber), value2: String(arrivalReasonLabel(task)), value3: String(task.customerName || t('warehouse.pendingpurchasereceivingpanel.text_d2be53d837ba')), value4: String(arrivalForm.value.materialName), value5: String(fmtQty(arrivalForm.value.receivedQuantity)), value6: String(localizedUnit(arrivalForm.value.unit)), value7: String(arrivalOwnershipLabel(task)), value8: String(expiredConfirmLine(arrivalForm.value)) }),
      t('warehouse.pendingpurchasereceivingpanel.text_cd7341373ad3'),
      { type: 'warning', confirmButtonText: t('warehouse.pendingpurchasereceivingpanel.text_f1f3965f6080'), cancelButtonText: t('warehouse.pendingpurchasereceivingpanel.text_d2bd032084bf') },
    );
    const response = await createCustomerMaterialArrivalReceipt(props.factoryId, task.taskId, {
      ...arrivalForm.value,
      externalBatchNumber: blankToUndefined(arrivalForm.value.externalBatchNumber),
      contractNumber: blankToUndefined(arrivalForm.value.contractNumber),
      factoryNumber: blankToUndefined(arrivalForm.value.factoryNumber),
      originPlace: blankToUndefined(arrivalForm.value.originPlace),
      notes: blankToUndefined(arrivalForm.value.notes),
      expiredReason: expiredReasonToSend(arrivalForm.value),
    });
    if (!response.success) return;
    ElMessage.success(arrivalForm.value.completeNotice
      ? t('warehouse.pendingpurchasereceivingpanel.text_8a9bfefaf65e')
      : t('warehouse.pendingpurchasereceivingpanel.text_e974bac873eb'));
    arrivalDialogVisible.value = false;
    await loadTasks();
    notifyTaskDataChanged();
  } finally {
    arrivalConfirming.value = false;
  }
}

function sourceLabel(task: WarehouseReceivingTask): string {
  if (isPurchaseTask(task)) return t('warehouse.pendingpurchasereceivingpanel.text_3ce6fd8e54a1');
  return isCustomerMaterialArrivalTask(task) ? arrivalReasonLabel(task) : t('warehouse.pendingpurchasereceivingpanel.text_0fb778667730');
}

function sourceNumber(task: WarehouseReceivingTask): string {
  if (isPurchaseTask(task)) return task.orderNumber;
  return isCustomerMaterialArrivalTask(task) ? task.sourceNumber : task.salesOrderNo;
}

function counterparty(task: WarehouseReceivingTask): string {
  if (isPurchaseTask(task)) return task.supplierName || task.supplierId;
  return task.customerName || t('warehouse.pendingpurchasereceivingpanel.text_d2be53d837ba');
}

function expectedArrival(task: WarehouseReceivingTask): string {
  return isPurchaseTask(task)
    ? (task.expectedDeliveryDate || t('warehouse.pendingpurchasereceivingpanel.text_071dc4c4f73b'))
    : (task.expectedArrivalAt ? String(task.expectedArrivalAt).slice(0, 10) : t('warehouse.pendingpurchasereceivingpanel.text_071dc4c4f73b'));
}

function taskMaterialSummary(task: WarehouseReceivingTask): string {
  return materialSummary(task);
}

function plannedQuantity(task: WarehouseReceivingTask): string {
  return unitGroups(task, 'orderedQuantity');
}

function receivedQuantity(task: WarehouseReceivingTask): string {
  return unitGroups(task, 'receivedQuantity');
}

function remainingQuantity(task: WarehouseReceivingTask): string {
  return confirmedShortfallGroups(task);
}

function draftQuantity(task: WarehouseReceivingTask): string {
  return unitGroups(task, 'activeDraftAllocatedQuantity');
}

function taskWarehouse(task: WarehouseReceivingTask): string {
  return task.warehouseName || (task.warehouseId ? t('warehouse.pendingpurchasereceivingpanel.text_3f4ebc4aad97') : t('warehouse.pendingpurchasereceivingpanel.text_59175abf6c1d'));
}

function taskRowClass({ row }: { row: WarehouseReceivingTask }) {
  const focused = isPurchaseTask(row)
    ? Boolean(highlightedOrder.value
      && (row.orderNumber === highlightedOrder.value || row.purchaseOrderId === highlightedOrder.value))
    : isCustomerSuppliedTask(row)
      ? Boolean((exactSalesOrderId.value && row.salesOrderId === exactSalesOrderId.value)
        || (exactSalesOrderNumber.value && row.salesOrderNo === exactSalesOrderNumber.value))
      : false;
  return focused
    ? 'pending-receive-row pending-receive-row--focused'
    : 'pending-receive-row';
}

useWorkspaceListRefresh(loadTasks);
onMounted(loadManufacturerOptions);
defineExpose({ loadTasks });
</script>

<template>
  <section class="receiving-task-panel" :aria-label="t('warehouse.pendingpurchasereceivingpanel.aria_label_fd942224b864')">
    <div v-if="showHeading" class="task-heading">
      <div>
        <h3>{{ t('warehouse.pendingpurchasereceivingpanel.text_f7b55466c6de') }}</h3>
        <p>{{ t('warehouse.pendingpurchasereceivingpanel.text_f12168272c0d') }}</p>
      </div>
      <el-button :icon="Refresh" :loading="loading" @click="loadTasks">{{ t('warehouse.pendingpurchasereceivingpanel.text_9ce0f4560e24') }}</el-button>
    </div>

    <el-alert
      v-if="highlightedSource && tasks.length === 0 && !loading"
      type="warning"
      :closable="false"
      show-icon
      :title="t('warehouse.pendingpurchasereceivingpanel.message_ba391a980400', { value1: String(highlightedSource) })"
      :description="t('warehouse.pendingpurchasereceivingpanel.description_d794d2487251')"
    />

    <el-table
      :data="filteredTasks"
      v-loading="loading"
      :row-class-name="taskRowClass"
      :empty-text="t('warehouse.pendingpurchasereceivingpanel.empty_text_7c0142d0778c')"
      border
      row-key="taskId"
    >
      <el-table-column :label="t('warehouse.pendingpurchasereceivingpanel.label_6320b4a8722a')" width="115" fixed="left">
        <template #default="{ row }">
          <el-tag type="danger" effect="dark">{{ row.receiptConflict ? t('warehouse.pendingpurchasereceivingpanel.text_19d8f821d1d5') : receivingLifecycleLabel(row) }}</el-tag>
        </template>
      </el-table-column>
      <el-table-column :label="t('warehouse.pendingpurchasereceivingpanel.label_a488e93d69cc')" width="105"><template #default="{ row }">{{ sourceLabel(row) }}</template></el-table-column>
      <el-table-column :label="t('warehouse.pendingpurchasereceivingpanel.label_1f71a4db5d58')" min-width="175" show-overflow-tooltip>
        <template #default="{ row }">{{ sourceNumber(row) }}</template>
      </el-table-column>
      <el-table-column :label="t('warehouse.pendingpurchasereceivingpanel.label_3b5cb3875aeb')" min-width="170" show-overflow-tooltip>
        <template #default="{ row }">{{ counterparty(row) }}</template>
      </el-table-column>
      <el-table-column :label="t('warehouse.pendingpurchasereceivingpanel.label_7abda9467319')" width="125">
        <template #default="{ row }">
          <span :class="{ overdue: isPurchaseTask(row) && isOverdue(row) }">{{ expectedArrival(row) }}</span>
        </template>
      </el-table-column>
      <el-table-column :label="t('warehouse.pendingpurchasereceivingpanel.label_750506b1d100')" min-width="260" show-overflow-tooltip>
        <template #default="{ row }">{{ taskMaterialSummary(row) }}</template>
      </el-table-column>
      <el-table-column :label="t('warehouse.pendingpurchasereceivingpanel.label_19a908ffd1ae')" min-width="120">
        <template #default="{ row }">{{ plannedQuantity(row) }}</template>
      </el-table-column>
      <el-table-column :label="t('warehouse.pendingpurchasereceivingpanel.label_b996e89ae522')" min-width="120">
        <template #default="{ row }">{{ receivedQuantity(row) }}</template>
      </el-table-column>
      <el-table-column :label="t('warehouse.pendingpurchasereceivingpanel.label_1e3679dec639')" min-width="120">
        <template #default="{ row }">{{ draftQuantity(row) }}</template>
      </el-table-column>
      <el-table-column :label="t('warehouse.pendingpurchasereceivingpanel.label_a28b8e374aff')" min-width="120">
        <template #default="{ row }"><strong>{{ remainingQuantity(row) }}</strong></template>
      </el-table-column>
      <el-table-column :label="t('warehouse.pendingpurchasereceivingpanel.label_89b2ecbe1f09')" min-width="130">
        <template #default="{ row }">{{ taskWarehouse(row) }}</template>
      </el-table-column>
      <el-table-column :label="t('warehouse.pendingpurchasereceivingpanel.label_756122ee6296')" width="125">
        <template #default="{ row }">{{ row.responsibleName || t('warehouse.pendingpurchasereceivingpanel.text_85274ef9ddb2') }}</template>
      </el-table-column>
      <el-table-column :label="t('warehouse.pendingpurchasereceivingpanel.label_ed31fbb483ee')" width="205" fixed="right">
        <template #default="{ row }">
          <div v-if="canWrite && isPurchaseTask(row)" class="task-actions">
            <el-button type="danger" :disabled="row.receiptConflict || Boolean(openingTaskId)"
              :loading="openingTaskId === row.purchaseOrderId" @click="openReceive(row)">
              {{ row.activeReceiptId ? t('warehouse.pendingpurchasereceivingpanel.text_1fe4806d36b5') : t('warehouse.pendingpurchasereceivingpanel.text_f4c5c6e23dd4') }}
            </el-button>
            <el-tooltip
              :content="row.activeReceiptCount > 0 ? t('warehouse.pendingpurchasereceivingpanel.text_1410c4f54799') : t('warehouse.pendingpurchasereceivingpanel.text_fc8977a57aeb')"
              placement="top"
            >
              <span>
                <el-button
                  link
                  type="danger"
                  :disabled="row.activeReceiptCount > 0 || Boolean(openingTaskId)"
                  @click="openShortClose(row)"
                >
                  {{ t('warehouse.pendingpurchasereceivingpanel.text_dae985dfd1fa') }}
                </el-button>
              </span>
            </el-tooltip>
          </div>
          <el-button v-else-if="canWrite && isCustomerSuppliedTask(row)" type="danger" :disabled="row.receiptConflict || Boolean(openingTaskId)"
            :loading="openingTaskId === row.taskId" @click="openCustomerReceive(row)">
            {{ row.activeReceiptId ? t('warehouse.pendingpurchasereceivingpanel.text_1fe4806d36b5') : t('warehouse.pendingpurchasereceivingpanel.text_f4c5c6e23dd4') }}
          </el-button>
          <el-button v-else-if="canWrite && isCustomerMaterialArrivalTask(row)" type="danger"
            :disabled="Boolean(openingTaskId)" :loading="openingTaskId === row.taskId"
            @click="openArrivalReceive(row)">
            {{ t('warehouse.pendingpurchasereceivingpanel.text_b6c1f6ad1426') }}
          </el-button>
          <span v-else>{{ t('warehouse.pendingpurchasereceivingpanel.text_3b5ec3533b0e') }}</span>
        </template>
      </el-table-column>
    </el-table>

    <el-dialog v-model="dialogVisible" :title="t('warehouse.pendingpurchasereceivingpanel.message_ae119f3a5f5a', { value1: String(selectedTask?.orderNumber || '') })"
      width="min(920px, calc(100vw - 32px))" :close-on-click-modal="false">
      <template v-if="selectedTask">
        <el-descriptions :column="3" border>
          <el-descriptions-item :label="t('warehouse.pendingpurchasereceivingpanel.label_a488e93d69cc')">{{ t('warehouse.pendingpurchasereceivingpanel.text_f000dd828332') }}</el-descriptions-item>
          <el-descriptions-item :label="t('warehouse.pendingpurchasereceivingpanel.label_0e1e9a37fb35')">{{ selectedTask.orderNumber }}</el-descriptions-item>
          <el-descriptions-item :label="t('warehouse.pendingpurchasereceivingpanel.label_033ed5945254')">{{ selectedTask.supplierName || selectedTask.supplierId }}</el-descriptions-item>
          <el-descriptions-item :label="t('warehouse.pendingpurchasereceivingpanel.label_7abda9467319')">{{ selectedTask.expectedDeliveryDate || t('warehouse.pendingpurchasereceivingpanel.text_071dc4c4f73b') }}</el-descriptions-item>
          <el-descriptions-item :label="t('warehouse.pendingpurchasereceivingpanel.label_d1c248c2c30e')">{{ unitGroups(selectedTask, 'receivedQuantity') }}</el-descriptions-item>
          <el-descriptions-item :label="t('warehouse.pendingpurchasereceivingpanel.label_4370b301672e')">{{ unitGroups(selectedTask, 'remainingReceivableQuantity') }}</el-descriptions-item>
          <!--
            超收上限直接印后端 label ("不限制" / "30%")。⛔ 不许在这里写死百分比 ——
            展示写死 30% 而执行侧按别的值拦, 就是仓管员点确认吃 409、货堵在门口那个缺陷。
          -->
          <el-descriptions-item :label="t('warehouse.pendingpurchasereceivingpanel.label_08c5d1b46cfa')">{{ selectedTask.overReceiveLimitLabel || t('warehouse.pendingpurchasereceivingpanel.text_65feea2c2ba2') }}</el-descriptions-item>
        </el-descriptions>

        <template v-if="!receipt">
          <el-form ref="formRef" :model="form" :rules="rules" label-width="110px" class="receive-form">
            <el-form-item :label="t('warehouse.pendingpurchasereceivingpanel.label_da285e139994')" prop="receiveDate">
              <el-date-picker v-model="form.receiveDate" type="date" value-format="YYYY-MM-DD" />
            </el-form-item>
            <el-form-item :label="t('warehouse.pendingpurchasereceivingpanel.label_0f3f56c19ccd')" prop="warehouseId">
              <el-select v-model="form.warehouseId" filterable :placeholder="t('warehouse.pendingpurchasereceivingpanel.placeholder_d78bda05fffb')" style="width:100%">
                <el-option v-for="warehouse in warehouseOptions" :key="warehouse.id"
                  :label="`${warehouse.name} (${warehouse.code}) · ${WAREHOUSE_TYPE_LABELS[warehouse.type]}`" :value="warehouse.id" />
              </el-select>
            </el-form-item>
            <el-form-item :label="t('warehouse.pendingpurchasereceivingpanel.label_daede9881787')"><el-input v-model="form.remark" type="textarea" :rows="2" /></el-form-item>
          </el-form>
          <el-table :data="form.items" border>
            <el-table-column prop="materialName" :label="t('warehouse.pendingpurchasereceivingpanel.label_6446454e8e36')" min-width="210" />
            <el-table-column :label="t('warehouse.pendingpurchasereceivingpanel.label_da95a64c0c69')" min-width="255">
              <template #default="{ row }">
                <el-select v-model="row.packagingKey" style="width:100%" @change="onPackagingChange(row)">
                  <el-option
                    v-for="option in row.packagingOptions"
                    :key="option.key"
                    :label="`${option.name} · 1${localizedUnit(option.packageUnit)}=${fmtQty(option.factor)}${localizedUnit(option.baseUnit)}`"
                    :value="option.key"
                  />
                </el-select>
              </template>
            </el-table-column>
            <el-table-column :label="t('warehouse.pendingpurchasereceivingpanel.label_885e8b8750b6')" width="190">
              <template #default="{ row }">
                <el-input-number v-model="row.receivedQuantity" :min="0.001" :max="remainingLimit(row)"
                  :precision="3" :controls="false" style="width:120px" />
                <span class="unit-suffix">{{ localizedUnit(row.unit) }}</span>
              </template>
            </el-table-column>
            <el-table-column :label="t('warehouse.pendingpurchasereceivingpanel.label_def5aa735612')" width="150">
              <template #default="{ row }">{{ baseQuantityPreview(row) }}</template>
            </el-table-column>
          </el-table>
          <!--
            M-14 (2026-08-20): 一屏做完 —— 凭证在这里先暂存(auto-upload=false, 不带 entity-id,
            文件只留在浏览器里), 点「确认收货入库」时才连续调 create -> uploadQueued(新 receiptId)
            -> confirm。「仅保存草稿」按钮仍走老的两步流程, 作为可选的中途退出出口。
          -->
          <el-divider content-position="left">
            <span class="required-field-label"><span class="required-marker">*</span>{{ t('warehouse.pendingpurchasereceivingpanel.text_2c9f223496fa') }}</span>
          </el-divider>
          <AttachmentDropZone
            v-if="canWrite"
            ref="stagingAttachmentRef"
            data-testid="purchase-receive-file"
            entity-type="PURCHASE_RECEIPT"
            :factory-id="factoryId"
            business-tag="RECEIVE_PHOTO"
            file-category="PHOTO"
            accept="image/*,.pdf,.xlsx,.xls"
            :auto-upload="false"
            @queue-change="stagingQueue = { total: $event.total, pending: $event.pending, failed: $event.failed }"
          />
          <p v-if="createBlockReason" class="receipt-block-hint" role="alert">
            <el-icon><WarningFilled /></el-icon>
            <span>{{ createBlockReason }}</span>
          </p>
        </template>

        <template v-else>
          <el-alert type="warning" :closable="false" show-icon
            :title="t('warehouse.pendingpurchasereceivingpanel.message_98f3d1f3647a', { value1: String(receipt.receiveNumber), value2: String(receipt.status === 'DRAFT' ? t('warehouse.pendingpurchasereceivingpanel.text_a8b0bd9c65f7') : t('warehouse.pendingpurchasereceivingpanel.text_15fef04b7d3b')) })"
            :description="t('warehouse.pendingpurchasereceivingpanel.description_0c1cc9e06ee5')" />
          <!--
            M-15 (2026-08-20): 「本次实收」始终是输入框(草稿态也是) —— 之前一建草稿就把它锁成
            纯文本, 分批收货想改小/改大都做不到, 只能删了重建, 而删除入口又不存在, 三条叠成死锁。
            这里改数量, 点「确认收货入库」时会先 PUT .../items 落到后端再确认(见 updateAndConfirmReceipt)。
          -->
          <el-table :data="receipt.items" border class="receipt-lines">
            <el-table-column prop="materialName" :label="t('warehouse.pendingpurchasereceivingpanel.label_6446454e8e36')" min-width="220" />
            <el-table-column :label="t('warehouse.pendingpurchasereceivingpanel.label_885e8b8750b6')" width="200">
              <template #default="{ row }">
                <el-input-number v-model="row.receivedQuantity" :min="0.001" :max="remainingLimitForReceiptRow(row)"
                  :precision="3" :controls="false" style="width:120px" />
                <span class="unit-suffix">{{ localizedUnit(row.unit) }}</span>
              </template>
            </el-table-column>
          </el-table>
          <p class="draft-editable-hint">
            {{ t('warehouse.pendingpurchasereceivingpanel.text_eb744e405eec') }}
          </p>
          <el-divider content-position="left">
            <span class="required-field-label"><span class="required-marker">*</span>{{ t('warehouse.pendingpurchasereceivingpanel.text_2c9f223496fa') }}</span>
          </el-divider>
          <AttachmentList entity-type="PURCHASE_RECEIPT" :entity-id="receipt.id" :factory-id="factoryId"
            :refresh-key="attachmentRefreshKey" :empty-text="t('warehouse.pendingpurchasereceivingpanel.empty_text_3265009e9d20')"
            @count-change="attachmentCount = $event" />
          <AttachmentDropZone v-if="canWrite" data-testid="purchase-receive-file" entity-type="PURCHASE_RECEIPT" :entity-id="receipt.id" :factory-id="factoryId"
            business-tag="RECEIVE_PHOTO" file-category="PHOTO" accept="image/*,.pdf,.xlsx,.xls"
            @uploaded="attachmentRefreshKey++"
            @queue-change="attachmentQueue = { pending: $event.pending, failed: $event.failed }" />
          <!--
            M-8 (2026-08-20): 禁用原因此前只在按钮 title 里说 (hover 才出现), 触屏设备等于没有提示。
            这里把同一份 receiptBlockReason 显式渲染出来 —— 一处来源, 不会与按钮的判据漂开。
          -->
          <p v-if="receiptBlockReason" class="receipt-block-hint" role="alert">
            <el-icon><WarningFilled /></el-icon>
            <span>{{ receiptBlockReason }}</span>
          </p>
        </template>
      </template>

      <template #footer>
        <el-button @click="dialogVisible = false">{{ t('warehouse.pendingpurchasereceivingpanel.text_3fd47edce45b') }}</el-button>
        <template v-if="!receipt">
          <!-- M-14: 「仅保存草稿」是可选的中途退出出口, 不是必经之路 -->
          <el-button data-testid="purchase-receive-save" link :disabled="confirming" :loading="submitting" @click="createReceipt">{{ t('warehouse.pendingpurchasereceivingpanel.text_232bdad3b1f6') }}</el-button>
          <el-button type="primary" :loading="confirming" :disabled="!!createBlockReason"
                :title="createBlockReason || undefined"
                @click="createAndConfirmReceipt">{{ t('warehouse.pendingpurchasereceivingpanel.text_36b5983ac355') }}</el-button>
        </template>
        <template v-else-if="receipt.status === 'DRAFT'">
          <!-- M-15: 建错的草稿不再是死胡同, 可以作废后重新收货 -->
          <el-button type="danger" link :loading="cancelling" :disabled="confirming" @click="cancelDraftReceipt">{{ t('warehouse.pendingpurchasereceivingpanel.text_3d3492370d40') }}</el-button>
            <el-button data-testid="purchase-receive-confirm" type="success" :loading="confirming"
                :disabled="!!receiptBlockReason" :title="receiptBlockReason || undefined"
                @click="updateAndConfirmReceipt">{{ t('warehouse.pendingpurchasereceivingpanel.text_36b5983ac355') }}</el-button>
        </template>
      </template>
    </el-dialog>

    <el-dialog
      v-model="arrivalDialogVisible"
      :title="t('warehouse.pendingpurchasereceivingpanel.message_2767ac1c7689', { value1: String(selectedArrivalTask?.sourceNumber || '') })"
      width="min(760px, calc(100vw - 32px))"
      :close-on-click-modal="false"
    >
      <template v-if="selectedArrivalTask">
        <el-alert
          type="info"
          :closable="false"
          show-icon
          :title="t('warehouse.pendingpurchasereceivingpanel.title_192cbfda0c7f')"
        />
        <el-descriptions :column="2" border class="customer-task-context">
          <el-descriptions-item :label="t('warehouse.pendingpurchasereceivingpanel.label_ef8e791a45ca')">{{ selectedArrivalTask.sourceNumber }}</el-descriptions-item>
          <el-descriptions-item :label="t('warehouse.pendingpurchasereceivingpanel.label_13398c19a285')">{{ arrivalReasonLabel(selectedArrivalTask) }}</el-descriptions-item>
          <el-descriptions-item :label="t('warehouse.pendingpurchasereceivingpanel.label_911d6bb9fd90')">{{ selectedArrivalTask.customerName || t('warehouse.pendingpurchasereceivingpanel.text_d2be53d837ba') }}</el-descriptions-item>
          <el-descriptions-item :label="t('warehouse.pendingpurchasereceivingpanel.label_26b31ccc8041')">{{ arrivalOwnershipLabel(selectedArrivalTask) }}</el-descriptions-item>
          <el-descriptions-item :label="t('warehouse.pendingpurchasereceivingpanel.label_b97972ddb778')">{{ expectedArrival(selectedArrivalTask) }}</el-descriptions-item>
        </el-descriptions>
        <el-form label-width="112px" class="receive-form">
          <el-form-item :label="t('warehouse.pendingpurchasereceivingpanel.label_fcc6b7d90d73')" required>
            <el-select v-model="arrivalForm.materialTypeId" filterable :placeholder="t('warehouse.pendingpurchasereceivingpanel.placeholder_991b791e12bf')" style="width: 100%" @change="onArrivalMaterialChange">
              <el-option
                v-for="material in materialOptions"
                :key="material.id"
                :label="`${material.name} (${material.code || t('warehouse.pendingpurchasereceivingpanel.text_c9b09ed0e611')})`"
                :value="material.id"
              />
            </el-select>
          </el-form-item>
          <el-row :gutter="12">
            <el-col :span="12">
              <el-form-item :label="t('warehouse.pendingpurchasereceivingpanel.label_885e8b8750b6')" required>
                <el-input-number v-model="arrivalForm.receivedQuantity" :min="0.01" :precision="2" :controls="false" style="width: 100%" />
                <span class="unit-suffix">{{ localizedUnit(arrivalForm.unit) || t('warehouse.pendingpurchasereceivingpanel.text_ec978b4daaaa') }}</span>
              </el-form-item>
            </el-col>
            <el-col :span="12">
              <el-form-item :label="t('warehouse.pendingpurchasereceivingpanel.label_f1cf819c956d')" required>
                <el-select v-model="arrivalForm.warehouseId" filterable :placeholder="t('warehouse.pendingpurchasereceivingpanel.placeholder_cf2c462fe3d8')" style="width: 100%">
                  <el-option
                    v-for="warehouse in warehouseOptions"
                    :key="warehouse.id"
                    :label="`${warehouse.name} (${warehouse.code})`"
                    :value="warehouse.id"
                  />
                </el-select>
              </el-form-item>
            </el-col>
          </el-row>
          <el-row :gutter="12">
            <el-col :span="12"><el-form-item :label="t('warehouse.pendingpurchasereceivingpanel.label_5f7ee6022bd9')"><el-date-picker v-model="arrivalForm.productionDate" type="date" value-format="YYYY-MM-DD" style="width:100%" /></el-form-item></el-col>
            <el-col :span="12"><el-form-item :label="t('warehouse.pendingpurchasereceivingpanel.label_7589d263a38d')"><el-date-picker v-model="arrivalForm.expireDate" type="date" value-format="YYYY-MM-DD" style="width:100%" /></el-form-item></el-col>
          </el-row>
          <template v-if="expiredDays(arrivalForm.expireDate, new Date()) > 0">
            <p class="expired-hint" data-testid="arrivalForm-expired-hint">{{ expiredHint(arrivalForm.expireDate, new Date()) }}</p>
            <el-form-item :label="t('warehouse.pendingpurchasereceivingpanel.label_3e627bd06eff')" :error="arrivalExpiredErr" required>
              <el-select v-model="arrivalForm.expiredReason" filterable allow-create default-first-option :placeholder="t('warehouse.pendingpurchasereceivingpanel.placeholder_706968e9dd7f')" style="width: 100%" data-testid="arrivalForm-expired-reason">
                <el-option v-for="key in expiredReasonKeys" :key="key" :label="t(key)" :value="zh(key)" />
              </el-select>
            </el-form-item>
          </template>
          <el-form-item :label="t('warehouse.pendingpurchasereceivingpanel.label_160ed1ca9f14')"><el-input v-model="arrivalForm.externalBatchNumber" maxlength="100" /></el-form-item>
          <el-form-item :label="t('warehouse.pendingpurchasereceivingpanel.label_a9d0edf1196c')"><el-input v-model="arrivalForm.contractNumber" maxlength="100" /></el-form-item>
          <el-row :gutter="12">
            <el-col :span="12"><el-form-item :label="t('warehouse.pendingpurchasereceivingpanel.label_3b1242372913')"><el-input v-model="arrivalForm.factoryNumber" maxlength="100" /></el-form-item></el-col>
            <el-col :span="12"><el-form-item :label="t('warehouse.pendingpurchasereceivingpanel.label_bcd81d712b77')"><el-input-number v-model="arrivalForm.boxCount" :min="0" :precision="0" :controls="false" style="width:100%" /></el-form-item></el-col>
          </el-row>
          <el-form-item :label="t('warehouse.pendingpurchasereceivingpanel.label_f4807f3dc756')"><el-input v-model="arrivalForm.originPlace" maxlength="200" /></el-form-item>
          <el-form-item :label="t('warehouse.pendingpurchasereceivingpanel.label_daede9881787')"><el-input v-model="arrivalForm.notes" type="textarea" :rows="2" maxlength="500" /></el-form-item>
          <el-form-item :label="t('warehouse.pendingpurchasereceivingpanel.label_6b0607d22a1a')">
            <el-radio-group v-model="arrivalForm.completeNotice">
              <el-radio-button :value="true">{{ t('warehouse.pendingpurchasereceivingpanel.text_ddde8bc2eca0') }}</el-radio-button>
              <el-radio-button :value="false">{{ t('warehouse.pendingpurchasereceivingpanel.text_64383803c074') }}</el-radio-button>
            </el-radio-group>
          </el-form-item>
        </el-form>
      </template>
      <template #footer>
        <el-button @click="arrivalDialogVisible = false">{{ t('warehouse.pendingpurchasereceivingpanel.text_3fd47edce45b') }}</el-button>
        <el-button type="success" :loading="arrivalConfirming" @click="confirmArrivalReceipt">{{ t('warehouse.pendingpurchasereceivingpanel.text_f1f3965f6080') }}</el-button>
      </template>
    </el-dialog>

    <el-dialog
      v-model="closeDialogVisible"
      :title="t('warehouse.pendingpurchasereceivingpanel.message_cebbb7bbc9c6', { value1: String(selectedCloseTask?.orderNumber || '') })"
      width="min(760px, calc(100vw - 32px))"
      :close-on-click-modal="false"
    >
      <template v-if="selectedCloseTask">
        <el-alert
          type="warning"
          :closable="false"
          show-icon
          :title="t('warehouse.pendingpurchasereceivingpanel.title_9d2a639f38a3')"
          :description="t('warehouse.pendingpurchasereceivingpanel.description_27934c303d79')"
        />
        <el-descriptions :column="2" border class="short-close-context">
          <el-descriptions-item :label="t('warehouse.pendingpurchasereceivingpanel.label_0e1e9a37fb35')">{{ selectedCloseTask.orderNumber }}</el-descriptions-item>
          <el-descriptions-item :label="t('warehouse.pendingpurchasereceivingpanel.label_033ed5945254')">{{ selectedCloseTask.supplierName || selectedCloseTask.supplierId }}</el-descriptions-item>
          <el-descriptions-item :label="t('warehouse.pendingpurchasereceivingpanel.label_19a908ffd1ae')">{{ plannedQuantity(selectedCloseTask) }}</el-descriptions-item>
          <el-descriptions-item :label="t('warehouse.pendingpurchasereceivingpanel.label_b996e89ae522')">{{ receivedQuantity(selectedCloseTask) }}</el-descriptions-item>
          <el-descriptions-item :label="t('warehouse.pendingpurchasereceivingpanel.label_2780febb2832')" :span="2">
            <strong class="shortfall-value">{{ remainingQuantity(selectedCloseTask) }}</strong>
          </el-descriptions-item>
        </el-descriptions>
        <el-table :data="selectedCloseTask.items" border class="short-close-lines">
          <el-table-column prop="materialName" :label="t('warehouse.pendingpurchasereceivingpanel.label_6446454e8e36')" min-width="220" />
          <el-table-column :label="t('warehouse.pendingpurchasereceivingpanel.label_0f6b1949b093')" width="130">
            <template #default="{ row }">{{ fmtQty(row.orderedQuantity) }}{{ localizedUnit(row.unit) }}</template>
          </el-table-column>
          <el-table-column :label="t('warehouse.pendingpurchasereceivingpanel.label_d56a511f498f')" width="130">
            <template #default="{ row }">{{ fmtQty(row.receivedQuantity) }}{{ localizedUnit(row.unit) }}</template>
          </el-table-column>
          <el-table-column :label="t('warehouse.pendingpurchasereceivingpanel.label_38ef496a2b55')" width="130">
            <template #default="{ row }"><strong>{{ fmtQty(shortfallForItem(row)) }}{{ localizedUnit(row.unit) }}</strong></template>
          </el-table-column>
        </el-table>
        <el-form label-width="110px" class="short-close-form">
          <el-form-item :label="t('warehouse.pendingpurchasereceivingpanel.label_56ab35a1d421')" required>
            <el-select v-model="closeForm.reasonCode" :placeholder="t('warehouse.pendingpurchasereceivingpanel.placeholder_1654ec1d7d00')" style="width: 100%">
              <el-option
                v-for="option in closeReasonOptions"
                :key="option.value"
                :label="option.label"
                :value="option.value"
              />
            </el-select>
          </el-form-item>
          <el-form-item :label="t('warehouse.pendingpurchasereceivingpanel.label_6f3ebd2d3e87')" :required="closeForm.reasonCode === 'OTHER'">
            <el-input
              v-model="closeForm.notes"
              type="textarea"
              :rows="3"
              maxlength="500"
              show-word-limit
              :placeholder="t('warehouse.pendingpurchasereceivingpanel.placeholder_6cff4fd6badc')"
            />
          </el-form-item>
        </el-form>
      </template>
      <template #footer>
        <el-button :disabled="closingTask" @click="closeDialogVisible = false">{{ t('warehouse.pendingpurchasereceivingpanel.text_2cd0f3be8738') }}</el-button>
        <el-button type="danger" :loading="closingTask" @click="submitShortClose">
          {{ t('warehouse.pendingpurchasereceivingpanel.text_f3295933bd45') }}
        </el-button>
      </template>
    </el-dialog>

    <el-dialog
      v-model="customerDialogVisible"
      :title="t('warehouse.pendingpurchasereceivingpanel.message_db220c7891ce', { value1: String(selectedCustomerTask?.salesOrderNo || '') })"
      width="min(820px, calc(100vw - 32px))"
      :close-on-click-modal="false"
    >
      <template v-if="selectedCustomerTask && selectedCustomerLine">
        <el-alert
          type="warning"
          :closable="false"
          show-icon
          :title="t('warehouse.pendingpurchasereceivingpanel.title_144c61326068')"
        />
        <el-descriptions :column="2" border class="customer-task-context">
          <el-descriptions-item :label="t('warehouse.pendingpurchasereceivingpanel.label_a488e93d69cc')">{{ t('warehouse.pendingpurchasereceivingpanel.text_4478d9d5afd5') }}</el-descriptions-item>
          <el-descriptions-item :label="t('warehouse.pendingpurchasereceivingpanel.label_68bd4b5a1bf2')">{{ selectedCustomerTask.salesOrderNo }}</el-descriptions-item>
          <el-descriptions-item :label="t('warehouse.pendingpurchasereceivingpanel.label_ad4af312dbc2')">{{ selectedCustomerTask.customerName }}</el-descriptions-item>
          <el-descriptions-item :label="t('warehouse.pendingpurchasereceivingpanel.label_26b31ccc8041')">{{ t('warehouse.pendingpurchasereceivingpanel.text_0c5f3f6ccd45') }}</el-descriptions-item>
          <el-descriptions-item :label="t('warehouse.pendingpurchasereceivingpanel.label_6446454e8e36')">{{ selectedCustomerLine.materialName }}</el-descriptions-item>
          <el-descriptions-item :label="t('warehouse.pendingpurchasereceivingpanel.label_0f3f56c19ccd')">{{ taskWarehouse(selectedCustomerTask) }}</el-descriptions-item>
          <el-descriptions-item :label="t('warehouse.pendingpurchasereceivingpanel.label_a433acb2fcb5')">{{ fmtQty(selectedCustomerLine.orderedQuantity) }}{{ localizedUnit(selectedCustomerLine.unit) }}</el-descriptions-item>
          <el-descriptions-item :label="t('warehouse.pendingpurchasereceivingpanel.label_b5a4d6618a16')">
            {{ fmtQty(selectedCustomerLine.receivedQuantity) }}{{ localizedUnit(selectedCustomerLine.unit) }} /
            {{ fmtQty(selectedCustomerLine.remainingReceivableQuantity) }}{{ localizedUnit(selectedCustomerLine.unit) }}
          </el-descriptions-item>
        </el-descriptions>

        <el-form label-width="112px" class="receive-form">
          <el-form-item :label="t('warehouse.pendingpurchasereceivingpanel.label_885e8b8750b6')" required>
            <el-input-number
              v-model="customerForm.receivedQuantity"
              :min="0.0001"
              :max="Number(selectedCustomerLine.remainingReceivableQuantity)"
              :precision="4"
              :controls="false"
              style="width: 220px"
            />
            <span class="unit-suffix">{{ localizedUnit(selectedCustomerLine.unit) }}</span>
            <span class="quantity-limit">{{ t('warehouse.pendingpurchasereceivingpanel.text_89e1ff33ec9c') }} {{ fmtQty(selectedCustomerLine.remainingReceivableQuantity) }}{{ localizedUnit(selectedCustomerLine.unit) }}</span>
          </el-form-item>
          <el-form-item :label="t('warehouse.pendingpurchasereceivingpanel.label_c253b2d509e0')">
            <el-input v-model="customerForm.externalBatchNumber" maxlength="100" :placeholder="t('warehouse.pendingpurchasereceivingpanel.placeholder_01cfb824501b')" />
          </el-form-item>
          <!-- 与采购收货同一套可追溯字段, 客户台账不区分来料是买的还是客户送的 -->
          <el-form-item :label="t('warehouse.pendingpurchasereceivingpanel.label_a9d0edf1196c')">
            <el-input v-model="customerForm.contractNumber" maxlength="100" :placeholder="t('warehouse.pendingpurchasereceivingpanel.placeholder_51865d825991')" />
          </el-form-item>
          <el-row :gutter="12">
            <el-col :span="12">
              <el-form-item :label="t('warehouse.pendingpurchasereceivingpanel.label_3b1242372913')">
                <el-select
                  v-model="customerForm.factoryNumber"
                  filterable
                  allow-create
                  clearable
                  default-first-option
                  :placeholder="t('warehouse.pendingpurchasereceivingpanel.placeholder_2af8421c9449')"
                  style="width: 100%"
                  @change="onCustomerFactoryNumberChange"
                >
                  <el-option
                    v-for="m in manufacturerOptions"
                    :key="m.code"
                    :label="`${m.code}${m.name ? ' ' + m.name : ''}`"
                    :value="m.code"
                  />
                </el-select>
              </el-form-item>
            </el-col>
            <el-col :span="12">
              <el-form-item :label="t('warehouse.pendingpurchasereceivingpanel.label_bcd81d712b77')">
                <el-input-number v-model="customerForm.boxCount" :min="0" :precision="0" :controls="false" style="width: 100%" />
              </el-form-item>
            </el-col>
          </el-row>
          <el-row :gutter="12">
            <el-col :span="12"><el-form-item :label="t('warehouse.pendingpurchasereceivingpanel.label_5f7ee6022bd9')"><el-date-picker v-model="customerForm.productionDate" type="date" value-format="YYYY-MM-DD" style="width: 100%" /></el-form-item></el-col>
            <el-col :span="12"><el-form-item :label="t('warehouse.pendingpurchasereceivingpanel.label_7589d263a38d')"><el-date-picker v-model="customerForm.expireDate" type="date" value-format="YYYY-MM-DD" style="width: 100%" /></el-form-item></el-col>
          </el-row>
          <template v-if="expiredDays(customerForm.expireDate, new Date()) > 0">
            <p class="expired-hint" data-testid="customerForm-expired-hint">{{ expiredHint(customerForm.expireDate, new Date()) }}</p>
            <el-form-item :label="t('warehouse.pendingpurchasereceivingpanel.label_3e627bd06eff')" :error="customerExpiredErr" required>
              <el-select v-model="customerForm.expiredReason" filterable allow-create default-first-option :placeholder="t('warehouse.pendingpurchasereceivingpanel.placeholder_706968e9dd7f')" style="width: 100%" data-testid="customerForm-expired-reason">
                <el-option v-for="key in expiredReasonKeys" :key="key" :label="t(key)" :value="zh(key)" />
              </el-select>
            </el-form-item>
          </template>
          <el-form-item :label="t('warehouse.pendingpurchasereceivingpanel.label_f4807f3dc756')"><el-input v-model="customerForm.originPlace" maxlength="200" /></el-form-item>
          <el-form-item :label="t('warehouse.pendingpurchasereceivingpanel.label_daede9881787')"><el-input v-model="customerForm.notes" type="textarea" :rows="2" maxlength="500" /></el-form-item>
        </el-form>

        <el-divider content-position="left">{{ t('warehouse.pendingpurchasereceivingpanel.text_435eec1873f7') }}</el-divider>
        <AttachmentList entity-type="CUSTOMER_SUPPLIED_RECEIPT" :entity-id="selectedCustomerTask.taskId" :factory-id="factoryId"
          :refresh-key="customerAttachmentRefreshKey" :empty-text="t('warehouse.pendingpurchasereceivingpanel.empty_text_17ec0784885a')" />
        <AttachmentDropZone v-if="canWrite" entity-type="CUSTOMER_SUPPLIED_RECEIPT" :entity-id="selectedCustomerTask.taskId" :factory-id="factoryId"
          business-tag="RECEIVE_PHOTO" file-category="PHOTO" accept="image/*,.pdf,.xlsx,.xls"
          @uploaded="customerAttachmentRefreshKey++"
          @queue-change="customerAttachmentQueue = { pending: $event.pending, failed: $event.failed }" />
      </template>

      <template #footer>
        <el-button @click="customerDialogVisible = false">{{ t('warehouse.pendingpurchasereceivingpanel.text_3fd47edce45b') }}</el-button>
        <el-button type="success" :loading="customerConfirming" @click="confirmCustomerReceipt">{{ t('warehouse.pendingpurchasereceivingpanel.text_420cd1a45c65') }}</el-button>
      </template>
    </el-dialog>
  </section>
</template>

<style scoped>
.expired-hint { margin: 0 0 6px; color: var(--cs-warning); font-size: var(--cs-type-caption); }
.receiving-task-panel { margin-bottom: 18px; }
.task-heading { display: flex; align-items: flex-start; justify-content: space-between; gap: 16px; margin-bottom: 12px; }
.task-heading h3 { margin: 0 0 4px; font-size: 17px; }
.task-heading p { margin: 0; color: #606266; }
:deep(.pending-receive-row > td.el-table__cell) { background: #fff1f0 !important; }
:deep(.pending-receive-row:hover > td.el-table__cell) { background: #ffe5e3 !important; }
:deep(.pending-receive-row--focused > td.el-table__cell) { box-shadow: inset 0 2px #d93025, inset 0 -2px #d93025; }
.overdue { color: #b42318; font-weight: 700; }
.receive-form { margin-top: 16px; }
.unit-suffix { margin-left: 8px; color: #606266; }
.receipt-lines { margin: 12px 0; }
.task-actions { display: flex; align-items: center; gap: 4px; }
.short-close-context { margin-top: 12px; }
.short-close-lines { margin-top: 12px; }
.short-close-form { margin-top: 16px; }
.shortfall-value { color: #b42318; }
.customer-task-context { margin-top: 12px; }
.quantity-limit { margin-left: 12px; color: #606266; font-size: 12px; }
/* M-8: 禁用原因不再只靠 hover title, 在按钮上方常驻可见 */
.receipt-block-hint {
  display: flex;
  align-items: center;
  gap: 6px;
  margin: 10px 0 0;
  padding: 8px 10px;
  background: #fdf6ec;
  border: 1px solid #f5dab1;
  border-radius: 4px;
  color: #b88230;
  font-size: 13px;
}
.receipt-block-hint .el-icon { color: #e6a23c; flex-shrink: 0; }
.required-field-label { font-weight: 600; }
.required-marker { color: #f56c6c; margin-right: 2px; }
.draft-editable-hint { margin: 4px 0 12px; color: #606266; font-size: 12px; }
@media (max-width: 720px) {
  .task-heading { flex-direction: column; }
  :deep(.el-dialog__body) { padding: 12px; overflow-x: auto; }
}
</style>
