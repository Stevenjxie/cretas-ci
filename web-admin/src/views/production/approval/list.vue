<script setup lang="ts">
import { ListColumnSelector, useBusinessTableColumns } from '@/components/list';
import { CompatTable, CompatTableColumn } from '@/components/compat';
import { CompatAlert, CompatButton, CompatDescriptions, CompatDescriptionsItem, CompatDialog, CompatEmpty, CompatForm, CompatFormItem, CompatInput, CompatInputNumber, CompatOption, CompatPagination, CompatSelect, CompatTag, CompatTooltip } from '@/components/compat';
import { useCompatMessages } from '@/components/compat/messages';
const { ElMessage, ElMessageBox } = useCompatMessages();

import { ref, computed, onMounted, onUnmounted, onActivated, onDeactivated } from 'vue';
import { displayProcessUnit } from '@/utils/processSheetUnits';
import { useAuthStore } from '@/store/modules/auth';
import { usePermissionStore } from '@/store/modules/permission';

import { Check, Close, Refresh } from '@element-plus/icons-vue';
import { handleCatchError, getErrorMessage } from '@/utils/errorToast';
import {
  getPendingApprovals, approveReport, rejectReport, batchApproveReports,
  getCorrectableReports, submitReportCorrection,
  type ApprovalItem, type CorrectableReportItem, type ProductionReportCorrectionPayload
} from '@/api/processProduction';
import OpinionInputDialog from '@/components/approval/OpinionInputDialog.vue';
import { businessMediaLink } from '@/api/attachment';
import { useT } from '@/i18n-pilot/useT';
const { t } = useT();

const authStore = useAuthStore();
const permissionStore = usePermissionStore();
const factoryId = computed(() => authStore.factoryId);
const canApproveReports = computed(() => permissionStore.canWrite('production'));
const canCorrectReports = computed(() => permissionStore.canWrite('production_report_correction'));

const loading = ref(false);
const allData = ref<ApprovalItem[]>([]);
// 缺陷修复 (2026-09-01, LIUSHANMEN 生产事故): loadData() 403 时 allData 保持初始 []，
// 页面渲染「待审批 0」+「暂无数据」—— 与"确实没有待审批"长得一模一样。
// loadError 把"加载失败"和"真的是空"分开: 非空 = 加载失败, 数量位置渲染 "—" 不渲染 0。
const loadError = ref('');
const pagination = ref({ page: 1, size: 20 });
const selectedIds = ref<number[]>([]);

const correctionLoading = ref(false);
const correctableReports = ref<CorrectableReportItem[]>([]);
// 同一形状第二处 (硬约束 8): loadCorrectableReports() 也是「catch → 列表停在旧值/空 →
// 渲染confident 的 empty-text」。独立于上面的 loadError，因为两个队列各自独立加载/失败。
const correctionLoadError = ref('');
const correctionDialogVisible = ref(false);
const correctionTarget = ref<CorrectableReportItem | null>(null);
const correctionSubmitting = ref(false);
const correctionForm = ref<ProductionReportCorrectionPayload>({
  outputQuantity: null,
  goodQuantity: null,
  defectQuantity: null,
  totalWorkers: null,
  totalWorkMinutes: null,
  notes: '',
  reason: '',
});

async function loadCorrectableReports() {
  if (!factoryId.value || !canCorrectReports.value) {
    correctableReports.value = [];
    correctionLoadError.value = '';
    return;
  }
  correctionLoading.value = true;
  try {
    const response = await getCorrectableReports(factoryId.value, { page: 1, size: 100 });
    if (response.success) {
      correctableReports.value = response.data?.content || [];
      correctionLoadError.value = '';
    } else {
      correctionLoadError.value = response.message || t('production.approval_list.display_c6a38bdada9c');
    }
  } catch (error) {
    handleCatchError(error, t('production.approval_list.display_c6a38bdada9c'));
    correctionLoadError.value = getErrorMessage(error, t('production.approval_list.display_c6a38bdada9c'));
  } finally {
    correctionLoading.value = false;
  }
}

function openCorrection(row: CorrectableReportItem) {
  if (row.lastCorrection?.status === 'PENDING_APPROVAL') return;
  correctionTarget.value = row;
  correctionForm.value = {
    outputQuantity: row.outputQuantity ?? null,
    goodQuantity: row.goodQuantity ?? null,
    defectQuantity: row.defectQuantity ?? null,
    totalWorkers: row.totalWorkers ?? null,
    totalWorkMinutes: row.totalWorkMinutes ?? null,
    notes: row.notes || '',
    reason: '',
  };
  correctionDialogVisible.value = true;
}

async function submitCorrection() {
  if (!factoryId.value || !correctionTarget.value || correctionSubmitting.value) return;
  if (!correctionForm.value.reason.trim()) {
    ElMessage.warning(t('production.approval_list.message_7ac6b01889ff'));
    return;
  }
  correctionSubmitting.value = true;
  try {
    await submitReportCorrection(factoryId.value, correctionTarget.value.id, {
      ...correctionForm.value,
      reason: correctionForm.value.reason.trim(),
      notes: correctionForm.value.notes.trim(),
    });
    ElMessage.success(t('production.approval_list.message_b629dd43bf08'));
    correctionDialogVisible.value = false;
    await Promise.all([loadCorrectableReports(), loadData()]);
  } catch (error) {
    handleCatchError(error, t('production.approval_list.display_366df3299bba'));
  } finally {
    correctionSubmitting.value = false;
  }
}

function correctionStatusText(row: CorrectableReportItem): string {
  if (row.lastCorrection?.status === 'PENDING_APPROVAL') return t('production.approval_list.display_dcb49342a5e5');
  if (row.dataCorrected) return t('production.approval_list.display_109fb3e2d359');
  if (row.lastCorrection?.status === 'REJECTED') return t('production.approval_list.display_c306adb8fea8');
  return t('production.approval_list.display_8a54a9103704');
}

function correctionStatusType(row: CorrectableReportItem): 'warning' | 'success' | 'danger' | 'info' {
  if (row.lastCorrection?.status === 'PENDING_APPROVAL') return 'warning';
  if (row.dataCorrected) return 'success';
  if (row.lastCorrection?.status === 'REJECTED') return 'danger';
  return 'info';
}

function hasPendingCorrection(row: CorrectableReportItem): boolean {
  return row.lastCorrection?.status === 'PENDING_APPROVAL';
}

function correctionKindLabel(kind: string | null | undefined): string {
  if (kind === 'INPUT') return t('production.approval_list.display_21477bfd41fb');
  if (kind === 'SEGMENT') return t('production.approval_list.display_15b18a0a2ad9');
  if (kind === 'OUTPUT') return t('production.approval_list.display_05960c5dff23');
  if (!kind) return t('production.approval_list.display_4645a73246b9');
  return t('production.approval_list.display_189f68280eae', { kind });
}

function correctionKindAllowed(row: CorrectableReportItem): boolean {
  return row.correctionEligible !== false && (row.reportKind == null || row.reportKind === 'OUTPUT');
}

function trustedCorrectionUnit(row: CorrectableReportItem): string {
  return row.outputUnit?.trim() || t('production.approval_list.display_a639cdadd972');
}

// 筛选: 报工模式/报工阶段/工序 (实时按当前待审批队列里实际存在的值生成选项, 非固定枚举)
const filterReportMode = ref('');
const filterReportKind = ref('');
const filterProcessCategory = ref('');

const reportModeOptions = computed(() => {
  const set = new Set(allData.value.map(r => r.reportMode).filter((v): v is string => !!v));
  return Array.from(set).map(v => ({ value: v, label: reportModeLabel(v) }));
});
const reportKindOptions = computed(() => {
  const set = new Set(allData.value.map(r => r.reportKind).filter((v): v is string => !!v));
  return Array.from(set).map(v => ({ value: v, label: reportKindLabel(v) }));
});
const processCategoryOptions = computed(() => {
  const set = new Set(allData.value.map(r => r.processCategory).filter((v): v is string => !!v));
  return Array.from(set).sort();
});

