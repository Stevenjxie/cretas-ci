<script setup lang="ts">
import { CompatAlert, CompatButton, CompatDatePicker, CompatDescriptions, CompatDescriptionsItem, CompatDialog, CompatForm, CompatFormItem, CompatInput, CompatInputNumber, CompatOption, CompatPagination, CompatRadioButton, CompatRadioGroup, CompatSelect, CompatTable, CompatTableColumn, CompatTag } from '@/components/compat';
import { ElMessage, ElMessageBox } from 'element-plus';

import ListEmptyExplain from '@/components/common/ListEmptyExplain.vue';
import { ref, computed, onMounted, watch } from 'vue';
import { useRoute, useRouter } from 'vue-router';
import { useAuthStore } from '@/store/modules/auth';
import { usePermissionStore } from '@/store/modules/permission';
import { get, post, put } from '@/api/request';

import { Plus, Search, Refresh, Check, Close } from '@element-plus/icons-vue';
import { formatAmount, formatDateTimeCell } from '@/utils/tableFormatters';
import type { TableRow } from '@/types/api';
import { getBusinessFileUrl, getUploadUrl, isOssStorageReference, putFileWithProgress } from '@/api/attachment';
import PrivateFilePreview from '@/components/attachment/PrivateFilePreview.vue';
import { getFactoryRecall, type FactoryRecallDetail } from '@/api/factoryRecall';
import {
  getApplicantName,
  getBatchDisplayName,
  getBatchNumber,
  getQuantityDisplay
} from './disposalReadback';
import { disposalAvailableQuantity, isEligibleFinishedGoods } from './eligibleFinishedGoods';
import DisposalVoucherLinks from './DisposalVoucherLinks.vue';
import DisposalResubmit from './DisposalResubmit.vue';
import { useT } from '@/i18n-pilot/useT';

const { t } = useT();
const authStore = useAuthStore();
const permissionStore = usePermissionStore();
const route = useRoute();
const router = useRouter();
const factoryId = computed(() => authStore.factoryId);
const canWrite = computed(() => permissionStore.canWrite('quality'));
// 审批闸在后端是「财务经理或工厂管理员」(DisposalRecordService#assertApprovalRole), 按钮跟它走:
// 质检角色看不到一个点了必 403 的按钮, 财务经理从「财务管理 → 报废审批」进来看得到。
const canApprove = computed(() => permissionStore.canWrite('finance'));

const loading = ref(false);
const tableData = ref<TableRow[]>([]);
const pagination = ref({ page: 1, size: 10, total: 0 });
const searchForm = ref({
  keyword: '',
  status: ''
});

// 新建废弃对话框
const dialogVisible = ref(false);
const dialogLoading = ref(false);
// R12: targetType 区分报损对象 —— 'MATERIAL'(原料批次, 扣 MaterialBatch) / 'FINISHED'(成品批次, 扣 FinishedGoodsBatch)。
const disposalForm = ref({
  targetType: 'MATERIAL' as 'MATERIAL' | 'FINISHED',
  batchId: '',
  // 处置方式 = 后端 disposalType, 批准只认 SCRAP/DESTROY; 过期/损坏/质量问题是原因类别, 写进原因。
  disposalType: 'SCRAP',
  reasonCategory: '',
  quantity: 0,
  reason: '',
  // 客户自有货 (代加工) 必填: 退还客户 = 签收人/日期/签收单, 报废销毁 = 同意人/日期/同意凭证。
  customerConfirmedBy: '',
  customerConfirmedAt: '',
  customerConfirmationEvidence: '',
  evidenceImages: '',  // Gap-3: 证据照片 URL (逗号分隔), 独立列 evidence_images (V20261024_15)
  notes: ''
});
const actionLoading = ref(false);
const batches = ref<TableRow[]>([]);           // 原料批次 (MaterialBatch)
const fgBatches = ref<TableRow[]>([]);          // R12: 成品批次 (FinishedGoodsBatch)
const fgLoading = ref(false);
const contextLoading = ref(false);
const contextError = ref('');
const validatedRecall = ref<FactoryRecallDetail | null>(null);
const contextRequestSequence = ref(0);
const evidenceInput = ref<HTMLInputElement | null>(null);
const confirmationInput = ref<HTMLInputElement | null>(null);
const evidenceUploading = ref(false);
const evidenceProgress = ref(0);

function routeQueryText(name: string): string {
  const value = route.query[name];
  return typeof value === 'string' ? value.trim() : '';
}

const scopedFinishedGoodsBatchId = computed(() => routeQueryText('finishedGoodsBatchId'));
const scopedDisposalId = computed(() => routeQueryText('disposalId'));
const scopedRecallId = computed(() => routeQueryText('recallId'));
const scopedBatchId = computed(() => routeQueryText('batchId'));
const createDisabled = computed(() => Boolean(
  scopedFinishedGoodsBatchId.value
  && (fgLoading.value || !fgBatches.value.some((batch) => String(batch.id) === scopedFinishedGoodsBatchId.value && isEligibleFinishedGoods(batch))),
));

// R12: 当前报损对象对应的批次下拉数据源。
const currentBatches = computed<TableRow[]>(() =>
  disposalForm.value.targetType === 'FINISHED' ? fgBatches.value : batches.value
);

// F-FP-2 防呆 + R12: 选中批次的可用量上限。
// 原料: MaterialBatch.currentQuantity/remainingQuantity/receiptQuantity。
// 成品: FinishedGoodsBatch.availableQuantity (= produced - shipped - reserved)。
const selectedBatchMax = computed<number | null>(() => {
  const b = currentBatches.value.find((x) => x.id === disposalForm.value.batchId);
  if (!b) return null;
  const avail = disposalForm.value.targetType === 'FINISHED'
    ? disposalAvailableQuantity(b)
    : ((b.currentQuantity ?? b.remainingQuantity ?? b.receiptQuantity) as number | undefined);
  return typeof avail === 'number' ? avail : null;
});

// 客户自有成品 (代加工, 只在退回/不良/过期/冻结时出现在可选列表里): 处置方式换成
// 退还客户 / 经客户同意报废, 并要求客户确认 (Steve 2026-10-28)。
const selectedCustomerOwned = computed(() => disposalForm.value.targetType === 'FINISHED'
  && currentBatches.value.some((x) => x.id === disposalForm.value.batchId && x.customerOwned === true));
const returningToCustomer = computed(() => disposalForm.value.disposalType === 'RETURN_TO_CUSTOMER');
watch(selectedCustomerOwned, (owned) => {
  if (!owned && returningToCustomer.value) disposalForm.value.disposalType = 'SCRAP';
});

