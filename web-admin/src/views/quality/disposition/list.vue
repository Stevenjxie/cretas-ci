<script setup lang="ts">
import { CompatAlert, CompatBadge, CompatButton, CompatDialog, CompatDivider, CompatForm, CompatFormItem, CompatInput, CompatOption, CompatRadioButton, CompatRadioGroup, CompatSelect, CompatTabPane, CompatTable, CompatTableColumn, CompatTabs, CompatTag } from '@/components/compat';
import { ElMessage, ElMessageBox } from 'element-plus';
import { useT } from '@/i18n-pilot/useT';
const { t } = useT();

import ListEmptyExplain from '@/components/common/ListEmptyExplain.vue';
// 不良品处置/放行 (Quality Disposition) —— 质量主管人工决策界面。
//
// 接入既有、此前无 UI 的 QualityDispositionController:
//   evaluate  只读评估建议 (基于合格率/缺陷率规则)
//   execute   执行处置决策 (若需审批, 后端自动转入待审批队列)
//   pending   待审批处置列表
//   {id}/approve  审批(批准/拒绝), 批准后后端自动执行
//
// 重要: 本页复用既有处置评估、审批和执行服务；库存隔离/放行由后端按处置规则桥接，
// 前端不手工改库存数量，避免把审批记录误当成库存事实。
import { ref, computed, onMounted, watch } from 'vue';
import { useRoute, useRouter } from 'vue-router';
import { useAuthStore } from '@/store/modules/auth';
import { usePermissionStore } from '@/store/modules/permission';
import { get } from '@/api/request';

import { Refresh, WarningFilled } from '@element-plus/icons-vue';
import { formatDateTimeCell } from '@/utils/tableFormatters';
import ProductionBatchPicker from '../ProductionBatchPicker.vue';
import type { TableRow } from '@/types/api';
import SelfApprovalReasonField from '@/components/approval/SelfApprovalReasonField.vue';
import { isSelfApproval, validateSelfApprovalReason } from '@/utils/selfApproval';
import { dispositionResultFilter } from '../reinspectionRelease';
import {
  getAvailableActions,
  evaluateDisposition,
  executeDisposition,
  getPendingDispositions,
  approveDisposition,
  listHeldGoodsBatches,
  releaseHeldGoods,
  type HeldGoodsBatchDTO,
  type DispositionActionInfo,
  type DispositionActionCode,
  type DispositionEvaluationDTO,
  type PendingDispositionDTO,
} from '@/api/quality-disposition';

const authStore = useAuthStore();
const permissionStore = usePermissionStore();
const route = useRoute();
const router = useRouter();
const factoryId = computed(() => authStore.factoryId);
const canWrite = computed(() => permissionStore.canWrite('quality'));
const currentUserId = computed(() => authStore.user?.id ?? null);
const currentUserName = computed(() => authStore.user?.fullName || authStore.user?.username || '');

const scopedBatchId = ref('');
const scopedBatch = ref<TableRow | null>(null);
const contextError = ref('');
const contextLoading = ref(false);
const hasBatchContext = computed(() => route.query.batchId != null);

const activeTab = ref<'inspections' | 'approvals' | 'heldGoods'>('inspections');

// ==================== 成品仍在隔离的已放行批次 (Owner 2026-11-09) ====================
// 批次已经放行, 但当时 (例如分不清成品属于哪个批次) 计划里的成品没放。补齐血缘等之后, 一个人申请即可:
// 后端按现在的数据重跑一遍计划级放行, 每道检查重新来; 仍分不清就一个不放并说原因。
const heldBatches = ref<HeldGoodsBatchDTO[]>([]);
const heldLoading = ref(false);
const releasingHeldId = ref<number | null>(null);

const heldError = ref('');

async function loadHeldBatches() {
  if (!factoryId.value) return;
  heldLoading.value = true;
  try {
    heldBatches.value = await listHeldGoodsBatches(factoryId.value);
    heldError.value = '';
  } catch (error) {
    // 查不到就明说, 不当成「没有」把页签藏掉 (#1548 第二轮审查 6)
    heldError.value = error instanceof Error ? error.message : '查询成品隔离情况失败';
  } finally {
    heldLoading.value = false;
  }
  // 列表空了而页签正开着: 页签会消失, 切回默认页签, 不留一块空白
  if (heldBatches.value.length === 0 && activeTab.value === 'heldGoods') {
    activeTab.value = 'inspections';
  }
}

async function handleReleaseHeld(row: HeldGoodsBatchDTO) {
  if (!factoryId.value || releasingHeldId.value != null) return;
  try {
    await ElMessageBox.confirm(
      `批次 ${row.batchNumber}${row.productName ? '（' + row.productName + '）' : ''} 已放行，`
        + `所在计划 ${row.productionPlanId}：这次能放 ${row.releasableNow} 个成品批次`
        + (row.unclearOwnership > 0 ? `，${row.unclearOwnership} 个因分不清归属卡住（补齐血缘后才放得出）` : '')
        + '。\n'
        + '系统会按现在的数据重新核对（成品归属、召回、超时判废、同计划未处置的批次），能放的才放。',
      t('quality.disposition_list.message_812ef52cd1a1'),
      { type: 'warning', confirmButtonText: t('quality.disposition_list.confirmbuttontext_d8e1c374b46c'), cancelButtonText: t('quality.disposition_list.cancelbuttontext_2cd0f3be8738'), customStyle: { whiteSpace: 'pre-line' } },
    );
  } catch {
    return;
  }
  releasingHeldId.value = row.productionBatchId;
  try {
    const result = await releaseHeldGoods(factoryId.value, row.productionBatchId);
    if ((result.finishedGoodsHeld ?? 0) > 0) {
      ElMessage({ type: 'warning', message: result.message, duration: 0, showClose: true });
    } else {
      ElMessage.success(result.message);
    }
    await loadHeldBatches();
  } catch (error) {
    console.error('申请放行成品失败:', error);
  } finally {
    releasingHeldId.value = null;
  }
}

