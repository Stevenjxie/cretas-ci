<script setup lang="ts">
import { CompatButton, CompatCollapse, CompatCollapseItem, CompatDatePicker, CompatDescriptions, CompatDescriptionsItem, CompatDialog, CompatForm, CompatFormItem, CompatInput, CompatOption, CompatPagination, CompatSelect, CompatTable, CompatTableColumn, CompatTag } from '@/components/compat';
import { useCompatMessages } from '@/components/compat/messages';
const { ElMessage, ElMessageBox } = useCompatMessages();
import { useT } from '@/i18n-pilot/useT';
const { t } = useT();

/**
 * ECN 工程变更通知 — Sprint 6 W4-C paginated list + impact report.
 *
 * Backend: EcnController (M-BOM-VER-1).
 * - GET /bom/ecns                  — paginated list (Sprint 6 W4-C 新)
 * - GET /bom/ecns/{id}             — single detail
 * - POST /bom/ecns                 — create DRAFT
 * - POST /bom/ecns/{id}/submit     — DRAFT → SUBMITTED
 * - POST /bom/ecns/{id}/approve    — SUBMITTED → APPROVED (cascade BomVersion)
 * - POST /bom/ecns/{id}/reject     — SUBMITTED → REJECTED
 * - POST /bom/ecns/calculate-impact — read-only impact analysis
 *
 * Permissions: write 需 production:read_write / rd:read_write / finance:read_write.
 *
 * 防呆 (per fool-proof-design.md):
 * - Rule 2 context: dialog header "ECN-{number} — {title} (影响 N 个 BomVersion)"
 * - Rule 3 reason dropdown (5 标准选项)
 * - Rule 5 dead-end: 无 ECN 审批流配置时 ElMessageBox.confirm → 跳审批链配置
 */
import { ref, computed, onMounted } from 'vue';
import { useRouter } from 'vue-router';
import { useAuthStore } from '@/store/modules/auth';
import { usePermissionStore } from '@/store/modules/permission';

import { Plus, Search, Check, Close, View, DataAnalysis } from '@element-plus/icons-vue';
import {
  ecnApi,
  ECN_REASON_LABEL,
  ECN_STATUS_LABEL,
  type EngineeringChangeNotice,
  type EcnReason,
  type EcnStatus,
  type EcnImpactReport,
} from '@/api/ecn';

const router = useRouter();

const authStore = useAuthStore();
const permissionStore = usePermissionStore();
const factoryId = computed(() => authStore.factoryId);
const userId = computed<number | null>(() => authStore.user?.id ?? null);
const canWrite = computed(
  () =>
    permissionStore.canWrite('production') ||
    permissionStore.canWrite('rd') ||
    permissionStore.canWrite('finance'),
);

const loading = ref(false);
const queryEcnId = ref('');
const ecnDetail = ref<EngineeringChangeNotice | null>(null);

// Sprint 6 W4-C — paginated list state
const listLoading = ref(false);
const listData = ref<EngineeringChangeNotice[]>([]);
const totalElements = ref(0);
const currentPage = ref(1);
const pageSize = ref(20);
const filterStatus = ref<EcnStatus | undefined>(undefined);
const filterReason = ref<EcnReason | undefined>(undefined);
const filterBomRecipeId = ref('');

// Sprint 6 W4-C — impact report dialog state
const impactDialogVisible = ref(false);
const impactReport = ref<EcnImpactReport | null>(null);
const impactLoading = ref(false);
const impactSourceEcn = ref<EngineeringChangeNotice | null>(null);

const statusTag: Record<EcnStatus, '' | 'success' | 'warning' | 'info' | 'danger'> = {
  DRAFT: 'info',
  SUBMITTED: 'warning',
  APPROVED: 'success',
  REJECTED: 'danger',
  EFFECTIVE: 'success',
};

const reasonTag: Record<EcnReason, '' | 'success' | 'warning' | 'info' | 'danger'> = {
  CUSTOMER_REQUEST: 'warning',
  MATERIAL_DISCONTINUED: 'danger',
  COST_OPTIMIZATION: 'success',
  QUALITY_DEFECT: 'danger',
  PROCESS_IMPROVEMENT: 'info',
};

