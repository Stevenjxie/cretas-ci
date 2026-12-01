<script setup lang="ts">
import { ListColumnSelector, useBusinessTableColumns } from '@/components/list';
import { useWorkspaceListRefresh } from '@/composables/useWorkspaceListRefresh';
import { ref, computed } from 'vue';
import { useRouter } from 'vue-router';
import { useAuthStore } from '@/store/modules/auth';
import { usePermissionStore } from '@/store/modules/permission';
import { useCompatMessages } from '@/components/compat/messages';
import { useT } from '@/i18n-pilot/useT';
import type { CsTableColumn as TableColumn } from '@/types/csTable';
import { badgeColor } from '@/utils/csBadge';
import { get, put } from '@/api/request';
import { handleCatchError } from '@/utils/errorToast';
import { formatDateTime } from '@/utils/dateFormat';
import type { TableRow } from '@/types/api';
import SelfApprovalReasonField from '@/components/approval/SelfApprovalReasonField.vue';
import { useSelfApprovalSwitch } from '@/composables/useSelfApprovalSwitch';
import { isSelfApproval, validateSelfApprovalReason } from '@/utils/selfApproval';

const router = useRouter();
const { t } = useT();
const { ElMessage } = useCompatMessages();
const authStore = useAuthStore();
const permissionStore = usePermissionStore();
const factoryId = computed(() => authStore.factoryId);
const canWrite = computed(() => permissionStore.canWrite('production'));
const { allowSelfApproval } = useSelfApprovalSwitch(factoryId);

// -------- 列表状态 --------
const loading = ref(false);
const tableData = ref<TableRow[]>([]);
const statusFilter = ref('');

// -------- 审批 Dialog 状态 --------
const approvalDialogVisible = ref(false);
const approvalLoading = ref(false);
const approvalTarget = ref<TableRow | null>(null);
const approvalOpinion = ref('');
const approvalAction = ref<'approve' | 'reject'>('approve');
const selfApprovalReason = ref('');
const isSelfApprove = computed(() => approvalAction.value === 'approve'
  && approvalTarget.value !== null && isOwnRequest(approvalTarget.value));
const currentUserId = computed(() => authStore.user?.id);
const cancelTarget = ref<TableRow | null>(null);
const cancelDialogVisible = ref(false);
const cancelLoading = ref(false);

function isOwnRequest(row: TableRow) {
  return isSelfApproval(row.submittedBy as number | string | undefined, currentUserId.value);
}

// -------- 拒绝原因 --------
const REJECT_REASONS = [
  '数据仍需保留',
  '流程审批未完成',
  '成品已部分出库',
  '申请信息有误',
  '其他',
] as const;
const rejectReasonSelected = ref('数据仍需保留');
const rejectReasonItems = REJECT_REASONS.map(r => ({ label: r, value: r }));
const statusItems = computed(() => [
  { get label() { return t('production.reversals_list.display_5c55a67935af'); }, value: 'ALL' },
  { get label() { return t('production.reversals_list.display_dcb49342a5e5'); }, value: 'PENDING' },
  { get label() { return t('production.reversals_list.display_b42cb548c1d4'); }, value: 'APPROVED' },
  { get label() { return t('production.reversals_list.display_0462a8aa7036'); }, value: 'DONE' },
  { get label() { return t('production.reversals_list.display_4dbcdec8693b'); }, value: 'REJECTED' },
  { get label() { return t('production.reversals.cancelled'); }, value: 'CANCELLED' },
]);
// USelect 的选项值不能是空串: 页面内用 ALL 表示不筛, 请求时还原成空串
const statusSelect = computed({
  get: () => statusFilter.value || 'ALL',
  set: (v: string) => { statusFilter.value = v === 'ALL' ? '' : v; },
});
const columns = computed<TableColumn<TableRow>[]>(() => [
  { id: 'batch', get header() { return t('production.reversals_list.display_5cff9a355ee0'); } },
  { id: 'scope', get header() { return t('production.reversals_list.display_de98db4efd44'); } },
  { id: 'status', get header() { return t('production.reversals_list.display_6320b4a8722a'); } },
  { id: 'reason', get header() { return t('production.reversals_list.display_a011e134d42c'); } },
  { id: 'reverted', get header() { return t('production.reversals_list.display_5bf6e567c28e'); } },
  { id: 'submittedBy', get header() { return t('production.reversals_list.display_8672fe54c2c5'); } },
  { id: 'approvedBy', get header() { return t('production.reversals_list.display_fb0807908807'); } },
  { id: 'approvedAt', get header() { return t('production.reversals_list.display_85e9184c863c'); } },
  { id: 'createdAt', get header() { return t('production.reversals_list.display_e9b5d944cc4b'); } },
  { id: 'cancelledAt', get header() { return t('production.reversals.cancelled_at'); } },
  { id: 'actions', get header() { return t('production.reversals_list.display_ed31fbb483ee'); } },
]);
const availableReversalColumns = () => columns.value.filter(column => column.id !== 'batch' && column.id !== 'actions');
const defaultReversalColumns = availableReversalColumns().map(column => String(column.id));
const reversalDisplay = useBusinessTableColumns({
  storageKey: 'production-reversal-approval-columns',
  columns: () => availableReversalColumns().map(column => ({ key: String(column.id), label: String(column.header) })),
  defaults: defaultReversalColumns,
  max: defaultReversalColumns.length,
});
const { columns: reversalChoices, visibleKeys: reversalKeys } = reversalDisplay;
const visibleReversalColumns = computed(() => columns.value.filter(column =>
  column.id === 'batch' || column.id === 'actions' || reversalDisplay.isVisible(String(column.id)),
));
const txnCount = (r: TableRow) => (Array.isArray(r.revertedTxnIds) ? r.revertedTxnIds.length : 0);
const rejectReasonOther = ref('');