// ==================== Tab 1: 待处置质检 ====================
const inspectionLoading = ref(false);
const inspectionRows = ref<TableRow[]>([]);
let openedInspectionQueryId = '';
const batchLookup = ref<Map<string, TableRow>>(new Map());

function filterBatch(batchId?: string) {
  const query = { ...route.query };
  delete query.inspectionId;
  if (batchId) query.batchId = batchId;
  else delete query.batchId;
  void router.push({ query });
}

// Resolve only missing row labels, independently of the search menu's current results.
let lookupRequest = 0;
async function loadBatchLookup(missing: Set<string>, token: number) {
  const factory = factoryId.value;
  for (let page = 1; factory && missing.size; page++) {
    const res = await get<{ content: TableRow[]; totalPages: number }>(`/${factory}/processing/batches`, {
      params: { page, size: 100 },
    });
    if (token !== lookupRequest || factory !== factoryId.value || hasBatchContext.value) return;
    if (!res.success || !Array.isArray(res.data?.content) || !Number.isInteger(res.data.totalPages)) {
      throw new Error(res.message);
    }
    for (const batch of res.data.content) {
      if (missing.delete(String(batch.id))) batchLookup.value.set(String(batch.id), batch);
    }
    if (page >= res.data.totalPages || !res.data.content.length) break;
  }
}

function batchInfo(productionBatchId: unknown): TableRow | undefined {
  if (productionBatchId == null) return undefined;
  return batchLookup.value.get(String(productionBatchId));
}

function batchLabel(productionBatchId: unknown): string {
  const b = batchInfo(productionBatchId);
  if (!b) return productionBatchId != null ? `批次 #${productionBatchId}` : '-';
  return `${b.batchNumber || '#' + productionBatchId}${b.productName ? ' - ' + b.productName : ''}`;
}

function returnToTrace() {
  const batchNumber = scopedBatch.value?.batchNumber;
  if (typeof batchNumber === 'string') {
    void router.push({ path: '/production/traceability', query: { batchNumber } });
  }
}

let contextRequest = 0;
let inspectionLoadToken = 0;
watch(() => [route.query.batchId, route.query.inspectionId, factoryId.value], async () => {
  const requestId = ++contextRequest;
  scopedBatch.value = null;
  scopedBatchId.value = '';
  contextError.value = '';
  contextLoading.value = false;
  inspectionRows.value = [];
  inspectionLoading.value = false;
  openedInspectionQueryId = '';
  if (!hasBatchContext.value) {
    batchLookup.value.clear();
    await loadPendingInspections(contextRequest, '');
    return;
  }
  const batchId = route.query.batchId;
  if (typeof batchId !== 'string' || !/^[1-9]\d*$/.test(batchId) || !factoryId.value) {
    contextError.value = '批次信息无效，请从批次追溯页面重新进入';
    return;
  }
  contextLoading.value = true;
  try {
    const response = await get<TableRow>(`/${factoryId.value}/processing/batches/${encodeURIComponent(batchId)}`);
    if (requestId !== contextRequest) return;
    if (!response.success || !response.data || String(response.data.id) !== batchId) {
      throw new Error(response.message || '未找到当前工厂的生产批次');
    }
    scopedBatchId.value = batchId;
    scopedBatch.value = response.data;
    batchLookup.value = new Map([[batchId, response.data]]);
    await loadPendingInspections(requestId, batchId);
  } catch (error) {
    if (requestId === contextRequest) contextError.value = error instanceof Error ? error.message : '批次读取失败，请重试';
  } finally {
    if (requestId === contextRequest) contextLoading.value = false;
  }
}, { immediate: true });

async function loadPendingInspections(expectedContextRequest = contextRequest, expectedBatchId = scopedBatchId.value) {
  if (!factoryId.value) return;
  const loadToken = ++inspectionLoadToken;
  inspectionLoading.value = true;
  try {
    // 🔴 2026-08-28 逐屏走查: 这里原本发**两次**请求(result=FAIL / result=CONDITIONAL)
    //   再把两份结果拼起来。而后端 `getInspections` **根本没有声明 result 这个参数** ——
    //   Spring 对未声明的请求参数**静默忽略**, 于是两次调用完全相同, 各自拿到一份
    //   **全量**质检记录, 拼接后**每条渲染两遍**, 而且 PASS / PENDING 的行也混了进来
    //   (这个屏叫「待处置质检」, 本该只有不合格和有条件放行)。
    //
    // ▎证据就在屏上: 只请求了 FAIL+CONDITIONAL, 却渲染出了 PASS 的行。
    //
    // ⇒ 后端已支持逗号分隔的 `result`; 这里改成**一次**调用, 由数据源过滤。
    //   ⛔ 不在前端本地过滤: 那样仍要拉全量, 且分页会失真。
    const res = await get(`/${factoryId.value}/processing/quality/inspections`, {
      params: {
        page: 1,
        size: 100,
        // FAILED 批次的 PASS 复检仍需人工处置；全厂列表保持原结果过滤。
        result: dispositionResultFilter(expectedBatchId ? scopedBatch.value : null),
        batchId: expectedBatchId || undefined,
      },
    });
    if (loadToken !== inspectionLoadToken
      || expectedContextRequest !== contextRequest
      || expectedBatchId !== scopedBatchId.value) return;
    const list: TableRow[] = res.success && res.data ? (res.data.content || []) : [];
    inspectionRows.value = [...list].sort((a, b) =>
      String(b.inspectionDate || '').localeCompare(String(a.inspectionDate || ''))
    );
    const inspectionId = typeof route.query.inspectionId === 'string' ? route.query.inspectionId : '';
    if (inspectionId && inspectionId !== openedInspectionQueryId) {
      const target = inspectionRows.value.find((row) => String(row.id) === inspectionId);
      if (target) {
        openedInspectionQueryId = inspectionId;
        openDispositionDialog(target);
      }
    }
  } catch (error) {
    // Interceptor 已弹出具体的 sticky 错误提示
    console.error('加载待处置质检记录失败:', error);
  } finally {
    if (loadToken === inspectionLoadToken
      && expectedContextRequest === contextRequest
      && expectedBatchId === scopedBatchId.value) {
      inspectionLoading.value = false;
    }
  }
}