// Create dialog state
const createDialogVisible = ref(false);
const createForm = ref<{
  bomRecipeId: string;
  reason: EcnReason;
  title: string;
  description: string;
  effectiveDate: string;
}>({
  bomRecipeId: '',
  reason: 'CUSTOMER_REQUEST',
  title: '',
  description: '',
  effectiveDate: '',
});
const createLoading = ref(false);

async function loadDetail() {
  if (!factoryId.value || !queryEcnId.value) {
    ElMessage.warning(t('production.bom_ecnlist.message_912a8ba1f898'));
    return;
  }
  loading.value = true;
  try {
    const r = await ecnApi.getById(factoryId.value, queryEcnId.value);
    ecnDetail.value = r.success ? (r.data as EngineeringChangeNotice) : null;
    if (!r.success) ElMessage.error(r.message || t('production.bom_ecnlist.message_99c526fdbef6'));
  } catch (e) {
    const err = e as { actionHint?: string } | undefined;
    if (!err?.actionHint) ElMessage.error(t('production.bom_ecnlist.message_d1d044826a45'));
  } finally {
    loading.value = false;
  }
}

function openCreate() {
  if (!canWrite.value) {
    ElMessage.warning(t('production.bom_ecnlist.message_580f50847a2a'));
    return;
  }
  createForm.value = {
    bomRecipeId: '',
    reason: 'CUSTOMER_REQUEST',
    title: '',
    description: '',
    effectiveDate: '',
  };
  createDialogVisible.value = true;
}

async function submitCreate() {
  if (!factoryId.value || !userId.value) {
    ElMessage.warning(t('production.bom_ecnlist.message_c1f658373079'));
    return;
  }
  const f = createForm.value;
  if (!f.bomRecipeId || !f.title || !f.reason) {
    ElMessage.warning(t('production.bom_ecnlist.message_64f15e5c9d97'));
    return;
  }
  createLoading.value = true;
  try {
    const r = await ecnApi.create(factoryId.value, {
      bomRecipeId: f.bomRecipeId,
      reason: f.reason,
      title: f.title,
      description: f.description || undefined,
      effectiveDate: f.effectiveDate || undefined,
      createdBy: userId.value,
    });
    if (r.success && r.data) {
      ElMessage.success(t('production.bom_ecnlist.text_1dc0354cc31c', [r.data.ecnNumber]));
      queryEcnId.value = r.data.id;
      ecnDetail.value = r.data;
      createDialogVisible.value = false;
    }
  } catch (e) {
    const err = e as { actionHint?: string } | undefined;
    if (!err?.actionHint) ElMessage.error(t('production.bom_ecnlist.message_7e6a71efbf63'));
  } finally {
    createLoading.value = false;
  }
}

async function submitForApproval() {
  if (!ecnDetail.value || !factoryId.value) return;
  await ElMessageBox.confirm(
    t('production.bom_ecnlist.text_1caea05a9114', [ecnDetail.value.ecnNumber]),
    t('production.bom_ecnlist.message_9ebe36f8cf23'),
    { confirmButtonText: t('production.bom_ecnlist.confirmbuttontext_08a85f4ab4ba'), cancelButtonText: t('production.bom_ecnlist.cancelbuttontext_2cd0f3be8738'), type: 'info' },
  );
  try {
    const r = await ecnApi.submitForApproval(factoryId.value, ecnDetail.value.id);
    if (r.success) {
      ElMessage.success(t('production.bom_ecnlist.message_ff5df69ea554'));
      loadDetail();
    }
  } catch (e) {
    const err = e as { actionHint?: string } | undefined;
    if (!err?.actionHint) ElMessage.error(t('production.bom_ecnlist.message_1440c7e23865'));
  }
}

async function approve() {
  if (!ecnDetail.value || !factoryId.value || !userId.value) return;
  await ElMessageBox.confirm(
    t('production.bom_ecnlist.text_fa15f8e060a2', [ecnDetail.value.ecnNumber]),
    t('production.bom_ecnlist.message_417c2afc004e'),
    { confirmButtonText: t('production.bom_ecnlist.confirmbuttontext_1e9f2561b7cf'), cancelButtonText: t('production.bom_ecnlist.cancelbuttontext_2cd0f3be8738'), type: 'success' },
  );
  try {
    const r = await ecnApi.approve(factoryId.value, ecnDetail.value.id, userId.value);
    if (r.success) {
      ElMessage.success(t('production.bom_ecnlist.message_3dd87acd30b5'));
      loadDetail();
    }
  } catch (e) {
    const err = e as { actionHint?: string } | undefined;
    if (!err?.actionHint) ElMessage.error(t('production.bom_ecnlist.message_b3aff95e48b0'));
  }
}

