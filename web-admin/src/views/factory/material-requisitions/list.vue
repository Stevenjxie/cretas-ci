<script setup lang="ts">
import { ListColumnSelector, useBusinessTableColumns } from '@/components/list';
import { CompatAlert, CompatButton, CompatDescriptions, CompatDescriptionsItem, CompatDialog, CompatForm, CompatFormItem, CompatInput, CompatInputNumber, CompatOption, CompatPagination, CompatSelect, CompatTable, CompatTableColumn, CompatTag } from '@/components/compat';
import { useCompatMessages } from '@/components/compat/messages';
const { ElMessage, ElMessageBox } = useCompatMessages();
import { useT } from '@/i18n-pilot/useT';
const { t } = useT();

import { computed, onMounted, ref } from 'vue';
import { deriveByShare } from '@/views/system/product-processes/workflow/workflowInputShare';
import { useRouter } from 'vue-router';

import { useNativeDemoAdapters } from '@/demo/f006NativeBridge';
import { createNativeProductionAdapters } from '@/demo/nativeProductionSteps';
import { showSingletonNotification } from '@/utils/singletonNotification';
import { Plus, Refresh, View, Tickets, Printer } from '@element-plus/icons-vue';
import request, { get, post, put } from '@/api/request';
import { useAuthStore } from '@/store/modules/auth';
import { usePermissionStore } from '@/store/modules/permission';
import {
  RAW_WORKFLOW_OWNER_ANCHOR_LABEL,
  isRawWorkflowOwnerAnchorName,
} from '@/constants/rawWorkflowOwnerAnchor';
import { handleCatchError } from '@/utils/errorToast';
import ListEmptyExplain from '@/components/common/ListEmptyExplain.vue';
import { loadErrorText } from '@/utils/listEmptyState';
import { listWarehouses } from '@/api/factoryWarehouse';
import {
  auxAutoCalcNoteFor,
  auxRatioMapFromItems,
  deriveAuxiliaryQty,
  hasPickableAuxiliaryRows,
  rawPickedTotalKg,
  splitZeroQtyRows,
} from './confirmPickingAuxDerive';

interface RequisitionItem {
  id: string;
  materialTypeId?: string | null;
  materialName?: string | null;
  materialCategory?: string | null;
  requiredQty?: number | string | null;
  /** 主原料份额(%), 建单时抄自计划钉住的工艺修订端口; null=按实际领用。 */
  inputShareRatio?: number | null;
  pickedQty?: number | string | null;
  issuedQty?: number | string | null;
  consumedQty?: number | string | null;
  wastageQty?: number | string | null;
  returnedQty?: number | string | null;
  unit?: string | null;
  // 缺陷 47 (owner 2026-09-02 裁定「它没有所谓的库存一说」): 生成需求单那一刻
  // RawMaterialType.selfSupplied 的快照。true = 冰水/水/蒸汽/现场自制高汤等配方
  // 提醒行 —— 不强制填数量、不查库存、不因库存不足拦截。
  selfSupplied?: boolean | null;
  /**
   * 辅料配比 (g / kg 投入主料), 只有详情接口给、不落库: 后端按建单同一份 BOM 调料表现算。
   * 工艺保密且调用者无完整查看权时不给 (字段缺失), 见 Requisition.auxiliaryAutoCalc。
   */
  dosagePerKgG?: number | string | null;
}

/** 详情接口的「辅料能不能自动算」: 有配比 / 没有可用配比 / 工艺保密不给配比 / 读配比出错 (详情照常)。 */
type AuxAutoCalcStatus = 'AVAILABLE' | 'NO_RATIO' | 'PROCESS_SECRET' | 'UNAVAILABLE';

interface Requisition {
  id: string;
  requisitionNo: string;
  status: string;
  productionPlanId?: string | null;
  productionPlanNumber?: string | null;
  productName?: string | null;
  sourceWarehouseId?: string | null;
  targetWarehouseId?: string | null;
  requiredDate?: string | null;
  requestedByName?: string | null;
  createdAt?: string | null;
  remarks?: string | null;
  items?: RequisitionItem[];
  auxiliaryAutoCalc?: AuxAutoCalcStatus | null;
}

interface ClosePreviewRow extends RequisitionItem {
  wastageInput: number;
  previewReturnQty: number;
}

/** 生产计划下拉选项 (仅未完结计划: 待执行/进行中/待处理/暂停) — Rule 1 防呆: 不让仓管手填 UUID。 */
interface PlanOption {
  id: string;
  planNumber?: string | null;
  productName?: string | null;
  plannedDate?: string | null;
  statusDisplayName?: string | null;
}

const router = useRouter();
const authStore = useAuthStore();
const permissionStore = usePermissionStore();
const factoryId = computed(() => authStore.factoryId);
const canWrite = computed(() => permissionStore.canWrite('production'));
useNativeDemoAdapters('material-requisitions-native-demo', createNativeProductionAdapters({
  canWrite: () => canWrite.value,
}, ['material-requisition']));
// 备料 / 确认领料 / 调拨也是仓管的活 (D-S315-03, 后端同样只放这三个动作); 其它按钮仍按 canWrite。
const canPick = computed(() => permissionStore.canWrite('production') || permissionStore.canWrite('warehouse'));

const loading = ref(false);
const loadError = ref('');
const submitting = ref(false);
const tableData = ref<Requisition[]>([]);
const pagination = ref({ page: 1, size: 10, total: 0 });
const statusFilter = ref('');

const createDialogVisible = ref(false);
// plannedRawInputKg: 可选。留空 = 沿用旧行为(辅料/包材需求量留空「按实际领用」)。
// 早上定产量 → 人据此决定这批领多少原料 → 这里就是那个数字的落点(owner 2026-09-01 拍板),
// 不是能反推的主数据, ⛔ 不预填、不猜。
const createForm = ref<{ productionPlanId: string; plannedRawInputKg: number | null }>({
  productionPlanId: '',
  plannedRawInputKg: null,
});
const planOptions = ref<PlanOption[]>([]);
const planOptionsLoading = ref(false);

// 生产计划 id → { planNumber, productName, plannedDate } 解析缓存, 供表格/详情把裸 GUID 转人话展示。
const planCache = ref<Record<string, { planNumber?: string | null; productName?: string | null; plannedDate?: string | null }>>({});
// 仓库 id → 仓库真名 (来自 factory/warehouses, DB 名权威, 非硬编码)。
const warehouseNameMap = ref<Record<string, string>>({});

const detailDialogVisible = ref(false);
const detailData = ref<Requisition | null>(null);

const closeDialogVisible = ref(false);
const closeTarget = ref<Requisition | null>(null);
const closeRows = ref<ClosePreviewRow[]>([]);

interface ConfirmPickRow extends RequisitionItem {
  // null = 「用量待定」行留空待仓管称重录入 (见 prepareConfirmDialog); 不是 0。
  pickedInput: number | null;
  // true = 辅料行命中了 BOM 调料配方的 dosagePerKgG 比例, 由 RAW 合计自动推算
  // (owner 2026-09-02 拍板)。false/undefined = 没有比例数据, 维持人工填 (老行为)。
  autoLocked?: boolean;
  // true = 用户手改过这一行的自动计算值 —— 之后 recalc 不再覆盖它, 直到点
  // 「恢复自动计算」重置 (owner 卡点②: 现场多放了盐是真实的, 不能被静默吃掉)。
  // 主料份额推算 (a) 复用同一个标记: RAW 行手填过就不再被份额推算覆盖 (⛔ 不留第二套标记)。
  manuallyTouched?: boolean;
}

/**
 * owner 2026-09-02: 「填入第一个原料 30 吨, 第二个它会自动跳出 70 吨」。
 * 只在**原料**行之间推; 自备料行不参与 (它没有领用量, 既不被推也不当基准);
 * 手填过 (manuallyTouched) 的行不覆盖。份额来自 item.inputShareRatio (工艺端口冻结值)。
 * 调用顺序固定为 RAW 份额 → recalcAuxRows: 一次填数, 其余主料和辅料全部跳出来。
 */