function getResultLabel(result: unknown): string {
  if (result === 'PASS') return '复检合格';
  if (result === 'FAIL' || result === 'FAILED') return '不合格';
  if (result === 'CONDITIONAL') return '有条件放行';
  return String(result ?? '-');
}

// ==================== 处置动作元数据 (来自后端 /actions, 供 dropdown 使用) ====================
const actionOptions = ref<DispositionActionInfo[]>([]);
async function loadActionOptions() {
  if (!factoryId.value) return;
  actionOptions.value = await getAvailableActions(factoryId.value);
}

const ACTION_TAG_TYPE: Record<string, string> = {
  RELEASE: 'success',
  CONDITIONAL_RELEASE: 'warning',
  REWORK: 'warning',
  SCRAP: 'danger',
  SPECIAL_APPROVAL: 'danger',
  HOLD: 'info',
};

const ACTION_LABELS: Record<string, string> = {
  RELEASE: '直接放行',
  CONDITIONAL_RELEASE: '条件放行',
  REWORK: '返工',
  SCRAP: '报废',
  SPECIAL_APPROVAL: '特批处置',
  HOLD: '隔离待定',
};

const APPROVAL_LEVEL_LABELS: Record<string, string> = {
  SUPERVISOR: '主管审批',
  QUALITY_HEAD: '质量负责人审批',
  QUALITY_MANAGER: '质量负责人审批',
  FACTORY_MANAGER: '厂长审批',
  MANAGER: '经理审批',
};

function actionTagType(code: string | undefined | null): string {
  return (code && ACTION_TAG_TYPE[code]) || 'info';
}

function actionDisplayName(code: string | undefined | null): string {
  if (code && ACTION_LABELS[code]) return ACTION_LABELS[code];
  const found = actionOptions.value.find((a) => a.actionCode === code);
  return found?.actionName || String(code ?? '-');
}

function approvalLevelText(level: string | undefined | null): string {
  if (!level) return '-';
  return APPROVAL_LEVEL_LABELS[String(level).toUpperCase()] || '待确认审批级别';
}

function evaluationReasonText(reason: string | undefined | null, action: string | undefined | null): string {
  const value = String(reason || '').trim();
  if (value && /[\u4e00-\u9fff]/.test(value)) return value;
  const actionText = actionDisplayName(action);
  return `根据本次质检结果，系统建议${actionText}，请结合现场情况复核。`;
}

// ==================== 处置对话框 (评估 → 决策 → 执行) ====================
const dispositionDialogVisible = ref(false);
const dispositionRow = ref<TableRow | null>(null);
const evaluating = ref(false);
const evaluation = ref<DispositionEvaluationDTO | null>(null);
const selectedAction = ref<DispositionActionCode | ''>('');
const comment = ref('');
const executing = ref(false);

function openDispositionDialog(row: TableRow) {
  dispositionRow.value = row;
  selectedAction.value = '';
  comment.value = '';
  evaluation.value = null;
  dispositionDialogVisible.value = true;
  loadEvaluation(row);
}

async function loadEvaluation(row: TableRow) {
  if (!factoryId.value) return;
  evaluating.value = true;
  try {
    const result = await evaluateDisposition(factoryId.value, {
      inspectionId: row.id,
      productionBatchId: row.productionBatchId,
      inspectorId: row.inspectorId,
      inspectionDate: row.inspectionDate,
      sampleSize: row.sampleSize,
      passCount: row.passCount,
      failCount: row.failCount,
      passRate: row.passRate,
      result: row.result,
      notes: row.notes,
    });
    evaluation.value = result;
    selectedAction.value = result.recommendedAction;
  } catch (error) {
    console.error('评估处置建议失败:', error);
  } finally {
    evaluating.value = false;
  }
}

function pickAlternative(action: DispositionActionCode) {
  selectedAction.value = action;
}

// 高风险动作 (非直接放行) 必须留处置理由, 便于审计与后续审批人判断依据 —— 放行本身
// 通常无需说明 (合格率达标即可放行), 但其余动作都影响后续流程/成本, 理由必填。
const requiresComment = computed(() => selectedAction.value !== '' && selectedAction.value !== 'RELEASE');