async function reject() {
  if (!ecnDetail.value || !factoryId.value || !userId.value) return;
  const reason = await ElMessageBox.prompt(
    t('production.bom_ecnlist.text_6787453047d3', [ecnDetail.value.ecnNumber]),
    t('production.bom_ecnlist.message_136de7a8c46f'),
    {
      confirmButtonText: t('production.bom_ecnlist.confirmbuttontext_136de7a8c46f'),
      cancelButtonText: t('production.bom_ecnlist.cancelbuttontext_2cd0f3be8738'),
      inputValidator: (v: string): boolean | string => (v && v.trim().length > 0) || t('production.bom_ecnlist.text_aae88bfdc590'),
    },
  ).catch((): null => null);
  if (!reason) return;
  try {
    const r = await ecnApi.reject(
      factoryId.value,
      ecnDetail.value.id,
      userId.value,
      reason.value,
    );
    if (r.success) {
      ElMessage.success(t('production.bom_ecnlist.message_f098218a3032'));
      loadDetail();
    }
  } catch (e) {
    const err = e as { actionHint?: string } | undefined;
    if (!err?.actionHint) ElMessage.error(t('production.bom_ecnlist.message_0c3b4cf7aa25'));
  }
}

function formatDate(d?: string | null): string {
  if (!d) return '-';
  return d.length > 10 ? d.substring(0, 10) : d;
}

// ============== Sprint 6 W4-C — Paginated list ==============

async function loadList() {
  if (!factoryId.value) {
    ElMessage.warning(t('production.bom_ecnlist.message_73cf5a52db01'));
    return;
  }
  listLoading.value = true;
  try {
    const r = await ecnApi.list(factoryId.value, {
      page: currentPage.value,
      size: pageSize.value,
      status: filterStatus.value,
      reason: filterReason.value,
      bomRecipeId: filterBomRecipeId.value || undefined,
    });
    if (r.success && r.data) {
      listData.value = r.data.content ?? [];
      totalElements.value = r.data.totalElements ?? 0;
    } else {
      listData.value = [];
      totalElements.value = 0;
    }
  } catch (e) {
    const err = e as { actionHint?: string } | undefined;
    if (!err?.actionHint) ElMessage.error(t('production.bom_ecnlist.message_1ce8686d6b97'));
  } finally {
    listLoading.value = false;
  }
}

function onPageChange(page: number) {
  currentPage.value = page;
  loadList();
}

function onSizeChange(size: number) {
  pageSize.value = size;
  currentPage.value = 1;
  loadList();
}

function resetFilters() {
  filterStatus.value = undefined;
  filterReason.value = undefined;
  filterBomRecipeId.value = '';
  currentPage.value = 1;
  loadList();
}

async function viewDetailFromList(row: EngineeringChangeNotice) {
  queryEcnId.value = row.id;
  ecnDetail.value = row;
}

// ============== Sprint 6 W4-C — Impact report dialog ==============

async function openImpactReport(ecn: EngineeringChangeNotice) {
  if (!factoryId.value) return;
  impactSourceEcn.value = ecn;
  impactLoading.value = true;
  impactDialogVisible.value = true;
  impactReport.value = null;
  try {
    const r = await ecnApi.calculateImpact(factoryId.value, ecn.bomRecipeId, ecn.changeContext ?? {});
    if (r.success && r.data) {
      impactReport.value = r.data;
    }
  } catch (e) {
    const err = e as { actionHint?: string } | undefined;
    if (!err?.actionHint) ElMessage.error(t('production.bom_ecnlist.message_2681b0a25722'));
  } finally {
    impactLoading.value = false;
  }
}