function autoFillPickedByShare(changed: ConfirmPickRow): void {
  const raws = confirmRows.value.filter((r) => (r.materialCategory ?? 'RAW') === 'RAW' && !isSelfSupplied(r));
  const derived = deriveByShare(raws.map((r) => ({ id: r.id, share: r.inputShareRatio ?? null })), changed.id, changed.pickedInput);
  if (derived.size === 0) return;
  for (const r of raws) {
    if (r.id === changed.id || !derived.has(r.id)) continue;
    if (r.pickedInput != null && r.manuallyTouched) continue;
    r.pickedInput = derived.get(r.id) ?? null;
    r.manuallyTouched = false;
  }
}
const confirmDialogVisible = ref(false);
const confirmTarget = ref<Requisition | null>(null);
const confirmRows = ref<ConfirmPickRow[]>([]);
// 物料id(materialTypeId) → dosagePerKgG(g/kg投入) —— 来自领料单详情的辅料行 (后端按建单同一份
// BOM 调料表现算), 供辅料行实时推算。见 prepareConfirmDialog / recalcAuxRows。
const auxRatioMap = ref<Record<string, number>>({});
// 辅料不能自动算时的说明 (保密 / 没配比 / 读取出错; 提示, 不是错误); 能算或没有辅料行时为空串不显示。
const auxAutoCalcNote = ref('');
// 只有后端明确给了配比 (AVAILABLE) 时, 总说明才说「辅料自动计算，无需手填」(独立审查 #1558 L3)。
const auxAutoCalcAvailable = ref(false);

// 取消原因: 标准选项 (Rule 3 防呆 — 自由文本改约束选择), 选"其他"才显文本框。
const CANCEL_REASON_OPTIONS = ['计划取消', '需求变更', '重复单据', '数量错误', '其他'] as const;
const cancelDialogVisible = ref(false);
const cancelTarget = ref<Requisition | null>(null);
const cancelForm = ref({ reason: '', otherReason: '' });

const statusMap: Record<string, { text: string; type: 'info' | 'warning' | 'success' | 'danger' | '' }> = {
  PENDING: { get text() { return t('factory.material_requisitions_list.display_3ad431ab7210'); }, type: 'warning' },
  PICKING: { get text() { return t('factory.material_requisitions_list.display_10728add2f1c'); }, type: 'warning' },
  TRANSFERRED: { get text() { return t('factory.material_requisitions_list.display_6a1dfa028f91'); }, type: '' },
  ISSUED: { get text() { return t('factory.material_requisitions_list.display_ce5b2e0c1dad'); }, type: 'success' },
  IN_USE: { get text() { return t('factory.material_requisitions_list.display_efc42eb363bc'); }, type: 'success' },
  CLOSED: { get text() { return t('factory.material_requisitions_list.display_52ceca523b45'); }, type: 'info' },
  CANCELLED: { get text() { return t('factory.material_requisitions_list.display_a37778f17c5f'); }, type: 'danger' },
};

// Fool-proof-design display fix: 详情弹窗类别列之前直显后端原始枚举 (RAW/AUXILIARY/PACKAGING/
// SEMI_FINISHED, 对应 FactoryMaterialRequisitionItem.MaterialCategory), 仓管员看不懂英文缩写。
const MATERIAL_CATEGORY_LABELS: Record<string, string> = {
  RAW: t('factory.material_requisitions_list.display_e63280c7ebcc'),
  AUXILIARY: t('factory.material_requisitions_list.display_5c1f8bc4209c'),
  PACKAGING: t('factory.material_requisitions_list.display_9462867e7d5b'),
  SEMI_FINISHED: t('factory.material_requisitions_list.display_763f1c2543bd'),
};
function materialCategoryLabel(category?: string | null): string {
  if (!category) return '-';
  return MATERIAL_CATEGORY_LABELS[category] || category;
}

onMounted(() => {
  loadData();
  loadWarehouseNames();
});

// 仓库真名解析 (Rule 2 防呆: 上下文带身份信息, 不显裸 ID)。
async function loadWarehouseNames() {
  if (!factoryId.value) return;
  try {
    const res = await listWarehouses(factoryId.value);
    if (res.success) {
      const map: Record<string, string> = {};
      (res.data || []).forEach((w) => {
        map[w.id] = w.name;
      });
      warehouseNameMap.value = map;
    }
  } catch {
    // best-effort: 展示回退到裸 ID, 不阻塞主流程
  }
}

function warehouseName(id?: string | null): string {
  if (!id) return '-';
  return warehouseNameMap.value[id] || id;
}

// 生产计划下拉 (Rule 1 防呆: 不让仓管手填 UUID) — 只取未完结计划。
async function loadPlanOptions() {
  if (!factoryId.value) return;
  planOptionsLoading.value = true;
  try {
    const openStatuses = ['PLANNED', 'PENDING', 'IN_PROGRESS', 'PAUSED'];
    const results = await Promise.all(
      openStatuses.map((status) =>
        get<PlanOption[]>(`/${factoryId.value}/production-plans/status/${status}`)
          .catch(() => ({ success: false, data: [] as PlanOption[], message: '' })),
      ),
    );
    const merged: PlanOption[] = [];
    for (const res of results) {
      if (res.success && Array.isArray(res.data)) merged.push(...(res.data as PlanOption[]));
    }
    const seen = new Set<string>();
    const deduped = merged.filter((p) => {
      if (!p.id || seen.has(p.id)) return false;
      seen.add(p.id);
      return true;
    });
    deduped.sort((a, b) => String(b.plannedDate || '').localeCompare(String(a.plannedDate || '')));
    planOptions.value = deduped;
    // 顺手回填缓存, 表格/详情不用再单独请求
    deduped.forEach((p) => {
      planCache.value[p.id] = { planNumber: p.planNumber, productName: p.productName, plannedDate: p.plannedDate };
    });
  } catch (e) {
    handleCatchError(e, t('factory.material_requisitions_list.display_f9107ac8994c'));
  } finally {
    planOptionsLoading.value = false;
  }
}

function planLabel(planId?: string | null): string {
  if (!planId) return '-';
  const cached = planCache.value[planId];
  if (cached) {
    // 2026-08-28 实拍(f006 真实客户): 这一列曾显示成
    //   PLAN-1787108510261-C307CE6E · __RAW_WORKFLOW_OWNER__RMT_b25ab8b6-…
    // 那不是产品名, 是后端为「多产出计划」建的 inactive 内部锚点(见常量文件的说明)。
    // 后端那段代码的注释写着「前端产品目录会过滤 RAW_MATERIAL」—— 产品目录确实过滤了,
    // 这一处没有。⇒ 机制在, 这个消费端没接上。
    const productLabel = isRawWorkflowOwnerAnchorName(cached.productName)
      ? RAW_WORKFLOW_OWNER_ANCHOR_LABEL
      : cached.productName;
    const parts = [cached.planNumber, productLabel].filter(Boolean);
    if (parts.length > 0) return parts.join(' · ');
  }
  return t('factory.material_requisitions_list.display_db5715c101ca');
}

function toNumber(value: number | string | null | undefined): number {
  if (value === null || value === undefined || value === '') return 0;
  const n = Number(value);
  return Number.isFinite(n) ? n : 0;
}

function qty(value: number | string | null | undefined): string {
  return toNumber(value).toFixed(3).replace(/\.?0+$/, '');
}

/**
 * 「用量待定」= BOM 里只登记了配方资格、没有参考用量 (原料/辅料在 BOM 中本来就没有数量输入框)。
 * 后端 generateFromPlan 对这类行留 requiredQty=null 而不是拦单; 前端必须把 null 和 0 区分开 ——
 * toNumber(null) 是 0, 直接走 qty() 会印成「0」, 车间照单领 0 就是短料。
 */
function isPendingQty(item: { requiredQty?: number | string | null }): boolean {
  return item.requiredQty === null || item.requiredQty === undefined || item.requiredQty === '';
}

function requiredQtyLabel(item: { requiredQty?: number | string | null; inputShareRatio?: number | null }): string {
  if (!isPendingQty(item)) return qty(item.requiredQty);
  // 主料带份额: 不再只是一句「按实际领用」—— 告诉仓管填任一原料, 其余会按这个比例跳出来。
  // 份额 0 = 不参与推算(与 deriveByShare / InputShareRatios 同口径), 标签也不能说「按配比 0%」
  return item.inputShareRatio != null && Number(item.inputShareRatio) > 0
    ? t('factory.material_requisitions_list.display_ba38fd473da0', { ratio: Number(item.inputShareRatio) }) : t('factory.material_requisitions_list.display_13f2983859d9');
}