const filteredData = computed(() => allData.value.filter(row => {
  if (filterReportMode.value && row.reportMode !== filterReportMode.value) return false;
  if (filterReportKind.value && row.reportKind !== filterReportKind.value) return false;
  if (filterProcessCategory.value && row.processCategory !== filterProcessCategory.value) return false;
  return true;
}));

const tableData = computed(() => {
  const start = (pagination.value.page - 1) * pagination.value.size;
  return filteredData.value.slice(start, start + pagination.value.size);
});

function handleFilterChange() {
  pagination.value.page = 1;
}

function handleFilterReset() {
  filterReportMode.value = '';
  filterReportKind.value = '';
  filterProcessCategory.value = '';
  pagination.value.page = 1;
}

// P2-6: Auto-refresh every 30 seconds
//
// ⚠️ 这一页在 <keep-alive :max="10"> 里 (AppLayout)。keep-alive 的语义是
// 「离开时【不卸载】, 只 deactivate」—— 所以 onUnmounted 在离开本页时【不会触发】,
// 它只在被挤出缓存(超过 10 个)或整个布局销毁时才跑。
//
// 后果: 只要访问过一次本页, 那个 30s 定时器就【一直在后台跑】, 用户早就切到
// 别的页面了, 它还在每 30 秒打一次 pending-approval。在别的页面上待 2 分钟,
// 就能看到 5 次本页的请求 —— 看起来像「一次加载重复请求五次」, 实际是
// 「一个永远不停的后台轮询」。
//
// ⇒ 用 onActivated / onDeactivated 管定时器(keep-alive 场景的正确钩子),
//   并且页面不可见时不轮询。onUnmounted 保留做兜底(被挤出缓存那条路径)。
let refreshTimer: ReturnType<typeof setInterval> | null = null;

function stopAutoRefresh() {
  if (refreshTimer) {
    clearInterval(refreshTimer);
    refreshTimer = null;
  }
}

function startAutoRefresh() {
  stopAutoRefresh(); // 幂等: 重复 activate 不叠加定时器
  refreshTimer = setInterval(() => {
    // 标签页在后台时不轮询 —— 没人在看, 打回来的数据没有用
    if (document.visibilityState !== 'visible') return;
    void loadData();
  }, 30000);
}

onMounted(() => {
  loadData();
  loadCorrectableReports();
  startAutoRefresh();
});

// keep-alive: 回到本页时重新拉一次并恢复轮询; 离开时立刻停掉
onActivated(() => {
  loadData();
  loadCorrectableReports();
  startAutoRefresh();
});
onDeactivated(stopAutoRefresh);
onUnmounted(stopAutoRefresh);

// 防重入: 上一次还没回来就不要再发一次(30s 轮询 + 手动刷新 + 审批后刷新会叠)
let inFlight = false;

async function loadData() {
  if (!factoryId.value) return;
  if (inFlight) return;
  inFlight = true;
  loading.value = true;
  try {
    // 全量拉取待审批队列 (审批后即离队, 队列体量天然有界) 供筛选下拉的"当前有的"选项 + 客户端筛选/分页用。
    const response = await getPendingApprovals(factoryId.value, {
      page: 1,
      size: 500
    });
    if (response.success && response.data) {
      allData.value = (response.data.content || []) as ApprovalItem[];
      loadError.value = '';
    } else {
      // response.success === false: 原先这个分支静默不做事, allData 停在陈旧/空值上
      // 且没有任何信号 —— 与"加载成功且真的没有待审批"无法区分.
      loadError.value = response.message || t('production.approval_list.display_26563193c534');
    }
  } catch (e) {
    // UX polish (2026-05-20): interceptor toast already covers 4xx/5xx.
    handleCatchError(e, t('production.approval_list.display_d42bc0e637e3'));
    // LIUSHANMEN 生产事故 (2026-09-01): 403 走这条路, allData 保持 []，
    // 页面此前渲染「待审批 0」+「暂无数据」—— 与"确实没有待审批"读数完全相同.
    loadError.value = getErrorMessage(e, t('production.approval_list.display_d42bc0e637e3'));
  } finally {
    loading.value = false;
    inFlight = false;
  }
}

// 报工审批"通过"防呆 (fool-proof-design.md Rule 1+2+4): 原先点击即提交, 零上下文零确认,
// 且产品/工序列曾为空白 → 对批量盲审的误点零容错(审批结果影响成本/工资下游核算, 不可逆)。
// 改为: 点击"通过"只打开确认弹框(展示完整上下文), 真正提交挪到 confirmApprove(), 并用
// approveSubmitting 防重复点击(Rule 4 幂等 UX 层 — 弹框内确认按钮 disabled+loading)。
const approveDialogVisible = ref(false);
const approveTargetRow = ref<ApprovalItem | null>(null);
const approveSubmitting = ref(false);

function handleApprove(row: ApprovalItem) {
  if (!factoryId.value) return;
  approveTargetRow.value = row;
  approveDialogVisible.value = true;
}

async function confirmApprove() {
  const row = approveTargetRow.value;
  // approveSubmitting 兜底: 弹框确认按钮已 :loading disabled, 但仍防御双击竞态.
  if (!factoryId.value || !row || approveSubmitting.value) return;
  approveSubmitting.value = true;
  try {
    await approveReport(factoryId.value, row.id);
    ElMessage.success(t('production.approval_list.message_3fa9b684903a'));
    approveDialogVisible.value = false;
    approveTargetRow.value = null;
    loadData();
  } catch (e) {
    // R26 P1 (qa-prompt v2.4 Rule 7+8 real-window finding): pre-fix this catch
    // unconditionally fired ElMessage.error('审批失败') on top of axios interceptor's
    // rich actionHint toast → user saw BOTH "审批失败" + "请刷新报工列表查看最新审批状态".
    // Per R24 follow-up pattern: skip fallback when interceptor handled (rich error
    // identifiable by err.actionHint OR err.status === 409 — both routes axios already toasted).
    const err = e as { status?: number; actionHint?: string | null } | undefined;
    if (!err || (err.status !== 409 && !err.actionHint)) {
      ElMessage.error(t('production.approval_list.message_b3aff95e48b0'));
    }
    // R26 follow-up (reviewer #16 concern #4): only reload on 409 (already-processed
    // race — backend state diverged from UI cache). On 502/network error, loadData()
    // would just retry-and-fail too, doubling failed-request rate during outage.
    if (err?.status === 409) {
      approveDialogVisible.value = false;
      approveTargetRow.value = null;
      loadData();
    }
  } finally {
    approveSubmitting.value = false;
  }
}

function cancelApprove() {
  if (approveSubmitting.value) return;
  approveDialogVisible.value = false;
  approveTargetRow.value = null;
}

// C-OPINION-1: 弹框 state + pending row reference (替代 ElMessageBox.prompt)
const rejectDialogVisible = ref(false);
const rejectTargetRow = ref<ApprovalItem | null>(null);

function handleReject(row: ApprovalItem) {
  if (!factoryId.value) return;
  rejectTargetRow.value = row;
  rejectDialogVisible.value = true;
}

async function handleRejectConfirm(reason: string) {
  const row = rejectTargetRow.value;
  if (!factoryId.value || !row) return;
  try {
    await rejectReport(factoryId.value, row.id, reason);
    ElMessage.success(t('production.approval_list.message_4dbcdec8693b'));
    loadData();
  } catch (e) {
    // Interceptor shows specific toast; dedupe fallback
    if (e !== 'cancel') console.error('[操作失败]', e);
  } finally {
    rejectTargetRow.value = null;
  }
}

// Rule 4 幂等 UX 层: 批量确认本身已由 ElMessageBox.confirm 挡下误点; batchApproveSubmitting
// 额外防"确认对话框关闭动画期间"的第二次点击(慢网络下 el-dialog 的关闭过渡可能让按钮短暂
// 仍可点击)。
const batchApproveSubmitting = ref(false);