useWorkspaceListRefresh(loadData);

async function loadData() {
  if (!factoryId.value) return;
  loading.value = true;
  try {
    const params = statusFilter.value ? `?status=${statusFilter.value}` : '';
    const res = await get<TableRow[]>(`/${factoryId.value}/reversals${params}`);
    if (res.success) {
      tableData.value = Array.isArray(res.data) ? res.data : [];
    }
  } catch (e) {
    handleCatchError(e, t('production.reversals_list.display_e2ee42211950'));
  } finally {
    loading.value = false;
  }
}

function getStatusType(status: string): 'warning' | 'success' | 'info' | 'danger' {
  const map: Record<string, 'warning' | 'success' | 'info' | 'danger'> = {
    PENDING: 'warning',
    APPROVED: 'info',
    DONE: 'success',
    REJECTED: 'danger',
  };
  return map[status?.toUpperCase()] || 'info';
}

function getStatusText(status: string): string {
  const map: Record<string, string> = {
    PENDING: t('production.reversals_list.display_dcb49342a5e5'),
    APPROVED: t('production.reversals_list.display_b42cb548c1d4'),
    DONE: t('production.reversals_list.display_0462a8aa7036'),
    REJECTED: t('production.reversals_list.display_4dbcdec8693b'),
    CANCELLED: t('production.reversals.cancelled'),
  };
  return map[status?.toUpperCase()] || status || '-';
}

function getReversalScopeText(scope: string): string {
  return scope === 'WHOLE_ORDER' ? t('production.reversals_list.display_385d1fbaf2ad') : scope || '-';
}

// 点击审批/拒绝 — 打开 Dialog 并设置上下文
function openApprovalDialog(row: TableRow, action: 'approve' | 'reject') {
  approvalTarget.value = row;
  approvalAction.value = action;
  approvalOpinion.value = '';
  selfApprovalReason.value = '';
  rejectReasonSelected.value = '数据仍需保留';
  rejectReasonOther.value = '';
  approvalDialogVisible.value = true;
}

// 确认审批
async function confirmApproval() {
  if (!factoryId.value || !approvalTarget.value) return;
  const logId = approvalTarget.value.id as number;

  // 拒绝时拼理由
  let finalReason = approvalOpinion.value;
  if (approvalAction.value === 'reject') {
    const selected = rejectReasonSelected.value;
    const other = rejectReasonOther.value.trim();
    finalReason = selected === '其他' ? (other || '其他') : (other ? `${selected}: ${other}` : selected);
  }

  approvalLoading.value = true;
  try {
    if (approvalAction.value === 'approve') {
      if (isSelfApprove.value) {
        const invalid = validateSelfApprovalReason(selfApprovalReason.value);
        if (invalid) {
          ElMessage({ message: invalid, type: 'error', duration: 0, showClose: true });
          return;
        }
      }
      await put(`/${factoryId.value}/reversals/${logId}/approve`,
        isSelfApprove.value ? { selfApprovalReason: selfApprovalReason.value.trim() } : {});
      ElMessage.success(t('production.reversals_list.display_f7ba27f8ffd1'));
    } else {
      await put(`/${factoryId.value}/reversals/${logId}/reject`, { reason: finalReason });
      ElMessage.success(t('production.reversals_list.display_5037dcae0a08'));
    }
    approvalDialogVisible.value = false;
    loadData();
  } catch (e) {
    handleCatchError(e, approvalAction.value === 'approve' ? t('production.reversals_list.display_eabbad8f78a4') : t('production.reversals_list.display_51027078a768'));
  } finally {
    approvalLoading.value = false;
  }
}

function openCancelDialog(row: TableRow) {
  cancelTarget.value = row;
  cancelDialogVisible.value = true;
}

