<script setup lang="ts">
import { CompatAlert, CompatButton, CompatCheckbox, CompatDescriptions, CompatDescriptionsItem, CompatDialog, CompatDrawer, CompatEmpty, CompatInput, CompatOption, CompatSelect, CompatSkeleton, CompatTable, CompatTableColumn, CompatTag, CompatText, CompatTooltip } from '@/components/compat';
import { useCompatMessages } from '@/components/compat/messages';
const { ElMessage, ElMessageBox } = useCompatMessages();

import { ref, onMounted, computed, nextTick, watch, onBeforeUnmount, onActivated, onDeactivated } from 'vue';
import { sameUnit } from '@/utils/unitPricing';
import { useRoute, useRouter } from 'vue-router';
import { useAuthStore } from '@/store/modules/auth';
import { usePermissionStore } from '@/store/modules/permission';
import { get, post } from '@/api/request';
import { getBatchWip, getOrderYieldSummary, getBatchWorkProcessTasks, updateWorkProcessTaskPlan, type WipRowItem, type OrderYieldSummary, type WorkProcessTaskItem } from '@/api/processProduction';
import { getOperatorUsers } from '@/api/factory';

import { handleCatchError } from '@/utils/errorToast';
import { ArrowLeft, Refresh, User } from '@element-plus/icons-vue';
import { formatDateTime } from '@/utils/dateFormat';
import { displayProcessUnit } from '@/utils/processSheetUnits';
import AttachmentList from '@/components/attachment/AttachmentList.vue';
import AttachmentUploadButton from '@/components/attachment/AttachmentUploadButton.vue';
import { businessMediaLink } from '@/api/attachment';
import { useT } from '@/i18n-pilot/useT';
const { t } = useT();
import type { TableRow } from '@/types/api';
import SupplementalCostsDialog from './SupplementalCostsDialog.vue';
import { useNativeDemoAdapters } from '@/demo/f006NativeBridge';
import { createNativeProductionAdapters } from '@/demo/nativeProductionSteps';
import ProductionPotsPanel from '@/components/pot/ProductionPotsPanel.vue';
import {
  assignTasksWithReadback,
  taskAssignmentDisabledReason,
  type AssignmentResult,
} from './taskAssignment';
import { shouldFocusAssignmentSection } from './assignmentDeepLink';
import {
  plannedBasisOf, plannedLabel, plannedQuantityOrNull, completionRatioPercent, completionRatioLabel, completionRatioHint,
} from './plannedQuantityBasis';
import { batchCostState, missingBatchCostLabels, readBatchCostEvidence, type BatchCostEvidence } from './batchCostEvidence';
import { PROCESS_SECRET_LABEL, secretAwareCell, isAnyProcessSecretHidden } from '@/utils/processSecretField';

const route = useRoute();
const router = useRouter();
const authStore = useAuthStore();
const permissionStore = usePermissionStore();
const factoryId = computed(() => authStore.factoryId);
const batchId = computed(() => route.params.id as string);
const batch = ref<TableRow | null>(null);
const isSettlementHistory = computed(() => Boolean(batch.value?.settlementReversalLogId));
const canViewPrice = computed(() => permissionStore.canViewPrice);
const canWrite = computed(() => !isSettlementHistory.value && permissionStore.canWrite('production'));
// 财务只读入口不通往生产计划报工，保留其他岗位原有入口。
const canOpenPlanEntry = computed(() => !isSettlementHistory.value && authStore.currentRole !== 'finance_manager');
useNativeDemoAdapters('production-batch-detail-native-demo', createNativeProductionAdapters({
  canWrite: () => canWrite.value,
  canViewPrice: () => canViewPrice.value,
}, ['supplemental-costs']));
const canViewBatchQuality = computed(() => permissionStore.canAccess('quality')
  && !isSettlementHistory.value
  && Boolean(factoryId.value) && batch.value?.factoryId === factoryId.value
  && Number.isSafeInteger(batch.value?.id) && Number(batch.value?.id) > 0
  && String(batch.value?.id) === batchId.value);

function openBatchQuality() {
  if (!canViewBatchQuality.value) return;
  void router.push({ path: '/quality/inspections', query: {
    view: 'records', batchId: String(batch.value!.id), batchNumber: batch.value!.batchNumber,
  } });
}

/**
 * 🔴 2026-08-19 客户实报：「我需要的是分配工序给工人的方式」「我没找到改的入口」。
 *
 * 后端一直有 `PUT /work-process-tasks/{id}`（summary 逐字是「分配责任人」），
 * 但两个前端都没有入口 —— 这里补上。
 *
 * ⚠️ 指派是**排他**的，两处判据一起：后端 ReportAuthGuard 不是本人且非主管 → 403；
 * App 的 isTaskClaimableBy 让别人在「我的任务」里**看不到**这道工序。
 * 所以批量对话框保留“取消负责人”选项 —— 退回「未指派」后，有权限的操作员才能重新领取。
 */
interface OperatorOption {
  id: number;
  username: string;
  realName?: string;
  fullName?: string;
  roleCode?: string;
  isActive?: boolean;
}

const operators = ref<OperatorOption[]>([]);
const operatorsLoading = ref(false);
const operatorsError = ref('');
const selectedTaskIds = ref<number[]>([]);
const assignmentDialogVisible = ref(false);
const assignmentTarget = ref<number | '__UNASSIGNED__' | null>(null);
const assignmentSaving = ref(false);
const assignmentResult = ref<AssignmentResult | null>(null);

function isTerminalTaskStatus(status: string | null | undefined) {
  return taskAssignmentDisabledReason(status) != null;
}

function operatorLabel(op: OperatorOption) {
  return op.fullName || op.realName || op.username || `#${op.id}`;
}

async function loadOperators() {
  if (!factoryId.value || !canWrite.value) return;
  operatorsLoading.value = true;
  operatorsError.value = '';
  try {
    const res = await getOperatorUsers(factoryId.value);
    if (!res.success || !Array.isArray(res.data)) {
      operators.value = [];
      operatorsError.value = res.message || t('production.batches_detail.text_775408f95288');
      return;
    }
    // 服务端目录已按当前 factoryId + 角色 + active 过滤；这里再钉住响应契约，
    // 失效账号或意外混入的其他角色绝不进入选人框。
    operators.value = res.data.filter((op) =>
      op.isActive !== false && (op.roleCode === 'operator' || op.roleCode === 'yield_operator'));
  } catch (error) {
    operators.value = [];
    operatorsError.value = error instanceof Error ? error.message : t('production.batches_detail.text_775408f95288');
  } finally {
    operatorsLoading.value = false;
  }
}

const assignableTasks = computed(() => workProcessTasks.value.filter((task) => !isTerminalTaskStatus(task.status)));
const selectedTasks = computed(() => workProcessTasks.value.filter((task) => selectedTaskIds.value.includes(task.id)));

function toggleAllAssignable(checked: boolean) {
  selectedTaskIds.value = checked ? assignableTasks.value.map((task) => task.id) : [];
}

function openAssignmentDialog(task?: WorkProcessTaskItem) {
  if (!canWrite.value) return;
  if (task) {
    const disabledReason = taskAssignmentDisabledReason(task.status);
    if (disabledReason) {
      ElMessage.warning(disabledReason);
      return;
    }
    selectedTaskIds.value = [task.id];
    assignmentTarget.value = operators.value.some((operator) => operator.id === task.assignedTo)
      ? task.assignedTo
      : null;
  }
  if (selectedTasks.value.length === 0) {
    ElMessage.warning(t('production.batches_detail.message_0c4355b85852'));
    return;
  }
  assignmentResult.value = null;
  assignmentDialogVisible.value = true;
}

async function saveAssignments() {
  if (!factoryId.value || assignmentSaving.value) return;
  if (assignmentTarget.value == null) {
    ElMessage.warning(t('production.batches_detail.message_547e0e55e1df'));
    return;
  }

  const assignedTo = assignmentTarget.value === '__UNASSIGNED__' ? null : assignmentTarget.value;
  const assigneeName = assignedTo == null
    ? t('production.batches_detail.text_89f3fe2d176b')
    : operatorLabel(operators.value.find((operator) => operator.id === assignedTo)!);
  const startedCount = selectedTasks.value.filter((task) => String(task.status).toUpperCase() === 'IN_PROGRESS').length;
  const startedNote = startedCount > 0 ? t('production.batches_detail.text_7749f4158284', [startedCount]) : '';

  try {
    await ElMessageBox.confirm(
      t('production.batches_detail.text_c330c279ce74', [selectedTasks.value.length, assigneeName, startedNote]),
      t('production.batches_detail.message_6c9a06c0c97d'),
      { confirmButtonText: t('production.batches_detail.confirmbuttontext_4a1edb18155e'), cancelButtonText: t('production.batches_detail.cancelbuttontext_f2431b58ce17'), type: 'warning' },
    );
  } catch {
    return;
  }

  assignmentSaving.value = true;
  assignmentResult.value = null;
  try {
    const result = await assignTasksWithReadback({
      tasks: [...selectedTasks.value],
      assignedTo,
      updateTask: (taskId, payload) => updateWorkProcessTaskPlan(factoryId.value!, taskId, payload),
      reloadTasks: () => getBatchWorkProcessTasks(factoryId.value!, batchId.value),
    });
    assignmentResult.value = result;
    if (result.refreshedTasks) workProcessTasks.value = result.refreshedTasks;

    if (result.failed.length === 0) {
      ElMessage.success(t('production.batches_detail.text_02aae4aa2578', [result.succeeded.length]));
      assignmentDialogVisible.value = false;
      selectedTaskIds.value = [];
      assignmentTarget.value = null;
    } else if (result.succeeded.length > 0) {
      ElMessage.warning(t('production.batches_detail.text_ba61b4970bfd', [result.succeeded.length, result.failed.length]));
    } else {
      ElMessage.error(t('production.batches_detail.text_3052947975b3', [result.failed.length]));
    }
  } catch (error) {
    handleCatchError(error, t('production.batches_detail.text_0646a14cd597'));
  } finally {
    assignmentSaving.value = false;
  }
}

// Issue #760: detail 页消费 ?mode=edit query
// 编辑 button (PR #755) 跳转时带 ?mode=edit, 本页据此切换 readonly vs editable.
// 当前 detail 页主要展示 KPI / 描述 / 成本 / 时间线 — 无 inline 表单控件,
// 编辑入口通过顶部"编辑批次"按钮跳回 list dialog (router-back) 实现.
// 此变更:
//  1. isEditMode 反映 query 状态
//  2. 顶部 header 显示 mode tag (查看 / 编辑)
//  3. 仅 edit 模式显示"返回列表编辑"按钮 (跳 list.vue 触发 edit dialog)
const isEditMode = computed(() => canWrite.value && route.query.mode === 'edit');

const loading = ref(false);
interface StageRecordRow {
  id?: number;
  stageName?: string | null;
  stageOrder?: number | null;
  inputWeight?: number | null;
  outputWeight?: number | null;
  durationMinutes?: number | null;
  endTime?: string | null;
  notes?: string | null;
}
const timeline = ref<TableRow[]>([]);
const attachmentRefreshKey = ref(0);
// T4-D4 (issue #533): F006 customer wants 原料消耗记录 visible on batch detail.
// Backend endpoint /processing/material-consumptions/batch/{productionBatchId} (MaterialConsumptionController:151)
// returns the consumption rows for this batch's production plan.
const consumptions = ref<TableRow[]>([]);
const yieldData = ref<any | null>(null);
const { t: evidenceText } = useT();
const batchCost = ref<BatchCostEvidence | null>(null);
const batchCostLoading = ref(false);
const batchCostError = ref('');
let costRequestSequence = 0;
let costPageActive = true;
const costActorRevision = ref(0);
watch([() => authStore.user?.id, () => authStore.currentRole, canViewPrice], () => { costActorRevision.value += 1; }, { flush: 'sync' });
const costIdentity = () => JSON.stringify([factoryId.value, batchId.value, costActorRevision.value]);
const costBatchMatches = computed(() => batch.value?.factoryId === factoryId.value
  && String(batch.value?.id) === String(batchId.value));
// G6/G7 Wave 4: 半成品库存 (WIP) — 每道工序中间品存量 (产出/已领/余额/状态)
const wipRows = ref<WipRowItem[]>([]);

// T140: 工序任务明细
const workProcessTasks = ref<WorkProcessTaskItem[]>([]);
// B7: 没有逐道报工任务时, 兼读加工环节记录 (processing_stage_records, 导入/环节录入写这里), 标明来源
const stageRecords = ref<StageRecordRow[]>([]);
// T140: 工序详情抽屉
const taskDrawerVisible = ref(false);
const selectedTask = ref<WorkProcessTaskItem | null>(null);

// 单元 F (F006 REQ-21): 分订单出成率 — 本订单下全部批次聚合 (弹窗惰性加载)
const orderYieldVisible = ref(false);
const orderYieldLoading = ref(false);
const orderYield = ref<OrderYieldSummary | null>(null);
const orderYieldError = ref('');
const supplementalCostsVisible = ref(false);
watch([costIdentity, canWrite], () => { supplementalCostsVisible.value = false; }, { flush: 'sync' });

// 缺陷 51: 生产计划列表「分配工序操作员」深链而来 (query.focusAssignment=1) 时,
// 滚动到并短暂高亮「工序明细」卡片 —— 不是每次进本页都触发, 只在带这个 query 时。
const isAssignmentDeepLinkHighlighted = ref(false);
let assignmentHighlightTimer: ReturnType<typeof setTimeout> | undefined;

async function maybeFocusAssignmentFromQuery(): Promise<void> {
  if (!shouldFocusAssignmentSection(route.query)) return;
  await nextTick();
  const target = document.querySelector<HTMLElement>('[data-testid="process-tasks-card"]');
  target?.scrollIntoView({ behavior: 'smooth', block: 'start' });
  isAssignmentDeepLinkHighlighted.value = true;
  if (assignmentHighlightTimer) clearTimeout(assignmentHighlightTimer);
  assignmentHighlightTimer = setTimeout(() => {
    isAssignmentDeepLinkHighlighted.value = false;
  }, 2600);
}

onMounted(() => {
  void loadData().then(() => {
    void maybeFocusAssignmentFromQuery();
  });
  // 指派下拉的候选人。⛔ 不能只定义不调用 —— 不加载 operators 的话下拉永远是空的,
  //    界面看着有入口, 点开一个人都没有。
  loadOperators();
});

async function loadData() {
  if (!factoryId.value || !batchId.value) return;

  loading.value = true;
  try {
    const [batchRes, timelineRes, yieldRes, wipRes, tasksRes, stagesRes] = await Promise.allSettled([
      get(`/${factoryId.value}/processing/batches/${batchId.value}`),
      get(`/${factoryId.value}/processing/batches/${batchId.value}/timeline`),
      get(`/${factoryId.value}/production/batches/${batchId.value}/yield`),
      getBatchWip(factoryId.value, batchId.value),
      getBatchWorkProcessTasks(factoryId.value, batchId.value),
      get(`/${factoryId.value}/processing/batches/${batchId.value}/stages`)
    ]);

    if (batchRes.status === 'fulfilled' && batchRes.value.success) {
      batch.value = batchRes.value.data;
      // Once we know productionBatchId (= batchId), load consumption records.
      // Endpoint path uses productionBatchId param name; for batches, batchId === productionBatchId.
      if (!isSettlementHistory.value) {
        await Promise.allSettled([loadConsumptions(), loadBatchCost()]);
      } else {
        consumptions.value = [];
      }
    } else {
      ElMessage.error(t('production.batches_detail.message_a5f5b350e633'));
    }

    if (timelineRes.status === 'fulfilled' && timelineRes.value.success) {
      timeline.value = timelineRes.value.data || [];
    }

    if (yieldRes.status === 'fulfilled' && yieldRes.value.success
        && yieldRes.value.data?.steps?.length > 0) {
      yieldData.value = yieldRes.value.data;
    } else {
      yieldData.value = null;
    }

    // G6/G7 Wave 4: WIP 库存行 (无则空数组 → WIP 区 v-if 隐藏, 诚实空态)
    if (wipRes.status === 'fulfilled' && wipRes.value.success && Array.isArray(wipRes.value.data)) {
      wipRows.value = wipRes.value.data;
    } else {
      wipRows.value = [];
    }

    // T140: 工序任务 (无则空数组 → 工序区显"暂未生成工序任务", 诚实空态)
    if (tasksRes.status === 'fulfilled' && tasksRes.value.success && Array.isArray(tasksRes.value.data)) {
      workProcessTasks.value = tasksRes.value.data;
    } else {
      workProcessTasks.value = [];
    }

    stageRecords.value = stagesRes.status === 'fulfilled' && stagesRes.value?.success && Array.isArray(stagesRes.value.data)
      ? (stagesRes.value.data as StageRecordRow[]).slice().sort((a, b) => (a.stageOrder ?? 999) - (b.stageOrder ?? 999))
      : [];
  } catch (error) {
    // Interceptor already shows specific sticky toast for ApiError.
    console.error('加载失败:', error);
  } finally {
    loading.value = false;
  }
}