/**
 * 缺陷 47 (owner 2026-09-02 裁定「它没有所谓的库存一说」): 自备料
 * (冰水/水/蒸汽/现场自制高汤等) —— 配方提醒行, 不强制填数量、不查库存、
 * 不因缺库存被拦截。判据只认后端快照 selfSupplied, ⛔ 不猜。
 */
function isSelfSupplied(item: { selfSupplied?: boolean | null }): boolean {
  return item.selfSupplied === true;
}

function calcReturn(row: ClosePreviewRow): number {
  return toNumber(row.issuedQty) - toNumber(row.consumedQty) - toNumber(row.wastageInput);
}

function recalcRow(row: ClosePreviewRow) {
  row.previewReturnQty = calcReturn(row);
}

function formatDateTime(value?: string | null): string {
  return value ? String(value).replace('T', ' ').slice(0, 16) : '-';
}

async function loadData() {
  if (!factoryId.value) return;
  loading.value = true;
  loadError.value = '';
  try {
    const params: Record<string, unknown> = {
      page: pagination.value.page - 1,
      size: pagination.value.size,
    };
    if (statusFilter.value) params.status = statusFilter.value;
    const res = await get(`/${factoryId.value}/material-requisitions`, { params });
    if (res.success) {
      const data = res.data || {};
      tableData.value = data.content || [];
      pagination.value.total = data.totalElements || 0;
      tableData.value.forEach((row) => {
        if (row.productionPlanId) {
          planCache.value[row.productionPlanId] = {
            planNumber: row.productionPlanNumber || t('factory.material_requisitions_list.display_db5715c101ca'),
            productName: row.productName,
          };
        }
      });
    } else {
      tableData.value = [];
      loadError.value = res.message || t('factory.material_requisitions_list.display_42d3a5f28eb7');
    }
  } catch (e) {
    tableData.value = [];
    loadError.value = loadErrorText(e, t('factory.material_requisitions_list.display_42d3a5f28eb7'));
    handleCatchError(e, t('factory.material_requisitions_list.display_42d3a5f28eb7'));
  } finally {
    loading.value = false;
  }
}

function clearStatusFilter() {
  statusFilter.value = '';
  handleStatusChange();
}

function handleStatusChange() {
  pagination.value.page = 1;
  loadData();
}

function handlePageChange(page: number) {
  pagination.value.page = page;
  loadData();
}

function openCreateDialog() {
  createForm.value = { productionPlanId: '', plannedRawInputKg: null };
  createDialogVisible.value = true;
  void loadPlanOptions();
}

async function handleCreate() {
  if (submitting.value) return;
  if (!createForm.value.productionPlanId) {
    ElMessage.warning(t('factory.material_requisitions_list.message_7d9fc983ad6a'));
    return;
  }
  if (createForm.value.plannedRawInputKg !== null && createForm.value.plannedRawInputKg <= 0) {
    ElMessage.warning(t('factory.material_requisitions_list.message_d621df0312b2'));
    return;
  }
  submitting.value = true;
  try {
    const payload = {
      productionPlanId: createForm.value.productionPlanId,
      // 留空不传字段, 而不是传 null —— 与后端「未传 = 沿用旧行为」的判定对齐 (Map.get 缺键 vs 传 null 语义一致, 但显式不传更省一层歧义)。
      ...(createForm.value.plannedRawInputKg !== null ? { plannedRawInputKg: createForm.value.plannedRawInputKg } : {}),
    };
    const res = await post(`/${factoryId.value}/material-requisitions/generate`, payload);
    if (res.success) {
      createDialogVisible.value = false;
      // 调料表读取失败时后端照常出单, 但没有调料行 (seasoningItemsStatus=UNAVAILABLE)。
      // 不能报一句「已生成」了事 —— 看起来会像「这个配方没有调料」, 车间就漏调料。
      const seasoningStatus = (res.data as { seasoningItemsStatus?: string } | undefined)?.seasoningItemsStatus;
      if (seasoningStatus === 'UNAVAILABLE') {
        ElMessage({
          type: 'warning',
          message: t('factory.material_requisitions_list.message_1ffd53e311c0'),
          duration: 0,
          showClose: true,
        });
      } else {
        ElMessage.success(t('factory.material_requisitions_list.message_4d5be10d3ec4'));
      }
      loadData();
    }
  } finally {
    submitting.value = false;
  }
}

async function fetchDetail(row: Requisition): Promise<Requisition | null> {
  const res = await get(`/${factoryId.value}/material-requisitions/${row.id}`);
  return res.success ? res.data as Requisition : null;
}

async function openDetail(row: Requisition) {
  try {
    const data = await fetchDetail(row);
    if (data) {
      detailData.value = data;
      detailDialogVisible.value = true;
      if (data.productionPlanId) {
        planCache.value[data.productionPlanId] = {
          planNumber: data.productionPlanNumber || t('factory.material_requisitions_list.display_db5715c101ca'),
          productName: data.productName,
        };
      }
    }
  } catch (e) {
    handleCatchError(e, t('factory.material_requisitions_list.display_1cf0a42fbde1'));
  }
}

// 领料单打印 (owner ask, 2026-09-01) — 仓管纸质凭据。后端 PrintController:231
// GET /{factoryId}/print/material-requisition/{id} 已验证生产可用 (200,
// application/pdf, ReportLab PDF)，唯独前端没有入口 (形态 B: built, never wired)。
//
// 硬约束 8 台账: 全仓 `responseType: 'blob'` 调用点普查 (grep, 排除纯注释行/测试文件) =
// 28 处 (BEFORE) → 29 处 (AFTER, 本行)。本次镜像
// procurement/orders/list.vue 的 handleDownloadPdf (采购订单「打印」逐行 action,
// key=print-pdf) —— 那是单据级 blob 下载，与本处单张领料单打印语义一致。
// 未发现字面意义上的「批量打印」按钮挂在采购订单列表；production/plans/list.vue
// 才有 productionBatchMode 批量打印，是另一个多选批处理形状，不适配这里的单行动作，
// 未采用。consolidated-material-requisition / batching-sheet 两个后端端点未验证，
// 依 brief 要求不在本次范围内，登记为 follow-up，不构建。
const printingIds = ref<Set<string>>(new Set());
async function handlePrint(row: Requisition) {
  if (!factoryId.value || !row.id) return;
  const id = row.id;
  if (printingIds.value.has(id)) return;
  printingIds.value.add(id);
  try {
    const response = await request.get(
      `/${factoryId.value}/print/material-requisition/${id}`,
      { responseType: 'blob' },
    );
    const blob = new Blob([response.data], { type: 'application/pdf' });
    const url = URL.createObjectURL(blob);
    const link = document.createElement('a');
    link.href = url;
    link.download = `领料单_${row.requisitionNo || id}.pdf`;
    document.body.appendChild(link);
    link.click();
    document.body.removeChild(link);
    URL.revokeObjectURL(url);
    ElMessage.success(t('factory.material_requisitions_list.message_a9efba84a267'));
  } catch (e) {
    console.error('[领料单打印失败]', e);
    ElMessage.error(t('factory.material_requisitions_list.message_e375afc2b11f'));
  } finally {
    printingIds.value.delete(id);
  }
}

async function handleAction(row: Requisition, action: string, confirmMsg: string, successMsg: string) {
  if (submitting.value) return;
  try {
    await ElMessageBox.confirm(confirmMsg, t('factory.material_requisitions_list.message_36f33adaf094'), { type: 'warning' });
    submitting.value = true;
    const res = await put(`/${factoryId.value}/material-requisitions/${row.id}/${action}`, {});
    if (res.success) {
      ElMessage.success(successMsg);
      loadData();
    }
  } catch {
    // user cancelled or interceptor displayed backend error
  } finally {
    submitting.value = false;
  }
}

const handleStartPicking = (row: Requisition) =>
  handleAction(row, 'start-picking', t('factory.material_requisitions_list.display_7b7017c24c3f', { number: row.requisitionNo }), t('factory.material_requisitions_list.display_9bb99ac40210'));