async function submitDisposition() {
  if (!dispositionRow.value || !factoryId.value || currentUserId.value == null) {
    ElMessage.error(t('quality.disposition_list.message_1d2eb99d6207'));
    return;
  }
  const executorId = currentUserId.value;
  if (!selectedAction.value) {
    ElMessage.warning(t('quality.disposition_list.message_fb91b3ff5740'));
    return;
  }
  if (requiresComment.value && !comment.value.trim()) {
    ElMessage.warning(t('quality.disposition_list.message_50ce9404bdc2'));
    return;
  }
  executing.value = true;
  try {
    const result = await executeDisposition(factoryId.value, {
      batchId: dispositionRow.value.productionBatchId,
      inspectionId: dispositionRow.value.id,
      actionCode: selectedAction.value,
      operatorComment: comment.value.trim() || undefined,
      executorId,
    });
    if (result.approvalInitiated) {
      ElMessage({
        type: 'warning',
        message: `${result.message} — 请到"待审批处置"页签跟进`,
        duration: 0,
        showClose: true,
      });
    } else if ((result.finishedGoodsHeld ?? 0) > 0) {
      // Q2/Q4: 还有成品留在隔离 (要复核 / 同计划还有批次没解除 / 报废召回批次的货等), 原因在 message 里, 不能一闪而过
      ElMessage({ type: 'warning', message: result.message, duration: 0, showClose: true });
    } else {
      ElMessage.success(`${result.message}${result.nextSteps ? ' — ' + result.nextSteps : ''}`);
    }
    dispositionDialogVisible.value = false;
    loadPendingInspections();
    loadPendingApprovals();
  } catch (error) {
    // Interceptor 已弹出具体的 sticky 错误提示
    console.error('执行处置失败:', error);
  } finally {
    executing.value = false;
  }
}

// ==================== Tab 2: 待审批处置 ====================
const approvalLoading = ref(false);
const approvalRows = ref<PendingDispositionDTO[]>([]);

watch([inspectionRows, approvalRows, hasBatchContext, factoryId], async () => {
  const token = ++lookupRequest;
  if (hasBatchContext.value || !factoryId.value) return;
  const missing = new Set<string>();
  for (const row of [...inspectionRows.value, ...approvalRows.value]) {
    if (!row.batchNumber && row.productionBatchId != null && !batchInfo(row.productionBatchId)) {
      missing.add(String(row.productionBatchId));
    }
  }
  try {
    await loadBatchLookup(missing, token);
  } catch (error) {
    if (token === lookupRequest) ElMessage.error(error instanceof Error && error.message
      ? error.message : t('quality.inspections_list.message_5c05bb94dc40'));
  }
});

// 筛选: 处置动作 (decisionMade) 是固定业务枚举 (RELEASE/CONDITIONAL_RELEASE/REWORK/SCRAP/
// SPECIAL_APPROVAL/HOLD), 复用已从后端加载的 actionOptions 元数据, 走服务端筛选(新 Repository
// 重载, 见后端 DecisionAuditLogRepository#findQualityPendingApprovals(factoryId, decisionMade))。
// 触发规则 (ruleConfigName) 是质检规则配置的自由文本名称 (可增删配置, 非固定枚举), 按当前已加载
// 数据动态生成选项 + 前端本地过滤, 对齐 system/work-processes/index.vue 的 categoryOptions 模式。
const filterDecisionMade = ref<DispositionActionCode | ''>('');
const filterRuleConfigName = ref('');

const ruleConfigNameOptions = computed(() => {
  const set = new Set(approvalRows.value.map(r => r.ruleConfigName).filter((v): v is string => !!v));
  return Array.from(set).sort();
});

const filteredApprovalRows = computed(() => approvalRows.value.filter(row => {
  if (filterRuleConfigName.value && row.ruleConfigName !== filterRuleConfigName.value) return false;
  return true;
}));

function handleApprovalFilterChange() {
  loadPendingApprovals();
}

function handleApprovalFilterReset() {
  filterDecisionMade.value = '';
  filterRuleConfigName.value = '';
  loadPendingApprovals();
}

async function loadPendingApprovals() {
  if (!factoryId.value) return;
  approvalLoading.value = true;
  try {
    approvalRows.value = await getPendingDispositions(factoryId.value, {
      decisionMade: filterDecisionMade.value || undefined,
    });
  } catch (error) {
    console.error('加载待审批处置列表失败:', error);
  } finally {
    approvalLoading.value = false;
  }
}

// ==================== 审批对话框 ====================
const approveDialogVisible = ref(false);
const approveRow = ref<PendingDispositionDTO | null>(null);
const approveForm = ref<{ approved: boolean; comment: string }>({ approved: true, comment: '' });
const approving = ref(false);
// 本人审批 (纪律排查 B3): 当前登录人就是处置申请人时, 批准必须写原因 (驳回时拒绝原因即本人原因)
const selfApprovalReason = ref('');
const isSelfApprove = computed(() => approveForm.value.approved
  && isSelfApproval(approveRow.value?.executorId, currentUserId.value));

function openApproveDialog(row: PendingDispositionDTO) {
  approveRow.value = row;
  approveForm.value = { approved: true, comment: '' };
  selfApprovalReason.value = '';
  approveDialogVisible.value = true;
}