async function loadConsumptions() {
  if (!factoryId.value || !batchId.value) return;
  try {
    const res = await get(`/${factoryId.value}/processing/material-consumptions/batch/${batchId.value}`);
    if (res.success && res.data) {
      consumptions.value = Array.isArray(res.data) ? res.data : (res.data.content || []);
    }
  } catch {
    // Interceptor shows toast. Consumption block gracefully hides via v-if length check.
  }
}

async function loadBatchCost() {
  const request = ++costRequestSequence;
  const identity = costIdentity();
  const expectedBatch = batch.value?.batchNumber;
  const isCurrent = () => costPageActive && request === costRequestSequence && identity === costIdentity()
    && costBatchMatches.value && batch.value?.batchNumber === expectedBatch;
  batchCost.value = null; batchCostError.value = ''; batchCostLoading.value = false;
  if (!factoryId.value || !expectedBatch || !costBatchMatches.value || !canViewPrice.value
      || !costPageActive || isSettlementHistory.value) return;
  batchCostLoading.value = true;
  try {
    const batchNumber = encodeURIComponent(String(expectedBatch));
    const res = await get<unknown>(`/${factoryId.value}/production/batches/${batchNumber}/cost-breakdown`);
    if (!isCurrent()) return;
    if (!res.success) throw new Error(res.message || t('production.batches_detail.text_bcda348e011f'));
    batchCost.value = readBatchCostEvidence(res.data, String(expectedBatch));
  } catch (failure) {
    if (isCurrent()) batchCostError.value = failure instanceof Error ? failure.message : t('production.batches_detail.text_020406747d35');
  } finally {
    if (isCurrent()) batchCostLoading.value = false;
  }
}

watch(costIdentity, () => { ++costRequestSequence; batchCost.value = null; batchCostError.value = ''; batchCostLoading.value = false; void loadBatchCost(); });
onDeactivated(() => { costPageActive = false; ++costRequestSequence; batchCost.value = null; batchCostLoading.value = false; });
onActivated(() => { if (!costPageActive) { costPageActive = true; void loadBatchCost(); } });
onBeforeUnmount(() => { costPageActive = false; ++costRequestSequence; });

function goBack() {
  router.push('/production/batches');
}

// Issue #760: 回 list 并提示打开 edit dialog (用 query 标识)
function goBackToListWithEdit() {
  router.push({
    path: '/production/batches',
    query: { editId: batchId.value },
  });
}

// 🔴 Bug2 修复 (fool-proof-design.md Rule 5 no-dead-end): 本页全程只读展示,
// 工时/工序数据的录入实际在「生产计划 → 逐道录入」抽屉 (plans/list.vue), 而不是这里。
// 之前用户走 批次→详情 路径完全找不到入口, 无任何提示 — 典型死胡同。
// 有 productionPlanId 时直接带 query 跳去生产计划页并自动打开对应计划的逐道录入抽屉
// (见 plans/list.vue::maybeOpenProcessEntryFromQuery); 没有关联计划时退化为跳转列表页
// + 提示手动查找, 而不是什么都不做。
function goToProcessEntry() {
  const planId = batch.value?.productionPlanId as string | undefined;
  if (planId) {
    router.push({ path: '/production/plans', query: { openProcessEntryPlan: String(planId) } });
  } else {
    ElMessage.info(t('production.batches_detail.message_2217bdbc8668'));
    router.push('/production/plans');
  }
}

function getStatusType(status: string) {
  const map: Record<string, string> = {
    PLANNED: 'info',
    PENDING: 'info',
    IN_PROGRESS: 'warning',
    PAUSED: 'warning',
    COMPLETED: 'success',
    CANCELLED: 'danger'
  };
  return map[status?.toUpperCase()] || 'info';
}

function getStatusText(status: string) {
  const map: Record<string, string> = {
    PLANNED: t('production.batches_detail.text_a8ea49009cbf'),
    PENDING: t('production.batches_detail.text_a8ea49009cbf'),
    IN_PROGRESS: t('production.batches_detail.text_efc42eb363bc'),
    PAUSED: t('production.batches_detail.text_eb0c326b60ae'),
    COMPLETED: t('production.batches_detail.text_f28461bb49c8'),
    CANCELLED: t('production.batches_detail.text_a37778f17c5f')
  };
  return map[status?.toUpperCase()] || status;
}

function getQualityStatusText(status: string) {
  const map: Record<string, string> = {
    PENDING_INSPECTION: t('production.batches_detail.text_f671b4fafb42'),
    INSPECTING: t('production.batches_detail.text_565a03d047ba'),
    NEEDS_REVIEW: t('production.batches_detail.text_7bf25421c6df'),
    PASSED: t('production.batches_detail.text_3fa9b684903a'),
    QUALIFIED: t('production.batches_detail.text_c84ad61b176d'),
    FAILED: t('production.batches_detail.text_08f69e042710'),
    PARTIAL_PASS: t('production.batches_detail.text_c01be65770c2'),
    REWORK_REQUIRED: t('production.batches_detail.text_222f4d0aa21c'),
    REWORKING: t('production.batches_detail.text_51999da281bd'),
    REWORK_COMPLETED: t('production.batches_detail.text_cc50f9a153ff'),
    SCRAPPED: t('production.batches_detail.text_59558db0c090')
  };
  return map[status?.toUpperCase()] || status || '-';
}

function getQualityStatusType(status: string) {
  const map: Record<string, string> = {
    PENDING_INSPECTION: 'info',
    INSPECTING: 'warning',
    NEEDS_REVIEW: 'warning',
    PASSED: 'success',
    QUALIFIED: 'success',
    FAILED: 'danger',
    PARTIAL_PASS: 'warning',
    REWORK_REQUIRED: 'danger',
    REWORKING: 'warning',
    REWORK_COMPLETED: 'warning',
    SCRAPPED: 'danger'
  };
  return map[status?.toUpperCase()] || 'info';
}

function formatNum(val: unknown, suffix = '') {
  if (val === null || val === undefined) return '-';
  const n = Number(val);
  return isNaN(n) ? '-' : n.toLocaleString('zh-CN') + suffix;
}

function formatCost(val: unknown) {
  if (val === null || val === undefined) return '-';
  const n = Number(val);
  return isNaN(n) ? '-' : '¥' + n.toLocaleString('zh-CN', { minimumFractionDigits: 2, maximumFractionDigits: 2 });
}

// A.6 逐道成本: null/未计算 → "—" (em dash, 不是 0/¥0); 与出成率表其他空值 (出成率/结转/人数/工时) 一致.
// 后端 cost 为 null 表示无法计算 (未配工价 / 无原料单价), 不应误显 ¥0.
function formatCostDash(val: unknown) {
  if (val === null || val === undefined) return '—';
  const n = Number(val);
  return isNaN(n) ? '—' : '¥' + n.toLocaleString('zh-CN', { minimumFractionDigits: 2, maximumFractionDigits: 2 });
}

function formatPercent(val: unknown) {
  if (val === null || val === undefined) return '-';
  const n = Number(val);
  return isNaN(n) ? '-' : n.toFixed(1) + '%';
}

// 适配单元5 (F006 传统报工): 数量类字段 null/undefined → "—" (em dash, 非 0).
// 用于损耗 / 留样 / 副产物数量等 — 后端 null 表示"未记录", 绝不能误显 0.
// 与 formatCostDash (带 ¥) 区分: 这个不带货币符号, 带可选单位后缀.
function fmtDash(val: unknown, suffix = '') {
  if (val === null || val === undefined) return '—';
  const n = Number(val);
  return isNaN(n) ? '—' : n.toLocaleString('zh-CN') + (suffix ? ' ' + suffix : '');
}

function formatDuration(minutes: number | null) {
  if (!minutes) return '-';
  const h = Math.floor(minutes / 60);
  const m = minutes % 60;
  return h > 0 ? t('production.batches_detail.text_5cc710270e96', [h, m > 0 ? m + t('production.batches_detail.text_bd957bc497aa') : '']) : t('production.batches_detail.text_e012bc50e7b2', [m]);
}

// 单元 F: 累计出成率 (0-1 小数) → 百分比文案; 跨单位不可比 (null) → "—"
function formatRateDash(rate: unknown) {
  if (rate === null || rate === undefined) return '—';
  const n = Number(rate);
  return isNaN(n) ? '—' : (n * 100).toFixed(1) + '%';
}

// 单元 F: 本批次是否挂在某生产计划 (有 productionPlanId 才能解析订单)
const hasOrderContext = computed(() => !!batch.value?.productionPlanId);

/**
 * 单元 F (F006 REQ-21 "以订单的模式呈现"): 打开"本订单整体出成率"弹窗。
 * 链路: batch.productionPlanId → GET 生产计划 (取 sourceOrderId) → GET 订单出成率聚合。
 * 惰性触发 (点击才查), 不影响详情页初始加载。无订单/无聚合 → 诚实空态文案。
 */
async function openOrderYield() {
  orderYieldVisible.value = true;
  if (orderYield.value || orderYieldLoading.value) return; // 已加载 / 加载中, 不重复请求
  orderYieldError.value = '';
  const planId = batch.value?.productionPlanId as string | undefined;
  if (!factoryId.value || !planId) {
    orderYieldError.value = t('production.batches_detail.text_db6c0bd174eb');
    return;
  }
  orderYieldLoading.value = true;
  try {
    // 1) 计划 → sourceOrderId
    const planRes = await get(`/${factoryId.value}/production-plans/${planId}`);
    const orderId = planRes.success ? (planRes.data?.sourceOrderId as string | undefined) : undefined;
    if (!orderId) {
      orderYieldError.value = t('production.batches_detail.text_555b1dd31555');
      return;
    }
    // 2) 订单 → 全部批次出成率聚合
    const res = await getOrderYieldSummary(factoryId.value, orderId);
    if (res.success && res.data) {
      orderYield.value = res.data;
    } else {
      orderYieldError.value = res.message || t('production.batches_detail.text_e918ed109f03');
    }
  } catch (error) {
    // 拦截器已弹 sticky toast; 这里给弹窗内兜底文案
    orderYieldError.value = t('production.batches_detail.text_e918ed109f03');
    console.error('加载订单出成率失败:', error);
  } finally {
    orderYieldLoading.value = false;
  }
}

// 单元3: 有 YIELD 数据时顶部展示末道合格产出；质量区仍展示批次总产量（含不良）。
const hasYield = computed(() => !!yieldData.value?.steps?.length);
const actualQuantityLabel = computed(() => hasYield.value ? t('production.batches_detail.text_8ef4733a9adc') : t('production.batches_detail.text_a98c596e050c'));
const displayActualQuantity = computed(() =>
  hasYield.value ? yieldData.value.lastStepOutput : batch.value?.actualQuantity);
const displayActualUnit = computed(() =>
  displayProcessUnit(hasYield.value ? yieldData.value.lastStepOutputUnit : batch.value?.unit));
// audit YIELD-1: 跨单位 cumulative=null 显 —, 不能 *100 (null*100===0 会误显 0.0%)
// P0-2: 跨单位且无 cumulative → 标"跨单位不可比, 需配产品标准克重" (诚实, 不显 0/—)
const cumulativeDisplay = computed(() => {
  const yd = yieldData.value;
  const r = yd?.cumulativeYieldRate;
  if (r != null) return formatPercent(r * 100);
  const inU = yd?.firstStepInputUnit;
  const outU = yd?.lastStepOutputUnit;
  // 用 sameUnit 而非字面比较: 「袋」与 bag 是同一个单位, 字面比较会误报「跨单位不可比」,
  // 而那句提示会把人引去配标准克重 —— 配了也没用, 因为根本不需要换算。
  if (inU != null && outU != null && !sameUnit(inU, outU)) {
    return t('production.batches_detail.text_62728f332414');
  }
  return '—';
});

// G8 Wave 4 (C): 进行中标注 — 在制半成品未计入成品, 出成率偏低且会变 (cumulativeYieldRate 仍是 A 完工口径)
const yieldInProgress = computed(() => yieldData.value?.inProgress === true);
const wipInProgressText = computed(() => {
  const yd = yieldData.value;
  if (!yd?.inProgress) return '';
  const q = yd.wipInProgressQuantity;
  if (q == null || Number(q) <= 0) return t('production.batches_detail.text_e871c2df4dab');
  const u = yd.wipInProgressUnit || '';
  return t('production.batches_detail.text_421f2f57d69c', [formatNum(q), u]);
});

// 适配单元5 (F006 传统报工 展示层): 逐道报工新增字段 — 证据照片 / 工时段 / 副产物 / 损耗 / 留样.
// 因主表已有 11 列, 再加 5 列会过宽 → 用 el-table type="expand" 展开行承载这些细节,
// 主行仅保留核心出成率数字 + 小缩略图 + 📷 计数, 由工厂管理者按需展开.
// 下列 helper 统一判空 (null/空数组 → false), 避免模板里散落判断.
function stepPhotos(row: Record<string, unknown>): string[] {
  const p = row?.photos;
  return Array.isArray(p) ? (p as string[]).filter((u) => !!u) : [];
}
// 单元3 (F006 三阶段): 投入照片 / 产出照片 分组 (后端 BatchYieldDTO.steps[].inputPhotos / outputPhotos).
// 各自独立 lightbox 画廊; 空数组/null → []. legacy 行两组都空时回退到合并的 photos (见 stepLegacyFallbackPhotos).
type EvidenceMediaKind = 'image' | 'video';
interface EvidenceMediaItem {
  url: string;
  error?: string;
  kind: EvidenceMediaKind;
}