// 物料行摘要 HTML (供调拨/签收富确认弹窗使用) — Rule 2 防呆: 上下文带品名+数量+仓库, 不只给个单号。
//
// 缺陷43 (owner 2026-09-02 演示走查, 同一屏): 11 行里 8 行「× 0kg」占了 73% 篇幅,
// 真正要看的 3 行反而要滚动。⛔ 不删零值行 —— 0 是明确的事实 (#469: 0=这次不领,
// 审计要留痕), 只是不该占主视野。非零行照常逐行列出、排最前; 零值行折进一条可展开
// 摘要。这段 HTML 走 ElMessageBox 的 dangerouslyUseHTMLString, 没有 Vue 事件绑定,
// 折叠交互只能用原生 <details>/<summary> (浏览器原生行为, 不需要 JS)。
function buildItemsSummaryHtml(items: RequisitionItem[], qtyField: 'pickedQty' | 'issuedQty'): string {
  if (items.length === 0) return `<div style="color:var(--cs-muted)">${t('factory.material_requisitions_list.noMaterialLines')}</div>`;
  const rowHtml = (it: RequisitionItem) => {
    const name = it.materialName || it.materialTypeId || '-';
    const amount = qty(it[qtyField] ?? it.pickedQty);
    const unit = it.unit || '';
    return `<div>${name} × ${amount}${unit}</div>`;
  };
  const { nonZero, zero } = splitZeroQtyRows(items, (it) => toNumber(it[qtyField] ?? it.pickedQty));
  const nonZeroHtml = nonZero.map(rowHtml).join('');
  const zeroHtml = zero.length > 0
    ? `<details style="margin-top:4px;color:var(--cs-muted)"><summary style="cursor:pointer">${t('factory.material_requisitions_list.skippedLines', { count: zero.length })}</summary>${zero.map(rowHtml).join('')}</details>`
    : '';
  return `<div style="margin-top:8px;max-height:200px;overflow-y:auto">${nonZeroHtml}${zeroHtml}</div>`;
}

function hasPickedQuantity(items: RequisitionItem[]): boolean {
  return items.some((item) => toNumber(item.pickedQty) > 0);
}

// 辅料自动计算 (owner 2026-09-02 拍板, 逐字引用见 confirmPickingAuxDerive.ts 头部):
// 「原料放最前面填, 辅料基本不用填, 自动计算; 改原料它就重新算。」
//
// 配比来自领料单详情的辅料行 (items[].dosagePerKgG), 后端按建单同一份 BOM 调料表现算
// (FactoryMaterialRequisitionServiceImpl#getDetailForPicking, 口径同 seasoningRequiredQty:
// dosagePerKgG × 投入kg ÷ 1000; COOKING 段不计入调料的老汤不给)。
//
// 🔴 2026-11-10: 这里原来先 GET /production-plans/{id} 拿 productTypeId, 再查 BOM 调料。仓管
// (warehouse_worker / warehouse_manager) 的 production 模块是 none, 两跳都 403, 还弹 sticky 错误
// 「缺少模块 production_plan 的访问权限」, 辅料只能手填。⛔ 不要再从这个弹窗去查生产计划 / BOM ——
// 仓管只读得到领料单。工艺保密且无权时后端不给配比 (auxiliaryAutoCalc=PROCESS_SECRET), 弹窗给一句说明。

// 用 RAW 行的「实际拣货」合计, 实时重算命中比例的辅料行 —— 写路径①(见 PR 说明「AUX 写路径普查」)。
// ⛔ 只接管 materialCategory==='AUXILIARY' 且命中 auxRatioMap 的行: 没有比例数据的辅料 (未在
// BOM 调料表登记) 和 PACKAGING (走的是另一条与 RAW 无关的口径, 没有 dosagePerKgG 这类比例数据,
// 见本文件顶部 import 处的 PR 说明) 维持人工填, 不接管 —— 不编一个没有数据支撑的公式。
function recalcAuxRows() {
  const totalKg = rawPickedTotalKg(confirmRows.value);
  confirmRows.value.forEach((row) => {
    if (row.materialCategory !== 'AUXILIARY') return;
    const ratio = row.materialTypeId ? auxRatioMap.value[row.materialTypeId] : undefined;
    if (ratio === undefined) return;
    row.autoLocked = true;
    // 手改保护 (owner 卡点②): 用户已经动过这一行, recalc 不再覆盖, 直到「恢复自动计算」重置。
    if (row.manuallyTouched) return;
    row.pickedInput = deriveAuxiliaryQty(ratio, totalKg, row.unit);
  });
}

// 输入框 @change —— 写路径②(RAW 行变化触发重算) / 写路径③(用户手改自动计算行, 打上手改标记)。
function handlePickedInputChange(row: ConfirmPickRow) {
  if (row.materialCategory === 'RAW') {
    // 顺序固定: 主料份额先推其余主料 → 再按新的 RAW 合计推辅料 (organizer 2026-09-02)。
    row.manuallyTouched = true;
    autoFillPickedByShare(row);
    recalcAuxRows();
    return;
  }
  if (row.autoLocked) {
    row.manuallyTouched = true;
  }
}

// 「恢复自动计算」—— 写路径④: 清掉手改标记, 立即用当前 RAW 合计重算这一行。
function resetAuxToAuto(row: ConfirmPickRow) {
  row.manuallyTouched = false;
  recalcAuxRows();
}

function prepareConfirmDialog(data: Requisition) {
  confirmTarget.value = data;
  confirmRows.value = (data.items || []).map((item) => {
    const picked = toNumber(item.pickedQty);
    // Prefill: reuse a saved picked quantity; otherwise default to required quantity for quick operator confirmation.
    // 「用量待定」行 (BOM 只登记配方资格、没有参考用量) 没有可预填的数字 —— 留空并强制仓管称重录入,
    // 预填 0 会让人一路点确认, 结果那味料一点也没调拨过去 (客户表格第 45 行的下游)。
    return {
      ...item,
      pickedInput: picked > 0 ? picked : (isPendingQty(item) ? null : toNumber(item.requiredQty)),
      autoLocked: false,
      manuallyTouched: false,
    };
  });
  confirmDialogVisible.value = true;
  if (data.productionPlanId) {
    planCache.value[data.productionPlanId] = {
      planNumber: data.productionPlanNumber || t('factory.material_requisitions_list.display_db5715c101ca'),
      productName: data.productName,
    };
  }
  // 比例随详情一起到 (不再另发请求), 打开即按当前 RAW 合计补算辅料行。
  auxRatioMap.value = auxRatioMapFromItems(data.items || []);
  auxAutoCalcAvailable.value = data.auxiliaryAutoCalc === 'AVAILABLE';
  auxAutoCalcNote.value = auxAutoCalcNoteFor(data.auxiliaryAutoCalc, hasPickableAuxiliaryRows(data.items || []));
  recalcAuxRows();
}

// 调拨: 备料仓 → 生产仓, 富确认带品名+数量+仓库路由 (对齐「确认领料」上下文标准, 不是裸单号弹窗)。
async function handleTransfer(row: Requisition) {
  if (submitting.value) return;
  try {
    const data = await fetchDetail(row);
    if (!data) return;
    const items = data.items || [];
    if (!hasPickedQuantity(items)) {
      ElMessage.warning(t('factory.material_requisitions_list.message_8bd278b054ea'));
      void prepareConfirmDialog(data);
      return;
    }
    const from = warehouseName(data.sourceWarehouseId);
    const to = warehouseName(data.targetWarehouseId);
    await ElMessageBox.confirm(
      `<div>${t('factory.material_requisitions_list.transferNumber')}<b>${data.requisitionNo}</b></div>` +
        `<div style="margin-top:4px">${from} → ${to}</div>` +
        buildItemsSummaryHtml(items, 'pickedQty'),
      t('factory.material_requisitions_list.message_6446b0f3ccbd'),
      { type: 'warning', dangerouslyUseHTMLString: true, confirmButtonText: t('factory.material_requisitions_list.confirmbuttontext_15454ae14bf2'), cancelButtonText: t('factory.material_requisitions_list.cancelbuttontext_2cd0f3be8738') },
    );
    submitting.value = true;
    const res = await put(`/${factoryId.value}/material-requisitions/${row.id}/transfer`, {});
    if (res.success) {
      ElMessage.success(t('factory.material_requisitions_list.message_bce527cb6a49'));
      loadData();
    }
  } catch {
    // user cancelled or interceptor displayed backend error
  } finally {
    submitting.value = false;
  }
}