// R12: 切换报损对象时清空已选批次, 避免跨数据源残留无效 batchId。
function handleTargetTypeChange() {
  disposalForm.value.batchId = '';
  disposalForm.value.quantity = 0;
  if (disposalForm.value.targetType === 'FINISHED') loadFgBatches();
}

onMounted(() => {
  // 原料批次只有新建申请用得到; 财务经理没有仓储权限, 不发这个注定 403 的请求
  if (canWrite.value) void loadBatches();
});

async function validateRecallContext(expectedRequest: number, expectedRecallId: string, expectedBatchId: string) {
  if (!expectedRecallId || !factoryId.value) {
    validatedRecall.value = null;
    return;
  }
  try {
    const recall = await getFactoryRecall(factoryId.value, expectedRecallId);
    if (expectedRequest !== contextRequestSequence.value || expectedRecallId !== scopedRecallId.value) return;
    if (String(recall.id) !== expectedRecallId || (expectedBatchId && String(recall.batchId) !== expectedBatchId)) {
      contextError.value = '召回上下文与当前批次不一致，已停止操作';
      validatedRecall.value = null;
      return;
    }
    validatedRecall.value = recall;
  } catch (error) {
    if (expectedRequest === contextRequestSequence.value && expectedRecallId === scopedRecallId.value) {
      contextError.value = error instanceof Error ? error.message : '召回上下文读取失败';
      validatedRecall.value = null;
    }
  }
}

async function applyRouteContext() {
  const expectedRequest = ++contextRequestSequence.value;
  const expectedFg = scopedFinishedGoodsBatchId.value;
  const expectedRecall = scopedRecallId.value;
  const expectedBatch = scopedBatchId.value;
  contextLoading.value = true;
  contextError.value = '';
  validatedRecall.value = null;
  disposalForm.value.targetType = expectedFg ? 'FINISHED' : 'MATERIAL';
  disposalForm.value.batchId = expectedFg;
  const tasks: Promise<void>[] = [
    loadData(expectedRequest, expectedFg),
    validateRecallContext(expectedRequest, expectedRecall, expectedBatch),
  ];
  if (expectedFg) tasks.push(loadFgBatches(expectedRequest, expectedFg));
  await Promise.all(tasks);
  if (expectedRequest === contextRequestSequence.value) contextLoading.value = false;
}

watch(
  () => [factoryId.value, route.query.finishedGoodsBatchId, route.query.disposalId, route.query.recallId, route.query.batchId],
  () => { void applyRouteContext(); },
  { immediate: true },
);

async function loadData(expectedRequest = contextRequestSequence.value, expectedFg = scopedFinishedGoodsBatchId.value) {
  if (!factoryId.value) return;

  loading.value = true;
  try {
    const response = await get(`/${factoryId.value}/disposal-records`, {
      params: {
        // 后端 @RequestParam page 是 0-based; el-pagination 的 pagination.page 是 1-based → 转换 (修: 之前直传致首屏请求第2页, 列表空)
        page: Math.max(0, pagination.value.page - 1),
        size: pagination.value.size,
        status: searchForm.value.status || undefined,
        keyword: searchForm.value.keyword.trim() || undefined,
        finishedGoodsBatchId: expectedFg || undefined,
      }
    });
    if (expectedRequest !== contextRequestSequence.value || expectedFg !== scopedFinishedGoodsBatchId.value) return;
    if (response.success && response.data !== undefined) {
      // 后端 getDisposalRecords 返回扁平 data=[数组] + 同级 totalElements (非 Spring Page 信封), 兼容两种形态
      tableData.value = Array.isArray(response.data) ? response.data : (response.data.content || []);
      pagination.value.total = (response as any).totalElements ?? response.data?.totalElements ?? tableData.value.length;
      await openScopedDisposal(expectedRequest, expectedFg);
    } else if (response.success === false) {
      if (expectedRequest === contextRequestSequence.value && expectedFg === scopedFinishedGoodsBatchId.value) {
        contextError.value = response.message || '加载报损记录失败';
      }
      ElMessage.error(response.message || t('quality.disposals_list.message_d1abfa54a4ac'));
    }
  } catch (error: any) {
    // Interceptor already shows specific sticky toast for ApiError.
    console.error('加载失败:', error);
    if (expectedRequest === contextRequestSequence.value && expectedFg === scopedFinishedGoodsBatchId.value) {
      contextError.value = error instanceof Error ? error.message : '加载报损记录失败';
    }
  } finally {
    if (expectedRequest === contextRequestSequence.value && expectedFg === scopedFinishedGoodsBatchId.value) {
      loading.value = false;
    }
  }
}

async function openScopedDisposal(expectedRequest: number, expectedFg: string) {
  const recordId = scopedDisposalId.value;
  if (!recordId || !factoryId.value) return;
  const listed = tableData.value.find((row) => String(row.id ?? row.recordId ?? '') === recordId);
  if (listed) {
    if (expectedFg && String(listed.finishedGoodsBatchId ?? '') !== expectedFg) {
      contextError.value = '报损记录与当前成品批次不一致，已停止打开';
      return;
    }
    if (expectedRequest === contextRequestSequence.value && recordId === scopedDisposalId.value) handleView(listed);
    return;
  }
  try {
    const response = await get(`/${factoryId.value}/disposal-records/${encodeURIComponent(recordId)}`);
    if (expectedRequest !== contextRequestSequence.value || recordId !== scopedDisposalId.value) return;
    if (!response.success || !response.data || String(response.data.id ?? response.data.recordId ?? '') !== recordId) {
      contextError.value = response.message || '报损记录读取失败';
      return;
    }
    const record = response.data as TableRow;
    if (expectedFg && String(record.finishedGoodsBatchId ?? '') !== expectedFg) {
      contextError.value = '报损记录与当前成品批次不一致，已停止打开';
      return;
    }
    handleView(record);
  } catch (error) {
    if (expectedRequest === contextRequestSequence.value && recordId === scopedDisposalId.value) {
      contextError.value = error instanceof Error ? error.message : '报损记录读取失败';
    }
  }
}

async function loadBatches() {
  if (!factoryId.value) return;
  try {
    const response = await get(`/${factoryId.value}/disposal-records/eligible-material-batches`, {
      params: { size: 100 }
    });
    if (response.success && response.data) {
      batches.value = response.data.content || response.data || [];
    }
  } catch (error: any) {
    console.error('加载批次列表失败:', error);
    if (!error?.actionHint) ElMessage.error(t('quality.disposals_list.message_ec1c17253520'));
  }
}