async function confirmCancellation() {
  if (!factoryId.value || !cancelTarget.value || cancelLoading.value) return;
  cancelLoading.value = true;
  try {
    await put(`/${factoryId.value}/reversals/${cancelTarget.value.id}/cancel`, {});
    cancelDialogVisible.value = false;
    ElMessage.success(t('production.reversals.cancelled'));
    await loadData();
  } catch (error) {
    handleCatchError(error, t('production.reversals.cancel_error'));
  } finally {
    cancelLoading.value = false;
  }
}

// 跳转批次详情
function goToBatch(batchId: number) {
  router.push(`/production/batches/${batchId}`);
}
</script>

<template>
  <div class="page-container">
    <div class="cs-page-head">
      <div>
        <h2>{{ t('production.reversals_list.display_3c02a946e958') }}</h2>
        <p>{{ t('production.reversals_list.display_2fcb327a8d61') }}</p>
      </div>
      <div class="head-actions">
        <USelect v-model="statusSelect" :items="statusItems" class="w-36" @update:model-value="loadData" />
        <UButton icon="i-lucide-refresh-cw" color="neutral" variant="outline" :loading="loading" @click="loadData">{{ t('production.reversals_list.display_aee887434131') }}</UButton>
      </div>
    </div>

    <section class="cs-card">
      <div class="mb-2 flex justify-end">
        <ListColumnSelector v-model="reversalKeys" :columns="reversalChoices"
          :max="defaultReversalColumns.length" @reset="reversalDisplay.reset" />
      </div>
      <UTable :data="tableData" :columns="visibleReversalColumns" :loading="loading" class="cs-table business-list-table">
        <template #empty>{{ t('production.reversals_list.display_e0e6bd8e9bfa') }}</template>
        <template #batch-cell="{ row }">
          <UButton variant="link" class="font-semibold" @click="goToBatch(row.original.batchId as number)">#{{ row.original.batchId }}</UButton>
        </template>
        <template #scope-cell="{ row }">
          <UBadge color="neutral" variant="soft">{{ getReversalScopeText(row.original.reversalScope as string) }}</UBadge>
        </template>
        <template #status-cell="{ row }">
          <UBadge :color="badgeColor(getStatusType(row.original.status as string))" variant="soft">{{ getStatusText(row.original.status as string) }}</UBadge>
        </template>
        <template #reason-cell="{ row }"><span class="muted">{{ row.original.reason || '—' }}</span></template>
        <template #reverted-cell="{ row }">
          <span v-if="txnCount(row.original) > 0" class="ok">{{ t('production.reversals_list.transactionCount', { count: txnCount(row.original) }) }}</span>
          <span v-else class="muted">—</span>
        </template>
        <template #submittedBy-cell="{ row }"><span class="muted">{{ row.original.submittedBy || '—' }}</span></template>
        <template #approvedBy-cell="{ row }"><span class="muted">{{ row.original.approvedBy || '—' }}</span></template>
        <template #approvedAt-cell="{ row }"><span class="muted">{{ row.original.approvedAt ? formatDateTime(row.original.approvedAt as string) : '—' }}</span></template>
        <template #createdAt-cell="{ row }"><span class="muted">{{ formatDateTime(row.original.createdAt as string) }}</span></template>
        <template #cancelledAt-cell="{ row }"><span class="muted">{{ row.original.cancelledAt ? formatDateTime(row.original.cancelledAt as string) : '—' }}</span></template>
        <template #actions-cell="{ row }">
          <div v-if="row.original.status === 'PENDING' && canWrite" class="row-actions">
            <UButton v-if="isOwnRequest(row.original)" size="xs" color="warning" variant="outline" @click="openCancelDialog(row.original)">
              {{ t('production.reversals.cancel') }}
            </UButton>
            <UButton v-if="allowSelfApproval || !isOwnRequest(row.original)" size="xs" color="success" @click="openApprovalDialog(row.original, 'approve')">{{ t('production.reversals_list.display_8cbe697b1573') }}</UButton>
            <UButton v-if="!isOwnRequest(row.original)" size="xs" color="error" variant="outline" @click="openApprovalDialog(row.original, 'reject')">{{ t('production.reversals_list.display_089e6ed3f55f') }}</UButton>
          </div>
          <UButton v-else size="xs" variant="link" @click="goToBatch(row.original.batchId as number)">{{ t('production.reversals_list.display_affc0e8d22f8') }}</UButton>
        </template>
      </UTable>
    </section>

    <UModal
      v-model:open="cancelDialogVisible"
      :title="t('production.reversals.cancel_title', { batch: cancelTarget?.batchId, request: cancelTarget?.id })"
      :description="t('production.reversals.cancel_confirmation')"
      :dismissible="!cancelLoading"
    >
      <template #footer>
        <UButton color="neutral" variant="outline" :disabled="cancelLoading" @click="cancelDialogVisible = false">
          {{ t('production.reversals.cancel_back') }}
        </UButton>
        <UButton color="warning" :loading="cancelLoading" @click="confirmCancellation">
          {{ t('production.reversals.cancel') }}
        </UButton>
      </template>
    </UModal>

    <!-- ===== 审批弹窗 ===== -->
    <UModal
      v-model:open="approvalDialogVisible"
      :title="approvalAction === 'approve' ? t('production.reversals_list.display_49288673a261') : t('production.reversals_list.display_7bc163641be6')"
      :description="t('production.reversals_list.display_f806bf04715b')"
      :dismissible="false"
      :ui="{ content: 'max-w-[520px]', description: 'sr-only' }"
    >
      <template #body>
        <template v-if="approvalTarget">
          <!-- 批次上下文（fool-proof Rule 2: context 必带） -->
          <UAlert color="info" variant="subtle" icon="i-lucide-info" class="mb-4" :title="t('production.reversals_list.display_90303e81410e', { batch: approvalTarget.batchId })">
            <template #description>
              <div class="ctx">
                <span v-if="approvalTarget.planId">{{ t('production.reversals_list.relatedPlan') }} <strong>{{ approvalTarget.planId }}</strong><br></span>
                {{ t('production.reversals_list.scopeLabel') }} <strong>{{ getReversalScopeText(approvalTarget.reversalScope as string) }}</strong><br>
                <template v-if="txnCount(approvalTarget) > 0">
                  {{ t('production.reversals_list.transactionLabel') }} <strong>{{ t('production.reversals_list.transactionCount', { count: txnCount(approvalTarget) }) }}</strong>{{ t('production.reversals_list.transactionDetail') }}<br>
                </template>
                {{ t('production.reversals_list.reasonLabel') }} <strong>{{ approvalTarget.reason || t('production.reversals_list.display_733d556a05e2') }}</strong>
              </div>
            </template>
          </UAlert>

          <!-- 拒绝时: 原因 dropdown（fool-proof Rule 3） -->
          <template v-if="approvalAction === 'reject'">
            <UFormField :label="t('production.reversals_list.display_1245e49f52f3')" required>
              <USelect v-model="rejectReasonSelected" :items="rejectReasonItems" :placeholder="t('production.reversals_list.display_d2ee4f7d2afc')" class="w-full" data-testid="reject-reason" />
            </UFormField>
            <UTextarea
              v-if="rejectReasonSelected === '其他'"
              v-model="rejectReasonOther"
              :rows="3"
              :placeholder="t('production.reversals_list.display_648658e44bc6')"
              :maxlength="300"
              class="w-full mt-2"
            />
            <UTextarea
              v-else
              v-model="rejectReasonOther"
              :rows="2"
              :placeholder="t('production.reversals_list.display_098ba1b8002a', { reason: rejectReasonSelected })"
              :maxlength="200"
              class="w-full mt-2"
            />
          </template>

          <!-- 批准时: 可选意见 -->
          <template v-else>
            <UFormField :label="t('production.reversals_list.display_641f9e32d738')">
              <UTextarea v-model="approvalOpinion" :rows="3" :placeholder="t('production.reversals_list.display_315b7c31ef55')" :maxlength="200" class="w-full" />
            </UFormField>
            <UAlert
              color="warning"
              variant="subtle"
              icon="i-lucide-triangle-alert"
              class="mt-3"
              :title="t('production.reversals_list.display_7118dcd46793')"
            />
            <SelfApprovalReasonField v-if="isSelfApprove" v-model="selfApprovalReason" :action-label="t('production.reversals_list.display_64d021080a5f')" />
          </template>
        </template>
      </template>
      <template #footer>
        <UButton color="neutral" variant="outline" @click="approvalDialogVisible = false">{{ t('production.reversals_list.display_2cd0f3be8738') }}</UButton>
        <UButton :color="approvalAction === 'approve' ? 'success' : 'error'" :loading="approvalLoading" @click="confirmApproval">
          {{ approvalAction === 'approve' ? t('production.reversals_list.display_38034be43042') : t('production.reversals_list.display_c68e99e0908b') }}
        </UButton>
      </template>
    </UModal>
  </div>
</template>

<style scoped>
.page-container { padding: var(--cs-space-4); }
.head-actions { display: flex; gap: var(--cs-space-2); align-items: center; }
.row-actions { display: flex; gap: var(--cs-space-2); }
.muted { color: var(--cs-muted); }
.ok { color: var(--cs-success); font-weight: 500; }
.ctx { line-height: 1.6; color: var(--cs-muted); }
</style>