// 签收: 生产仓实收确认, 富确认带品名+数量+仓库路由。
async function handleReceive(row: Requisition) {
  if (submitting.value) return;
  try {
    const data = await fetchDetail(row);
    if (!data) return;
    const items = data.items || [];
    const from = warehouseName(data.sourceWarehouseId);
    const to = warehouseName(data.targetWarehouseId);
    await ElMessageBox.confirm(
      `<div>${t('factory.material_requisitions_list.receiptNumber')}<b>${data.requisitionNo}</b></div>` +
        `<div style="margin-top:4px">${from} → ${to}</div>` +
        buildItemsSummaryHtml(items, 'issuedQty'),
      t('factory.material_requisitions_list.message_8c3cb6da18c5'),
      { type: 'warning', dangerouslyUseHTMLString: true, confirmButtonText: t('factory.material_requisitions_list.confirmbuttontext_8c3cb6da18c5'), cancelButtonText: t('factory.material_requisitions_list.cancelbuttontext_2cd0f3be8738') },
    );
    submitting.value = true;
    const res = await put(`/${factoryId.value}/material-requisitions/${row.id}/receive`, {});
    if (res.success) {
      ElMessage.success(t('factory.material_requisitions_list.message_ce5b2e0c1dad'));
      loadData();
    }
  } catch {
    // user cancelled or interceptor displayed backend error
  } finally {
    submitting.value = false;
  }
}

// 仓管确认领料 (confirm-picking): 逐物料录入实际拣货数量。防呆: 预填需求量 = "要收多少",
// 仓管只需核对确认 (Rule 1 预先显示边界 + Rule 2 上下文带单号/品名)。
async function openConfirmDialog(row: Requisition) {
  try {
    const data = await fetchDetail(row);
    if (!data) return;
    void prepareConfirmDialog(data);
  } catch (e) {
    handleCatchError(e, t('factory.material_requisitions_list.display_0e536fc9bc30'));
  }
}

async function submitConfirm() {
  if (!confirmTarget.value || submitting.value) return;
  const invalid = confirmRows.value.filter((row) => Number(row.pickedInput) < 0);
  if (invalid.length > 0) {
    ElMessage.warning(t('factory.material_requisitions_list.message_a0c7f26c166e'));
    return;
  }
  // 「用量待定」行没有参考数字可对照 —— 留空提交后 issuedQty=null, 调拨时那一味料会被整个跳过
  // (料没搬却推到 TRANSFERRED)。后端 transferToFactory 也拦, 这里先在录入现场说清是哪几味。
  //
  // 🔴 2026-09-02 owner 卡点: 原判据 `!(Number(row.pickedInput) > 0)` 把「显式填 0」
  // 和「没填(null/留空)」当成同一件事拦下来 —— 而这两者语义相反: 0 是「这次一个都不领」
  // 的明确事实, null 才是「我不知道」(正是这道闸原本要防的)。LIUSHANMEN 现场 7 味辅料
  // + L1 纸箱库存全是 0, 用户如实填 0 却被当成"没填"拒绝提交, 领料确认整段卡死。
  // ⇒ 只拦 null/undefined/空串 (真正"没填"), 显式 0 放行。
  //
  // 缺陷 47 (owner 2026-09-02 裁定「它没有所谓的库存一说」) 追加: 自备料
  // (冰水/水/蒸汽/现场自制高汤) 留空是常态, 不是漏填 —— ⛔ 不扩大这道闸的口径去覆盖它
  // (硬约束: 只在这一处排除自备料, 不弱化对其它行的保护), 而是把它排除在判据之外。
  const missingPending = confirmRows.value.filter(
    (row) => !isSelfSupplied(row) && isPendingQty(row)
      && (row.pickedInput === null || row.pickedInput === undefined
      || (row.pickedInput as unknown) === ''),
  );
  if (missingPending.length > 0) {
    // 🔴 2026-09-02 owner 并发同一 PR 报出的独立缺陷: 用户反复点「确认领料」被这道闸拦回来时,
    // 同一条 sticky (duration:0) 提示不去重地一层层堆, 11 条一起盖住操作区,
    // 用户看不清自己在改什么。⛔ 不改成非 sticky —— 4-位一体规定 error/警示类必须
    // duration:0 + showClose 由用户手动关; 该修的是「堆多层」, 不是「不常驻」。
    // grouping:true 是 Element Plus 内置去重: 相同文案合并成一条并带次数徽标, 不再重复入栈。
    ElMessage({
      message: t('factory.material_requisitions_list.missingPickedQuantity', {
        materials: missingPending.map((row) => row.materialName).join('」「'),
      }),
      type: 'warning',
      duration: 0,
      showClose: true,
      grouping: true,
    });
    return;
  }
  try {
    submitting.value = true;
    const res = await put(`/${factoryId.value}/material-requisitions/${confirmTarget.value.id}/confirm-picking`, {
      items: confirmRows.value.map((row) => ({ itemId: row.id, pickedQty: row.pickedInput ?? 0 })),
    });
    if (res.success) {
      ElMessage.success(t('factory.material_requisitions_list.message_97707f32da03'));
      confirmDialogVisible.value = false;
      loadData();
    }
  } catch {
    // interceptor displayed backend error
  } finally {
    submitting.value = false;
  }
}

async function openCloseDialog(row: Requisition) {
  try {
    const data = await fetchDetail(row);
    if (!data) return;
    closeTarget.value = data;
    closeRows.value = (data.items || []).map((item) => {
      const wastageInput = toNumber(item.wastageQty);
      return {
        ...item,
        wastageInput,
        previewReturnQty: toNumber(item.issuedQty) - toNumber(item.consumedQty) - wastageInput,
      };
    });
    closeDialogVisible.value = true;
  } catch (e) {
    handleCatchError(e, t('factory.material_requisitions_list.display_0ccb651a80eb'));
  }
}

async function submitClose() {
  if (!closeTarget.value || submitting.value) return;
  const invalidRows = closeRows.value.filter((row) => row.previewReturnQty < 0);
  if (invalidRows.length > 0) {
    showSingletonNotification({
      title: t('factory.material_requisitions_list.title_9057282829d4'),
      message: t('factory.material_requisitions_list.invalidReturnQuantity', {
        materials: invalidRows.map((r) => r.materialName || r.materialTypeId || r.id).join('、'),
      }),
      type: 'error',
      duration: 0,
      showClose: true,
    });
    return;
  }
  try {
    await ElMessageBox.confirm(t('factory.material_requisitions_list.display_5af9e4046287', { number: closeTarget.value.requisitionNo }), t('factory.material_requisitions_list.message_cf12281e2c0b'), { type: 'warning' });
    submitting.value = true;
    const res = await put(`/${factoryId.value}/material-requisitions/${closeTarget.value.id}/close`, {
      items: closeRows.value.map((row) => ({ itemId: row.id, wastageQty: row.wastageInput || '0' })),
    });
    if (res.success) {
      ElMessage.success(t('factory.material_requisitions_list.message_95e70eb8f22e'));
      closeDialogVisible.value = false;
      loadData();
    }
  } catch {
    // user cancelled or interceptor displayed backend error
  } finally {
    submitting.value = false;
  }
}

// 取消物料需求单 — Rule 2 防呆: 弹窗标题带单号; Rule 3: 原因改约束选择, 选"其他"才显文本框。
function openCancelDialog(row: Requisition) {
  cancelTarget.value = row;
  cancelForm.value = { reason: '', otherReason: '' };
  cancelDialogVisible.value = true;
}