// 加载可报损成品余量；接口排除已发货、预留占用和已撤回的部分。
async function loadFgBatches(expectedRequest = contextRequestSequence.value, expectedFg = scopedFinishedGoodsBatchId.value) {
  // 成品候选属于质检新建申请；财务审批页即使带有旧的批次上下文，也不能读取这个受限接口。
  if (!factoryId.value || !canWrite.value) return;
  fgLoading.value = true;
  fgBatches.value = [];
  try {
    const response = await get(`/${factoryId.value}/disposal-records/eligible-finished-goods`);
    if (expectedRequest !== contextRequestSequence.value || expectedFg !== scopedFinishedGoodsBatchId.value) return;
    if (response.success && Array.isArray(response.data)) {
      fgBatches.value = response.data.filter(isEligibleFinishedGoods);
      if (expectedFg && !fgBatches.value.some((batch) => String(batch.id) === expectedFg)) {
        contextError.value = '该成品批次已无可报损余量，不能新建报损申请';
      }
    } else {
      if (expectedRequest === contextRequestSequence.value && expectedFg === scopedFinishedGoodsBatchId.value) {
        contextError.value = response.message || '加载成品批次列表失败';
      }
      ElMessage.error(response.message || t('quality.disposals_list.message_71e8882c5a41'));
    }
  } catch (error: any) {
    console.error('加载成品批次列表失败:', error);
    if (expectedRequest === contextRequestSequence.value && expectedFg === scopedFinishedGoodsBatchId.value) {
      contextError.value = error instanceof Error ? error.message : '加载成品批次列表失败';
    }
    if (!error?.actionHint) ElMessage.error(t('quality.disposals_list.message_71e8882c5a41'));
  } finally {
    if (expectedRequest === contextRequestSequence.value && expectedFg === scopedFinishedGoodsBatchId.value) {
      fgLoading.value = false;
    }
  }
}

function handleSearch() {
  pagination.value.page = 1;
  loadData();
}

function handleRefresh() {
  searchForm.value = { keyword: '', status: '' };
  pagination.value.page = 1;
  loadData();
}

function handlePageChange(page: number) {
  pagination.value.page = page;
  loadData();
}

function handleSizeChange(size: number) {
  pagination.value.size = size;
  pagination.value.page = 1;
  loadData();
}

function handleCreate() {
  if (createDisabled.value) {
    ElMessage.warning(contextError.value || t('quality.disposals_list.message_031731eeb983'));
    return;
  }
  disposalForm.value = {
    targetType: scopedFinishedGoodsBatchId.value ? 'FINISHED' : 'MATERIAL',
    batchId: scopedFinishedGoodsBatchId.value,
    disposalType: 'SCRAP',
    reasonCategory: '',
    quantity: 0,
    reason: '',
    customerConfirmedBy: '',
    customerConfirmedAt: '',
    customerConfirmationEvidence: '',
    evidenceImages: '',
    notes: ''
  };
  if (disposalForm.value.targetType === 'FINISHED') void loadFgBatches();
  dialogVisible.value = true;
}

async function submitDisposal() {
  // 防呆: 字段级提示, 明确告诉用户缺哪个 (不再笼统 "请填写完整信息")
  if (!disposalForm.value.batchId) {
    ElMessage.warning(t('quality.disposals_list.message_a426f8e3ed07'));
    return;
  }
  if (disposalForm.value.targetType === 'FINISHED'
      && (selectedBatchMax.value == null || selectedBatchMax.value <= 0)) {
    ElMessage.warning(t('quality.disposals_list.message_25f2ad4405b7'));
    return;
  }
  if (!disposalForm.value.disposalType) {
    ElMessage.warning(t('quality.disposals_list.message_f303a8611851'));
    return;
  }
  if (!disposalForm.value.reasonCategory) {
    ElMessage.warning(t('quality.disposals_list.message_3f1b99bdf64d'));
    return;
  }
  if (!disposalForm.value.quantity) {
    ElMessage.warning(t('quality.disposals_list.message_4a723b8f552c'));
    return;
  }
  if (!disposalForm.value.reason) {
    ElMessage.warning(t('quality.disposals_list.message_8b3f1a6e427b'));
    return;
  }
  // F-FP-1 防呆: 报废必须留证据 (转录硬约束). 至少 1 个证据 URL。
  if (!disposalForm.value.evidenceImages.trim()) {
    ElMessage.warning(t('quality.disposals_list.message_05657f081527'));
    return;
  }
  if (selectedCustomerOwned.value) {
    const who = returningToCustomer.value ? '客户签收人' : '客户同意人';
    if (!disposalForm.value.customerConfirmedBy.trim()) {
      ElMessage.warning(`客户自有货请填写${who}`);
      return;
    }
    if (!disposalForm.value.customerConfirmedAt) {
      ElMessage.warning(`客户自有货请选择${returningToCustomer.value ? '签收' : '同意'}日期`);
      return;
    }
    if (!disposalForm.value.customerConfirmationEvidence.trim()) {
      ElMessage.warning(returningToCustomer.value ? t('quality.disposals_list.message_c22d55aa4a51') : t('quality.disposals_list.message_378e307717dd'));
      return;
    }
  }
  // F-FP-2 防呆: 报废数量不得超过批次可用量。
  if (selectedBatchMax.value != null && disposalForm.value.quantity > selectedBatchMax.value) {
    ElMessage.warning(`报废数量不能超过批次可用量 ${selectedBatchMax.value}`);
    return;
  }

  // Issue #811 fix — rename FE form fields to match backend wire contract
  // (CreateDisposalRecordRequest DTO). FE form uses {batchId, quantity, reason}
  // but backend expects {materialBatchId, disposalQuantity, disposalReason}.
  // evidenceImages goes to dedicated evidence_images column (V20261024_15).
  // R12: targetType 决定批次字段 —— 成品报损传 finishedGoodsBatchId (扣 FinishedGoodsBatch),
  // 原料报损传 materialBatchId (扣 MaterialBatch)。
  const payload: Record<string, unknown> = {
    disposalType: disposalForm.value.disposalType,
    disposalQuantity: disposalForm.value.quantity,
    disposalReason: `【${disposalForm.value.reasonCategory}】${disposalForm.value.reason}`,
    evidenceImages: disposalForm.value.evidenceImages.trim() || undefined,
    notes: disposalForm.value.notes.trim() || undefined
  };
  if (selectedCustomerOwned.value) {
    payload.customerConfirmedBy = disposalForm.value.customerConfirmedBy.trim();
    payload.customerConfirmedAt = disposalForm.value.customerConfirmedAt;
    payload.customerConfirmationEvidence = disposalForm.value.customerConfirmationEvidence.trim();
  }
  if (disposalForm.value.targetType === 'FINISHED') {
    payload.finishedGoodsBatchId = disposalForm.value.batchId;
  } else {
    payload.materialBatchId = disposalForm.value.batchId;
  }

  dialogLoading.value = true;
  try {
    const response = await post(`/${factoryId.value}/disposal-records`, payload);
    if (response.success) {
      ElMessage.success(t('quality.disposals_list.message_2799445efd2a'));
      dialogVisible.value = false;
      loadData();
    } else {
      ElMessage.error(response.message || t('quality.disposals_list.message_7e6a71efbf63'));
    }
  } catch (error: any) {
    // Interceptor shows specific toast; dedupe fallback
    console.error('[失败]', error);
  } finally {
    dialogLoading.value = false;
  }
}