/** 防呆 Rule 5 — 审批流未配置 → 跳审批链配置, 不让用户卡死. */
function gotoWorkflowConfig() {
  ElMessageBox.confirm(
    t('production.bom_ecnlist.message_34e57e5fb3a7'),
    t('production.bom_ecnlist.message_3e4ddb3a4a6b'),
    {
      confirmButtonText: t('production.bom_ecnlist.confirmbuttontext_c4791f28d54f'),
      cancelButtonText: t('production.bom_ecnlist.cancelbuttontext_2cd0f3be8738'),
      type: 'warning',
    },
  )
    .then(() => {
      // ECN 审批是**统一 OA 的一个 decisionType**(DecisionType.ECN_APPROVAL,
      // moduleCode=ECN), 配置入口是审批链配置 → 里面每一行再跳 OA 画布。
      //
      // ⛔ 不是 /system/workflow-designer —— 那个是**实体状态机**设计器,
      //    下拉里只有 PRODUCTION_WORKFLOW / MATERIAL_BATCH / QUALITY_INSPECTION,
      //    根本没有 ECN。(2026-09-03 我修 404 时错点到了它: 页面打得开、
      //    活儿干不了 —— 比 404 好, 但仍然兑现不了「去配置」这句承诺。)
      // ⛔ 也不直接跳 /platform/canvas-editor: 那条路由要
      //    factory_super_admin/platform_admin/permission_admin, 看到本弹框的人未必有;
      //    审批链配置是那个画布的正规入口, 由它按权限决定给不给「去配置」的链接。
      router.push('/system/approval-chains');
    })
    .catch(() => {
      // user cancelled - noop
    });
}

onMounted(() => {
  loadList();
});
</script>