async function handleBatchApprove() {
  if (!factoryId.value || selectedIds.value.length === 0 || batchApproveSubmitting.value) return;
  try {
    await ElMessageBox.confirm(
      t('production.approval_list.display_3dac3e4710df', { count: selectedIds.value.length }),
      t('production.approval_list.message_17c3c6de31fa'),
      { type: 'warning', confirmButtonText: t('production.approval_list.confirmbuttontext_313c1f19a2a5'), cancelButtonText: t('production.approval_list.cancelbuttontext_2cd0f3be8738') }
    );
    batchApproveSubmitting.value = true;
    await batchApproveReports(factoryId.value, selectedIds.value);
    ElMessage.success(t('production.approval_list.display_e8a8131e6d84', { count: selectedIds.value.length }));
    selectedIds.value = [];
    loadData();
  } catch (e) {
    if (e === 'cancel') return;
    // R26 P1: skip fallback when interceptor handled rich error (same gate as handleApprove).
    const err = e as { status?: number; actionHint?: string | null } | undefined;
    if (!err || (err.status !== 409 && !err.actionHint)) {
      ElMessage.error(t('production.approval_list.message_2e6dece58e41'));
    }
    // R26 follow-up (reviewer #16 concern #4): only reload on 409 race.
    if (err?.status === 409) loadData();
  } finally {
    batchApproveSubmitting.value = false;
  }
}

function handleSelectionChange(rows: ApprovalItem[]) {
  selectedIds.value = rows.map(r => r.id);
}

function handlePageChange(page: number) {
  pagination.value.page = page;
}

function formatDate(dateStr: string | null) {
  if (!dateStr) return '-';
  return dateStr.substring(0, 10);
}

/**
 * Gap 2 补录时效防呆: 计算报工日期距今天数 (负数 = 过去).
 * 后端 BackdateWindowValidator 默认 T-2 极限, T-3+ 锁死.
 */
function backdateDays(reportDate: string | null): number | null {
  if (!reportDate) return null;
  const today = new Date();
  today.setHours(0, 0, 0, 0);
  const d = new Date(reportDate.substring(0, 10));
  d.setHours(0, 0, 0, 0);
  const diff = Math.round((d.getTime() - today.getTime()) / 86400000);
  return diff;
}

/** T-2 极限: diff === -1 or -2 = 补录窗口内; diff <= -3 = 锁死; diff >= 0 = 当日/未来 */
function backdateTagType(reportDate: string | null): 'warning' | 'danger' | '' {
  const diff = backdateDays(reportDate);
  if (diff === null || diff >= 0) return '';
  if (diff >= -2) return 'warning'; // T-1 ~ T-2: 允许补录
  return 'danger'; // T-3+: 后端会拒绝
}

function backdateTagText(reportDate: string | null): string {
  const diff = backdateDays(reportDate);
  if (diff === null || diff >= 0) return '';
  if (diff === -1) return t('production.approval_list.display_16798bbd2ce6');
  if (diff === -2) return t('production.approval_list.display_62ced8cae997');
  return t('production.approval_list.display_cdcda2827d00', { diff });
}

function formatQty(value: number | null | undefined) {
  if (value === null || value === undefined) return '-';
  return Number(value).toLocaleString('zh-CN', { maximumFractionDigits: 2 });
}

function formatTime(value: string | null | undefined) {
  if (!value) return '-';
  return String(value).substring(0, 5);
}

function formatTimeRange(row: ApprovalItem) {
  const start = formatTime(row.productionStartTime);
  const end = formatTime(row.productionEndTime);
  if (start === '-' && end === '-') return '-';
  return `${start} - ${end}`;
}

function reportModeLabel(mode: string | null | undefined) {
  if (mode === 'MODE_1') return t('production.approval_list.display_5a1f383d7630');
  if (mode === 'MODE_2') return t('production.approval_list.display_a82e69ffe800');
  if (mode === 'MODE_3') return t('production.approval_list.display_27d192ae0159');
  return mode || '-';
}

function reportKindLabel(kind: string | null | undefined) {
  if (kind === 'INPUT') return t('production.approval_list.display_21477bfd41fb');
  if (kind === 'SEGMENT') return t('production.approval_list.display_15b18a0a2ad9');
  if (kind === 'OUTPUT') return t('production.approval_list.display_05960c5dff23');
  return kind || t('production.approval_list.display_0b3632dd17ac');
}

function taskDisplayId(row: ApprovalItem) {
  return row.processTaskId || row.workProcessTaskId || '-';
}

// 单位必须走展示映射: 库里存的是规范码, 原样插值会把 box / bag 摆给用户看。
function textValue(value: unknown) {
  if (value === null || value === undefined || String(value).trim() === '') return '-';
  return String(value);
}

function segmentQty(seg: Record<string, unknown>, qtyKey: string, unitKey: string) {
  const qty = seg[qtyKey];
  if (qty === null || qty === undefined || String(qty).trim() === '') return '-';
  const unit = textValue(seg[unitKey]);
  return `${formatQty(Number(qty))} ${unit === '-' ? '' : displayProcessUnit(String(unit))}`.trim();
}

function hasProcessDetail(row: ApprovalItem) {
  return (row.laborSegments?.length ?? 0) > 0
    || (row.byproducts?.length ?? 0) > 0
    || row.wasteQuantity !== null && row.wasteQuantity !== undefined
    || row.sampleRetainQuantity !== null && row.sampleRetainQuantity !== undefined;
}

const customFieldLabels: Record<string, string> = {
  evidenceWorkflow: t('production.approval_list.display_1188286bf8f3'),
  batchNumber: t('production.approval_list.display_c675b0572236'),
  sampleBoxes: t('production.approval_list.display_128d72f60284'),
  remainingBoxes: t('production.approval_list.display_4d1a33b4bdb8'),
  trimWeightKg: t('production.approval_list.display_a994ff5315f3'),
  byproductText: t('production.approval_list.display_096ebf98aa0d'),
  upstreamInputKg: t('production.approval_list.display_c6a997f6e69a'),
  upstreamOutputKg: t('production.approval_list.display_ca1c194f7254'),
  grossWeightKg: t('production.approval_list.display_6896dd8a3a28'),
  tareWeightKg: t('production.approval_list.display_da8e60295b0a'),
  netWeightKg: t('production.approval_list.display_73fe8bc50ce9'),
  laborSegmentsText: t('production.approval_list.display_c1335a4e6640'),
  sourceExcel: t('production.approval_list.display_472876096b98'),
  evidenceFiles: t('production.approval_list.display_0bdfb297bc12'),
};

function customFieldLabel(key: string) {
  return customFieldLabels[key] || key;
}

function formatCustomFieldValue(value: unknown) {
  if (value === null || value === undefined) return '-';
  if (typeof value === 'number') {
    return Number(value).toLocaleString('zh-CN', { maximumFractionDigits: 2 });
  }
  if (typeof value === 'string') {
    return value === 'TEXT_INPUT_WITH_MEDIA_EVIDENCE' ? t('production.approval_list.display_0ce9c210a4b5') : value;
  }
  return JSON.stringify(value);
}

function customFieldEntries(row: ApprovalItem) {
  if (!row.customFields || Object.keys(row.customFields).length === 0) {
    return [] as Array<{ key: string; label: string; value: string }>;
  }
  return Object.entries(row.customFields)
    .filter(([, value]) => value !== null && value !== undefined && String(value).trim() !== '')
    .map(([key, value]) => ({
      key,
      label: customFieldLabel(key),
      value: formatCustomFieldValue(value),
    }));
}