async function handleApprove(row: TableRow) {
  if (actionLoading.value || !factoryId.value) return;
  const sourceFactory = factoryId.value;
  const sourceUser = authStore.user?.id;
  const expectedRequest = contextRequestSequence.value;
  const expectedFg = scopedFinishedGoodsBatchId.value;
  const isCurrent = () => expectedRequest === contextRequestSequence.value
    && expectedFg === scopedFinishedGoodsBatchId.value
    && sourceFactory === factoryId.value && sourceUser === authStore.user?.id;
  // 防呆 Rule 2: confirm 带品名/批次/数量/损失 context, 不再笼统 "确定批准?"
  const ctx = approvalContextHtml(row);
  try {
    const action = row.disposalType === 'RETURN_TO_CUSTOMER' ? '批准退还客户' : '批准报废';
    await ElMessageBox.confirm(ctx, `审批确认 — ${action}`, {
      type: 'warning',
      dangerouslyUseHTMLString: true,
      confirmButtonText: t('quality.disposals_list.confirmbuttontext_38034be43042'),
      cancelButtonText: t('quality.disposals_list.cancelbuttontext_2cd0f3be8738')
    });
  } catch { return; }
  if (!isCurrent()) return;
  actionLoading.value = true;
  try {
    // F-BUG-1/F-BUG-4: 审批人从后端 token 取, 前端无需传 approverId/approverName。
    const response = await put(`/${sourceFactory}/disposal-records/${row.id}/approve`, {});
    if (response.success) {
      if (!isCurrent()) return;
      ElMessage.success(t('quality.disposals_list.message_b42cb548c1d4'));
      await loadData(expectedRequest, expectedFg);
      if (expectedFg && expectedRequest === contextRequestSequence.value && expectedFg === scopedFinishedGoodsBatchId.value) {
        await loadFgBatches(expectedRequest, expectedFg);
      }
    } else {
      ElMessage.error(response.message || t('quality.disposals_list.message_0c3b4cf7aa25'));
    }
  } catch (e: any) {
    // Interceptor shows specific toast; dedupe fallback
    console.error('[操作失败]', e);
  } finally {
    actionLoading.value = false;
  }
}

// ==================== Reject (F-BUG-2 + 防呆 Rule 3) ====================
// 拒绝原因: 标准枚举 dropdown + "其他" 才填 textarea (替代纯自由文本, 便于统计)。
const rejectDialogVisible = ref(false);
const rejectRow = ref<TableRow | null>(null);
const rejectForm = ref({ reasonCode: '', detail: '' });
const REJECT_REASONS = [
  { value: '证据不足', label: t('quality.disposals_list.label_237a052b92e3') },
  { value: '数量不符', label: t('quality.disposals_list.label_27ea9159e453') },
  { value: '可返工/可销售', label: t('quality.disposals_list.label_9c66a0b88c75') },
  { value: '需复核', label: t('quality.disposals_list.label_af17e60e839f') },
  { value: '其他', label: t('quality.disposals_list.label_d2909f1647e7') }
];

function approvalContextHtml(row: TableRow): string {
  const name = getBatchDisplayName(row);
  const batchNumber = getBatchNumber(row);
  const quantity = getQuantityDisplay(row);
  const batch = batchNumber !== '-' ? `批次 ${batchNumber}` : '';
  const qty = quantity !== '-' ? `数量 ${quantity}` : '';
  const type = getTypeText(row.disposalType as string);
  const loss = row.estimatedLoss != null ? `预估损失 ¥${row.estimatedLoss}` : '';
  const parts = [batch, qty, `类型 ${type}`, loss].filter(Boolean);
  return `<div style="line-height:1.8">
    <div><b>${name}</b></div>
    <div style="color:#606266">${parts.join(' · ')}</div>
    <div style="margin-top:6px;color:#e6a23c">批准后将扣减对应库存, 不可撤销。</div>
  </div>`;
}

function handleReject(row: TableRow) {
  if (actionLoading.value) return;
  rejectRow.value = row;
  rejectForm.value = { reasonCode: '', detail: '' };
  rejectDialogVisible.value = true;
}

async function submitReject() {
  if (!rejectForm.value.reasonCode) {
    ElMessage.warning(t('quality.disposals_list.message_4cb2089d2209'));
    return;
  }
  // "其他" 必须补充说明
  if (rejectForm.value.reasonCode === '其他' && !rejectForm.value.detail.trim()) {
    ElMessage.warning(t('quality.disposals_list.message_247a5bf3a816'));
    return;
  }
  const reason = rejectForm.value.reasonCode === '其他'
    ? rejectForm.value.detail.trim()
    : (rejectForm.value.detail.trim()
        ? `${rejectForm.value.reasonCode}: ${rejectForm.value.detail.trim()}`
        : rejectForm.value.reasonCode);

  actionLoading.value = true;
  try {
    // F-BUG-2: 走独立 reject 端点 (此前误走 approve → 反而批准+扣库存)。
    const response = await put(`/${factoryId.value}/disposal-records/${rejectRow.value?.id}/reject`, {
      reason
    });
    if (response.success) {
      ElMessage.success(t('quality.disposals_list.message_f098218a3032'));
      rejectDialogVisible.value = false;
      loadData();
    } else {
      ElMessage.error(response.message || t('quality.disposals_list.message_0c3b4cf7aa25'));
    }
  } catch (e: any) {
    console.error('[操作失败]', e);
  } finally {
    actionLoading.value = false;
  }
}