<template>
  <div class="ecn-list">
    <UCard>
      <template #header>
        <div class="header">
          <span>{{ t('production.bom_ecnlist.text_df63da9206dd') }}</span>
          
        </div>
      </template>

      <!-- 分页 list 过滤栏 -->
      <CompatForm inline @submit.prevent="loadList">
        <CompatFormItem :label="t('production.bom_ecnlist.label_6320b4a8722a')">
          <CompatSelect v-model="filterStatus" :placeholder="t('production.bom_ecnlist.placeholder_5c55a67935af')" clearable style="width: 140px">
            <CompatOption
              v-for="(label, val) in ECN_STATUS_LABEL"
              :key="val"
              :label="label"
              :value="val"
            />
          </CompatSelect>
        </CompatFormItem>
        <CompatFormItem :label="t('production.bom_ecnlist.label_f029d9cb4a76')">
          <CompatSelect v-model="filterReason" :placeholder="t('production.bom_ecnlist.placeholder_5c55a67935af')" clearable style="width: 140px">
            <CompatOption
              v-for="(label, val) in ECN_REASON_LABEL"
              :key="val"
              :label="label"
              :value="val"
            />
          </CompatSelect>
        </CompatFormItem>
        <CompatFormItem label="BOM Recipe">
          <CompatInput
            v-model="filterBomRecipeId"
            :placeholder="t('production.bom_ecnlist.placeholder_2fc5eeb5208d')"
            clearable
            style="width: 220px"
          />
        </CompatFormItem>
        <CompatFormItem>
          <CompatButton type="primary" :icon="Search" :loading="listLoading" @click="loadList">
            {{ t('production.bom_ecnlist.action_bcd6771e08ec') }}
          </CompatButton>
          <UButton color="neutral" variant="outline" @click="resetFilters">{{ t('production.bom_ecnlist.action_cb5d682bac3d') }}</UButton>
          <CompatButton v-if="canWrite" :icon="Plus" type="success" @click="openCreate">
            {{ t('production.bom_ecnlist.action_5f362fc7f9e9') }}
          </CompatButton>
        </CompatFormItem>
      </CompatForm>

      <!-- 分页 list table -->
      <CompatTable v-loading="listLoading" :data="listData" stripe @row-click="viewDetailFromList">
        <CompatTableColumn prop="ecnNumber" :label="t('production.bom_ecnlist.label_fb5868e0b29d')" width="180" />
        <CompatTableColumn prop="bomRecipeId" label="BOM Recipe" min-width="180" show-overflow-tooltip />
        <CompatTableColumn :label="t('production.bom_ecnlist.label_f029d9cb4a76')" width="120">
          <template #default="{ row }">
            <CompatTag :type="reasonTag[row.reason as EcnReason]" size="small">
              {{ ECN_REASON_LABEL[row.reason as EcnReason] }}
            </CompatTag>
          </template>
        </CompatTableColumn>
        <CompatTableColumn :label="t('production.bom_ecnlist.label_6320b4a8722a')" width="100">
          <template #default="{ row }">
            <CompatTag :type="statusTag[row.status as EcnStatus]" size="small">
              {{ ECN_STATUS_LABEL[row.status as EcnStatus] }}
            </CompatTag>
          </template>
        </CompatTableColumn>
        <CompatTableColumn prop="fromVersion" label="From" width="70" />
        <CompatTableColumn prop="toVersion" label="To" width="70" />
        <CompatTableColumn :label="t('production.bom_ecnlist.label_b5bcd2c7c552')" width="120">
          <template #default="{ row }">{{ formatDate(row.effectiveDate) }}</template>
        </CompatTableColumn>
        <CompatTableColumn :label="t('production.bom_ecnlist.label_07ec86e0f1d4')" width="160">
          <template #default="{ row }">{{ formatDate(row.createdAt) }}</template>
        </CompatTableColumn>
        <CompatTableColumn :label="t('production.bom_ecnlist.label_ed31fbb483ee')" width="200" fixed="right">
          <template #default="{ row }">
            <CompatButton size="small" link :icon="View" type="primary" @click.stop="viewDetailFromList(row)">
              {{ t('production.bom_ecnlist.action_979a332955c8') }}
            </CompatButton>
            <CompatButton
              size="small"
              link
              :icon="DataAnalysis"
              type="warning"
              @click.stop="openImpactReport(row)"
            >
              {{ t('production.bom_ecnlist.action_5bec115cae93') }}
            </CompatButton>
          </template>
        </CompatTableColumn>
        <template #empty>
          <UEmpty :description="t('production.bom_ecnlist.description_0641f7e71ef8')">
            <UButton v-if="canWrite" color="primary" @click="openCreate">{{ t('production.bom_ecnlist.action_58ae3dcbd7c6') }}</UButton>
          </UEmpty>
        </template>
      </CompatTable>

      <CompatPagination
        v-model:current-page="currentPage"
        v-model:page-size="pageSize"
        :total="totalElements"
        :page-sizes="[10, 20, 50, 100]"
        layout="total, sizes, prev, pager, next, jumper"
        @current-change="onPageChange"
        @size-change="onSizeChange"
        style="margin-top: 12px; justify-content: flex-end; display: flex"
      />
    </UCard>

    <!-- 单条详情查询区 (兼容旧用法) -->
    <UCard style="margin-top: 12px">
      <template #header>
        <span>{{ t('production.bom_ecnlist.text_2a164eb98c81') }}</span>
      </template>
      <CompatForm inline @submit.prevent="loadDetail">
        <CompatFormItem label="ECN ID">
          <CompatInput v-model="queryEcnId" placeholder="UUID" clearable style="width: 320px" />
        </CompatFormItem>
        <CompatFormItem>
          <CompatButton type="primary" :icon="Search" :loading="loading" @click="loadDetail">
            {{ t('production.bom_ecnlist.action_bcd6771e08ec') }}
          </CompatButton>
        </CompatFormItem>
      </CompatForm>
    </UCard>

    <el-card v-if="ecnDetail" style="margin-top: 12px" v-loading="loading">
      <template #header>
        <div class="header">
          <span>{{ ecnDetail.ecnNumber }} — {{ ecnDetail.title }}</span>
          <CompatTag :type="statusTag[ecnDetail.status]" size="small">
            {{ ECN_STATUS_LABEL[ecnDetail.status] }}
          </CompatTag>
          <CompatTag :type="reasonTag[ecnDetail.reason]" size="small">
            {{ ECN_REASON_LABEL[ecnDetail.reason] }}
          </CompatTag>
        </div>
      </template>

      <CompatDescriptions :column="2" border>
        <CompatDescriptionsItem label="BOM Recipe">{{ ecnDetail.bomRecipeId }}</CompatDescriptionsItem>
        <CompatDescriptionsItem :label="t('production.bom_ecnlist.label_b2ddfd3860da')">{{ formatDate(ecnDetail.effectiveDate) }}</CompatDescriptionsItem>
        <CompatDescriptionsItem :label="t('production.bom_ecnlist.label_bdc673c25100')">{{ ecnDetail.createdBy ?? '-' }}</CompatDescriptionsItem>
        <CompatDescriptionsItem :label="t('production.bom_ecnlist.label_13fec5c6bac2')">{{ ecnDetail.approvedBy ?? '-' }}</CompatDescriptionsItem>
        <CompatDescriptionsItem :label="t('production.bom_ecnlist.label_85e9184c863c')">{{ formatDate(ecnDetail.approvedAt) }}</CompatDescriptionsItem>
        <CompatDescriptionsItem :label="t('production.bom_ecnlist.label_07ec86e0f1d4')">{{ formatDate(ecnDetail.createdAt) }}</CompatDescriptionsItem>
        <CompatDescriptionsItem :label="t('production.bom_ecnlist.label_a2ce58a57e4c')" :span="2">
          {{ ecnDetail.description || '-' }}
        </CompatDescriptionsItem>
        <CompatDescriptionsItem v-if="ecnDetail.status === 'REJECTED'" :label="t('production.bom_ecnlist.label_570043ae3396')" :span="2">
          <span class="text-danger">{{ ecnDetail.rejectionReason || '-' }}</span>
        </CompatDescriptionsItem>
      </CompatDescriptions>

      <div v-if="canWrite" class="action-bar">
        <UButton
          v-if="ecnDetail.status === 'DRAFT'"
          color="primary"
          @click="submitForApproval"
        >
          {{ t('production.bom_ecnlist.action_5e8577c412e9') }}
        </UButton>
        <CompatButton
          v-if="ecnDetail.status === 'SUBMITTED'"
          type="success"
          :icon="Check"
          @click="approve"
        >
          {{ t('production.bom_ecnlist.action_6147f3a719f3') }}
        </CompatButton>
        <CompatButton
          v-if="ecnDetail.status === 'SUBMITTED'"
          type="danger"
          :icon="Close"
          @click="reject"
        >
          {{ t('production.bom_ecnlist.action_cfe4caa9d50d') }}
        </CompatButton>
      </div>
    </el-card>

    <!-- Sprint 6 W4-C — Impact report dialog -->
    <CompatDialog
      v-model="impactDialogVisible"
      :title="impactSourceEcn ? t('production.bom_ecnlist.text_484356fc9bf5', [impactSourceEcn.ecnNumber]) : t('production.bom_ecnlist.title_5bec115cae93')"
      width="640px"
    >
      <div v-loading="impactLoading">
        <div v-if="impactSourceEcn" style="margin-bottom: 12px">
          <!-- 防呆 Rule 2: context (ECN 编号 + 标题 + BomRecipe + 影响 N 个) -->
          <CompatDescriptions :column="1" border size="small">
            <CompatDescriptionsItem label="ECN">
              <UBadge variant="soft">{{ impactSourceEcn.ecnNumber }}</UBadge>
            </CompatDescriptionsItem>
            <CompatDescriptionsItem label="BOM Recipe">
              {{ impactSourceEcn.bomRecipeId }}
            </CompatDescriptionsItem>
            <CompatDescriptionsItem :label="t('production.bom_ecnlist.label_0c5d6ff2e8cf')">
              <CompatTag :type="reasonTag[impactSourceEcn.reason]" size="small">
                {{ ECN_REASON_LABEL[impactSourceEcn.reason] }}
              </CompatTag>
            </CompatDescriptionsItem>
            <CompatDescriptionsItem :label="t('production.bom_ecnlist.label_a0c76fb1b09b')">
              v{{ impactSourceEcn.fromVersion ?? '-' }} → v{{ impactSourceEcn.toVersion ?? '-' }}
            </CompatDescriptionsItem>
          </CompatDescriptions>
        </div>

        <USeparator>{{ t('production.bom_ecnlist.text_f5bd953688f4') }}</USeparator>

        <div v-if="impactReport">
          <CompatDescriptions :column="2" border>
            <CompatDescriptionsItem :label="t('production.bom_ecnlist.label_a4aa9db8382d')">
              {{ impactReport.impactedMaterialCount }}
            </CompatDescriptionsItem>
            <CompatDescriptionsItem :label="t('production.bom_ecnlist.label_f31883f14646')">
              {{ impactReport.impactedSkuCount }}
            </CompatDescriptionsItem>
            <CompatDescriptionsItem v-if="impactReport.impactedPurchaseOrderCount != null" :label="t('production.bom_ecnlist.label_d8a5b3254dde')">
              {{ impactReport.impactedPurchaseOrderCount }}
            </CompatDescriptionsItem>
            <CompatDescriptionsItem v-if="impactReport.estimatedCostDelta != null" :label="t('production.bom_ecnlist.label_659ef697768e')">
              <span :class="{ 'text-danger': (impactReport.estimatedCostDelta || 0) > 0 }">
                {{ (impactReport.estimatedCostDelta || 0) >= 0 ? '+' : '' }}¥{{ impactReport.estimatedCostDelta }}
              </span>
            </CompatDescriptionsItem>
          </CompatDescriptions>

          <div v-if="impactReport.details" style="margin-top: 12px">
            <CompatCollapse>
              <CompatCollapseItem :title="t('production.bom_ecnlist.title_ec4055ee7635')" name="details">
                <pre style="max-height: 200px; overflow: auto; font-size: 12px">{{ JSON.stringify(impactReport.details, null, 2) }}</pre>
              </CompatCollapseItem>
            </CompatCollapse>
          </div>
        </div>

        <UEmpty v-else-if="!impactLoading" :description="t('production.bom_ecnlist.description_f87418e1c785')" />
      </div>

      <template #footer>
        <UButton color="neutral" variant="outline" @click="impactDialogVisible = false">{{ t('production.bom_ecnlist.action_3fd47edce45b') }}</UButton>
        <UButton v-if="canWrite" color="warning" @click="gotoWorkflowConfig">
          {{ t('production.bom_ecnlist.action_5e59a617ab7a') }}
        </UButton>
      </template>
    </CompatDialog>

    <CompatDialog v-model="createDialogVisible" :title="t('production.bom_ecnlist.title_5f362fc7f9e9')" width="600px">
      <CompatForm :model="createForm" label-width="120px">
        <CompatFormItem label="BOM Recipe" required>
          <UInput v-model="createForm.bomRecipeId" placeholder="BomRecipe UUID" />
        </CompatFormItem>
        <CompatFormItem :label="t('production.bom_ecnlist.label_0c5d6ff2e8cf')" required>
          <CompatSelect v-model="createForm.reason" style="width: 100%">
            <CompatOption
              v-for="(label, val) in ECN_REASON_LABEL"
              :key="val"
              :label="label"
              :value="val"
            />
          </CompatSelect>
        </CompatFormItem>
        <CompatFormItem :label="t('production.bom_ecnlist.label_c3405f8c7d9d')" required>
          <UInput v-model="createForm.title" :placeholder="t('production.bom_ecnlist.placeholder_ed2a6455924a')" />
        </CompatFormItem>
        <CompatFormItem :label="t('production.bom_ecnlist.label_74524a52d5e1')">
          <CompatInput
            v-model="createForm.description"
            type="textarea"
            :rows="3"
            :placeholder="t('production.bom_ecnlist.placeholder_2dca183b4caa')"
          />
        </CompatFormItem>
        <CompatFormItem :label="t('production.bom_ecnlist.label_b2ddfd3860da')">
          <CompatDatePicker
            v-model="createForm.effectiveDate"
            type="date"
            value-format="YYYY-MM-DD"
            style="width: 100%"
          />
        </CompatFormItem>
      </CompatForm>
      <template #footer>
        <UButton color="neutral" variant="outline" @click="createDialogVisible = false">{{ t('production.bom_ecnlist.action_2cd0f3be8738') }}</UButton>
        <UButton color="primary" :loading="createLoading" @click="submitCreate">
          {{ t('production.bom_ecnlist.action_da46bcf5e373') }}
        </UButton>
      </template>
    </CompatDialog>
  </div>
</template>

<style scoped>
.ecn-list {
  padding: 16px;
}
.header {
  display: flex;
  align-items: center;
  gap: 8px;
}
.action-bar {
  margin-top: 16px;
  display: flex;
  gap: 8px;
}
.text-danger {
  color: var(--el-color-danger, var(--cs-danger));
}
</style>