async function submitApprove() {
  if (!approveRow.value || !factoryId.value || currentUserId.value == null) {
    ElMessage.error(t('quality.disposition_list.message_1d2eb99d6207'));
    return;
  }
  const approverId = currentUserId.value;
  if (!approveForm.value.approved && !approveForm.value.comment.trim()) {
    ElMessage.warning(t('quality.disposition_list.message_eaba46526bf7'));
    return;
  }
  if (isSelfApprove.value) {
    const invalid = validateSelfApprovalReason(selfApprovalReason.value);
    if (invalid) {
      ElMessage({ message: invalid, type: 'error', duration: 0, showClose: true });
      return;
    }
  }
  approving.value = true;
  try {
    const result = await approveDisposition(factoryId.value, approveRow.value.id, {
      approved: approveForm.value.approved,
      approverId,
      approverName: currentUserName.value || undefined,
      comment: approveForm.value.comment.trim() || undefined,
      selfApprovalReason: isSelfApprove.value ? selfApprovalReason.value.trim() : undefined,
    });
    if ((result.finishedGoodsHeld ?? 0) > 0) {
      ElMessage({ type: 'warning', message: result.message, duration: 0, showClose: true });
    } else {
      ElMessage.success(result.message);
    }
    approveDialogVisible.value = false;
    loadPendingApprovals();
    loadPendingInspections();
  } catch (error) {
    console.error('审批处置失败:', error);
  } finally {
    approving.value = false;
  }
}

function handleRefresh() {
  loadPendingInspections();
  loadPendingApprovals();
  loadHeldBatches();
}

onMounted(() => {
  loadActionOptions();
  loadPendingApprovals();
  loadHeldBatches();
});
</script>