async function submitCancel() {
  if (!cancelTarget.value || submitting.value) return;
  if (!cancelForm.value.reason) {
    ElMessage.warning(t('factory.material_requisitions_list.message_59e5542fcb33'));
    return;
  }
  if (cancelForm.value.reason === '其他' && !cancelForm.value.otherReason.trim()) {
    ElMessage.warning(t('factory.material_requisitions_list.message_2f3818cf536f'));
    return;
  }
  const reason = cancelForm.value.reason === '其他' ? cancelForm.value.otherReason.trim() : cancelForm.value.reason;
  try {
    submitting.value = true;
    const res = await put(`/${factoryId.value}/material-requisitions/${cancelTarget.value.id}/cancel`, { reason });
    if (res.success) {
      ElMessage.success(t('factory.material_requisitions_list.message_a37778f17c5f'));
      cancelDialogVisible.value = false;
      loadData();
    }
  } catch {
    // interceptor displayed backend error
  } finally {
    submitting.value = false;
  }
}

const tableDisplay = useBusinessTableColumns({
  storageKey: 'factory-material-requisitions-list-0-columns',
  columns: () => [
    { key: 'status', get label() { return t('factory.material_requisitions_list.label_6320b4a8722a'); } },
    { key: 'plan', get label() { return t('factory.material_requisitions_list.label_d8393f4287a5'); } },
    { key: 'type', get label() { return t('factory.material_requisitions_list.label_d9b1f63042b8'); } },
    { key: 'requiredDate', get label() { return t('factory.material_requisitions_list.label_602540a9db7d'); } },
    { key: 'requestedByName', get label() { return t('factory.material_requisitions_list.label_0a2a5c33dd5c'); } },
    { key: 'createdAt', get label() { return t('factory.material_requisitions_list.label_07ec86e0f1d4'); } },
  ],
  defaults: ['status', 'plan', 'type', 'requiredDate', 'requestedByName', 'createdAt'],
  max: 6,
});
const { visibleKeys: tableDisplayKeys, columns: tableDisplayColumns } = tableDisplay;
</script>