function isEvidenceVideoUrl(url: string): boolean {
  const clean = String(url || '').split(/[?#]/)[0]?.toLowerCase() || '';
  return /\.(mp4|mov|m4v|webm)$/.test(clean);
}

function evidenceMediaItem(stored: string): EvidenceMediaItem {
  const link = businessMediaLink(stored, yieldData.value?.photoDisplay, factoryId.value);
  return {
    url: link.url ?? '',
    error: link.url ? undefined : link.error ?? evidenceText('common.attachmentlist.previewUnavailable'),
    kind: isEvidenceVideoUrl(stored) ? 'video' : 'image',
  };
}

function evidenceMediaItems(urls: string[]): EvidenceMediaItem[] {
  return urls.map(evidenceMediaItem);
}

function evidenceImageUrls(urls: string[]): string[] {
  return evidenceMediaItems(urls).filter(item => item.kind === 'image' && item.url).map(item => item.url);
}

function evidenceImageInitialIndex(urls: string[], url: string): number {
  const idx = evidenceImageUrls(urls).indexOf(url);
  return idx >= 0 ? idx : 0;
}

function firstEvidenceMedia(row: Record<string, unknown>): EvidenceMediaItem | null {
  return evidenceMediaItems(stepPhotos(row))[0] || null;
}

function stepInputPhotos(row: Record<string, unknown>): string[] {
  const p = row?.inputPhotos;
  return Array.isArray(p) ? (p as string[]).filter((u) => !!u) : [];
}
function stepOutputPhotos(row: Record<string, unknown>): string[] {
  const p = row?.outputPhotos;
  return Array.isArray(p) ? (p as string[]).filter((u) => !!u) : [];
}
// T161: per-photo annotation helpers — null-safe, backward-compat (old records have no annotations)
interface PhotoAnnotation { url?: string; label?: string | null; note?: string | null }
function stepInputPhotoAnnotations(row: Record<string, unknown>): (PhotoAnnotation | null)[] {
  const a = row?.inputPhotoAnnotations;
  return Array.isArray(a) ? (a as (PhotoAnnotation | null)[]) : [];
}
function stepOutputPhotoAnnotations(row: Record<string, unknown>): (PhotoAnnotation | null)[] {
  const a = row?.outputPhotoAnnotations;
  return Array.isArray(a) ? (a as (PhotoAnnotation | null)[]) : [];
}
// legacy 回退: 旧数据无 input/output 分组 (两组都空), 仍用合并 photos 兜底展示, 不丢历史证据.
function hasSplitPhotos(row: Record<string, unknown>): boolean {
  return stepInputPhotos(row).length > 0 || stepOutputPhotos(row).length > 0;
}
function stepLegacyFallbackPhotos(row: Record<string, unknown>): string[] {
  return hasSplitPhotos(row) ? [] : stepPhotos(row);
}
// 单元3 (F006 三阶段): 道阶段标记 — AWAITING_INPUT 待投料 / IN_PRODUCTION 生产中 / COMPLETED 已完工.
// null (legacy 无阶段字段) → 不显示徽标.
function phaseTag(phase: unknown): { text: string; type: 'info' | 'warning' | 'success' } | null {
  const map: Record<string, { text: string; type: 'info' | 'warning' | 'success' }> = {
    AWAITING_INPUT: { text: t('production.batches_detail.text_43f8ddad4c9e'), type: 'info' },
    IN_PRODUCTION: { text: t('production.batches_detail.text_efc42eb363bc'), type: 'warning' },
    COMPLETED: { text: t('production.batches_detail.text_c7161add6832'), type: 'success' }
  };
  const key = typeof phase === 'string' ? phase.toUpperCase() : '';
  return map[key] || null;
}
function stepSegments(row: Record<string, unknown>): Array<Record<string, unknown>> {
  const s = row?.laborSegments;
  return Array.isArray(s) ? (s as Array<Record<string, unknown>>) : [];
}
function stepByproducts(row: Record<string, unknown>): Array<Record<string, unknown>> {
  const b = row?.byproducts;
  return Array.isArray(b) ? (b as Array<Record<string, unknown>>) : [];
}
// 某道是否有任意传统报工细节 (决定展开行是否有内容显示, 无则展示"本道无补充明细")
function hasTraditionalDetail(row: Record<string, unknown>): boolean {
  return (
    stepPhotos(row).length > 0 ||
    stepInputPhotos(row).length > 0 ||
    stepOutputPhotos(row).length > 0 ||
    stepSegments(row).length > 0 ||
    stepByproducts(row).length > 0 ||
    row?.processedQuantity != null ||
    row?.stageOutputQuantity != null ||
    row?.segmentWasteQuantity != null ||
    row?.wasteQuantity != null ||
    row?.sampleRetainQuantity != null
  );
}
// 工时段单行文案: "08:00-10:00 3人 焯水" (note 可缺省)
function segmentQtyText(seg: Record<string, unknown>, qtyKey: string, unitKey: string, label: string): string {
  const qty = seg?.[qtyKey];
  if (qty == null || String(qty).trim() === '') return '';
  const unit = (seg?.[unitKey] as string) || '';
  return `${label}${fmtDash(qty)}${unit}`;
}
function segmentText(seg: Record<string, unknown>): string {
  const st = (seg?.startTime as string) || '';
  const et = (seg?.endTime as string) || '';
  const time = st || et ? `${st || '?'}-${et || '?'}` : '';
  const hc = seg?.headcount != null ? t('production.batches_detail.text_68b116d4486c', [seg.headcount]) : '';
  const note = (seg?.note as string) || '';
  return [time, hc, note].filter((x) => !!x).join(' ') || '—';
}
// 副产物单条文案: "料头 24.2kg"
function byproductText(bp: Record<string, unknown>): string {
  const name = (bp?.name as string) || t('production.batches_detail.text_429a76426c21');
  const qty = bp?.quantity != null ? fmtDash(bp.quantity) : '—';
  const unit = (bp?.unit as string) || '';
  return `${name} ${qty}${unit ? unit : ''}`.trim();
}
// 批次级总损耗 / 总留样是否需在 KPI 汇总区显示 (任一非 null)
const hasBatchTraditionalSummary = computed(() => {
  const yd = yieldData.value;
  return !!yd && (yd.totalWaste != null || yd.totalSampleRetain != null);
});

// T161: 批次所有逐道报工证据照片/视频 — 跨步骤平铺 (用于总数徽章 + 报工证据相册卡).
// 覆盖三种来源: inputPhotos (三阶段投入) / outputPhotos (三阶段产出) / photos (legacy 合并).
// legacy 行 (input+output 都空) 只取 photos 避免重复计数.
interface GalleryItem extends EvidenceMediaItem {
  processOrder: number;
  processName: string;
  phase: 'input' | 'output' | 'legacy';
}

const evidenceGallery = computed((): GalleryItem[] => {
  const steps: Record<string, unknown>[] = yieldData.value?.steps ?? [];
  const items: GalleryItem[] = [];
  const seen = new Set<string>();

  for (const step of steps) {
    const order = (step.processOrder as number) ?? 0;
    const name = (step.processName as string) || t('production.batches_detail.text_cf59ba2e28ee', [order]);

    const addUrls = (urls: string[], phase: GalleryItem['phase']) => {
      for (const url of urls) {
        if (url && !seen.has(url)) {
          seen.add(url);
          items.push({ ...evidenceMediaItem(url), processOrder: order, processName: name, phase });
        }
      }
    };

    const inPhotos = stepInputPhotos(step);
    const outPhotos = stepOutputPhotos(step);
    if (inPhotos.length > 0 || outPhotos.length > 0) {
      // Split-phase data: add input then output
      addUrls(inPhotos, 'input');
      addUrls(outPhotos, 'output');
    } else {
      // Legacy data: use combined photos
      addUrls(stepPhotos(step), 'legacy');
    }
  }
  return items;
});

const totalEvidenceCount = computed(() => evidenceGallery.value.length);
const hasEvidenceGallery = computed(() => hasYield.value && totalEvidenceCount.value > 0);

// Gallery lightbox: image-only URLs in order (for el-image preview-src-list)
const galleryImageUrls = computed(() => evidenceGallery.value.filter(i => i.kind === 'image' && i.url).map(i => i.url));

function galleryImageInitialIndex(url: string): number {
  const idx = galleryImageUrls.value.indexOf(url);
  return idx >= 0 ? idx : 0;
}

function phaseLabel(phase: GalleryItem['phase']): string {
  if (phase === 'input') return t('production.batches_detail.text_21477bfd41fb');
  if (phase === 'output') return t('production.batches_detail.text_4c97f9db086d');
  return t('production.batches_detail.text_d883c636d3f8');
}

// G6/G7 Wave 4: WIP 区 — 仅有 WIP 行时显示
const hasWip = computed(() => wipRows.value.length > 0);
function getWipStatusText(status: string) {
  const map: Record<string, string> = {
    AVAILABLE: t('production.batches_detail.text_31289236938e'),
    DEPLETED: t('production.batches_detail.text_676c26eee379'),
    RETURNED: t('production.batches_detail.text_2e46e85c142b')
  };
  return map[status?.toUpperCase()] || status || '-';
}
function getWipStatusType(status: string) {
  const map: Record<string, string> = {
    AVAILABLE: 'success',
    DEPLETED: 'info',
    RETURNED: 'warning'
  };
  return map[status?.toUpperCase()] || 'info';
}

// P0-2 review fix / D-W-01: 计划量单位 (plannedUnit) 与批次单位不是同一个单位时, 后端把 efficiency
// 置 null (跨单位无意义); unitCost 照算 (金额 ÷ 产出数量 = 元/产出单位, 与计划量无关)。
// 「是不是同一个单位」以后端为准 (单位契约归一, 千克 ≡ kg): 后端给了效率就显示; 只有效率为空、且两个
// 写法确实不同时才显「跨单位不可比」, 而非裸 "-" (易误读为"无数据")。镜像 cumulativeDisplay 跨单位做法。
const isCrossUnit = computed(() => {
  const pu = batch.value?.plannedUnit;
  const u = batch.value?.unit;
  return batch.value?.efficiency == null && pu != null && pu !== '' && u != null && pu !== u;
});
/**
 * 良品率 —— ⚠️ 只在【良品数量已知】时才显示。
 *
 * 🔴 2026-08-26 实测: `batch.yieldRate` 这一列被【两个不同口径】写:
 *   · ProductionBatch.calculateMetrics(): yieldRate = 良品数 / 实际产量  (良品率)
 *   · ClerkProcessEntryServiceImpl:754:   yieldRate = 逐道产出 / 投入     (出成率)
 * 而本页把它标成「良品率」。批次 10823 就是后者写的: 逐道 8kg 投入 → 8kg 产出,
 * 于是页面显示「良品率 100.0%」—— 而它的 good_quantity 是 NULL, 真实良品率【不知道】。
 *
 * 「没人填不良品」已在 V20260826_05/06 从库里清成 NULL, 但派生的这个率还在替它说谎。
 * 本仓规则原话: 毛利对了不算, 毛利率对了才算 —— 修复要按最不显眼的那个验收。
 *
 * ⇒ 良品率的定义就是 良品/实际。良品数未知时它【不可知】, 一律显示 —,
 *   ⛔ 不拿一个别的口径的数去填这个位置。出成率另有「累计出成率」那张卡片。
 */
const goodRateDisplay = computed(() => {
  const b = batch.value;
  if (!b || b.goodQuantity == null) return '—';
  return formatPercent(b.yieldRate);
});
/** 良品数未知时不上色 —— 否则「未知」会被涂成绿色, 看起来像达标。 */
const goodRateKnown = computed(() => batch.value?.goodQuantity != null);

// B4/B5: 计划数量列的真实含义 (理论产能 / 计划数量) 与完成比例口径 (含不良总产量 ÷ 它), 见 plannedQuantityBasis.ts
const plannedBasis = computed(() => plannedBasisOf(batch.value));
const plannedQuantityLabel = computed(() => plannedLabel(plannedBasis.value));
const plannedQuantityDisplay = computed(() => {
  const planned = plannedQuantityOrNull(batch.value);
  return planned == null ? '—' : formatNum(planned);
});
const efficiencyDisplay = computed(() =>
  isCrossUnit.value ? t('production.batches_detail.text_3b1bb2554794') : formatPercent(completionRatioPercent(batch.value)));
const costEvidenceState = computed(() => batchCostState(
  costBatchMatches.value ? batchCost.value : null, batchCostLoading.value, batchCostError.value,
  authStore, permissionStore,
));
const optionalMissing = computed(() => costEvidenceState.value === 'OPTIONAL_MISSING');
const recordedRate = computed(() => {
  const row = batch.value;
  if (!optionalMissing.value || !row || row.costIncomplete !== false || row.priceMasked
    || isAnyProcessSecretHidden(row, ['unitCost', 'totalCost']) || row.unit !== displayCostUnit.value
    || !Number.isFinite(row.totalCost) || row.totalCost < 0
    || !Number.isFinite(row.unitCost) || row.unitCost < 0) return null;
  return `${row.unitCost.toFixed(4)} CNY/${row.unit}`;
});
const costAmountsVisible = computed(() => optionalMissing.value || costEvidenceState.value === 'COMPLETE' || costEvidenceState.value === 'PARTIAL');
// 补录入口的资格与“完整金额可展示”是两件事：PARTIAL/UNVERIFIED 且服务明确缺少
// 设备/其他成本时，允许有价格权限的本批次生产负责人打开原生 dialog 补齐；金额展示仍由
// batchCostState 严格门控，不在这里伪造 COMPLETE 或成本数值。
const costSupplementalEditable = computed(() => {
  const evidence = batchCost.value;
  if (!evidence || evidence.priceMasked === true || !costBatchMatches.value) return false;
  if (costEvidenceState.value === 'COMPLETE') return true;
  if (!['PARTIAL', 'UNVERIFIED', 'OPTIONAL_MISSING'].includes(String(costEvidenceState.value))) return false;
  const missing = evidence.missingCostItems || [];
  return missing.some((item) => ['EQUIPMENT_COST', 'OTHER_COST'].includes(item.split(':')[0] || ''))
    || (evidence.calculationStatus === 'PARTIAL' && (evidence.equipmentCost == null || evidence.otherCost == null));
});
const closedLoopCost = computed(() => costAmountsVisible.value ? batchCost.value : null);
const costIsPartial = computed(() => costEvidenceState.value === 'PARTIAL');
const missingCostLabels = computed(() => missingBatchCostLabels(closedLoopCost.value?.missingCostItems));
const totalCostLabel = computed(() => costIsPartial.value ? t('production.batches_detail.text_79b6d23a5682') : t('production.batches_detail.text_1cbf29d3944c'));
const unitCostLabel = computed(() => costIsPartial.value ? t('production.batches_detail.text_b38e3226842e') : t('production.batches_detail.text_489ac430bd31'));
const sellableUnitCostLabel = computed(() => costIsPartial.value ? t('production.batches_detail.text_34f2ec6d28cf') : t('production.batches_detail.text_806d9bd78350'));
const displayMaterialCost = computed(() => closedLoopCost.value?.rawMaterialCost);
const displayLaborCost = computed(() => closedLoopCost.value?.laborCost);
const displayEquipmentCost = computed(() => closedLoopCost.value?.equipmentCost);
const displayOtherCost = computed(() => closedLoopCost.value?.otherCost);
const displayTotalCost = computed(() => costIsPartial.value ? closedLoopCost.value?.knownCostSubtotal : closedLoopCost.value?.totalCost);
const displayUnitCost = computed(() => costIsPartial.value ? closedLoopCost.value?.knownPerBoxCost : closedLoopCost.value?.perBoxCost);
const displayCostUnit = computed(() => displayProcessUnit(closedLoopCost.value?.costDenominatorUnit || closedLoopCost.value?.outputUnit || batch.value?.unit));
const unitCostDisplay = computed(() => {
  if (costEvidenceState.value === 'LOADING') return t('production.batches_detail.text_465c03b272ea');
  if (costEvidenceState.value === 'ERROR') return t('production.batches_detail.text_6aa27f14bff1');
  if (costEvidenceState.value === 'MASKED') return t('production.batches_detail.text_084270f54da2');
  if (costEvidenceState.value === 'SECRET') return PROCESS_SECRET_LABEL;
  if (costEvidenceState.value === 'UNVERIFIED') return t('production.batches_detail.text_33df16b4afab');
  return costAmountsVisible.value ? `${formatCost(displayUnitCost.value)}/${displayCostUnit.value}` : t('production.batches_detail.text_497c85690c4c');
});

async function handleSupplementalCostsSaved(): Promise<void> {
  await loadData();
}

// T140: 工序任务 helpers
function getTaskStatusText(status: string): string {
  const map: Record<string, string> = {
    PENDING: t('production.batches_detail.text_21f6d811a57c'),
    IN_PROGRESS: t('production.batches_detail.text_dc9591e56d50'),
    COMPLETED: t('production.batches_detail.text_c7161add6832'),
    SKIPPED: t('production.batches_detail.text_71e95b289aad'),
    CANCELLED: t('production.batches_detail.text_a37778f17c5f')
  };
  return map[status?.toUpperCase()] || status || '-';
}

function getTaskStatusType(status: string): 'info' | 'primary' | 'success' | 'warning' | 'danger' {
  const map: Record<string, 'info' | 'primary' | 'success' | 'warning' | 'danger'> = {
    PENDING: 'info',
    IN_PROGRESS: 'primary',
    COMPLETED: 'success',
    SKIPPED: 'warning',
    CANCELLED: 'danger'
  };
  return map[status?.toUpperCase()] || 'info';
}

function openTaskDrawer(task: WorkProcessTaskItem) {
  selectedTask.value = task;
  taskDrawerVisible.value = true;
}

function getTimelineIcon(type: string) {
  const map: Record<string, string> = {
    CREATED: 'primary',
    STARTED: 'primary',
    PAUSED: 'warning',
    RESUMED: 'primary',
    COMPLETED: 'success',
    CANCELLED: 'danger'
  };
  return map[type?.toUpperCase()] || 'primary';
}

// ===== SP2: 整单撤回 =====
const reversalDialogVisible = ref(false);
const reversalSubmitting = ref(false);
const reversalError = ref<{ message: string; actionHint?: string } | null>(null);

const REVERSAL_REASONS = [
  '录入错误',
  '产品变更',
  '质量问题',
  '计划调整',
  '其他',
] as const;
const reversalReasonSelected = ref('录入错误');
const reversalReasonLabel = computed(() => ({
  '录入错误': t('production.batches_detail.text_df8269972ba9'),
  '产品变更': t('production.batches_detail.text_41514121d5da'),
  '质量问题': t('production.batches_detail.text_0f22786cfc73'),
  '计划调整': t('production.batches_detail.text_a93962504ddd'),
  '其他': t('production.batches_detail.text_d2909f1647e7'),
} as Record<string, string>)[reversalReasonSelected.value]);
const reversalReasonOther = ref('');

function openReversalDialog() {
  reversalError.value = null;
  reversalReasonSelected.value = '录入错误';
  reversalReasonOther.value = '';
  reversalDialogVisible.value = true;
}

async function submitReversal() {
  if (!factoryId.value || !batchId.value) return;

  const selected = reversalReasonSelected.value;
  const other = reversalReasonOther.value.trim();
  const reason = selected === '其他'
    ? (other || '其他')
    : (other ? `${selected}: ${other}` : selected);

  reversalSubmitting.value = true;
  reversalError.value = null;

  try {
    const res = await post(`/${factoryId.value}/processing/batches/${batchId.value}/reversal`, { reason });
    reversalDialogVisible.value = false;

    if (res.data && (res.data as { status?: string }).status === 'DONE') {
      ElMessage.success(t('production.batches_detail.message_1c2ea2268861'));
    } else {
      ElMessage.success(t('production.batches_detail.message_f897b33a9024'));
    }
    // 刷新详情页数据
    loadData();
  } catch (e: unknown) {
    // 409: 守卫拦截 — 显示后端真实 message + next action (fool-proof Rule 5)
    const err = e as { status?: number; message?: string; actionHint?: string };
    if (err?.status === 409) {
      const msg = err.message || t('production.batches_detail.text_d08c27ac5922');
      reversalError.value = {
        message: msg,
        actionHint: err.actionHint || undefined,
      };
      // sticky toast (duration:0 已由 request.ts interceptor 处理)
    }
    // 其他错误由 interceptor 已 toast，无需重复
  } finally {
    reversalSubmitting.value = false;
  }
}

function goToReversalList() {
  router.push('/production/reversals');
}
</script>

<template>
  <div class="page-wrapper" v-loading="loading">
    <!-- Empty state -->
    <UCard v-if="!loading && !batch" >
      <UEmpty :description="t('production.batches_detail.description_d340b4b35eec')">
        <UButton color="neutral" variant="outline" @click="goBack">{{ t('production.batches_detail.action_e9d5ca6c1406') }}</UButton>
      </UEmpty>
    </UCard>

    <template v-if="batch">
      <!-- Header -->
      <div class="detail-header">
        <div class="header-left">
          <CompatButton :icon="ArrowLeft" @click="goBack">{{ t('production.batches_detail.action_572cf45ba436') }}</CompatButton>
          <h2 class="batch-title">{{ batch.batchNumber }}</h2>
          <UBadge variant="soft" v-if="isSettlementHistory" color="info" size="lg">
            {{ evidenceText('production.batchHistory.archived') }}
          </UBadge>
          <CompatTag v-else :type="getStatusType(batch.status)" size="large">
            {{ getStatusText(batch.status) }}
          </CompatTag>
          <!-- Issue #760: 显式标记当前模式 -->
          <CompatTag :type="isEditMode ? 'warning' : 'info'" size="large" effect="plain">
            {{ isEditMode ? t('production.batches_detail.text_20fe85fc53f8') : t('production.batches_detail.text_1058a0bf8739') }}
          </CompatTag>
        </div>
        <div style="display:flex;gap:8px">
          <!-- Issue #760: edit mode 提供回 list 触发 edit dialog 的入口 -->
          <UButton
            v-if="isEditMode"
            color="primary"
            variant="outline"
            @click="goBackToListWithEdit"
          >{{ t('production.batches_detail.action_eb54be92563a') }}</UButton>
          <!-- SP2: 整单撤回入口 — 仅对未取消批次显示 -->
          <UButton
            v-if="batch && batch.status !== 'CANCELLED' && canWrite"
            color="error"
            variant="outline"
            @click="openReversalDialog"
          >{{ t('production.batches_detail.action_05963ba6f90b') }}</UButton>
          <!-- Bug2 修复: 本页只读, 报工/工时录入入口在生产计划页, 头部加直达按钮 (次入口, 主提示见下方 banner) -->
          <UButton v-if="canOpenPlanEntry" color="success" variant="outline" @click="goToProcessEntry">{{ t('production.batches_detail.action_520fbde6f905') }}</UButton>
          <CompatButton :icon="Refresh" @click="loadData">{{ t('production.batches_detail.action_aee887434131') }}</CompatButton>
        </div>
      </div>

      <CompatAlert v-if="isSettlementHistory" type="info" :closable="false" show-icon>
        <template #title>
          {{ batch.replacementSettlementNumber == null
            ? evidenceText('production.batchHistory.awaitingReplacement')
            : evidenceText('production.batchHistory.replaced', { number: batch.replacementSettlementNumber }) }}
          <RouterLink
            v-if="batch.replacementBatchId != null"
            :to="{ name: 'ProductionBatchDetail', params: { id: String(batch.replacementBatchId) } }"
            class="ml-2 text-primary underline"
          >{{ evidenceText('production.batchHistory.openReplacement') }}</RouterLink>
        </template>
      </CompatAlert>

      <!-- Bug2 修复 (fool-proof-design.md Rule 5): 本页全程只读, 明确告知报工/工时录入的真实入口,
           避免用户走"批次→详情"这条路径却找不到任何写入功能 (死胡同) -->
      <CompatAlert
        v-if="canOpenPlanEntry"
        type="info"
        :closable="false"
        show-icon
        style="margin-bottom: 16px"
      >
        <template #title>
          {{ t('production.batches_detail.text_19fccda72283') }}
          <UButton color="primary" variant="link" @click="goToProcessEntry">{{ t('production.batches_detail.action_502ee7cce5b5') }}</UButton>
        </template>
      </CompatAlert>

      <!-- KPI Cards -->
      <div class="kpi-row">
        <div class="kpi-card">
          <div class="kpi-label" data-testid="batch-planned-label">{{ plannedQuantityLabel }}</div>
          <div class="kpi-value" data-testid="batch-planned-value">{{ plannedQuantityDisplay }}</div>
          <div v-if="plannedQuantityDisplay !== '—'" class="kpi-unit">{{ displayProcessUnit(batch.unit) }}</div>
        </div>
        <div class="kpi-card">
          <div class="kpi-label">{{ actualQuantityLabel }}</div>
          <div class="kpi-value" :class="{ 'text-success': Number(displayActualQuantity) > 0 }">
            {{ formatNum(displayActualQuantity) }}
          </div>
          <div class="kpi-unit">{{ displayActualUnit }}</div>
        </div>
        <div v-if="hasYield" class="kpi-card">
          <div class="kpi-label">
            {{ yieldInProgress ? t('production.batches_detail.text_8dfd37b4ae73') : t('production.batches_detail.text_a87227abddea') }}
          </div>
          <div class="kpi-value">{{ cumulativeDisplay }}</div>
        </div>
        <div class="kpi-card">
          <div class="kpi-label">{{ t('production.batches_detail.text_2f7dfd0081c4') }}</div>
          <div class="kpi-value" :class="{
            'text-success': goodRateKnown && batch.yieldRate >= 95,
            'text-warning': goodRateKnown && batch.yieldRate >= 80 && batch.yieldRate < 95,
            'text-danger': goodRateKnown && batch.yieldRate > 0 && batch.yieldRate < 80
          }">
            {{ goodRateDisplay }}
          </div>
        </div>
        <div class="kpi-card">
          <div class="kpi-label">{{ completionRatioLabel(plannedBasis) }}</div>
          <div class="kpi-value">{{ efficiencyDisplay }}</div>
        </div>
        <div v-if="canViewPrice" class="kpi-card">
          <div class="kpi-label">{{ unitCostLabel }}</div>
          <div class="kpi-value">{{ unitCostDisplay }}</div>
          <div v-if="recordedRate">{{ t('production.batches_detail.recordedRate') }} {{ recordedRate }}</div>
          <div v-if="optionalMissing" class="cost-partial-note">{{ t('production.batches_detail.optionalMissing') }} {{ missingCostLabels.join(', ') }}</div>
        </div>
      </div>

      <!-- Detail Sections -->
      <div class="detail-grid">
        <!-- Basic Info -->
        <UCard  class="detail-card">
          <template #header>
            <span class="section-title">{{ t('production.batches_detail.text_e8df05872569') }}</span>
          </template>
          <CompatDescriptions :column="2" border>
            <CompatDescriptionsItem :label="t('production.batches_detail.label_cb5386f1a98a')">{{ batch.batchNumber }}</CompatDescriptionsItem>
            <CompatDescriptionsItem :label="t('production.batches_detail.label_0b3894ed2a38')">{{ batch.productName || batch.productType || '-' }}</CompatDescriptionsItem>
            <CompatDescriptionsItem :label="t('production.batches_detail.label_47f008c2b74d')">
              <CompatTag :type="getStatusType(batch.status)" size="small">
                {{ getStatusText(batch.status) }}
              </CompatTag>
            </CompatDescriptionsItem>
            <CompatDescriptionsItem :label="t('production.batches_detail.label_a19057a3d4b3')">
              <div data-testid="batch-quality-evidence">
                <CompatTag v-if="batch.qualityStatus" :type="getQualityStatusType(batch.qualityStatus)" size="small">
                  {{ getQualityStatusText(batch.qualityStatus) }}
                </CompatTag>
                <span v-else>{{ t('production.batches_detail.text_f1caa7c37163') }}</span>
                <UButton v-if="canViewBatchQuality" variant="link" color="primary" @click="openBatchQuality">{{ t('production.batches_detail.action_2f624affae13') }}</UButton>
                <p class="quality-evidence-note">{{ t('production.batches_detail.text_b0215a6b3ab9') }}</p>
              </div>
            </CompatDescriptionsItem>
            <CompatDescriptionsItem :label="t('production.batches_detail.label_a525346277ed')">{{ batch.supervisorName || '-' }}</CompatDescriptionsItem>
            <CompatDescriptionsItem :label="t('production.batches_detail.label_700ccdd38166')">{{ batch.workerCount || '-' }} {{ t('production.batches_detail.text_50f5d65d5729') }}</CompatDescriptionsItem>
            <CompatDescriptionsItem :label="t('production.batches_detail.label_c6d4c9d05284')">{{ batch.equipmentName || '-' }}</CompatDescriptionsItem>
            <CompatDescriptionsItem :label="t('production.batches_detail.label_1a0937e52b77')">{{ formatDuration(batch.workDurationMinutes) }}</CompatDescriptionsItem>
            <CompatDescriptionsItem :label="t('production.batches_detail.label_6a9906c79f26')">{{ formatDateTime(batch.startTime) }}</CompatDescriptionsItem>
            <CompatDescriptionsItem :label="t('production.batches_detail.label_f50276449943')">{{ formatDateTime(batch.endTime) }}</CompatDescriptionsItem>
            <CompatDescriptionsItem :label="t('production.batches_detail.label_07ec86e0f1d4')">{{ formatDateTime(batch.createdAt) }}</CompatDescriptionsItem>
            <CompatDescriptionsItem :label="t('production.batches_detail.label_0a5f9a892960')">{{ formatDateTime(batch.updatedAt) }}</CompatDescriptionsItem>
            <CompatDescriptionsItem v-if="batch.notes" :label="t('production.batches_detail.label_daede9881787')" :span="2">{{ batch.notes }}</CompatDescriptionsItem>
          </CompatDescriptions>
        </UCard>

        <!-- S3-16 锅次 -->
        <ProductionPotsPanel
          v-if="factoryId && Number.isSafeInteger(Number(batch.id))"
          :factory-id="factoryId"
          :production-batch-id="Number(batch.id)"
          :batch-number="String(batch.batchNumber ?? '')"
          :can-write="canWrite"
        />

        <!-- Quantity & Quality -->
        <UCard  class="detail-card">
          <template #header>
            <span class="section-title">{{ t('production.batches_detail.text_3ae4af6cecf2') }}</span>
          </template>
          <CompatDescriptions :column="2" border>
            <CompatDescriptionsItem :label="plannedQuantityLabel">
              <template v-if="plannedQuantityDisplay !== '—'">{{ plannedQuantityDisplay }} {{ displayProcessUnit(batch.unit) }}</template>
              <span v-else>—</span>
            </CompatDescriptionsItem>
            <CompatDescriptionsItem :label="t('production.batches_detail.label_a066e03cd3ac')">{{ formatNum(batch.actualQuantity) }} {{ displayProcessUnit(batch.unit) }}</CompatDescriptionsItem>
            <CompatDescriptionsItem :label="t('production.batches_detail.label_58ecf71f4aec')">{{ formatNum(batch.goodQuantity) }} {{ displayProcessUnit(batch.unit) }}</CompatDescriptionsItem>
            <CompatDescriptionsItem :label="t('production.batches_detail.label_f216e34e8c99')">
              <span :class="{ 'text-danger': batch.defectQuantity > 0 }">
                {{ formatNum(batch.defectQuantity) }} {{ displayProcessUnit(batch.unit) }}
              </span>
            </CompatDescriptionsItem>
            <CompatDescriptionsItem :label="t('production.batches_detail.label_2f7dfd0081c4')">
              <span :class="{
                'text-success': goodRateKnown && batch.yieldRate >= 95,
                'text-warning': goodRateKnown && batch.yieldRate >= 80 && batch.yieldRate < 95,
                'text-danger': goodRateKnown && batch.yieldRate > 0 && batch.yieldRate < 80
              }">
                {{ goodRateDisplay }}
              </span>
            </CompatDescriptionsItem>
            <CompatDescriptionsItem :label="completionRatioLabel(plannedBasis)">
              {{ efficiencyDisplay }}（{{ completionRatioHint(plannedBasis) }}）
            </CompatDescriptionsItem>
          </CompatDescriptions>
        </UCard>

        <!-- Cost Breakdown: only the current authoritative batch response can supply money. -->
        <UCard v-if="canViewPrice && !isSettlementHistory"  class="detail-card" data-testid="batch-cost-evidence">
          <template #header>
            <div class="cost-card-header">
              <div class="cost-card-title">
                <span class="section-title">{{ t('production.batches_detail.text_39ad2cb2ea85') }}</span>
                <UBadge v-if="costIsPartial" color="warning" size="sm" variant="outline">{{ t('production.batches_detail.text_bce44106d851') }}</UBadge>
              </div>
              <UButton
                v-if="canWrite && batch.productionPlanId && batch.status === 'COMPLETED'"
                :disabled="!costSupplementalEditable"
                data-testid="supplemental-costs-open" color="primary" variant="outline" size="sm" @click="supplementalCostsVisible = true"
              >{{ t('production.batches_detail.action_8c2f2ea449e1') }}</UButton>
            </div>
          </template>
          <CompatSkeleton v-if="batchCostLoading" :rows="3" animated />
          <CompatAlert v-else-if="batchCostError" :title="t('production.batches_detail.text_7d6f4d6db34a', [batchCostError])" type="error" :closable="false">
            <UButton color="neutral" variant="outline" size="sm" @click="loadBatchCost">{{ t('production.batches_detail.action_757fcddb5ede') }}</UButton>
          </CompatAlert>
          <CompatAlert v-else-if="costEvidenceState === 'MASKED'" :title="t('production.batches_detail.title_76cfe59e28e3')" type="warning" :closable="false" />
          <CompatAlert v-else-if="costEvidenceState === 'SECRET'" :title="t('production.batches_detail.title_bc1b98861621')" type="info" :closable="false" />
          <UEmpty v-else-if="costEvidenceState === 'NO_DATA'" :description="t('production.batches_detail.description_369e8f5a919f')">
            <UButton color="neutral" variant="outline" size="sm" @click="loadBatchCost">{{ t('production.batches_detail.action_757fcddb5ede') }}</UButton>
          </UEmpty>
          <CompatAlert v-else-if="costEvidenceState === 'UNVERIFIED'" :title="t('production.batches_detail.title_1e305da6808a')" type="warning" :closable="false" />
          <template v-else>
            <CompatDescriptions :column="2" border>
              <CompatDescriptionsItem :label="t('production.batches_detail.label_211562aeb608')">{{ formatCost(displayMaterialCost) }}</CompatDescriptionsItem>
              <CompatDescriptionsItem :label="t('production.batches_detail.label_a85b1194423e')">{{ formatCost(displayLaborCost) }}</CompatDescriptionsItem>
              <CompatDescriptionsItem :label="t('production.batches_detail.label_85b020b48df4')">{{ formatCost(closedLoopCost?.seasoningCost) }}</CompatDescriptionsItem>
              <CompatDescriptionsItem :label="t('production.batches_detail.label_a6ab3fa839ce')">{{ formatCost(closedLoopCost?.packagingCost) }}</CompatDescriptionsItem>
              <CompatDescriptionsItem :label="t('production.batches_detail.label_8334d00ff0c7')">{{ formatCost(displayEquipmentCost) }}</CompatDescriptionsItem>
              <CompatDescriptionsItem :label="t('production.batches_detail.label_d91321cafd0f')">{{ formatCost(displayOtherCost) }}</CompatDescriptionsItem>
              <CompatDescriptionsItem v-if="closedLoopCost?.semiFeedCost != null" :label="t('production.batches_detail.label_753c885972a7')">{{ formatCost(closedLoopCost.semiFeedCost) }}</CompatDescriptionsItem>
              <CompatDescriptionsItem :label="totalCostLabel"><span class="cost-total">{{ formatCost(displayTotalCost) }}</span></CompatDescriptionsItem>
              <CompatDescriptionsItem :label="unitCostLabel">{{ formatCost(displayUnitCost) }}/{{ displayCostUnit }}</CompatDescriptionsItem>
              <CompatDescriptionsItem :label="t('production.batches_detail.label_619011e8557a')">{{ formatCost(closedLoopCost?.byproductCredit) }}</CompatDescriptionsItem>
              <CompatDescriptionsItem :label="sellableUnitCostLabel">{{ formatCost(closedLoopCost?.sellablePerBoxCost) }}/{{ displayCostUnit }}</CompatDescriptionsItem>
            </CompatDescriptions>
            <div v-if="optionalMissing" class="cost-partial-note">
              {{ t('production.batches_detail.optionalMissing') }} {{ missingCostLabels.join(', ') }}
            </div>
            <div v-if="costIsPartial" class="cost-partial-note">{{ t('production.batches_detail.text_4b38cae8e24b') }}{{ missingCostLabels.length ? missingCostLabels.join('、') : t('production.batches_detail.text_b56a19f52d36') }}{{ t('production.batches_detail.text_d5b9af53bec0') }}</div>
            <CompatText type="info" size="small">{{ t('production.batches_detail.text_a4afab89f187') }}</CompatText>
          </template>
        </UCard>

        <!-- 单元3: 出成率·逐道报工 (audit YIELD-1/5/6, FE-VUE-6) -->
        <UCard v-if="hasYield"  class="detail-card">
          <template #header>
            <span class="section-title">{{ t('production.batches_detail.text_9ad696377e65') }}</span>
            <!-- G8 Wave 4 (C): 进行中标注 (展示层防呆) -->
            <UBadge v-if="yieldInProgress" color="warning" size="sm" variant="outline" style="margin-left: 12px">
              {{ t('production.batches_detail.text_dc9591e56d50') }}
            </UBadge>
            <!-- T161: 证据照片总数徽章 — 提示审核员有多少证据可查 (见下方「报工证据」相册卡) -->
            <UBadge
              v-if="totalEvidenceCount > 0"
              color="info"
              size="sm"
              variant="outline"
              style="margin-left: 12px"
            >
              {{ t('production.batches_detail.text_c8b281787653') }} {{ totalEvidenceCount }} {{ t('production.batches_detail.text_932bb4948416') }}
            </UBadge>
            <!-- SP1 T6: 半成品库存流水入口 (有 WIP 行时才显示, 运营可从批次直接跳 SFI 明细) -->
            <UButton
              v-if="hasWip"
              color="warning"
              variant="link"
              size="sm"
              style="float: right; margin-right: 8px"
              @click="router.push({ path: '/warehouse/wip-batches', query: { batchId: String(batchId) } })"
            >
              {{ t('production.batches_detail.action_ab0279af3a64') }}
            </UButton>
            <!-- 单元 F (F006 REQ-21): 以订单的模式呈现 — 查看本订单下全部批次整体出成率 -->
            <UButton
              v-if="hasOrderContext"
              color="primary"
              variant="link"
              size="sm"
              style="float: right"
              @click="openOrderYield"
            >
              {{ t('production.batches_detail.action_9a9de8fde33e') }}
            </UButton>
          </template>
          <!-- G8 Wave 4 (C): 在制半成品提示条 — 数字偏低且会变, 完工后锁定 -->
          <CompatAlert
            v-if="yieldInProgress"
            :title="wipInProgressText"
            type="warning"
            :closable="false"
            show-icon
            style="margin-bottom: 12px"
          />
          <CompatTable :data="yieldData.steps" border stripe size="small" style="width: 100%">
            <!-- 适配单元5 (F006 传统报工): 展开行承载证据照片/工时段/副产物/损耗/留样.
                 主表已 11 列, 这些细节放展开行避免横向溢出, 工厂管理者按需点开. -->
            <CompatTableColumn type="expand">
              <template #default="{ row }">
                <div class="trad-detail">
                  <template v-if="hasTraditionalDetail(row)">
                    <!-- 单元3 (F006 三阶段): 证据照片拆分 投入照片 / 产出照片, 各自独立 lightbox 画廊.
                         空组 → "—". legacy 行 (两组都空) 回退到合并 photos, 旧数据仍可见. -->
                    <!-- T161: 投入照片 (含逐张标注) -->
                    <div class="trad-item">
                      <span class="trad-label">{{ t('production.batches_detail.text_dbeb27142959') }}</span>
                      <template v-if="stepInputPhotos(row).length > 0">
                        <div
                          v-for="(media, i) in evidenceMediaItems(stepInputPhotos(row))"
                          :key="'in-' + i"
                          class="photo-annot-wrap"
                        >
                          <span v-if="media.error" role="status">{{ media.error }}</span>
                          <video
                            v-else-if="media.kind === 'video'"
                            :src="media.url"
                            class="trad-thumb trad-video"
                            controls
                            preload="metadata"
                          />
                          <el-image
                            v-else
                            :src="media.url"
                            fit="cover"
                            :preview-src-list="evidenceImageUrls(stepInputPhotos(row))"
                            :initial-index="evidenceImageInitialIndex(stepInputPhotos(row), media.url)"
                            class="trad-thumb"
                            preview-teleported
                          />
                          <!-- T161 annotation badge (label + note), only shown when present -->
                          <template v-if="stepInputPhotoAnnotations(row)[i]?.label || stepInputPhotoAnnotations(row)[i]?.note">
                            <div class="photo-annot-badge">
                              <UBadge variant="soft"
                                v-if="stepInputPhotoAnnotations(row)[i]?.label"
                                size="sm"
                                color="warning"
                                class="annot-label-tag"
                              >{{ stepInputPhotoAnnotations(row)[i]?.label }}</UBadge>
                              <span
                                v-if="stepInputPhotoAnnotations(row)[i]?.note"
                                class="annot-note-text"
                              >{{ stepInputPhotoAnnotations(row)[i]?.note }}</span>
                            </div>
                          </template>
                        </div>
                      </template>
                      <span v-else class="trad-empty">—</span>
                    </div>
                    <!-- T161: 产出照片 (含逐张标注) -->
                    <div class="trad-item">
                      <span class="trad-label">{{ t('production.batches_detail.text_3bda8ae895d8') }}</span>
                      <template v-if="stepOutputPhotos(row).length > 0">
                        <div
                          v-for="(media, i) in evidenceMediaItems(stepOutputPhotos(row))"
                          :key="'out-' + i"
                          class="photo-annot-wrap"
                        >
                          <span v-if="media.error" role="status">{{ media.error }}</span>
                          <video
                            v-else-if="media.kind === 'video'"
                            :src="media.url"
                            class="trad-thumb trad-video"
                            controls
                            preload="metadata"
                          />
                          <el-image
                            v-else
                            :src="media.url"
                            fit="cover"
                            :preview-src-list="evidenceImageUrls(stepOutputPhotos(row))"
                            :initial-index="evidenceImageInitialIndex(stepOutputPhotos(row), media.url)"
                            class="trad-thumb"
                            preview-teleported
                          />
                          <!-- T161 annotation badge (label + note), only shown when present -->
                          <template v-if="stepOutputPhotoAnnotations(row)[i]?.label || stepOutputPhotoAnnotations(row)[i]?.note">
                            <div class="photo-annot-badge">
                              <UBadge variant="soft"
                                v-if="stepOutputPhotoAnnotations(row)[i]?.label"
                                size="sm"
                                color="success"
                                class="annot-label-tag"
                              >{{ stepOutputPhotoAnnotations(row)[i]?.label }}</UBadge>
                              <span
                                v-if="stepOutputPhotoAnnotations(row)[i]?.note"
                                class="annot-note-text"
                              >{{ stepOutputPhotoAnnotations(row)[i]?.note }}</span>
                            </div>
                          </template>
                        </div>
                      </template>
                      <span v-else class="trad-empty">—</span>
                    </div>
                    <!-- legacy 回退: 旧数据无 input/output 分组时, 用合并 photos 兜底 (新数据此组不显示) -->
                    <div v-if="stepLegacyFallbackPhotos(row).length > 0" class="trad-item">
                      <span class="trad-label">{{ t('production.batches_detail.text_27c40ac7ca79') }}</span>
                      <template
                        v-for="(media, i) in evidenceMediaItems(stepLegacyFallbackPhotos(row))"
                        :key="'legacy-' + i"
                      >
                        <span v-if="media.error" role="status">{{ media.error }}</span>
                        <video
                          v-else-if="media.kind === 'video'"
                          :src="media.url"
                          class="trad-thumb trad-video"
                          controls
                          preload="metadata"
                        />
                        <el-image
                          v-else
                          :src="media.url"
                          fit="cover"
                          :preview-src-list="evidenceImageUrls(stepLegacyFallbackPhotos(row))"
                          :initial-index="evidenceImageInitialIndex(stepLegacyFallbackPhotos(row), media.url)"
                          class="trad-thumb"
                          preview-teleported
                        />
                      </template>
                    </div>
                    <!-- 工时段: 每段 起-止 N人 备注 -->
                    <div class="trad-item">
                      <span class="trad-label">{{ t('production.batches_detail.text_1bbed7895e17') }}</span>
                      <template v-if="stepSegments(row).length > 0">
                        <span
                          v-for="(seg, i) in stepSegments(row)"
                          :key="i"
                          class="trad-chip"
                        >{{ segmentText(seg) }}</span>
                      </template>
                      <span v-else class="trad-empty">—</span>
                    </div>
                    <!-- 副产物: 名称 数量单位 列表 -->
                    <div class="trad-item">
                      <span class="trad-label">{{ t('production.batches_detail.text_429a76426c21') }}</span>
                      <template v-if="stepByproducts(row).length > 0">
                        <span
                          v-for="(bp, i) in stepByproducts(row)"
                          :key="i"
                          class="trad-chip trad-chip-by"
                        >{{ byproductText(bp) }}</span>
                      </template>
                      <span v-else class="trad-empty">—</span>
                    </div>
                    <!-- 损耗 / 留样: 数量 null → "—" (非 0) -->
                    <div class="trad-item">
                      <span class="trad-label">{{ t('production.batches_detail.text_efb295278025') }}</span>
                      <span class="trad-value">{{ fmtDash(row.wasteQuantity, displayProcessUnit(row.outputUnit)) }}</span>
                      <span class="trad-label" style="margin-left: 24px">{{ t('production.batches_detail.text_0e09ee755f65') }}</span>
                      <span class="trad-value">{{ fmtDash(row.sampleRetainQuantity, displayProcessUnit(row.outputUnit)) }}</span>
                    </div>
                  </template>
                  <span v-else class="trad-empty">{{ t('production.batches_detail.text_05e5d236d8d7') }}</span>
                </div>
              </template>
            </CompatTableColumn>
            <CompatTableColumn :label="t('production.batches_detail.label_00a9d5bd97c2')" width="60" align="center">
              <template #default="{ row }">{{ row.processOrder }}</template>
            </CompatTableColumn>
            <CompatTableColumn :label="t('production.batches_detail.label_648cd106a0b7')" min-width="150" show-overflow-tooltip>
              <template #default="{ row }">
                <span>{{ row.processName || t('production.batches_detail.text_cf59ba2e28ee', [row.processOrder]) }}</span>
                <!-- 单元3 (F006 三阶段): 道阶段徽标 — 待投料/生产中/已完工. null (legacy) → 无徽标. -->
                <CompatTag
                  v-if="phaseTag(row.phase)"
                  :type="phaseTag(row.phase)!.type"
                  size="small"
                  effect="plain"
                  style="margin-left: 6px"
                >{{ phaseTag(row.phase)!.text }}</CompatTag>
              </template>
            </CompatTableColumn>
            <CompatTableColumn :label="t('production.batches_detail.label_21477bfd41fb')" width="130" align="right">
              <template #default="{ row }">{{ formatNum(row.totalInput) }} {{ displayProcessUnit(row.inputUnit) }}</template>
            </CompatTableColumn>
            <CompatTableColumn :label="t('production.batches_detail.label_4c97f9db086d')" width="130" align="right">
              <template #default="{ row }">{{ formatNum(row.totalOutput) }} {{ displayProcessUnit(row.outputUnit) }}</template>
            </CompatTableColumn>
            <!-- SP1 双产出: outputKind=SEMI/BOTH 时展示半成品产出量 + semiCode; null/FINISHED → 隐藏 -->
            <CompatTableColumn :label="t('production.batches_detail.label_2e45484f0107')" width="90" align="center">
              <template #default="{ row }">
                <span v-if="!row.outputKind || row.outputKind === 'FINISHED'">—</span>
                <UBadge variant="soft" v-else-if="row.outputKind === 'SEMI'" color="warning" size="sm">{{ t('production.batches_detail.text_5d83d7cad53e') }}</UBadge>
                <UBadge variant="soft" v-else-if="row.outputKind === 'BOTH'" color="success" size="sm">{{ t('production.batches_detail.text_9b45ba877692') }}</UBadge>
                <span v-else>{{ row.outputKind }}</span>
              </template>
            </CompatTableColumn>
            <CompatTableColumn :label="t('production.batches_detail.label_b511e955b186')" width="160" align="right">
              <template #default="{ row }">
                <template v-if="row.semiOutputQuantity != null">
                  <span>{{ formatNum(row.semiOutputQuantity) }} {{ row.semiOutputUnit || '' }}</span>
                  <!-- 画布 1 进 N 出: 逐码明细 (良品 / 回料各多少)。多个码时后端不给 semiCode
                       —— 挑哪一个当代表都是编的, 所以这里逐条列。 -->
                  <div v-if="row.semiOutputs?.length" class="semi-code-text">
                    <div v-for="s in row.semiOutputs" :key="s.semiCode">
                      {{ s.semiCode }} {{ formatNum(s.quantity) }}
                    </div>
                  </div>
                  <div v-else-if="row.semiCode" class="semi-code-text">{{ row.semiCode }}</div>
                </template>
                <span v-else>—</span>
              </template>
            </CompatTableColumn>
            <CompatTableColumn :label="t('production.batches_detail.label_14026dc5dd7f')" width="110" align="center">
              <template #default="{ row }">
                <span v-if="!row.unitComparable">—</span>
                <span v-else :class="{ 'text-danger': row.yieldAlert }" :title="row.yieldAlert || ''">
                  {{ formatPercent(row.yieldRate * 100) }}
                </span>
              </template>
            </CompatTableColumn>
            <CompatTableColumn :label="t('production.batches_detail.label_0c5b8086009b')" width="110" align="right">
              <template #default="{ row }">
                <span v-if="row.carryover == null">—</span>
                <span v-else :class="{ 'text-warning': Number(row.carryover) > 0 }">{{ formatNum(row.carryover) }}</span>
              </template>
            </CompatTableColumn>
            <!-- P1-3 (G4): 逐道人数/工时 (张权 "用了多少人 / 一个人一个小时"); null 显 "—" -->
            <CompatTableColumn :label="t('production.batches_detail.label_389485a87c70')" width="80" align="center">
              <template #default="{ row }">
                <span v-if="row.totalWorkers == null">—</span>
                <span v-else>{{ row.totalWorkers }} {{ t('production.batches_detail.text_50f5d65d5729') }}</span>
              </template>
            </CompatTableColumn>
            <CompatTableColumn :label="t('production.batches_detail.label_b24c8b905cb4')" width="100" align="right">
              <template #default="{ row }">
                <span v-if="row.totalWorkMinutes == null">—</span>
                <span v-else>{{ row.totalWorkMinutes }} {{ t('production.batches_detail.text_bd957bc497aa') }}</span>
              </template>
            </CompatTableColumn>
            <!-- 适配单元5 (F006 传统报工): 证据列 — 首张缩略图 + 📷 张数; 点击展开行看全部细节.
                 无照片 → "—". 镜像 AttachmentList 的 el-image + preview-src-list. -->
            <CompatTableColumn :label="t('production.batches_detail.label_d883c636d3f8')" width="92" align="center">
              <template #default="{ row }">
                <div v-if="stepPhotos(row).length > 0" class="evidence-cell">
                  <span v-if="firstEvidenceMedia(row)?.error" role="status">{{ firstEvidenceMedia(row)?.error }}</span>
                  <video
                    v-else-if="firstEvidenceMedia(row)?.kind === 'video'"
                    :src="firstEvidenceMedia(row)?.url"
                    class="evidence-thumb evidence-video"
                    controls
                    preload="metadata"
                  />
                  <el-image
                    v-else
                    :src="firstEvidenceMedia(row)?.url || ''"
                    fit="cover"
                    :preview-src-list="evidenceImageUrls(stepPhotos(row))"
                    :initial-index="evidenceImageInitialIndex(stepPhotos(row), firstEvidenceMedia(row)?.url || '')"
                    class="evidence-thumb"
                    preview-teleported
                  />
                  <span v-if="stepPhotos(row).length > 1" class="evidence-badge">📷{{ stepPhotos(row).length }}</span>
                </div>
                <span v-else>—</span>
              </template>
            </CompatTableColumn>
            <CompatTableColumn :label="t('production.batches_detail.label_bae48fa6adb3')" width="120" align="right">
              <template #default="{ row }">{{ fmtDash(row.processedQuantity, displayProcessUnit(row.processedUnit)) }}</template>
            </CompatTableColumn>
            <CompatTableColumn :label="t('production.batches_detail.label_0e746c399587')" width="120" align="right">
              <template #default="{ row }">{{ fmtDash(row.stageOutputQuantity, displayProcessUnit(row.stageOutputUnit)) }}</template>
            </CompatTableColumn>
            <CompatTableColumn :label="t('production.batches_detail.label_acd342114eb1')" width="120" align="right">
              <template #default="{ row }">{{ fmtDash(row.segmentWasteQuantity, displayProcessUnit(row.segmentWasteUnit)) }}</template>
            </CompatTableColumn>
            <!-- A.6 逐道成本: 人工/材料/小计. null (未配工价 / 无原料单价) → "—" (非 ¥0). canViewPrice 门控. -->
            <CompatTableColumn v-if="canViewPrice" :label="t('production.batches_detail.label_a85b1194423e')" width="120" align="right">
              <template #default="{ row }">{{ secretAwareCell(row, 'laborCost', formatCostDash) }}</template>
            </CompatTableColumn>
            <CompatTableColumn v-if="canViewPrice" :label="t('production.batches_detail.label_386e3ff6df8f')" width="120" align="right">
              <template #default="{ row }">{{ secretAwareCell(row, 'materialCost', formatCostDash) }}</template>
            </CompatTableColumn>
            <CompatTableColumn v-if="canViewPrice" :label="t('production.batches_detail.label_ab2656bdd01d')" width="120" align="right">
              <template #default="{ row }">{{ secretAwareCell(row, 'stepCost', formatCostDash) }}</template>
            </CompatTableColumn>
          </CompatTable>
          <div class="yield-summary">
            {{ t('production.batches_detail.text_b4a950a68622') }} {{ formatNum(yieldData.firstStepInput) }} {{ displayProcessUnit(yieldData.firstStepInputUnit) }}
            → {{ formatNum(yieldData.lastStepOutput) }} {{ displayProcessUnit(yieldData.lastStepOutputUnit) }}
            {{ t('production.batches_detail.text_a87227abddea') }} {{ cumulativeDisplay }}
            <!-- P1-3 (G4): 整批工时/人次 — 跨道相加是"人次"(同一人多道重复计), 诚实标注 -->
            <span v-if="yieldData.totalWorkMinutes != null">{{ t('production.batches_detail.text_9193009aa4ce') }} {{ yieldData.totalWorkMinutes }} {{ t('production.batches_detail.text_bd957bc497aa') }}</span>
            <span v-if="yieldData.totalWorkers != null">{{ t('production.batches_detail.text_ec98abb4fa44') }} {{ yieldData.totalWorkers }}</span>
          </div>
          <!-- 适配单元5 (F006 传统报工): 批次级 总损耗 / 总留样 汇总. null (未记录) → "—" (非 0). -->
          <div v-if="hasBatchTraditionalSummary" class="yield-trad-summary">
            <span class="trad-summary-item">{{ t('production.batches_detail.text_16730250f608') }} {{ fmtDash(yieldData.totalWaste, displayProcessUnit(yieldData.lastStepOutputUnit)) }}</span>
            <span class="trad-summary-item">{{ t('production.batches_detail.text_28e569e83323') }} {{ fmtDash(yieldData.totalSampleRetain, displayProcessUnit(yieldData.lastStepOutputUnit)) }}</span>
          </div>
          <!-- A.6 整批逐道成本汇总: 总人工/总材料/总成本. null (无法计算) → "—" (非 ¥0). canViewPrice 门控. -->
          <div v-if="canViewPrice" class="yield-cost-summary">
            <span class="cost-item">{{ t('production.batches_detail.text_7eef60fee422') }} {{ secretAwareCell(yieldData, 'totalLaborCost', formatCostDash) }}</span>
            <span class="cost-item">{{ t('production.batches_detail.text_e8e9fbc7cb37') }} {{ secretAwareCell(yieldData, 'totalMaterialCost', formatCostDash) }}</span>
            <span class="cost-item cost-item-total">{{ t('production.batches_detail.text_e202e5058d53') }} {{ secretAwareCell(yieldData, 'totalCost', formatCostDash) }}</span>
          </div>
        </UCard>

        <!-- T161: 报工证据相册卡 — 跨步骤平铺所有证据照片/视频, 无需逐行展开.
             只在有逐道报工数据 (hasYield) 且至少有 1 张证据 (hasEvidenceGallery) 时显示.
             总数 = 0 时整块隐藏, 诚实空态由各步骤展开行内承载. -->
        <UCard v-if="hasEvidenceGallery"  class="detail-card gallery-card">
          <template #header>
            <span class="section-title">{{ t('production.batches_detail.text_96a28233eee8') }}</span>
            <span class="section-meta">{{ t('production.batches_detail.text_76e547a8fa54') }} {{ totalEvidenceCount }} {{ t('production.batches_detail.text_6888e9f43d39') }}</span>
          </template>
          <div class="gallery-grid">
            <div
              v-for="(item, idx) in evidenceGallery"
              :key="idx"
              class="gallery-item"
            >
              <!-- video -->
              <span v-if="item.error" role="status">{{ item.error }}</span>
              <video
                v-else-if="item.kind === 'video'"
                :src="item.url"
                class="gallery-thumb gallery-thumb-video"
                controls
                preload="metadata"
              />
              <!-- image — opens lightbox for all images in the gallery -->
              <el-image
                v-else
                :src="item.url"
                fit="cover"
                :preview-src-list="galleryImageUrls"
                :initial-index="galleryImageInitialIndex(item.url)"
                class="gallery-thumb"
                preview-teleported
              />
              <!-- label: 道序 · 工序名 · 阶段 -->
              <div class="gallery-label">
                <span class="gallery-order">{{ t('production.batches_detail.text_af50a0fe2a50') }}{{ item.processOrder }}{{ t('production.batches_detail.text_00a9d5bd97c2') }}</span>
                <span class="gallery-process-name">{{ item.processName }}</span>
                <CompatTag
                  :type="item.phase === 'input' ? 'primary' : item.phase === 'output' ? 'success' : 'info'"
                  size="small"
                  effect="plain"
                  class="gallery-phase-tag"
                >{{ phaseLabel(item.phase) }}</CompatTag>
              </div>
            </div>
          </div>
        </UCard>

        <!-- G6/G7 Wave 4: 半成品库存 (WIP) — 每道工序中间品产出/已领/余额/状态.
             端点 YieldReportController GET /wip. 无 WIP → 整块隐藏 (诚实空态). -->
        <UCard v-if="hasWip"  class="detail-card">
          <template #header>
            <span class="section-title">{{ t('production.batches_detail.text_d4831e10f0b9') }}</span>
            <span class="section-meta">{{ t('production.batches_detail.text_76e547a8fa54') }} {{ wipRows.length }} {{ t('production.batches_detail.text_00a9d5bd97c2') }}</span>
          </template>
          <CompatTable :data="wipRows" border stripe size="small" style="width: 100%">
            <CompatTableColumn :label="t('production.batches_detail.label_00a9d5bd97c2')" width="60" align="center">
              <template #default="{ row }">{{ row.processOrder ?? '-' }}</template>
            </CompatTableColumn>
            <CompatTableColumn :label="t('production.batches_detail.label_648cd106a0b7')" min-width="120" show-overflow-tooltip>
              <template #default="{ row }">{{ row.processName || t('production.batches_detail.text_cf59ba2e28ee', [(row.processOrder ?? '?')]) }}</template>
            </CompatTableColumn>
            <CompatTableColumn :label="t('production.batches_detail.label_ea38cfe6e319')" min-width="180" show-overflow-tooltip>
              <template #default="{ row }">{{ row.intermediateBatchNo || '-' }}</template>
            </CompatTableColumn>
            <CompatTableColumn :label="t('production.batches_detail.label_4c97f9db086d')" width="120" align="right">
              <template #default="{ row }">{{ formatNum(row.producedQuantity) }} {{ displayProcessUnit(row.unit) }}</template>
            </CompatTableColumn>
            <CompatTableColumn :label="t('production.batches_detail.label_d49a8c207269')" width="120" align="right">
              <template #default="{ row }">{{ formatNum(row.consumedQuantity) }} {{ displayProcessUnit(row.unit) }}</template>
            </CompatTableColumn>
            <CompatTableColumn :label="t('production.batches_detail.label_dc569f3d8dfd')" width="120" align="right">
              <template #default="{ row }">
                <span :class="{ 'text-warning': Number(row.availableQuantity) > 0 }">
                  {{ formatNum(row.availableQuantity) }} {{ displayProcessUnit(row.unit) }}
                </span>
              </template>
            </CompatTableColumn>
            <!-- 段1: 双出成率 — 对上工序 / 对原料 (单位不可比 → "—", 诚实留空) -->
            <CompatTableColumn :label="t('production.batches_detail.label_5bd685c40908')" width="110" align="right">
              <template #default="{ row }">
                {{ row.stepYieldRate != null ? (Number(row.stepYieldRate) * 100).toFixed(1) + '%' : '—' }}
              </template>
            </CompatTableColumn>
            <CompatTableColumn :label="t('production.batches_detail.label_73e07a9df6bd')" width="110" align="right">
              <template #default="{ row }">
                {{ row.cumulativeYieldRate != null ? (Number(row.cumulativeYieldRate) * 100).toFixed(1) + '%' : '—' }}
              </template>
            </CompatTableColumn>
            <CompatTableColumn :label="t('production.batches_detail.label_6320b4a8722a')" width="100" align="center">
              <template #default="{ row }">
                <CompatTag :type="getWipStatusType(row.status)" size="small">{{ getWipStatusText(row.status) }}</CompatTag>
              </template>
            </CompatTableColumn>
          </CompatTable>
        </UCard>

        <!-- T4-D4 (issue #533): F006 customer asked for raw_material consumption visibility on
             batch detail. Backend /processing/material-consumptions/batch/{id} (MaterialConsumption-
             Controller:151) returns enriched rows; this card renders them. Field names verified against
             enrichConsumptionWithMaps response Map (post-review fix for reviewer C1/I1/I2/I3/I4). -->
        <UCard v-if="consumptions.length > 0"  class="detail-card">
          <template #header>
            <span class="section-title">{{ t('production.batches_detail.text_b7646210eedf') }}</span>
            <span class="section-meta">{{ t('production.batches_detail.text_76e547a8fa54') }} {{ consumptions.length }} {{ t('production.batches_detail.text_f004f1d84cf9') }}</span>
          </template>
          <CompatTable :data="consumptions" border stripe size="small" style="width: 100%">
            <CompatTableColumn prop="materialTypeName" :label="t('production.batches_detail.label_e63280c7ebcc')" min-width="180" show-overflow-tooltip>
              <template #default="{ row }">{{ row.materialTypeName || row.materialTypeId || '-' }}</template>
            </CompatTableColumn>
            <CompatTableColumn prop="batchNumber" :label="t('production.batches_detail.label_cb5386f1a98a')" min-width="160" show-overflow-tooltip>
              <template #default="{ row }">{{ row.batchNumber || '-' }}</template>
            </CompatTableColumn>
            <CompatTableColumn prop="quantity" :label="t('production.batches_detail.label_74fa8d2e5539')" width="120" align="right">
              <template #default="{ row }">{{ formatNum(row.quantity) }}</template>
            </CompatTableColumn>
            <CompatTableColumn prop="unit" :label="t('production.batches_detail.label_80b19d68b149')" width="80" align="center">
              <template #default="{ row }">{{ displayProcessUnit(row.unit) || '-' }}</template>
            </CompatTableColumn>
            <CompatTableColumn v-if="canViewPrice" prop="unitPrice" :label="t('production.batches_detail.label_af05b87cf68d')" width="110" align="right">
              <template #default="{ row }">{{ formatCost(row.unitPrice) }}</template>
            </CompatTableColumn>
            <CompatTableColumn v-if="canViewPrice" prop="totalCost" :label="t('production.batches_detail.label_ab2656bdd01d')" width="120" align="right">
              <template #default="{ row }">{{ secretAwareCell(row, 'totalCost', formatCost) }}</template>
            </CompatTableColumn>
            <CompatTableColumn prop="consumptionTime" :label="t('production.batches_detail.label_7fe668cd3101')" width="160">
              <template #default="{ row }">{{ formatDateTime(row.consumedAt || row.consumptionTime || row.createdAt) }}</template>
            </CompatTableColumn>
          </CompatTable>
        </UCard>

        <!-- T140: 工序明细 section (from WorkProcessTask list) -->
        <UCard
          
          class="detail-card process-tasks-card"
          :class="{ 'is-deep-link-highlight': isAssignmentDeepLinkHighlighted }"
          data-testid="process-tasks-card"
        >
          <template #header>
            <div class="section-header-row">
              <div class="section-heading">
                <span class="section-title">{{ t('production.batches_detail.text_12a22693ba99') }}</span>
                <span v-if="workProcessTasks.length > 0" class="section-meta">{{ t('production.batches_detail.text_76e547a8fa54') }} {{ workProcessTasks.length }} {{ t('production.batches_detail.text_00a9d5bd97c2') }}</span>
              </div>
              <div v-if="canWrite && workProcessTasks.length > 0" class="task-assignment-actions">
                <CompatCheckbox
                  :model-value="assignableTasks.length > 0 && selectedTaskIds.length === assignableTasks.length"
                  :indeterminate="selectedTaskIds.length > 0 && selectedTaskIds.length < assignableTasks.length"
                  :disabled="assignableTasks.length === 0 || assignmentSaving"
                  @change="(checked: unknown) => toggleAllAssignable(checked === true)"
                >
                  {{ t('production.batches_detail.text_a2f406909971') }}
                </CompatCheckbox>
                <UButton
                  color="primary"
                  :disabled="selectedTaskIds.length === 0 || assignmentSaving"
                  @click="openAssignmentDialog()"
                >
                  {{ t('production.batches_detail.action_59a2a87b9fe7') }}<span v-if="selectedTaskIds.length > 0">（{{ selectedTaskIds.length }}）</span>
                </UButton>
              </div>
            </div>
          </template>
          <!-- 诚实空态: 批次未 spawn 工序任务 (转为批次时还未点"生成工序任务") -->
          <div v-if="workProcessTasks.length === 0 && stageRecords.length > 0" data-testid="stage-records-fallback">
            <CompatAlert
              type="info"
              :closable="false"
              show-icon
              :title="t('production.batches_detail.title_4f52ed82d9eb')"
              style="margin-bottom:8px"
            />
            <CompatTable :data="stageRecords" border stripe size="small" style="width: 100%">
              <CompatTableColumn :label="t('production.batches_detail.label_00a9d5bd97c2')" width="60" align="center">
                <template #default="{ row }">{{ row.stageOrder ?? '-' }}</template>
              </CompatTableColumn>
              <CompatTableColumn :label="t('production.batches_detail.label_648cd106a0b7')" min-width="140" show-overflow-tooltip>
                <template #default="{ row }">{{ row.stageName || '-' }}</template>
              </CompatTableColumn>
              <CompatTableColumn :label="t('production.batches_detail.label_21477bfd41fb')" width="110" align="right">
                <template #default="{ row }">{{ row.inputWeight != null ? formatNum(row.inputWeight) + ' kg' : '—' }}</template>
              </CompatTableColumn>
              <CompatTableColumn :label="t('production.batches_detail.label_4c97f9db086d')" width="110" align="right">
                <template #default="{ row }">{{ row.outputWeight != null ? formatNum(row.outputWeight) + ' kg' : '—' }}</template>
              </CompatTableColumn>
              <CompatTableColumn :label="t('production.batches_detail.label_89b6976337ea')" width="90" align="right">
                <template #default="{ row }">{{ row.durationMinutes ?? '—' }}</template>
              </CompatTableColumn>
              <CompatTableColumn :label="t('production.batches_detail.label_f50276449943')" width="160">
                <template #default="{ row }">{{ row.endTime ? formatDateTime(row.endTime) : '—' }}</template>
              </CompatTableColumn>
              <CompatTableColumn :label="t('production.batches_detail.label_d283b594177d')" min-width="260" show-overflow-tooltip>
                <template #default="{ row }">{{ row.notes || '—' }}</template>
              </CompatTableColumn>
            </CompatTable>
          </div>
          <CompatEmpty
            v-else-if="workProcessTasks.length === 0"
            :description="t('production.batches_detail.description_c15ed7bf33cc')"
            :image-size="60"
          />
          <div v-else class="process-task-list">
            <div
              v-for="task in workProcessTasks"
              :key="task.id"
              class="process-task-row"
              @click="openTaskDrawer(task)"
            >
              <CompatTooltip
                v-if="canWrite"
                :content="taskAssignmentDisabledReason(task.status) || t('production.batches_detail.content_474ccac196ed')"
                placement="top"
              >
                <span class="task-select" @click.stop>
                  <CompatCheckbox
                    :model-value="selectedTaskIds.includes(task.id)"
                    @update:model-value="(on: unknown) => { selectedTaskIds = on === true ? [...selectedTaskIds.filter((id) => id !== task.id), task.id] : selectedTaskIds.filter((id) => id !== task.id); }"
                    :disabled="isTerminalTaskStatus(task.status) || assignmentSaving"
                    :aria-label="t('production.batches_detail.text_8cbed16e4895', [task.processOrder])"
                  />
                </span>
              </CompatTooltip>
              <!-- 道序号 -->
              <div class="task-order">
                <span class="order-badge">{{ task.processOrder }}</span>
              </div>
              <!-- 工序名 + 状态 -->
              <div class="task-main">
                <span class="task-name">{{ task.processName || t('production.batches_detail.text_1f2eb67b0eb2', [task.processOrder]) }}</span>
                <CompatTag
                  :type="getTaskStatusType(task.status)"
                  size="small"
                  class="task-status-tag"
                >
                  {{ getTaskStatusText(task.status) }}
                </CompatTag>
              </div>
              <!-- 负责人始终只读展示；写入口统一走带确认与结果回读的对话框。 -->
              <div class="task-assignee" @click.stop>
                <span v-if="task.assignedTo != null" class="task-assignee-text">
                  <span style="vertical-align: middle; margin-right: 2px"><User /></span>
                  {{ task.assignedToName || '#' + task.assignedTo }}
                </span>
                <span v-else class="task-assignee-empty">{{ t('production.batches_detail.text_52496e5aeff4') }}</span>
                <CompatTooltip
                  v-if="canWrite"
                  :content="taskAssignmentDisabledReason(task.status) || t('production.batches_detail.content_2882910bd0dd')"
                  placement="top"
                >
                  <UButton
                    variant="link"
                    color="primary"
                    size="sm"
                    :disabled="isTerminalTaskStatus(task.status) || assignmentSaving"
                    @click="openAssignmentDialog(task)"
                  >
                    {{ task.assignedTo == null ? t('production.batches_detail.text_fc135337a267') : t('production.batches_detail.text_1ac7cfab4805') }}
                  </UButton>
                </CompatTooltip>
              </div>
              <!-- 实际产出 (已完工时显示) -->
              <div v-if="task.status === 'COMPLETED' && task.actualQuantity != null" class="task-output">
                {{ t('production.batches_detail.text_4c97f9db086d') }} {{ formatNum(task.actualQuantity) }} {{ displayProcessUnit(task.outputUnit || task.plannedUnit) }}
              </div>
              <!-- 箭头 -->
              <div class="task-arrow">›</div>
            </div>
          </div>
        </UCard>

        <CompatDialog
          v-model="assignmentDialogVisible"
          :title="t('production.batches_detail.title_7950b0f4cdef')"
          width="560px"
          :close-on-click-modal="!assignmentSaving"
          :close-on-press-escape="!assignmentSaving"
          :show-close="!assignmentSaving"
        >
          <div class="assignment-dialog-body">
            <CompatAlert
              :title="t('production.batches_detail.title_783bac6d71fc')"
              :description="t('production.batches_detail.text_3683891875d7', [selectedTasks.length])"
              type="info"
              :closable="false"
              show-icon
            />

            <div class="assignment-field">
              <label>{{ t('production.batches_detail.text_a6359cf3e756') }}</label>
              <el-select
                v-model="assignmentTarget"
                filterable
                :placeholder="t('production.batches_detail.placeholder_35b84bfdff7f')"
                style="width: 100%"
                :loading="operatorsLoading"
                :disabled="assignmentSaving"
                :no-data-text="t('production.batches_detail.text_4601efded387')"
              >
                <el-option
                  v-for="op in operators"
                  :key="op.id"
                  :label="operatorLabel(op)"
                  :value="op.id"
                />
                <el-option :label="t('production.batches_detail.label_053b7576b6b0')" value="__UNASSIGNED__" />
              </el-select>
              <p class="field-help">{{ t('production.batches_detail.text_7622c7d41da4') }}</p>
            </div>

            <CompatAlert
              v-if="operatorsError"
              :title="operatorsError"
              :description="t('production.batches_detail.description_dc1ffea964e1')"
              type="error"
              :closable="false"
              show-icon
            />

            <div v-if="assignmentResult?.failed.length" class="assignment-failures">
              <CompatAlert
                :title="t('production.batches_detail.text_901545aedb58', [assignmentResult.succeeded.length, assignmentResult.failed.length])"
                :description="t('production.batches_detail.description_fc96ac1d4845')"
                type="warning"
                :closable="false"
                show-icon
              />
              <ul>
                <li v-for="failure in assignmentResult.failed" :key="failure.taskId">
                  {{ t('production.batches_detail.text_af50a0fe2a50') }} {{ failure.processOrder }} {{ t('production.batches_detail.text_00a9d5bd97c2') }} {{ failure.processName }}：{{ failure.reason }}
                </li>
              </ul>
            </div>
          </div>

          <template #footer>
            <UButton color="neutral" variant="outline" :disabled="assignmentSaving" @click="assignmentDialogVisible = false">{{ t('production.batches_detail.action_2cd0f3be8738') }}</UButton>
            <UButton
              color="primary"
              :loading="assignmentSaving"
              :disabled="assignmentTarget == null || (assignmentTarget !== '__UNASSIGNED__' && !!operatorsError)"
              @click="saveAssignments"
            >
              {{ t('production.batches_detail.action_a3030bf8f16d') }} {{ selectedTasks.length }} {{ t('production.batches_detail.action_46b393e3d684') }}
            </UButton>
          </template>
        </CompatDialog>

        <!-- Timeline (T140 fixed: backend returns {time, event, status}; also handle {timestamp, title, action}) -->
        <UCard v-if="timeline.length > 0"  class="detail-card">
          <template #header>
            <span class="section-title">{{ t('production.batches_detail.text_aef9de85a8b0') }}</span>
          </template>
          <el-timeline>
            <el-timeline-item
              v-for="(item, index) in timeline"
              :key="index"
              :type="getTimelineIcon(item.status || item.type || item.action)"
              :timestamp="formatDateTime(item.time || item.timestamp || item.createdAt)"
              placement="top"
            >
              <div class="timeline-content">
                <strong>{{ item.event || item.title || item.action || '-' }}</strong>
                <p v-if="item.description || item.notes">{{ item.description || item.notes }}</p>
                <p v-if="item.operatorName" class="timeline-operator">{{ t('production.batches_detail.text_854a0bb8bb67') }} {{ item.operatorName }}</p>
              </div>
            </el-timeline-item>
          </el-timeline>
        </UCard>
        <!-- Fallback: timeline empty (no events yet, batch just created without startTime/endTime) -->
        <UCard v-else  class="detail-card">
          <template #header>
            <span class="section-title">{{ t('production.batches_detail.text_aef9de85a8b0') }}</span>
          </template>
          <CompatEmpty :description="t('production.batches_detail.description_c1b1bafea73a')" :image-size="60" />
        </UCard>

        <!-- T161: 附件卡澄清 — 此处是通用附件 (上传的单据/质检报告), 非逐道报工证据.
             报工证据照片见上方「报工证据」相册卡 (来自手机端逐道报工). -->
        <UCard class="section-card"  style="margin-top: 16px">
          <template #header>
            <span class="section-title">{{ t('production.batches_detail.text_c7225dbf105e') }} <span class="attachment-card-note">{{ t('production.batches_detail.text_f250e1cd4f75') }}</span></span>
            <div class="attachment-card-hint">{{ t('production.batches_detail.text_a0d2f05db2b1') }}</div>
          </template>
          <AttachmentList
            entity-type="PRODUCTION_BATCH"
            :entity-id="String(batchId)"
            :factory-id="factoryId"
            :refresh-key="attachmentRefreshKey"
          />
          <div v-if="!isSettlementHistory" style="margin-top: 12px">
            <AttachmentUploadButton
              entity-type="PRODUCTION_BATCH"
              :entity-id="String(batchId)"
              :factory-id="factoryId"
              business-tag="BATCH_EVIDENCE"
              @uploaded="attachmentRefreshKey++"
            />
          </div>
        </UCard>
      </div>
    </template>

    <!-- T140: 工序任务详情抽屉 (点击工序行弹出) -->
    <CompatDrawer
      v-model="taskDrawerVisible"
      :title="selectedTask ? (selectedTask.processName || t('production.batches_detail.text_1f2eb67b0eb2', [selectedTask.processOrder])) + t('production.batches_detail.text_c9d35ffd096c') : t('production.batches_detail.title_40270dec525b')"
      direction="rtl"
      size="420px"
    >
      <template v-if="selectedTask">
        <CompatDescriptions :column="1" border size="small">
          <CompatDescriptionsItem :label="t('production.batches_detail.label_f08e3fdc5bcf')">{{ t('production.batches_detail.text_af50a0fe2a50') }} {{ selectedTask.processOrder }} {{ t('production.batches_detail.text_00a9d5bd97c2') }}</CompatDescriptionsItem>
          <CompatDescriptionsItem :label="t('production.batches_detail.label_d3fb5c67321c')">{{ selectedTask.processName || '-' }}</CompatDescriptionsItem>
          <CompatDescriptionsItem :label="t('production.batches_detail.label_219a24192c0d')">{{ selectedTask.processCategory || '-' }}</CompatDescriptionsItem>
          <CompatDescriptionsItem :label="t('production.batches_detail.label_6320b4a8722a')">
            <CompatTag :type="getTaskStatusType(selectedTask.status)" size="small">
              {{ getTaskStatusText(selectedTask.status) }}
            </CompatTag>
          </CompatDescriptionsItem>
          <CompatDescriptionsItem :label="t('production.batches_detail.label_a525346277ed')">
            <template v-if="selectedTask.assignedTo != null">
              {{ selectedTask.assignedToName || '#' + selectedTask.assignedTo }}
            </template>
            <span v-else>{{ t('production.batches_detail.text_52496e5aeff4') }}</span>
          </CompatDescriptionsItem>
          <CompatDescriptionsItem :label="t('production.batches_detail.label_19a908ffd1ae')">
            <template v-if="selectedTask.plannedQuantity != null">
              {{ formatNum(selectedTask.plannedQuantity) }} {{ selectedTask.plannedUnit || '' }}
            </template>
            <span v-else>—</span>
          </CompatDescriptionsItem>
          <CompatDescriptionsItem :label="t('production.batches_detail.label_60b6b37831c2')">
            <template v-if="selectedTask.status === 'COMPLETED' && selectedTask.actualQuantity != null">
              {{ formatNum(selectedTask.actualQuantity) }} {{ displayProcessUnit(selectedTask.outputUnit || selectedTask.plannedUnit) }}
            </template>
            <span v-else-if="selectedTask.status === 'COMPLETED'">—</span>
            <span v-else class="text-warning">{{ t('production.batches_detail.text_6d5f2a830343') }}</span>
          </CompatDescriptionsItem>
          <CompatDescriptionsItem :label="t('production.batches_detail.label_ec72c7dc86e0')">
            <template v-if="selectedTask.standardYieldMin != null || selectedTask.standardYieldMax != null">
              {{ selectedTask.standardYieldMin != null ? formatPercent(selectedTask.standardYieldMin * 100) : '—' }}
              ~
              {{ selectedTask.standardYieldMax != null ? formatPercent(selectedTask.standardYieldMax * 100) : '—' }}
            </template>
            <span v-else>—</span>
          </CompatDescriptionsItem>
          <CompatDescriptionsItem :label="t('production.batches_detail.label_75f703ba58e1')">{{ formatDateTime(selectedTask.plannedStartAt) || '—' }}</CompatDescriptionsItem>
          <CompatDescriptionsItem :label="t('production.batches_detail.label_68204f8d1b09')">{{ formatDateTime(selectedTask.plannedEndAt) || '—' }}</CompatDescriptionsItem>
          <CompatDescriptionsItem :label="t('production.batches_detail.label_4984df1f9bb7')">{{ formatDateTime(selectedTask.actualStartAt) || '—' }}</CompatDescriptionsItem>
          <CompatDescriptionsItem :label="t('production.batches_detail.label_ba913b37715f')">{{ formatDateTime(selectedTask.actualEndAt) || '—' }}</CompatDescriptionsItem>
          <CompatDescriptionsItem :label="t('production.batches_detail.label_e77e3d58b0dc')">
            <template v-if="selectedTask.actualMinutes != null">{{ formatDuration(selectedTask.actualMinutes) }}</template>
            <template v-else-if="selectedTask.estimatedMinutes != null">{{ t('production.batches_detail.text_535c45e22096') }} {{ formatDuration(selectedTask.estimatedMinutes) }}</template>
            <span v-else>—</span>
          </CompatDescriptionsItem>
          <CompatDescriptionsItem :label="t('production.batches_detail.label_9a62e0a4ea3a')">{{ formatDateTime(selectedTask.completedAt) || '—' }}</CompatDescriptionsItem>
          <CompatDescriptionsItem v-if="selectedTask.notes" :label="t('production.batches_detail.label_daede9881787')" :span="1">
            {{ selectedTask.notes }}
          </CompatDescriptionsItem>
        </CompatDescriptions>
      </template>
    </CompatDrawer>

    <!-- 单元 F (F006 REQ-21 "以订单的模式呈现…分订单分产品分工序"): 订单整体出成率弹窗 -->
    <CompatDialog
      v-model="orderYieldVisible"
      :title="t('production.batches_detail.title_ebcef4570c30')"
      width="760px"
      append-to-body
    >
      <div v-loading="orderYieldLoading">
        <CompatAlert
          v-if="orderYieldError"
          :title="orderYieldError"
          type="info"
          :closable="false"
          show-icon
        />
        <template v-else-if="orderYield">
          <div class="order-yield-meta">
            {{ t('production.batches_detail.text_66d852d2b2b4') }} {{ orderYield.orderId }} {{ t('production.batches_detail.text_c8b281787653') }} {{ orderYield.batchCount }} {{ t('production.batches_detail.text_adc46b52038f') }}
          </div>
          <UEmpty
            v-if="orderYield.batchCount === 0"
            :description="t('production.batches_detail.description_07e737cfc1b4')"
          />
          <template v-else>
            <CompatTable :data="orderYield.batches" border stripe size="small" style="width: 100%">
              <CompatTableColumn :label="t('production.batches_detail.label_cb5386f1a98a')" min-width="180" show-overflow-tooltip>
                <template #default="{ row }">{{ row.batchNumber || ('#' + (row.batchId ?? '-')) }}</template>
              </CompatTableColumn>
              <CompatTableColumn :label="t('production.batches_detail.label_221172bab690')" width="130" align="right">
                <template #default="{ row }">{{ formatNum(row.firstStepInput) }} {{ row.firstStepInputUnit || '' }}</template>
              </CompatTableColumn>
              <CompatTableColumn :label="t('production.batches_detail.label_a9e7723c6631')" width="130" align="right">
                <template #default="{ row }">{{ formatNum(row.lastStepOutput) }} {{ row.lastStepOutputUnit || '' }}</template>
              </CompatTableColumn>
              <CompatTableColumn :label="t('production.batches_detail.label_a87227abddea')" width="120" align="center">
                <template #default="{ row }">
                  <span>{{ formatRateDash(row.cumulativeYieldRate) }}</span>
                  <UBadge v-if="row.inProgress" color="warning" size="sm" variant="outline" style="margin-left: 6px">
                    {{ t('production.batches_detail.text_dc9591e56d50') }}
                  </UBadge>
                </template>
              </CompatTableColumn>
            </CompatTable>
            <!-- 订单整体合计行: 单位不可比时 totalFirstInput/overallYieldRate 后端返 null → 显 "—" -->
            <div class="order-yield-summary">
              <span>
                {{ t('production.batches_detail.text_3cbee1d45692') }}
                {{ orderYield.totalFirstInput != null ? formatNum(orderYield.totalFirstInput) + ' ' + (orderYield.firstInputUnit || '') : '—' }}
                →
                {{ orderYield.totalLastOutput != null ? formatNum(orderYield.totalLastOutput) + ' ' + (orderYield.lastOutputUnit || '') : '—' }}
              </span>
              <span class="order-yield-rate">
                {{ t('production.batches_detail.text_8fad2e516857') }} {{ formatRateDash(orderYield.overallYieldRate) }}
              </span>
            </div>
            <div v-if="orderYield.overallYieldRate == null" class="order-yield-note">
              {{ t('production.batches_detail.text_af119046f9ea') }}
            </div>
            <div v-if="canViewPrice" class="order-yield-cost">
              <span class="cost-item">{{ t('production.batches_detail.text_7eef60fee422') }} {{ secretAwareCell(orderYield, 'totalLaborCost', formatCostDash) }}</span>
              <span class="cost-item">{{ t('production.batches_detail.text_e8e9fbc7cb37') }} {{ secretAwareCell(orderYield, 'totalMaterialCost', formatCostDash) }}</span>
              <span class="cost-item cost-item-total">{{ t('production.batches_detail.text_e202e5058d53') }} {{ secretAwareCell(orderYield, 'totalCost', formatCostDash) }}</span>
            </div>
          </template>
        </template>
      </div>
    </CompatDialog>

    <SupplementalCostsDialog
      v-if="canWrite && canViewPrice && costBatchMatches && costSupplementalEditable && batch?.productionPlanId && batch.status === 'COMPLETED'"
      v-model="supplementalCostsVisible"
      :factory-id="factoryId || ''"
      :production-plan-id="String(batch.productionPlanId)"
      :batch-number="batch.batchNumber"
      :context-key="costIdentity()"
      :equipment-cost="displayEquipmentCost"
      :other-cost="displayOtherCost"
      @saved="handleSupplementalCostsSaved"
      @costs-updated="handleSupplementalCostsSaved"
    />

    <!-- ===== SP2: 整单撤回 Dialog ===== -->
    <CompatDialog
      v-model="reversalDialogVisible"
      :title="t('production.batches_detail.title_495bbe81f02f')"
      width="520px"
      :close-on-click-modal="false"
      destroy-on-close
    >
      <!-- 批次上下文（fool-proof Rule 2） -->
      <CompatAlert
        :title="t('production.batches_detail.text_e36f5b9901af', [batch?.batchNumber || '#' + batchId])"
        type="warning"
        :closable="false"
        show-icon
        style="margin-bottom:16px"
      >
        <template #default>
          <div style="font-size:13px;color:var(--cs-muted);line-height:1.6;margin-top:4px">
            {{ t('production.batches_detail.text_3d0b2fea16ed') }} <strong>{{ batch?.productName || batch?.productType || '—' }}</strong><br>
            {{ plannedQuantityLabel }}: <strong>{{ plannedQuantityOrNull(batch) != null ? plannedQuantityOrNull(batch) + ' ' + displayProcessUnit(batch?.unit) : '—' }}</strong><br>
            {{ t('production.batches_detail.text_ae0373a145f3') }} <strong>{{ batch ? getStatusText(batch.status) : '—' }}</strong>
          </div>
        </template>
      </CompatAlert>

      <!-- 409 守卫拦截错误（fool-proof Rule 5: 显示后端 message + 跳转） -->
      <CompatAlert
        v-if="reversalError"
        :title="reversalError.message"
        type="error"
        :closable="false"
        show-icon
        style="margin-bottom:16px"
      >
        <template v-if="reversalError.actionHint" #default>
          <UButton
            color="error"
            variant="link"
            style="margin-top:4px;font-size:12px"
            @click="goToReversalList"
          >{{ t('production.batches_detail.action_e9b3e7ca8eac') }}</UButton>
        </template>
      </CompatAlert>

      <!-- 撤回原因（fool-proof Rule 3: dropdown + 其他才显 textarea） -->
      <div style="margin-bottom:8px">
        <span style="font-size:13px;font-weight:500;color:var(--cs-text)">{{ t('production.batches_detail.text_24661bdbf95b') }}</span>
        <span style="color:var(--cs-danger);margin-left:2px">*</span>
      </div>
      <CompatSelect
        v-model="reversalReasonSelected"
        :placeholder="t('production.batches_detail.placeholder_4db22d38b728')"
        style="width:100%;margin-bottom:10px"
      >
        <CompatOption :label="t('production.batches_detail.label_df8269972ba9')" value="录入错误" />
        <CompatOption :label="t('production.batches_detail.label_41514121d5da')" value="产品变更" />
        <CompatOption :label="t('production.batches_detail.label_0f22786cfc73')" value="质量问题" />
        <CompatOption :label="t('production.batches_detail.label_a93962504ddd')" value="计划调整" />
        <CompatOption :label="t('production.batches_detail.label_d2909f1647e7')" value="其他" />
      </CompatSelect>
      <CompatInput
        v-if="reversalReasonSelected === '其他'"
        v-model="reversalReasonOther"
        type="textarea"
        :rows="3"
        :placeholder="t('production.batches_detail.placeholder_a41581634609')"
        maxlength="300"
        show-word-limit
        style="margin-bottom:10px"
      />
      <CompatInput
        v-else
        v-model="reversalReasonOther"
        type="textarea"
        :rows="2"
        :placeholder="t('production.batches_detail.text_7995698c6c97', [reversalReasonLabel])"
        maxlength="200"
        show-word-limit
      />

      <CompatAlert
        :title="t('production.batches_detail.title_5311cddfe4c4')"
        type="info"
        :closable="false"
        show-icon
        style="margin-top:12px"
      />

      <template #footer>
        <div style="display:flex;justify-content:flex-end;gap:8px">
          <UButton color="neutral" variant="outline" @click="reversalDialogVisible = false">{{ t('production.batches_detail.action_2cd0f3be8738') }}</UButton>
          <UButton
            color="error"
            :loading="reversalSubmitting"
            @click="submitReversal"
          >{{ t('production.batches_detail.action_0d967347e999') }}</UButton>
        </div>
      </template>
    </CompatDialog>
  </div>
</template>

<style lang="scss" scoped>
.page-wrapper {
  height: 100%;
  width: 100%;
  overflow-y: auto;
  padding: 16px 20px;
}

.detail-header {
  display: flex;
  justify-content: space-between;
  align-items: center;
  margin-bottom: 20px;

  .header-left {
    display: flex;
    align-items: center;
    gap: 12px;
  }

  .batch-title {
    font-size: 18px;
    font-weight: 600;
    margin: 0;
    color: var(--text-color-primary, var(--cs-text));
  }
}

.kpi-row {
  display: grid;
  grid-template-columns: repeat(auto-fit, minmax(150px, 1fr));
  gap: 16px;
  margin-bottom: 20px;
}

.kpi-card {
  background: #fff;
  border: 1px solid var(--border-color-lighter, var(--cs-border));
  border-radius: 8px;
  padding: 16px 20px;
  text-align: center;

  .kpi-label {
    font-size: 13px;
    color: var(--text-color-secondary, var(--cs-muted));
    margin-bottom: 8px;
  }

  .kpi-value {
    font-size: 24px;
    font-weight: 700;
    color: var(--text-color-primary, var(--cs-text));
    line-height: 1.2;
  }

  .kpi-unit {
    font-size: 12px;
    color: var(--text-color-secondary, var(--cs-muted));
    margin-top: 4px;
  }
}

.detail-grid {
  display: grid;
  grid-template-columns: 1fr 1fr;
  gap: 16px;
}

.detail-card {
  :deep(.el-card__header) {
    padding: 12px 20px;
    border-bottom: 1px solid var(--border-color-lighter, var(--cs-border));
  }
}

.section-title {
  font-size: 15px;
  font-weight: 600;
  color: var(--text-color-primary, var(--cs-text));
}

.cost-card-header,
.cost-card-title {
  display: flex;
  align-items: center;
  gap: 10px;
}

.cost-card-header {
  justify-content: space-between;
}

.section-meta {
  font-size: 13px;
  color: var(--cs-muted);
  margin-left: 12px;
}

.cost-total {
  font-weight: 700;
  color: var(--el-color-primary);
  font-size: 15px;
}

.cost-partial-note {
  margin-top: 12px;
  padding: 8px 10px;
  border-radius: 4px;
  color: var(--el-color-warning-dark-2, #a86200);
  background: var(--el-color-warning-light-9, var(--cs-warning-soft));
  font-size: 13px;
}

.text-success { color: var(--cs-success); }
.text-warning { color: var(--cs-warning); }
.text-danger { color: var(--cs-danger); }

.yield-summary {
  margin-top: 12px;
  padding-top: 12px;
  border-top: 1px solid var(--border-color-lighter, var(--cs-border));
  font-weight: 600;
  color: var(--text-color-primary, var(--cs-text));
}

.yield-cost-summary {
  margin-top: 10px;
  display: flex;
  flex-wrap: wrap;
  gap: 8px 20px;
  font-size: 14px;
  color: var(--text-color-secondary, var(--cs-muted));

  .cost-item {
    font-weight: 500;
  }

  .cost-item-total {
    font-weight: 700;
    color: var(--el-color-primary);
  }
}

/* 适配单元5 (F006 传统报工): 批次级总损耗/总留样汇总 */
.yield-trad-summary {
  margin-top: 10px;
  display: flex;
  flex-wrap: wrap;
  gap: 8px 24px;
  font-size: 14px;
  color: var(--text-color-secondary, var(--cs-muted));

  .trad-summary-item {
    font-weight: 500;
  }
}

/* 适配单元5: 主表证据列 — 缩略图 + 张数角标 */
.evidence-cell {
  position: relative;
  display: inline-block;
  line-height: 0;
}

.evidence-thumb {
  width: 40px;
  height: 40px;
  border-radius: 4px;
  cursor: pointer;
  object-fit: cover;
  background: #111827;
}

.evidence-video {
  display: block;
}

.evidence-badge {
  position: absolute;
  right: -6px;
  bottom: -4px;
  font-size: 10px;
  line-height: 1;
  padding: 1px 3px;
  border-radius: 8px;
  background: rgba(0, 0, 0, 0.6);
  color: #fff;
}

/* 适配单元5: 展开行 — 证据照片/工时段/副产物/损耗/留样 细节 */
.trad-detail {
  padding: 8px 16px 8px 48px;
  background: var(--el-fill-color-lighter, var(--cs-surface-subtle));
}

.trad-item {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: 6px 8px;
  padding: 4px 0;
  font-size: 13px;
}

.trad-label {
  font-weight: 600;
  color: var(--text-color-secondary, var(--cs-muted));
  min-width: 56px;
}

.trad-value {
  color: var(--text-color-primary, var(--cs-text));
}

.trad-empty {
  color: var(--text-color-placeholder, #c0c4cc);
}

.trad-thumb {
  width: 56px;
  height: 56px;
  border-radius: 6px;
  cursor: pointer;
  object-fit: cover;
  background: #111827;
}

.trad-video {
  display: inline-block;
  vertical-align: middle;
}

/* T161: per-photo annotation badge wrapper */
.photo-annot-wrap {
  display: inline-flex;
  flex-direction: column;
  align-items: flex-start;
  margin-right: 8px;
  margin-bottom: 6px;
  vertical-align: top;
}

.photo-annot-badge {
  display: flex;
  flex-direction: row;
  align-items: center;
  flex-wrap: wrap;
  gap: 4px;
  margin-top: 4px;
  max-width: 72px;
}

.annot-label-tag {
  font-size: 10px;
  line-height: 1.2;
  padding: 1px 4px;
  height: auto;
}

.annot-note-text {
  font-size: 10px;
  color: var(--cs-muted);
  word-break: break-all;
  line-height: 1.3;
}

.trad-chip {
  display: inline-block;
  padding: 2px 8px;
  border-radius: 4px;
  background: var(--el-color-info-light-9, #f4f4f5);
  color: var(--text-color-primary, var(--cs-text));
  font-size: 12px;
}

.trad-chip-by {
  background: var(--el-color-success-light-9, var(--cs-success-soft));
}

/* 单元 F: 订单出成率弹窗 */
.order-yield-meta {
  margin-bottom: 12px;
  font-size: 13px;
  color: var(--text-color-secondary, var(--cs-muted));
}

.order-yield-summary {
  margin-top: 12px;
  padding-top: 12px;
  border-top: 1px solid var(--border-color-lighter, var(--cs-border));
  display: flex;
  flex-wrap: wrap;
  justify-content: space-between;
  gap: 8px 20px;
  font-weight: 600;
  color: var(--text-color-primary, var(--cs-text));

  .order-yield-rate {
    color: var(--el-color-primary);
  }
}

.order-yield-note {
  margin-top: 6px;
  font-size: 13px;
  color: var(--el-color-warning, var(--cs-warning));
}

.order-yield-cost {
  margin-top: 10px;
  display: flex;
  flex-wrap: wrap;
  gap: 8px 20px;
  font-size: 14px;
  color: var(--text-color-secondary, var(--cs-muted));

  .cost-item {
    font-weight: 500;
  }

  .cost-item-total {
    font-weight: 700;
    color: var(--el-color-primary);
  }
}

.timeline-content {
  p {
    margin: 4px 0 0;
    font-size: 13px;
    color: var(--text-color-secondary, var(--cs-muted));
  }

  .timeline-operator {
    font-size: 12px;
    color: var(--text-color-placeholder, #C0C4CC);
  }
}

/* T140: 工序明细 section */
.process-tasks-card {
  :deep(.el-card__body) {
    padding: 0;
  }

  // 缺陷 51: 从生产计划列表「分配工序操作员」深链跳转过来时短暂高亮, 2.6s 后自动褪去
  // (与 isAssignmentDeepLinkHighlighted 的 setTimeout 时长一致)。
  &.is-deep-link-highlight {
    transition: box-shadow 0.3s ease;
    box-shadow: 0 0 0 2px var(--el-color-primary, var(--cs-primary));
  }
}

.section-header-row {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 16px;
  flex-wrap: wrap;
}

.section-heading,
.task-assignment-actions {
  display: flex;
  align-items: center;
  gap: 12px;
}

.process-task-list {
  display: flex;
  flex-direction: column;
}

.process-task-row {
  display: flex;
  align-items: center;
  gap: 12px;
  padding: 12px 16px;
  cursor: pointer;
  transition: background 0.15s;
  border-bottom: 1px solid var(--border-color-lighter, var(--cs-border));

  &:last-child {
    border-bottom: none;
  }

  &:hover {
    background: var(--el-fill-color-light, var(--cs-surface-subtle));
  }
}

.task-select {
  display: inline-flex;
  align-items: center;
  flex-shrink: 0;
}

.task-order {
  flex-shrink: 0;
}

.order-badge {
  display: inline-flex;
  align-items: center;
  justify-content: center;
  width: 28px;
  height: 28px;
  border-radius: 50%;
  background: var(--el-color-primary-light-9, #ecf5ff);
  color: var(--el-color-primary, var(--cs-primary));
  font-size: 13px;
  font-weight: 700;
}

.task-main {
  flex: 1;
  min-width: 0;
  display: flex;
  align-items: center;
  gap: 8px;
}

.task-name {
  font-size: 14px;
  font-weight: 500;
  color: var(--text-color-primary, var(--cs-text));
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.task-status-tag {
  flex-shrink: 0;
}

.task-assignee {
  display: flex;
  align-items: center;
  justify-content: flex-end;
  gap: 8px;
  flex-shrink: 0;
  font-size: 13px;
  min-width: 176px;
}

.task-assignee-text {
  color: var(--text-color-secondary, var(--cs-muted));
}

.task-assignee-empty {
  color: var(--text-color-placeholder, #c0c4cc);
  font-size: 12px;
}

.assignment-dialog-body {
  display: flex;
  flex-direction: column;
  gap: 16px;
}

.assignment-field {
  label {
    display: block;
    margin-bottom: 8px;
    color: var(--text-color-primary, var(--cs-text));
    font-weight: 600;
  }
}

.field-help {
  margin: 6px 0 0;
  color: var(--text-color-secondary, var(--cs-muted));
  font-size: 12px;
  line-height: 1.5;
}

.assignment-failures {
  ul {
    margin: 10px 0 0;
    padding-left: 22px;
    color: var(--text-color-primary, var(--cs-text));
  }

  li + li {
    margin-top: 6px;
  }
}

.task-output {
  flex-shrink: 0;
  font-size: 13px;
  color: var(--cs-success);
  font-weight: 500;
}

.task-arrow {
  flex-shrink: 0;
  font-size: 18px;
  color: var(--text-color-placeholder, #c0c4cc);
  line-height: 1;
}

@media (max-width: 1200px) {
  .kpi-row {
    grid-template-columns: repeat(3, 1fr);
  }

  .detail-grid {
    grid-template-columns: 1fr;
  }
}

@media (max-width: 768px) {
  .kpi-row {
    grid-template-columns: repeat(2, 1fr);
  }
}

/* T161: 附件卡澄清 */
.attachment-card-note {
  font-size: 12px;
  font-weight: 400;
  color: var(--text-color-placeholder, #c0c4cc);
  margin-left: 4px;
}

.attachment-card-hint {
  font-size: 12px;
  color: var(--text-color-placeholder, #c0c4cc);
  margin-top: 2px;
}

/* T161: 报工证据相册卡 */
.gallery-card {
  :deep(.el-card__header) {
    padding: 12px 20px 8px;
  }
}

.gallery-grid {
  display: flex;
  flex-wrap: wrap;
  gap: 12px;
  padding: 4px 0;
}

.gallery-item {
  display: flex;
  flex-direction: column;
  align-items: center;
  gap: 4px;
  width: 100px;
}

.gallery-thumb {
  width: 100px;
  height: 100px;
  border-radius: 6px;
  cursor: pointer;
  object-fit: cover;
  background: #111827;
  display: block;
  border: 1px solid var(--border-color-lighter, var(--cs-border));
}

.gallery-thumb-video {
  cursor: default;
}

.gallery-label {
  display: flex;
  flex-direction: column;
  align-items: center;
  gap: 2px;
  width: 100%;
}

.gallery-order {
  font-size: 11px;
  font-weight: 700;
  color: var(--el-color-primary, var(--cs-primary));
}

.gallery-process-name {
  font-size: 11px;
  color: var(--text-color-secondary, var(--cs-muted));
  text-align: center;
  max-width: 100%;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.gallery-phase-tag {
  font-size: 10px;
}

/* SP1 T6 双产出: semiCode 副标题 (在半成品产出量下方小字) */
.semi-code-text {
  font-size: 11px;
  color: var(--text-color-secondary, var(--cs-muted));
  margin-top: 2px;
  white-space: nowrap;
  overflow: hidden;
  text-overflow: ellipsis;
  max-width: 140px;
}
.quality-evidence-note {
  margin: 4px 0 0;
  color: var(--el-text-color-secondary);
  font-size: 12px;
}
</style>