function isVideoEvidence(url: string): boolean {
  return /\.(mp4|mov|webm)(\?|#|$)/i.test(url) || url.includes('/videos/');
}


function evidenceLink(url: string, links: unknown) {
  return businessMediaLink(url, links, factoryId.value);
}

function evidenceImages(urls: string[], links: unknown): string[] {
  return urls.filter(url => !isVideoEvidence(url))
    .flatMap(url => {
      const display = evidenceLink(url, links).url;
      return display ? [display] : [];
    });
}

const previewOpen = ref(false);
const previewImages = ref<string[]>([]);
const previewIndex = ref(0);
const previewScale = ref(1);
const previewRotation = ref(0);

function resetEvidenceView() {
  previewScale.value = 1;
  previewRotation.value = 0;
}

function openEvidencePreview(urls: string[], url: string, links: unknown) {
  previewImages.value = evidenceImages(urls, links);
  if (!previewImages.value.length) return;
  previewIndex.value = evidenceImageIndex(urls, url, links);
  resetEvidenceView();
  previewOpen.value = true;
}

function moveEvidencePreview(step: number) {
  const count = previewImages.value.length;
  if (count < 2) return;
  previewIndex.value = (previewIndex.value + step + count) % count;
  resetEvidenceView();
}

function evidenceImageIndex(urls: string[], url: string, links: unknown): number {
  const idx = evidenceImages(urls, links).indexOf(evidenceLink(url, links).url ?? '');
  return idx < 0 ? 0 : idx;
}

const tableDisplay = useBusinessTableColumns({
  storageKey: 'production-approval-list-0-columns',
  columns: () => [
    { key: 'id', get label() { return t('production.approval_list.label_309a9dfb5a09'); } },
    { key: 'batchTask', get label() { return t('production.approval_list.label_4eb6bd708dfc'); } },
    { key: 'reporterName', get label() { return t('production.approval_list.label_c6da342818d0'); } },
    { key: 'reportDate', get label() { return t('production.approval_list.label_194f14b5bc2b'); } },
    { key: 'productName', get label() { return t('production.approval_list.label_aea82737cc01'); } },
    { key: 'processCategory', get label() { return t('production.approval_list.label_648cd106a0b7'); } },
    { key: 'effectiveResult', get label() { return t('production.approval_list.label_fd15989608f3'); } },
    { key: 'correctionStatus', get label() { return t('production.approval_list.label_682388334972'); } },
  ],
  defaults: ['id', 'batchTask', 'reporterName', 'reportDate', 'productName', 'processCategory', 'effectiveResult', 'correctionStatus'],
  max: 8,
});
const { visibleKeys: tableDisplayKeys, columns: tableDisplayColumns } = tableDisplay;

const approvalTableDisplay = useBusinessTableColumns({
  storageKey: 'production-approval-list-1-columns',
  columns: () => [
    { key: 'reporterName', get label() { return t('production.approval_list.label_c6da342818d0'); } },
    { key: 'reportDate', get label() { return t('production.approval_list.label_194f14b5bc2b'); } },
    { key: 'productName', get label() { return t('production.approval_list.label_aea82737cc01'); } },
    { key: 'processCategory', get label() { return t('production.approval_list.label_648cd106a0b7'); } },
    { key: 'inputQuantity', get label() { return t('production.approval_list.label_21477bfd41fb'); } },
    { key: 'outputQuantity', get label() { return t('production.approval_list.label_4c97f9db086d'); } },
    { key: 'totalWorkers', get label() { return t('production.approval_list.label_389485a87c70'); } },
    { key: 'totalWorkMinutes', get label() { return t('production.approval_list.label_b24c8b905cb4'); } },
    { key: 'isSupplemental', get label() { return t('production.approval_list.label_ba40014ff496'); } },
    { key: 'processTaskId', get label() { return t('production.approval_list.label_aa2353039024'); } },
  ],
  defaults: ['reporterName', 'reportDate', 'productName', 'processCategory', 'inputQuantity', 'outputQuantity', 'totalWorkers', 'totalWorkMinutes', 'isSupplemental', 'processTaskId'],
  max: 10,
});
const { visibleKeys: approvalTableDisplayKeys, columns: approvalTableDisplayColumns } = approvalTableDisplay;
</script>

<template>
  <div class="page-container">
    <UCard>
      <div class="toolbar">
        <div class="toolbar-left">
          <h2 style="margin: 0">{{ t('production.approval_list.text_d1e768e8860f') }}</h2>
          <CompatTag :type="loadError ? 'danger' : 'warning'">{{ t('production.approval_list.text_dcb49342a5e5') }} {{ loadError ? '—' : allData.length }}</CompatTag>
        </div>
        <div class="toolbar-right">
          <UButton icon="i-lucide-refresh-cw" variant="outline" color="neutral"
            :aria-label="t('production.approval_list.refresh')" @click="loadData" />
          <CompatButton
            v-if="canApproveReports && selectedIds.length > 0"
            type="success"
            :icon="Check"
            :loading="batchApproveSubmitting"
            :disabled="batchApproveSubmitting"
            @click="handleBatchApprove"
          >
            {{ t('production.approval_list.action_0afab0ef6993') }}{{ selectedIds.length }})
          </CompatButton>
        </div>
      </div>
      <!-- LIUSHANMEN 生产事故 (2026-09-01): 加载失败(如 403)时不能只剩「待审批 0」+「暂无数据」，
           那与「确实没有待审批」是同一个画面。这里显式喊出来，且不claim为空。 -->
      <CompatAlert
        v-if="loadError"
        class="load-error"
        type="error"
        :closable="false"
        :title="t('production.approval_list.title_ad81704fcb13')"
        style="margin-top: 12px"
      >
        <template #default>
          <span>{{ loadError }}</span>
          <UButton variant="link" color="primary" @click="loadData">{{ t('production.approval_list.action_7bdd5ce1e298') }}</UButton>
        </template>
      </CompatAlert>
    </UCard>

    <UCard v-if="canCorrectReports" class="correction-card" style="margin-top: 16px">
      <template #header>
        <div class="correction-heading">
          <div>
            <h3>{{ t('production.approval_list.text_286501acb544') }}</h3>
            <p>{{ t('production.approval_list.text_fff1b360cd6c') }}</p>
          </div>
          <CompatButton :icon="Refresh" :loading="correctionLoading" @click="loadCorrectableReports">{{ t('production.approval_list.action_686aac5a5518') }}</CompatButton>
        </div>
      </template>
      <CompatAlert
        v-if="correctionLoadError"
        class="load-error"
        type="error"
        :closable="false"
        :title="t('production.approval_list.title_5710e1f55ef5')"
        style="margin-bottom: 12px"
      >
        <template #default>
          <span>{{ correctionLoadError }}</span>
          <UButton variant="link" color="primary" @click="loadCorrectableReports">{{ t('production.approval_list.action_7bdd5ce1e298') }}</UButton>
        </template>
      </CompatAlert>
      <div class="mb-2 flex justify-end">
        <ListColumnSelector
          v-model="tableDisplayKeys"
          :columns="tableDisplayColumns"
          :max="8"
          @reset="tableDisplay.reset"
        />
      </div>
      <CompatTable class="business-list-table"
        :loading="correctionLoading"
        :data="correctableReports"
        row-key="id"
        stripe
        :empty-text="correctionLoadError ? t('production.approval_list.empty_text_934dd2d42efb') : t('production.approval_list.empty_text_535539379c1d')"
      >
        <CompatTableColumn type="expand" width="44">
          <template #default="{ row }">
            <div v-if="row.lastCorrection" class="correction-audit">
              <CompatAlert
                :title="row.lastCorrection.status === 'PENDING_APPROVAL' ? t('production.approval_list.title_6210c2704134') : correctionStatusText(row)"
                :type="correctionStatusType(row)"
                :closable="false"
                show-icon
              />
              <div v-for="correction in row.corrections || [row.lastCorrection]" :key="correction.id" class="correction-history-item">
                <CompatDescriptions :column="3" border size="small">
                  <CompatDescriptionsItem :label="t('production.approval_list.label_5d9f1d27b14c')">{{ correction.status }}</CompatDescriptionsItem>
                  <CompatDescriptionsItem :label="t('production.approval_list.label_2d7ddcf8d90e')" :span="2">{{ correction.reason }}</CompatDescriptionsItem>
                  <CompatDescriptionsItem :label="t('production.approval_list.label_60b6b37831c2')">{{ formatQty(correction.originalOutputQuantity) }} → {{ formatQty(correction.proposedOutputQuantity) }}</CompatDescriptionsItem>
                  <CompatDescriptionsItem :label="t('production.approval_list.label_32c7506624af')">{{ formatQty(correction.originalGoodQuantity) }} → {{ formatQty(correction.proposedGoodQuantity) }}</CompatDescriptionsItem>
                  <CompatDescriptionsItem :label="t('production.approval_list.label_cdfad7941f8e')">{{ formatQty(correction.originalDefectQuantity) }} → {{ formatQty(correction.proposedDefectQuantity) }}</CompatDescriptionsItem>
                  <CompatDescriptionsItem :label="t('production.approval_list.label_389485a87c70')">{{ correction.originalTotalWorkers ?? '-' }} → {{ correction.proposedTotalWorkers ?? '-' }}</CompatDescriptionsItem>
                  <CompatDescriptionsItem :label="t('production.approval_list.label_79dd8662d4e2')">{{ correction.originalTotalWorkMinutes ?? '-' }} → {{ correction.proposedTotalWorkMinutes ?? '-' }}</CompatDescriptionsItem>
                  <CompatDescriptionsItem :label="t('production.approval_list.label_f659bbd2ffe4')">{{ correction.workflowInstanceId || '-' }}</CompatDescriptionsItem>
                  <CompatDescriptionsItem :label="t('production.approval_list.label_26ea2cc16c56')">{{ correction.submittedByName || t('production.approval_list.display_dc1f83e6dc15', { id: correction.submittedBy }) }}</CompatDescriptionsItem>
                  <CompatDescriptionsItem :label="t('production.approval_list.label_7c1304165299')">{{ correction.submittedAt }}</CompatDescriptionsItem>
                  <CompatDescriptionsItem :label="t('production.approval_list.label_97d012369eab')">{{ correction.decisionNotes || '-' }}</CompatDescriptionsItem>
                  <CompatDescriptionsItem :label="t('production.approval_list.label_daede9881787')" :span="3">{{ correction.originalNotes || '-' }} → {{ correction.proposedNotes || '-' }}</CompatDescriptionsItem>
                </CompatDescriptions>
              </div>
            </div>
            <CompatEmpty v-else :description="t('production.approval_list.description_cc7cdd1dc6e4')" :image-size="48" />
          </template>
        </CompatTableColumn>
        <CompatTableColumn v-if="tableDisplay.isVisible('id')" key="id" prop="id" :label="t('production.approval_list.label_309a9dfb5a09')" width="95" />
        <CompatTableColumn v-if="tableDisplay.isVisible('batchTask')" key="batchTask" :label="t('production.approval_list.label_4eb6bd708dfc')" min-width="150">
          <template #default="{ row }">
            {{ row.batchId ?? '-' }} / {{ row.workProcessTaskId ?? '-' }}
          </template>
        </CompatTableColumn>
        <CompatTableColumn v-if="tableDisplay.isVisible('reporterName')" key="reporterName" prop="reporterName" :label="t('production.approval_list.label_c6da342818d0')" width="100" />
        <CompatTableColumn v-if="tableDisplay.isVisible('reportDate')" key="reportDate" prop="reportDate" :label="t('production.approval_list.label_194f14b5bc2b')" width="120" />
        <CompatTableColumn v-if="tableDisplay.isVisible('productName')" key="productName" prop="productName" :label="t('production.approval_list.label_aea82737cc01')" min-width="120" show-overflow-tooltip />
        <CompatTableColumn v-if="tableDisplay.isVisible('processCategory')" key="processCategory" prop="processCategory" :label="t('production.approval_list.label_648cd106a0b7')" min-width="110" />
        <CompatTableColumn v-if="tableDisplay.isVisible('effectiveResult')" key="effectiveResult" :label="t('production.approval_list.label_fd15989608f3')" min-width="250">
          <template #default="{ row }">
            {{ t('production.approval_list.text_4c97f9db086d') }} {{ formatQty(row.outputQuantity) }} {{ t('production.approval_list.text_c1f1d5b50d50') }} {{ formatQty(row.goodQuantity) }} {{ t('production.approval_list.text_6427dd15ced0') }} {{ formatQty(row.defectQuantity) }} · {{ correctionKindLabel(row.reportKind) }} · {{ trustedCorrectionUnit(row) }}
          </template>
        </CompatTableColumn>
        <CompatTableColumn v-if="tableDisplay.isVisible('correctionStatus')" key="correctionStatus" :label="t('production.approval_list.label_682388334972')" min-width="150">
          <template #default="{ row }">
            <CompatTag :type="correctionStatusType(row)">{{ correctionStatusText(row) }}</CompatTag>
          </template>
        </CompatTableColumn>
        <CompatTableColumn key="actions" v-if="canCorrectReports" :label="t('production.approval_list.label_ed31fbb483ee')" width="130" fixed="right">
          <template #default="{ row }">
            <UButton
              color="primary"
              variant="ghost"
              :disabled="hasPendingCorrection(row) || !correctionKindAllowed(row)"
              @click="openCorrection(row)"
            >{{ t('production.approval_list.action_07e21d661ce0') }}</UButton>
          </template>
        </CompatTableColumn>
      </CompatTable>
    </UCard>

    <UCard style="margin-top: 16px">
      <!-- 筛选: 按当前待审批队列里实际存在的 报工模式/报工阶段/工序 生成选项, 非固定枚举 -->
      <div class="filter-bar">
        <CompatSelect v-model="filterReportMode" :placeholder="t('production.approval_list.placeholder_1c12c6664a7e')" clearable style="width: 140px" @change="handleFilterChange">
          <CompatOption v-for="opt in reportModeOptions" :key="opt.value" :label="opt.label" :value="opt.value" />
        </CompatSelect>
        <CompatSelect v-model="filterReportKind" :placeholder="t('production.approval_list.placeholder_e6b04662ee98')" clearable style="width: 140px" @change="handleFilterChange">
          <CompatOption v-for="opt in reportKindOptions" :key="opt.value" :label="opt.label" :value="opt.value" />
        </CompatSelect>
        <CompatSelect v-model="filterProcessCategory" :placeholder="t('production.approval_list.placeholder_814c40af3839')" clearable style="width: 140px" @change="handleFilterChange">
          <CompatOption v-for="cat in processCategoryOptions" :key="cat" :label="cat" :value="cat" />
        </CompatSelect>
        <CompatButton :icon="Refresh" @click="handleFilterReset">{{ t('production.approval_list.action_cb5d682bac3d') }}</CompatButton>
      </div>

      <div class="mb-2 flex justify-end">
        <ListColumnSelector
          v-model="approvalTableDisplayKeys"
          :columns="approvalTableDisplayColumns"
          :max="10"
          @reset="approvalTableDisplay.reset"
        />
      </div>
      <CompatTable class="business-list-table"
        :data="tableData"
        :loading="loading"
        row-key="id"
        stripe
        :empty-text="loadError ? t('production.approval_list.empty_text_4b47ebd14c23') : t('production.approval_list.empty_text_dd5ee8c6f218')"
        @selection-change="handleSelectionChange"
        clear-selection-on-data-change
      >
        <CompatTableColumn type="selection" width="50" />
        <CompatTableColumn type="expand" width="44">
          <template #default="{ row }">
            <div class="report-detail">
              <CompatDescriptions :column="3" border size="small">
                <CompatDescriptionsItem :label="t('production.approval_list.label_aea82737cc01')">{{ row.productName || '-' }}</CompatDescriptionsItem>
                <CompatDescriptionsItem :label="t('production.approval_list.label_fda1fc944c20')">{{ formatQty(row.inputQuantity) }}</CompatDescriptionsItem>
                <CompatDescriptionsItem :label="t('production.approval_list.label_4d19b5c73a0f')">{{ formatQty(row.outputQuantity) }}</CompatDescriptionsItem>
                <CompatDescriptionsItem :label="t('production.approval_list.label_389485a87c70')">{{ row.totalWorkers ?? '-' }}</CompatDescriptionsItem>
                <CompatDescriptionsItem :label="t('production.approval_list.label_4391a355f1d7')">{{ row.totalWorkMinutes ?? '-' }}</CompatDescriptionsItem>
                <CompatDescriptionsItem :label="t('production.approval_list.label_a6ed6bd8c536')">{{ formatTimeRange(row) }}</CompatDescriptionsItem>
                <CompatDescriptionsItem :label="t('production.approval_list.label_32ac10e7e9ae')">{{ reportModeLabel(row.reportMode) }}</CompatDescriptionsItem>
                <CompatDescriptionsItem :label="t('production.approval_list.label_a519042486b2')">{{ reportKindLabel(row.reportKind) }}</CompatDescriptionsItem>
                <CompatDescriptionsItem :label="t('production.approval_list.label_5bb9f7d04555')">{{ row.sourceWipNo || '-' }}</CompatDescriptionsItem>
                <CompatDescriptionsItem :label="t('production.approval_list.label_aa2353039024')">{{ taskDisplayId(row) }}</CompatDescriptionsItem>
                <CompatDescriptionsItem :label="t('production.approval_list.label_1ae45e7ad841')">{{ row.photos?.length ?? 0 }}</CompatDescriptionsItem>
                <CompatDescriptionsItem :label="t('production.approval_list.label_daede9881787')" :span="3">{{ row.notes || '-' }}</CompatDescriptionsItem>
                <CompatDescriptionsItem v-if="hasProcessDetail(row)" :label="t('production.approval_list.label_f1301b3b8cf7')" :span="3">
                  <div class="process-detail-block">
                    <div v-if="row.laborSegments?.length" class="process-segments">
                      <div
                        v-for="(seg, idx) in row.laborSegments"
                        :key="idx"
                        class="process-segment-line"
                      >
                        <UBadge size="sm" variant="outline">{{ t('production.approval_list.text_af50a0fe2a50') }} {{ Number(idx) + 1 }} {{ t('production.approval_list.text_0477dbbdee99') }}</UBadge>
                        <span>{{ textValue(seg.startTime) }}~{{ textValue(seg.endTime) }}</span>
                        <span>{{ textValue(seg.headcount) }} {{ t('production.approval_list.text_50f5d65d5729') }}</span>
                        <span>{{ t('production.approval_list.text_e99a6717b691') }} {{ segmentQty(seg, 'processedQuantity', 'processedUnit') }}</span>
                        <span>{{ t('production.approval_list.text_0e746c399587') }} {{ segmentQty(seg, 'stageOutputQuantity', 'stageOutputUnit') }}</span>
                        <span>{{ t('production.approval_list.text_acd342114eb1') }} {{ segmentQty(seg, 'segmentWasteQuantity', 'segmentWasteUnit') }}</span>
                        <span v-if="seg.note">{{ t('production.approval_list.text_daede9881787') }} {{ textValue(seg.note) }}</span>
                      </div>
                    </div>
                    <div v-if="row.byproducts?.length" class="custom-field-tags">
                      <UBadge
                        v-for="(bp, idx) in row.byproducts"
                        :key="idx"
                        color="warning"
                        variant="outline"
                        class="custom-field-tag"
                      >
                        {{ t('production.approval_list.text_429a76426c21') }} {{ textValue(bp.name) }}: {{ formatQty(Number(bp.quantity)) }} {{ displayProcessUnit(bp.unit) }}
                      </UBadge>
                    </div>
                    <div class="custom-field-tags">
                      <UBadge v-if="row.wasteQuantity !== null && row.wasteQuantity !== undefined" color="error" variant="outline" class="custom-field-tag">
                        {{ t('production.approval_list.text_7e75e1f1683c') }} {{ formatQty(row.wasteQuantity) }}
                      </UBadge>
                      <UBadge v-if="row.sampleRetainQuantity !== null && row.sampleRetainQuantity !== undefined" color="info" variant="outline" class="custom-field-tag">
                        {{ t('production.approval_list.text_059afa762515') }} {{ row.sampleRetainQuantity }}
                      </UBadge>
                    </div>
                  </div>
                </CompatDescriptionsItem>
                <CompatDescriptionsItem :label="t('production.approval_list.label_bf1174d36086')" :span="3">
                  <div v-if="customFieldEntries(row).length" class="custom-field-tags">
                    <UBadge
                      v-for="item in customFieldEntries(row)"
                      :key="item.key"
                      color="info"
                      variant="outline"
                      class="custom-field-tag"
                    >
                      {{ item.label }}: {{ item.value }}
                    </UBadge>
                  </div>
                  <span v-else>-</span>
                </CompatDescriptionsItem>
              </CompatDescriptions>
              <div class="evidence-panel">
                <div class="evidence-title">{{ t('production.approval_list.text_388496423776') }}</div>
                <div v-if="row.photos && row.photos.length" class="evidence-media">
                  <template v-for="(url, i) in row.photos" :key="i">
                    <span v-if="!evidenceLink(url, row.photoDisplay).url" role="status">
                      {{ evidenceLink(url, row.photoDisplay).error || t('common.attachmentlist.previewUnavailable') }}
                    </span>
                    <video
                      v-else-if="isVideoEvidence(url)"
                      :src="evidenceLink(url, row.photoDisplay).url"
                      class="evidence-item"
                      controls
                    />
                    <button
                      v-else
                      type="button"
                      class="evidence-item"
                      :aria-label="t('production.approval_list.previewEvidence')"
                      @click="openEvidencePreview(row.photos, url, row.photoDisplay)"
                    >
                      <img :src="evidenceLink(url, row.photoDisplay).url" alt="" class="size-full object-cover" />
                    </button>
                  </template>
                </div>
                <div v-else class="evidence-empty">{{ t('production.approval_list.text_feab6cdfe251') }}</div>
              </div>
            </div>
          </template>
        </CompatTableColumn>
        <CompatTableColumn v-if="approvalTableDisplay.isVisible('reporterName')" key="reporterName" prop="reporterName" :label="t('production.approval_list.label_c6da342818d0')" width="100" />
        <CompatTableColumn v-if="approvalTableDisplay.isVisible('reportDate')" key="reportDate" prop="reportDate" :label="t('production.approval_list.label_194f14b5bc2b')" width="160">
          <template #default="{ row }">
            <div style="display:flex;flex-direction:column;gap:4px;align-items:flex-start">
              <span>{{ formatDate(row.reportDate) }}</span>
              <CompatTooltip
                v-if="backdateTagType(row.reportDate)"
                :content="backdateTagType(row.reportDate) === 'danger'
                  ? t('production.approval_list.content_708009240a0c')
                  : t('production.approval_list.content_50c31338a658')"
                placement="top"
              >
                <CompatTag
                  :type="backdateTagType(row.reportDate)"
                  size="small"
                  style="cursor:default"
                >{{ backdateTagText(row.reportDate) }}</CompatTag>
              </CompatTooltip>
            </div>
          </template>
        </CompatTableColumn>
        <CompatTableColumn v-if="approvalTableDisplay.isVisible('productName')" key="productName" prop="productName" :label="t('production.approval_list.label_aea82737cc01')" min-width="120" show-overflow-tooltip>
          <template #default="{ row }">{{ row.productName || '-' }}</template>
        </CompatTableColumn>
        <CompatTableColumn v-if="approvalTableDisplay.isVisible('processCategory')" key="processCategory" prop="processCategory" :label="t('production.approval_list.label_648cd106a0b7')" min-width="110" show-overflow-tooltip />
        <CompatTableColumn v-if="approvalTableDisplay.isVisible('inputQuantity')" key="inputQuantity" prop="inputQuantity" :label="t('production.approval_list.label_21477bfd41fb')" width="90">
          <template #default="{ row }">{{ formatQty(row.inputQuantity) }}</template>
        </CompatTableColumn>
        <CompatTableColumn v-if="approvalTableDisplay.isVisible('outputQuantity')" key="outputQuantity" prop="outputQuantity" :label="t('production.approval_list.label_4c97f9db086d')" width="90">
          <template #default="{ row }">
            <span :class="{ 'text-warning': row.isSupplemental }">
              {{ formatQty(row.outputQuantity) }}
            </span>
          </template>
        </CompatTableColumn>
        <CompatTableColumn v-if="approvalTableDisplay.isVisible('totalWorkers')" key="totalWorkers" prop="totalWorkers" :label="t('production.approval_list.label_389485a87c70')" width="80">
          <template #default="{ row }">{{ row.totalWorkers ?? '-' }}</template>
        </CompatTableColumn>
        <CompatTableColumn v-if="approvalTableDisplay.isVisible('totalWorkMinutes')" key="totalWorkMinutes" prop="totalWorkMinutes" :label="t('production.approval_list.label_b24c8b905cb4')" width="80">
          <template #default="{ row }">{{ row.totalWorkMinutes ?? '-' }}</template>
        </CompatTableColumn>
        <CompatTableColumn v-if="approvalTableDisplay.isVisible('isSupplemental')" key="isSupplemental" prop="isSupplemental" :label="t('production.approval_list.label_ba40014ff496')" width="80">
          <template #default="{ row }">
            <UBadge variant="soft" v-if="row.isSupplemental" color="warning" size="sm">{{ t('production.approval_list.text_63e56f902834') }}</UBadge>
            <UBadge variant="soft" v-else color="info" size="sm">{{ t('production.approval_list.text_296de0e31f8c') }}</UBadge>
          </template>
        </CompatTableColumn>
        <CompatTableColumn v-if="approvalTableDisplay.isVisible('processTaskId')" key="processTaskId" prop="processTaskId" :label="t('production.approval_list.label_aa2353039024')" width="120" show-overflow-tooltip />
        <CompatTableColumn key="actions" :label="t('production.approval_list.label_ed31fbb483ee')" width="160" fixed="right" v-if="canApproveReports">
          <template #default="{ row }">
            <CompatButton
              type="success"
              text
              size="small"
              :icon="Check"
              :disabled="approveSubmitting && approveTargetRow?.id === row.id"
              @click="handleApprove(row)"
            >
              {{ t('production.approval_list.action_1e9f2561b7cf') }}
            </CompatButton>
            <CompatButton type="danger" text size="small" :icon="Close" @click="handleReject(row)">
              {{ t('production.approval_list.action_089e6ed3f55f') }}
            </CompatButton>
          </template>
        </CompatTableColumn>
      </CompatTable>
      <UModal v-model:open="previewOpen" :title="t('production.approval_list.previewEvidence')"
        :ui="{ content: 'sm:max-w-5xl' }">
        <template #body>
          <div class="grid gap-3" @keydown.left.prevent="moveEvidencePreview(-1)" @keydown.right.prevent="moveEvidencePreview(1)">
            <div class="overflow-auto">
              <img :src="previewImages[previewIndex]" :alt="t('production.approval_list.previewEvidence')"
                class="mx-auto max-h-[65vh] max-w-full object-contain"
                :style="{ transform: `scale(${previewScale}) rotate(${previewRotation}deg)` }" />
            </div>
            <div class="flex flex-wrap items-center justify-center gap-2">
              <UButton icon="i-lucide-zoom-out" variant="outline" color="neutral"
                :aria-label="t('production.approval_list.zoomOutEvidence')" :disabled="previewScale <= 0.5"
                @click="previewScale -= 0.25" />
              <UButton icon="i-lucide-zoom-in" variant="outline" color="neutral"
                :aria-label="t('production.approval_list.zoomInEvidence')" :disabled="previewScale >= 3"
                @click="previewScale += 0.25" />
              <UButton icon="i-lucide-rotate-ccw" variant="outline" color="neutral"
                :aria-label="t('production.approval_list.rotateLeftEvidence')" @click="previewRotation -= 90" />
              <UButton icon="i-lucide-rotate-cw" variant="outline" color="neutral"
                :aria-label="t('production.approval_list.rotateRightEvidence')" @click="previewRotation += 90" />
              <UButton variant="outline" color="neutral" @click="resetEvidenceView">{{ t('production.approval_list.resetEvidence') }}</UButton>
            </div>
            <div v-if="previewImages.length > 1" class="flex items-center justify-center gap-3">
              <UButton variant="outline" @click="moveEvidencePreview(-1)">{{ t('production.approval_list.previousEvidence') }}</UButton>
              <span>{{ previewIndex + 1 }} / {{ previewImages.length }}</span>
              <UButton variant="outline" @click="moveEvidencePreview(1)">{{ t('production.approval_list.nextEvidence') }}</UButton>
            </div>
          </div>
        </template>
      </UModal>

      <CompatPagination
        v-if="filteredData.length > 0"
        style="margin-top: 16px; justify-content: flex-end"
        :current-page="pagination.page"
        :page-size="pagination.size"
        :total="filteredData.length"
        layout="total, prev, pager, next"
        @current-change="handlePageChange"
      />
    </UCard>

    <!-- C-OPINION-1: 驳回意见弹框 (R3 必选 dropdown + R2 context line) -->
    <OpinionInputDialog
      v-if="factoryId"
      v-model:visible="rejectDialogVisible"
      :title="t('production.approval_list.title_e4d5460353da')"
      :context-line="
        rejectTargetRow
          ? `${rejectTargetRow.reporterName ?? '?'} - ${rejectTargetRow.processCategory ?? '?'} (${formatDate(rejectTargetRow.reportDate)})`
          : ''
      "
      :factory-id="factoryId"
      decision-type="CUSTOM"
      :other-placeholder="t('production.approval_list.display_70f54f6d21e4')"
      :confirm-text="t('production.approval_list.display_089e6ed3f55f')"
      @confirm="handleRejectConfirm"
    />

    <!-- fool-proof-design.md Rule 1+2: 通过前必先展示完整上下文再确认, 不可一键秒批.
         镜像 production/batches/detail.vue「申请撤回整单」弹框的 el-alert 上下文 pattern. -->
    <CompatDialog
      v-model="approveDialogVisible"
      :title="t('production.approval_list.title_417c2afc004e')"
      width="480px"
      :close-on-click-modal="false"
      :close-on-press-escape="!approveSubmitting"
      destroy-on-close
      @close="cancelApprove"
    >
      <CompatAlert
        v-if="approveTargetRow"
        :title="`${approveTargetRow.productName || t('production.approval_list.display_922c6de33065')} - ${approveTargetRow.processCategory || t('production.approval_list.display_a9197b51610b')}`"
        type="warning"
        :closable="false"
        show-icon
      >
        <template #default>
          <div class="approve-context">
            <span>{{ t('production.approval_list.text_f764014d78c3') }} <strong>{{ approveTargetRow.reporterName || '-' }}</strong></span>
            <span>{{ t('production.approval_list.text_c4d9a3c13b19') }} <strong>{{ formatDate(approveTargetRow.reportDate) }}</strong></span>
            <span>{{ t('production.approval_list.text_2078b1ea1557') }} <strong>{{ formatQty(approveTargetRow.inputQuantity) }}</strong></span>
            <span>{{ t('production.approval_list.text_4889f0b55d8d') }} <strong>{{ formatQty(approveTargetRow.outputQuantity) }}</strong></span>
            <span>{{ t('production.approval_list.text_3a748d4b0bd2') }} <strong>{{ approveTargetRow.totalWorkers ?? '-' }}</strong></span>
            <span>{{ t('production.approval_list.text_09c4d3a4784e') }} <strong>{{ approveTargetRow.totalWorkMinutes ?? '-' }}</strong></span>
          </div>
        </template>
      </CompatAlert>
      <CompatAlert
        style="margin-top:12px"
        :title="t('production.approval_list.title_0c3719a3fe66')"
        type="info"
        :closable="false"
        show-icon
      />
      <template #footer>
        <div style="display:flex;justify-content:flex-end;gap:8px">
          <UButton color="neutral" variant="outline" :disabled="approveSubmitting" @click="cancelApprove">{{ t('production.approval_list.action_2cd0f3be8738') }}</UButton>
          <UButton
            color="success"
            :loading="approveSubmitting"
            :disabled="approveSubmitting"
            @click="confirmApprove"
          >{{ t('production.approval_list.action_417c2afc004e') }}</UButton>
        </div>
      </template>
    </CompatDialog>

    <CompatDialog
      v-model="correctionDialogVisible"
      :title="t('production.approval_list.title_f9b04f664004')"
      width="720px"
      :close-on-click-modal="false"
      :close-on-press-escape="!correctionSubmitting"
      destroy-on-close
    >
      <template v-if="correctionTarget">
        <CompatAlert
          :title="t('production.approval_list.title_2deb5040a0b8')"
          type="warning"
          :closable="false"
          show-icon
        />
        <CompatDescriptions :column="3" border size="small" style="margin-top: 12px">
          <CompatDescriptionsItem :label="t('production.approval_list.label_c6da342818d0')">{{ correctionTarget.reporterName || '-' }}</CompatDescriptionsItem>
          <CompatDescriptionsItem :label="t('production.approval_list.label_aea82737cc01')">{{ correctionTarget.productName || '-' }}</CompatDescriptionsItem>
          <CompatDescriptionsItem :label="t('production.approval_list.label_648cd106a0b7')">{{ correctionTarget.processCategory || '-' }}</CompatDescriptionsItem>
          <CompatDescriptionsItem :label="t('production.approval_list.label_309a9dfb5a09')">{{ correctionTarget.id }}</CompatDescriptionsItem>
          <CompatDescriptionsItem :label="t('production.approval_list.label_5cff9a355ee0')">{{ correctionTarget.batchId ?? '-' }}</CompatDescriptionsItem>
          <CompatDescriptionsItem :label="t('production.approval_list.label_68c60746f1d0')">{{ correctionTarget.workProcessTaskId ?? '-' }}</CompatDescriptionsItem>
          <CompatDescriptionsItem :label="t('production.approval_list.label_a519042486b2')">{{ correctionKindLabel(correctionTarget.reportKind) }}</CompatDescriptionsItem>
          <CompatDescriptionsItem :label="t('production.approval_list.label_9401931ecfb7')">{{ trustedCorrectionUnit(correctionTarget) }}</CompatDescriptionsItem>
          <CompatDescriptionsItem :label="t('production.approval_list.label_b0774847df46')">{{ formatQty(correctionTarget.outputQuantity) }}</CompatDescriptionsItem>
          <CompatDescriptionsItem :label="t('production.approval_list.label_98dc9dceeca9')">{{ formatQty(correctionTarget.goodQuantity) }}</CompatDescriptionsItem>
          <CompatDescriptionsItem :label="t('production.approval_list.label_6c5297f0c0f5')">{{ formatQty(correctionTarget.defectQuantity) }}</CompatDescriptionsItem>
          <CompatDescriptionsItem :label="t('production.approval_list.label_bbebcdbaabda')">{{ correctionTarget.totalWorkers ?? '-' }}</CompatDescriptionsItem>
          <CompatDescriptionsItem :label="t('production.approval_list.label_4506ce93e97a')">{{ correctionTarget.totalWorkMinutes ?? '-' }}</CompatDescriptionsItem>
          <CompatDescriptionsItem :label="t('production.approval_list.label_e65b233de996')">{{ correctionTarget.notes || '-' }}</CompatDescriptionsItem>
        </CompatDescriptions>
        <CompatForm label-width="120px" style="margin-top: 16px">
          <div class="correction-form-grid">
            <CompatFormItem :label="t('production.approval_list.label_780d840bc74f')"><CompatInputNumber v-model="correctionForm.outputQuantity" :min="0" :precision="2" /></CompatFormItem>
            <CompatFormItem :label="t('production.approval_list.label_c080037ad5bb')"><CompatInputNumber v-model="correctionForm.goodQuantity" :min="0" :precision="2" /></CompatFormItem>
            <CompatFormItem :label="t('production.approval_list.label_4e05235e341e')"><CompatInputNumber v-model="correctionForm.defectQuantity" :min="0" :precision="2" /></CompatFormItem>
            <CompatFormItem :label="t('production.approval_list.label_eaa6a2b358a2')"><CompatInputNumber v-model="correctionForm.totalWorkers" :min="0" :precision="0" /></CompatFormItem>
            <CompatFormItem :label="t('production.approval_list.label_02637000ece0')"><CompatInputNumber v-model="correctionForm.totalWorkMinutes" :min="0" :precision="0" /></CompatFormItem>
          </div>
          <CompatFormItem :label="t('production.approval_list.label_247aafae7172')"><CompatInput v-model="correctionForm.notes" maxlength="500" show-word-limit /></CompatFormItem>
          <CompatFormItem :label="t('production.approval_list.label_2d7ddcf8d90e')" required>
            <CompatInput v-model="correctionForm.reason" type="textarea" :rows="3" maxlength="500" show-word-limit :placeholder="t('production.approval_list.placeholder_460582b7cb88')" />
          </CompatFormItem>
        </CompatForm>
      </template>
      <template #footer>
        <UButton color="neutral" variant="outline" :disabled="correctionSubmitting" @click="correctionDialogVisible = false">{{ t('production.approval_list.action_2cd0f3be8738') }}</UButton>
        <UButton color="primary" :loading="correctionSubmitting" :disabled="correctionSubmitting" @click="submitCorrection">{{ t('production.approval_list.action_34be9e568933') }}</UButton>
      </template>
    </CompatDialog>
  </div>