function getStatusType(status: string) {
  const map: Record<string, string> = {
    PENDING: 'warning',
    APPROVED: 'success',
    REJECTED: 'danger',
    RETURNED: 'warning',
    COMPLETED: 'info'
  };
  return map[status?.toUpperCase()] || 'info';
}

function getStatusText(status: string) {
  const map: Record<string, string> = {
    PENDING: '待审批',
    APPROVED: '已批准',
    REJECTED: '已拒绝',
    RETURNED: t('quality.disposals.returned'),
    COMPLETED: '已完成'
  };
  return map[status?.toUpperCase()] || status;
}

// ==================== View ====================
const viewDialogVisible = ref(false);
const viewRecord = ref<TableRow | null>(null);
const photoPreview = ref<InstanceType<typeof PrivateFilePreview>>();

function evidenceEntries(value: unknown) {
  return typeof value === 'string' ? value.split(',').map(item => item.trim()) : [];
}

function openDisposalPhoto(id: string, source: 'CONFIRMATION' | 'EVIDENCE', index: number) {
  if (!factoryId.value) return;
  const route = `/${encodeURIComponent(factoryId.value)}/disposal-records/${encodeURIComponent(id)}/evidence/${source}/${index}/download-url`;
  void photoPreview.value?.open(t('common.attachmentlist.photo'), 'image', () => getBusinessFileUrl(route));
}

function handleView(row: TableRow) {
  viewRecord.value = row;
  viewDialogVisible.value = true;
}

function openRecallContext() {
  if (!validatedRecall.value) return;
  router.push({ path: '/quality/recalls', query: { batchId: String(validatedRecall.value.batchId) } });
}

function chooseEvidencePhoto() {
  evidenceInput.value?.click();
}

function chooseConfirmationPhoto() {
  confirmationInput.value?.click();
}

function handleEvidencePhotoChange(event: Event) {
  return uploadPhotoInto(event, 'evidenceImages');
}

function handleConfirmationPhotoChange(event: Event) {
  return uploadPhotoInto(event, 'customerConfirmationEvidence');
}

async function uploadPhotoInto(event: Event, field: 'evidenceImages' | 'customerConfirmationEvidence') {
  const input = event.target as HTMLInputElement;
  const file = input.files?.[0];
  input.value = '';
  if (!file) return;
  if (!file.type.startsWith('image/')) {
    ElMessage.error(t('quality.disposals_list.message_35fc560913c0'));
    return;
  }
  evidenceUploading.value = true;
  evidenceProgress.value = 0;
  try {
    const response = await getUploadUrl(file.name, file.type, factoryId.value, { purpose: 'DISPOSAL', fileSize: file.size });
    await putFileWithProgress(response.data.uploadUrl, file, (progress) => {
      evidenceProgress.value = progress;
    });
    const urls = disposalForm.value[field].split(',').map((url) => url.trim()).filter(Boolean);
    if (!urls.includes(response.data.fileUrl)) urls.push(response.data.fileUrl);
    disposalForm.value[field] = urls.join(',');
    ElMessage.success(t('quality.disposals_list.message_6ca224db4ec7'));
  } catch (error) {
    ElMessage.error(error instanceof Error ? error.message : t('quality.disposals_list.message_8263ae6cc3c7'));
  } finally {
    evidenceUploading.value = false;
  }
}

function getTypeText(type: string) {
  const map: Record<string, string> = {
    EXPIRED: '过期',
    DAMAGED: '损坏',
    QUALITY_ISSUE: '质量问题',
    SCRAP: '报废',
    DESTROY: '销毁',
    RETURN_TO_CUSTOMER: '退还客户',
    MATERIAL: '原料',
    OTHER: '其他'
  };
  return map[type?.toUpperCase()] || type;
}

function getRecordNumber(row: TableRow): string | number {
  return row.recordNumber ?? row.recordNo ?? row.id ?? '-';
}

function getDisposalReason(row: TableRow): string {
  return row.reason || row.disposalReason || '-';
}

</script>