<template>
  <div class="page-container">
    <div class="page-header">
      <div>
        <h2>{{ t('factory.material_requisitions_list.text_17b4e90233e2') }}</h2>
        <span class="page-subtitle">{{ t('factory.material_requisitions_list.text_ae0a5e3c0d6c') }}</span>
      </div>
      <div class="header-actions">
        <CompatSelect v-model="statusFilter" :placeholder="t('factory.material_requisitions_list.placeholder_6320b4a8722a')" clearable class="status-filter" @change="handleStatusChange">
          <CompatOption :label="t('factory.material_requisitions_list.label_3ad431ab7210')" value="PENDING" />
          <CompatOption :label="t('factory.material_requisitions_list.label_10728add2f1c')" value="PICKING" />
          <CompatOption :label="t('factory.material_requisitions_list.label_6a1dfa028f91')" value="TRANSFERRED" />
          <CompatOption :label="t('factory.material_requisitions_list.label_ce5b2e0c1dad')" value="ISSUED" />
          <CompatOption :label="t('factory.material_requisitions_list.label_efc42eb363bc')" value="IN_USE" />
          <CompatOption :label="t('factory.material_requisitions_list.label_52ceca523b45')" value="CLOSED" />
          <CompatOption :label="t('factory.material_requisitions_list.label_a37778f17c5f')" value="CANCELLED" />
        </CompatSelect>
        <CompatButton :icon="Tickets" @click="router.push('/production/material-returns')">{{ t('factory.material_requisitions_list.action_b2195b3972d2') }}</CompatButton>
        <CompatButton :icon="Refresh" @click="loadData">{{ t('factory.material_requisitions_list.action_aee887434131') }}</CompatButton>
        <CompatButton data-testid="material-requisition-create" v-if="canWrite" type="primary" :icon="Plus" @click="openCreateDialog">{{ t('factory.material_requisitions_list.action_e4ad15ba50a0') }}</CompatButton>
      </div>
    </div>

    <UCard  class="content-card">
      <div class="mb-2 flex justify-end">
        <ListColumnSelector
          v-model="tableDisplayKeys"
          :columns="tableDisplayColumns"
          :max="6"
          @reset="tableDisplay.reset"
        />
      </div>
      <CompatTable class="business-list-table" :loading="loading" :data="tableData" border stripe>
        <template #empty>
          <ListEmptyExplain
            :load-error="loadError"
            :filtered="!!statusFilter"
            :empty-title="t('factory.material_requisitions_list.display_07f51dfde31d')"
            :empty-hint="t('factory.material_requisitions_list.display_1b57115b7f39')"
            @retry="loadData"
            @clear-filter="clearStatusFilter"
          />
        </template>
        <CompatTableColumn key="requisitionNo" prop="requisitionNo" :label="t('factory.material_requisitions_list.label_5c2eb0883fd7')" min-width="150" />
        <CompatTableColumn v-if="tableDisplay.isVisible('status')" key="status" :label="t('factory.material_requisitions_list.label_6320b4a8722a')" width="100" align="center">
          <template #default="{ row }">
            <CompatTag :type="statusMap[row.status]?.type || 'info'" size="small">
              {{ statusMap[row.status]?.text || row.status }}
            </CompatTag>
          </template>
        </CompatTableColumn>
        <CompatTableColumn v-if="tableDisplay.isVisible('plan')" key="plan" :label="t('factory.material_requisitions_list.label_d8393f4287a5')" min-width="180" show-overflow-tooltip>
          <template #default="{ row }">{{ planLabel(row.productionPlanId) }}</template>
        </CompatTableColumn>
        <CompatTableColumn v-if="tableDisplay.isVisible('type')" key="type" :label="t('factory.material_requisitions_list.label_d9b1f63042b8')" width="90" align="center">
          <template #default="{ row }">{{ (row.items || []).length }}</template>
        </CompatTableColumn>
        <CompatTableColumn v-if="tableDisplay.isVisible('requiredDate')" key="requiredDate" prop="requiredDate" :label="t('factory.material_requisitions_list.label_602540a9db7d')" width="120" />
        <CompatTableColumn v-if="tableDisplay.isVisible('requestedByName')" key="requestedByName" prop="requestedByName" :label="t('factory.material_requisitions_list.label_0a2a5c33dd5c')" width="110">
          <template #default="{ row }">{{ row.requestedByName || '-' }}</template>
        </CompatTableColumn>
        <CompatTableColumn v-if="tableDisplay.isVisible('createdAt')" key="createdAt" prop="createdAt" :label="t('factory.material_requisitions_list.label_07ec86e0f1d4')" width="160">
          <template #default="{ row }">{{ formatDateTime(row.createdAt) }}</template>
        </CompatTableColumn>
        <CompatTableColumn key="actions" :label="t('factory.material_requisitions_list.label_ed31fbb483ee')" width="360" align="center" fixed="right">
          <template #default="{ row }">
            <CompatButton type="primary" link size="small" :icon="View" @click="openDetail(row)">{{ t('factory.material_requisitions_list.action_979a332955c8') }}</CompatButton>
            <CompatButton type="info" link size="small" :icon="Printer" :loading="printingIds.has(row.id)" @click="handlePrint(row)">{{ t('factory.material_requisitions_list.action_d7bfe7b5055c') }}</CompatButton>
            <UButton :data-testid="`material-requisition-start-${row.id}`" v-if="row.status === 'PENDING' && canPick" color="primary" variant="link" size="sm" @click="handleStartPicking(row)">{{ t('factory.material_requisitions_list.action_ab4256b2a479') }}</UButton>
            <UButton :data-testid="`material-requisition-confirm-${row.id}`" v-if="row.status === 'PICKING' && canPick" color="primary" variant="link" size="sm" @click="openConfirmDialog(row)">{{ t('factory.material_requisitions_list.action_0926bbd0d722') }}</UButton>
            <UButton :data-testid="`material-requisition-transfer-${row.id}`" v-if="row.status === 'PICKING' && canPick" color="primary" variant="link" size="sm" @click="handleTransfer(row)">{{ t('factory.material_requisitions_list.action_aa967b319af6') }}</UButton>
            <UButton :data-testid="`material-requisition-receive-${row.id}`" v-if="row.status === 'TRANSFERRED' && canWrite" color="success" variant="link" size="sm" @click="handleReceive(row)">{{ t('factory.material_requisitions_list.action_31a2b5324d5a') }}</UButton>
            <UButton v-if="['ISSUED','IN_USE'].includes(row.status) && canWrite" color="warning" variant="link" size="sm" @click="openCloseDialog(row)">{{ t('factory.material_requisitions_list.action_b94cd399c3d9') }}</UButton>
            <UButton v-if="['PENDING','PICKING'].includes(row.status) && canWrite" color="error" variant="link" size="sm" @click="openCancelDialog(row)">{{ t('factory.material_requisitions_list.action_2cd0f3be8738') }}</UButton>
          </template>
        </CompatTableColumn>
      </CompatTable>

      <div class="pagination-wrapper">
        <CompatPagination
          v-model:current-page="pagination.page"
          :page-size="pagination.size"
          :total="pagination.total"
          layout="total, prev, pager, next"
          @current-change="handlePageChange"
        />
      </div>
    </UCard>

    <CompatDialog v-model="createDialogVisible" :title="t('factory.material_requisitions_list.title_42ea86347117')" width="560px" destroy-on-close>
      <CompatForm label-width="100px">
        <CompatFormItem :label="t('factory.material_requisitions_list.label_d8393f4287a5')" required>
          <CompatSelect
            data-testid="material-requisition-plan"
            v-model="createForm.productionPlanId"
            :placeholder="t('factory.material_requisitions_list.placeholder_b2aae4431c3d')"
            filterable
            :loading="planOptionsLoading"
            style="width: 100%"
          >
            <CompatOption
              v-for="plan in planOptions"
              :key="plan.id"
              :data-testid="`material-requisition-plan-option-${plan.id}`"
              :label="`${plan.productName || '-'} · ${plan.plannedDate || t('factory.material_requisitions_list.display_050c2403d9aa')} · ${plan.planNumber || plan.id}`"
              :value="plan.id"
            />
          </CompatSelect>
          <div v-if="!planOptionsLoading && planOptions.length === 0" style="font-size: 12px; color: var(--cs-danger); margin-top: 6px">
            {{ t('factory.material_requisitions_list.text_619bd60a6d24') }}
            <UButton color="primary" variant="link" size="sm" @click="createDialogVisible = false; router.push('/production/plans')">{{ t('factory.material_requisitions_list.action_4e3f24c8f2d5') }}</UButton>
          </div>
        </CompatFormItem>
        <CompatFormItem :label="t('factory.material_requisitions_list.label_fa9bed7ccecc')">
          <CompatInputNumber
            data-testid="material-requisition-amount"
            v-model="createForm.plannedRawInputKg"
            :min="0.001"
            :precision="3"
            :step="1"
            controls-position="right"
            :placeholder="t('factory.material_requisitions_list.placeholder_ab2c8475ca0d')"
            style="width: 220px"
          />
          <span style="margin-left: 8px; font-size: 12px; color: var(--cs-muted)">{{ t('factory.material_requisitions_list.text_c46a2b7922c0') }}</span>
          <div style="font-size: 12px; color: var(--cs-muted); margin-top: 6px">
            {{ t('factory.material_requisitions_list.text_eaf6d868e02c') }}
          </div>
        </CompatFormItem>
      </CompatForm>
      <template #footer>
        <UButton color="neutral" variant="outline" @click="createDialogVisible = false">{{ t('factory.material_requisitions_list.action_2cd0f3be8738') }}</UButton>
        <UButton data-testid="material-requisition-generate" color="primary" :loading="submitting" :disabled="!createForm.productionPlanId" @click="handleCreate">{{ t('factory.material_requisitions_list.action_1ad1463fe16f') }}</UButton>
      </template>
    </CompatDialog>

    <CompatDialog v-model="detailDialogVisible" :title="t('factory.material_requisitions_list.display_c29ce8749055', { number: detailData?.requisitionNo || '' })" width="900px" destroy-on-close>
      <template v-if="detailData">
        <CompatDescriptions :column="2" border size="small">
          <CompatDescriptionsItem :label="t('factory.material_requisitions_list.label_5c2eb0883fd7')">{{ detailData.requisitionNo }}</CompatDescriptionsItem>
          <CompatDescriptionsItem :label="t('factory.material_requisitions_list.label_6320b4a8722a')">
            <CompatTag :type="statusMap[String(detailData.status)]?.type || 'info'" size="small">
              {{ statusMap[String(detailData.status)]?.text || detailData.status }}
            </CompatTag>
          </CompatDescriptionsItem>
          <CompatDescriptionsItem :label="t('factory.material_requisitions_list.label_d8393f4287a5')">{{ planLabel(detailData.productionPlanId) }}</CompatDescriptionsItem>
          <CompatDescriptionsItem :label="t('factory.material_requisitions_list.label_602540a9db7d')">{{ detailData.requiredDate || '-' }}</CompatDescriptionsItem>
          <CompatDescriptionsItem :label="t('factory.material_requisitions_list.label_4e23c503f413')">{{ warehouseName(detailData.sourceWarehouseId) }} → {{ warehouseName(detailData.targetWarehouseId) }}</CompatDescriptionsItem>
          <CompatDescriptionsItem :label="t('factory.material_requisitions_list.label_daede9881787')" :span="2">{{ detailData.remarks || '-' }}</CompatDescriptionsItem>
        </CompatDescriptions>

        <CompatTable :data="detailData.items || []" border size="small" class="detail-table" max-height="360">
          <CompatTableColumn :label="t('factory.material_requisitions_list.label_6446454e8e36')" min-width="150" show-overflow-tooltip>
            <template #default="{ row }">
              {{ row.materialName }}
              <UBadge v-if="isSelfSupplied(row)" color="info" size="sm" variant="outline" style="margin-left: 4px">{{ t('factory.material_requisitions_list.text_7b1294164a24') }}</UBadge>
            </template>
          </CompatTableColumn>
          <CompatTableColumn :label="t('factory.material_requisitions_list.label_0d12cbd6562b')" width="90" align="center">
            <template #default="{ row }">{{ materialCategoryLabel(row.materialCategory) }}</template>
          </CompatTableColumn>
          <CompatTableColumn :label="t('factory.material_requisitions_list.label_128a7a03668b')" width="110" align="right">
            <template #default="{ row }">{{ requiredQtyLabel(row) }}</template>
          </CompatTableColumn>
          <CompatTableColumn prop="issuedQty" :label="t('factory.material_requisitions_list.label_0271678492b8')" width="90" align="right" />
          <CompatTableColumn prop="consumedQty" :label="t('factory.material_requisitions_list.label_e3acd17ea04e')" width="90" align="right" />
          <CompatTableColumn prop="wastageQty" :label="t('factory.material_requisitions_list.label_efb295278025')" width="90" align="right" />
          <CompatTableColumn prop="returnedQty" :label="t('factory.material_requisitions_list.label_e608dd838557')" width="90" align="right" />
          <CompatTableColumn prop="unit" :label="t('factory.material_requisitions_list.label_80b19d68b149')" width="70" align="center" />
        </CompatTable>
      </template>
      <template #footer>
        <UButton color="neutral" variant="outline" @click="detailDialogVisible = false">{{ t('factory.material_requisitions_list.action_3fd47edce45b') }}</UButton>
      </template>
    </CompatDialog>

    <CompatDialog v-model="confirmDialogVisible" :title="t('factory.material_requisitions_list.display_376772095bdc', { number: confirmTarget?.requisitionNo || '' })" width="820px" destroy-on-close>
      <!-- 只有后端给了配比 (AVAILABLE) 才说「辅料自动计算，无需手填」; 保密 / 没配比 / 读取出错时
           辅料一行都不会算, 再这么说就是让人漏填 (独立审查 #1558 L3)。 -->
      <CompatAlert
        :title="auxAutoCalcAvailable
          ? t('factory.material_requisitions_list.title_5738924413e8')
          : t('factory.material_requisitions_list.title_c8d1f252c77b')"
        type="info"
        :closable="false"
        show-icon
        style="margin-bottom: 12px"
      />
      <!-- 辅料不能自动算 (保密 / 没配比 / 读取出错) —— 是提示不是错误, 措辞按原因不同 (2026-11-10)。 -->
      <CompatAlert
        v-if="auxAutoCalcNote"
        data-testid="aux-auto-calc-note"
        :title="auxAutoCalcNote"
        type="warning"
        :closable="false"
        show-icon
        style="margin-bottom: 12px"
      />
      <CompatDescriptions v-if="confirmTarget" :column="2" border size="small" style="margin-bottom: 12px">
        <CompatDescriptionsItem :label="t('factory.material_requisitions_list.label_5c2eb0883fd7')">{{ confirmTarget.requisitionNo }}</CompatDescriptionsItem>
        <CompatDescriptionsItem :label="t('factory.material_requisitions_list.label_d8393f4287a5')">{{ planLabel(confirmTarget.productionPlanId) }}</CompatDescriptionsItem>
      </CompatDescriptions>
      <CompatTable :data="confirmRows" border size="small">
        <CompatTableColumn :label="t('factory.material_requisitions_list.label_6446454e8e36')" min-width="180" show-overflow-tooltip>
          <template #default="{ row }">
            {{ row.materialName }}
            <UBadge v-if="isSelfSupplied(row)" color="info" size="sm" variant="outline" style="margin-left: 4px">{{ t('factory.material_requisitions_list.text_7b1294164a24') }}</UBadge>
          </template>
        </CompatTableColumn>
        <CompatTableColumn :label="t('factory.material_requisitions_list.label_bc0d9d1f751c')" width="130" align="right">
          <template #default="{ row }">{{ requiredQtyLabel(row) }}</template>
        </CompatTableColumn>
        <CompatTableColumn :label="t('factory.material_requisitions_list.label_6de59e357563')" width="220" align="right">
          <template #default="{ row }">
            <!-- 缺陷 47 (owner 2026-09-02 裁定「它没有所谓的库存一说」): 自备料不查库存、
                 不需要称重录入 —— 用一句说明替掉数量输入框, 不让人误以为漏填了。 -->
            <span v-if="isSelfSupplied(row)" class="field-hint">{{ t('factory.material_requisitions_list.text_5677c2db8124') }}</span>
            <template v-else>
              <CompatInputNumber
                v-model="row.pickedInput"
                :min="0"
                :precision="row.materialCategory === 'AUXILIARY' ? 4 : 3"
                :step="0.001"
                controls-position="right"
                class="qty-input"
                :data-testid="`picked-input-${row.id}`"
                :placeholder="row.autoLocked && !row.manuallyTouched ? t('factory.material_requisitions_list.placeholder_0332e77c5b48') : undefined"
                @change="handlePickedInputChange(row)"
              />
              <div v-if="row.autoLocked" class="aux-auto-hint">
                <UBadge v-if="!row.manuallyTouched" color="success" size="sm" variant="outline">{{ t('factory.material_requisitions_list.text_da0acf3c841c') }}</UBadge>
                <template v-else>
                  <UBadge color="warning" size="sm" variant="outline">{{ t('factory.material_requisitions_list.text_4392a5fc50c7') }}</UBadge>
                  <UButton variant="link" color="primary" size="sm" @click="resetAuxToAuto(row)">{{ t('factory.material_requisitions_list.action_96cd2359f739') }}</UButton>
                </template>
              </div>
            </template>
          </template>
        </CompatTableColumn>
        <CompatTableColumn prop="unit" :label="t('factory.material_requisitions_list.label_80b19d68b149')" width="80" align="center" />
      </CompatTable>
      <template #footer>
        <UButton color="neutral" variant="outline" @click="confirmDialogVisible = false">{{ t('factory.material_requisitions_list.action_2cd0f3be8738') }}</UButton>
        <UButton data-testid="material-requisition-submit" color="primary" :loading="submitting" @click="submitConfirm">{{ t('factory.material_requisitions_list.action_0926bbd0d722') }}</UButton>
      </template>
    </CompatDialog>

    <CompatDialog v-model="closeDialogVisible" :title="t('factory.material_requisitions_list.display_40709722b9c3', { number: closeTarget?.requisitionNo || '' })" width="980px" destroy-on-close>
      <CompatTable :data="closeRows" border size="small">
        <CompatTableColumn prop="materialName" :label="t('factory.material_requisitions_list.label_6446454e8e36')" min-width="170" show-overflow-tooltip />
        <CompatTableColumn :label="t('factory.material_requisitions_list.label_0271678492b8')" width="100" align="right">
          <template #default="{ row }">{{ qty(row.issuedQty) }}</template>
        </CompatTableColumn>
        <CompatTableColumn :label="t('factory.material_requisitions_list.label_e3acd17ea04e')" width="100" align="right">
          <template #default="{ row }">{{ qty(row.consumedQty) }}</template>
        </CompatTableColumn>
        <CompatTableColumn :label="t('factory.material_requisitions_list.label_efb295278025')" width="160" align="right">
          <template #default="{ row }">
            <CompatInputNumber
              v-model="row.wastageInput"
              :min="0"
              :precision="3"
              :step="0.001"
              controls-position="right"
              class="qty-input"
              @change="recalcRow(row)"
            />
          </template>
        </CompatTableColumn>
        <CompatTableColumn :label="t('factory.material_requisitions_list.label_e608dd838557')" width="110" align="right">
          <template #default="{ row }">
            <span :class="{ danger: row.previewReturnQty < 0 }">{{ qty(row.previewReturnQty) }}</span>
          </template>
        </CompatTableColumn>
        <CompatTableColumn prop="unit" :label="t('factory.material_requisitions_list.label_80b19d68b149')" width="80" align="center" />
      </CompatTable>
      <template #footer>
        <UButton color="neutral" variant="outline" @click="closeDialogVisible = false">{{ t('factory.material_requisitions_list.action_2cd0f3be8738') }}</UButton>
        <UButton color="primary" :loading="submitting" @click="submitClose">{{ t('factory.material_requisitions_list.action_cf12281e2c0b') }}</UButton>
      </template>
    </CompatDialog>

    <CompatDialog v-model="cancelDialogVisible" :title="t('factory.material_requisitions_list.display_e69ce48f5cf9', { number: cancelTarget?.requisitionNo || '' })" width="480px" destroy-on-close>
      <CompatAlert
        :title="t('factory.material_requisitions_list.title_2a9cb32c4a82')"
        type="warning"
        :closable="false"
        show-icon
        style="margin-bottom: 12px"
      />
      <CompatForm label-width="90px">
        <CompatFormItem :label="t('factory.material_requisitions_list.label_b73005b16d22')" required>
          <CompatSelect v-model="cancelForm.reason" :placeholder="t('factory.material_requisitions_list.placeholder_59e5542fcb33')" style="width: 100%">
            <CompatOption v-for="opt in CANCEL_REASON_OPTIONS" :key="opt" :label="opt" :value="opt" />
          </CompatSelect>
        </CompatFormItem>
        <CompatFormItem v-if="cancelForm.reason === '其他'" :label="t('factory.material_requisitions_list.label_ff47a3a5341a')" required>
          <CompatInput v-model="cancelForm.otherReason" type="textarea" :rows="3" :placeholder="t('factory.material_requisitions_list.placeholder_f8f660b70738')" />
        </CompatFormItem>
      </CompatForm>
      <template #footer>
        <UButton color="neutral" variant="outline" @click="cancelDialogVisible = false">{{ t('factory.material_requisitions_list.action_572cf45ba436') }}</UButton>
        <UButton color="error" :loading="submitting" @click="submitCancel">{{ t('factory.material_requisitions_list.action_b741efb628be') }}</UButton>
      </template>
    </CompatDialog>
  </div>
</template>

<style lang="scss" scoped>
.page-container {
  padding: 20px;
}

.page-header {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 16px;
  margin-bottom: 16px;

  h2 {
    margin: 0;
    color: #1a2332;
    font-size: 20px;
    font-weight: 600;
  }
}

.page-subtitle {
  display: block;
  margin-top: 4px;
  color: var(--cs-muted);
  font-size: 13px;
}

.header-actions {
  display: flex;
  align-items: center;
  gap: 8px;
}

.status-filter {
  width: 140px;
}

.content-card {
  border-radius: 10px;
}

.pagination-wrapper {
  display: flex;
  justify-content: flex-end;
  margin-top: 16px;
}

.detail-table {
  margin-top: 16px;
}

.qty-input {
  width: 132px;
}

.aux-auto-hint {
  display: flex;
  align-items: center;
  justify-content: flex-end;
  gap: 4px;
  margin-top: 4px;
  font-size: 12px;
}

.danger {
  color: var(--cs-danger);
  font-weight: 600;
}
</style>