</template>

<style scoped>
.page-container { padding: 20px; }
.toolbar { display: flex; justify-content: space-between; align-items: center; }
.toolbar-left { display: flex; align-items: center; gap: 12px; }
.correction-heading { display: flex; align-items: center; justify-content: space-between; gap: 16px; }
.correction-heading h3 { margin: 0 0 4px; }
.correction-heading p { margin: 0; color: var(--el-text-color-secondary); }
.correction-audit { padding: 8px 24px 12px; }
.correction-history-item { margin-top: 10px; }
.correction-form-grid { display: grid; grid-template-columns: 1fr 1fr; gap: 0 16px; }
.toolbar-right { display: flex; gap: 8px; }
.filter-bar { display: flex; gap: 8px; margin-bottom: 16px; flex-wrap: wrap; }
.text-warning { color: var(--cs-warning); font-weight: 600; }
.report-detail {
  padding: 12px 24px 18px 24px;
  background: #fafcff;
}
.evidence-panel {
  margin-top: 12px;
}
.evidence-title {
  font-size: 13px;
  font-weight: 700;
  color: var(--cs-text);
  margin-bottom: 8px;
}
.evidence-media {
  display: flex;
  flex-wrap: wrap;
  gap: 8px;
}
.evidence-item {
  width: 96px;
  height: 96px;
  border-radius: 6px;
  object-fit: cover;
  background: #111827;
}
.evidence-empty {
  color: var(--cs-muted);
  font-size: 13px;
}
.custom-field-tags {
  display: flex;
  flex-wrap: wrap;
  gap: 6px;
}
.process-detail-block {
  display: flex;
  flex-direction: column;
  gap: 8px;
}
.process-segments {
  display: flex;
  flex-direction: column;
  gap: 6px;
}
.process-segment-line {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: 8px;
  color: var(--cs-text);
  font-size: 13px;
}
.custom-field-tag {
  max-width: 100%;
  height: auto;
  min-height: 24px;
  white-space: normal;
  line-height: 18px;
  padding: 3px 8px;
}
.approve-context {
  display: flex;
  flex-wrap: wrap;
  gap: 6px 20px;
  font-size: 13px;
  color: var(--cs-muted);
  margin-top: 4px;
}
</style>