<template>
  <div class="page-wrapper">
    <PrivateFilePreview ref="photoPreview" />
    <UCard class="page-card" >
      <template #header>
        <div class="card-header">
          <div class="header-left">
            <span class="page-title">{{ t('quality.disposals_list.text_7fd2c294abe3') }}</span>
            <span class="data-count">{{ t('quality.disposals_list.text_76e547a8fa54') }} {{ pagination.total }} {{ t('quality.disposals_list.text_6016bf63b0ff') }}</span>
          </div>
          <div class="header-right">
            <CompatButton v-if="canWrite" data-activity-action="disposal.create.open" type="primary" :icon="Plus" :disabled="createDisabled || contextLoading || actionLoading" @click="handleCreate">
              {{ t('quality.disposals_list.action_c73a81586d96') }}
            </CompatButton>
          </div>
        </div>
      </template>

      <CompatAlert v-if="contextError" type="error" :closable="false" show-icon class="context-alert" :title="contextError" />
      <CompatAlert v-if="validatedRecall" type="info" :closable="false" class="context-alert">
        <template #title>
          {{ t('quality.disposals_list.text_15172cf94c66') }} {{ validatedRecall.eventCode }} {{ t('quality.disposals_list.text_0c97510a69c7') }} {{ validatedRecall.batchNumber }}
          <UButton color="primary" variant="link" size="sm" @click="openRecallContext">{{ t('quality.disposals_list.action_5f10fccdfa0d') }}</UButton>
        </template>
      </CompatAlert>

      <div class="search-bar">
        <CompatInput
          v-model="searchForm.keyword"
          :placeholder="t('quality.disposals_list.placeholder_97c3d2cd2b40')"
          :prefix-icon="Search"
          clearable
          style="width: 280px"
          @keyup.enter="handleSearch"
        />
        <CompatSelect v-model="searchForm.status" :placeholder="t('quality.disposals_list.placeholder_0a379c1e7398')" clearable style="width: 150px">
          <CompatOption :label="t('quality.disposals_list.label_dcb49342a5e5')" value="PENDING" />
          <CompatOption :label="t('quality.disposals.returned')" value="RETURNED" />
          <CompatOption :label="t('quality.disposals_list.label_b42cb548c1d4')" value="APPROVED" />
          <CompatOption :label="t('quality.disposals_list.label_f098218a3032')" value="REJECTED" />
          <CompatOption :label="t('quality.disposals_list.label_f28461bb49c8')" value="COMPLETED" />
        </CompatSelect>
        <CompatButton type="primary" :icon="Search" @click="handleSearch">{{ t('quality.disposals_list.action_44ce7ae909bb') }}</CompatButton>
        <CompatButton :icon="Refresh" @click="handleRefresh">{{ t('quality.disposals_list.action_cb5d682bac3d') }}</CompatButton>
      </div>

      <CompatTable class="cs-table" :data="tableData" v-loading="loading" stripe border style="width: 100%">
        <template #empty><ListEmptyExplain empty-title="还没有废弃/报废处理单" empty-hint="不良品或过期物料需要报废时，点右上角新建处理单，审批通过后才会扣减库存。" /></template>
        <CompatTableColumn :label="t('quality.disposals_list.label_1de967ae1805')" width="160">
          <template #default="{ row }">
            {{ getRecordNumber(row) }}
          </template>
        </CompatTableColumn>
        <CompatTableColumn :label="t('quality.disposals_list.label_cb5386f1a98a')" width="180" show-overflow-tooltip>
          <template #default="{ row }">
            {{ getBatchNumber(row) }}
          </template>
        </CompatTableColumn>
        <CompatTableColumn prop="disposalType" :label="t('quality.disposals_list.label_5b7b75145971')" width="120" align="center">
          <template #default="{ row }">
            {{ getTypeText(row.disposalType) }}
          </template>
        </CompatTableColumn>
        <CompatTableColumn :label="t('quality.disposals_list.label_5e29d121dda0')" width="100" align="right">
          <template #default="{ row }">
            {{ getQuantityDisplay(row) }}
          </template>
        </CompatTableColumn>
        <CompatTableColumn :label="t('quality.disposals_list.label_3b152a39c05f')" min-width="200" show-overflow-tooltip>
          <template #default="{ row }">
            {{ getDisposalReason(row) }}
          </template>
        </CompatTableColumn>
        <CompatTableColumn :label="t('quality.disposals_list.label_0a2a5c33dd5c')" width="120">
          <template #default="{ row }">
            {{ getApplicantName(row) }}
          </template>
        </CompatTableColumn>
        <CompatTableColumn prop="status" :label="t('quality.disposals_list.label_6320b4a8722a')" width="100" align="center">
          <template #default="{ row }">
            <CompatTag :type="getStatusType(row.status)" size="small">
              {{ getStatusText(row.status) }}
            </CompatTag>
          </template>
        </CompatTableColumn>
        <CompatTableColumn prop="createdAt" :label="t('quality.disposals_list.label_e9b5d944cc4b')" width="180" :formatter="formatDateTimeCell" />
        <CompatTableColumn :label="t('quality.disposals_list.label_ed31fbb483ee')" width="180" fixed="right" align="center">
          <template #default="{ row }">
            <UButton data-activity-action="disposal.view" color="primary" variant="link" size="sm" @click="handleView(row)">{{ t('quality.disposals_list.action_db8db0530432') }}</UButton>
            <DisposalResubmit v-if="canWrite && factoryId && row.status === 'RETURNED'" :factory-id="factoryId" :disposal="row" @done="loadData()" />
            <CompatButton
              v-if="canApprove && row.status === 'PENDING'"
              data-activity-action="disposal.approve"
              type="success"
              link
              size="small"
              :icon="Check"
              :disabled="actionLoading"
              @click="handleApprove(row)"
            >{{ t('quality.disposals_list.action_8cbe697b1573') }}</CompatButton>
            <CompatButton
              v-if="canApprove && row.status === 'PENDING'"
              data-activity-action="disposal.reject.open"
              type="danger"
              link
              size="small"
              :icon="Close"
              :disabled="actionLoading"
              @click="handleReject(row)"
            >{{ t('quality.disposals_list.action_136de7a8c46f') }}</CompatButton>
          </template>
        </CompatTableColumn>
      </CompatTable>

      <div class="pagination-wrapper">
        <CompatPagination
          v-model:current-page="pagination.page"
          v-model:page-size="pagination.size"
          :page-sizes="[10, 20, 50, 100]"
          :total="pagination.total"
          layout="total, sizes, prev, pager, next, jumper"
          @current-change="handlePageChange"
          @size-change="handleSizeChange"
        />
      </div>
    </UCard>

    <!-- 查看详情 -->
    <CompatDialog v-model="viewDialogVisible" :title="t('quality.disposals_list.title_2919b4f23d37')" width="560px" destroy-on-close>
      <CompatDescriptions v-if="viewRecord" :column="1" border>
        <CompatDescriptionsItem :label="t('quality.disposals_list.label_1de967ae1805')">{{ getRecordNumber(viewRecord) }}</CompatDescriptionsItem>
        <CompatDescriptionsItem :label="t('quality.disposals_list.label_cb5386f1a98a')">{{ getBatchNumber(viewRecord) }}</CompatDescriptionsItem>
        <CompatDescriptionsItem :label="t('quality.disposals_list.label_5b7b75145971')">{{ getTypeText(viewRecord.disposalType) }}</CompatDescriptionsItem>
        <CompatDescriptionsItem :label="t('quality.disposals_list.label_5e29d121dda0')">{{ getQuantityDisplay(viewRecord) }}</CompatDescriptionsItem>
        <CompatDescriptionsItem :label="t('quality.disposals_list.label_3b152a39c05f')">{{ getDisposalReason(viewRecord) }}</CompatDescriptionsItem>
        <CompatDescriptionsItem :label="t('quality.disposals_list.label_0a2a5c33dd5c')">{{ getApplicantName(viewRecord) }}</CompatDescriptionsItem>
        <CompatDescriptionsItem :label="t('quality.disposals_list.label_6320b4a8722a')">
          <CompatTag :type="getStatusType(viewRecord.status)" size="small">{{ getStatusText(viewRecord.status) }}</CompatTag>
        </CompatDescriptionsItem>
        <CompatDescriptionsItem :label="t('quality.disposals_list.label_877243068f8a')">
          {{ formatAmount(viewRecord.actualLoss) }}
          <div v-if="viewRecord.finishedGoodsBatchId" style="font-size:12px;color:#909399">{{ t('quality.disposals_list.text_1032d70d06e5') }}</div>
        </CompatDescriptionsItem>
        <CompatDescriptionsItem :label="t('quality.disposals_list.label_13fec5c6bac2')">{{ viewRecord.approverName || viewRecord.approvedByName || '-' }}</CompatDescriptionsItem>
        <CompatDescriptionsItem :label="t('quality.disposals_list.label_85e9184c863c')">{{ formatDateTimeCell(null, null, viewRecord.approvedAt || viewRecord.approvalDate) }}</CompatDescriptionsItem>
        <CompatDescriptionsItem v-if="viewRecord.customerConfirmedBy" :label="t('quality.disposals_list.label_7d11b1e1782e')">
          {{ viewRecord.customerConfirmedBy }} · {{ viewRecord.customerConfirmedAt || '-' }}
          <div v-for="(value, index) in evidenceEntries(viewRecord.customerConfirmationEvidence)" :key="index">
            <UButton v-if="isOssStorageReference(value, factoryId)" variant="link" color="primary"
              @click="openDisposalPhoto(String(viewRecord.id), 'CONFIRMATION', index)">
              {{ t('common.attachmentlist.photo') }} {{ index + 1 }}
            </UButton>
            <span v-else>{{ value }}</span>
          </div>
        </CompatDescriptionsItem>
        <CompatDescriptionsItem :label="t('quality.disposals_list.label_60d2e9d80876')">
          <template v-if="viewRecord.evidenceImages">
            <div v-for="(value, index) in evidenceEntries(viewRecord.evidenceImages)" :key="index">
              <UButton v-if="isOssStorageReference(value, factoryId)" variant="link" color="primary"
                @click="openDisposalPhoto(String(viewRecord.id), 'EVIDENCE', index)">
                {{ t('common.attachmentlist.photo') }} {{ index + 1 }}
              </UButton>
              <span v-else>{{ value }}</span>
            </div>
          </template>
          <span v-else>-</span>
        </CompatDescriptionsItem>
        <CompatDescriptionsItem :label="t('quality.disposals_list.label_daede9881787')">
          <template v-if="viewRecord.notes">
            <div style="white-space:pre-wrap;word-break:break-all">{{ viewRecord.notes }}</div>
          </template>
          <span v-else>-</span>
        </CompatDescriptionsItem>
      </CompatDescriptions>
      <DisposalVoucherLinks v-if="viewDialogVisible && viewRecord && factoryId && permissionStore.canAccess('finance')"
        :factory-id="factoryId" :disposal-id="String(viewRecord.id ?? viewRecord.recordId ?? '')" />
    </CompatDialog>

    <!-- 新建废弃申请对话框 -->
    <CompatDialog v-model="dialogVisible" :title="t('quality.disposals_list.title_02f12be70707')" width="500px">
      <CompatForm :model="disposalForm" label-width="100px">
        <!-- R12 防呆 Rule 3: 报损对象用单选, 切换批次数据源 (原料 / 成品)。 -->
        <CompatFormItem :label="t('quality.disposals_list.label_cf6c71812edc')" required>
          <CompatRadioGroup v-model="disposalForm.targetType" @change="handleTargetTypeChange">
            <CompatRadioButton label="MATERIAL">{{ t('quality.disposals_list.text_89c47ef5e018') }}</CompatRadioButton>
            <CompatRadioButton label="FINISHED">{{ t('quality.disposals_list.text_68742d730ccd') }}</CompatRadioButton>
          </CompatRadioGroup>
        </CompatFormItem>
        <CompatFormItem :label="t('quality.disposals_list.label_620226469b1a')" required>
          <CompatSelect v-model="disposalForm.batchId" :placeholder="t('quality.disposals_list.placeholder_baf994f28d9a')" style="width: 100%"
            :loading="disposalForm.targetType === 'FINISHED' && fgLoading">
            <!-- 成品只显示可报损余量，不展示已发货量；原料批次显批次号 + 物料名。 -->
            <CompatOption
              v-for="item in currentBatches"
              :key="item.id"
              :label="disposalForm.targetType === 'FINISHED'
                ? `${item.batchNumber} - ${item.productName || '成品'} (可报损余量 ${item.availableQuantity} ${item.unit || ''})${item.customerOwned ? '【客户自有】' : ''}`
                : `${item.batchNumber} - ${item.materialName || item.materialTypeName || '物料'}`"
              :value="item.id"
            />
          </CompatSelect>
        </CompatFormItem>
        <CompatAlert v-if="selectedCustomerOwned" type="warning" :closable="false" show-icon style="margin-bottom:12px"
          :title="t('quality.disposals_list.title_2e3852e8c0fa')" />
        <CompatFormItem :label="t('quality.disposals_list.label_76f5c1395a23')" required>
          <CompatSelect v-model="disposalForm.disposalType" :placeholder="t('quality.disposals_list.placeholder_400da2d06d10')" style="width: 100%">
            <CompatOption v-if="selectedCustomerOwned" :label="t('quality.disposals_list.label_d159dc97b5a4')" value="RETURN_TO_CUSTOMER" />
            <CompatOption :label="selectedCustomerOwned ? t('quality.disposals_list.label_df51d58c4d99') : t('quality.disposals_list.label_d392529f3b02')" value="SCRAP" />
            <CompatOption :label="selectedCustomerOwned ? t('quality.disposals_list.label_12a963ca4664') : t('quality.disposals_list.label_f66cffa796e2')" value="DESTROY" />
          </CompatSelect>
        </CompatFormItem>
        <template v-if="selectedCustomerOwned">
          <CompatFormItem :label="returningToCustomer ? t('quality.disposals_list.label_ff902510d0e4') : t('quality.disposals_list.label_a78ec154d5d6')" required>
            <UInput v-model="disposalForm.customerConfirmedBy" maxlength="100" :placeholder="t('quality.disposals_list.placeholder_5758f7ea0f2c')" />
          </CompatFormItem>
          <CompatFormItem :label="returningToCustomer ? t('quality.disposals_list.label_aad03ea18741') : t('quality.disposals_list.label_0149f86bce71')" required>
            <CompatDatePicker v-model="disposalForm.customerConfirmedAt" type="date" value-format="YYYY-MM-DD"
              :placeholder="t('quality.disposals_list.placeholder_680c78ec60f4')" style="width: 100%" />
          </CompatFormItem>
          <CompatFormItem :label="returningToCustomer ? t('quality.disposals_list.label_86ec13f75322') : t('quality.disposals_list.label_7e4264c8286c')" required>
            <input ref="confirmationInput" type="file" accept="image/*" hidden @change="handleConfirmationPhotoChange" />
            <UButton color="primary" variant="outline" :loading="evidenceUploading" @click="chooseConfirmationPhoto">{{ t('quality.disposals_list.action_55c5a731513d') }}</UButton>
            <CompatInput v-model="disposalForm.customerConfirmationEvidence" type="textarea" :rows="2"
              :placeholder="t('quality.disposals_list.placeholder_dc9803e4defd')" />
          </CompatFormItem>
        </template>
        <CompatFormItem :label="t('quality.disposals_list.label_8bbb1016545c')" required>
          <CompatSelect v-model="disposalForm.reasonCategory" :placeholder="t('quality.disposals_list.placeholder_bc42c5a11506')" style="width: 100%">
            <CompatOption :label="t('quality.disposals_list.label_97399bd88226')" value="过期" />
            <CompatOption :label="t('quality.disposals_list.label_5a10fb749aed')" value="损坏" />
            <CompatOption :label="t('quality.disposals_list.label_0f22786cfc73')" value="质量问题" />
            <CompatOption :label="t('quality.disposals_list.label_d2909f1647e7')" value="其他" />
          </CompatSelect>
        </CompatFormItem>
        <CompatFormItem :label="t('quality.disposals_list.label_5e29d121dda0')" required>
          <CompatInputNumber
            v-model="disposalForm.quantity"
            :min="disposalForm.targetType === 'FINISHED' ? 0.01 : 0.000001"
            :max="selectedBatchMax ?? undefined"
            :step="disposalForm.targetType === 'FINISHED' ? 0.01 : 0.000001"
            :precision="disposalForm.targetType === 'FINISHED' ? 2 : 6"
            style="width: 100%"
          />
          <div v-if="selectedBatchMax != null" style="font-size:12px;color:#909399;margin-top:4px">
            {{ t('quality.disposals_list.text_31bf7f9319ef') }} {{ selectedBatchMax }}{{ t('quality.disposals_list.text_47d767558378') }}
          </div>
        </CompatFormItem>
        <CompatFormItem :label="t('quality.disposals_list.label_3b152a39c05f')" required>
          <CompatInput v-model="disposalForm.reason" type="textarea" :rows="2" :placeholder="t('quality.disposals_list.placeholder_8b3f1a6e427b')" />
        </CompatFormItem>
        <CompatFormItem :label="t('quality.disposals_list.label_dc82a76cda0f')" required>
          <input ref="evidenceInput" type="file" accept="image/*" hidden @change="handleEvidencePhotoChange" />
          <UButton color="primary" variant="outline" :loading="evidenceUploading" @click="chooseEvidencePhoto">{{ t('quality.disposals_list.action_5cb9c06330b2') }}</UButton>
          <span v-if="evidenceUploading" style="font-size:12px;color:#909399;margin-left:8px">{{ t('quality.disposals_list.text_403b055e56f5') }} {{ evidenceProgress }}%</span>
          <CompatInput
            v-model="disposalForm.evidenceImages"
            type="textarea"
            :rows="3"
            :placeholder="t('quality.disposals_list.placeholder_ec73711c372b')"
          />
          <div style="font-size:12px;color:#e6a23c;margin-top:4px">{{ t('quality.disposals_list.text_31147f3fea1f') }}</div>
        </CompatFormItem>
        <CompatFormItem :label="t('quality.disposals_list.label_daede9881787')">
          <CompatInput v-model="disposalForm.notes" type="textarea" :rows="2" />
        </CompatFormItem>
      </CompatForm>
      <template #footer>
        <UButton color="neutral" variant="outline" @click="dialogVisible = false">{{ t('quality.disposals_list.action_2cd0f3be8738') }}</UButton>
        <UButton data-activity-action="disposal.create.submit" color="primary" :loading="dialogLoading" @click="submitDisposal">{{ t('quality.disposals_list.action_9cc5e4d81ec2') }}</UButton>
      </template>
    </CompatDialog>

    <!-- 拒绝报废对话框 (F-BUG-2 + 防呆 Rule 3: 标准原因 dropdown) -->
    <CompatDialog v-model="rejectDialogVisible" :title="t('quality.disposals_list.title_ccfe87cc3bc0')" width="480px" destroy-on-close>
      <CompatForm label-width="90px">
        <CompatFormItem :label="t('quality.disposals_list.label_83881cd20b30')">
          <span>{{ rejectRow ? getBatchDisplayName(rejectRow) : '-' }}
            <span v-if="rejectRow && getBatchNumber(rejectRow) !== '-'" style="color:#909399">
              ({{ getBatchNumber(rejectRow) }})
            </span>
          </span>
        </CompatFormItem>
        <CompatFormItem :label="t('quality.disposals_list.label_570043ae3396')" required>
          <CompatSelect v-model="rejectForm.reasonCode" :placeholder="t('quality.disposals_list.placeholder_d0ae51bb01d3')" style="width: 100%">
            <CompatOption v-for="r in REJECT_REASONS" :key="r.value" :label="r.label" :value="r.value" />
          </CompatSelect>
        </CompatFormItem>
        <CompatFormItem :label="rejectForm.reasonCode === '其他' ? t('quality.disposals_list.label_4262c45dc797') : t('quality.disposals_list.label_6f3ebd2d3e87')">
          <CompatInput
            v-model="rejectForm.detail"
            type="textarea"
            :rows="2"
            :placeholder="rejectForm.reasonCode === '其他' ? t('quality.disposals_list.placeholder_f8bf6e0bd526') : t('quality.disposals_list.placeholder_5dffa84fdafd')"
          />
        </CompatFormItem>
      </CompatForm>
      <template #footer>
        <UButton color="neutral" variant="outline" @click="rejectDialogVisible = false">{{ t('quality.disposals_list.action_2cd0f3be8738') }}</UButton>
        <UButton data-activity-action="disposal.reject.confirm" color="error" :loading="actionLoading" @click="submitReject">{{ t('quality.disposals_list.action_de45b8ac34f3') }}</UButton>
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

  .header-left {
    display: flex;
    align-items: baseline;
    gap: 12px;

    .page-title {
      font-size: 16px;
      font-weight: 600;
      color: var(--text-color-primary, #303133);
    }

    .data-count {
      font-size: 13px;
      color: var(--text-color-secondary, #909399);
    }
  }
}

.search-bar {
  display: flex;
  gap: 12px;
  margin-bottom: 16px;
  flex-wrap: wrap;
}

.context-alert {
  margin-bottom: 12px;
}

.el-table {
  flex: 1;
}

.pagination-wrapper {
  display: flex;
  justify-content: flex-end;
  padding-top: 16px;
  border-top: 1px solid var(--border-color-lighter, #ebeef5);
  margin-top: 16px;
}
</style>