<template>
  <div class="page-wrapper">
    <CompatAlert v-if="contextError" :title="contextError" type="error" :closable="false" show-icon />
    <CompatAlert v-else-if="scopedBatch" :title="`当前批次：${scopedBatch.batchNumber} · ${scopedBatch.productName || ''}`" type="info" :closable="false">
      {{ t('quality.disposition_list.text_a342820550e9') }}
      <UButton variant="link" color="primary" @click="returnToTrace">{{ t('quality.disposition_list.action_dddb620e1a0b') }}</UButton>
    </CompatAlert>
    <UCard class="page-card" >
      <template #header>
        <div class="card-header">
          <div class="header-left">
            <span class="page-title">{{ t('quality.disposition_list.text_53c63bad8b6a') }}</span>
          </div>
          <div class="header-right">
            <CompatButton :icon="Refresh" @click="handleRefresh">{{ t('quality.disposition_list.action_aee887434131') }}</CompatButton>
          </div>
        </div>
      </template>

      <CompatAlert
        type="info"
        :closable="false"
        show-icon
        class="scope-alert"
      >
        <template #title>
          {{ t('quality.disposition_list.text_cd00f7ddd354') }}
        </template>
      </CompatAlert>

      <CompatAlert v-if="heldError" type="error" :closable="false" show-icon style="margin-bottom: 12px"
        :title="`成品隔离情况查不到：${heldError}`" />
      <CompatTabs v-model="activeTab">
        <CompatTabPane :label="t('quality.disposition_list.label_a1ba8efdd1e7')" name="inspections">
          <ProductionBatchPicker v-if="!hasBatchContext" class="mb-3 max-w-sm" :factory-id="factoryId"
            @update:model-value="filterBatch" />
          <UButton v-else class="mb-3" variant="outline" @click="filterBatch()">{{ t('quality.disposition_list.action_cb5d682bac3d') }}</UButton>
          <CompatTable class="cs-table"
            :data="inspectionRows"
            v-loading="inspectionLoading"
            stripe
            border
            style="width: 100%"
          >
            <template #empty><ListEmptyExplain illustration="quality" empty-title="没有待处置的质检记录" empty-hint="质检不合格的批次会出现在这里等待处置；没有则说明暂无不合格批次。" /></template>
            <CompatTableColumn :label="t('quality.disposition_list.label_c675b0572236')" min-width="200" show-overflow-tooltip>
              <template #default="{ row }">{{ row.batchNumber || batchLabel(row.productionBatchId) }}</template>
            </CompatTableColumn>
            <CompatTableColumn :label="t('quality.disposition_list.label_cead58e8a929')" width="150" align="center">
              <template #default="{ row }">
                {{ row.sampleSize ?? '-' }} / {{ row.passCount ?? '-' }} / {{ row.failCount ?? '-' }}
              </template>
            </CompatTableColumn>
            <CompatTableColumn :label="t('quality.disposition_list.label_fbffda229a2e')" width="90" align="center">
              <template #default="{ row }">{{ row.passRate != null ? Number(row.passRate).toFixed(1) + '%' : '-' }}</template>
            </CompatTableColumn>
            <CompatTableColumn :label="t('quality.disposition_list.label_12098898d6e5')" width="90" align="center">
              <template #default="{ row }">{{ row.defectRate != null ? Number(row.defectRate).toFixed(1) + '%' : '-' }}</template>
            </CompatTableColumn>
            <CompatTableColumn prop="qualityGrade" :label="t('quality.disposition_list.label_337717173807')" width="70" align="center" />
            <CompatTableColumn :label="t('quality.disposition_list.label_a63cd6a7f26f')" width="110" align="center">
              <template #default="{ row }">
                <CompatTag :type="row.result === 'PASS' ? 'success' : row.result === 'CONDITIONAL' ? 'warning' : 'danger'" size="small">
                  {{ getResultLabel(row.result) }}
                </CompatTag>
              </template>
            </CompatTableColumn>
            <CompatTableColumn prop="inspectionDate" :label="t('quality.disposition_list.label_ce2e2c5dd676')" width="130" />
            <CompatTableColumn prop="notes" :label="t('quality.disposition_list.label_daede9881787')" min-width="150" show-overflow-tooltip />
            <CompatTableColumn :label="t('quality.disposition_list.label_ed31fbb483ee')" width="100" fixed="right" align="center">
              <template #default="{ row }">
                <UButton
                  v-if="canWrite"
                  color="primary"
                  variant="link"
                  size="sm"
                  @click="openDispositionDialog(row)"
                >{{ t('quality.disposition_list.action_7df85adf25ec') }}</UButton>
                <span v-else>-</span>
              </template>
            </CompatTableColumn>
          </CompatTable>
        </CompatTabPane>

        <CompatTabPane name="approvals">
          <template #label>
            {{ t('quality.disposition_list.text_d20cc4b0374e') }}
            <CompatBadge v-if="approvalRows.length" :value="approvalRows.length" class="tab-badge" />
          </template>

          <!-- 筛选: 处置动作(服务端) + 触发规则(按当前已加载数据动态生成, 前端本地过滤) -->
          <div class="filter-bar">
            <CompatSelect
              v-model="filterDecisionMade"
              :placeholder="t('quality.disposition_list.placeholder_0afd76faeaba')"
              clearable
              style="width: 160px"
              @change="handleApprovalFilterChange"
            >
              <CompatOption
                v-for="opt in actionOptions"
                :key="opt.actionCode"
                :label="actionDisplayName(opt.actionCode)"
                :value="opt.actionCode"
              />
            </CompatSelect>
            <CompatSelect
              v-model="filterRuleConfigName"
              :placeholder="t('quality.disposition_list.placeholder_daa0ca54d738')"
              clearable
              style="width: 180px"
            >
              <CompatOption v-for="name in ruleConfigNameOptions" :key="name" :label="name" :value="name" />
            </CompatSelect>
            <CompatButton :icon="Refresh" @click="handleApprovalFilterReset">{{ t('quality.disposition_list.action_cb5d682bac3d') }}</CompatButton>
          </div>

          <CompatTable class="cs-table"
            :data="filteredApprovalRows"
            v-loading="approvalLoading"
            stripe
            border
            style="width: 100%"
          >
            <template #empty><ListEmptyExplain illustration="quality" empty-title="没有待审批的处置申请" empty-hint="提交处置申请后会出现在这里等待审批。" /></template>
            <CompatTableColumn :label="t('quality.disposition_list.label_c675b0572236')" min-width="200" show-overflow-tooltip>
              <template #default="{ row }">
                {{ row.batchNumber || batchLabel(row.productionBatchId) }}
              </template>
            </CompatTableColumn>
            <CompatTableColumn :label="t('quality.disposition_list.label_7033f7026579')" width="130" align="center">
              <template #default="{ row }">
                <CompatTag :type="actionTagType(row.decisionMade)" size="small">
                  {{ actionDisplayName(row.decisionMade) }}
                </CompatTag>
              </template>
            </CompatTableColumn>
            <CompatTableColumn prop="reason" :label="t('quality.disposition_list.label_de1886a05b05')" min-width="200" show-overflow-tooltip />
            <CompatTableColumn :label="t('quality.disposition_list.label_0a2a5c33dd5c')" width="120">
              <template #default="{ row }">{{ row.executorName || (row.executorId != null ? `编号 #${row.executorId}` : t('quality.disposition_list.text_7450cc5b16e2')) }}</template>
            </CompatTableColumn>
            <CompatTableColumn :label="t('quality.disposition_list.label_a35850615cac')" width="130" align="center">
              <template #default="{ row }">{{ approvalLevelText(row.approvalLevel) }}</template>
            </CompatTableColumn>
            <CompatTableColumn prop="ruleConfigName" :label="t('quality.disposition_list.label_42b1af7348e9')" width="140" show-overflow-tooltip />
            <CompatTableColumn prop="createdAt" :label="t('quality.disposition_list.label_e9b5d944cc4b')" width="180" :formatter="formatDateTimeCell" />
            <CompatTableColumn :label="t('quality.disposition_list.label_ed31fbb483ee')" width="100" fixed="right" align="center">
              <template #default="{ row }">
                <UButton
                  v-if="canWrite"
                  color="primary"
                  variant="link"
                  size="sm"
                  @click="openApproveDialog(row)"
                >{{ t('quality.disposition_list.action_64d021080a5f') }}</UButton>
                <span v-else>-</span>
              </template>
            </CompatTableColumn>
          </CompatTable>
        </CompatTabPane>

        <!-- 只在「已放行批次的计划里有按一下就有用的隔离成品」时出现 (Owner 2026-11-09, #1548 第二轮审查 6) -->
        <CompatTabPane v-if="heldBatches.length > 0" name="heldGoods" :label="`成品仍在隔离 (${heldBatches.length})`">
          <CompatAlert type="info" :closable="false" show-icon style="margin-bottom: 12px"
            :title="t('quality.disposition_list.title_6944479cbd28')" />
          <CompatTable class="cs-table" v-loading="heldLoading" :data="heldBatches" border stripe>
            <CompatTableColumn prop="batchNumber" :label="t('quality.disposition_list.label_c675b0572236')" min-width="180" />
            <CompatTableColumn prop="productName" :label="t('quality.disposition_list.label_7d432cf3863b')" min-width="140" />
            <CompatTableColumn prop="productionPlanId" :label="t('quality.disposition_list.label_d8393f4287a5')" min-width="200" />
            <CompatTableColumn :label="t('quality.disposition_list.label_c638f8b0ed16')" width="110" align="right">
              <template #default="{ row }">{{ row.releasableNow }}</template>
            </CompatTableColumn>
            <CompatTableColumn :label="t('quality.disposition_list.label_1a5b25f79be8')" min-width="220">
              <template #default="{ row }">
                <span v-if="row.unclearOwnership > 0">{{ row.unclearOwnership }} {{ t('quality.disposition_list.text_c43d604c48d1') }}{{ row.unclearReason }}</span>
                <span v-else>-</span>
              </template>
            </CompatTableColumn>
            <CompatTableColumn :label="t('quality.disposition_list.label_ed31fbb483ee')" width="180" fixed="right">
              <template #default="{ row }">
                <UButton
                  v-if="canWrite"
                  data-testid="disposition-release-held-goods"
                  color="primary"
                  variant="link"
                  :loading="releasingHeldId === row.productionBatchId"
                  :disabled="releasingHeldId != null"
                  @click="handleReleaseHeld(row)"
                >{{ t('quality.disposition_list.action_812ef52cd1a1') }}</UButton>
              </template>
            </CompatTableColumn>
          </CompatTable>
        </CompatTabPane>
      </CompatTabs>
    </UCard>

    <!-- 处置对话框: 评估建议 → 人工决策 → 执行 -->
    <CompatDialog
      v-model="dispositionDialogVisible"
      :title="`不良品处置 — ${dispositionRow?.batchNumber || batchLabel(dispositionRow?.productionBatchId)}`"
      width="560px"
      destroy-on-close
    >
      <div v-if="dispositionRow" class="disposition-context">
        <div class="context-row">
          <span>{{ t('quality.disposition_list.text_f4ddd25eec31') }} {{ dispositionRow.sampleSize ?? '-' }}</span>
          <span>{{ t('quality.disposition_list.text_c84ad61b176d') }} {{ dispositionRow.passCount ?? '-' }}</span>
          <span>{{ t('quality.disposition_list.text_08f69e042710') }} {{ dispositionRow.failCount ?? '-' }}</span>
          <span>{{ t('quality.disposition_list.text_fbffda229a2e') }} {{ dispositionRow.passRate != null ? Number(dispositionRow.passRate).toFixed(1) + '%' : '-' }}</span>
        </div>
        <div class="context-row">
          <CompatTag :type="dispositionRow.result === 'PASS' ? 'success' : dispositionRow.result === 'CONDITIONAL' ? 'warning' : 'danger'" size="small">
            {{ getResultLabel(dispositionRow.result) }}
          </CompatTag>
          <span v-if="dispositionRow.notes" class="context-notes">{{ dispositionRow.notes }}</span>
        </div>
      </div>

      <CompatDivider content-position="left">{{ t('quality.disposition_list.text_14990b71f837') }}</CompatDivider>
      <div v-loading="evaluating" style="min-height: 60px">
        <template v-if="evaluation">
          <div class="eval-row">
            <span>{{ t('quality.disposition_list.text_c7af8558dae3') }}</span>
            <CompatTag :type="actionTagType(evaluation.recommendedAction)" size="small">
              {{ actionDisplayName(evaluation.recommendedAction) }}
            </CompatTag>
            <span v-if="evaluation.confidence != null" class="eval-confidence">{{ t('quality.disposition_list.text_b4f01cf8324d') }} {{ Number(evaluation.confidence).toFixed(0) }}%</span>
          </div>
          <div class="eval-reason">{{ evaluationReasonText(evaluation.reason, evaluation.recommendedAction) }}</div>
          <div v-if="evaluation.requiresApproval" class="eval-approval-hint">
            <span><WarningFilled /></span>
            {{ t('quality.disposition_list.text_2a1a595a0e2d') }}
          </div>
          <div v-if="evaluation.alternativeActions?.length" class="eval-alternatives">
            {{ t('quality.disposition_list.text_afc751ed7a9f') }}
            <UBadge
              v-for="alt in evaluation.alternativeActions"
              :key="alt.action"
              class="alt-tag"
              size="sm"
              variant="outline"
              @click="pickAlternative(alt.action)"
            >{{ actionDisplayName(alt.action) }}</UBadge>
          </div>
        </template>
        <template v-else-if="!evaluating">
          <span class="eval-empty">{{ t('quality.disposition_list.text_8c353a5b0658') }}</span>
        </template>
      </div>

      <CompatForm label-width="90px" class="disposition-form">
        <CompatFormItem :label="t('quality.disposition_list.label_7033f7026579')" required>
          <CompatSelect v-model="selectedAction" :placeholder="t('quality.disposition_list.placeholder_b6e110044b11')" style="width: 100%">
            <CompatOption
              v-for="opt in actionOptions"
              :key="opt.actionCode"
              :label="`${actionDisplayName(opt.actionCode)} — ${opt.applicableCondition}`"
              :value="opt.actionCode"
            />
          </CompatSelect>
        </CompatFormItem>
        <CompatFormItem :label="requiresComment ? t('quality.disposition_list.label_75ce260bd145') : t('quality.disposition_list.label_daede9881787')" :required="requiresComment">
          <CompatInput
            v-model="comment"
            type="textarea"
            :rows="2"
            :placeholder="requiresComment ? t('quality.disposition_list.placeholder_7998ed2e1521') : t('quality.disposition_list.placeholder_4050a88a6ead')"
          />
        </CompatFormItem>
      </CompatForm>

      <template #footer>
        <UButton color="neutral" variant="outline" @click="dispositionDialogVisible = false">{{ t('quality.disposition_list.action_2cd0f3be8738') }}</UButton>
        <UButton color="primary" :loading="executing" @click="submitDisposition">{{ t('quality.disposition_list.action_1487d2fa792b') }}</UButton>
      </template>
    </CompatDialog>

    <!-- 审批对话框 -->
    <CompatDialog v-model="approveDialogVisible" :title="t('quality.disposition_list.title_197fefe06150')" width="480px" destroy-on-close>
      <div v-if="approveRow" class="disposition-context">
        <div class="context-row">
          <strong>{{ approveRow.batchNumber || batchLabel(approveRow.productionBatchId) }}</strong>
        </div>
        <div class="context-row">
          <CompatTag :type="actionTagType(approveRow.decisionMade)" size="small">
            {{ actionDisplayName(approveRow.decisionMade) }}
          </CompatTag>
          <span v-if="approveRow.approvalLevel">{{ t('quality.disposition_list.text_ed7d04e92ea8') }}{{ approvalLevelText(approveRow.approvalLevel) }}</span>
        </div>
        <div v-if="approveRow.reason" class="context-notes">{{ t('quality.disposition_list.text_b9fbb8ede4cb') }}{{ approveRow.reason }}</div>
        <div v-if="approveRow.executorName || approveRow.executorId != null" class="context-notes">{{ t('quality.disposition_list.text_3cfbf640a0c4') }}{{ approveRow.executorName || `编号 #${approveRow.executorId}` }}</div>
      </div>

      <CompatForm label-width="90px" class="disposition-form">
        <CompatFormItem :label="t('quality.disposition_list.label_81c7e92fd982')" required>
          <CompatRadioGroup v-model="approveForm.approved">
            <CompatRadioButton :label="true">{{ t('quality.disposition_list.text_8cbe697b1573') }}</CompatRadioButton>
            <CompatRadioButton :label="false">{{ t('quality.disposition_list.text_136de7a8c46f') }}</CompatRadioButton>
          </CompatRadioGroup>
        </CompatFormItem>
        <CompatFormItem :label="approveForm.approved ? t('quality.disposition_list.label_97d012369eab') : t('quality.disposition_list.label_570043ae3396')" :required="!approveForm.approved">
          <CompatInput
            v-model="approveForm.comment"
            type="textarea"
            :rows="2"
            :placeholder="approveForm.approved ? t('quality.disposition_list.placeholder_8673777b1233') : t('quality.disposition_list.placeholder_32b9ae81d625')"
          />
        </CompatFormItem>
      </CompatForm>
      <SelfApprovalReasonField v-if="isSelfApprove" v-model="selfApprovalReason" action-label="审批" />

      <template #footer>
        <UButton color="neutral" variant="outline" @click="approveDialogVisible = false">{{ t('quality.disposition_list.action_2cd0f3be8738') }}</UButton>
        <CompatButton
          :type="approveForm.approved ? 'primary' : 'danger'"
          :loading="approving"
          @click="submitApprove"
        >{{ approveForm.approved ? t('quality.disposition_list.text_38034be43042') : t('quality.disposition_list.text_de45b8ac34f3') }}</CompatButton>
      </template>
    </CompatDialog>
  </div>
</template>

<style lang="scss" scoped>
.page-wrapper {
  height: 100%;
  width: 100%;
  display: flex;
  flex-direction: column;
}

.page-card {
  flex: 1;
  display: flex;
  flex-direction: column;

  :deep(.el-card__header) {
    padding: 16px 20px;
    border-bottom: 1px solid var(--border-color-lighter, #ebeef5);
  }

  :deep(.el-card__body) {
    flex: 1;
    display: flex;
    flex-direction: column;
    padding: 20px;
  }
}

.card-header {
  display: flex;
  justify-content: space-between;
  align-items: center;

  .page-title {
    font-size: 16px;
    font-weight: 600;
    color: var(--text-color-primary, #303133);
  }
}

.scope-alert {
  margin-bottom: 12px;
}

.tab-badge {
  margin-left: 6px;
  :deep(.el-badge__content) {
    transform: translateY(-2px);
  }
}

.filter-bar {
  display: flex;
  gap: 8px;
  margin-bottom: 16px;
  flex-wrap: wrap;
}

.disposition-context {
  line-height: 1.8;
  margin-bottom: 12px;

  .context-row {
    display: flex;
    gap: 12px;
    align-items: center;
    flex-wrap: wrap;
    color: var(--text-color-secondary, #606266);
  }

  .context-notes {
    color: var(--text-color-secondary, #909399);
    font-size: 13px;
  }
}

.eval-row {
  display: flex;
  align-items: center;
  gap: 8px;
  margin-bottom: 6px;
}

.eval-confidence {
  font-size: 12px;
  color: var(--text-color-secondary, #909399);
}

.eval-reason {
  font-size: 13px;
  color: var(--text-color-secondary, #606266);
  margin-bottom: 8px;
}

.eval-approval-hint {
  display: flex;
  align-items: center;
  gap: 6px;
  color: #e6a23c;
  font-size: 13px;
  margin-bottom: 8px;
}

.eval-alternatives {
  font-size: 13px;
  color: var(--text-color-secondary, #909399);
  margin-bottom: 8px;

  .alt-tag {
    margin-left: 6px;
    cursor: pointer;
  }
}

.eval-empty {
  color: var(--text-color-secondary, #909399);
  font-size: 13px;
}

.disposition-form {
  margin-top: 12px;
}
</style>
